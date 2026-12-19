package com.antigem.filmtalk;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;

/** 生成期间的前台保活服务，避免切到后台后任务被系统冻结/回收。 */
public class GenService extends Service {
    private static final String CHANNEL = "filmtalk_gen";
    private static final int NOTIFY_ID = 1001;

    public static void start(Context ctx) {
        try {
            Intent i = new Intent(ctx, GenService.class);
            ctx.startForegroundService(i);
        } catch (Throwable ignored) {}
    }

    public static void stop(Context ctx) {
        try {
            ctx.stopService(new Intent(ctx, GenService.class));
        } catch (Throwable ignored) {}
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "本地解说成片任务", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("本地影视解说成片期间的进度保活通知");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            Intent open = new Intent(this, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (android.os.Build.VERSION.SDK_INT >= 23) piFlags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getActivity(this, 0, open, piFlags);
            Notification n = new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle("NarriCut · 本地影视解说")
                    .setContentText("正在本地生成解说成片，不耗流量，完成后会通知你")
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .setShowWhen(false)
                    .build();
            startForeground(NOTIFY_ID, n);
        } catch (Throwable ignored) {
            try { stopSelf(); } catch (Throwable ignored2) {}
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
