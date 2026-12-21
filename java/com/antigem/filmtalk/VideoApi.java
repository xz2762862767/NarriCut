package com.antigem.filmtalk;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * AI 精准解说模式使用的 OpenAI 兼容视觉模型请求（仅在用户主动开启「AI 精准解说」并填写 API Key 时才会联网）。
 * 本地离线模式完全不会调用本类。
 */
public final class VideoApi {
    private VideoApi() {}

    public static class CancelledException extends Exception {
        public CancelledException() { super("cancelled"); }
    }

    public static class ApiException extends Exception {
        public int httpStatus = 0;
        public ApiException(String m) { super(m); }
    }

    public interface CancelCheck {
        boolean isCancelled();
    }

    private static String extractMessageText(JSONObject msg) {
        if (msg == null) return "";
        Object c = msg.opt("content");
        if (c == null || c == JSONObject.NULL) return "";
        if (c instanceof String) return (String) c;
        if (c instanceof JSONArray) {
            StringBuilder sb = new StringBuilder();
            JSONArray arr = (JSONArray) c;
            for (int i = 0; i < arr.length(); i++) {
                Object it = arr.opt(i);
                if (it instanceof String) sb.append((String) it);
                else if (it instanceof JSONObject) {
                    JSONObject jo = (JSONObject) it;
                    String t = jo.optString("text", jo.optString("content", ""));
                    sb.append(t);
                }
            }
            return sb.toString();
        }
        return String.valueOf(c);
    }

    /** 用 API Key 拉取 {baseUrl}/models 返回的可用模型 ID 列表（智谱 / OpenAI 兼容接口）。 */
    public static java.util.List<String> listModels(String apiKey, String baseUrl) throws Exception {
        String key = apiKey == null ? "" : apiKey.trim();
        if (key.isEmpty()) throw new ApiException("请先填写 API Key");
        String base = baseUrl == null ? "" : baseUrl.trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (base.isEmpty()) base = "https://open.bigmodel.cn/api/paas/v4";
        String url = base.endsWith("/models") ? base : base + "/models";
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("Authorization", "Bearer " + key);
            conn.setRequestProperty("Accept", "application/json");
            int code = conn.getResponseCode();
            InputStream is = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            StringBuilder sb = new StringBuilder();
            if (is != null) {
                BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                try { br.close(); } catch (Exception ignored) {}
            }
            String resp = sb.toString();
            if (code < 200 || code >= 300) {
                String msg = resp;
                try {
                    JSONObject err = new JSONObject(resp);
                    JSONObject e = err.optJSONObject("error");
                    if (e != null) msg = e.optString("message", resp);
                } catch (Exception ignored) {}
                ApiException ae = new ApiException(msg == null ? ("HTTP " + code) : msg);
                ae.httpStatus = code;
                throw ae;
            }
            JSONArray arr = null;
            try {
                JSONObject root = new JSONObject(resp);
                arr = root.optJSONArray("data");
                if (arr == null) arr = root.optJSONArray("models");
            } catch (Exception e) {
                JSONArray direct = new JSONArray(resp);
                arr = direct;
            }
            java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    Object o = arr.opt(i);
                    String id = "";
                    if (o instanceof String) id = (String) o;
                    else if (o instanceof JSONObject) {
                        JSONObject m = (JSONObject) o;
                        id = m.optString("id", m.optString("model", m.optString("name", "")));
                    }
                    if (id != null && !id.trim().isEmpty()) ids.add(id.trim());
                }
            }
            if (ids.isEmpty()) throw new ApiException("接口返回里没有模型列表");
            return new java.util.ArrayList<>(ids);
        } catch (ApiException e) {
            throw e;
        } catch (java.net.SocketTimeoutException e) {
            throw new ApiException("拉取模型超时，请检查网络后重试");
        } catch (java.net.UnknownHostException e) {
            throw new ApiException("网络连接失败，请检查网络或 Base URL");
        } catch (Exception e) {
            String m = e.getMessage();
            throw new ApiException("拉取模型失败：" + (m == null || m.trim().isEmpty() ? "未知错误" : m));
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
        }
    }

    /** 调用 {baseUrl}/chat/completions，返回模型回复文本；遇到 429 频率限制/503 繁忙自动退避重试。 */
    public static String chat(Settings s, JSONObject body, CancelCheck cancel) throws Exception {
        long[] waits = {5000L, 12000L, 25000L};
        ApiException last = null;
        for (int attempt = 0; attempt <= waits.length; attempt++) {
            try {
                return chatOnce(s, body, cancel);
            } catch (ApiException ae) {
                String em = ae.getMessage() == null ? "" : ae.getMessage();
                boolean quota = em.contains("余额") || em.contains("额度") || em.contains("quota")
                        || em.toLowerCase().contains("insufficient") || em.contains("欠费") || em.contains("1113");
                if ((ae.httpStatus == 429 || ae.httpStatus == 503) && !quota && attempt < waits.length) {
                    last = ae;
                    if (cancel != null && cancel.isCancelled()) throw new CancelledException();
                    sleepCancelable(waits[attempt], cancel);
                    continue;
                }
                throw ae;
            }
        }
        throw last == null ? new ApiException("AI 请求失败") : last;
    }

    private static void sleepCancelable(long ms, CancelCheck cancel) throws CancelledException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (cancel != null && cancel.isCancelled()) throw new CancelledException();
            try { Thread.sleep(Math.min(250L, Math.max(1L, end - System.currentTimeMillis()))); }
            catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
        }
    }

    private static String chatOnce(Settings s, JSONObject body, CancelCheck cancel) throws Exception {
        if (s == null || s.aiApiKey == null || s.aiApiKey.trim().isEmpty()) throw new ApiException("还没有填写 AI 精准解说的 API Key");
        String base = s.aiBaseUrl == null ? "" : s.aiBaseUrl.trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (base.isEmpty()) base = "https://open.bigmodel.cn/api/paas/v4";
        String url = base.endsWith("/chat/completions") ? base : base + "/chat/completions";
        if (cancel != null && cancel.isCancelled()) throw new CancelledException();
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(90000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Authorization", "Bearer " + s.aiApiKey.trim());
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(payload.length);
            OutputStream os = conn.getOutputStream();
            try { os.write(payload); os.flush(); } finally { try { os.close(); } catch (Exception ignored) {} }
            int code = conn.getResponseCode();
            InputStream is = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            StringBuilder sb = new StringBuilder();
            if (is != null) {
                BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
                String line;
                while ((line = br.readLine()) != null) {
                    if (cancel != null && cancel.isCancelled()) throw new CancelledException();
                    sb.append(line);
                }
                try { br.close(); } catch (Exception ignored) {}
            }
            String resp = sb.toString();
            if (code < 200 || code >= 300) {
                String msg = resp;
                try {
                    JSONObject err = new JSONObject(resp);
                    JSONObject e = err.optJSONObject("error");
                    if (e != null) msg = e.optString("message", resp);
                } catch (Exception ignored) {}
                ApiException ae = new ApiException(msg == null ? ("HTTP " + code) : msg);
                ae.httpStatus = code;
                throw ae;
            }
            JSONObject root = new JSONObject(resp);
            JSONArray choices = root.optJSONArray("choices");
            if (choices == null || choices.length() == 0) throw new ApiException("模型没有返回内容");
            JSONObject ch0 = choices.optJSONObject(0);
            JSONObject msg = ch0 == null ? null : ch0.optJSONObject("message");
            // 只读取最终回答 content；绝不要把 reasoning_content（思考过程/计划）当成解说文案
            String content = extractMessageText(msg);
            if (content.trim().isEmpty() && ch0 != null) content = ch0.optString("text", "");
            if (content == null || content.trim().isEmpty()) {
                String fr = ch0 == null ? "" : ch0.optString("finish_reason", "");
                throw new ApiException("模型返回内容为空（" + (s.aiModel == null ? "当前模型" : s.aiModel) + " 可能是思考型模型只返回了思考过程或不是视觉模型" + (fr.isEmpty() ? "" : "，finish_reason=" + fr) + "；请改用 glm-4.6v-flash 视觉模型）");
            }
            return content;
        } catch (ApiException e) {
            throw e;
        } catch (CancelledException e) {
            throw e;
        } catch (java.net.SocketTimeoutException e) {
            throw new ApiException("请求超时，请检查网络后重试");
        } catch (java.net.UnknownHostException e) {
            throw new ApiException("网络连接失败，请检查网络或 Base URL");
        } catch (Exception e) {
            String m = e.getMessage();
            throw new ApiException("AI 请求失败：" + (m == null || m.trim().isEmpty() ? "未知错误" : m));
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
        }
    }
}
