package com.antigem.filmtalk;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.MediaController;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** 原生视频播放页：避免 WebView 对本地 file:// 视频的限制，兼容系统硬件解码，并支持字幕叠加。 */
public class PlayerActivity extends Activity {
    private VideoView videoView;
    private MediaController controller;
    private TextView subtitleView;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private Runnable subtitleTick;
    private int savedPos = 0;

    private static class Cue {
        long startMs;
        long endMs;
        String text;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window w = getWindow();
        w.setStatusBarColor(Color.BLACK);
        w.setNavigationBarColor(Color.BLACK);
        w.getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        videoView = new VideoView(this);
        // VideoView 继承 SurfaceView，不透明背景会盖住视频画面，必须保持无背景。
        videoView.setBackground(null);
        FrameLayout.LayoutParams vp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER);
        root.addView(videoView, vp);

        controller = new MediaController(this);
        controller.setAnchorView(videoView);
        videoView.setMediaController(controller);

        Button close = new Button(this);
        close.setText("✕");
        close.setTextColor(Color.WHITE);
        close.setTextSize(16);
        close.setBackgroundColor(Color.parseColor("#66000000"));
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(dp(42), dp(42), Gravity.TOP | Gravity.START);
        cp.setMargins(dp(14), dp(18), 0, 0);
        close.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        root.addView(close, cp);

        // 字幕已经在成片渲染阶段烧录进画面，这里不再叠加第二层字幕，避免重影
        setContentView(root);

        String id = getIntent() == null ? null : getIntent().getStringExtra("id");
        VideoItem item = HistoryStore.get(this, id == null ? "" : id);
        if (item == null || item.filePath == null || !new File(item.filePath).exists()) {
            Toast.makeText(this, "视频文件不存在或已被删除", Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        videoView.setOnPreparedListener(new android.media.MediaPlayer.OnPreparedListener() {
            @Override public void onPrepared(android.media.MediaPlayer mp) {
                videoView.setBackground(null);
                mp.setOnInfoListener(new android.media.MediaPlayer.OnInfoListener() {
                    @Override public boolean onInfo(android.media.MediaPlayer mp2, int what, int extra) {
                        if (what == android.media.MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                            videoView.setBackground(null);
                        }
                        return false;
                    }
                });
                if (savedPos > 0) {
                    videoView.seekTo(savedPos);
                }
                videoView.start();
                controller.show(0);
            }
        });
        videoView.setOnErrorListener(new android.media.MediaPlayer.OnErrorListener() {
            @Override public boolean onError(android.media.MediaPlayer mp, int what, int extra) {
                Toast.makeText(PlayerActivity.this,
                        "播放失败：系统播放器不支持该视频编码，可保存到相册后用其他播放器打开",
                        Toast.LENGTH_LONG).show();
                return true;
            }
        });
        videoView.setOnCompletionListener(new android.media.MediaPlayer.OnCompletionListener() {
            @Override public void onCompletion(android.media.MediaPlayer mp) {
                controller.show(0);
            }
        });

        if (savedInstanceState != null) {
            savedPos = savedInstanceState.getInt("pos", 0);
        }
        videoView.setVideoPath(item.filePath);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onPause() {
        super.onPause();
        try {
            if (videoView != null && videoView.isPlaying()) {
                savedPos = videoView.getCurrentPosition();
                videoView.pause();
            }
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        try {
            if (videoView != null) outState.putInt("pos", videoView.getCurrentPosition());
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onDestroy() {
        if (subtitleTick != null) {
            try { uiHandler.removeCallbacks(subtitleTick); } catch (Throwable ignored) {}
        }
        super.onDestroy();
    }
}
