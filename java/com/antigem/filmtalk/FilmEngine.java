package com.antigem.filmtalk;

import android.content.Context;
import android.media.MediaMetadataRetriever;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 本地影视解说总导演（全程离线、不调用任何大模型、不需要 API Key）：
 * 准备配音引擎并校准语速 → 本地抽帧 + 人脸/音频分析 → 生成解说文案（可结合用户看点提示）
 * → 内置离线神经网络配音（失败时回退系统语音）→ 原声降混 → 字幕画面渲染 → 封装成片。
 */
public final class FilmEngine {
    public interface Listener {
        void onEvent(JSONObject event);
    }

    private static FilmEngine instance;

    public static synchronized FilmEngine get(Context ctx) {
        if (instance == null) instance = new FilmEngine(ctx.getApplicationContext());
        return instance;
    }

    private final Context ctx;
    private volatile boolean running = false;
    private volatile boolean cancelled = false;
    private volatile Thread worker;
    private volatile Listener listener;
    private volatile JSONObject lastEvent;
    private volatile String jobId = "";
    private volatile long startedAt = 0;
    private final Object lock = new Object();

    private FilmEngine(Context ctx) {
        this.ctx = ctx;
    }

    public void setListener(Listener l) { this.listener = l; }
    public boolean isRunning() { return running; }

    public JSONObject getState() {
        JSONObject o = new JSONObject();
        try {
            o.put("running", running);
            o.put("jobId", jobId);
            o.put("startedAt", startedAt);
            if (lastEvent != null) o.put("lastEvent", lastEvent);
        } catch (Exception ignored) {}
        return o;
    }

    public boolean start(JSONObject plan, Listener l) {
        synchronized (lock) {
            if (running) return false;
            running = true;
            cancelled = false;
            listener = l;
            lastEvent = null;
            jobId = String.valueOf(System.currentTimeMillis());
            startedAt = System.currentTimeMillis();
            final JSONObject p = plan;
            Thread t = new Thread(new Runnable() {
                @Override public void run() { runJob(p); }
            }, "filmtalk-engine");
            worker = t;
            GenService.start(ctx);
            t.start();
            return true;
        }
    }

    public void cancel() {
        cancelled = true;
        Thread t = worker;
        if (t != null) { try { t.interrupt(); } catch (Exception ignored) {} }
    }

    private void emit(JSONObject ev) {
        try {
            ev.put("jobId", jobId);
            ev.put("elapsedMs", System.currentTimeMillis() - startedAt);
        } catch (Exception ignored) {}
        lastEvent = ev;
        Listener l = listener;
        if (l != null) { try { l.onEvent(ev); } catch (Exception ignored) {} }
    }

    private void emitProgress(int stage, int overall, String message) {
        JSONObject ev = new JSONObject();
        try {
            ev.put("type", "job_progress");
            ev.put("stage", stage);
            ev.put("overall", Math.max(0, Math.min(100, overall)));
            ev.put("message", message == null ? "" : message);
        } catch (Exception ignored) {}
        emit(ev);
    }

    private static class JobError extends Exception {
        JobError(String m) { super(m); }
    }

    private void checkCancelled() throws Exception {
        if (cancelled) throw new VideoApi.CancelledException();
    }

    private static String normStyle(String s) {
        if (ScriptEngine.STYLE_STORY.equals(s) || ScriptEngine.STYLE_FUNNY.equals(s) || ScriptEngine.STYLE_HYPE.equals(s)
                || ScriptEngine.STYLE_WARM.equals(s) || ScriptEngine.STYLE_SCIENCE.equals(s)
                || ScriptEngine.STYLE_SWEET.equals(s) || ScriptEngine.STYLE_LIST.equals(s)
                || ScriptEngine.STYLE_SUSPENSE.equals(s)) return s;
        return ScriptEngine.STYLE_STORY;
    }

    private static float calibRate(TtsSynthesizer.WavPcm w) {
        if (w == null || w.samples == null || w.samples.length == 0 || w.sampleRate <= 0) return 5.0f;
        float sec = w.samples.length / (float) w.sampleRate;
        if (sec < 0.3f) return 5.0f;
        float rate = ScriptEngine.CALIB_TEXT.length() / sec;
        if (rate < 3f) rate = 3f;
        if (rate > 9f) rate = 9f;
        return rate;
    }

    // ------------------------------------------------------------------ 主流程

    private void runJob(final JSONObject plan) {
        final String myJob = jobId;
        File workDir = new File(ctx.getFilesDir(), "work_" + myJob);
        TtsSynthesizer sysTts = null;
        try {
            String videoPath = plan.optString("videoPath", "");
            File source = new File(videoPath);
            if (videoPath.isEmpty() || !source.exists()) throw new JobError("请先上传一个影视片段");
            String style = normStyle(plan.optString("style", ScriptEngine.STYLE_STORY));
            String layoutOpt = plan.optString("layout", "source");
            if (!"vertical".equals(layoutOpt) && !"landscape".equals(layoutOpt)) layoutOpt = "source";
            boolean sourceLayout = "source".equals(layoutOpt);
            String syncMode = plan.optString("syncMode", "accurate");
            if (!"standard".equals(syncMode) && !"strict".equals(syncMode)) syncMode = "accurate";
            final float aiMaxSpeed = "strict".equals(syncMode) ? 1.48f : 1.42f;
            int targetSecOpt = plan.optInt("durationSec", 0);
            float speed = (float) plan.optDouble("speed", 1.0);
            if (speed < 0.7f) speed = 0.75f;
            if (speed > 1.45f) speed = 1.3f;
            String voice = LocalTts.normalizeVoice(plan.optString("voice", LocalTts.VOICE_MELO));
            int duckPct = plan.has("duckPct") ? plan.optInt("duckPct", 20) : 20;
            if (duckPct < 0) duckPct = 0;
            if (duckPct > 100) duckPct = 100;
            String captionMode = plan.optString("captionMode", "narration");
            if (!"none".equals(captionMode) && !"source".equals(captionMode)) captionMode = "narration";
            boolean crossStyle = plan.optBoolean("crossStyle", true);
            Settings settings = Settings.load(ctx);
            boolean useAi = plan.optBoolean("aiMode", false) && settings.hasAiKey();
            String hint = plan.optString("hint", "");
            if (hint == null) hint = "";
            hint = hint.replace("\r", " ").replace("\n", "；").trim();
            if (hint.length() > 160) hint = hint.substring(0, 160);

            Util.deleteRecursive(workDir);
            workDir.mkdirs();

            // 探测源视频时长 / 分辨率 / 旋转方向（「跟原片大小」用它作为输出画布）
            long clipDurMs = 0L;
            int srcDispW = 0, srcDispH = 0;
            MediaMetadataRetriever mmr = new MediaMetadataRetriever();
            try {
                mmr.setDataSource(source.getAbsolutePath());
                String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (d != null) clipDurMs = Long.parseLong(d);
                String sw = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
                String sh = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
                String rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                int w = 0, h = 0, r = 0;
                try { if (sw != null) w = Integer.parseInt(sw.trim()); } catch (Throwable ignored) {}
                try { if (sh != null) h = Integer.parseInt(sh.trim()); } catch (Throwable ignored) {}
                try { if (rot != null) r = Integer.parseInt(rot.trim()); } catch (Throwable ignored) {}
                if (w > 0 && h > 0) {
                    if (r == 90 || r == 270) { srcDispW = h; srcDispH = w; }
                    else { srcDispW = w; srcDispH = h; }
                }
            } catch (Throwable ignored) {
            } finally {
                try { mmr.release(); } catch (Throwable ignored) {}
            }
            if (clipDurMs > 0 && clipDurMs < 2500) throw new JobError("片段太短了，请上传至少 3 秒的视频");
            final boolean vertical = sourceLayout ? !(srcDispW > 0 && srcDispW > srcDispH) : "vertical".equals(layoutOpt);

            final int MAX_SEC = 600;
            int clipSec = clipDurMs > 0 ? (int) Math.ceil(clipDurMs / 1000.0) : 45;
            int targetSec;
            if (targetSecOpt > 0) targetSec = Math.min(targetSecOpt, clipSec);
            else targetSec = Math.min(clipSec, MAX_SEC);
            targetSec = Math.max(3, Math.min(MAX_SEC, targetSec));

            final long analyzeDurMs = clipDurMs > 0 ? Math.min(clipDurMs, targetSec * 1000L) : targetSec * 1000L;

            // ---------- 阶段 0-A：离线语音识别——先把视频原声里的台词 / 文案按时间戳提取出来
            List<SpeechExtractor.Segment> timedSegments = new ArrayList<>();
            String asrNote = "";
            if (useAi) {
                // AI 模式也尝试离线识别一遍原声台词（仅作为剧情/人物参考交给 AI，不直接当文案），让解说更懂人物关系和因果
                emitProgress(0, 6, "正在识别原声台词，帮助 AI 更准确理解剧情与人物关系…");
                try {
                    final int[] asrOv = {8};
                    SpeechExtractor.CancelCheck asrCancel = new SpeechExtractor.CancelCheck() {
                        @Override public void check() throws Exception { checkCancelled(); }
                    };
                    SpeechExtractor.Progress asrP = new SpeechExtractor.Progress() {
                        @Override public void onProgress(int percent, String message) {
                            if (cancelled || message == null) return;
                            if (message.startsWith("正在识别原声台词") && asrOv[0] < 11) asrOv[0]++;
                            emitProgress(0, asrOv[0], "原声识别（仅供 AI 参考剧情）：" + message);
                        }
                    };
                    timedSegments = SpeechExtractor.transcribeSegments(ctx, source, analyzeDurMs, asrP, asrCancel);
                } catch (Exception e) {
                    if (cancelled || e instanceof VideoApi.CancelledException || e instanceof InterruptedException) throw e;
                    timedSegments = new ArrayList<>();
                }
            } else {
            emitProgress(0, 1, "正在识别视频原声台词…");
            try {
                final int[] asrOv = {2};
                SpeechExtractor.CancelCheck asrCancel = new SpeechExtractor.CancelCheck() {
                    @Override public void check() throws Exception { checkCancelled(); }
                };
                SpeechExtractor.Progress asrP = new SpeechExtractor.Progress() {
                    @Override public void onProgress(int percent, String message) {
                        if (cancelled || message == null) return;
                        if (message.startsWith("正在识别原声台词") && asrOv[0] < 11) asrOv[0]++;
                        emitProgress(0, asrOv[0], message);
                    }
                };
                timedSegments = SpeechExtractor.transcribeSegments(ctx, source, analyzeDurMs, asrP, asrCancel);
            } catch (Exception e) {
                if (cancelled || e instanceof VideoApi.CancelledException || e instanceof InterruptedException) throw e;
                asrNote = e.getMessage() == null ? "原声识别不可用" : e.getMessage();
                timedSegments = new ArrayList<>();
            }
            }
            boolean hasSpeech = timedSegments != null && !timedSegments.isEmpty();
            int transcriptChars = 0;
            long speechMs = 0;
            if (hasSpeech) {
                for (SpeechExtractor.Segment sg : timedSegments) {
                    if (sg == null) continue;
                    transcriptChars += sg.text == null ? 0 : sg.text.length();
                    if (sg.endMs > sg.startMs) speechMs += (sg.endMs - sg.startMs);
                }
            }
            // 只有「非短视频 + 原声台词足够密」时才整段直接采用原声文案；
            // 短视频（<=25 秒）或原声很少的视频自动进入「画面智能解说」，根据画面场景自动配完整解说词，效果更好。
            // 识别质量门槛：字数太少、句子过短（典型识别乱码）、覆盖率不足时，绝不把识别结果当解说词
            int avgSegLen = hasSpeech ? transcriptChars / Math.max(1, timedSegments.size()) : 0;
            boolean denseSpeech = hasSpeech && transcriptChars >= Math.max(14, targetSec * 3 / 2)
                    && speechMs >= analyzeDurMs * 32 / 100 && timedSegments.size() >= 2 && avgSegLen >= 5;
            final boolean timedMode = denseSpeech && targetSec > 25 && !useAi;
            // 交叉式解说（长视频原声模式）：每 3 句只解说 2 句，留 1 句让视频原声自己说话
            List<SpeechExtractor.Segment> narrateSegments = timedSegments;
            boolean crossSkipped = false;
            if (timedMode && crossStyle && timedSegments.size() >= 3) {
                narrateSegments = new ArrayList<>();
                for (int ti = 0; ti < timedSegments.size(); ti++) {
                    if (ti % 3 != 2) narrateSegments.add(timedSegments.get(ti));
                }
                crossSkipped = true;
            }
            if (timedMode) {
                emitProgress(0, 12, "已识别视频原声 " + transcriptChars + " 字（" + timedSegments.size() + " 句），将直接作为解说词并按原时间轴同步");
            } else if (hasSpeech) {
                emitProgress(0, 12, "这是短视频 / 原声台词较少，自动进入画面智能解说，根据视频画面自动配解说词");
            } else if (!asrNote.isEmpty()) {
                emitProgress(0, 12, "原声识别不可用，改为画面智能解说（画面场景 + 看点提示）");
            } else {
                emitProgress(0, 12, "视频里没有清晰人声，自动进入画面智能解说，根据视频画面配解说词");
            }
            checkCancelled();

            // ---------- 阶段 0-B：准备配音引擎 + 实测语速（精准控制文案长度，长视频也能撑满时长）
            String usedVoice = "";
            String fallbackReason = "";
            float charsPerSec = 5.0f;
            if (LocalTts.isNeural(voice)) {
                try {
                    final int[] calPct = {13};
                    LocalTts.Progress lp = new LocalTts.Progress() {
                        @Override public void onProgress(int percent, String message) {
                            if (cancelled || percent < 0 || message == null) return;
                            int ov = 13 + (int) Math.round(percent * 5.0 / 100.0);
                            if (ov > calPct[0]) calPct[0] = ov;
                            emitProgress(0, calPct[0], message);
                        }
                    };
                    emitProgress(0, 14, "正在加载「" + LocalTts.displayName(voice) + "」并校准配音语速…");
                    TtsSynthesizer.WavPcm cw = LocalTts.synthesize(ctx, voice, ScriptEngine.CALIB_TEXT, speed, lp);
                    checkCancelled();
                    charsPerSec = calibRate(cw);
                    usedVoice = voice;
                } catch (Exception e) {
                    if (cancelled || e instanceof VideoApi.CancelledException || e instanceof InterruptedException) throw e;
                    fallbackReason = e.getMessage() == null ? "内置配音引擎不可用" : e.getMessage();
                    LocalTts.release();
                    usedVoice = "";
                }
            } else if (LocalTts.isOnline(voice)) {
                try {
                    emitProgress(0, 14, "正在联网连接「" + LocalTts.displayName(voice) + "」并校准语速…");
                    TtsSynthesizer.WavPcm cw = EdgeTts.synthesize(workDir, voice, ScriptEngine.CALIB_TEXT, speed);
                    checkCancelled();
                    charsPerSec = calibRate(cw);
                    usedVoice = voice;
                } catch (Exception e) {
                    if (cancelled || e instanceof VideoApi.CancelledException || e instanceof InterruptedException) throw e;
                    fallbackReason = e.getMessage() == null ? "在线配音不可用" : e.getMessage();
                    usedVoice = "";
                }
            }
            if (usedVoice.isEmpty()) {
                try {
                    emitProgress(0, 15, fallbackReason.isEmpty() ? "正在准备系统语音并校准语速…"
                            : "内置配音不可用，改用系统语音并校准语速…");
                    sysTts = new TtsSynthesizer(ctx);
                    TtsSynthesizer.WavPcm cw = sysTts.synthesizeLong(ScriptEngine.CALIB_TEXT, workDir, speed);
                    checkCancelled();
                    charsPerSec = calibRate(cw);
                    usedVoice = LocalTts.VOICE_SYSTEM;
                } catch (Exception e) {
                    if (sysTts != null) { sysTts.release(); sysTts = null; }
                    if (cancelled || e instanceof VideoApi.CancelledException || e instanceof InterruptedException) throw e;
                    String m = e.getMessage() == null ? "系统语音不可用" : e.getMessage();
                    throw new JobError(fallbackReason.isEmpty()
                            ? ("配音引擎不可用：" + shorten(m, 60))
                            : ("配音引擎不可用：" + (LocalTts.isOnline(voice) ? "在线配音失败（" : "内置神经网络配音失败（") + shorten(fallbackReason, 40) + "），系统语音也不可用（" + shorten(m, 30) + "）"));
                }
            }
            final String chosenVoice = usedVoice;
            // 交叉式解说：自动解说模式的段间留白从 160ms 加大到 2200ms，让原声/音乐有呼吸空间
            final int autoGapMs = crossStyle ? 2200 : 160;
            final int segCount = ScriptEngine.segmentCount(targetSec, style, charsPerSec, timedMode ? 160 : autoGapMs);
            emitProgress(0, 19, "配音语速校准完成：" + LocalTts.displayName(chosenVoice) + " · 约 "
                    + String.format(Locale.US, "%.1f", charsPerSec) + " 字/秒");

            // ---------- 阶段 0-C：本地画面 + 声音分析（有原声文案时不需要再套模板；只有无原声时才分析画面场景）
            VideoAnalyzer.Result analysis = null;
            if (!timedMode && !useAi) {
                final int[] lastOverall = {19};
                emitProgress(0, 20, "正在本地抽帧，分析画面、人物出镜与场景节奏…");
                VideoAnalyzer.CancelCheck vc = new VideoAnalyzer.CancelCheck() {
                    @Override public void check() throws Exception { checkCancelled(); }
                };
                VideoAnalyzer.Progress vp0 = new VideoAnalyzer.Progress() {
                    @Override public void onProgress(int done, int total, String message) {
                        int overall = 20 + (int) Math.round(13.0 * done / Math.max(1, total));
                        if (overall > lastOverall[0]) lastOverall[0] = overall;
                        emitProgress(0, lastOverall[0], message);
                    }
                };
                analysis = VideoAnalyzer.analyze(source, analyzeDurMs, segCount, vp0, vc);
                checkCancelled();
            } else if (useAi) {
                emitProgress(0, 33, "正在准备关键画面帧，交给 AI 视觉模型看懂视频内容…");
            } else {
                emitProgress(0, 33, "已提取视频原声文案，直接按原时间轴写成解说词");
            }

            // ---------- 阶段 1：解说文案
            //   · 长视频且原声台词充足：解说词 = 视频原声文案本身（不添加任何串词/模板句），并带原时间戳
            //   · 短视频 / 无原声 / 原声很少：根据画面场景 + 补充看点自动生成完整解说词（智能匹配氛围风格）
            String scriptStyle = style;
            if (!timedMode && analysis != null) {
                int snowBeats = 0;
                for (VideoAnalyzer.Beat b : analysis.beats) if (b.snow) snowBeats++;
                // 雪景 + 双人玩闹这类画面，如果用户还停留在默认悬疑 / 热血风格，自动改用走心温情，更贴合画面氛围
                if (snowBeats * 2 > analysis.beats.size()
                        && (ScriptEngine.STYLE_HYPE.equals(style) || ScriptEngine.STYLE_SUSPENSE.equals(style))) {
                    scriptStyle = ScriptEngine.STYLE_WARM;
                }
            }
            JSONObject script;
            if (useAi) {
                emitProgress(1, 34, "AI 正在逐帧看懂画面内容，并撰写围绕本视频的精准解说词…");
                int fc = Math.max(6, Math.min(28, Math.round(targetSec / 5.0f)));
                VideoApi.CancelCheck aiCancel = new VideoApi.CancelCheck() {
                    @Override public boolean isCancelled() { return cancelled; }
                };
                List<FrameExtractor.Frame> aiFrames = FrameExtractor.extract(source, analyzeDurMs, fc, 640, null, new FrameExtractor.CancelCheck() {
                    @Override public void check() throws Exception { checkCancelled(); }
                });
                StringBuilder transcriptSb = new StringBuilder();
                if (timedSegments != null) {
                    for (SpeechExtractor.Segment sg : timedSegments) {
                        if (sg == null || sg.text == null) continue;
                        String tx = sg.text.trim();
                        if (tx.isEmpty()) continue;
                        if (transcriptSb.length() > 1500) break;
                        transcriptSb.append(Math.round(sg.startMs / 1000.0)).append("s:").append(tx).append(" ");
                    }
                }
                try {
                    script = ScriptEngine.generateWithAi(settings, aiFrames, targetSec, scriptStyle, hint, transcriptSb.toString().trim(), aiCancel);
                } catch (Exception aiErr) {
                    if (cancelled || aiErr instanceof VideoApi.CancelledException || aiErr instanceof InterruptedException
                            || "cancelled".equals(aiErr.getMessage())) throw aiErr;
                    // AI 被限流/额度不足/网络异常/格式异常时不再让整条成片失败：自动改用本地离线画面智能解说继续生成
                    String why = "AI 接口暂时不可用";
                    if (aiErr instanceof VideoApi.ApiException) {
                        int ast = ((VideoApi.ApiException) aiErr).httpStatus;
                        if (ast == 429) why = "AI 接口被限流或额度不足（429）";
                        else if (ast == 401) why = "API Key 无效（401）";
                        else if (ast == 403) why = "AI 接口无权限（403）";
                        else why = "AI 接口异常（" + (aiErr.getMessage() == null ? "未知" : shorten(aiErr.getMessage(), 18)) + "）";
                    } else if (aiErr.getMessage() != null && !aiErr.getMessage().trim().isEmpty()) {
                        why = shorten(aiErr.getMessage(), 24);
                    }
                    // 优先用刚识别出的原声台词接手解说：内容仍然围绕视频本身，避免退回“钢筋森林/人山人海”这类错位画面模板
                    int trChars = 0;
                    if (timedSegments != null) {
                        for (SpeechExtractor.Segment sg : timedSegments) {
                            if (sg != null && sg.text != null) trChars += sg.text.trim().length();
                        }
                    }
                    JSONObject transcriptScript = null;
                    if (timedSegments != null && timedSegments.size() >= 2 && trChars >= 24) {
                        emitProgress(1, 34, why + "，已自动改用原声台词解说继续生成…");
                        try {
                            transcriptScript = ScriptEngine.generateFromTranscript(timedSegments, scriptStyle);
                        } catch (Exception ignored) {
                            transcriptScript = null;
                        }
                    }
                    if (transcriptScript != null) {
                        script = transcriptScript;
                        script.put("aiFallback", true);
                        script.put("aiError", why);
                        String sum = script.optString("summary", "");
                        script.put("summary", (sum.isEmpty() ? "" : sum + " ") + "（" + why + "，本片已自动改用原声台词解说）");
                    } else {
                        emitProgress(1, 34, why + "，已自动切换为本地离线画面解说继续生成…");
                        if (analysis == null) {
                            final int[] lastOverall = {34};
                            VideoAnalyzer.CancelCheck vc = new VideoAnalyzer.CancelCheck() {
                                @Override public void check() throws Exception { checkCancelled(); }
                            };
                            VideoAnalyzer.Progress vp1 = new VideoAnalyzer.Progress() {
                                @Override public void onProgress(int done, int total, String message) {
                                    int overall = 34 + (int) Math.round(4.0 * done / Math.max(1, total));
                                    if (overall > lastOverall[0]) lastOverall[0] = overall;
                                    emitProgress(0, lastOverall[0], message);
                                }
                            };
                            analysis = VideoAnalyzer.analyze(source, analyzeDurMs, segCount, vp1, vc);
                            checkCancelled();
                        }
                        script = ScriptEngine.generate(analysis, targetSec, scriptStyle, hint, "", charsPerSec, autoGapMs);
                        script.put("aiFallback", true);
                        script.put("aiError", why);
                        String sum = script.optString("summary", "");
                        script.put("summary", (sum.isEmpty() ? "" : sum + " ") + "（" + why + "，本片已自动改用本地离线画面智能解说）");
                    }
                }
                checkCancelled();
            } else if (timedMode) {
                emitProgress(1, 34, "正在整理视频原声文案（只保留视频里说的话，不添加串词）…");
                script = ScriptEngine.generateFromTranscript(narrateSegments, scriptStyle);
            } else {
                if (!hint.trim().isEmpty()) {
                    emitProgress(1, 34, "正在结合视频画面场景与你的看点提示，自动生成解说文案…");
                } else {
                    emitProgress(1, 34, "正在根据视频画面场景（人物 / 雪景 / 互动 / 节奏），自动生成解说文案…");
                }
                script = ScriptEngine.generate(analysis, targetSec, scriptStyle, hint, "", charsPerSec, autoGapMs);
            }
            checkCancelled();
            JSONArray segsJson = script.optJSONArray("segments");
            List<String> texts = new ArrayList<>();
            List<Long> starts = new ArrayList<>();
            List<Long> ends = new ArrayList<>();
            List<JSONObject> segObjs = new ArrayList<>();
            List<Float> segSpeeds = new ArrayList<>();
            List<Long> segSlots = new ArrayList<>();
            boolean isTimed = script.optBoolean("timed", false);
            boolean aiTimed = useAi && isTimed;
            final boolean aiTimedFinal = aiTimed;
            final float aiMaxSpeedFinal = aiMaxSpeed;
            if (segsJson != null) {
                for (int i = 0; i < segsJson.length(); i++) {
                    JSONObject so = segsJson.optJSONObject(i);
                    if (so != null) {
                        String v = so.optString("voice", "").trim();
                        if (!v.isEmpty()) {
                            long st = so.has("startMs") ? so.optLong("startMs", -1) : -1L;
                            long en = so.has("endMs") ? so.optLong("endMs", -1) : -1L;
                            texts.add(v);
                            starts.add(st);
                            ends.add(en);
                            segObjs.add(so);
                        }
                    }
                }
            }
            final long desiredTimelineMs = targetSec * 1000L;
            // AI 精准解说：所有解说句都保留并按画面锚点顺滑排布；旁白播放时动态压低原声，留白处原声回弹，
            // 不再像之前那样为了“穿插”丢弃解说句或让原声占掉大段解说内容。
            // 把 AI 画面锚点排成顺滑时间线（保留全部解说句；交叉式只体现为句间/每 3 句的原声停顿和压原声）
            if (aiTimed && !texts.isEmpty()) {
                smoothAiTimeline(segObjs, texts, starts, ends, desiredTimelineMs, charsPerSec, crossStyle, syncMode);
            }
            // 逐句确定配音语速与“画面窗口”：
            //  · AI 精准解说：保持用户设定语速一致，不再为了凑时间故意拖慢；只有这句话自然读完会超过下一句画面锚点（或片尾）时才适度加快，
            //    这样每句都在它对应的画面上说完，不会越到下一个镜头里。
            //  · 原声文案模式：按这一句在原视频里的时间窗口匹配语速。
            int segTotal = texts.size();
            for (int i = 0; i < segTotal; i++) {
                String v = texts.get(i);
                long st = starts.get(i);
                long en = ends.get(i);
                float segSpeed = speed;
                long slotMs = -1L;
                if (isTimed && st >= 0 && charsPerSec > 2.5f) {
                    if (aiTimed) {
                        long nextStart = Long.MAX_VALUE;
                        for (int j = i + 1; j < segTotal; j++) {
                            long s2 = starts.get(j);
                            if (s2 > st) { nextStart = s2; break; }
                        }
                        long boundary = nextStart != Long.MAX_VALUE ? Math.min(nextStart, desiredTimelineMs) : desiredTimelineMs;
                        slotMs = Math.max(650L, boundary - st - 200L);
                        float estSec = v.length() / charsPerSec;
                        float slotSec = slotMs / 1000f;
                        if (estSec > slotSec) {
                            segSpeed = Math.min(aiMaxSpeed, Math.max(speed, speed * estSec / slotSec * 1.02f));
                        }
                    } else if (en > st) {
                        slotMs = Math.max(700L, en - st);
                        float estSec = v.length() / charsPerSec;
                        float slotSec = slotMs / 1000f;
                        segSpeed = speed * (estSec / slotSec);
                        if (segSpeed < 0.82f) segSpeed = 0.82f;
                        if (segSpeed > 1.42f) segSpeed = 1.42f;
                    }
                }
                segSpeeds.add(segSpeed);
                segSlots.add(slotMs);
            }
            if (texts.isEmpty()) throw new JobError("解说文案生成失败，请重试");
            String title = script.optString("title", "高能名场面");
            if (title.trim().isEmpty()) title = "高能名场面";

            JSONObject scriptEv = new JSONObject();
            scriptEv.put("type", "job_script");
            scriptEv.put("title", title);
            scriptEv.put("script", script.optString("script", ""));
            scriptEv.put("summary", script.optString("summary", ""));
            scriptEv.put("mood", script.optString("mood", ""));
            scriptEv.put("tags", script.optJSONArray("tags"));
            scriptEv.put("segments", segsJson);
            scriptEv.put("analysis", script.optJSONObject("analysis"));
            scriptEv.put("styleName", script.optString("styleName", ScriptEngine.styleName(scriptStyle)));
            scriptEv.put("styleKey", scriptStyle);
            scriptEv.put("hintUsed", script.optInt("hintUsed", 0));
            scriptEv.put("sourceScript", script.optString("sourceScript", ""));
            scriptEv.put("sourceChars", script.optInt("sourceChars", 0));
            scriptEv.put("sourceUsed", script.optInt("sourceUsed", 0));
            scriptEv.put("timed", script.optBoolean("timed", false));
            scriptEv.put("crossStyle", crossStyle);
            scriptEv.put("crossSkipped", crossSkipped);
            scriptEv.put("captionMode", captionMode);
            scriptEv.put("aiGenerated", script.optBoolean("aiGenerated", false));
            scriptEv.put("aiFallback", script.optBoolean("aiFallback", false));
            scriptEv.put("charsPerSec", script.optDouble("charsPerSec", charsPerSec));
            scriptEv.put("voiceName", LocalTts.displayName(chosenVoice));
            scriptEv.put("targetSec", targetSec);
            emit(scriptEv);
            emitProgress(1, 40, timedMode ? ("原声文案已就绪：" + title + "（共 " + texts.size() + " 句，按原时间轴同步）")
                    : ("文案已写好：" + title + "（共 " + texts.size() + " 段）"));

            // ---------- 阶段 2：本地配音（内置神经网络；若合成失败自动回退系统语音）
            List<AudioMixer.SegAudio> segs = null;
            if (LocalTts.isNeural(chosenVoice)) {
                try {
                    emitProgress(2, 42, "正在用「" + LocalTts.displayName(chosenVoice) + "」合成解说配音…");
                    segs = synthesizeNeural(chosenVoice, texts, starts, segSpeeds, segSlots, aiTimed ? aiMaxSpeed : 1.48f, speed, workDir);
                } catch (Exception e) {
                    if (cancelled || e instanceof VideoApi.CancelledException || e instanceof InterruptedException) throw e;
                    fallbackReason = "内置配音合成失败：" + (e.getMessage() == null ? "未知错误" : e.getMessage());
                    segs = null;
                    LocalTts.release();
                }
            }
            if (LocalTts.isOnline(chosenVoice)) {
                try {
                    emitProgress(2, 42, "正在联网合成「" + LocalTts.displayName(chosenVoice) + "」在线配音…");
                    segs = synthesizeOnline(chosenVoice, texts, starts, segSpeeds, segSlots, aiTimed ? aiMaxSpeed : 1.48f, speed, workDir);
                } catch (Exception e) {
                    if (cancelled || e instanceof VideoApi.CancelledException || e instanceof InterruptedException) throw e;
                    fallbackReason = "在线配音不可用：" + (e.getMessage() == null ? "网络异常" : e.getMessage());
                    segs = null;
                }
            }
            if (segs == null) {
                checkCancelled();
                try {
                    if (sysTts == null) sysTts = new TtsSynthesizer(ctx);
                    if (LocalTts.isNeural(chosenVoice)) {
                        emitProgress(2, 43, "内置神经网络配音不可用，已自动改用系统语音（" + shorten(fallbackReason, 28) + "）");
                    } else if (LocalTts.isOnline(chosenVoice)) {
                        emitProgress(2, 43, "在线配音不可用，已自动改用系统语音（" + shorten(fallbackReason, 28) + "）");
                    } else if (!fallbackReason.isEmpty()) {
                        emitProgress(2, 43, "已使用系统语音配音（" + shorten(fallbackReason, 28) + "）");
                    } else {
                        emitProgress(2, 43, "正在用手机系统语音合成解说配音…");
                    }
                    segs = synthesizeSystem(sysTts, texts, starts, segSpeeds, segSlots, aiTimed ? aiMaxSpeed : 1.48f, speed, workDir);
                    usedVoice = LocalTts.VOICE_SYSTEM;
                } catch (Exception e) {
                    if (cancelled || e instanceof VideoApi.CancelledException || e instanceof InterruptedException) throw e;
                    String m = e.getMessage() == null ? "系统语音合成失败" : e.getMessage();
                    throw new JobError("配音合成失败：" + shorten(m, 60)
                            + (fallbackReason.isEmpty() ? "" : "（" + shorten(fallbackReason, 40) + "）"));
                }
            }
            if (sysTts != null) { sysTts.release(); sysTts = null; }
            // 配音完成后立刻释放语音模型内存，给长视频混音与渲染留足空间
            LocalTts.release();
            checkCancelled();
            if (segs == null || segs.isEmpty()) throw new JobError("配音合成失败，请重试");
            normalizeSegsLoudness(segs);
            emitProgress(2, 67, "解说配音已合成（" + LocalTts.displayName(usedVoice) + "）");

            // ---------- 阶段 3：时间线 + 混音 + 渲染
            final long desiredMs = targetSec * 1000L;
            AudioMixer.Narration narr;
            int effectiveDuck = duckPct;
            boolean useTimedLayout = timedMode || (useAi && isTimed);
            if (useTimedLayout) {
                // AI 精准解说 / 原声文案都带时间戳：每句旁白按它对应的原视频时间点落位，画面说到哪、解说就同步到哪
                narr = AudioMixer.buildNarrationTimed(segs, vertical, desiredMs);
                // 原声文案模式里原声有同一段台词，压低到 10% 以内做环境底，避免“双声道叠字/回音”；
                // AI 模式：保留原声氛围开启时，解说时原声压到约 10%，停顿处回弹到 45%（适当压低但不抢旁白）
                if (timedMode && effectiveDuck > 0) effectiveDuck = Math.min(effectiveDuck, 10);
                if (aiTimed && effectiveDuck > 0) effectiveDuck = Math.min(effectiveDuck, 10);
                emitProgress(3, 69, useAi ? "正在把 AI 解说按对应画面的时间点对齐配音与画面…" : "正在按原视频时间轴对齐配音与画面…");
            } else {
                // 交叉式解说：段间留白 2.2 秒（原声恢复），普通模式维持 160ms
                narr = AudioMixer.buildNarration(segs, vertical, desiredMs, clipDurMs,
                        autoGapMs, crossStyle ? 200 : 140, crossStyle ? 650 : 450);
                emitProgress(3, 69, crossStyle ? "正在交叉式混音：旁白与原声交替出现…" : "正在混合旁白与原声氛围…");
            }
            if (narr.totalMs > 900000) throw new JobError("解说时长过长，请缩短目标时长后重试");
            // 字幕模式：显示解说字幕 / 不显示文案 / 同步视频原文字幕
            List<AudioMixer.Cue> displayCues;
            if ("none".equals(captionMode)) {
                displayCues = new ArrayList<>();
            } else if ("source".equals(captionMode)) {
                displayCues = timedSegments.isEmpty() ? narr.cues : buildSourceCues(timedSegments, vertical);
            } else {
                displayCues = narr.cues;
            }
            boolean dynamicDuck = crossStyle && effectiveDuck > 0;
            AudioMixer.CancelCheck ac = new AudioMixer.CancelCheck() {
                @Override public boolean isCancelled() { return cancelled; }
            };
            File audioFile = new File(workDir, "audio.m4a");
            int restorePct = aiTimed ? 45 : 82;
            AudioMixer.mixToM4a(source, narr.stereo, effectiveDuck, audioFile, ac, dynamicDuck, restorePct);
            checkCancelled();

            int canvasW, canvasH;
            if (sourceLayout) {
                int[] dim = fitSourceCanvas(srcDispW, srcDispH);
                canvasW = dim[0];
                canvasH = dim[1];
            } else {
                canvasW = vertical ? 1080 : 1920;
                canvasH = vertical ? 1920 : 1080;
            }
            final int outW = canvasW;
            final int outH = canvasH;
            emitProgress(3, 71, "正在识别原片对话字幕位置，让解说文案精准压在原文字幕上…");
            float capCenterFrac = 0f;
            float capBandHeightFrac = 0f;
            try {
                CaptionLocator.BandInfo bi = CaptionLocator.detectBand(source, analyzeDurMs);
                if (bi != null) {
                    capCenterFrac = bi.center;
                    capBandHeightFrac = bi.height;
                }
            } catch (Throwable ignored) {}
            if (capCenterFrac > 0f) {
                emitProgress(3, 73, "已定位原片台词位置，正在把解说字幕对齐覆盖到原文字幕上…");
            } else {
                emitProgress(3, 73, "正在渲染画面、字幕与标题卡…");
            }
            File videoOnly = new File(workDir, "video_only.mp4");
            VideoComposer.Options opt = new VideoComposer.Options();
            opt.source = source;
            opt.outVideo = videoOnly;
            opt.outW = outW;
            opt.outH = outH;
            opt.vertical = vertical;
            opt.totalMs = narr.totalMs;
            opt.title = title;
            opt.cues = displayCues;
            opt.captionCenterFrac = capCenterFrac;
            opt.captionBandHeightFrac = capBandHeightFrac;
            VideoComposer.CancelCheck vcc = new VideoComposer.CancelCheck() {
                @Override public void check() throws Exception { checkCancelled(); }
            };
            VideoComposer.Progress vp = new VideoComposer.Progress() {
                @Override public void onProgress(int percent, String message) {
                    int overall = 73 + (int) Math.round(percent * 0.22);
                    emitProgress(3, overall, message);
                }
            };
            VideoComposer.compose(opt, vp, vcc);
            checkCancelled();

            // ---------- 阶段 4：封装 + 入库
            emitProgress(4, 96, "正在封装最终成片…");
            File finalTmp = new File(workDir, "final.mp4");
            AudioMixer.mux(videoOnly, audioFile, finalTmp);
            checkCancelled();

            final long now = System.currentTimeMillis();
            VideoItem item = new VideoItem();
            item.id = "ft" + now + "_" + (int) (Math.random() * 900 + 100);
            item.title = title;
            item.style = ScriptEngine.styleName(scriptStyle);
            item.voice = LocalTts.displayName(usedVoice);
            item.summary = script.optString("summary", "");
            item.sourceScript = script.optString("sourceScript", "");
            item.script = script.optString("script", "");
            JSONArray cueArr = new JSONArray();
            for (AudioMixer.Cue c : displayCues) {
                JSONObject co = new JSONObject();
                co.put("startMs", c.startMs);
                co.put("endMs", c.endMs);
                co.put("text", c.text);
                cueArr.put(co);
            }
            item.subtitles = cueArr.toString();
            item.model = script.optBoolean("aiFallback", false) ? "本地画面智能解说（AI限流自动回退）"
                    : (useAi ? ("AI精准解说 · " + settings.aiModel) : LocalTts.engineName(usedVoice));
            item.resolution = outW + "×" + outH;
            item.ratio = sourceLayout ? ratioLabel(outW, outH) : (vertical ? "9:16" : "16:9");
            item.width = outW;
            item.height = outH;
            item.durationMs = narr.totalMs;
            item.createdAt = now;
            File dest = new File(HistoryStore.videosDir(ctx), "narricut_" + item.id + ".mp4");
            if (!Util.moveOrCopy(finalTmp, dest)) throw new JobError("写入成片文件失败，请检查存储空间");
            item.filePath = dest.getAbsolutePath();
            HistoryStore.fillMediaInfo(ctx, item);
            if (item.durationMs <= 0) item.durationMs = narr.totalMs;
            HistoryStore.add(ctx, item);

            emitProgress(4, 100, "解说成片已生成！");
            JSONObject done = new JSONObject();
            done.put("type", "job_done");
            done.put("item", item.toJson());
            emit(done);
        } catch (Throwable t) {
            String msg = t.getMessage() == null ? "" : t.getMessage();
            if (cancelled || t instanceof VideoApi.CancelledException || t instanceof InterruptedException || "cancelled".equals(msg)) {
                JSONObject ev = new JSONObject();
                try { ev.put("type", "job_cancelled"); ev.put("message", "已取消生成"); } catch (Exception ignored) {}
                emit(ev);
            } else {
                JSONObject ev = new JSONObject();
                try {
                    ev.put("type", "job_error");
                    ev.put("stage", lastEvent == null ? 0 : lastEvent.optInt("stage", 0));
                    ev.put("message", friendlyError(t));
                } catch (Exception ignored) {}
                emit(ev);
            }
        } finally {
            if (sysTts != null) { try { sysTts.release(); } catch (Throwable ignored) {} }
            LocalTts.release();
            try { Util.deleteRecursive(workDir); } catch (Throwable ignored) {}
            GenService.stop(ctx);
            synchronized (lock) { running = false; }
        }
    }

    /** 「跟原片大小」画布：输出分辨率与上传视频显示分辨率一致（最大边超过 1920 时等比缩到 1920，奇数取偶）。 */
    private static int[] fitSourceCanvas(int srcW, int srcH) {
        if (srcW < 16 || srcH < 16) return new int[]{1080, 1920};
        int w = srcW, h = srcH;
        int maxSide = Math.max(w, h);
        if (maxSide > 1920) {
            double scale = 1920.0 / maxSide;
            w = (int) Math.round(w * scale);
            h = (int) Math.round(h * scale);
        }
        w = Math.max(2, w & ~1);
        h = Math.max(2, h & ~1);
        // 常见竖屏/横屏分辨率直接按原片；特别极端的长条比例给个兜底
        if (w > 1920) w = 1920;
        if (h > 1920) h = 1920;
        return new int[]{w, h};
    }

    private static String ratioLabel(int w, int h) {
        int a = Math.max(1, w), b = Math.max(1, h);
        int x = a, y = b;
        while (y != 0) { int t = x % y; x = y; y = t; }
        int g = Math.max(1, x);
        int rw = a / g, rh = b / g;
        if (rw <= 32 && rh <= 32) return rw + ":" + rh;
        return String.format(Locale.US, "%.2f:1", (float) a / b);
    }

    /** 把视频原声识别文案按原时间轴做成字幕（「同步原文字幕」模式用，不依赖旁白是否在说话）。 */
    private static List<AudioMixer.Cue> buildSourceCues(List<SpeechExtractor.Segment> segs, boolean vertical) {
        List<AudioMixer.Cue> cues = new ArrayList<>();
        if (segs == null) return cues;
        int maxChars = 13;
        for (SpeechExtractor.Segment sg : segs) {
            if (sg == null || sg.text == null || sg.text.trim().isEmpty()) continue;
            String text = sg.text.trim();
            List<String> lines = AudioMixer.splitLines(text, maxChars);
            if (lines.isEmpty()) continue;
            long start = Math.max(0, sg.startMs);
            long end = Math.max(start + 300, sg.endMs);
            double totalW = 0;
            int[] lw = new int[lines.size()];
            for (int k = 0; k < lines.size(); k++) {
                lw[k] = Math.max(1, lines.get(k).length());
                totalW += lw[k];
            }
            long acc = 0;
            long prev = start;
            long dur = end - start;
            for (int k = 0; k < lines.size(); k++) {
                acc += lw[k];
                long e = (k == lines.size() - 1) ? end : start + Math.round(dur * (acc / totalW));
                if (e <= prev) e = prev + 1;
                cues.add(new AudioMixer.Cue(prev, e, lines.get(k)));
                prev = e;
            }
        }
        return cues;
    }

    private static String shorten(String s, int max) {
        if (s == null) return "";
        s = s.replace('\n', ' ').trim();
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    // ------------------------------------------------------------------ 配音

    private static final class DialogueBlock {
        long start, end;
        String text;
        int han;
    }

    /** 按中文/字母数字统计有效字符数，过滤纯叹词/噪声。 */
    private static int meaningfulChars(String s) {
        if (s == null) return 0;
        String t = s.trim().replaceAll("[，。！？、；：,.!?;:\\s…—\\-\"'“”‘’（）()【】\\[\\]]", "");
        if (t.matches("^(啊+|嗯+|哦+|噢+|哈+|喂+|哎+|唉+|呀+|吧+|呢+|好+|好的|对|是的|什么|怎么了|救命|不要|谢谢)+$")) return 0;
        return t.length();
    }

    /**
     * 交叉式解说时间线：挑出有价值的关键原声台词块，让它们原声播放（旁白静音），
     * 台词结束停顿后再安排解说；大片密集对白/高潮处减少解说，把声音留给原片。
     * 成功返回 true 并已按保留句重排 texts/starts/ends/segObjs；放不下时返回 false 走普通时间线。
     */
    private static boolean scheduleCrossDialogue(List<JSONObject> segObjs, List<String> texts, List<Long> starts, List<Long> ends,
                                                 List<SpeechExtractor.Segment> dialogue, long targetMs, float charsPerSec) {
        if (dialogue == null || dialogue.isEmpty() || texts.isEmpty()) return false;
        double cps = Math.max(2.5, Math.min(9.0, charsPerSec));
        // 1) 把相邻的原声台词合并成台词块（句间空隙 < 380ms 视为同一句）
        List<SpeechExtractor.Segment> sorted = new ArrayList<>();
        for (SpeechExtractor.Segment sg : dialogue) {
            if (sg != null && sg.text != null && !sg.text.trim().isEmpty() && sg.endMs > sg.startMs) sorted.add(sg);
        }
        java.util.Collections.sort(sorted, new java.util.Comparator<SpeechExtractor.Segment>() {
            @Override public int compare(SpeechExtractor.Segment a, SpeechExtractor.Segment b) { return Long.compare(a.startMs, b.startMs); }
        });
        List<DialogueBlock> blocks = new ArrayList<>();
        for (SpeechExtractor.Segment sg : sorted) {
            long st = Math.max(0L, sg.startMs), en = Math.min(targetMs, Math.max(sg.endMs, sg.startMs + 250L));
            if (st >= targetMs - 300) continue;
            if (!blocks.isEmpty()) {
                DialogueBlock last = blocks.get(blocks.size() - 1);
                if (st - last.end < 380L && en - last.start <= 9500L) {
                    last.end = Math.max(last.end, en);
                    last.text = last.text + " " + sg.text.trim();
                    last.han = meaningfulChars(last.text);
                    continue;
                }
            }
            DialogueBlock b = new DialogueBlock();
            b.start = st; b.end = en; b.text = sg.text.trim(); b.han = meaningfulChars(b.text);
            blocks.add(b);
        }
        // 2) 只保留有价值的关键台词块：
        //    有效字数>=6、时长 0.6~9.5 秒；两句保留台词之间留够 1 句解说的空间（>=4.4s）
        List<DialogueBlock> keptBlocks = new ArrayList<>();
        long lastKeptEnd = -10000;
        for (DialogueBlock b : blocks) {
            long dur = b.end - b.start;
            if (b.han < 6 || dur < 600 || dur > 9500) continue;
            if (b.start < lastKeptEnd + 4400L) continue; // 保证台词后有停顿、还能接上一句解说
            // 如果其它台词原声太密（高潮段落），也少保留几句，把节奏交给原声+解说交替
            keptBlocks.add(b);
            lastKeptEnd = b.end;
        }
        if (keptBlocks.isEmpty()) return false;

        // 3) 生成可供解说插入的空窗：片头、每句关键台词结束+450ms 之后到下一句关键台词前 -350ms、片尾
        List<long[]> windows = new ArrayList<>();
        long cursor = 300L;
        for (DialogueBlock b : keptBlocks) {
            long wEnd = b.start - 350L;
            if (wEnd - cursor >= 950L) windows.add(new long[]{cursor, wEnd});
            cursor = Math.max(cursor, b.end + 450L);
        }
        long tailEnd = targetMs - 350L;
        if (tailEnd - cursor >= 950L) windows.add(new long[]{cursor, tailEnd});
        if (windows.isEmpty()) return false;

        // 4) 把解说句按画面锚点放进空窗里；密集对白/高潮窗口少放或不放
        int n = texts.size();
        long[] anchors = new long[n];
        for (int i = 0; i < n; i++) {
            long a = starts.get(i) == null ? -1L : starts.get(i);
            if (a < 0) a = windows.get(0)[0] + Math.round((double) i * (tailEnd - windows.get(0)[0]) / Math.max(1, n));
            anchors[i] = Math.max(200L, Math.min(targetMs - 400L, a));
        }
        // 预计算每个空窗里的原声密集度（高潮少解说；全程原声播放时解说保持静音）
        double[] coverage = new double[windows.size()];
        for (int w = 0; w < windows.size(); w++) {
            long ws = windows.get(w)[0], we = windows.get(w)[1];
            long cover = 0;
            for (SpeechExtractor.Segment sg : sorted) {
                long s0 = Math.max(ws, sg.startMs), e0 = Math.min(we, sg.endMs);
                if (e0 > s0) cover += (e0 - s0);
            }
            coverage[w] = cover / (double) Math.max(1L, we - ws);
        }
        boolean[] placed = new boolean[n];
        long[] newStart = new long[n];
        long[] newEnd = new long[n];
        int winIdx = 0;
        int placedCount = 0;
        for (int i = 0; i < n; i++) {
            long a = anchors[i];
            while (winIdx < windows.size() - 1 && windows.get(winIdx)[1] < a) winIdx++;
            // 找第一个结束时间不早于锚点的空窗
            int tryW = winIdx;
            while (tryW < windows.size() && windows.get(tryW)[1] < a) tryW++;
            if (tryW >= windows.size()) tryW = windows.size() - 1;
            long ws = windows.get(tryW)[0], we = windows.get(tryW)[1];
            // 计算该窗里已排入解说的末尾
            long usedUntil = ws;
            for (int j = 0; j < i; j++) {
                if (placed[j] && newEnd[j] > usedUntil && newStart[j] >= ws && newStart[j] <= we) usedUntil = Math.max(usedUntil, newEnd[j] + 220L);
            }
            int placedInWin = 0;
            for (int j = 0; j < i; j++) if (placed[j] && newStart[j] >= ws && newStart[j] <= we) placedInWin++;
            int cap = coverage[tryW] >= 0.58 ? 0 : (coverage[tryW] >= 0.40 ? 1 : 2);
            if (placedInWin >= cap) continue;
            long est = Math.max(1100L, Math.min(9000L, Math.round(texts.get(i).length() * 1000.0 / cps)));
            long minDur = Math.max(700L, Math.round(est * 0.78));
            long desired = Math.max(ws, a);
            long st = Math.max(usedUntil, desired);
            if (st + minDur > we) {
                long alt = Math.min(desired, we - minDur);
                if (alt >= usedUntil) st = alt;
                else continue; // 空窗不够，高潮/密集对白处直接少解说
            }
            placed[i] = true;
            newStart[i] = st;
            // 记录该空窗的最晚结束时间：配音若超时也必须在下一段保留台词开始前收住
            newEnd[i] = we;
            placedCount++;
        }
        if (placedCount < 2) return false;

        // 5) 只保留已排入的解说句，回写列表与 JSON
        List<JSONObject> newObjs = new ArrayList<>();
        List<String> newTexts = new ArrayList<>();
        List<Long> newStarts = new ArrayList<>();
        List<Long> newEnds = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (!placed[i]) continue;
            newObjs.add(segObjs.get(i));
            newTexts.add(texts.get(i));
            newStarts.add(newStart[i]);
            newEnds.add(newEnd[i]);
        }
        segObjs.clear(); segObjs.addAll(newObjs);
        texts.clear(); texts.addAll(newTexts);
        starts.clear(); starts.addAll(newStarts);
        ends.clear(); ends.addAll(newEnds);
        return true;
    }

    /** 把 AI 给的画面锚点排成顺滑时间线：锚点尽量不挪动；交叉式解说在句间和每 3 句后留出真实停顿，让原声透口气。 */
    private static void smoothAiTimeline(List<JSONObject> objs, List<String> texts, List<Long> starts, List<Long> ends,
                                         long targetMs, float charsPerSec, boolean crossStyle, String syncMode) {
        int n = texts.size();
        if (n == 0 || targetMs < 2000) return;
        boolean strictMode = "strict".equals(syncMode);
        boolean accurateMode = "accurate".equals(syncMode);
        long normalGap = strictMode ? 320L : (accurateMode ? 480L : 600L);
        long longGap = strictMode ? 1050L : (accurateMode ? 1500L : 1850L);
        long minNormalGap = strictMode ? 180L : (accurateMode ? 220L : 280L);
        long minLongGap = strictMode ? 480L : (accurateMode ? 650L : 750L);
        long maxDrift = strictMode ? 280L : (accurateMode ? 950L : Long.MAX_VALUE);
        double cps = Math.max(2.5, Math.min(9.0, charsPerSec));
        long[] anchor = new long[n];
        for (int i = 0; i < n; i++) {
            long a = starts.get(i) == null ? -1L : starts.get(i);
            anchor[i] = a >= 0 ? a : -1L;
        }
        boolean anyKnown = false;
        for (long a : anchor) if (a >= 0) { anyKnown = true; break; }
        if (!anyKnown) {
            for (int i = 0; i < n; i++) anchor[i] = 900 + Math.round((targetMs - 2500.0) * i / Math.max(1, n));
        } else {
            int prev = -1;
            for (int i = 0; i < n; i++) {
                if (anchor[i] >= 0) { prev = i; continue; }
                int next = i + 1;
                while (next < n && anchor[next] < 0) next++;
                if (prev >= 0 && next < n) anchor[i] = anchor[prev] + Math.round((anchor[next] - anchor[prev]) * (double) (i - prev) / (next - prev));
                else if (prev >= 0) anchor[i] = anchor[prev] + 2500L * (i - prev);
                else anchor[i] = Math.max(400, anchor[next] - 2500L * (next - i));
            }
        }
        for (int i = 0; i < n; i++) {
            long a = Math.max(350L, Math.min(targetMs - 700L, anchor[i]));
            if (i > 0 && a < anchor[i - 1]) a = anchor[i - 1];
            anchor[i] = a;
        }
        // 同一帧/相邻 1.8 秒内挤着的多句，摊到下一个锚点之前
        long[] spread = new long[n];
        int i = 0;
        while (i < n) {
            int j = i;
            long base = anchor[i];
            while (j + 1 < n && anchor[j + 1] - base <= 1800L) j++;
            long next = (j + 1 < n) ? anchor[j + 1] : targetMs;
            int k = j - i + 1;
            long span = Math.max(0L, next - base);
            for (int m = 0; m < k; m++) spread[i + m] = base + Math.round(span * m / (double) k);
            i = j + 1;
        }
        // 自然朗读时长估计
        long[] est = new long[n];
        long totalEst = 0;
        for (int k = 0; k < n; k++) {
            long e = Math.round(texts.get(k).length() * 1000.0 / cps);
            if (e < 1300) e = 1300;
            if (e > 9000) e = 9000;
            est[k] = e;
            totalEst += e;
        }
        long cursor = Math.min(spread[0], 700L);
        if (cursor < 350L) cursor = 350L;
        long limitEnd = targetMs - 350L;
        long avail = Math.max(1000L, limitEnd - cursor);
        // 交叉式停顿：普通句间 0.6s，每说完 3 句留 1.8s 给原声/音乐
        long[] gaps = new long[Math.max(0, n - 1)];
        long totalGap = 0;
        for (int k = 0; k + 1 < n; k++) {
            gaps[k] = crossStyle ? ((k % 3 == 2) ? longGap : normalGap) : 160L;
            totalGap += gaps[k];
        }
        double scale = 1.0;
        if (totalEst + totalGap > avail) {
            // 先压缩停顿（最多压到每 3 句 750ms、普通 280ms）
            long budgetGap = Math.max(0L, avail - totalEst);
            if (totalGap > 0 && budgetGap < totalGap) {
                double gf = Math.max(0.35, (double) budgetGap / totalGap);
                totalGap = 0;
                for (int k = 0; k + 1 < n; k++) {
                    long base = crossStyle ? ((k % 3 == 2) ? longGap : normalGap) : 160L;
                    long minG = crossStyle ? ((k % 3 == 2) ? minLongGap : minNormalGap) : 90L;
                    gaps[k] = Math.max(minG, Math.round(base * gf));
                    totalGap += gaps[k];
                }
            }
            if (totalEst + totalGap > avail) {
                double budget = Math.max(1000L, avail - totalGap);
                scale = Math.max(0.68, Math.min(1.0, budget / (double) Math.max(1, totalEst)));
            }
        }
        long[] plan = new long[n];
        for (int k = 0; k < n; k++) plan[k] = Math.max(900L, Math.round(est[k] * scale));
        long[] s = new long[n];
        s[0] = cursor;
        for (int k = 1; k < n; k++) {
            long earliest = s[k - 1] + plan[k - 1] + gaps[k - 1];
            long want = Math.max(spread[k], earliest);
            // 精准/严格模式：宁可让上一句稍微提速，也不让这句明显偏离画面锚点
            if (maxDrift != Long.MAX_VALUE && earliest > spread[k] + maxDrift) {
                want = spread[k] + maxDrift;
            }
            if (want < s[k - 1] + 450L) want = s[k - 1] + 450L;
            s[k] = want;
        }
        if (s[n - 1] + est[n - 1] > limitEnd) {
            s[n - 1] = Math.max(cursor, Math.min(s[n - 1], limitEnd - est[n - 1]));
            for (int k = n - 2; k >= 0; k--) {
                s[k] = Math.min(s[k], s[k + 1] - plan[k] - gaps[k]);
            }
            if (s[0] < cursor) {
                // 仍放不下：忽略锚点，保留紧凑交叉停顿从头铺
                long tightGapTotal = 0;
                for (int k = 0; k + 1 < n; k++) {
                    gaps[k] = crossStyle ? ((k % 3 == 2) ? (strictMode ? 420L : 700L) : (strictMode ? 160L : 220L)) : 80L;
                    tightGapTotal += gaps[k];
                }
                double sc2 = Math.min(1.0, Math.max(0.64, (avail - tightGapTotal) / (double) Math.max(1, totalEst)));
                for (int k = 0; k < n; k++) plan[k] = Math.max(850L, Math.round(est[k] * sc2));
                s[0] = cursor;
                for (int k = 1; k < n; k++) s[k] = s[k - 1] + plan[k - 1] + gaps[k - 1];
            }
        }
        long prevStored = -1;
        for (int k = 0; k < n; k++) {
            long st = Math.max(250L, Math.min(targetMs - 400L, s[k]));
            st = Math.round(st / 10.0) * 10L;
            if (prevStored >= 0 && st < prevStored + 600L) st = prevStored + 600L;
            long en = st + est[k];
            if (k + 1 < n) en = Math.min(en, Math.max(st + 800L, s[k + 1] - 40L));
            starts.set(k, st);
            ends.set(k, en);
            prevStored = st;
            JSONObject so = objs.get(k);
            try { so.put("startMs", st); so.put("endMs", en); } catch (Exception ignored) {}
        }
    }

    /** 统一每句配音的响度（清晰人声），避免在线音色偏小、被原片盖住。 */
    private static void normalizeSegsLoudness(List<AudioMixer.SegAudio> segs) {
        if (segs == null) return;
        for (AudioMixer.SegAudio s : segs) {
            if (s == null || s.mono == null || s.mono.length < 200) continue;
            double sum = 0; int cnt = 0; int peak = 0;
            for (short v : s.mono) {
                int a = Math.abs(v);
                if (a > 260) { sum += (double) v * v; cnt++; }
                if (a > peak) peak = a;
            }
            if (cnt < 100 || peak <= 0) continue;
            double rms = Math.sqrt(sum / cnt) / 32768.0;
            double gain = 0.155 / Math.max(0.0001, rms);
            double maxGain = 0.94 * 32768.0 / peak;
            if (gain > maxGain) gain = maxGain;
            if (gain > 2.9) gain = 2.9;
            if (gain < 0.75) gain = 0.75;
            if (Math.abs(gain - 1.0) < 0.04) continue;
            for (int i = 0; i < s.mono.length; i++) {
                int v = (int) Math.round(s.mono[i] * gain);
                if (v > 32767) v = 32767;
                if (v < -32768) v = -32768;
                s.mono[i] = (short) v;
            }
        }
    }

    /** 去掉 TTS 开头/结尾的多余静音，只保留少量自然气口，让每句解说的起止更贴合画面、不拖尾。 */
    private static short[] trimSilence(short[] pcm, int sr) {
        if (pcm == null || pcm.length < 200 || sr <= 0) return pcm;
        int th = 150;
        int a = 0, b = pcm.length - 1;
        while (a < b && Math.abs(pcm[a]) < th) a++;
        while (b > a && Math.abs(pcm[b]) < th) b--;
        if (b <= a) return pcm;
        int lead = (int) (sr * 0.03);
        int tail = (int) (sr * 0.06);
        int from = Math.max(0, a - lead);
        int to = Math.min(pcm.length - 1, b + tail);
        if (to - from + 1 >= (int) (pcm.length * 0.97)) return pcm;
        return java.util.Arrays.copyOfRange(pcm, from, to + 1);
    }

    /** 合成后按实际音频时长校验：如果这一句超过了对应画面窗口，就适度提一点速重合成一次，防止压到下一句/下一个镜头。 */
    private static float fitSpeedForSlot(long durMs, long slotMs, float sp, float maxSpeed) {
        if (slotMs <= 0 || durMs <= slotMs) return sp;
        float need = sp * (float) durMs / (slotMs * 0.96f);
        float ns = Math.min(maxSpeed, need);
        return ns > sp * 1.02f ? ns : sp;
    }

    private List<AudioMixer.SegAudio> synthesizeNeural(final String voice, List<String> texts, List<Long> starts,
                                                      List<Float> segSpeeds, List<Long> slots, float maxSpeed,
                                                      float speed, File dir) throws Exception {
        List<AudioMixer.SegAudio> out = new ArrayList<>();
        int total = texts.size();
        for (int i = 0; i < total; i++) {
            checkCancelled();
            final int base = 43 + (int) Math.round(22.0 * i / total);
            emitProgress(2, base, "正在用「" + LocalTts.displayName(voice) + "」合成配音 " + (i + 1) + "/" + total + "…");
            float sp = (segSpeeds != null && i < segSpeeds.size() && segSpeeds.get(i) != null) ? segSpeeds.get(i) : speed;
            long slot = (slots != null && i < slots.size() && slots.get(i) != null) ? slots.get(i) : -1L;
            TtsSynthesizer.WavPcm w;
            try {
                w = LocalTts.synthesize(ctx, voice, texts.get(i), sp, null);
            } catch (Exception e) {
                if (cancelled) throw new VideoApi.CancelledException();
                throw e;
            }
            if (w.samples == null || w.samples.length == 0) throw new JobError("本地配音返回空音频");
            short[] mono = trimSilence(w.samples, w.sampleRate);
            int pcmSr = w.sampleRate;
            if (slot > 0 && pcmSr > 0) {
                long durMs = mono.length * 1000L / pcmSr;
                float sp2 = fitSpeedForSlot(durMs, slot, sp, maxSpeed);
                if (sp2 > sp) {
                    try {
                        TtsSynthesizer.WavPcm w2 = LocalTts.synthesize(ctx, voice, texts.get(i), sp2, null);
                        if (w2.samples != null && w2.samples.length > 0) {
                            pcmSr = w2.sampleRate;
                            mono = trimSilence(w2.samples, pcmSr);
                        }
                    } catch (Exception ignored) {}
                }
            }
            AudioMixer.SegAudio s = new AudioMixer.SegAudio();
            s.mono = mono;
            s.sampleRate = pcmSr;
            s.text = texts.get(i);
            s.startMs = (starts != null && i < starts.size() && starts.get(i) != null) ? starts.get(i) : -1L;
            out.add(s);
        }
        return out;
    }

    private List<AudioMixer.SegAudio> synthesizeOnline(final String voice, List<String> texts, List<Long> starts,
                                                       List<Float> segSpeeds, List<Long> slots, float maxSpeed,
                                                       float speed, File dir) throws Exception {
        List<AudioMixer.SegAudio> out = new ArrayList<>();
        int total = texts.size();
        for (int i = 0; i < total; i++) {
            checkCancelled();
            final int base = 43 + (int) Math.round(22.0 * i / total);
            emitProgress(2, base, "正在联网合成「" + LocalTts.displayName(voice) + "」配音 " + (i + 1) + "/" + total + "…");
            String text = texts.get(i);
            float sp = (segSpeeds != null && i < segSpeeds.size() && segSpeeds.get(i) != null) ? segSpeeds.get(i) : speed;
            long slot = (slots != null && i < slots.size() && slots.get(i) != null) ? slots.get(i) : -1L;
            TtsSynthesizer.WavPcm w = EdgeTts.synthesize(dir, voice, text, sp);
            if (w.samples == null || w.samples.length == 0) throw new JobError("在线配音返回空音频");
            short[] mono = trimSilence(w.samples, w.sampleRate);
            int pcmSr = w.sampleRate;
            if (slot > 0 && pcmSr > 0) {
                long durMs = mono.length * 1000L / pcmSr;
                float sp2 = fitSpeedForSlot(durMs, slot, sp, maxSpeed);
                if (sp2 > sp) {
                    try {
                        TtsSynthesizer.WavPcm w2 = EdgeTts.synthesize(dir, voice, text, sp2);
                        if (w2.samples != null && w2.samples.length > 0) {
                            pcmSr = w2.sampleRate;
                            mono = trimSilence(w2.samples, pcmSr);
                        }
                    } catch (Exception ignored) {}
                }
            }
            AudioMixer.SegAudio s = new AudioMixer.SegAudio();
            s.mono = mono;
            s.sampleRate = pcmSr;
            s.text = text;
            s.startMs = (starts != null && i < starts.size() && starts.get(i) != null) ? starts.get(i) : -1L;
            out.add(s);
        }
        return out;
    }

    private List<AudioMixer.SegAudio> synthesizeSystem(TtsSynthesizer tts, List<String> texts, List<Long> starts,
                                                       List<Float> segSpeeds, List<Long> slots, float maxSpeed,
                                                       float speed, File dir) throws Exception {
        List<AudioMixer.SegAudio> out = new ArrayList<>();
        int total = texts.size();
        for (int i = 0; i < total; i++) {
            checkCancelled();
            emitProgress(2, 43 + (int) Math.round(22.0 * i / total), "正在合成系统配音 " + (i + 1) + "/" + total + "…");
            String text = texts.get(i);
            float sp = (segSpeeds != null && i < segSpeeds.size() && segSpeeds.get(i) != null) ? segSpeeds.get(i) : speed;
            long slot = (slots != null && i < slots.size() && slots.get(i) != null) ? slots.get(i) : -1L;
            TtsSynthesizer.WavPcm w = tts.synthesizeLong(text, dir, sp);
            if (w.samples == null || w.samples.length == 0) throw new JobError("系统配音返回空音频");
            short[] mono = trimSilence(w.samples, w.sampleRate);
            int pcmSr = w.sampleRate;
            if (slot > 0 && pcmSr > 0) {
                long durMs = mono.length * 1000L / pcmSr;
                float sp2 = fitSpeedForSlot(durMs, slot, sp, maxSpeed);
                if (sp2 > sp) {
                    try {
                        TtsSynthesizer.WavPcm w2 = tts.synthesizeLong(text, dir, sp2);
                        if (w2.samples != null && w2.samples.length > 0) {
                            pcmSr = w2.sampleRate;
                            mono = trimSilence(w2.samples, pcmSr);
                        }
                    } catch (Exception ignored) {}
                }
            }
            AudioMixer.SegAudio s = new AudioMixer.SegAudio();
            s.mono = mono;
            s.sampleRate = pcmSr;
            s.text = text;
            s.startMs = (starts != null && i < starts.size() && starts.get(i) != null) ? starts.get(i) : -1L;
            out.add(s);
        }
        return out;
    }

    // ------------------------------------------------------------------ 错误美化

    private String friendlyError(Throwable t) {
        if (t instanceof OutOfMemoryError) return "手机内存不足，请关闭其他应用，或换一段更短的视频 / 选择 30~60 秒成片再试";
        if (t instanceof VideoApi.ApiException) {
            VideoApi.ApiException ae = (VideoApi.ApiException) t;
            if (ae.httpStatus == 401) return "AI 精准解说失败：API Key 无效或已过期（401），请到「设置」检查";
            if (ae.httpStatus == 403) return "AI 精准解说失败：没有权限或额度不足（403）：" + shorten(ae.getMessage(), 60);
            if (ae.httpStatus == 404) return "AI 精准解说失败：接口不存在（404），请检查 Base URL 和模型名称";
            if (ae.httpStatus == 429) return "AI 精准解说失败：请求太频繁或额度不足（429）：" + shorten(ae.getMessage(), 50) + "。请等 1 分钟左右再试，或在「设置」换用 glm-4.6v-flash";
            return "AI 精准解说失败：" + shorten(ae.getMessage(), 80);
        }
        String m = t.getMessage();
        if (m == null || m.trim().isEmpty()) return "生成失败，请重试";
        return m;
    }
}
