package com.antigem.filmtalk;

import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** 从视频里抽帧（给视觉模型看 / 给界面做预览图）。 */
public final class FrameExtractor {
    private FrameExtractor() {}

    public static class Frame {
        public long timeMs;
        public byte[] jpeg;
    }

    public interface Progress {
        void onFrame(int done, int total);
    }

    public interface CancelCheck {
        void check() throws Exception;
    }

    private static int[] rotatedDims(MediaMetadataRetriever mmr, int fallbackW, int fallbackH) {
        int w = fallbackW, h = fallbackH, rot = 0;
        try {
            String sw = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String sh = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            String sr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            if (sw != null) w = Integer.parseInt(sw);
            if (sh != null) h = Integer.parseInt(sh);
            if (sr != null) rot = Integer.parseInt(sr);
        } catch (Throwable ignored) {}
        rot = ((rot % 360) + 360) % 360;
        if (rot == 90 || rot == 270) { int t = w; w = h; h = t; }
        if (w <= 0 || h <= 0) { w = 1280; h = 720; }
        return new int[]{w, h};
    }

    static Bitmap grab(MediaMetadataRetriever mmr, long timeUs, int maxSide) {
        return grabAt(mmr, timeUs, maxSide, false);
    }

    /** 抽帧：closestSync=true 时优先取最近关键帧，速度快，适合本地分析。 */
    static Bitmap grabAt(MediaMetadataRetriever mmr, long timeUs, int maxSide, boolean closestSync) {
        int[] dims = rotatedDims(mmr, 0, 0);
        int w = dims[0], h = dims[1];
        int dstW, dstH;
        if (w >= h) {
            dstW = Math.min(maxSide, w);
            dstH = Math.max(2, (int) Math.round(dstW * (double) h / w));
        } else {
            dstH = Math.min(maxSide, h);
            dstW = Math.max(2, (int) Math.round(dstH * (double) w / h));
        }
        Bitmap bmp = null;
        if (Build.VERSION.SDK_INT >= 27) {
            try {
                bmp = mmr.getScaledFrameAtTime(timeUs,
                        closestSync ? MediaMetadataRetriever.OPTION_CLOSEST_SYNC : MediaMetadataRetriever.OPTION_CLOSEST,
                        dstW, dstH);
            } catch (Throwable ignored) {}
        }
        if (bmp == null) {
            try {
                bmp = mmr.getFrameAtTime(timeUs,
                        closestSync ? MediaMetadataRetriever.OPTION_CLOSEST_SYNC : MediaMetadataRetriever.OPTION_CLOSEST);
            } catch (Throwable ignored) {}
        }
        if (bmp == null) {
            try { bmp = mmr.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC); } catch (Throwable ignored) {}
        }
        if (bmp == null) {
            try { bmp = mmr.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST); } catch (Throwable ignored) {}
        }
        if (bmp == null) return null;
        int bw = bmp.getWidth(), bh = bmp.getHeight();
        int curMax = Math.max(bw, bh);
        if (curMax > maxSide) {
            float scale = maxSide / (float) curMax;
            int nw = Math.max(2, Math.round(bw * scale));
            int nh = Math.max(2, Math.round(bh * scale));
            Bitmap scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true);
            if (scaled != bmp) bmp.recycle();
            bmp = scaled;
        }
        return bmp;
    }

    /** 按时间顺序等间隔抽取 count 张截图（JPEG）。 */
    public static List<Frame> extract(File video, long durMs, int count, int maxSide, Progress cb, CancelCheck cancel) throws Exception {
        List<Frame> out = new ArrayList<>();
        if (count < 1) count = 1;
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(video.getAbsolutePath());
            long dur = durMs > 0 ? durMs : readDurationMs(mmr);
            for (int i = 0; i < count; i++) {
                if (cancel != null) cancel.check();
                double frac = count == 1 ? 0.5 : (0.04 + 0.92 * i / (double) (count - 1));
                long tMs = Math.max(0, Math.min(dur - 80, Math.round(dur * frac)));
                if (tMs < 0) tMs = 0;
                Bitmap bmp = grab(mmr, tMs * 1000L, maxSide);
                if (bmp == null) continue;
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                bmp.compress(Bitmap.CompressFormat.JPEG, 82, bos);
                bmp.recycle();
                byte[] jpeg = bos.toByteArray();
                if (jpeg.length < 300) continue;
                Frame f = new Frame();
                f.timeMs = tMs;
                f.jpeg = jpeg;
                out.add(f);
                if (cb != null) cb.onFrame(i + 1, count);
            }
        } finally {
            try { mmr.release(); } catch (Throwable ignored) {}
        }
        if (out.isEmpty()) throw new Exception("无法从视频中抽取画面，请换一个视频试试");
        return out;
    }

    private static long readDurationMs(MediaMetadataRetriever mmr) {
        try {
            String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (d != null) return Long.parseLong(d);
        } catch (Throwable ignored) {}
        return 0;
    }

    /** 生成视频预览帧 data URL。 */
    public static String previewDataUrl(File video, long durMs, int maxSide) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(video.getAbsolutePath());
            long dur = durMs > 0 ? durMs : readDurationMs(mmr);
            long tMs = Math.min(Math.max(200, dur / 5), Math.max(0, dur - 80));
            Bitmap bmp = grab(mmr, tMs * 1000L, maxSide);
            if (bmp == null) return "";
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 80, bos);
            bmp.recycle();
            return "data:image/jpeg;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable t) {
            return "";
        } finally {
            try { mmr.release(); } catch (Throwable ignored) {}
        }
    }
}
