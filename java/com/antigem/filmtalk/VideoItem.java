package com.antigem.filmtalk;

import org.json.JSONObject;

/** 一条已完成的 AI 影视解说作品。 */
public final class VideoItem {
    public String id = "";
    public String title = "";
    public String style = "";
    public String voice = "";      // 配音音色名称
    public String summary = "";      // 本地画面分析摘要
    public String sourceScript = ""; // 自动识别出的视频原声台词 / 文案
    public String script = "";       // 解说文案全文
    public String subtitles = "";  // JSON 数组：[{startMs,endMs,text}]
    public String model = "";
    public String resolution = "";
    public String ratio = "";
    public int width = 0;
    public int height = 0;
    public long durationMs = 0;
    public long sizeBytes = 0;
    public long createdAt = 0;
    public String filePath = "";
    public String thumbPath = "";
    public String savedUri = "";

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("title", title);
            o.put("style", style);
            o.put("voice", voice == null ? "" : voice);
            o.put("summary", summary == null ? "" : summary);
            o.put("sourceScript", sourceScript == null ? "" : sourceScript);
            o.put("script", script == null ? "" : script);
            o.put("subtitles", subtitles == null ? "" : subtitles);
            o.put("model", model);
            o.put("resolution", resolution);
            o.put("ratio", ratio);
            o.put("width", width);
            o.put("height", height);
            o.put("durationMs", durationMs);
            o.put("sizeBytes", sizeBytes);
            o.put("createdAt", createdAt);
            o.put("filePath", filePath);
            o.put("thumbPath", thumbPath);
            o.put("savedUri", savedUri == null ? "" : savedUri);
        } catch (Exception ignored) {
        }
        return o;
    }

    public static VideoItem fromJson(JSONObject o) {
        VideoItem v = new VideoItem();
        v.id = o.optString("id", "");
        v.title = o.optString("title", "");
        v.style = o.optString("style", "");
        v.voice = o.optString("voice", "");
        v.summary = o.optString("summary", "");
        v.sourceScript = o.optString("sourceScript", "");
        v.script = o.optString("script", "");
        v.subtitles = o.optString("subtitles", "");
        v.model = o.optString("model", "");
        v.resolution = o.optString("resolution", "");
        v.ratio = o.optString("ratio", "");
        v.width = o.optInt("width", 0);
        v.height = o.optInt("height", 0);
        v.durationMs = o.optLong("durationMs", 0);
        v.sizeBytes = o.optLong("sizeBytes", 0);
        v.createdAt = o.optLong("createdAt", 0);
        v.filePath = o.optString("filePath", "");
        v.thumbPath = o.optString("thumbPath", "");
        v.savedUri = o.optString("savedUri", "");
        return v;
    }
}
