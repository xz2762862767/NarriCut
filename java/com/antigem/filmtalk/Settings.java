package com.antigem.filmtalk;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

/** 本地偏好：默认音色、解说风格、画幅、语速、原声氛围。全部离线保存在本机。 */
public final class Settings {
    private static final String PREF = "filmtalk_prefs_v2";

    public String voice = LocalTts.VOICE_MELO;
    public String style = ScriptEngine.STYLE_STORY;
    public String layout = "source";
    public String syncMode = "accurate"; // standard=标准 / accurate=精准对位 / strict=严格卡点
    public float speed = 1.0f;
    public boolean duck = true;
    public String captionMode = "narration"; // narration=显示解说字幕，none=不显示文案，source=同步视频原文字幕
    public boolean crossStyle = true;        // 交叉式解说：该不解说的地方留白，让原声透口气
    public boolean aiMode = false;           // true=AI 精准解说（联网视觉模型），false=本地离线解说
    public String aiApiKey = "";             // 视觉大模型 API Key（可选，仅 AI 精准模式使用）
    public String aiBaseUrl = "https://open.bigmodel.cn/api/paas/v4";
    public String aiModel = "glm-4.6v-flash";

    public boolean hasAiKey() {
        return aiApiKey != null && !aiApiKey.trim().isEmpty();
    }

    private static String nz(String s) { return s == null ? "" : s.trim(); }

    private static String trimSlash(String s) {
        String v = nz(s);
        while (v.endsWith("/")) v = v.substring(0, v.length() - 1);
        return v;
    }

    private static String normLayout(String s) {
        if ("vertical".equals(s) || "landscape".equals(s) || "source".equals(s)) return s;
        return "source";
    }

    private static String normSync(String s) {
        if ("standard".equals(s) || "strict".equals(s) || "accurate".equals(s)) return s;
        return "accurate";
    }

    private static String normCaption(String s) {
        if ("none".equals(s) || "source".equals(s)) return s;
        return "narration";
    }

    private static String normStyle(String s) {
        if (ScriptEngine.STYLE_STORY.equals(s) || ScriptEngine.STYLE_FUNNY.equals(s) || ScriptEngine.STYLE_HYPE.equals(s)
                || ScriptEngine.STYLE_WARM.equals(s) || ScriptEngine.STYLE_SCIENCE.equals(s)
                || ScriptEngine.STYLE_SWEET.equals(s) || ScriptEngine.STYLE_LIST.equals(s)
                || ScriptEngine.STYLE_SUSPENSE.equals(s)) return s;
        return ScriptEngine.STYLE_STORY;
    }

    public static Settings load(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        Settings s = new Settings();
        s.voice = LocalTts.normalizeVoice(sp.getString("voice", LocalTts.VOICE_MELO));
        s.style = normStyle(sp.getString("style", ScriptEngine.STYLE_STORY));
        s.layout = normLayout(sp.getString("layout", "source"));
        s.syncMode = normSync(sp.getString("sync_mode", "accurate"));
        // 老版本默认把竖屏视频强制成 16:9 或 9:16；升级后一次性切回「跟原片大小」，用户之后仍可手动改画幅
        if (!sp.getBoolean("layout_source_default_v5", false)) {
            s.layout = "source";
            sp.edit().putString("layout", "source").putBoolean("layout_source_default_v5", true).apply();
        }
        float spd = sp.getFloat("speed", 1.0f);
        if (spd < 0.75f) spd = 0.8f;
        if (spd > 1.35f) spd = 1.3f;
        s.speed = spd;
        s.duck = sp.getBoolean("duck", true);
        s.captionMode = normCaption(sp.getString("caption_mode", "narration"));
        s.crossStyle = sp.getBoolean("cross_style", true);
        s.aiMode = sp.getBoolean("ai_mode", false);
        s.aiApiKey = sp.getString("ai_api_key", "");
        s.aiBaseUrl = sp.getString("ai_base_url", "https://open.bigmodel.cn/api/paas/v4");
        s.aiModel = sp.getString("ai_model", "glm-4.6v-flash");
        return s;
    }

    public void save(Context ctx) {
        SharedPreferences.Editor e = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit();
        e.putString("voice", LocalTts.normalizeVoice(voice));
        e.putString("style", normStyle(style));
        e.putString("layout", normLayout(layout));
        e.putString("sync_mode", normSync(syncMode));
        e.putFloat("speed", Math.max(0.75f, Math.min(1.35f, speed)));
        e.putBoolean("duck", duck);
        e.putString("caption_mode", normCaption(captionMode));
        e.putBoolean("cross_style", crossStyle);
        e.putBoolean("ai_mode", aiMode);
        e.putString("ai_api_key", nz(aiApiKey));
        e.putString("ai_base_url", trimSlash(nz(aiBaseUrl).isEmpty() ? "https://open.bigmodel.cn/api/paas/v4" : aiBaseUrl));
        e.putString("ai_model", nz(aiModel).isEmpty() ? "glm-4.6v-flash" : nz(aiModel));
        e.apply();
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("voice", voiced());
            o.put("style", normStyle(style));
            o.put("layout", normLayout(layout));
            o.put("syncMode", normSync(syncMode));
            o.put("speed", speed);
            o.put("duck", duck);
            o.put("captionMode", normCaption(captionMode));
            o.put("crossStyle", crossStyle);
            o.put("aiMode", aiMode);
            o.put("aiApiKey", nz(aiApiKey));
            o.put("aiBaseUrl", nz(aiBaseUrl));
            o.put("aiModel", nz(aiModel));
            o.put("hasAiKey", hasAiKey());
        } catch (Exception ignored) {}
        return o;
    }

    private String voiced() {
        return LocalTts.normalizeVoice(voice);
    }

    public static Settings fromJson(Context ctx, JSONObject o) {
        Settings s = load(ctx);
        if (o != null) {
            s.voice = LocalTts.normalizeVoice(o.optString("voice", s.voice));
            s.style = normStyle(o.optString("style", s.style));
            s.layout = normLayout(o.optString("layout", s.layout));
            s.syncMode = normSync(o.optString("syncMode", s.syncMode));
            float spd = (float) o.optDouble("speed", s.speed);
            if (spd < 0.75f) spd = 0.8f;
            if (spd > 1.35f) spd = 1.3f;
            s.speed = spd;
            s.duck = o.optBoolean("duck", s.duck);
            s.captionMode = normCaption(o.optString("captionMode", s.captionMode));
            s.crossStyle = o.optBoolean("crossStyle", s.crossStyle);
            s.aiMode = o.optBoolean("aiMode", s.aiMode);
            s.aiApiKey = nz(o.optString("aiApiKey", s.aiApiKey));
            String bu = nz(o.optString("aiBaseUrl", s.aiBaseUrl));
            s.aiBaseUrl = trimSlash(bu.isEmpty() ? "https://open.bigmodel.cn/api/paas/v4" : bu);
            String am = nz(o.optString("aiModel", s.aiModel));
            s.aiModel = am.isEmpty() ? "glm-4.6v-flash" : am;
        }
        s.save(ctx);
        return s;
    }
}
