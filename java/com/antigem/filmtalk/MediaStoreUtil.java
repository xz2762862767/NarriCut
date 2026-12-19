package com.antigem.filmtalk;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public final class MediaStoreUtil {
    private MediaStoreUtil() {}

    /** 把成片复制到系统相册 Movies/NarriCut。返回相册 Uri 字符串（旧系统可能为文件路径）。 */
    public static String saveToGallery(Context ctx, VideoItem item) throws Exception {
        File src = new File(item.filePath);
        if (!src.exists()) throw new IOException("视频文件不存在");
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date(item.createdAt > 0 ? item.createdAt : System.currentTimeMillis()));
        String displayName = "NarriCut_" + stamp + ".mp4";

        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver resolver = ctx.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Video.Media.DISPLAY_NAME, displayName);
            values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/NarriCut");
            values.put(MediaStore.Video.Media.IS_PENDING, 1);
            Uri uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new IOException("无法创建相册文件");
            InputStream in = new java.io.FileInputStream(src);
            try {
                OutputStream out = resolver.openOutputStream(uri);
                if (out == null) throw new IOException("无法写入相册");
                try {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    out.flush();
                } finally {
                    try { out.close(); } catch (Exception ignored) {}
                }
            } finally {
                try { in.close(); } catch (Exception ignored) {}
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Video.Media.IS_PENDING, 0);
            resolver.update(uri, done, null, null);
            return uri.toString();
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "NarriCut");
            if (!dir.exists()) dir.mkdirs();
            File dst = new File(dir, displayName);
            if (dst.exists()) dst.delete();
            FileOutputStream fos = new FileOutputStream(dst);
            try {
                InputStream in = new java.io.FileInputStream(src);
                try {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
                    fos.flush();
                } finally {
                    try { in.close(); } catch (Exception ignored) {}
                }
            } finally {
                try { fos.close(); } catch (Exception ignored) {}
            }
            MediaScannerConnection.scanFile(ctx, new String[]{dst.getAbsolutePath()}, new String[]{"video/mp4"}, null);
            return Uri.fromFile(dst).toString();
        }
    }
}
