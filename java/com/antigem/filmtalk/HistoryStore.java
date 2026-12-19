package com.antigem.filmtalk;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.util.ArrayList;
import java.util.List;

/** 作品库：视频文件在 files/videos，缩略图在 files/thumbs，索引 history.json。 */
public final class HistoryStore {

    private HistoryStore() {}

    public static File videosDir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "videos");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    public static File thumbsDir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "thumbs");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static File indexFile(Context ctx) {
        return new File(ctx.getFilesDir(), "history.json");
    }

    public static synchronized List<VideoItem> load(Context ctx) {
        List<VideoItem> list = new ArrayList<>();
        File f = indexFile(ctx);
        if (!f.exists()) return list;
        try {
            String text = new String(Util.readAll(f), "UTF-8");
            JSONArray arr = new JSONArray(text);
            for (int i = 0; i < arr.length(); i++) {
                VideoItem v = VideoItem.fromJson(arr.getJSONObject(i));
                if (!v.filePath.isEmpty() && new File(v.filePath).exists()) {
                    list.add(v);
                }
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    private static synchronized void save(Context ctx, List<VideoItem> list) {
        try {
            JSONArray arr = new JSONArray();
            for (VideoItem v : list) arr.put(v.toJson());
            FileWriter fw = new FileWriter(indexFile(ctx), false);
            fw.write(arr.toString());
            fw.close();
        } catch (Exception ignored) {
        }
    }

    public static JSONArray loadJson(Context ctx) {
        JSONArray arr = new JSONArray();
        for (VideoItem v : load(ctx)) arr.put(v.toJson());
        return arr;
    }

    public static VideoItem get(Context ctx, String id) {
        for (VideoItem v : load(ctx)) {
            if (v.id.equals(id)) return v;
        }
        return null;
    }

    public static synchronized VideoItem add(Context ctx, VideoItem item) {
        List<VideoItem> list = load(ctx);
        list.add(0, item);
        save(ctx, list);
        return item;
    }

    public static synchronized void updateSavedUri(Context ctx, String id, String uri) {
        List<VideoItem> list = load(ctx);
        for (VideoItem v : list) {
            if (v.id.equals(id)) {
                v.savedUri = uri == null ? "" : uri;
                break;
            }
        }
        save(ctx, list);
    }

    public static synchronized boolean delete(Context ctx, String id) {
        List<VideoItem> list = load(ctx);
        VideoItem target = null;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id.equals(id)) {
                target = list.remove(i);
                break;
            }
        }
        save(ctx, list);
        if (target != null) {
            try { new File(target.filePath).delete(); } catch (Exception ignored) {}
            try { if (!target.thumbPath.isEmpty()) new File(target.thumbPath).delete(); } catch (Exception ignored) {}
        }
        return target != null;
    }

    /** 读取视频元数据并生成缩略图。 */
    public static void fillMediaInfo(Context ctx, VideoItem item) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(item.filePath);
            String dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (dur != null) {
                try { item.durationMs = Long.parseLong(dur); } catch (Exception ignored) {}
            }
            int w = 0, h = 0;
            String sw = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String sh = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            String rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            try { if (sw != null) w = Integer.parseInt(sw); } catch (Exception ignored) {}
            try { if (sh != null) h = Integer.parseInt(sh); } catch (Exception ignored) {}
            int r = 0;
            try { if (rot != null) r = Integer.parseInt(rot); } catch (Exception ignored) {}
            if (r == 90 || r == 270) { int t = w; w = h; h = t; }
            item.width = w;
            item.height = h;
            try {
                Bitmap bmp = mmr.getFrameAtTime(700000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                if (bmp == null) bmp = mmr.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                if (bmp != null) {
                    int bw = bmp.getWidth(), bh = bmp.getHeight();
                    int maxW = 640;
                    if (bw > maxW) {
                        int nh = Math.max(1, bh * maxW / bw);
                        Bitmap scaled = Bitmap.createScaledBitmap(bmp, maxW, nh, true);
                        if (scaled != bmp) bmp.recycle();
                        bmp = scaled;
                    }
                    File th = new File(thumbsDir(ctx), item.id + ".jpg");
                    FileOutputStream fos = new FileOutputStream(th);
                    bmp.compress(Bitmap.CompressFormat.JPEG, 82, fos);
                    fos.close();
                    item.thumbPath = th.getAbsolutePath();
                    bmp.recycle();
                }
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        } finally {
            try { mmr.release(); } catch (Throwable ignored) {}
        }
        try { item.sizeBytes = new File(item.filePath).length(); } catch (Exception ignored) {}
    }
}
