package com.antigem.filmtalk;

import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** 使用手机系统 TTS（免费离线）合成旁白音频。 */
public final class TtsSynthesizer {
    private final TextToSpeech tts;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, CountDownLatch> latches = new ConcurrentHashMap<>();
    private final Map<String, Boolean> results = new ConcurrentHashMap<>();
    private int seq = 0;

    public static class WavPcm {
        public short[] samples;
        public int sampleRate;

        public float durationSec() {
            return sampleRate <= 0 ? 0f : samples.length / (float) sampleRate;
        }

        public static WavPcm read(File f) throws IOException {
            byte[] data = Util.readAll(f);
            if (data.length < 44 || data[0] != 'R' || data[1] != 'I' || data[2] != 'F' || data[3] != 'F') {
                throw new IOException("语音文件不是 WAV 格式");
            }
            ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
            int channels = 1, rate = 16000, bits = 16;
            int dataOff = -1, dataLen = 0;
            int pos = 12;
            while (pos + 8 <= data.length) {
                String id = new String(data, pos, 4, StandardCharsets.US_ASCII);
                int size = bb.getInt(pos + 4);
                int body = pos + 8;
                if ("fmt ".equals(id) && body + 16 <= data.length) {
                    int fmt = bb.getShort(body) & 0xffff;
                    channels = bb.getShort(body + 2) & 0xffff;
                    rate = bb.getInt(body + 4);
                    bits = bb.getShort(body + 14) & 0xffff;
                    if (fmt != 1 && fmt != 0xfffe) throw new IOException("不支持的语音编码格式");
                } else if ("data".equals(id)) {
                    dataOff = body;
                    dataLen = Math.max(0, Math.min(size, data.length - body));
                    break;
                }
                if (size < 0) break;
                pos = body + size + (size & 1);
            }
            if (dataOff < 0 || dataLen <= 0) throw new IOException("语音文件缺少音频数据");
            if (channels <= 0) channels = 1;
            if (bits != 16 && bits != 8) throw new IOException("不支持的语音位深：" + bits);
            int bytesPerSample = bits / 8;
            int frameBytes = channels * bytesPerSample;
            int frames = dataLen / frameBytes;
            short[] mono = new short[frames];
            for (int i = 0; i < frames; i++) {
                int sum = 0;
                for (int c = 0; c < channels; c++) {
                    int off = dataOff + i * frameBytes + c * bytesPerSample;
                    int v;
                    if (bits == 16) {
                        v = (short) ((data[off] & 0xff) | (data[off + 1] << 8));
                    } else {
                        v = ((data[off] & 0xff) - 128) << 8;
                    }
                    sum += v;
                }
                mono[i] = (short) (sum / channels);
            }
            WavPcm w = new WavPcm();
            w.samples = mono;
            w.sampleRate = rate > 0 ? rate : 16000;
            return w;
        }
    }

    public static short[] resample(short[] in, int srIn, int srOut) {
        if (in == null || in.length == 0) return new short[0];
        if (srIn == srOut) return in;
        int outLen = Math.max(1, (int) Math.round(in.length * (double) srOut / srIn));
        short[] out = new short[outLen];
        double ratio = (double) srIn / srOut;
        for (int i = 0; i < outLen; i++) {
            double p = i * ratio;
            int idx = (int) p;
            double frac = p - idx;
            int a = in[Math.min(idx, in.length - 1)];
            int b = in[Math.min(idx + 1, in.length - 1)];
            out[i] = (short) Math.round(a + (b - a) * frac);
        }
        return out;
    }

    public static short[] trimWithFade(short[] src, int maxSamples) {
        if (src == null || src.length <= maxSamples) return src;
        short[] out = Arrays.copyOf(src, maxSamples);
        int fade = Math.min(2205, Math.max(1, maxSamples / 5));
        for (int i = Math.max(0, maxSamples - fade); i < maxSamples; i++) {
            double factor = (double) (maxSamples - i) / fade;
            out[i] = (short) Math.round(out[i] * factor);
        }
        return out;
    }

    private void finish(String utteranceId, boolean ok) {
        if (utteranceId == null) return;
        results.put(utteranceId, ok);
        CountDownLatch l = latches.get(utteranceId);
        if (l != null) l.countDown();
    }

    private void runOnMainSync(Runnable r) throws Exception {
        final CountDownLatch l = new CountDownLatch(1);
        main.post(new Runnable() {
            @Override public void run() {
                try { r.run(); } catch (Throwable ignored) {}
                l.countDown();
            }
        });
        if (!l.await(5, TimeUnit.SECONDS)) throw new IOException("主线程调用超时");
    }

    public TtsSynthesizer(Context ctx) throws Exception {
        final CountDownLatch init = new CountDownLatch(1);
        final boolean[] ok = {false};
        final TextToSpeech[] holder = new TextToSpeech[1];
        main.post(new Runnable() {
            @Override public void run() {
                try {
                    holder[0] = new TextToSpeech(ctx.getApplicationContext(), new TextToSpeech.OnInitListener() {
                        @Override public void onInit(int status) {
                            ok[0] = (status == TextToSpeech.SUCCESS);
                            init.countDown();
                        }
                    });
                } catch (Throwable t) {
                    init.countDown();
                }
            }
        });
        if (!init.await(12, TimeUnit.SECONDS) || !ok[0] || holder[0] == null) {
            throw new IOException("系统语音合成引擎初始化失败，请在系统设置中启用「文字转语音」并安装中文语音");
        }
        tts = holder[0];
        final int[] langResult = {TextToSpeech.LANG_NOT_SUPPORTED};
        runOnMainSync(new Runnable() {
            @Override public void run() {
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String utteranceId) {}
                    @Override public void onDone(String utteranceId) { finish(utteranceId, true); }
                    @Override public void onError(String utteranceId) { finish(utteranceId, false); }
                    @Override public void onError(String utteranceId, int errorCode) { finish(utteranceId, false); }
                    @Override public void onStop(String utteranceId, boolean interrupted) { finish(utteranceId, false); }
                });
                langResult[0] = tts.setLanguage(Locale.CHINA);
                tts.setPitch(1.0f);
                tts.setSpeechRate(1.05f);
            }
        });
        if (langResult[0] == TextToSpeech.LANG_MISSING_DATA || langResult[0] == TextToSpeech.LANG_NOT_SUPPORTED) {
            final int[] second = {TextToSpeech.LANG_NOT_SUPPORTED};
            runOnMainSync(new Runnable() {
                @Override public void run() { second[0] = tts.setLanguage(Locale.SIMPLIFIED_CHINESE); }
            });
            if (second[0] == TextToSpeech.LANG_MISSING_DATA || second[0] == TextToSpeech.LANG_NOT_SUPPORTED) {
                release();
                throw new IOException("系统缺少中文语音引擎，请到系统设置 → 无障碍/文字转语音 中安装中文语音（如讯飞、小爱、Google 文字转语音）");
            }
        }
    }

    public WavPcm synthesize(String text, File outFile, float rate) throws Exception {
        if (text == null || text.trim().isEmpty()) throw new IOException("旁白文本为空");
        if (outFile.exists() && !outFile.delete()) throw new IOException("无法创建语音临时文件");
        final float r = Math.max(0.5f, Math.min(2.0f, rate));
        runOnMainSync(new Runnable() {
            @Override public void run() { tts.setSpeechRate(r); }
        });
        seq++;
        final String uid = "sv_" + seq + "_" + System.nanoTime();
        final CountDownLatch latch = new CountDownLatch(1);
        latches.put(uid, latch);
        results.remove(uid);
        final int[] ret = {TextToSpeech.ERROR};
        final String finalText = text.trim();
        runOnMainSync(new Runnable() {
            @Override public void run() {
                ret[0] = tts.synthesizeToFile(finalText, new Bundle(), outFile, uid);
            }
        });
        if (ret[0] != TextToSpeech.SUCCESS) {
            latches.remove(uid);
            throw new IOException("系统语音合成调用失败");
        }
        boolean done = latch.await(45, TimeUnit.SECONDS);
        Boolean ok = results.remove(uid);
        latches.remove(uid);
        if (!done) throw new IOException("语音合成超时");
        if (ok == null || !ok) throw new IOException("语音合成失败，系统语音引擎可能不支持当前文本");
        if (!outFile.exists() || outFile.length() < 100) throw new IOException("没有生成有效的语音文件");
        return WavPcm.read(outFile);
    }

    /** 合成长文本（按标点切块，逐块合成后拼接，块间插入 70ms 停顿）。 */
    public WavPcm synthesizeLong(String text, File dir, float rate) throws Exception {
        if (text == null || text.trim().isEmpty()) throw new IOException("解说文本为空");
        if (!dir.exists()) dir.mkdirs();
        List<String> chunks = splitForTts(text.trim(), 220);
        short[] all = new short[0];
        int sr = 16000;
        int gap = 0;
        for (int i = 0; i < chunks.size(); i++) {
            File f = new File(dir, "tts_chunk_" + (seq + 1) + "_" + i + ".wav");
            WavPcm w = synthesize(chunks.get(i), f, rate);
            sr = w.sampleRate > 0 ? w.sampleRate : sr;
            if (i > 0) {
                short[] gapSamples = new short[sr * 70 / 1000];
                short[] merged = new short[all.length + gapSamples.length + w.samples.length];
                System.arraycopy(all, 0, merged, 0, all.length);
                System.arraycopy(w.samples, 0, merged, all.length + gapSamples.length, w.samples.length);
                all = merged;
            } else {
                short[] merged = new short[all.length + w.samples.length];
                System.arraycopy(all, 0, merged, 0, all.length);
                System.arraycopy(w.samples, 0, merged, all.length, w.samples.length);
                all = merged;
            }
            try { f.delete(); } catch (Exception ignored) {}
        }
        WavPcm out = new WavPcm();
        out.samples = all;
        out.sampleRate = sr;
        if (out.samples.length == 0) throw new IOException("语音合成结果为空");
        return out;
    }

    private static List<String> splitForTts(String text, int maxLen) {
        List<String> out = new ArrayList<>();
        String rest = text;
        while (rest.length() > maxLen) {
            int cut = -1;
            for (int i = Math.min(maxLen, rest.length() - 1); i >= maxLen / 2; i--) {
                char c = rest.charAt(i);
                if (c == '。' || c == '！' || c == '？' || c == '；' || c == '，' || c == '!' || c == '?' || c == '.' || c == ',' || c == ';' || c == '\n') {
                    cut = i + 1;
                    break;
                }
            }
            if (cut < 0) cut = maxLen;
            String part = rest.substring(0, cut).trim();
            if (!part.isEmpty()) out.add(part);
            rest = rest.substring(cut).trim();
        }
        if (!rest.isEmpty()) out.add(rest);
        return out;
    }

    public void release() {
        try {
            main.post(new Runnable() {
                @Override public void run() {
                    try { tts.stop(); } catch (Throwable ignored) {}
                    try { tts.shutdown(); } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable ignored) {}
    }
}
