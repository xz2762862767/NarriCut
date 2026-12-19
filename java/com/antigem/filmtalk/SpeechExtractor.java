package com.antigem.filmtalk;

import android.content.Context;
import android.content.res.AssetManager;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.HomophoneReplacerConfig;
import com.k2fsa.sherpa.onnx.KaldiModelConfig;
import com.k2fsa.sherpa.onnx.OfflineCanaryModelConfig;
import com.k2fsa.sherpa.onnx.OfflineCohereTranscribeModelConfig;
import com.k2fsa.sherpa.onnx.OfflineCtcFstDecoderConfig;
import com.k2fsa.sherpa.onnx.OfflineDolphinModelConfig;
import com.k2fsa.sherpa.onnx.OfflineFireRedAsrCtcModelConfig;
import com.k2fsa.sherpa.onnx.OfflineFireRedAsrModelConfig;
import com.k2fsa.sherpa.onnx.OfflineFunAsrNanoModelConfig;
import com.k2fsa.sherpa.onnx.OfflineMedAsrCtcModelConfig;
import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig;
import com.k2fsa.sherpa.onnx.OfflineOmnilingualAsrCtcModelConfig;
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig;
import com.k2fsa.sherpa.onnx.OfflineQwen3AsrModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult;
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig;
import com.k2fsa.sherpa.onnx.OfflineStream;
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig;
import com.k2fsa.sherpa.onnx.OfflineW2vBertCtcModelConfig;
import com.k2fsa.sherpa.onnx.OfflineWenetCtcModelConfig;
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig;
import com.k2fsa.sherpa.onnx.OfflineZipformerCtcModelConfig;
import com.k2fsa.sherpa.onnx.QnnConfig;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 纯本地「视频原声文案」提取器（带时间戳分段）：
 * 用内置离线 Paraformer 中文语音识别模型，把上传视频里的原声对白 / 解说自动转成文字，
 * 并按每句话在原视频中出现的时间记录 startMs / endMs，供解说词直接使用并按时间轴同步配音。
 * 不联网、不调用云端；识别不到有效人声时返回空列表，由调用方退回画面场景解说。
 */
public final class SpeechExtractor {
    private SpeechExtractor() {}

    public interface Progress {
        void onProgress(int percent, String message);
    }

    public interface CancelCheck {
        void check() throws Exception;
    }

    /** 一句视频原声文案及其在原视频中的大致时间位置。 */
    public static class Segment {
        public long startMs;
        public long endMs;
        public String text;
    }

    private static final String ASSET_DIR = "asr/sensevoice";
    private static final String READY_MARK = ".ready_v1";
    private static final int SR = 16000;
    private static final String[] JUNK = {
            "谢谢观看", "谢谢收看", "感谢观看", "感谢您的观看", "请不吝点赞", "点赞订阅", "订阅转发",
            "打赏支持", "字幕由", "Amara", "未经作者授权", "禁止转载", "下期再见", "谢谢大家",
            "请订阅", "欢迎订阅", "转发打赏", "明镜需要您的支持", "栏目"
    };

    private static File prepare(Context ctx, Progress p) throws IOException {
        AssetManager am = ctx.getAssets();
        File dir = new File(new File(ctx.getFilesDir(), "asr"), "sensevoice");
        File mark = new File(dir, READY_MARK);
        String[] files;
        try {
            files = am.list(ASSET_DIR);
        } catch (IOException e) {
            files = null;
        }
        if (files == null || files.length == 0) throw new IOException("安装包缺少离线语音识别模型");
        Arrays.sort(files);
        if (mark.exists() && dir.isDirectory()) {
            boolean all = true;
            for (String f : files) {
                File df = new File(dir, f);
                if (!df.exists() || df.length() <= 0) { all = false; break; }
            }
            if (all) return dir;
        }
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建语音识别模型目录");
        File[] olds = dir.listFiles();
        if (olds != null) for (File f : olds) { try { f.delete(); } catch (Exception ignored) {} }
        byte[] buf = new byte[65536];
        int idx = 0;
        for (int i = 0; i < files.length; i++) {
            String name = files[i];
            if (name == null || name.isEmpty() || name.startsWith(".")) continue;
            idx++;
            if (p != null) p.onProgress(-1, "首次使用，正在释放离线语音识别模型 " + idx + "/" + files.length + "…");
            InputStream in = null;
            FileOutputStream out = null;
            try {
                in = am.open(ASSET_DIR + "/" + name);
                out = new FileOutputStream(new File(dir, name));
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.flush();
            } catch (IOException e) {
                throw new IOException("释放语音识别模型失败：" + e.getMessage());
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
        return dir;
    }

    private static OfflineRecognizer createRecognizer(File dir) {
        String model = new File(dir, "model.int8.onnx").getAbsolutePath();
        String tokens = new File(dir, "tokens.txt").getAbsolutePath();
        int threads = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() - 1));
        // SenseVoice-Small（2024-07-17 int8）：中英日韩粤多语种，中文准确率更高，并支持标点与数字规范化
        OfflineSenseVoiceModelConfig sense = new OfflineSenseVoiceModelConfig(model, "zh", true, new QnnConfig());
        OfflineModelConfig mc = new OfflineModelConfig(
                new OfflineTransducerModelConfig(), new OfflineParaformerModelConfig(), new OfflineWhisperModelConfig(),
                new OfflineFireRedAsrModelConfig(), new OfflineMoonshineModelConfig(),
                new OfflineNemoEncDecCtcModelConfig(), sense,
                new OfflineDolphinModelConfig(), new OfflineZipformerCtcModelConfig(),
                new OfflineWenetCtcModelConfig(), new OfflineOmnilingualAsrCtcModelConfig(),
                new OfflineMedAsrCtcModelConfig(), new OfflineFunAsrNanoModelConfig(),
                new OfflineQwen3AsrModelConfig(), new OfflineFireRedAsrCtcModelConfig(),
                new OfflineCanaryModelConfig(), new OfflineCohereTranscribeModelConfig(),
                new OfflineW2vBertCtcModelConfig(), new KaldiModelConfig(),
                "", threads, false, "cpu", "", tokens, "", "");
        OfflineRecognizerConfig cfg = new OfflineRecognizerConfig(
                new FeatureConfig(SR, 80, 0f), mc, new HomophoneReplacerConfig(),
                "greedy_search", 4, "", 1.5f, "", "", 0f, new OfflineCtcFstDecoderConfig());
        return new OfflineRecognizer(null, cfg);
    }

    /**
     * 识别视频原声并返回带时间戳的句子列表。识别不到有效内容时返回空列表；
     * 模型 / 识别失败会抛异常，由调用方降级处理。
     */
    public static List<Segment> transcribeSegments(Context ctx, File source, long maxMs, Progress cb, CancelCheck cancel) throws Exception {
        List<Segment> result = new ArrayList<>();
        if (cancel != null) cancel.check();
        if (cb != null) cb.onProgress(-1, "正在读取视频原声…");
        AudioMixer.Pcm pcm = AudioMixer.decodeAudio(source, maxMs > 0 ? maxMs : 0);
        if (pcm == null || pcm.samples == null || pcm.samples.length < 8000) return result;
        if (cancel != null) cancel.check();
        float[] audio = toMono16k(pcm);
        if (audio.length < SR / 2) return result;

        File dir = prepare(ctx, cb);
        if (cancel != null) cancel.check();
        if (cb != null) cb.onProgress(-1, "正在加载离线语音识别模型…");
        OfflineRecognizer rec = null;
        try {
            rec = createRecognizer(dir);
            int totalSamples = audio.length;
            int approxChunks = Math.max(1, (int) Math.ceil(totalSamples / (double) (7 * SR)));
            int pos = 0;
            int done = 0;
            int totalChars = 0;
            while (pos < totalSamples) {
                if (cancel != null) cancel.check();
                int chunkStart = pos;
                int remain = totalSamples - pos;
                int end;
                // 5~9 秒切一段（在安静点切），每段越短，句子起止时间估计越贴近原视频
                if (remain <= 10 * SR) end = totalSamples;
                else end = pickQuietCut(audio, pos + (int)(4.5 * SR), pos + (int)(9.5 * SR));
                int len = end - pos;
                if (len < SR / 2) break;
                float[] chunk = Arrays.copyOfRange(audio, pos, end);
                pos = end;
                done++;
                if (cb != null) cb.onProgress(-1, "正在识别原声台词 " + done + "/" + approxChunks + "…");
                if (rms(chunk) < 0.0028f) continue; // 静音 / 极低音量跳过
                // 去掉这一段首尾的静音，用真正有人声的范围作为识别输入和时间戳范围，时间定位更准
                int s0 = speechStart(chunk);
                int s1 = speechEnd(chunk);
                if (s1 - s0 < SR / 5) continue;
                float[] recChunk = Arrays.copyOfRange(chunk, s0, s1);
                String raw = "";
                OfflineStream stream = null;
                try {
                    stream = rec.createStream();
                    stream.acceptWaveform(recChunk, SR);
                    rec.decode(stream);
                    OfflineRecognizerResult res = rec.getResult(stream);
                    if (res != null) raw = res.getText();
                } catch (Throwable t) {
                    raw = "";
                } finally {
                    if (stream != null) { try { stream.release(); } catch (Throwable ignored) {} }
                }
                String clean = cleanText(raw);
                if (!isMeaningful(clean)) continue;
                long chunkStartMs = Math.round((chunkStart + s0) * 1000.0 / SR);
                long chunkEndMs = Math.round((chunkStart + s1) * 1000.0 / SR);
                List<String> pieces = splitSentences(clean);
                if (pieces.isEmpty()) continue;
                int totalWeight = 0;
                int[] weights = new int[pieces.size()];
                for (int i = 0; i < pieces.size(); i++) {
                    weights[i] = Math.max(1, pieces.get(i).length());
                    totalWeight += weights[i];
                }
                long acc = 0;
                long chunkDur = Math.max(1, chunkEndMs - chunkStartMs);
                for (int i = 0; i < pieces.size(); i++) {
                    if (totalChars >= 1200 || result.size() >= 60) break;
                    Segment sg = new Segment();
                    sg.startMs = chunkStartMs + Math.round(chunkDur * (acc / (double) totalWeight));
                    acc += weights[i];
                    sg.endMs = chunkStartMs + Math.round(chunkDur * (acc / (double) totalWeight));
                    if (sg.endMs <= sg.startMs) sg.endMs = sg.startMs + 500;
                    sg.text = pieces.get(i);
                    result.add(sg);
                    totalChars += sg.text.length();
                }
                if (totalChars >= 1200 || result.size() >= 60) break;
            }
            if (cb != null) cb.onProgress(-1, "原声台词识别完成");
            return result;
        } finally {
            if (rec != null) { try { rec.release(); } catch (Throwable ignored) {} }
        }
    }

    /** 把识别出的整段文字按标点 / 语义边界拆成适合配音和字幕的原句，不添加任何额外文字。 */
    private static List<String> splitSentences(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        String s = text.replace("\r", "").replace("\n", "。").trim();
        if (s.isEmpty()) return out;
        // 先按句末标点 / 逗号切，长句再在语义边界前切，尽量保留原话完整
        String[] rough = s.split("(?<=[。！？!?；;])");
        for (String r : rough) {
            String p = r.trim();
            while (p.startsWith("，") || p.startsWith(",") || p.startsWith("、")) p = p.substring(1).trim();
            if (p.length() < 2) continue;
            while (p.length() > 26) {
                int cut = -1;
                int bestDist = 999;
                for (int pos = 7; pos <= 20 && pos < p.length() - 4; pos++) {
                    if (!isClauseStart(p, pos)) continue;
                    int dist = Math.abs(pos - 14);
                    if (dist < bestDist) { bestDist = dist; cut = pos; }
                }
                if (cut < 7) cut = Math.min(p.length() - 4, 15);
                String head = p.substring(0, cut).trim();
                if (head.length() >= 2) out.add(head);
                p = p.substring(cut).trim();
            }
            if (p.length() >= 2) out.add(p);
            if (out.size() >= 20) break;
        }
        return out;
    }

    private static boolean isClauseStart(String p, int pos) {
        if (pos <= 0 || pos >= p.length()) return false;
        char c = p.charAt(pos);
        if ("他她它我你但而".indexOf(c) >= 0) return true;
        String t = p.substring(pos);
        return t.startsWith("结果") || t.startsWith("于是") || t.startsWith("然后") || t.startsWith("最后")
                || t.startsWith("下一秒") || t.startsWith("对面") || t.startsWith("此时") || t.startsWith("镜头")
                || t.startsWith("可是") || t.startsWith("但是") || t.startsWith("不过") || t.startsWith("然而")
                || t.startsWith("这一") || t.startsWith("那");
    }

    private static String cleanText(String raw) {
        if (raw == null) return "";
        String t = raw.replace("\r", "").replace("\n", " ").trim();
        t = t.replaceAll("\\s+", "");
        t = t.replaceAll("^[，。！？、,.!?\\-—~～]+", "");
        return t.trim();
    }

    private static boolean isMeaningful(String t) {
        if (t == null || t.length() < 2) return false;
        int han = 0, other = 0;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c >= 0x4e00 && c <= 0x9fff) han++;
            else if (Character.isLetterOrDigit(c)) other++;
        }
        if (han + other < 2) return false;
        boolean allSame = true;
        for (int i = 1; i < t.length(); i++) if (t.charAt(i) != t.charAt(0)) { allSame = false; break; }
        if (allSame) return false;
        if (t.length() <= 20) {
            for (String j : JUNK) {
                if (t.contains(j)) return false;
            }
        }
        return true;
    }

    /** 在片段开头找第一段明显人声（20ms 窗口 RMS > 0.006），返回其起点。 */
    private static int speechStart(float[] a) {
        int win = SR / 50;
        int step = Math.max(1, win / 2);
        for (int p = 0; p + win <= a.length; p += step) {
            if (rmsRange(a, p, p + win) > 0.006f) return p;
        }
        return 0;
    }

    /** 在片段结尾找最后一段明显人声，返回其终点。 */
    private static int speechEnd(float[] a) {
        int win = SR / 50;
        int step = Math.max(1, win / 2);
        for (int p = a.length - win; p >= 0; p -= step) {
            if (rmsRange(a, p, p + win) > 0.006f) return Math.min(a.length, p + win);
        }
        return a.length;
    }

    private static float rmsRange(float[] a, int from, int to) {
        double sum = 0;
        int cnt = 0;
        for (int i = from; i < to; i++) { sum += a[i] * a[i]; cnt++; }
        return cnt == 0 ? 0f : (float) Math.sqrt(sum / cnt);
    }

    private static float rms(float[] a) {
        if (a == null || a.length == 0) return 0f;
        double sum = 0;
        int step = Math.max(1, a.length / 4000);
        int cnt = 0;
        for (int i = 0; i < a.length; i += step) { sum += a[i] * a[i]; cnt++; }
        return cnt == 0 ? 0f : (float) Math.sqrt(sum / cnt);
    }

    /** 在 [minEnd, maxEnd) 内找能量最低的 80ms 窗口中心作为切点，避免把一句话从中间截断。 */
    private static int pickQuietCut(float[] a, int minEnd, int maxEnd) {
        int total = a.length;
        if (minEnd >= total) return total;
        if (maxEnd > total) maxEnd = total;
        int win = 80 * SR / 1000;
        int step = 40 * SR / 1000;
        if (maxEnd - minEnd <= win) return Math.min(total, (minEnd + maxEnd) / 2);
        int bestPos = minEnd;
        double best = Double.MAX_VALUE;
        for (int p = minEnd; p + win <= maxEnd; p += step) {
            double sum = 0;
            for (int i = p; i < p + win; i += 8) sum += a[i] * a[i];
            if (sum < best) { best = sum; bestPos = p; }
        }
        return Math.min(total, bestPos + win / 2);
    }

    /** 把解码出的任意采样率 / 声道 PCM 转成 16kHz 单声道 float。 */
    private static float[] toMono16k(AudioMixer.Pcm pcm) {
        int ch = Math.max(1, pcm.channels);
        int sr = Math.max(8000, pcm.sampleRate);
        short[] in = pcm.samples;
        int frames = in.length / ch;
        if (frames <= 0) return new float[0];
        int outLen = (int) Math.round(frames * (double) SR / sr);
        float[] out = new float[Math.max(0, outLen)];
        double ratio = (double) sr / SR;
        for (int i = 0; i < outLen; i++) {
            double p = i * ratio;
            int i0 = (int) p;
            if (i0 >= frames) i0 = frames - 1;
            int i1 = Math.min(frames - 1, i0 + 1);
            double frac = p - i0;
            float sum = 0f;
            int base0 = i0 * ch, base1 = i1 * ch;
            for (int c = 0; c < ch; c++) {
                float v0 = in[Math.min(in.length - 1, base0 + c)] / 32768f;
                float v1 = in[Math.min(in.length - 1, base1 + c)] / 32768f;
                sum += (float) (v0 + (v1 - v0) * frac);
            }
            out[i] = sum / ch;
        }
        return out;
    }
}
