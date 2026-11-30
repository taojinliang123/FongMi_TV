package com.fongmi.android.tv.download;

import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.utils.Notify;

// 下载前台服务：仅负责保活与通知进度，实际下载由 DownloadManager 的工作线程执行
public class DownloadService extends Service {

    private static final int NOTIFICATION_ID = 9001;
    private static DownloadService instance;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!DownloadManager.get().hasActiveWork()) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
                return;
            }
            refreshNotification();
            handler.postDelayed(this, 1000);
        }
    };

    public static void start(Context context) {
        ContextCompat.startForegroundService(context, new Intent(context, DownloadService.class));
    }

    public static void refresh(Context context) {
        if (instance != null) instance.refreshNotification();
        else if (DownloadManager.get().hasActiveWork()) start(context);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTIFICATION_ID, buildNotification());
        handler.removeCallbacks(ticker);
        handler.postDelayed(ticker, 1000);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(ticker);
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void refreshNotification() {
        try {
            startForeground(NOTIFICATION_ID, buildNotification());
        } catch (Exception ignored) {
        }
    }

    private android.app.Notification buildNotification() {
        DownloadTask task = DownloadManager.get().currentRunning();
        String title = getString(R.string.download_running);
        String text = "";
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, Notify.DEFAULT)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setOngoing(true)
                .setOnlyAlertOnce(true);
        Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (launch != null) builder.setContentIntent(PendingIntent.getActivity(this, 0, launch, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        if (task != null) {
            builder.setContentTitle(task.title());
            int percent = task.percent();
            if (percent >= 0) {
                builder.setProgress(100, percent, false);
                text = percent + "%";
            } else {
                builder.setProgress(0, 0, true);
            }
            if (task.speed > 0) text += (text.isEmpty() ? "" : " · ") + formatSize(task.speed) + "/s";
            builder.setContentText(text);
        }
        return builder.build();
    }

    public static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024 * 1024 * 1024) return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0);
        return String.format(java.util.Locale.ROOT, "%.2f GB", bytes / 1024.0 / 1024.0 / 1024.0);
    }
}
