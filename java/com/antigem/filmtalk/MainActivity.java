package com.antigem.filmtalk;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.View;
import android.view.Window;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** 主界面：WebView 承载全部 UI，Native 桥负责选视频、本地任务调度、音色试听、播放、相册、分享。 */
public class MainActivity extends Activity {
    private static final int REQ_PICK_VIDEO = 311;
    private static final int REQ_STORAGE_PERM = 312;

    private WebView web;
    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private String pendingSaveId = null;
    private MediaPlayer previewPlayer;
    private final AtomicInteger previewSeq = new AtomicInteger(0);

    private final FilmEngine.Listener engineListener = new FilmEngine.Listener() {
        @Override
        public void onEvent(JSONObject event) {
            dispatch(event);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Window w = getWindow();
        w.setStatusBarColor(Color.parseColor("#0B0B10"));
        w.setNavigationBarColor(Color.parseColor("#101017"));
        w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE);

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#0B0B10"));
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setLongClickable(true);
        web.setHapticFeedbackEnabled(false);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        try { s.setAllowFileAccessFromFileURLs(true); } catch (Throwable ignored) {}
        try { s.setAllowUniversalAccessFromFileURLs(false); } catch (Throwable ignored) {}
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setTextZoom(100);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        if (Build.VERSION.SDK_INT >= 26) {
            try { s.setSafeBrowsingEnabled(false); } catch (Throwable ignored) {}
        }

        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());
        web.addJavascriptInterface(new Bridge(), "Native");
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);

        FilmEngine.get(this).setListener(engineListener);
    }

    private void dispatch(final JSONObject ev) {
        if (ev == null) return;
        runOnUiThread(new Runnable() {
            @Override public void run() {
                WebView w = web;
                if (w == null) return;
                try {
                    String js = "window.__onNative&&window.__onNative(" + JSONObject.quote(ev.toString()) + ")";
                    w.evaluateJavascript(js, null);
                } catch (Exception ignored) {}
            }
        });
    }

    private void dispatchSimple(String type, boolean ok, String message) {
        JSONObject ev = new JSONObject();
        try {
            ev.put("type", type);
            ev.put("ok", ok);
            if (message != null) ev.put("message", message);
        } catch (Exception ignored) {}
        dispatch(ev);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) {
            web.postDelayed(new Runnable() {
                @Override public void run() {
                    if (web != null) {
                        web.evaluateJavascript("window.__onResume&&window.__onResume()", null);
                    }
                }
            }, 150);
        }
    }

    @Override
    protected void onStop() {
        stopPreviewPlayback();
        super.onStop();
    }

    @Override
    public void onBackPressed() {
        WebView w = web;
        if (w == null) {
            super.onBackPressed();
            return;
        }
        w.evaluateJavascript("(window.__onBack&&window.__onBack())||0", value -> {
            if (value == null || !value.contains("1")) {
                finish();
            }
        });
    }

    @Override
    protected void onDestroy() {
        stopPreviewPlayback();
        previewSeq.incrementAndGet();
        FilmEngine.get(this).setListener(null);
        try { LocalTts.release(); } catch (Throwable ignored) {}
        if (web != null) {
            try { web.removeJavascriptInterface("Native"); } catch (Exception ignored) {}
            try { web.destroy(); } catch (Exception ignored) {}
            web = null;
        }
        pool.shutdownNow();
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_VIDEO) return;
        if (resultCode != RESULT_OK || data == null) {
            dispatchSimple("video_cancel", false, null);
            return;
        }
        Uri uri = data.getData();
        if (uri == null && data.getClipData() != null && data.getClipData().getItemCount() > 0) {
            ClipData.Item it = data.getClipData().getItemAt(0);
            uri = it.getUri();
        }
        if (uri == null) {
            dispatchSimple("video_cancel", false, null);
            return;
        }
        final Uri picked = uri;
        pool.execute(new Runnable() {
            @Override public void run() {
                JSONObject ev = new JSONObject();
                try {
                    String name = "我的片段.mp4";
                    try {
                        Cursor c = getContentResolver().query(picked, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
                        if (c != null) {
                            try {
                                if (c.moveToFirst()) {
                                    String n = c.getString(0);
                                    if (n != null && !n.trim().isEmpty()) name = n.trim();
                                }
                            } finally {
                                try { c.close(); } catch (Exception ignored) {}
                            }
                        }
                    } catch (Throwable ignored) {}

                    File dir = new File(getFilesDir(), "inputs");
                    if (!dir.exists()) dir.mkdirs();
                    File dst = new File(dir, "input_" + System.currentTimeMillis() + ".mp4");
                    InputStream in = getContentResolver().openInputStream(picked);
                    if (in == null) throw new Exception("无法读取所选视频");
                    long total = 0;
                    try {
                        FileOutputStream fos = new FileOutputStream(dst);
                        try {
                            byte[] buf = new byte[65536];
                            int n;
                            while ((n = in.read(buf)) > 0) {
                                fos.write(buf, 0, n);
                                total += n;
                                if (total > 2L * 1024 * 1024 * 1024) throw new Exception("视频文件超过 2GB，请先裁剪短一些再上传");
                            }
                            fos.flush();
                        } finally {
                            try { fos.close(); } catch (Exception ignored) {}
                        }
                    } finally {
                        try { in.close(); } catch (Exception ignored) {}
                    }
                    if (total < 1000) {
                        dst.delete();
                        throw new Exception("视频文件为空");
                    }
                    long durMs = 0;
                    int w = 0, h = 0;
                    MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                    try {
                        mmr.setDataSource(dst.getAbsolutePath());
                        String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                        if (d != null) durMs = Long.parseLong(d);
                        String sw = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
                        String sh = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
                        String rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                        if (sw != null) w = Integer.parseInt(sw);
                        if (sh != null) h = Integer.parseInt(sh);
                        int r = rot == null ? 0 : Integer.parseInt(rot);
                        if (r == 90 || r == 270) { int t = w; w = h; h = t; }
                    } catch (Throwable ignored) {
                    } finally {
                        try { mmr.release(); } catch (Throwable ignored) {}
                    }
                    if (durMs < 1000) {
                        dst.delete();
                        throw new Exception("无法识别这个视频，或视频不足 1 秒");
                    }
                    // 清理旧的上传缓存
                    File[] olds = dir.listFiles();
                    if (olds != null) {
                        for (File f : olds) {
                            if (!f.equals(dst)) { try { f.delete(); } catch (Exception ignored) {} }
                        }
                    }
                    String preview = FrameExtractor.previewDataUrl(dst, durMs, 560);
                    ev.put("type", "video_picked");
                    ev.put("ok", true);
                    ev.put("path", dst.getAbsolutePath());
                    ev.put("name", name);
                    ev.put("durationMs", durMs);
                    ev.put("width", w);
                    ev.put("height", h);
                    ev.put("sizeBytes", total);
                    ev.put("preview", preview);
                } catch (Throwable e) {
                    try {
                        ev.put("type", "video_picked");
                        ev.put("ok", false);
                        ev.put("message", e.getMessage() == null ? "视频处理失败，请换一个试试" : e.getMessage());
                    } catch (Exception ignored) {}
                }
                dispatch(ev);
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_STORAGE_PERM) return;
        boolean granted = grantResults != null && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (granted && pendingSaveId != null) {
            String id = pendingSaveId;
            pendingSaveId = null;
            doSaveToGallery(id);
        } else {
            pendingSaveId = null;
            JSONObject ev = new JSONObject();
            try {
                ev.put("type", "saved");
                ev.put("ok", false);
                ev.put("message", "没有存储权限，无法保存到相册");
            } catch (Exception ignored) {}
            dispatch(ev);
        }
    }

    private void doSaveToGallery(final String id) {
        pool.execute(new Runnable() {
            @Override public void run() {
                JSONObject ev = new JSONObject();
                try {
                    VideoItem item = HistoryStore.get(MainActivity.this, id);
                    if (item == null) throw new Exception("作品不存在或已被删除");
                    String uri = MediaStoreUtil.saveToGallery(MainActivity.this, item);
                    HistoryStore.updateSavedUri(MainActivity.this, id, uri);
                    ev.put("type", "saved");
                    ev.put("ok", true);
                    ev.put("id", id);
                    ev.put("uri", uri);
                    ev.put("message", "已保存到相册 Movies/NarriCut");
                } catch (Exception e) {
                    try {
                        ev.put("type", "saved");
                        ev.put("ok", false);
                        ev.put("id", id);
                        ev.put("message", "保存失败：" + (e.getMessage() == null ? "未知错误" : e.getMessage()));
                    } catch (Exception ignored) {}
                }
                dispatch(ev);
            }
        });
    }

    private void shareOnUi(final String id) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                try {
                    VideoItem item = HistoryStore.get(MainActivity.this, id);
                    if (item == null) throw new Exception("作品不存在");
                    Uri uri = VideoProvider.uriFor(item);
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("video/mp4");
                    send.putExtra(Intent.EXTRA_STREAM, uri);
                    send.putExtra(Intent.EXTRA_SUBJECT, "NarriCut · 本地影视解说");
                    send.setClipData(ClipData.newRawUri("video", uri));
                    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    Intent chooser = Intent.createChooser(send, "分享解说成片");
                    chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(chooser);
                    dispatchSimple("shared", true, null);
                } catch (Exception e) {
                    dispatchSimple("shared", false, e.getMessage() == null ? "分享失败" : e.getMessage());
                }
            }
        });
    }

    // ---------------------------------------------------------------- 音色试听

    private static final String PREVIEW_TEXT = "注意看，这个男人叫小帅，可就在下一秒，反转来了！";

    /** 只在 UI 线程调用。 */
    private void releasePreviewPlayer() {
        MediaPlayer mp = previewPlayer;
        previewPlayer = null;
        if (mp != null) {
            try { mp.stop(); } catch (Throwable ignored) {}
            try { mp.release(); } catch (Throwable ignored) {}
        }
    }

    private void stopPreviewPlayback() {
        previewSeq.incrementAndGet();
        runOnUiThread(new Runnable() {
            @Override public void run() { releasePreviewPlayer(); }
        });
    }

    private void playPreviewWav(final File wav, final String voice, final int seq) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (seq != previewSeq.get()) return;
                releasePreviewPlayer();
                JSONObject ev = new JSONObject();
                try {
                    MediaPlayer mp = new MediaPlayer();
                    AudioAttributes attrs = new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build();
                    mp.setAudioAttributes(attrs);
                    mp.setDataSource(wav.getAbsolutePath());
                    mp.prepare();
                    mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                        @Override public void onCompletion(MediaPlayer m) {
                            try { m.release(); } catch (Throwable ignored) {}
                            if (previewPlayer == m) previewPlayer = null;
                            JSONObject done = new JSONObject();
                            try {
                                done.put("type", "voice_preview");
                                done.put("voice", voice);
                                done.put("state", "done");
                            } catch (Exception ignored) {}
                            dispatch(done);
                        }
                    });
                    mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                        @Override public boolean onError(MediaPlayer m, int what, int extra) {
                            try { m.release(); } catch (Throwable ignored) {}
                            if (previewPlayer == m) previewPlayer = null;
                            JSONObject done = new JSONObject();
                            try {
                                done.put("type", "voice_preview");
                                done.put("voice", voice);
                                done.put("state", "error");
                                done.put("message", "试听播放失败");
                            } catch (Exception ignored) {}
                            dispatch(done);
                            return true;
                        }
                    });
                    previewPlayer = mp;
                    mp.start();
                    ev.put("type", "voice_preview");
                    ev.put("voice", voice);
                    ev.put("state", "playing");
                    dispatch(ev);
                } catch (Throwable t) {
                    releasePreviewPlayer();
                    try {
                        ev.put("type", "voice_preview");
                        ev.put("voice", voice);
                        ev.put("state", "error");
                        ev.put("message", "试听播放失败：" + (t.getMessage() == null ? "未知错误" : t.getMessage()));
                    } catch (Exception ignored) {}
                    dispatch(ev);
                }
            }
        });
    }

    private static void writeWav(File out, short[] samples, int sr) throws Exception {
        int dataLen = samples.length * 2;
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(44 + dataLen);
        java.nio.ByteBuffer h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        h.put("RIFF".getBytes("US-ASCII"));
        h.putInt(36 + dataLen);
        h.put("WAVE".getBytes("US-ASCII"));
        h.put("fmt ".getBytes("US-ASCII"));
        h.putInt(16);
        h.putShort((short) 1);
        h.putShort((short) 1);
        h.putInt(sr);
        h.putInt(sr * 2);
        h.putShort((short) 2);
        h.putShort((short) 16);
        h.put("data".getBytes("US-ASCII"));
        h.putInt(dataLen);
        bos.write(h.array());
        byte[] pcm = new byte[dataLen];
        for (int i = 0; i < samples.length; i++) {
            pcm[i * 2] = (byte) (samples[i] & 0xff);
            pcm[i * 2 + 1] = (byte) ((samples[i] >> 8) & 0xff);
        }
        bos.write(pcm);
        FileOutputStream fos = new FileOutputStream(out);
        try { fos.write(bos.toByteArray()); fos.flush(); } finally { try { fos.close(); } catch (Exception ignored) {} }
    }

    // ---------------------------------------------------------------- bridge

    public class Bridge {
        @JavascriptInterface
        public String getBootstrap() {
            JSONObject o = new JSONObject();
            try {
                o.put("settings", Settings.load(MainActivity.this).toJson());
                o.put("history", HistoryStore.loadJson(MainActivity.this));
                o.put("engine", FilmEngine.get(MainActivity.this).getState());
                o.put("version", "6.0.0");
                o.put("sdk", Build.VERSION.SDK_INT);
                JSONArray voices = new JSONArray();
                String[] ids = new String[]{LocalTts.VOICE_MELO, LocalTts.VOICE_XIAOYA, LocalTts.VOICE_NARRATOR, LocalTts.VOICE_CHAOWEN,
                        LocalTts.VOICE_YUNJIAN, LocalTts.VOICE_YUNXI, LocalTts.VOICE_YUNXIA, LocalTts.VOICE_YUNYANG, LocalTts.VOICE_SYSTEM};
                for (String id : ids) {
                    JSONObject v = new JSONObject();
                    v.put("id", id);
                    v.put("name", LocalTts.displayName(id));
                    v.put("desc", LocalTts.voiceDesc(id));
                    v.put("tag", LocalTts.voiceTag(id));
                    v.put("neural", LocalTts.isNeural(id));
                    v.put("online", LocalTts.isOnline(id));
                    voices.put(v);
                }
                o.put("voices", voices);
            } catch (Exception ignored) {}
            return o.toString();
        }

        @JavascriptInterface
        public String getEngineState() {
            return FilmEngine.get(MainActivity.this).getState().toString();
        }

        @JavascriptInterface
        public String saveSettings(String json) {
            try {
                Settings s = Settings.fromJson(MainActivity.this, new JSONObject(json));
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("settings", s.toJson());
                return o.toString();
            } catch (Exception e) {
                JSONObject o = new JSONObject();
                try {
                    o.put("ok", false);
                    o.put("message", e.getMessage() == null ? "保存失败" : e.getMessage());
                } catch (Exception ignored) {}
                return o.toString();
            }
        }

        @JavascriptInterface
        public void previewVoice(final String voiceId) {
            final String voice = LocalTts.normalizeVoice(voiceId);
            if (FilmEngine.get(MainActivity.this).isRunning()) {
                dispatchSimple("voice_preview", false, "成片正在生成中，完成后再试听音色");
                return;
            }
            stopPreviewPlayback();
            final int seq = previewSeq.incrementAndGet();
            JSONObject loading = new JSONObject();
            try {
                loading.put("type", "voice_preview");
                loading.put("voice", voice);
                loading.put("state", "loading");
                dispatch(loading);
            } catch (Exception ignored) {}
            pool.execute(new Runnable() {
                @Override public void run() {
                    JSONObject ev = new JSONObject();
                    try {
                        if (seq != previewSeq.get()) return;
                        final File wav = new File(getCacheDir(), "voice_preview.wav");
                        TtsSynthesizer.WavPcm w;
                        if (LocalTts.isNeural(voice)) {
                            w = LocalTts.synthesize(MainActivity.this, voice, PREVIEW_TEXT, 1.0f, null);
                        } else if (LocalTts.isOnline(voice)) {
                            w = EdgeTts.synthesize(getCacheDir(), voice, PREVIEW_TEXT, 1.0f);
                        } else {
                            TtsSynthesizer tts = new TtsSynthesizer(MainActivity.this);
                            try { w = tts.synthesizeLong(PREVIEW_TEXT, getCacheDir(), 1.05f); }
                            finally { tts.release(); }
                        }
                        if (seq != previewSeq.get()) return;
                        if (w == null || w.samples == null || w.samples.length == 0) throw new Exception("没有生成试听音频");
                        writeWav(wav, w.samples, w.sampleRate > 0 ? w.sampleRate : 22050);
                        if (seq != previewSeq.get()) return;
                        playPreviewWav(wav, voice, seq);
                    } catch (Throwable t) {
                        if (seq != previewSeq.get()) return;
                        if (LocalTts.isNeural(voice)) {
                            // 试听失败时不要拖垮正式生成：释放半加载的引擎，把原因告诉用户
                            LocalTts.release();
                        }
                        try {
                            ev.put("type", "voice_preview");
                            ev.put("voice", voice);
                            ev.put("state", "error");
                            ev.put("message", "试听失败：" + (t.getMessage() == null ? "音色引擎不可用" : t.getMessage()));
                        } catch (Exception ignored) {}
                        dispatch(ev);
                    }
                }
            });
        }

        @JavascriptInterface
        public void stopVoicePreview() {
            stopPreviewPlayback();
            JSONObject ev = new JSONObject();
            try {
                ev.put("type", "voice_preview");
                ev.put("state", "stopped");
            } catch (Exception ignored) {}
            dispatch(ev);
        }

        @JavascriptInterface
        public void pickVideo() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        intent.addCategory(Intent.CATEGORY_OPENABLE);
                        intent.setType("video/*");
                        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false);
                        startActivityForResult(Intent.createChooser(intent, "选择影视片段"), REQ_PICK_VIDEO);
                    } catch (Exception e) {
                        dispatchSimple("video_picked", false, "无法打开视频选择器：" + e.getMessage());
                    }
                }
            });
        }

        @JavascriptInterface
        public void startJob(String planJson) {
            stopPreviewPlayback();
            try {
                JSONObject plan = new JSONObject(planJson);
                boolean ok = FilmEngine.get(MainActivity.this).start(plan, engineListener);
                if (!ok) {
                    JSONObject ev = new JSONObject();
                    ev.put("type", "job_error");
                    ev.put("message", "已有一个成片任务正在进行中，请等待完成或先取消");
                    dispatch(ev);
                }
            } catch (Exception e) {
                JSONObject ev = new JSONObject();
                try {
                    ev.put("type", "job_error");
                    ev.put("message", "任务参数错误：" + e.getMessage());
                } catch (Exception ignored) {}
                dispatch(ev);
            }
        }

        @JavascriptInterface
        public void cancelJob() {
            FilmEngine.get(MainActivity.this).cancel();
        }

        @JavascriptInterface
        public void deleteVideo(final String id) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    boolean ok = HistoryStore.delete(MainActivity.this, id);
                    JSONObject ev = new JSONObject();
                    try {
                        ev.put("type", "deleted");
                        ev.put("ok", ok);
                        ev.put("id", id);
                    } catch (Exception ignored) {}
                    dispatch(ev);
                }
            });
        }

        @JavascriptInterface
        public void saveToGallery(final String id) {
            if (Build.VERSION.SDK_INT < 29
                    && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                pendingSaveId = id;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE_PERM);
                    }
                });
                return;
            }
            doSaveToGallery(id);
        }

        @JavascriptInterface
        public void playVideo(final String id) {
            final VideoItem item = HistoryStore.get(MainActivity.this, id == null ? "" : id);
            if (item == null) {
                dispatchSimple("toast", false, "作品不存在或文件已被删除");
                return;
            }
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        Intent i = new Intent(MainActivity.this, PlayerActivity.class);
                        i.putExtra("id", item.id);
                        startActivity(i);
                    } catch (Exception e) {
                        Toast.makeText(MainActivity.this, "无法打开播放器", Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }

        @JavascriptInterface
        public void shareVideo(final String id) {
            VideoItem item = HistoryStore.get(MainActivity.this, id);
            if (item == null) {
                dispatchSimple("shared", false, "作品不存在");
                return;
            }
            shareOnUi(id);
        }

        @JavascriptInterface
        public void fetchAiModels(final String apiKey, final String baseUrl) {
            pool.execute(new Runnable() {
                @Override public void run() {
                    JSONObject ev = new JSONObject();
                    try {
                        java.util.List<String> models = VideoApi.listModels(apiKey, baseUrl);
                        JSONArray arr = new JSONArray();
                        for (String m : models) arr.put(m);
                        ev.put("type", "ai_models");
                        ev.put("ok", true);
                        ev.put("models", arr);
                    } catch (Throwable t) {
                        String msg = t.getMessage() == null ? "拉取模型失败" : t.getMessage();
                        if (t instanceof VideoApi.ApiException) {
                            int st = ((VideoApi.ApiException) t).httpStatus;
                            if (st == 401) msg = "API Key 无效或已过期（401）";
                            else if (st == 403) msg = "没有权限拉取模型（403）：" + msg;
                            else if (st == 404) msg = "该接口不支持拉取模型（404），请手动填写模型名";
                            else if (st == 429) msg = "请求太频繁或额度不足（429）";
                        }
                        try {
                            ev.put("type", "ai_models");
                            ev.put("ok", false);
                            ev.put("message", msg);
                        } catch (Exception ignored) {}
                    }
                    dispatch(ev);
                }
            });
        }

        @JavascriptInterface
        public void openUrl(final String url) {
            if (url == null) return;
            final String u = url.trim();
            if (!u.startsWith("http://") && !u.startsWith("https://")) return;
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(u)));
                    } catch (Exception e) {
                        Toast.makeText(MainActivity.this, "无法打开浏览器", Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }

        @JavascriptInterface
        public void copyText(final String text) {
            if (text == null) return;
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        android.content.ClipboardManager cm =
                                (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("NarriCut", text));
                    } catch (Throwable ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void toast(final String msg) {
            if (msg == null) return;
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show();
                }
            });
        }
    }
}
