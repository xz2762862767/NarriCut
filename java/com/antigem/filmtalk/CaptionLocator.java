package com.antigem.filmtalk;

import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 原片台词字幕位置检测：抽取若干帧，在画面下半部分寻找持续出现的白色/黄色高亮文字行，
 * 返回原片对话字幕的纵向中心比例（0..1），用于让解说文案精准压在原始文字上。
 */
public final class CaptionLocator {
    private CaptionLocator() {}

    private static final class Band {
        float center; // 0..1
        float height; // 0..1
        float weight;
    }

    public static final class BandInfo {
        public float center; // 原片字幕纵向中心比例 0..1，0 表示未检测到
        public float height; // 原片字幕文字带高度比例
    }

    /** 检测不到时 center=0（调用方使用默认位置）。 */
    public static BandInfo detectBand(File video, long durMs) {
        BandInfo out = new BandInfo();
        if (video == null || !video.exists()) return out;
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        List<float[]> cands = new ArrayList<>(); // {center, height, weight, frameIndex}
        int valid = 0;
        try {
            mmr.setDataSource(video.getAbsolutePath());
            long dur = durMs;
            if (dur <= 0) {
                try {
                    String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                    if (d != null) dur = Long.parseLong(d.trim());
                } catch (Throwable ignored) {}
            }
            if (dur <= 0) return out;
            final int samples = 14;
            final float minCenter = 0.58f, maxCenter = 0.985f;
            for (int fi = 0; fi < samples; fi++) {
                long tMs = Math.round(dur * (0.08 + 0.84 * fi / (double) (samples - 1)));
                Bitmap bmp = null;
                try {
                    bmp = mmr.getFrameAtTime(tMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                } catch (Throwable ignored) {}
                if (bmp == null) continue;
                valid++;
                List<Band> bands;
                try {
                    bands = findBands(bmp);
                } catch (Throwable t) {
                    bands = null;
                }
                bmp.recycle();
                if (bands == null || bands.isEmpty()) continue;
                for (Band b : bands) {
                    if (b.center < minCenter || b.center > maxCenter) continue;
                    cands.add(new float[]{b.center, b.height, b.weight, fi});
                }
            }
        } catch (Throwable ignored) {
            return out;
        } finally {
            try { mmr.release(); } catch (Throwable ignored) {}
        }
        if (valid < 2 || cands.isEmpty()) return out;

        // 按纵向位置聚类：要求同一位置在多帧里持续出现；支持度接近时优先取最靠下的原片对白行
        java.util.List<float[]> clusters = new java.util.ArrayList<>(); // {center, support, weight}
        for (float[] c : cands) {
            boolean exists = false;
            for (float[] cl : clusters) if (Math.abs(cl[0] - c[0]) <= 0.03f) { exists = true; break; }
            if (exists) continue;
            Set<Integer> frames = new HashSet<>();
            float weightSum = 0f, centerSum = 0f;
            for (float[] o : cands) {
                if (Math.abs(o[0] - c[0]) <= 0.03f) {
                    frames.add((int) o[3]);
                    weightSum += o[2];
                    centerSum += o[0] * Math.max(0.1f, o[2]);
                }
            }
            float support = frames.size();
            if (support < Math.max(2, Math.round(valid * 0.28f))) continue;
            float center = weightSum > 1e-5f ? centerSum / weightSum : c[0];
            clusters.add(new float[]{center, support, weightSum});
        }
        if (clusters.isEmpty()) return out;
        float maxSupport = 0f;
        for (float[] cl : clusters) if (cl[1] > maxSupport) maxSupport = cl[1];
        float bestCenter = 0f;
        float bestCenterScore = -1f;
        for (float[] cl : clusters) {
            if (cl[1] < maxSupport - 1.2f) continue;
            if (cl[0] > bestCenterScore) {
                bestCenterScore = cl[0];
                bestCenter = cl[0];
            }
        }
        // 对获胜簇做加权平均（位置 + 高度）
        double sw = 0, sy = 0, sh = 0;
        for (float[] o : cands) {
            if (Math.abs(o[0] - bestCenter) <= 0.032f && o[0] >= 0.57f) {
                float w = Math.max(0.1f, o[2]);
                sw += w;
                sy += w * o[0];
                sh += w * o[1];
            }
        }
        float res = sw > 0 ? (float) (sy / sw) : bestCenter;
        float hgt = sw > 0 ? (float) (sh / sw) : 0.06f;
        if (res < 0.57f || res > 0.985f) return out;
        if (hgt < 0.025f) hgt = 0.025f;
        if (hgt > 0.12f) hgt = 0.12f;
        out.center = res;
        out.height = hgt;
        return out;
    }

    /** 兼容旧调用：只返回中心比例，检测不到返回 0。 */
    public static float detectCenterFrac(File video, long durMs) {
        BandInfo bi = detectBand(video, durMs);
        return bi == null ? 0f : bi.center;
    }

    private static List<Band> findBands(Bitmap src) {
        int bw = src.getWidth(), bh = src.getHeight();
        if (bw < 16 || bh < 16) return null;
        float scale = Math.min(1f, 640f / Math.max(bw, bh));
        Bitmap bmp = src;
        if (scale < 0.999f) {
            int nw = Math.max(8, Math.round(bw * scale));
            int nh = Math.max(8, Math.round(bh * scale));
            bmp = Bitmap.createScaledBitmap(src, nw, nh, true);
            bw = nw;
            bh = nh;
        }
        int[] px = new int[bw * bh];
        bmp.getPixels(px, 0, bw, 0, 0, bw, bh);
        if (bmp != src) bmp.recycle();

        int yStart = (int) Math.floor(bh * 0.54f);
        int yEnd = (int) Math.floor(bh * 0.99f);
        int x0 = (int) Math.floor(bw * 0.07f);
        int x1 = (int) Math.ceil(bw * 0.93f);
        int xSpan = Math.max(1, x1 - x0);
        boolean[] rowText = new boolean[bh];
        int[] rowCnt = new int[bh];

        for (int y = yStart; y < yEnd && y < bh; y++) {
            int row = y * bw;
            int cnt = 0, run = 0, bestRun = 0;
            for (int x = x0; x < x1 && x < bw; x++) {
                int c = px[row + x];
                int r = (c >> 16) & 0xff, g = (c >> 8) & 0xff, b = c & 0xff;
                int mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
                boolean white = r > 188 && g > 188 && b > 180 && (mx - mn) < 46;
                boolean yellow = r > 165 && g > 135 && b < 130 && (r - b) > 55;
                if (white || yellow) {
                    cnt++;
                    run++;
                    if (run > bestRun) bestRun = run;
                } else {
                    run = 0;
                }
            }
            rowCnt[y] = cnt;
            rowText[y] = cnt >= Math.max(3, xSpan * 0.024f)
                    && cnt <= xSpan * 0.42f
                    && bestRun >= Math.max(3, Math.round(xSpan * 0.012f));
        }

        // 连续文字行合并成带（允许 1 行空隙）
        List<Band> bands = new ArrayList<>();
        int y = yStart;
        while (y < yEnd) {
            if (!rowText[y]) { y++; continue; }
            int s = y, e = y, gapRows = 0;
            while (y + 1 < yEnd) {
                if (rowText[y + 1]) { y++; e = y; gapRows = 0; }
                else if (gapRows < 1 && y + 2 < yEnd && rowText[y + 2]) { y++; gapRows++; }
                else break;
            }
            // 计算 band 统计
            int bandH = e - s + 1;
            int sumCnt = 0;
            for (int yy = s; yy <= e; yy++) sumCnt += rowCnt[yy];
            float hFrac = bandH / (float) bh;
            float center = ((s + e) * 0.5f) / bh;
            // 字幕行通常高度 1.5%~12%，宽度不能太满；过滤掉太薄的边缘线和太大的亮面
            if (hFrac >= 0.015f && hFrac <= 0.13f && center >= 0.56f && center <= 0.985f) {
                float avgCnt = sumCnt / (float) Math.max(1, bandH);
                // 文字应集中在画面中部区域：要求有亮度像素，但不过宽
                if (avgCnt >= xSpan * 0.025f && avgCnt <= xSpan * 0.38f) {
                    Band b = new Band();
                    b.center = center;
                    b.height = hFrac;
                    b.weight = hFrac * (float) Math.sqrt(avgCnt / (double) Math.max(1, xSpan));
                    bands.add(b);
                }
            }
            y++;
        }
        // 合并距离很近的上下行
        List<Band> merged = new ArrayList<>();
        for (Band b : bands) {
            if (!merged.isEmpty()) {
                Band last = merged.get(merged.size() - 1);
                if (Math.abs(b.center - last.center) < 0.018f) {
                    float w = last.weight + b.weight;
                    if (w > 1e-5f) last.center = (last.center * last.weight + b.center * b.weight) / w;
                    last.weight = w;
                    last.height = Math.max(last.height, b.height);
                    continue;
                }
            }
            merged.add(b);
        }
        return merged;
    }
}
