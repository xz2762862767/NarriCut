package com.antigem.filmtalk;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

/** 本地偏好：默认音色、解说风格、画幅、语速、原声氛围。全部离线保存在本机。 */
public final class Settings {
    private static final String PREF = "filmtalk_prefs_v2";

    public String voice = LocalTts.VOICE_MELO;
    public String style = ScriptEngine.STYLE_SUSPENSE;
    public String layout = "vertical";
    public float speed = 1.0f;
    public boolean duck = true;

    private static String normStyle(String s) {
        if (ScriptEngine.STYLE_FUNNY.equals(s) || ScriptEngine.STYLE_HYPE.equals(s)
                || ScriptEngine.STYLE_WARM.equals(s) || ScriptEngine.STYLE_SCIENCE.equals(s)) return s;
        return ScriptEngine.STYLE_SUSPENSE;
    }

    public static Settings load(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        Settings s = new Settings();
        s.voice = LocalTts.normalizeVoice(sp.getString("voice", LocalTts.VOICE_MELO));
        s.style = normStyle(sp.getString("style", ScriptEngine.STYLE_SUSPENSE));
        s.layout = "landscape".equals(sp.getString("layout", "vertical")) ? "landscape" : "vertical";
        float spd = sp.getFloat("speed", 1.0f);
        if (spd < 0.75f) spd = 0.8f;
        if (spd > 1.35f) spd = 1.3f;
        s.speed = spd;
        s.duck = sp.getBoolean("duck", true);
        return s;
    }

    public void save(Context ctx) {
        SharedPreferences.Editor e = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit();
        e.putString("voice", LocalTts.normalizeVoice(voice));
        e.putString("style", normStyle(style));
        e.putString("layout", "landscape".equals(layout) ? "landscape" : "vertical");
        e.putFloat("speed", Math.max(0.75f, Math.min(1.35f, speed)));
        e.putBoolean("duck", duck);
        e.apply();
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("voice", voiced());
            o.put("style", normStyle(style));
            o.put("layout", "landscape".equals(layout) ? "landscape" : "vertical");
            o.put("speed", speed);
            o.put("duck", duck);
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
            s.layout = "landscape".equals(o.optString("layout", s.layout)) ? "landscape" : "vertical";
            float spd = (float) o.optDouble("speed", s.speed);
            if (spd < 0.75f) spd = 0.8f;
            if (spd > 1.35f) spd = 1.3f;
            s.speed = spd;
            s.duck = o.optBoolean("duck", s.duck);
        }
        s.save(ctx);
        return s;
    }
}
