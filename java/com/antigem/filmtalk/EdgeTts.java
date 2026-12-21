package com.antigem.filmtalk;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 微软 Edge 在线神经语音（云健 / 云希 / 云夏 / 云扬）。
 * 仅在用户选择这几种在线男声时使用，需要联网；合成失败时由上层自动回退系统语音或本地音色。
 */
public final class EdgeTts {
    private EdgeTts() {}

    private static final String HOST = "speech.platform.bing.com";
    private static final String TRUSTED_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4";
    private static final String CHROMIUM_FULL_VERSION = "143.0.3650.75";
    private static final String SEC_MS_GEC_VERSION = "2-" + CHROMIUM_FULL_VERSION;
    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0";
    private static final String ORIGIN = "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold";

    public interface CancelCheck { boolean isCancelled(); }

    public static boolean supports(String voice) {
        return fullVoiceName(voice) != null;
    }

    private static String fullVoiceName(String voice) {
        if (LocalTts.VOICE_YUNJIAN.equals(voice)) return "Microsoft Server Speech Text to Speech Voice (zh-CN, YunjianNeural)";
        if (LocalTts.VOICE_YUNXI.equals(voice)) return "Microsoft Server Speech Text to Speech Voice (zh-CN, YunxiNeural)";
        if (LocalTts.VOICE_YUNXIA.equals(voice)) return "Microsoft Server Speech Text to Speech Voice (zh-CN, YunxiaNeural)";
        if (LocalTts.VOICE_YUNYANG.equals(voice)) return "Microsoft Server Speech Text to Speech Voice (zh-CN, YunyangNeural)";
        return null;
    }

    /** 合成一句配音（内部联网取回 mp3，转为 PCM 后返回）。 */
    public static TtsSynthesizer.WavPcm synthesize(File workDir, String voice, String text, float speed) throws Exception {
        if (!supports(voice)) throw new IOException("不支持的在线音色：" + voice);
        if (text == null || text.trim().isEmpty()) throw new IOException("配音文本为空");
        if (workDir == null || !workDir.exists()) workDir = new File(System.getProperty("java.io.tmpdir", "/tmp"));
        byte[] mp3;
        try {
            mp3 = fetchMp3(voice, text.trim(), speed);
        } catch (SocketTimeoutException e) {
            throw new IOException("在线配音连接超时，请检查手机网络后重试");
        } catch (IOException e) {
            throw new IOException(e.getMessage() == null ? "在线配音连接失败，请检查网络" : e.getMessage());
        }
        File tmp = new File(workDir, "edge_" + System.nanoTime() + ".mp3");
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(tmp);
            fos.write(mp3);
            fos.flush();
            fos.close();
            fos = null;
            AudioMixer.Pcm pcm = AudioMixer.decodeAudio(tmp, 0);
            if (pcm == null || pcm.samples == null || pcm.samples.length == 0) throw new IOException("在线配音解码失败");
            short[] mono;
            int ch = Math.max(1, pcm.channels);
            if (ch == 1) {
                mono = pcm.samples;
            } else {
                int frames = pcm.samples.length / ch;
                mono = new short[frames];
                for (int i = 0; i < frames; i++) {
                    int acc = 0;
                    for (int c = 0; c < ch; c++) acc += pcm.samples[i * ch + c];
                    mono[i] = (short) (acc / ch);
                }
            }
            mono = normalizePcm(mono, 0.15);
            TtsSynthesizer.WavPcm w = new TtsSynthesizer.WavPcm();
            w.samples = mono;
            w.sampleRate = pcm.sampleRate > 0 ? pcm.sampleRate : 24000;
            return w;
        } finally {
            if (fos != null) try { fos.close(); } catch (Exception ignored) {}
            try { tmp.delete(); } catch (Exception ignored) {}
        }
    }

    /** 微软在线语音原始音量偏小，这里按有效语音 RMS 归一化到与其他本地音色一致的清晰响度。 */
    private static short[] normalizePcm(short[] pcm, double targetRms) {
        if (pcm == null || pcm.length < 200) return pcm;
        double sum = 0; int cnt = 0; int peak = 0;
        for (short v : pcm) {
            int a = Math.abs(v);
            if (a > 260) { sum += (double) v * v; cnt++; }
            if (a > peak) peak = a;
        }
        if (cnt < 100 || peak <= 0) return pcm;
        double rms = Math.sqrt(sum / cnt) / 32768.0;
        double gain = targetRms / Math.max(0.0001, rms);
        double maxGain = 0.94 * 32768.0 / peak;
        if (gain > maxGain) gain = maxGain;
        if (gain > 3.2) gain = 3.2;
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

    /** 调 Edge 在线朗读接口，返回 MP3 音频字节；失败重试一次。 */
    static byte[] fetchMp3(String voiceId, String text, float speed) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return fetchMp3Once(voiceId, text, speed);
            } catch (Exception e) {
                last = e;
                if (attempt == 0) {
                    try { Thread.sleep(450); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                }
            }
        }
        throw last == null ? new IOException("在线配音失败") : last;
    }

    private static byte[] fetchMp3Once(String voiceId, String text, float speed) throws Exception {
        String fullName = fullVoiceName(voiceId);
        if (fullName == null) throw new IOException("不支持的在线音色");
        String esc = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
        int pct = Math.round((Math.max(0.6f, Math.min(1.8f, speed)) - 1f) * 100f);
        if (pct < -45) pct = -45;
        if (pct > 80) pct = 80;
        String rate = (pct >= 0 ? "+" : "") + pct + "%";
        String ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>"
                + "<voice name='" + fullName + "'>"
                + "<prosody pitch='+0Hz' rate='" + rate + "' volume='+0%'>" + esc + "</prosody></voice></speak>";
        String ts = edgeTimestamp();
        String config = "X-Timestamp:" + ts + "\r\n"
                + "Content-Type:application/json; charset=utf-8\r\n"
                + "Path:speech.config\r\n\r\n"
                + "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{"
                + "\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"true\"},"
                + "\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}\r\n";
        String requestId = UUID.randomUUID().toString().replace("-", "");
        String ssmlMsg = "X-RequestId:" + requestId + "\r\n"
                + "Content-Type:application/ssml+xml\r\n"
                + "X-Timestamp:" + ts + "Z\r\n"
                + "Path:ssml\r\n\r\n" + ssml;

        String connectionId = UUID.randomUUID().toString().replace("-", "");
        String gec = generateSecMsGec(System.currentTimeMillis() / 1000L);
        String path = "/consumer/speech/synthesize/readaloud/edge/v1?TrustedClientToken=" + TRUSTED_TOKEN
                + "&ConnectionId=" + connectionId
                + "&Sec-MS-GEC=" + gec
                + "&Sec-MS-GEC-Version=" + SEC_MS_GEC_VERSION;
        SecureRandom rnd = new SecureRandom();
        byte[] keyBytes = new byte[16];
        rnd.nextBytes(keyBytes);
        String wsKey = java.util.Base64.getEncoder().encodeToString(keyBytes);
        StringBuilder req = new StringBuilder();
        req.append("GET ").append(path).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(HOST).append("\r\n");
        req.append("Upgrade: websocket\r\n");
        req.append("Connection: Upgrade\r\n");
        req.append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n");
        req.append("Sec-WebSocket-Version: 13\r\n");
        req.append("Pragma: no-cache\r\n");
        req.append("Cache-Control: no-cache\r\n");
        req.append("Origin: ").append(ORIGIN).append("\r\n");
        req.append("User-Agent: ").append(USER_AGENT).append("\r\n");
        req.append("Accept-Language: en-US,en;q=0.9\r\n");
        req.append("Cookie: muid=").append(randomMuid(rnd)).append(";\r\n\r\n");

        SSLSocket sock = null;
        try {
            SSLSocketFactory sf = (SSLSocketFactory) SSLSocketFactory.getDefault();
            sock = (SSLSocket) sf.createSocket();
            sock.connect(new InetSocketAddress(HOST, 443), 15000);
            sock.setSoTimeout(30000);
            try {
                SSLParameters sp = sock.getSSLParameters();
                sp.setEndpointIdentificationAlgorithm("HTTPS");
                sock.setSSLParameters(sp);
            } catch (Throwable ignored) {}
            sock.startHandshake();
            OutputStream out = sock.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();

            BufferedInputStream in = new BufferedInputStream(sock.getInputStream(), 16384);
            String status = readHandshake(in);
            if (status == null || !status.contains(" 101 ") && !status.endsWith(" 101")) {
                throw new IOException("在线配音服务拒绝连接（" + (status == null ? "无响应" : status.trim()) + "）");
            }
            sendFrame(out, 0x1, config.getBytes(StandardCharsets.UTF_8), rnd);
            sendFrame(out, 0x1, ssmlMsg.getBytes(StandardCharsets.UTF_8), rnd);

            ByteArrayOutputStream audio = new ByteArrayOutputStream();
            ByteArrayOutputStream textAcc = new ByteArrayOutputStream();
            boolean done = false;
            long deadline = System.currentTimeMillis() + 45000;
            while (!done) {
                if (System.currentTimeMillis() > deadline) throw new IOException("在线配音等待超时，请检查网络");
                int b0 = in.read();
                int b1 = in.read();
                if (b0 < 0 || b1 < 0) break;
                int op = b0 & 0x0f;
                boolean fin = (b0 & 0x80) != 0;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7f;
                if (len == 126) {
                    len = ((long) readByte(in) << 8) | readByte(in);
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | readByte(in);
                }
                if (len > 8 * 1024 * 1024) throw new IOException("在线配音数据异常");
                byte[] mask = null;
                if (masked) {
                    mask = new byte[4];
                    readFully(in, mask);
                }
                byte[] payload = new byte[(int) len];
                readFully(in, payload);
                if (masked && mask != null) {
                    for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
                }
                if (op == 0x9) { // ping -> pong
                    sendFrame(out, 0xA, payload, rnd);
                    continue;
                }
                if (op == 0x8) break; // close
                if (op == 0x1 || op == 0x2 || op == 0x0) {
                    if (op != 0x0) textAcc.reset();
                    textAcc.write(payload);
                    if (!fin) continue;
                    byte[] full = textAcc.toByteArray();
                    if (op == 0x2 || op == 0x0) {
                        // 二进制音频帧：前 2 字节为 header 长度（大端），随后是 header，其后为 mp3 数据
                        if (full.length >= 2) {
                            int hl = ((full[0] & 0xff) << 8) | (full[1] & 0xff);
                            if (hl >= 0 && 2 + hl <= full.length) {
                                String hdr = new String(full, 2, hl, StandardCharsets.UTF_8);
                                if (hdr.contains("Path:audio")) {
                                    audio.write(full, 2 + hl, full.length - 2 - hl);
                                    if (audio.size() > 12 * 1024 * 1024) throw new IOException("在线配音音频过大");
                                }
                            }
                        }
                    } else {
                        String txt = new String(full, StandardCharsets.UTF_8);
                        if (txt.contains("Path:turn.end")) done = true;
                    }
                }
            }
            byte[] data = audio.toByteArray();
            if (data.length == 0) throw new IOException("在线配音没有返回音频，请稍后重试或换本地音色");
            return data;
        } finally {
            if (sock != null) try { sock.close(); } catch (Throwable ignored) {}
        }
    }

    private static String readHandshake(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int state = 0;
        while (true) {
            int c = in.read();
            if (c < 0) break;
            buf.write(c);
            if (buf.size() > 16384) break;
            if (state == 0 && c == '\r') state = 1;
            else if (state == 1 && c == '\n') state = 2;
            else if (state == 2 && c == '\r') state = 3;
            else if (state == 3 && c == '\n') break;
            else state = 0;
        }
        String all = new String(buf.toByteArray(), StandardCharsets.UTF_8);
        int nl = all.indexOf('\n');
        return nl > 0 ? all.substring(0, nl).replace("\r", "") : all;
    }

    private static int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) throw new IOException("在线配音连接中断");
        return b;
    }

    private static void readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) throw new IOException("在线配音连接中断");
            off += n;
        }
    }

    private static void sendFrame(OutputStream out, int opcode, byte[] payload, SecureRandom rnd) throws IOException {
        byte[] mask = new byte[4];
        rnd.nextBytes(mask);
        ByteArrayOutputStream h = new ByteArrayOutputStream();
        h.write(0x80 | (opcode & 0x0f));
        int n = payload.length;
        if (n < 126) {
            h.write(0x80 | n);
        } else if (n < 65536) {
            h.write(0x80 | 126);
            h.write((n >> 8) & 0xff);
            h.write(n & 0xff);
        } else {
            h.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) h.write((int) (((long) n >> (8 * i)) & 0xff));
        }
        h.write(mask);
        byte[] outBytes = new byte[h.size() + n];
        byte[] hb = h.toByteArray();
        System.arraycopy(hb, 0, outBytes, 0, hb.length);
        for (int i = 0; i < n; i++) outBytes[hb.length + i] = (byte) (payload[i] ^ mask[i & 3]);
        out.write(outBytes);
        out.flush();
    }

    private static String edgeTimestamp() {
        SimpleDateFormat f = new SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date()) + " GMT+0000 (Coordinated Universal Time)";
    }

    private static String randomMuid(SecureRandom rnd) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 16; i++) sb.append(String.format(Locale.US, "%02X", rnd.nextInt(256)));
        return sb.toString();
    }

    // ------------------------------------------------------------------ Sec-MS-GEC v2（与 Edge 朗读接口一致）

    private static final long MASK = 0xFFFFFFFFL;
    private static final long WIN_EPOCH = 11644473600L;

    private static final long[] SHA256_INITIAL = {
            0x6A09E667L, 0xBB67AE85L, 0x3C6EF372L, 0xA54FF53AL,
            0x510E527FL, 0x9B05688CL, 0x1F83D9ABL, 0x5BE0CD19L
    };
    private static final long[] SHA256_STATE = {
            0xFD9FBEA2L, 0x91243CE7L, 0xBE499094L, 0xCD2E1E0AL,
            0x6C006F49L, 0x04BD35ABL, 0xFEB0A7E4L, 0x03EFFBD2L
    };
    private static final long[] SHA256_SCHEDULE = {
            0xEB24BF9EL, 0x1558691FL, 0xA0C09EE2L, 0x0CFA32BAL, 0xA622EE8CL, 0xD1DD9491L, 0xC0DD25A0L,
            0xF9E70AB6L, 0xF0C31573L, 0x7058CE4EL, 0x7188E606L, 0x00E5AB33L, 0xD258B060L, 0x72766564L
    };
    private static final long[] SHA256_ROUND_CONSTANTS = {
            0x428A2F98L, 0x71374491L, 0xB5C0FBCFL, 0xE9B5DBA5L, 0x3956C25BL, 0x59F111F1L, 0x923F82A4L, 0xAB1C5ED5L,
            0xD807AA98L, 0x12835B01L, 0x243185BEL, 0x550C7DC3L, 0x72BE5D74L, 0x80DEB1FEL, 0x9BDC06A7L, 0xC19BF174L,
            0xE49B69C1L, 0xEFBE4786L, 0x0FC19DC6L, 0x240CA1CCL, 0x2DE92C6FL, 0x4A7484AAL, 0x5CB0A9DCL, 0x76F988DAL,
            0x983E5152L, 0xA831C66DL, 0xB00327C8L, 0xBF597FC7L, 0xC6E00BF3L, 0xD5A79147L, 0x06CA6351L, 0x14292967L,
            0x27B70A85L, 0x2E1B2138L, 0x4D2C6DFCL, 0x53380D13L, 0x650A7354L, 0x766A0ABBL, 0x81C2C92EL, 0x92722C85L,
            0xA2BFE8A1L, 0xA81A664BL, 0xC24B8B70L, 0xC76C51A3L, 0xD192E819L, 0xD6990624L, 0xF40E3585L, 0x106AA070L,
            0x19A4C116L, 0x1E376C08L, 0x2748774CL, 0x34B0BCB5L, 0x391C0CB3L, 0x4ED8AA4AL, 0x5B9CCA4FL, 0x682E6FF3L,
            0x748F82EEL, 0x78A5636FL, 0x84C87814L, 0x8CC70208L, 0x90BEFFFAL, 0xA4506CEBL, 0xBEF9A3F7L, 0xC67178F2L
    };
    private static final long[] SHA256_BLOCK_CONSTANTS = new long[64];
    static {
        System.arraycopy(SHA256_ROUND_CONSTANTS, 0, SHA256_BLOCK_CONSTANTS, 0, 64);
        SHA256_BLOCK_CONSTANTS[14] = 0xC9DC06A7L;
    }
    private static final long SHA256_ADJUSTMENT = 0xC9DC06A7L;
    private static final long SHA256_SIGMA0_ADJUSTMENT = 0x059C0B80L;
    private static final long SHA256_SIGMA1_ADJUSTMENT = 0x000B92C0L;

    private static final long[][] CS64_COEFFICIENTS = {
            {0xE82E91B1L, 0xB32700D0L}, {0x44DE24C6L, 0x88DFF51DL}, {0x3BEB65BCL, 0x29514038L},
            {0xC89C5933L, 0xB328CBDFL}, {0x8D1EC211L, 0xD405B4D5L}, {0x314EF5D5L, 0x26E55F3CL},
            {0xE92491B1L, 0x607801C6L}, {0xF0A5B9D5L, 0x82B2C1FBL}, {0x06064CF3L, 0xFA51A3DAL},
            {0xDA79FA60L, 0x207CC464L}, {0xBED20560L, 0x3C3C74F3L}, {0x89F9C9F8L, 0xD2D14B61L},
            {0x35FA38C6L, 0xBB04A2C1L}, {0xCB49E3C6L, 0xC5626167L}
    };
    private static final long CS64_FACTOR = 0x82893933L;
    private static final long CS64_ADJUSTMENT0 = 0xF2F90B1AL;
    private static final long CS64_ADJUSTMENT1 = 0x0B1A0000L;

    static String generateSecMsGec(long unixSec) {
        long ticks = unixSec + WIN_EPOCH;
        ticks -= ticks % 300;
        long winTicks = ticks * 10_000_000L;
        String dataStr = Long.toString(winTicks) + TRUSTED_TOKEN;
        byte[] data = dataStr.getBytes(StandardCharsets.US_ASCII);
        byte[] digest = customSha256(data);
        long[] cs = cs64Digest(data, digest);
        StringBuilder sb = new StringBuilder();
        // Python struct.pack("<II", a, b).hex()：每个 32 位字按小端字节序输出
        for (int wi = 0; wi < 2; wi++) {
            long w = cs[wi];
            for (int bi = 0; bi < 4; bi++) sb.append(String.format(Locale.US, "%02X", (w >>> (8 * bi)) & 0xffL));
        }
        sb.append('-');
        for (byte b : digest) sb.append(String.format(Locale.US, "%02X", b & 0xff));
        return sb.toString();
    }

    private static long rol16(long v) {
        v &= MASK;
        return ((v << 16) | (v >>> 16)) & MASK;
    }

    private static long sigma0(long v) {
        v &= MASK;
        return ((v >>> 7) ^ ((v << 25) & MASK) ^ (v >>> 18) ^ ((v << 14) & MASK) ^ (v >>> 3)) & MASK;
    }

    private static long sigma1(long v) {
        v &= MASK;
        return ((v >>> 17) ^ ((v << 15) & MASK) ^ (v >>> 19) ^ ((v << 13) & MASK) ^ (v >>> 10)) & MASK;
    }

    private static void expandSchedule(long[] words, int from) {
        for (int index = from; index < 64; index++) {
            long x = words[index - 2], y = words[index - 15];
            long s1 = (x >>> 17) ^ ((x << 15) & MASK) ^ (x >>> 19) ^ ((x << 13) & MASK) ^ (x >>> 10);
            long s0 = (y >>> 7) ^ ((y << 25) & MASK) ^ (y >>> 18) ^ ((y << 14) & MASK) ^ (y >>> 3);
            words[index] = (s1 + words[index - 7] + s0 + words[index - 16]) & MASK;
        }
    }

    private static long[] sha256Rounds(long[] state, long[] words, int firstRound) {
        long a = state[0], b = state[1], c = state[2], d = state[3];
        long e = state[4], f = state[5], g = state[6], h = state[7];
        long[] constants = firstRound == 14 ? SHA256_BLOCK_CONSTANTS : SHA256_ROUND_CONSTANTS;
        for (int index = firstRound; index < 64; index++) {
            long rotE = e * 0x100000001L;
            long rotA = a * 0x100000001L;
            long t1 = h + ((rotE >>> 6) ^ (rotE >>> 11) ^ (rotE >>> 25))
                    + (g ^ (e & (f ^ g))) + constants[index] + words[index];
            long t2 = ((rotA >>> 2) ^ (rotA >>> 13) ^ (rotA >>> 22)) + ((a & b) | (c & (a | b)));
            h = g; g = f; f = e;
            e = (d + t1) & MASK;
            d = c; c = b; b = a;
            a = (t1 + t2) & MASK;
        }
        return new long[]{a, b, c, d, e, f, g, h};
    }

    private static long[] sha256Init(byte[] data) {
        long[] words = new long[64];
        words[14] = ((long) (data[0] & 0xff) << 16) | ((long) (data[1] & 0xff) << 8) | (data[2] & 0xff);
        words[15] = ((long) (data[3] & 0xff) << 24) | ((long) (data[4] & 0xff) << 16)
                | ((long) (data[5] & 0xff) << 8) | (data[6] & 0xff);
        for (int index = 16; index < 30; index++) {
            long value = SHA256_SCHEDULE[index - 16];
            if (index - 2 >= 14) {
                long s1 = sigma1(words[index - 2]);
                if (index == 16) s1 ^= SHA256_SIGMA1_ADJUSTMENT;
                value += s1;
            }
            if (index - 7 >= 14) value += words[index - 7];
            if (index - 15 >= 14) {
                long s0 = sigma0(words[index - 15]);
                if (index == 29) s0 ^= SHA256_SIGMA0_ADJUSTMENT;
                value += s0;
            }
            words[index] = value & MASK;
        }
        words[30] = (sigma1(words[28]) + words[23] + sigma0(words[15]) + words[14]
                + SHA256_ADJUSTMENT - SHA256_ROUND_CONSTANTS[14]) & MASK;
        expandSchedule(words, 31);
        long[] working = sha256Rounds(SHA256_STATE, words, 14);
        long[] state = new long[8];
        for (int i = 0; i < 8; i++) state[i] = (working[i] + SHA256_INITIAL[i]) & MASK;
        return state;
    }

    private static byte[] customSha256(byte[] data) {
        if (data.length < 7) throw new IllegalArgumentException("Token salt too short");
        int length = 57 + data.length;
        int padZeros = ((55 - length) % 64 + 64) % 64;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(data, 7, data.length - 7);
        out.write(0x80);
        for (int i = 0; i < padZeros; i++) out.write(0);
        long bits = (long) length * 8L;
        for (int i = 7; i >= 0; i--) out.write((int) ((bits >>> (8 * i)) & 0xff));
        byte[] padded = out.toByteArray();
        long[] state = sha256Init(data);
        for (int off = 0; off < padded.length; off += 64) {
            long[] words = new long[64];
            for (int i = 0; i < 16; i++) {
                int p = off + i * 4;
                words[i] = ((long) (padded[p] & 0xff) << 24) | ((long) (padded[p + 1] & 0xff) << 16)
                        | ((long) (padded[p + 2] & 0xff) << 8) | (padded[p + 3] & 0xff);
            }
            expandSchedule(words, 16);
            long[] working = sha256Rounds(state, words, 0);
            for (int i = 0; i < 8; i++) state[i] = (state[i] + working[i]) & MASK;
        }
        byte[] digest = new byte[32];
        for (int i = 0; i < 8; i++) {
            long w = state[i];
            digest[i * 4] = (byte) ((w >>> 24) & 0xff);
            digest[i * 4 + 1] = (byte) ((w >>> 16) & 0xff);
            digest[i * 4 + 2] = (byte) ((w >>> 8) & 0xff);
            digest[i * 4 + 3] = (byte) (w & 0xff);
        }
        return digest;
    }

    private static long[] wordsLe4Even(byte[] data) {
        int paddedLen = ((data.length + 3) / 4) * 4;
        if (paddedLen == 0) return new long[0];
        int n = paddedLen / 4;
        long[] words = new long[n % 2 == 1 ? n + 1 : n];
        for (int i = 0; i < n; i++) {
            int p = i * 4;
            long b0 = p < data.length ? (data[p] & 0xff) : 0;
            long b1 = p + 1 < data.length ? (data[p + 1] & 0xff) : 0;
            long b2 = p + 2 < data.length ? (data[p + 2] & 0xff) : 0;
            long b3 = p + 3 < data.length ? (data[p + 3] & 0xff) : 0;
            words[i] = b0 | (b1 << 8) | (b2 << 16) | (b3 << 24);
        }
        return words;
    }

    private static long[] cs64Digest(byte[] data, byte[] digest) {
        long keyA = ((digest[0] & 0xffL) | ((digest[1] & 0xffL) << 8) | ((digest[2] & 0xffL) << 16) | ((digest[3] & 0xffL) << 24)) | 1L;
        long keyB = ((digest[4] & 0xffL) | ((digest[5] & 0xffL) << 8) | ((digest[6] & 0xffL) << 16) | ((digest[7] & 0xffL) << 24)) | 1L;
        long[] factors = {(keyA * CS64_FACTOR) & MASK, (keyB * CS64_FACTOR) & MASK};
        int cn = CS64_COEFFICIENTS.length;
        byte[] zeroData = new byte[data.length + 1];
        System.arraycopy(data, 0, zeroData, 1, data.length);
        long[] dataWords = wordsLe4Even(zeroData);
        // 动态收集，按偶数配对（与参考实现 terms/offsets 等长）
        java.util.ArrayList<Long> termList = new java.util.ArrayList<>();
        java.util.ArrayList<Long> offList = new java.util.ArrayList<>();
        for (int i = 0; i < cn; i++) {
            termList.add((CS64_COEFFICIENTS[i][0] * factors[i % 2]) & MASK);
            offList.add(CS64_COEFFICIENTS[i][1] & MASK);
        }
        for (int index = 0; index < dataWords.length; index++) {
            long word = dataWords[index];
            long term = word * ((index % 2 == 0) ? keyA : keyB);
            long offset = rol16(word) * ((index % 2 == 0) ? 0xEF0569FBL : 0xC31713DBL);
            if (index == 0) {
                term += CS64_ADJUSTMENT0 * factors[0];
                offset += CS64_ADJUSTMENT1;
            }
            termList.add(term & MASK);
            offList.add(offset & MASK);
        }
        if (termList.size() % 2 == 1) {
            termList.add(0L);
            offList.add(0L);
        }
        long swapAcc = 0, swapLast = 0, state = 0, acc = 0;
        for (int index = 0; index < termList.size(); index += 2) {
            long x = termList.get(index), y = termList.get(index + 1);
            long t = rol16((offList.get(index) + x) & MASK);
            long q = (t * 0x76F50F34L) & MASK;
            swapAcc = (swapAcc + ((rol16(q) * 0xC3EFEA97L + q) & MASK)) & MASK;
            t = rol16((offList.get(index + 1) + y) & MASK);
            q = (t * 0x1881CE3CL) & MASK;
            swapLast = (rol16(q) * 0x35BD1EC9L + q) & MASK;
            swapAcc = (swapAcc + swapLast) & MASK;

            state = (state * keyA + x) & MASK;
            state = (rol16(state) * 0xCF98B111L) & MASK;
            state = (rol16(state) * 0x87085B9FL) & MASK;
            state = (rol16(state) * 0x12CEB96DL) & MASK;
            state = (rol16(state) * 0x257E1D83L) & MASK;
            acc = (acc + state) & MASK;
            t = (state * keyB + y) & MASK;
            t = (rol16(t) * 0xA27416F5L) & MASK;
            t = (rol16(t) * 0xD38396FFL) & MASK;
            state = (rol16((rol16(t) * 0x7C932B89L) & MASK) * 0xBFA49F69L) & MASK;
            acc = (acc + state) & MASK;
        }
        return new long[]{swapLast ^ state, swapAcc ^ acc};
    }
}
