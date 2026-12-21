package com.antigem.filmtalk;

import android.content.Context;
import android.content.res.AssetManager;

import com.k2fsa.sherpa.onnx.GeneratedAudio;
import com.k2fsa.sherpa.onnx.OfflineTts;
import com.k2fsa.sherpa.onnx.OfflineTtsConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsKittenModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsMatchaModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsPocketModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsZipVoiceModelConfig;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 内置离线神经网络配音（sherpa-onnx + VITS，纯 CPU 本地推理，无需联网）：
 *  - 标准女声 melo：MeloTTS 中文女声，自然清晰，接近短视频常见的标准解说音色
 *  - 沉稳男声 chaowen：中文男声，适合电影旁白、悬疑解说
 * 模型随 APK 内置，首次使用时释放到私有目录，之后完全离线可用。
 */
public final class LocalTts {
    private LocalTts() {}

    public static final String VOICE_MELO = "melo";
    public static final String VOICE_CHAOWEN = "chaowen";
    public static final String VOICE_XIAOYA = "xiaoya";
    public static final String VOICE_NARRATOR = "narrator";
    public static final String VOICE_YUNJIAN = "yunjian";
    public static final String VOICE_YUNXI = "yunxi";
    public static final String VOICE_YUNXIA = "yunxia";
    public static final String VOICE_YUNYANG = "yunyang";
    public static final String VOICE_SYSTEM = "system";
    private static final String READY_MARK = ".ready_v3";

    public interface Progress {
        void onProgress(int percent, String message);
    }

    private static final Object LOCK = new Object();
    private static OfflineTts tts;
    private static String loadedVoice = "";

    public static String displayName(String voice) {
        if (VOICE_XIAOYA.equals(voice)) return "甜美女声";
        if (VOICE_NARRATOR.equals(voice)) return "故事男声";
        if (VOICE_CHAOWEN.equals(voice)) return "沉稳男声";
        if (VOICE_YUNJIAN.equals(voice)) return "云健";
        if (VOICE_YUNXI.equals(voice)) return "云希";
        if (VOICE_YUNXIA.equals(voice)) return "云夏";
        if (VOICE_YUNYANG.equals(voice)) return "云扬";
        if (VOICE_SYSTEM.equals(voice)) return "系统语音";
        return "标准女声";
    }

    public static String voiceDesc(String voice) {
        if (VOICE_XIAOYA.equals(voice)) return "清甜自然 · 日常短视频解说";
        if (VOICE_NARRATOR.equals(voice)) return "低沉磁性 · 抖音影视解说范";
        if (VOICE_CHAOWEN.equals(voice)) return "磁性低沉 · 电影旁白感";
        if (VOICE_YUNJIAN.equals(voice)) return "热血解说 · 体育/高燃感（在线）";
        if (VOICE_YUNXI.equals(voice)) return "阳光少年 · 轻快吐槽感（在线）";
        if (VOICE_YUNXIA.equals(voice)) return "少年感 · 活泼机灵（在线）";
        if (VOICE_YUNYANG.equals(voice)) return "播音腔 · 沉稳叙事（在线）";
        if (VOICE_SYSTEM.equals(voice)) return "手机自带引擎 · 备用";
        return "自然清亮 · 短视频解说范";
    }

    public static String voiceTag(String voice) {
        if (VOICE_XIAOYA.equals(voice)) return "甜美";
        if (VOICE_NARRATOR.equals(voice)) return "新";
        if (VOICE_CHAOWEN.equals(voice)) return "男声";
        if (isOnline(voice)) return "在线";
        if (VOICE_SYSTEM.equals(voice)) return "备用";
        return "推荐";
    }

    public static String engineName(String voice) {
        if (isOnline(voice)) return "微软在线神经语音 · 男声";
        if (VOICE_CHAOWEN.equals(voice) || VOICE_NARRATOR.equals(voice)) return "本地神经网络 · 男声";
        if (VOICE_SYSTEM.equals(voice)) return "系统语音引擎";
        return "本地神经网络 · 女声";
    }

    public static boolean isNeural(String voice) {
        return VOICE_MELO.equals(voice) || VOICE_CHAOWEN.equals(voice)
                || VOICE_XIAOYA.equals(voice) || VOICE_NARRATOR.equals(voice);
    }

    /** 微软在线神经语音（云健/云希/云夏/云扬），需要联网，不内置模型。 */
    public static boolean isOnline(String voice) {
        return VOICE_YUNJIAN.equals(voice) || VOICE_YUNXI.equals(voice)
                || VOICE_YUNXIA.equals(voice) || VOICE_YUNYANG.equals(voice);
    }

    public static String normalizeVoice(String v) {
        if (VOICE_CHAOWEN.equals(v) || VOICE_SYSTEM.equals(v) || VOICE_MELO.equals(v)
                || VOICE_XIAOYA.equals(v) || VOICE_NARRATOR.equals(v) || isOnline(v)) return v;
        return VOICE_MELO;
    }

    // ------------------------------------------------------------------ 模型释放

    private static File modelDir(Context ctx, String voice) {
        return new File(new File(ctx.getFilesDir(), "tts"), voice);
    }

    /** 把内置模型从 assets 释放到私有目录（只需一次），返回目录。 */
    public static File prepare(Context ctx, String voice, Progress p) throws IOException {
        if (!isNeural(voice)) throw new IOException("该音色不需要本地模型");
        AssetManager am = ctx.getAssets();
        String base = "tts/" + voice;
        File dir = modelDir(ctx, voice);
        File mark = new File(dir, READY_MARK);
        String[] files;
        try {
            files = am.list(base);
        } catch (IOException e) {
            files = null;
        }
        if (files == null || files.length == 0) throw new IOException("安装包缺少内置配音模型（" + voice + "）");
        Arrays.sort(files);

        if (mark.exists() && dir.isDirectory()) {
            boolean all = true;
            for (String f : files) {
                File df = new File(dir, f);
                if (!df.exists() || df.length() <= 0) { all = false; break; }
            }
            if (all) return dir;
        }

        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建配音模型目录");
        File[] olds = dir.listFiles();
        if (olds != null) for (File f : olds) { try { f.delete(); } catch (Exception ignored) {} }

        byte[] buf = new byte[65536];
        for (int i = 0; i < files.length; i++) {
            String name = files[i];
            if (name == null || name.isEmpty() || name.startsWith(".")) continue;
            if (p != null) p.onProgress(Math.round(100f * i / Math.max(1, files.length)), "首次使用，正在释放内置配音模型 " + (i + 1) + "/" + files.length + "…");
            InputStream in = null;
            FileOutputStream out = null;
            try {
                in = am.open(base + "/" + name);
                out = new FileOutputStream(new File(dir, name));
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.flush();
            } catch (IOException e) {
                throw new IOException("释放配音模型失败：" + e.getMessage());
            } finally {
                try { if (in != null) in.close(); } catch (Exception ignored) {}
                try { if (out != null) out.close(); } catch (Exception ignored) {}
            }
        }
        try {
            FileOutputStream fo = new FileOutputStream(mark);
            fo.write("ok".getBytes("UTF-8"));
            fo.close();
        } catch (Exception ignored) {}
        if (p != null) p.onProgress(100, "内置配音模型准备完成");
        return dir;
    }

    // ------------------------------------------------------------------ 加载

    private static OfflineTts ensureLoaded(Context ctx, String voice, Progress p) throws Exception {
        if (tts != null && voice.equals(loadedVoice)) return tts;
        release();
        File dir = prepare(ctx, voice, p);
        boolean melo = VOICE_MELO.equals(voice);
        try {
            String modelName;
            if (VOICE_MELO.equals(voice)) modelName = "model.int8.onnx";
            else if (VOICE_XIAOYA.equals(voice)) modelName = "zh_CN-xiao_ya-medium.onnx";
            else if (VOICE_NARRATOR.equals(voice)) modelName = "vits-zh-hf-fanchen-wnj.onnx";
            else modelName = "zh_CN-chaowen-medium.onnx";
            String model = new File(dir, modelName).getAbsolutePath();
            String lexicon = new File(dir, "lexicon.txt").getAbsolutePath();
            String tokens = new File(dir, "tokens.txt").getAbsolutePath();
            OfflineTtsVitsModelConfig vits = new OfflineTtsVitsModelConfig(
                    model, lexicon, tokens, "", "",
                    0.667f, 0.8f, 1.0f);
            int threads = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() - 1));
            OfflineTtsModelConfig mc = new OfflineTtsModelConfig(
                    vits,
                    new OfflineTtsMatchaModelConfig(),
                    new OfflineTtsKokoroModelConfig(),
                    new OfflineTtsZipVoiceModelConfig(),
                    new OfflineTtsKittenModelConfig(),
                    new OfflineTtsPocketModelConfig(),
                    new OfflineTtsSupertonicModelConfig(),
                    threads, false, "cpu");
            StringBuilder fsts = new StringBuilder();
            // 与官方示例保持一致：phone → date → number，保证数字 / 日期 / 电话读法自然
            String[] names = new String[]{"phone.fst", "date.fst", "number.fst", "new_heteronym.fst"};
            for (String n : names) {
                File f = new File(dir, n);
                if (!f.exists()) continue;
                if (fsts.length() > 0) fsts.append(",");
                fsts.append(f.getAbsolutePath());
            }
            OfflineTtsConfig cfg = new OfflineTtsConfig(mc, fsts.toString(), "", 1, 0.2f);
            tts = new OfflineTts(null, cfg);
            loadedVoice = voice;
            return tts;
        } catch (Throwable t) {
            release();
            String m = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            throw new IOException("本地配音引擎加载失败：" + m);
        }
    }

    public static void release() {
        synchronized (LOCK) {
            if (tts != null) {
                try { tts.release(); } catch (Throwable ignored) {}
                tts = null;
            }
            loadedVoice = "";
        }
    }

    // ------------------------------------------------------------------ 合成

    /**
     * 用内置神经网络音色合成一段文字。
     * @param speed 1.0 为标准语速，>1 更快
     */
    public static TtsSynthesizer.WavPcm synthesize(Context ctx, String voice, String text, float speed, Progress p) throws Exception {
        if (!isNeural(voice)) throw new IOException("不支持的本地音色：" + voice);
        if (text == null || text.trim().isEmpty()) throw new IOException("配音文本为空");
        synchronized (LOCK) {
            OfflineTts engine = ensureLoaded(ctx, voice, p);
            if (p != null) p.onProgress(-1, "正在合成配音…");
            List<String> chunks = splitText(text.trim(), 86);
            short[] all = new short[0];
            int sr = 22050;
            int gapSamples = 0;
            for (int i = 0; i < chunks.size(); i++) {
                String chunk = chunks.get(i);
                GeneratedAudio ga;
                try {
                    ga = engine.generate(chunk, 0, Math.max(0.5f, Math.min(1.8f, speed)));
                } catch (Throwable t) {
                    String m = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                    throw new IOException("配音合成失败：" + m);
                }
                if (ga == null) throw new IOException("配音合成失败：没有返回音频");
                float[] fs = ga.getSamples();
                int r = ga.getSampleRate();
                if (r > 0) sr = r;
                if (fs == null || fs.length == 0) throw new IOException("配音合成失败：音频为空");
                short[] part = toShortTrimmed(fs, sr, i == 0, i == chunks.size() - 1);
                if (part.length == 0) continue;
                if (all.length == 0) {
                    all = part;
                    gapSamples = sr * 85 / 1000;
                } else {
                    short[] merged = new short[all.length + gapSamples + part.length];
                    System.arraycopy(all, 0, merged, 0, all.length);
                    System.arraycopy(part, 0, merged, all.length + gapSamples, part.length);
                    all = merged;
                }
            }
            if (all.length == 0) throw new IOException("配音合成失败：结果为空");
            all = normalizeLoudness(all);
            TtsSynthesizer.WavPcm w = new TtsSynthesizer.WavPcm();
            w.samples = all;
            w.sampleRate = sr;
            if (p != null) p.onProgress(-1, "配音合成完成");
            return w;
        }
    }

    private static short[] toShortTrimmed(float[] fs, int sr, boolean firstChunk, boolean lastChunk) {
        int n = fs.length;
        short[] pcm = new short[n];
        for (int i = 0; i < n; i++) {
            float v = fs[i];
            if (Float.isNaN(v) || Float.isInfinite(v)) v = 0f;
            if (v > 1f) v = 1f;
            if (v < -1f) v = -1f;
            pcm[i] = (short) Math.round(v * 32767f);
        }
        // 去掉首尾静音（保留约 20ms 余量），避免段内出现大段空白
        int th = 300;
        int start = 0;
        while (start < n && Math.abs(pcm[start]) < th) start++;
        int end = n - 1;
        while (end > start && Math.abs(pcm[end]) < th) end--;
        if (start >= end) return new short[0];
        int pad = sr * 20 / 1000;
        int s0 = Math.max(0, start - pad);
        int e0 = Math.min(n, end + pad + 1);
        // 在边界加极短淡入淡出，避免拼接爆音
        short[] out = Arrays.copyOfRange(pcm, s0, e0);
        int fade = Math.min(out.length / 4, sr * 8 / 1000);
        for (int i = 0; i < fade; i++) {
            float g = i / (float) fade;
            out[i] = (short) Math.round(out[i] * g);
            out[out.length - 1 - i] = (short) Math.round(out[out.length - 1 - i] * g);
        }
        return out;
    }

    /** 统一旁白响度：把语音RMS拉到约 -17dBFS 并限制峰值，保证不同音色音量一致、清晰靠前。 */
    private static short[] normalizeLoudness(short[] pcm) {
        double sum = 0;
        int cnt = 0;
        int peak = 0;
        for (short v : pcm) {
            int a = Math.abs(v);
            if (a > 260) { sum += (double) v * v; cnt++; }
            if (a > peak) peak = a;
        }
        if (cnt < 100 || peak <= 0) return pcm;
        double rms = Math.sqrt(sum / cnt) / 32768.0;
        double target = 0.135;
        double gain = target / Math.max(0.0001, rms);
        double maxGain = 0.94 * 32768.0 / peak;
        if (gain > maxGain) gain = maxGain;
        if (gain > 2.4) gain = 2.4;
        if (gain < 0.7) gain = 0.7;
        if (Math.abs(gain - 1.0) < 0.04) return pcm;
        short[] out = new short[pcm.length];
        for (int i = 0; i < pcm.length; i++) {
            int v = (int) Math.round(pcm[i] * gain);
            if (v > 32767) v = 32767;
            if (v < -32768) v = -32768;
            out[i] = (short) v;
        }
        return out;
    }

    /** 按标点切成适合神经网络 TTS 的短句（过长会拖慢速度、影响韵律）。 */
    private static List<String> splitText(String text, int maxLen) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        String rest = text.replace("\r", "").replace("\n", " ").trim();
        while (rest.length() > maxLen) {
            int cut = -1;
            for (int i = Math.min(maxLen, rest.length() - 1); i >= maxLen / 2; i--) {
                char c = rest.charAt(i);
                if ("。！？!?；;，,、…".indexOf(c) >= 0) { cut = i + 1; break; }
            }
            if (cut < 0) cut = maxLen;
            String part = rest.substring(0, cut).trim();
            if (!part.isEmpty()) out.add(part);
            rest = rest.substring(cut).trim();
        }
        if (!rest.isEmpty()) out.add(rest);
        return out;
    }
}
