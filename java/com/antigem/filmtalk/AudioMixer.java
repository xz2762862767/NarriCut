package com.antigem.filmtalk;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/** 音频处理：原视频音频解码、旁白时间线拼装、降混、AAC 编码、最终封装。 */
public final class AudioMixer {
    private AudioMixer() {}

    public static final int SR = 44100;

    public static class Pcm {
        public short[] samples; // interleaved
        public int channels = 1;
        public int sampleRate = 44100;
    }

    public static class SegAudio {
        public short[] mono;
        public int sampleRate;
        public String text;
        public long startMs = -1; // >=0 时表示按原视频时间轴对齐放置
    }

    public static class Cue {
        public long startMs;
        public long endMs;
        public String text;
        public Cue(long s, long e, String t) { startMs = s; endMs = e; text = t; }
    }

    public static class Narration {
        public short[] stereo; // interleaved stereo at SR
        public long totalMs;
        public List<Cue> cues = new ArrayList<>();
    }

    public interface CancelCheck {
        boolean isCancelled();
    }

    // ---------------------------------------------------------------- 原视频音频解码

    /** 解码媒体文件里的音频轨为 16-bit PCM；没有音轨返回 null。 */
    public static Pcm decodeAudio(File input, long maxMs) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec dec = null;
        try {
            ex.setDataSource(input.getAbsolutePath());
            int track = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    track = i;
                    fmt = f;
                    break;
                }
            }
            if (track < 0 || fmt == null) return null;
            ex.selectTrack(track);
            String mime = fmt.getString(MediaFormat.KEY_MIME);
            int channels = fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;
            int sampleRate = fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
            dec = MediaCodec.createDecoderByType(mime);
            dec.configure(fmt, null, null, 0);
            dec.start();

            short[] acc = new short[SR * 4];
            int accLen = 0;
            long maxFrames = maxMs > 0 ? maxMs * (long) Math.max(8000, sampleRate) / 1000L + 4096 : Long.MAX_VALUE;
            long frames = 0;
            boolean inputDone = false, outputDone = false;
            int idle = 0;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (!outputDone) {
                if (!inputDone) {
                    int inIdx = dec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer ib = dec.getInputBuffer(inIdx);
                        int size = ib == null ? -1 : ex.readSampleData(ib, 0);
                        if (size < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            long pts = ex.getSampleTime();
                            dec.queueInputBuffer(inIdx, 0, size, pts < 0 ? 0 : pts, 0);
                            ex.advance();
                        }
                    }
                }
                int outIdx = dec.dequeueOutputBuffer(info, 10000);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = dec.getOutputFormat();
                    channels = Math.max(1, of.getInteger(MediaFormat.KEY_CHANNEL_COUNT, channels));
                    sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE, sampleRate);
                    idle = 0;
                } else if (outIdx >= 0) {
                    idle = 0;
                    if (info.size > 0) {
                        ByteBuffer ob = dec.getOutputBuffer(outIdx);
                        if (ob != null) {
                            ob.position(info.offset);
                            ob.limit(info.offset + info.size);
                            ob.order(ByteOrder.LITTLE_ENDIAN);
                            int n = info.size / 2;
                            if (accLen + n > acc.length) {
                                int cap = Math.max(acc.length * 2, accLen + n);
                                short[] grown = new short[cap];
                                System.arraycopy(acc, 0, grown, 0, accLen);
                                acc = grown;
                            }
                            for (int i = 0; i < n; i++) acc[accLen + i] = ob.getShort();
                            accLen += n;
                            frames = accLen / Math.max(1, channels);
                        }
                    }
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    dec.releaseOutputBuffer(outIdx, false);
                    if (eos || frames >= maxFrames) outputDone = true;
                } else {
                    idle++;
                    if (idle > 400) break; // ~4s 无输出，放弃原声
                }
            }
            Pcm p = new Pcm();
            p.samples = new short[accLen];
            System.arraycopy(acc, 0, p.samples, 0, accLen);
            p.channels = Math.max(1, channels);
            p.sampleRate = sampleRate > 0 ? sampleRate : 44100;
            return p;
        } finally {
            if (dec != null) {
                try { dec.stop(); } catch (Throwable ignored) {}
                try { dec.release(); } catch (Throwable ignored) {}
            }
            try { ex.release(); } catch (Throwable ignored) {}
        }
    }

    /** 重采样为 44.1kHz 立体声（交错 short）。 */
    public static short[] toStereo44100(short[] in, int inCh, int inSr) {
        if (in == null || in.length == 0) return new short[0];
        if (inCh <= 0) inCh = 1;
        if (inSr <= 0) inSr = 44100;
        int inFrames = in.length / inCh;
        if (inFrames <= 0) return new short[0];
        int outFrames = (int) Math.round(inFrames * (double) SR / inSr);
        if (outFrames <= 0) return new short[0];
        short[] out = new short[outFrames * 2];
        double ratio = (double) inSr / SR;
        for (int i = 0; i < outFrames; i++) {
            double p = i * ratio;
            int i0 = (int) p;
            if (i0 >= inFrames) i0 = inFrames - 1;
            int i1 = Math.min(i0 + 1, inFrames - 1);
            double frac = p - i0;
            int l0 = in[i0 * inCh];
            int r0 = inCh >= 2 ? in[i0 * inCh + 1] : l0;
            int l1 = in[i1 * inCh];
            int r1 = inCh >= 2 ? in[i1 * inCh + 1] : l1;
            out[i * 2] = (short) Math.round(l0 + (l1 - l0) * frac);
            out[i * 2 + 1] = (short) Math.round(r0 + (r1 - r0) * frac);
        }
        return out;
    }

    // ---------------------------------------------------------------- 字幕分行

    private static boolean isSoftPunct(char c) {
        return "，,、；;：:".indexOf(c) >= 0;
    }

    private static boolean isHardPunct(char c) {
        return "。！？!?…".indexOf(c) >= 0;
    }

    private static boolean isAnyPunct(char c) {
        return isSoftPunct(c) || isHardPunct(c) || c == '\n' || c == '—' || c == '”' || c == '’';
    }

    /** 把一段解说词切成适合竖屏/横屏字幕的短行。 */
    public static List<String> splitLines(String text, int maxChars) {
        List<String> raw = new ArrayList<>();
        if (text == null) return raw;
        String t = text.replace("\r", "").replace("\n", "，").trim();
        if (t.isEmpty()) return raw;
        // 1. 按标点切成小句
        List<String> clauses = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            cur.append(c);
            if (isSoftPunct(c) || isHardPunct(c)) {
                String s = cur.toString().trim();
                if (!s.isEmpty()) clauses.add(s);
                cur.setLength(0);
            }
        }
        if (cur.length() > 0) {
            String s = cur.toString().trim();
            if (!s.isEmpty()) clauses.add(s);
        }
        // 2. 过长的句子再硬切
        for (String c : clauses) {
            String rest = c;
            while (rest.length() > maxChars) {
                int cut = maxChars;
                // 尽量在英文/数字边界切
                while (cut > maxChars / 2 && isAsciiWord(rest.charAt(cut - 1)) && isAsciiWord(rest.charAt(cut))) cut--;
                raw.add(rest.substring(0, cut));
                rest = rest.substring(cut);
            }
            if (!rest.isEmpty()) raw.add(rest);
        }
        // 3. 贪心合并短句成行
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (String c : raw) {
            String probe = line + c;
            if (line.length() > 0 && probe.length() > maxChars) {
                lines.add(line.toString());
                line.setLength(0);
            }
            line.append(c);
        }
        if (line.length() > 0) lines.add(line.toString());
        // 4. 清理显示串（去掉行尾软标点；避免行首是标点）
        List<String> out = new ArrayList<>();
        for (String l : lines) {
            String s = l.trim();
            while (s.length() > 0 && isSoftPunct(s.charAt(s.length() - 1))) s = s.substring(0, s.length() - 1);
            while (s.length() > 0 && isAnyPunct(s.charAt(0)) && s.charAt(0) != '“' && s.charAt(0) != '‘') s = s.substring(1);
            s = s.trim();
            if (!s.isEmpty()) out.add(s);
        }
        if (out.isEmpty()) out.add(t.length() > maxChars ? t.substring(0, maxChars) : t);
        return out;
    }

    private static boolean isAsciiWord(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static double charWeight(char c) {
        if (isAnyPunct(c)) return 0.32;
        return 1.0;
    }

    // ---------------------------------------------------------------- 旁白时间线

    /** 把各段 TTS 音频拼成完整旁白（带开头停顿/段间停顿/结尾停顿），并生成字幕时间轴。 */
    public static Narration buildNarration(List<SegAudio> segs, boolean vertical) {
        return buildNarration(segs, vertical, 0, 0);
    }

    /**
     * 带时长对齐的旁白拼装：如果旁白比目标略短（≤4.5 秒），自动在结尾补一段留白，
     * 让画面能完整播放到目标时长，而不是说完就匆匆结束。
     */
    public static Narration buildNarration(List<SegAudio> segs, boolean vertical, long desiredTotalMs, long sourceDurMs) {
        return buildNarration(segs, vertical, desiredTotalMs, sourceDurMs, 160, 140, 450);
    }

    /** 可自定义段间留白 / 开头停顿 / 结尾停顿：交叉式解说用更长留白，让原声和音乐透口气。 */
    public static Narration buildNarration(List<SegAudio> segs, boolean vertical, long desiredTotalMs, long sourceDurMs,
                                           int gapMs, int leadMs, int tailMs) {
        Narration n = new Narration();
        if (segs == null) segs = new ArrayList<>();
        int leadFrames = SR * Math.max(0, leadMs) / 1000;
        int gapFrames = SR * Math.max(0, gapMs) / 1000;
        int defaultTail = SR * Math.max(0, tailMs) / 1000;
        int maxChars = 13;
        List<short[]> stereos = new ArrayList<>();
        int contentFrames = leadFrames;
        for (int i = 0; i < segs.size(); i++) {
            SegAudio s = segs.get(i);
            short[] st = toStereo44100(s.mono, 1, s.sampleRate > 0 ? s.sampleRate : 16000);
            stereos.add(st);
            contentFrames += st.length / 2;
            if (i < segs.size() - 1) contentFrames += gapFrames;
        }
        int tailFrames = defaultTail;
        if (desiredTotalMs > 0) {
            long limitMs = desiredTotalMs;
            if (sourceDurMs > 0) limitMs = Math.min(limitMs, sourceDurMs);
            long naturalMs = (long) (contentFrames + defaultTail) * 1000L / SR;
            long extraMs = limitMs - naturalMs;
            if (extraMs > 0 && extraMs <= 4500) tailFrames += (int) (extraMs * SR / 1000);
        }
        int totalFrames = contentFrames + tailFrames;
        short[] out = new short[totalFrames * 2];
        int cursor = leadFrames;
        for (int i = 0; i < segs.size(); i++) {
            SegAudio s = segs.get(i);
            short[] st = stereos.get(i);
            int frames = st.length / 2;
            System.arraycopy(st, 0, out, cursor * 2, st.length);
            long segStartMs = Math.round(cursor * 1000.0 / SR);
            long segEndMs = Math.round((cursor + frames) * 1000.0 / SR);
            List<String> lines = splitLines(s.text, maxChars);
            double totalW = 0;
            int[] lw = new int[lines.size()];
            for (int k = 0; k < lines.size(); k++) {
                double w = 0;
                String line = lines.get(k);
                for (int c = 0; c < line.length(); c++) w += charWeight(line.charAt(c));
                lw[k] = Math.max(1, (int) Math.round(w * 100));
                totalW += lw[k];
            }
            long segDur = Math.max(1, segEndMs - segStartMs);
            long acc = 0;
            long prevMs = segStartMs;
            for (int k = 0; k < lines.size(); k++) {
                acc += lw[k];
                long endMs = (k == lines.size() - 1) ? segEndMs : segStartMs + Math.round(segDur * (acc / totalW));
                if (endMs <= prevMs) endMs = prevMs + 1;
                n.cues.add(new Cue(prevMs, endMs, lines.get(k)));
                prevMs = endMs;
            }
            cursor += frames + (i < segs.size() - 1 ? gapFrames : 0);
        }
        n.stereo = out;
        n.totalMs = Math.round(totalFrames * 1000.0 / SR);
        return n;
    }

    /**
     * 时间轴对齐版旁白拼装（用于「视频原声文案直接成稿」）：
     * 每一句旁白都放在它在原视频里对应的时间点附近播放，画面说到哪、解说就同步到哪；
     * 如果上一句配音较长，下一句自动顺延 50ms 防重叠，但不会提前到上一句之前。
     * 成片总时长取目标时长与旁白结束时间中的较大值，保证整段视频都能播完。
     */
    public static Narration buildNarrationTimed(List<SegAudio> segs, boolean vertical, long targetTotalMs) {
        Narration n = new Narration();
        if (segs == null) segs = new ArrayList<>();
        int leadFrames = SR * 80 / 1000;
        int gapFrames = SR * 120 / 1000;
        int tailFrames = SR * 380 / 1000;
        int maxChars = 13;
        int count = segs.size();
        List<short[]> stereos = new ArrayList<>();
        int[] starts = new int[count];
        int prevEnd = -1;
        int maxEnd = 0;
        for (int i = 0; i < count; i++) {
            SegAudio s = segs.get(i);
            short[] st = toStereo44100(s.mono, 1, s.sampleRate > 0 ? s.sampleRate : 16000);
            stereos.add(st);
            int frames = st.length / 2;
            long wantMs = s.startMs >= 0 ? s.startMs : 0;
            int start = (int) Math.min(Integer.MAX_VALUE / 4, wantMs * SR / 1000L);
            if (start < leadFrames) start = leadFrames;
            if (prevEnd >= 0 && start < prevEnd + gapFrames) start = prevEnd + gapFrames;
            starts[i] = start;
            prevEnd = start + frames;
            if (prevEnd > maxEnd) maxEnd = prevEnd;
        }
        int desiredFrames = targetTotalMs > 0 ? (int) Math.min(Integer.MAX_VALUE / 4, targetTotalMs * SR / 1000L) : 0;
        int totalFrames = Math.max(desiredFrames, maxEnd + tailFrames);
        if (totalFrames < leadFrames + tailFrames) totalFrames = leadFrames + tailFrames;
        short[] out = new short[totalFrames * 2];
        for (int i = 0; i < count; i++) {
            SegAudio s = segs.get(i);
            short[] st = stereos.get(i);
            int frames = st.length / 2;
            int start = starts[i];
            System.arraycopy(st, 0, out, start * 2, st.length);
            long segStartMs = Math.round(start * 1000.0 / SR);
            long segEndMs = Math.round((start + frames) * 1000.0 / SR);
            List<String> lines = splitLines(s.text, maxChars);
            double totalW = 0;
            int[] lw = new int[lines.size()];
            for (int k = 0; k < lines.size(); k++) {
                double w = 0;
                String line = lines.get(k);
                for (int c = 0; c < line.length(); c++) w += charWeight(line.charAt(c));
                lw[k] = Math.max(1, (int) Math.round(w * 100));
                totalW += lw[k];
            }
            long segDur = Math.max(1, segEndMs - segStartMs);
            long acc = 0;
            long prevMs = segStartMs;
            for (int k = 0; k < lines.size(); k++) {
                acc += lw[k];
                long endMs = (k == lines.size() - 1) ? segEndMs : segStartMs + Math.round(segDur * (acc / totalW));
                if (endMs <= prevMs) endMs = prevMs + 1;
                n.cues.add(new Cue(prevMs, endMs, lines.get(k)));
                prevMs = endMs;
            }
        }
        n.stereo = out;
        n.totalMs = Math.round(totalFrames * 1000.0 / SR);
        return n;
    }

    // ---------------------------------------------------------------- 混音 + AAC 编码

    /** 原声降混旁白并编码为 AAC m4a。duckGain=0 时不保留原声。 */
    public static void mixToM4a(File sourceVideo, short[] narrationStereo, int duckGainPct, File outM4a, CancelCheck cancel) throws Exception {
        mixToM4a(sourceVideo, narrationStereo, duckGainPct, outM4a, cancel, false);
    }

    /**
     * @param dynamicDuck true=交叉式闪避：旁白说话时原声压到 duckGain，旁白留白 / 跳过解说时原声恢复到 92%，
     *                    这样“该不解说的地方”能听到原片台词或音乐，不再从头到尾一条旁白压到底。
     */
    public static void mixToM4a(File sourceVideo, short[] narrationStereo, int duckGainPct, File outM4a, CancelCheck cancel, boolean dynamicDuck) throws Exception {
        mixToM4a(sourceVideo, narrationStereo, duckGainPct, outM4a, cancel, dynamicDuck, 82);
    }

    /** restorePct：旁白停顿、原声回弹时的原声音量百分比（AI 模式会调得很低，避免原声台词突然盖出来/重复）。 */
    public static void mixToM4a(File sourceVideo, short[] narrationStereo, int duckGainPct, File outM4a, CancelCheck cancel,
                                boolean dynamicDuck, int restorePct) throws Exception {
        int frames = narrationStereo.length / 2;
        short[] orig = null;
        if (duckGainPct > 0) {
            try {
                Pcm p = decodeAudio(sourceVideo, Math.round(frames * 1000.0 / SR) + 250);
                if (p != null && p.samples.length > 0) {
                    orig = toStereo44100(p.samples, p.channels, p.sampleRate);
                }
            } catch (Throwable ignored) {
                orig = null;
            }
        }
        short[] mixed = new short[frames * 2];
        float duck = Math.max(0f, Math.min(1f, duckGainPct / 100f));
        float restore = Math.max(0f, Math.min(1f, restorePct / 100f));
        double origFadeIn = SR * 0.25;
        double origFadeOut = SR * 0.9;
        double narrFadeOut = SR * 0.25;
        double origFrames = orig == null ? 0 : orig.length / 2.0;
        // 交叉式闪避：预先标出旁白说话区间（带 60ms 提前量，保证人声出来前原声已经压低）
        boolean[] active = null;
        if (dynamicDuck && orig != null) {
            active = new boolean[frames];
            int pre = SR * 60 / 1000;
            boolean prev = false;
            for (int i = 0; i < frames; i++) {
                int lv = Math.abs(narrationStereo[i * 2]) + Math.abs(narrationStereo[i * 2 + 1]);
                boolean on = lv > 360;
                active[i] = on;
                if (on && !prev) {
                    int from = Math.max(0, i - pre);
                    for (int j = from; j < i; j++) active[j] = true;
                }
                prev = on;
            }
        }
        float duckState = restore;
        float attack = 1f - (float) Math.exp(-1.0 / (0.016 * SR));
        float release = 1f - (float) Math.exp(-1.0 / (0.160 * SR));
        for (int i = 0; i < frames; i++) {
            if ((i & 0x3fff) == 0 && cancel != null && cancel.isCancelled()) throw new VideoApi.CancelledException();
            float nl = narrationStereo[i * 2] / 32768f;
            float nr = narrationStereo[i * 2 + 1] / 32768f;
            // 旁白结尾淡出
            double nRemain = frames - i;
            if (nRemain < narrFadeOut) {
                float f = (float) (nRemain / narrFadeOut);
                nl *= f;
                nr *= f;
            }
            float l = nl, r = nr;
            if (orig != null && i < orig.length / 2) {
                float env;
                if (active != null) {
                    float target = active[i] ? duck : restore;
                    if (target < duckState) duckState += (target - duckState) * attack;
                    else duckState += (target - duckState) * release;
                    env = duckState * (float) origFadeInFactor(i, origFadeIn, origFrames, origFadeOut);
                } else {
                    env = (float) (duck * origFadeInFactor(i, origFadeIn, origFrames, origFadeOut));
                }
                l += (orig[i * 2] / 32768f) * env;
                r += (orig[i * 2 + 1] / 32768f) * env;
            }
            mixed[i * 2] = softClipToShort(l);
            mixed[i * 2 + 1] = softClipToShort(r);
        }
        encodeAac(mixed, SR, 2, outM4a);
    }

    private static double origFadeInFactor(int i, double fadeIn, double total, double fadeOut) {
        double f = 1.0;
        if (i < fadeIn) f = i / fadeIn;
        double remain = total - i;
        if (remain < fadeOut) f = Math.min(f, Math.max(0, remain / fadeOut));
        return f;
    }

    private static short softClipToShort(float x) {
        if (x > 0.92f) x = 0.92f + (float) Math.tanh((x - 0.92f) * 3.0) * 0.08f;
        else if (x < -0.92f) x = -0.92f - (float) Math.tanh((-x - 0.92f) * 3.0) * 0.08f;
        int v = Math.round(x * 32767f);
        if (v > 32767) v = 32767;
        if (v < -32768) v = -32768;
        return (short) v;
    }

    /** 16-bit PCM 编码为 AAC m4a。 */
    public static void encodeAac(short[] pcm, int sampleRate, int channels, File out) throws Exception {
        if (pcm == null || pcm.length == 0) throw new IOException("混音音频为空");
        if (out.exists()) out.delete();
        MediaCodec codec = MediaCodec.createEncoderByType("audio/mp4a-latm");
        MediaFormat fmt = MediaFormat.createAudioFormat("audio/mp4a-latm", sampleRate, channels);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, 128000);
        fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32768);
        MediaMuxer muxer = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        boolean muxerStarted = false;
        boolean success = false;
        try {
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            int track = -1;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long totalFrames = pcm.length / channels;
            long fedFrames = 0;
            boolean inputDone = false, outputDone = false;
            while (!outputDone) {
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer ib = codec.getInputBuffer(inIdx);
                        if (ib != null) {
                            ib.clear();
                            long remainFrames = totalFrames - fedFrames;
                            if (remainFrames <= 0) {
                                long pts = fedFrames * 1000000L / sampleRate;
                                codec.queueInputBuffer(inIdx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                int n = (int) Math.min(remainFrames, 2048);
                                ib.order(ByteOrder.LITTLE_ENDIAN);
                                for (int i = 0; i < n * channels; i++) {
                                    ib.putShort(pcm[(int) (fedFrames * channels) + i]);
                                }
                                int bytes = n * channels * 2;
                                long pts = fedFrames * 1000000L / sampleRate;
                                codec.queueInputBuffer(inIdx, 0, bytes, pts, 0);
                                fedFrames += n;
                            }
                        }
                    }
                }
                int outIdx = codec.dequeueOutputBuffer(info, 10000);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxerStarted) {
                        MediaFormat of = codec.getOutputFormat();
                        track = muxer.addTrack(of);
                        muxer.start();
                        muxerStarted = true;
                    }
                } else if (outIdx >= 0) {
                    ByteBuffer ob = codec.getOutputBuffer(outIdx);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0;
                    if (info.size > 0 && muxerStarted && ob != null) {
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        muxer.writeSampleData(track, ob, info);
                    }
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    codec.releaseOutputBuffer(outIdx, false);
                    if (eos) outputDone = true;
                }
            }
            if (muxerStarted) {
                muxer.stop();
                muxerStarted = false;
                success = true;
            } else {
                throw new IOException("AAC 编码器没有输出音频数据");
            }
        } finally {
            try { codec.stop(); } catch (Throwable ignored) {}
            try { codec.release(); } catch (Throwable ignored) {}
            if (muxerStarted) { try { muxer.stop(); } catch (Throwable ignored) {} }
            try { muxer.release(); } catch (Throwable ignored) {}
            if (!success) { try { out.delete(); } catch (Throwable ignored) {} }
        }
        if (!out.exists() || out.length() < 100) throw new IOException("AAC 音频编码失败");
    }

    // ---------------------------------------------------------------- 最终封装

    /** 把无声视频轨和 AAC 音轨（m4a）封装成最终 MP4。 */
    public static void mux(File videoFile, File audioFile, File outFile) throws Exception {
        if (outFile.exists()) outFile.delete();
        MediaExtractor vEx = new MediaExtractor();
        MediaExtractor aEx = new MediaExtractor();
        MediaMuxer muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        boolean started = false;
        boolean success = false;
        try {
            vEx.setDataSource(videoFile.getAbsolutePath());
            int vTrack = -1;
            MediaFormat vFmt = null;
            for (int i = 0; i < vEx.getTrackCount(); i++) {
                MediaFormat f = vEx.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) { vTrack = i; vFmt = f; break; }
            }
            if (vTrack < 0 || vFmt == null) throw new IOException("渲染结果缺少画面轨道");
            vEx.selectTrack(vTrack);

            aEx.setDataSource(audioFile.getAbsolutePath());
            int aTrack = -1;
            MediaFormat aFmt = null;
            for (int i = 0; i < aEx.getTrackCount(); i++) {
                MediaFormat f = aEx.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) { aTrack = i; aFmt = f; break; }
            }
            if (aTrack < 0 || aFmt == null) throw new IOException("混音结果缺少音频轨道");
            aEx.selectTrack(aTrack);

            int outV = muxer.addTrack(vFmt);
            int outA = muxer.addTrack(aFmt);
            muxer.start();
            started = true;

            ByteBuffer vBuf = ByteBuffer.allocateDirect(4 * 1024 * 1024);
            ByteBuffer aBuf = ByteBuffer.allocateDirect(2 * 1024 * 1024);
            MediaCodec.BufferInfo vInfo = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo aInfo = new MediaCodec.BufferInfo();
            boolean vHas = readNext(vEx, vBuf, vInfo);
            boolean aHas = readNext(aEx, aBuf, aInfo);
            if (!vHas) throw new IOException("渲染结果没有可读取的画面帧");
            if (!aHas) throw new IOException("混音结果没有可读取的音频帧");
            long lastV = -1, lastA = -1;
            while (vHas || aHas) {
                if (vHas && (!aHas || vInfo.presentationTimeUs <= aInfo.presentationTimeUs)) {
                    if (vInfo.presentationTimeUs <= lastV) vInfo.presentationTimeUs = lastV + 1;
                    lastV = vInfo.presentationTimeUs;
                    muxer.writeSampleData(outV, vBuf, vInfo);
                    vHas = readNext(vEx, vBuf, vInfo);
                } else {
                    if (aInfo.presentationTimeUs <= lastA) aInfo.presentationTimeUs = lastA + 1;
                    lastA = aInfo.presentationTimeUs;
                    muxer.writeSampleData(outA, aBuf, aInfo);
                    aHas = readNext(aEx, aBuf, aInfo);
                }
            }
            muxer.stop();
            started = false;
            success = true;
        } finally {
            if (started) { try { muxer.stop(); } catch (Throwable ignored) {} }
            try { muxer.release(); } catch (Throwable ignored) {}
            try { vEx.release(); } catch (Throwable ignored) {}
            try { aEx.release(); } catch (Throwable ignored) {}
            if (!success) { try { outFile.delete(); } catch (Throwable ignored) {} }
        }
        if (!outFile.exists() || outFile.length() < 1024) throw new IOException("最终封装失败：输出文件为空");
        validateFinal(outFile);
    }

    private static boolean readNext(MediaExtractor ex, ByteBuffer buf, MediaCodec.BufferInfo info) {
        buf.clear();
        int size = ex.readSampleData(buf, 0);
        if (size < 0) return false;
        long pts = ex.getSampleTime();
        if (pts < 0) pts = 0;
        info.offset = 0;
        info.size = size;
        info.presentationTimeUs = pts;
        info.flags = ex.getSampleFlags();
        ex.advance();
        return true;
    }

    private static void validateFinal(File f) throws IOException {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            boolean v = false, a = false;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat fm = ex.getTrackFormat(i);
                String mime = fm.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                if (mime.startsWith("video/")) v = true;
                if (mime.startsWith("audio/")) a = true;
            }
            if (!v) throw new IOException("成片缺少画面轨道");
            if (!a) throw new IOException("成片缺少音频轨道");
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("成片无法解析：" + (e.getMessage() == null ? "未知错误" : e.getMessage()));
        } finally {
            try { ex.release(); } catch (Throwable ignored) {}
        }
    }
}
