package com.acid.browser;

import com.ziro.veil.gecko.R;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * Optional low-power Foreground Service for background / lock-screen keep-alive heartbeats.
 *
 * <p>Strictly opt-in: started only when the user manually enables the background keep-alive switch,
 * and stopped immediately via {@link #stopSelf()} when disabled.
 */
public class VeilKeepAliveService extends Service {

    private static final String TAG = "VeilKeepAliveSvc";
    private static final String CHANNEL_ID = "veil_keepalive_channel";
    private static final int NOTIFICATION_ID = 39021;

    public static final String ACTION_START = "com.acid.browser.action.KEEPALIVE_START";
    public static final String ACTION_STOP = "com.acid.browser.action.KEEPALIVE_STOP";
    public static final String EXTRA_RULE_COUNT = "rule_count";

    private static volatile boolean sRunning = false;

    public static boolean isRunning() {
        return sRunning;
    }

    public static void syncServiceState(Context context, boolean enabled, int activeRuleCount) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        if (enabled) {
            Intent intent = new Intent(app, VeilKeepAliveService.class);
            intent.setAction(ACTION_START);
            intent.putExtra(EXTRA_RULE_COUNT, Math.max(0, activeRuleCount));
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    app.startForegroundService(intent);
                } else {
                    app.startService(intent);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed to start VeilKeepAliveService", t);
            }
        } else {
            stopServiceNow(app);
        }
    }

    public static void stopServiceNow(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        try {
            app.stopService(new Intent(app, VeilKeepAliveService.class));
        } catch (Throwable t) {
            Log.w(TAG, "Failed to stop VeilKeepAliveService", t);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sRunning = true;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)) {
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }
        int count = intent != null ? intent.getIntExtra(EXTRA_RULE_COUNT, 0) : 0;
        try {
            Notification notification = buildNotification(count);
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                );
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to enter foreground mode", t);
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        sRunning = false;
        stopForegroundCompat();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {}
    }

    private Notification buildNotification(int ruleCount) {
        ensureNotificationChannel();

        Intent launch = new Intent(this, BrowserActivity.class);
        launch.setAction(Intent.ACTION_MAIN);
        launch.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) {
            piFlags |= 0x04000000; // PendingIntent.FLAG_IMMUTABLE
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0, launch, piFlags);

        String title = AcidLocale.tr("Veil 登录态保活运行中");
        String body = ruleCount > 0
            ? (AcidLocale.tr("正在守护 ") + ruleCount + AcidLocale.tr(" 条站点心跳规则"))
            : AcidLocale.tr("低功耗后台保活已就绪，点击返回浏览器");

        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= 26) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
            builder.setPriority(Notification.PRIORITY_LOW);
        }
        builder.setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi);

        return builder.build();
    }

    private void ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = nm.getNotificationChannel(CHANNEL_ID);
            if (ch == null) {
                ch = new NotificationChannel(
                    CHANNEL_ID,
                    AcidLocale.tr("登录态保活服务"),
                    NotificationManager.IMPORTANCE_LOW
                );
                ch.setDescription(AcidLocale.tr("用于锁屏/后台期间定时刷新多容器登录态心跳"));
                ch.setShowBadge(false);
                ch.enableLights(false);
                ch.enableVibration(false);
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to create notification channel", t);
        }
    }
}
