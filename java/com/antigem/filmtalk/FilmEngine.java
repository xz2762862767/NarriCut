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
        if (ScriptEngine.STYLE_FUNNY.equals(s) || ScriptEngine.STYLE_HYPE.equals(s)
                || ScriptEngine.STYLE_WARM.equals(s) || ScriptEngine.STYLE_SCIENCE.equals(s)
                || ScriptEngine.STYLE_SWEET.equals(s) || ScriptEngine.STYLE_LIST.equals(s)) return s;
        return ScriptEngine.STYLE_SUSPENSE;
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
            String style = normStyle(plan.optString("style", ScriptEngine.STYLE_SUSPENSE));
            boolean vertical = !"landscape".equals(plan.optString("layout", "vertical"));
            int targetSecOpt = plan.optInt("durationSec", 0);
            float speed = (float) plan.optDouble("speed", 1.0);
            if (speed < 0.7f) speed = 0.75f;
            if (speed > 1.45f) speed = 1.3f;
            String voice = LocalTts.normalizeVoice(plan.optString("voice", LocalTts.VOICE_MELO));
            int duckPct = plan.has("duckPct") ? plan.optInt("duckPct", 28) : 28;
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

            // 探测源视频时长 / 分辨率
            long clipDurMs = 0L;
            MediaMetadataRetriever mmr = new MediaMetadataRetriever();
            try {
                mmr.setDataSource(source.getAbsolutePath());
                String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (d != null) clipDurMs = Long.parseLong(d);
            } catch (Throwable ignored) {
            } finally {
                try { mmr.release(); } catch (Throwable ignored) {}
            }
            if (clipDurMs > 0 && clipDurMs < 2500) throw new JobError("片段太短了，请上传至少 3 秒的视频");

            final int MAX_SEC = 180;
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
                emitProgress(0, 8, "AI 精准解说模式：跳过本地识别，将抽取画面帧交给视觉模型理解画面…");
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
            final boolean timedMode = denseSpeech && targetSec > 25;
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
                            : ("配音引擎不可用：内置神经网络配音失败（" + shorten(fallbackReason, 40) + "），系统语音也不可用（" + shorten(m, 30) + "）"));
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
                int fc = Math.max(8, Math.min(12, Math.round(targetSec / 5f)));
                VideoApi.CancelCheck aiCancel = new VideoApi.CancelCheck() {
                    @Override public boolean isCancelled() { return cancelled; }
                };
                List<FrameExtractor.Frame> aiFrames = FrameExtractor.extract(source, analyzeDurMs, fc, 768, null, new FrameExtractor.CancelCheck() {
                    @Override public void check() throws Exception { checkCancelled(); }
                });
                script = ScriptEngine.generateWithAi(settings, aiFrames, targetSec, scriptStyle, hint, aiCancel);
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
            List<Float> segSpeeds = new ArrayList<>();
            boolean isTimed = script.optBoolean("timed", false);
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
                            // 原声文案模式：按这一句在原视频里占用的时长，微调这一句的配音语速，让它正好落在原时间窗口内
                            float segSpeed = speed;
                            if (isTimed && st >= 0 && en > st && charsPerSec > 2.5f) {
                                float estSec = v.length() / charsPerSec;
                                float slotSec = Math.max(0.7f, (en - st) / 1000f);
                                segSpeed = speed * (estSec / slotSec);
                                if (segSpeed < 0.78f) segSpeed = 0.78f;
                                if (segSpeed > 1.48f) segSpeed = 1.48f;
                            }
                            segSpeeds.add(segSpeed);
                        }
                    }
                }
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
                    segs = synthesizeNeural(chosenVoice, texts, starts, segSpeeds, speed, workDir);
                } catch (Exception e) {
                    if (cancelled || e instanceof VideoApi.CancelledException || e instanceof InterruptedException) throw e;
                    fallbackReason = "内置配音合成失败：" + (e.getMessage() == null ? "未知错误" : e.getMessage());
                    segs = null;
                    LocalTts.release();
                }
            }
            if (segs == null) {
                checkCancelled();
                try {
                    if (sysTts == null) sysTts = new TtsSynthesizer(ctx);
                    if (LocalTts.isNeural(chosenVoice)) {
                        emitProgress(2, 43, "内置神经网络配音不可用，已自动改用系统语音（" + shorten(fallbackReason, 28) + "）");
                    } else if (!fallbackReason.isEmpty()) {
                        emitProgress(2, 43, "已使用系统语音配音（" + shorten(fallbackReason, 28) + "）");
                    } else {
                        emitProgress(2, 43, "正在用手机系统语音合成解说配音…");
                    }
                    segs = synthesizeSystem(sysTts, texts, starts, segSpeeds, speed, workDir);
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
            emitProgress(2, 67, "解说配音已合成（" + LocalTts.displayName(usedVoice) + "）");

            // ---------- 阶段 3：时间线 + 混音 + 渲染
            final long desiredMs = targetSec * 1000L;
            AudioMixer.Narration narr;
            int effectiveDuck = duckPct;
            boolean useTimedLayout = timedMode || (useAi && isTimed);
            if (useTimedLayout) {
                // AI 精准解说 / 原声文案都带时间戳：每句旁白按它对应的原视频时间点落位，画面说到哪、解说就同步到哪
                narr = AudioMixer.buildNarrationTimed(segs, vertical, desiredMs);
                // 原声文案模式里原声有同一段台词，压低到 10% 以内做环境底，避免“双声道叠字/回音”；AI 模式保持用户设置的原声比例
                if (timedMode && effectiveDuck > 0) effectiveDuck = Math.min(effectiveDuck, 10);
                emitProgress(3, 69, useAi ? "正在把 AI 解说按对应画面的时间点对齐配音与画面…" : "正在按原视频时间轴对齐配音与画面…");
            } else {
                // 交叉式解说：段间留白 2.2 秒（原声恢复），普通模式维持 160ms
                narr = AudioMixer.buildNarration(segs, vertical, desiredMs, clipDurMs,
                        autoGapMs, crossStyle ? 200 : 140, crossStyle ? 650 : 450);
                emitProgress(3, 69, crossStyle ? "正在交叉式混音：旁白与原声交替出现…" : "正在混合旁白与原声氛围…");
            }
            if (narr.totalMs > 360000) throw new JobError("解说时长过长，请缩短目标时长后重试");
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
            AudioMixer.mixToM4a(source, narr.stereo, effectiveDuck, audioFile, ac, dynamicDuck);
            checkCancelled();

            final int outW = vertical ? 1080 : 1920;
            final int outH = vertical ? 1920 : 1080;
            emitProgress(3, 73, "正在渲染画面、字幕与标题卡…");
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
            item.model = useAi ? ("AI精准解说 · " + settings.aiModel) : LocalTts.engineName(usedVoice);
            item.resolution = outW + "×" + outH;
            item.ratio = vertical ? "9:16" : "16:9";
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

    /** 把视频原声识别文案按原时间轴做成字幕（「同步原文字幕」模式用，不依赖旁白是否在说话）。 */
    private static List<AudioMixer.Cue> buildSourceCues(List<SpeechExtractor.Segment> segs, boolean vertical) {
        List<AudioMixer.Cue> cues = new ArrayList<>();
        if (segs == null) return cues;
        int maxChars = vertical ? 13 : 20;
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

    private List<AudioMixer.SegAudio> synthesizeNeural(final String voice, List<String> texts, List<Long> starts, List<Float> segSpeeds, float speed, File dir) throws Exception {
        List<AudioMixer.SegAudio> out = new ArrayList<>();
        int total = texts.size();
        for (int i = 0; i < total; i++) {
            checkCancelled();
            final int base = 43 + (int) Math.round(22.0 * i / total);
            emitProgress(2, base, "正在用「" + LocalTts.displayName(voice) + "」合成配音 " + (i + 1) + "/" + total + "…");
            TtsSynthesizer.WavPcm w;
            try {
                float sp = (segSpeeds != null && i < segSpeeds.size() && segSpeeds.get(i) != null) ? segSpeeds.get(i) : speed;
                w = LocalTts.synthesize(ctx, voice, texts.get(i), sp, null);
            } catch (Exception e) {
                if (cancelled) throw new VideoApi.CancelledException();
                throw e;
            }
            if (w.samples == null || w.samples.length == 0) throw new JobError("本地配音返回空音频");
            AudioMixer.SegAudio s = new AudioMixer.SegAudio();
            s.mono = w.samples;
            s.sampleRate = w.sampleRate;
            s.text = texts.get(i);
            s.startMs = (starts != null && i < starts.size() && starts.get(i) != null) ? starts.get(i) : -1L;
            out.add(s);
        }
        return out;
    }

    private List<AudioMixer.SegAudio> synthesizeSystem(TtsSynthesizer tts, List<String> texts, List<Long> starts, List<Float> segSpeeds, float speed, File dir) throws Exception {
        List<AudioMixer.SegAudio> out = new ArrayList<>();
        int total = texts.size();
        for (int i = 0; i < total; i++) {
            checkCancelled();
            emitProgress(2, 43 + (int) Math.round(22.0 * i / total), "正在合成系统配音 " + (i + 1) + "/" + total + "…");
            String text = texts.get(i);
            float sp = (segSpeeds != null && i < segSpeeds.size() && segSpeeds.get(i) != null) ? segSpeeds.get(i) : speed;
            TtsSynthesizer.WavPcm w = tts.synthesizeLong(text, dir, sp);
            if (w.samples == null || w.samples.length == 0) throw new JobError("系统配音返回空音频");
            AudioMixer.SegAudio s = new AudioMixer.SegAudio();
            s.mono = w.samples;
            s.sampleRate = w.sampleRate;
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
            if (ae.httpStatus == 429) return "AI 精准解说失败：请求太频繁或额度不足（429），请稍后再试";
            return "AI 精准解说失败：" + shorten(ae.getMessage(), 80);
        }
        String m = t.getMessage();
        if (m == null || m.trim().isEmpty()) return "生成失败，请重试";
        return m;
    }
}
