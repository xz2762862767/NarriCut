package com.antigem.filmtalk;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.List;

/** 只读内容提供者：向本应用 WebView 提供封面图，并向分享目标应用临时授权成片。 */
public class VideoProvider extends ContentProvider {
    public static final String AUTHORITY = "com.antigem.filmtalk.videos";

    public static Uri uriFor(VideoItem item) {
        return Uri.parse("content://" + AUTHORITY + "/" + item.id);
    }

    public static Uri thumbUriFor(VideoItem item) {
        return Uri.parse("content://" + AUTHORITY + "/thumb/" + item.id);
    }

    private VideoItem findItem(String id) {
        if (id == null || id.isEmpty() || getContext() == null) return null;
        for (VideoItem v : HistoryStore.load(getContext())) {
            if (v.id.equals(id)) return v;
        }
        return null;
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (getContext() == null) throw new FileNotFoundException("no context");
        List<String> segs = uri == null ? null : uri.getPathSegments();
        String id;
        boolean thumb = false;
        if (segs != null && segs.size() >= 2 && "thumb".equals(segs.get(0))) {
            thumb = true;
            id = segs.get(1);
        } else {
            id = uri == null ? "" : uri.getLastPathSegment();
        }
        VideoItem item = findItem(id);
        if (item == null) throw new FileNotFoundException("video not found");
        String path = thumb ? item.thumbPath : item.filePath;
        if (path == null || path.isEmpty()) throw new FileNotFoundException("file missing");
        File f = new File(path);
        if (!f.exists()) throw new FileNotFoundException("file missing");
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        List<String> segs = uri == null ? null : uri.getPathSegments();
        if (segs != null && segs.size() >= 2 && "thumb".equals(segs.get(0))) return "image/jpeg";
        return "video/mp4";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
