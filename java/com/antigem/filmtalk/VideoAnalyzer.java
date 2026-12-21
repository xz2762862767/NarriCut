package com.antigem.filmtalk;

import android.graphics.Bitmap;
import android.graphics.PointF;
import android.media.FaceDetector;
import android.media.MediaMetadataRetriever;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 纯本地视频分析器（不联网、不调用任何大模型）：
 * 等间隔抽帧 → 计算亮度 / 饱和度 / 冷暖 / 画面细节 / 帧间变化 / 肤色占比 →
 * FaceDetector 本地人脸检测 → 解码音频计算响度包络 → 归并成若干“节拍”，
 * 为本地文案引擎提供真实可解释的画面与声音依据。
 */
public final class VideoAnalyzer {
    private VideoAnalyzer() {}

    public interface Progress {
        void onProgress(int done, int total, String message);
    }

    public interface CancelCheck {
        void check() throws Exception;
    }

    public static final class Beat {
        public long startMs;
        public long endMs;
        public float brightness;
        public float colorfulness;
        public float warmth;
        public float detail;
        public float motion;      // 帧间变化（0..1）
        public float motionPeak;
        public float skin;
        public float sky;
        public float green;
        public float neutral;
        public float vertRatio;
        public boolean city;      // 高楼 / 城市天际线
        public boolean crowd;     // 人海 / 人群
        public boolean nature;    // 草木 / 自然场景
        public boolean snow;      // 白雪 / 明亮低饱和冬日场景
        public float audio;       // 该节拍平均响度（0..1）
        public float audioPeak;
        public float score;       // 高能程度（0..1）
        public int faces;         // 该节拍检测到的最大人脸数
        public int faceFrames;
        public float faceRatio;   // 最大人脸面积占比
        public boolean cut;       // 节拍内是否有明显场景切换
        public boolean highlight;
        public long highlightMs;

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("startMs", startMs);
                o.put("endMs", endMs);
                o.put("faces", faces);
                o.put("faceFrames", faceFrames);
                o.put("cut", cut);
                o.put("highlight", highlight);
                o.put("score", round2(score));
                o.put("motion", round2(motion));
                o.put("audio", round2(audio));
                o.put("brightness", round2(brightness));
                o.put("colorfulness", round2(colorfulness));
                o.put("warmth", round2(warmth));
                o.put("detail", round2(detail));
                o.put("skin", round2(skin));
                o.put("city", city);
                o.put("crowd", crowd);
                o.put("nature", nature);
                o.put("snow", snow);
            } catch (Exception ignored) {}
            return o;
        }
    }

    public static final class Result {
        public long durationMs;
        public int width;
        public int height;
        public int sampleFrames;
        public int faceFrames;
        public int totalFaces;
        public int sceneCuts;
        public int highlights;
        public boolean hasAudio;
        public float avgBrightness;
        public float avgMotion;
        public float avgColorfulness;
        public float avgAudio;
        public List<Beat> beats = new ArrayList<>();
        public List<Long> highlightTimesMs = new ArrayList<>();

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("durationMs", durationMs);
                o.put("width", width);
                o.put("height", height);
                o.put("sampleFrames", sampleFrames);
                o.put("faceFrames", faceFrames);
                o.put("totalFaces", totalFaces);
                o.put("sceneCuts", sceneCuts);
                o.put("highlights", highlights);
                o.put("hasAudio", hasAudio);
                o.put("avgBrightness", round2(avgBrightness));
                o.put("avgMotion", round2(avgMotion));
                o.put("avgColorfulness", round2(avgColorfulness));
                o.put("avgAudio", round2(avgAudio));
                JSONArray ha = new JSONArray();
                for (Long t : highlightTimesMs) ha.put(t == null ? 0 : t.longValue());
                o.put("highlightTimesMs", ha);
                JSONArray ba = new JSONArray();
                for (Beat b : beats) ba.put(b.toJson());
                o.put("beats", ba);
            } catch (Exception ignored) {}
            return o;
        }
    }

    private static final class Sample {
        long timeMs;
        float brightness;
        float colorfulness;
        float warmth;
        float detail;
        float skin;
        float sky;
        float green;
        float neutral;
        float change;
        float vertRatio;
        float audio;
        float score;
        int faces;
        float faceRatio;
        boolean cut;
        float[] grid;
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private static float round2(float v) {
        return Math.round(v * 100f) / 100f;
    }

    /**
     * @param wantedBeats 期望切分的解说节拍数（与文案段数一致）
     */
    public static Result analyze(File source, long durMs, int wantedBeats, Progress cb, CancelCheck cancel) throws Exception {
        Result res = new Result();
        if (source == null || !source.exists()) throw new Exception("源视频不存在");
        if (cancel != null) cancel.check();

        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        int width = 0, height = 0;
        long realDur = durMs;
        try {
            mmr.setDataSource(source.getAbsolutePath());
            if (realDur <= 0) {
                String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (d != null) try { realDur = Long.parseLong(d); } catch (Exception ignored) {}
            }
            int w = 0, h = 0, rot = 0;
            try { String s = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH); if (s != null) w = Integer.parseInt(s); } catch (Throwable ignored) {}
            try { String s = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT); if (s != null) h = Integer.parseInt(s); } catch (Throwable ignored) {}
            try { String s = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION); if (s != null) rot = Integer.parseInt(s); } catch (Throwable ignored) {}
            if (rot == 90 || rot == 270) { int t = w; w = h; h = t; }
            width = w;
            height = h;
        } catch (Throwable ignored) {
        }
        try { mmr.release(); } catch (Throwable ignored) {}
        if (realDur <= 0) realDur = Math.max(3000, wantedBeats * 5000L);
        res.durationMs = realDur;
        res.width = width;
        res.height = height;
        final long dur = realDur;
        final int beatCount = Math.max(2, Math.min(48, wantedBeats));

        // ---------------- 音频响度包络（10Hz）
        if (cb != null) cb.onProgress(0, 100, "正在分析原声节奏与响度…");
        float[] env = null;
        float audioRef = 0.1f;
        try {
            if (cancel != null) cancel.check();
            AudioMixer.Pcm pcm = AudioMixer.decodeAudio(source, dur + 300);
            if (pcm != null && pcm.samples != null && pcm.samples.length > 0) {
                int ch = Math.max(1, pcm.channels);
                int sr = Math.max(8000, pcm.sampleRate);
                int win = Math.max(1, sr / 10);
                int frames = pcm.samples.length / ch;
                int nWin = Math.min(1800, Math.max(1, frames / win + 1));
                env = new float[nWin];
                int idx = 0;
                for (int w = 0; w < nWin; w++) {
                    int end = Math.min(frames, (w + 1) * win);
                    double sum = 0;
                    int cnt = 0;
                    while (idx < end) {
                        int base = idx * ch;
                        for (int c = 0; c < ch && base + c < pcm.samples.length; c++) {
                            float v = pcm.samples[base + c] / 32768f;
                            sum += v * v;
                            cnt++;
                        }
                        idx++;
                    }
                    env[w] = cnt == 0 ? 0f : (float) Math.sqrt(sum / cnt);
                }
                float[] sorted = Arrays.copyOf(env, env.length);
                Arrays.sort(sorted);
                audioRef = Math.max(0.025f, sorted[(int) Math.min(sorted.length - 1, sorted.length * 0.90)]);
                if (audioRef < 0.004f) {
                    env = null; // 基本静音，按无音频处理
                } else {
                    for (int i = 0; i < env.length; i++) {
                        float rel = clamp01(env[i] / audioRef);
                        float abs = clamp01(env[i] / 0.18f);
                        env[i] = clamp01(0.72f * rel + 0.28f * abs);
                    }
                }
            }
        } catch (Exception e) {
            env = null;
        }
        res.hasAudio = env != null;
        final float[] fEnv = env;

        // ---------------- 抽帧 + 特征
        // 长视频提高抽帧密度（最多 48 帧），保证整段 3 分钟内的画面变化都能被采样到
        int nSamples = (int) Math.round(dur / 2500.0);
        if (dur < 12000) nSamples = Math.max(6, (int) Math.round(dur / 1800.0));
        nSamples = Math.max(8, Math.min(48, nSamples));
        List<Sample> samples = new ArrayList<>();
        float[] prevGrid = null;
        float prevBright = -1f, prevWarm = 0f, prevSat = 0f;
        long lastCutMs = -100000L;
        MediaMetadataRetriever mmr2 = new MediaMetadataRetriever();
        try {
            mmr2.setDataSource(source.getAbsolutePath());
            for (int i = 0; i < nSamples; i++) {
                if (cancel != null) cancel.check();
                long tMs = Math.round(dur * (i + 0.5) / nSamples);
                tMs = Math.max(0, Math.min(dur - 120, tMs));
                Bitmap bmp = FrameExtractor.grabAt(mmr2, tMs * 1000L, 384, true);
                if (bmp == null) continue;
                Sample s = new Sample();
                s.timeMs = tMs;
                analyzeBitmap(bmp, s);
                if (prevGrid != null) {
                    float raw = gridDiff(prevGrid, s.grid);
                    float colorDiff = Math.abs(s.warmth - prevWarm) * 2.2f
                            + Math.abs(s.brightness - prevBright) * 1.8f
                            + Math.abs(s.colorfulness - prevSat) * 1.3f;
                    s.change = clamp01(raw * 4.6f);
                    // 场景切换：帧差明显，或帧差中等但色调/明暗同时跳变
                    boolean cut = raw > 0.155f || (raw > 0.085f && colorDiff > 0.24f);
                    if (cut && tMs - lastCutMs > 1500) {
                        s.cut = true;
                        lastCutMs = tMs;
                    }
                } else {
                    s.change = 0.08f;
                }
                prevGrid = s.grid;
                prevBright = s.brightness;
                prevWarm = s.warmth;
                prevSat = s.colorfulness;

                // 人脸检测（独立缩放，失败不影响其它特征）
                detectFaces(bmp, s);
                bmp.recycle();

                // 该采样点附近 ±0.8s 的平均响度
                s.audio = envAverage(fEnv, tMs, 800);

                float motionN = clamp01(s.change);
                float colorPop = clamp01((s.colorfulness - 0.12f) * 1.55f + s.detail * 0.45f);
                float facePresence = s.faces > 0
                        ? clamp01(0.55f + s.faceRatio * 2.2f)
                        : clamp01(s.skin * 3.2f) * 0.42f;
                float rawScore;
                if (fEnv != null) {
                    rawScore = 0.36f * motionN + 0.30f * s.audio + 0.16f * colorPop
                            + 0.12f * facePresence + 0.06f * s.detail;
                } else {
                    rawScore = (0.36f * motionN + 0.16f * colorPop + 0.12f * facePresence + 0.06f * s.detail) / 0.70f;
                }
                if (s.cut) rawScore *= 1.08f;
                s.score = clamp01(rawScore);
                samples.add(s);

                if (cb != null) {
                    int pct = 8 + (int) Math.round(84.0 * (i + 1) / nSamples);
                    cb.onProgress(pct, 100, "正在分析画面 " + (i + 1) + "/" + nSamples + " · 第 " + (tMs / 1000) + " 秒");
                }
            }
        } finally {
            try { mmr2.release(); } catch (Throwable ignored) {}
        }
        if (samples.isEmpty()) throw new Exception("无法从视频中读取画面，请换一个视频试试");
        res.sampleFrames = samples.size();

        // ---------------- 归并节拍
        List<List<Sample>> groups = new ArrayList<>();
        for (int i = 0; i < beatCount; i++) groups.add(new ArrayList<Sample>());
        for (Sample s : samples) {
            int bi = (int) Math.floor((double) s.timeMs * beatCount / dur);
            if (bi < 0) bi = 0;
            if (bi >= beatCount) bi = beatCount - 1;
            groups.get(bi).add(s);
        }
        int totalFaces = 0, faceFrames = 0, sceneCuts = 0;
        double sumB = 0, sumM = 0, sumC = 0, sumA = 0;
        for (Sample s : samples) {
            totalFaces += s.faces;
            if (s.faces > 0) faceFrames++;
            if (s.cut) sceneCuts++;
            sumB += s.brightness;
            sumM += s.change;
            sumC += s.colorfulness;
            sumA += s.audio;
        }
        res.totalFaces = totalFaces;
        res.faceFrames = faceFrames;
        res.sceneCuts = sceneCuts;
        res.avgBrightness = (float) (sumB / samples.size());
        res.avgMotion = (float) (sumM / samples.size());
        res.avgColorfulness = (float) (sumC / samples.size());
        res.avgAudio = (float) (sumA / samples.size());

        for (int b = 0; b < beatCount; b++) {
            List<Sample> g = groups.get(b);
            Beat beat = new Beat();
            beat.startMs = Math.round(dur * (double) b / beatCount);
            beat.endMs = Math.round(dur * (double) (b + 1) / beatCount);
            // 若该节拍没有采样点，用离它最近的采样点
            if (g.isEmpty()) {
                long mid = (beat.startMs + beat.endMs) / 2;
                Sample nearest = samples.get(0);
                for (Sample s : samples) {
                    if (Math.abs(s.timeMs - mid) < Math.abs(nearest.timeMs - mid)) nearest = s;
                }
                g.add(nearest);
            }
            float sumBr = 0, sumCo = 0, sumWa = 0, sumDe = 0, sumMo = 0, sumSk = 0, sumSc = 0;
            float sumSky = 0, sumGreen = 0, sumNeutral = 0, sumVert = 0;
            float peakMo = 0, peakSc = 0, maxFaceRatio = 0;
            int maxFaces = 0, ff = 0;
            boolean cut = false;
            long hlMs = 0;
            float bestSc = -1;
            for (Sample s : g) {
                sumBr += s.brightness;
                sumCo += s.colorfulness;
                sumWa += s.warmth;
                sumDe += s.detail;
                sumMo += s.change;
                sumSk += s.skin;
                sumSc += s.score;
                sumSky += s.sky;
                sumGreen += s.green;
                sumNeutral += s.neutral;
                sumVert += s.vertRatio;
                if (s.change > peakMo) peakMo = s.change;
                if (s.score > peakSc) { peakSc = s.score; hlMs = s.timeMs; }
                if (s.score > bestSc) bestSc = s.score;
                if (s.faceRatio > maxFaceRatio) maxFaceRatio = s.faceRatio;
                if (s.faces > maxFaces) maxFaces = s.faces;
                if (s.faces > 0) ff++;
                if (s.cut) cut = true;
            }
            int sz = g.size();
            beat.brightness = sumBr / sz;
            beat.colorfulness = sumCo / sz;
            beat.warmth = sumWa / sz;
            beat.detail = sumDe / sz;
            beat.motion = sumMo / sz;
            beat.motionPeak = peakMo;
            beat.skin = sumSk / sz;
            beat.sky = sumSky / sz;
            beat.green = sumGreen / sz;
            beat.neutral = sumNeutral / sz;
            beat.vertRatio = sumVert / sz;
            // 轻量本地场景判断（不需要大模型，只做可解释的颜色 / 线条 / 肤色统计）
            beat.nature = beat.green > 0.20f;
            beat.city = !beat.nature && (
                    (beat.sky > 0.10f && beat.brightness > 0.30f && (beat.vertRatio > 0.54f || beat.detail > 0.45f))
                    || (beat.sky > 0.12f && beat.neutral > 0.32f && beat.vertRatio > 0.58f && beat.detail > 0.44f));
            beat.crowd = beat.skin > 0.095f && beat.faceRatio < 0.045f && maxFaces <= 1
                    && beat.detail > 0.34f;
            // 雪景 / 冬日：整体明亮、颜色偏白偏冷、中性灰白占比高、画面细节不会太密
            beat.snow = !beat.crowd && !beat.city && !beat.nature
                    && beat.brightness > 0.62f && beat.colorfulness < 0.27f
                    && beat.neutral > 0.32f && beat.warmth < 0.10f && beat.detail < 0.55f;
            beat.faces = maxFaces;
            beat.faceFrames = ff;
            beat.faceRatio = maxFaceRatio;
            beat.cut = cut;
            beat.highlightMs = hlMs;

            // 节拍内音频平均 / 峰值
            if (fEnv != null) {
                int i0 = (int) Math.max(0, beat.startMs / 100);
                int i1 = (int) Math.min(fEnv.length - 1, beat.endMs / 100);
                float sum = 0, pk = 0;
                int c = 0;
                for (int k = i0; k <= i1; k++) {
                    sum += fEnv[k];
                    if (fEnv[k] > pk) pk = fEnv[k];
                    c++;
                }
                beat.audio = c == 0 ? 0 : sum / c;
                beat.audioPeak = pk;
            } else {
                beat.audio = 0;
                beat.audioPeak = 0;
            }
            beat.score = clamp01((sumSc / sz) * 0.55f + peakSc * 0.35f + beat.audioPeak * 0.10f + (cut ? 0.04f : 0f));
            res.beats.add(beat);
        }

        // ---------------- 高能节拍：从中间段落里挑 1~2 个最高分
        int midStart = beatCount > 3 ? 1 : 0;
        int midEnd = beatCount > 3 ? beatCount - 1 : beatCount;
        float maxScore = 0f, mean = 0f;
        int cnt = 0;
        for (int i = midStart; i < midEnd; i++) {
            float sc = res.beats.get(i).score;
            if (sc > maxScore) maxScore = sc;
            mean += sc;
            cnt++;
        }
        if (cnt > 0) mean /= cnt;
        List<Integer> chosen = new ArrayList<>();
        // 按分数从高到低挑选，避免相邻节拍重复标记
        for (int pass = 0; pass < 2; pass++) {
            int best = -1;
            float bestSc = -1;
            for (int i = midStart; i < midEnd; i++) {
                if (chosen.contains(i)) continue;
                boolean adjacent = false;
                for (Integer c : chosen) if (Math.abs(c - i) <= 1) adjacent = true;
                if (adjacent) continue;
                Beat bt = res.beats.get(i);
                if (pass == 0 && bt.score < Math.max(0.42f, maxScore * 0.88f)) continue;
                if (pass == 1 && bt.score < Math.max(0.38f, mean + 0.12f)) continue;
                if (bt.score > bestSc) { bestSc = bt.score; best = i; }
            }
            if (best >= 0) chosen.add(best);
        }
        for (Integer i : chosen) {
            Beat bt = res.beats.get(i);
            bt.highlight = true;
            res.highlightTimesMs.add(bt.highlightMs);
        }
        res.highlights = chosen.size();
        // 高能时间按时间先后排序
        java.util.Collections.sort(res.highlightTimesMs);
        if (cb != null) cb.onProgress(100, 100, "画面与声音分析完成");
        if (cancel != null) cancel.check();
        return res;
    }

    // ------------------------------------------------------------------ 单帧特征

    private static void analyzeBitmap(Bitmap bmp, Sample s) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int[] px = new int[w * h];
        bmp.getPixels(px, 0, w, 0, 0, w, h);
        long sumY = 0, sumSat = 0, sumWarm = 0, sumSkin = 0, sumSky = 0, sumGreen = 0, sumNeutral = 0;
        int n = 0;
        int step = Math.max(1, Math.min(w, h) / 150);
        for (int y = 0; y < h; y += step) {
            int row = y * w;
            for (int x = 0; x < w; x += step) {
                int c = px[row + x];
                int r = (c >> 16) & 0xff;
                int g = (c >> 8) & 0xff;
                int b = c & 0xff;
                int yy = (77 * r + 150 * g + 29 * b) >> 8;
                int mx = Math.max(r, Math.max(g, b));
                int mn = Math.min(r, Math.min(g, b));
                sumY += yy;
                sumSat += mx == 0 ? 0 : (mx - mn) * 1000 / mx;
                sumWarm += r - b;
                if (r > 95 && g > 40 && b > 20 && mx - mn > 15
                        && Math.abs(r - g) > 15 && r > g && r > b) {
                    sumSkin++;
                }
                if (g > r + 8 && g > b + 8 && g > 50) sumGreen++;
                // 天空/远景只在画面上半部分统计，避免室内白/蓝灯光和货架被误判成“城市高楼”
                if (y < h * 0.42f && ((b > 110 && b > r + 12 && g > r + 4) || (b > 150 && g > 140 && r > 100 && b >= r))) sumSky++;
                if (mx - mn < 28) sumNeutral++;
                n++;
            }
        }
        if (n == 0) n = 1;
        s.brightness = clamp01(sumY / (n * 255f));
        s.colorfulness = clamp01(sumSat / (n * 1000f));
        s.warmth = Math.max(-1f, Math.min(1f, sumWarm / (n * 255f) * 2f));
        s.skin = clamp01(sumSkin / (float) n);
        s.sky = clamp01(sumSky / (float) n);
        s.green = clamp01(sumGreen / (float) n);
        s.neutral = clamp01(sumNeutral / (float) n);

        // 64x36 灰度网格：帧间变化 + 细节强度
        final int GW = 64, GH = 36;
        float[] grid = new float[GW * GH];
        int[] gray = new int[GW * GH];
        for (int gy = 0; gy < GH; gy++) {
            int sy = Math.min(h - 1, (int) ((gy + 0.5f) * h / GH));
            int row = sy * w;
            for (int gx = 0; gx < GW; gx++) {
                int sx = Math.min(w - 1, (int) ((gx + 0.5f) * w / GW));
                int c = px[row + sx];
                int r = (c >> 16) & 0xff, g = (c >> 8) & 0xff, b = c & 0xff;
                int yy = (77 * r + 150 * g + 29 * b) >> 8;
                gray[gy * GW + gx] = yy;
                grid[gy * GW + gx] = yy / 255f;
            }
        }
        double edgeSum = 0, dxSum = 0, dySum = 0;
        int edgeCnt = 0;
        for (int gy = 0; gy < GH; gy++) {
            for (int gx = 0; gx < GW; gx++) {
                int v = gray[gy * GW + gx];
                if (gx + 1 < GW) { double d = Math.abs(v - gray[gy * GW + gx + 1]); edgeSum += d; dxSum += d; edgeCnt++; }
                if (gy + 1 < GH) { double d = Math.abs(v - gray[(gy + 1) * GW + gx]); edgeSum += d; dySum += d; edgeCnt++; }
            }
        }
        float edge = edgeCnt == 0 ? 0f : (float) (edgeSum / edgeCnt / 255.0);
        s.detail = clamp01(edge * 6.5f);
        // 垂直方向边缘占比高（左右明暗跳变多）通常意味着高楼、柱子等竖直线条多
        s.vertRatio = (float) (dxSum / (dxSum + dySum + 1e-6));
        s.grid = grid;
    }

    private static float gridDiff(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) return 0f;
        double sum = 0;
        for (int i = 0; i < a.length; i++) sum += Math.abs(a[i] - b[i]);
        return (float) (sum / a.length);
    }

    private static void detectFaces(Bitmap src, Sample s) {
        s.faces = 0;
        s.faceRatio = 0f;
        Bitmap scaled = null, rgb565 = null;
        try {
            int sw = src.getWidth(), sh = src.getHeight();
            if (sw <= 0 || sh <= 0) return;
            int fw = 256;
            int fh = Math.max(2, Math.round(sh * fw / (float) sw));
            if ((fh & 1) == 1) fh--;
            if (fh < 2) return;
            scaled = Bitmap.createScaledBitmap(src, fw, fh, true);
            rgb565 = scaled.copy(Bitmap.Config.RGB_565, false);
            if (rgb565 == null) return;
            int maxFaces = 6;
            FaceDetector.Face[] faces = new FaceDetector.Face[maxFaces];
            FaceDetector fd = new FaceDetector(fw, fh, maxFaces);
            int found = fd.findFaces(rgb565, faces);
            if (found <= 0) return;
            int count = 0;
            float bestRatio = 0f;
            PointF mid = new PointF();
            for (int i = 0; i < found && i < maxFaces; i++) {
                FaceDetector.Face f = faces[i];
                if (f == null) continue;
                float conf = 0.5f;
                try { conf = f.confidence(); } catch (Throwable ignored) {}
                if (conf < 0.25f) continue;
                count++;
                float eyes = f.eyesDistance();
                if (eyes <= 0) continue;
                float faceW = eyes * 2.9f;
                float ratio = (faceW * faceW) / (fw * fh);
                // 越靠近画面中心，权重越高
                float center = 1f;
                try {
                    f.getMidPoint(mid);
                    float dx = Math.abs(mid.x - fw / 2f) / (fw / 2f);
                    center = 1f - Math.min(0.6f, dx * 0.5f);
                } catch (Throwable ignored) {}
                ratio *= center;
                if (ratio > bestRatio) bestRatio = ratio;
            }
            s.faces = count;
            s.faceRatio = clamp01(bestRatio);
        } catch (Throwable ignored) {
            // FaceDetector 在个别机型/画面上可能失败，忽略即可
        } finally {
            try { if (rgb565 != null) rgb565.recycle(); } catch (Throwable ignored) {}
            try { if (scaled != null && scaled != src) scaled.recycle(); } catch (Throwable ignored) {}
        }
    }

    private static float envAverage(float[] env, long tMs, int halfMs) {
        if (env == null || env.length == 0) return 0f;
        int i0 = (int) Math.max(0, (tMs - halfMs) / 100);
        int i1 = (int) Math.min(env.length - 1, (tMs + halfMs) / 100);
        float sum = 0;
        int c = 0;
        for (int i = i0; i <= i1; i++) { sum += env[i]; c++; }
        return c == 0 ? 0f : sum / c;
    }
}
