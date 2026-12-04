package com.acid.browser;

import com.ziro.veil.gecko.R;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import java.lang.ref.WeakReference;

/**
 * Unified low-power Foreground Service for background keep-alive heartbeats AND the local MCP server.
 *
 * <p>Manages a combined state machine ({@code ruleKeepAliveEnabled || mcpRunning}) so enabling both
 * features displays a single unified notification without duplicates, and turning off one feature
 * never kills the service while the other remains active.
 */
public class VeilKeepAliveService extends Service {

    private static final String TAG = "VeilKeepAliveSvc";
    private static final String CHANNEL_ID = "veil_keepalive_channel";
    private static final int NOTIFICATION_ID = 39021;

    public static final String ACTION_START = "com.acid.browser.action.KEEPALIVE_START";
    public static final String ACTION_STOP = "com.acid.browser.action.KEEPALIVE_STOP";
    public static final String ACTION_STOP_MCP = "com.acid.browser.action.KEEPALIVE_STOP_MCP";
    public static final String ACTION_BROADCAST_STOP_MCP = "com.acid.browser.action.MCP_STOP_REQUESTED";

    public static final String EXTRA_RULE_ENABLED = "rule_enabled";
    public static final String EXTRA_RULE_COUNT = "rule_count";
    public static final String EXTRA_MCP_RUNNING = "mcp_running";
    public static final String EXTRA_MCP_PORT = "mcp_port";
    public static final String EXTRA_MCP_HOST = "mcp_host";
    public static final String EXTRA_MCP_RELAY_ENABLED = "mcp_relay_enabled";
    public static final String EXTRA_MCP_RELAY_CONNECTED = "mcp_relay_connected";

    private static final Object STATE_LOCK = new Object();
    private static boolean sRuleKeepAliveEnabled = false;
    private static int sActiveRuleCount = 0;
    private static boolean sMcpRunning = false;
    private static int sMcpPort = HttpControlServer.DEFAULT_PORT;
    private static String sMcpHost = "127.0.0.1";
    private static boolean sMcpRelayEnabled = false;
    private static boolean sMcpRelayConnected = false;
    private static WeakReference<Runnable> sMcpStopHandlerRef = new WeakReference<Runnable>(null);

    private static volatile boolean sRunning = false;

    public static boolean isRunning() {
        return sRunning;
    }

    public static boolean isRuleKeepAliveActive() {
        synchronized (STATE_LOCK) {
            return sRuleKeepAliveEnabled;
        }
    }

    public static boolean isMcpKeepAliveActive() {
        synchronized (STATE_LOCK) {
            return sMcpRunning;
        }
    }

    public static boolean isMcpRelayActive() {
        synchronized (STATE_LOCK) {
            return sMcpRelayEnabled;
        }
    }

    public static boolean isMcpRelayConnected() {
        synchronized (STATE_LOCK) {
            return sMcpRelayEnabled && sMcpRelayConnected;
        }
    }

    public static boolean shouldServiceRun(boolean ruleKeepAliveEnabled, boolean mcpRunning) {
        return ruleKeepAliveEnabled || mcpRunning;
    }

    public static boolean shouldServiceRun(
        boolean ruleKeepAliveEnabled,
        boolean mcpRunning,
        boolean mcpRelayEnabled
    ) {
        return ruleKeepAliveEnabled || mcpRunning || mcpRelayEnabled;
    }

    public static String buildNotificationTitle(boolean ruleKeepAliveEnabled, boolean mcpRunning) {
        if (mcpRunning && ruleKeepAliveEnabled) {
            return AcidLocale.tr("Veil 后台保活运行中");
        }
        if (mcpRunning) {
            return AcidLocale.tr("Veil MCP 服务运行中");
        }
        return AcidLocale.tr("Veil 登录态保活运行中");
    }

    public static String buildNotificationTitle(
        boolean ruleKeepAliveEnabled,
        boolean mcpRunning,
        boolean mcpRelayEnabled,
        boolean mcpRelayConnected
    ) {
        if (!mcpRelayEnabled) {
            return buildNotificationTitle(ruleKeepAliveEnabled, mcpRunning);
        }
        if (ruleKeepAliveEnabled) {
            return AcidLocale.tr("Veil 后台保活运行中");
        }
        if (mcpRunning && mcpRelayConnected) {
            return AcidLocale.tr("Veil MCP + 远程中继在线");
        }
        if (mcpRunning) {
            return AcidLocale.tr("Veil MCP 服务运行中");
        }
        return AcidLocale.tr("Veil 远程中继运行中");
    }

    public static String buildNotificationText(
        boolean ruleKeepAliveEnabled,
        int activeRuleCount,
        boolean mcpRunning,
        int mcpPort
    ) {
        return buildNotificationText(ruleKeepAliveEnabled, activeRuleCount, mcpRunning, mcpPort, null);
    }

    public static String buildNotificationText(
        boolean ruleKeepAliveEnabled,
        int activeRuleCount,
        boolean mcpRunning,
        int mcpPort,
        String mcpHost
    ) {
        int resolvedPort = mcpPort > 0 ? mcpPort : HttpControlServer.DEFAULT_PORT;
        int safeCount = Math.max(0, activeRuleCount);
        if (mcpRunning && ruleKeepAliveEnabled) {
            return AcidLocale.tr("MCP :" + resolvedPort + " 运行中 · " + safeCount + " 条保活规则活跃");
        }
        if (mcpRunning) {
            return AcidLocale.tr("本地端口 " + resolvedPort + " · 后台多容器保活中");
        }
        return safeCount > 0
            ? (AcidLocale.tr("正在守护 ") + safeCount + AcidLocale.tr(" 条站点心跳规则"))
            : AcidLocale.tr("低功耗后台保活已就绪，点击返回浏览器");
    }

    public static String buildNotificationText(
        boolean ruleKeepAliveEnabled,
        int activeRuleCount,
        boolean mcpRunning,
        int mcpPort,
        String mcpHost,
        boolean mcpRelayEnabled,
        boolean mcpRelayConnected
    ) {
        if (!mcpRelayEnabled) {
            return buildNotificationText(ruleKeepAliveEnabled, activeRuleCount, mcpRunning, mcpPort, mcpHost);
        }
        int resolvedPort = mcpPort > 0 ? mcpPort : HttpControlServer.DEFAULT_PORT;
        int safeCount = Math.max(0, activeRuleCount);
        if (mcpRunning && mcpRelayConnected) {
            if (ruleKeepAliveEnabled) {
                return AcidLocale.tr("MCP + 远程中继在线 · 端口 " + resolvedPort + " · " + safeCount + " 条保活规则");
            }
            return AcidLocale.tr("MCP + 远程中继在线 · 端口 " + resolvedPort);
        }
        if (mcpRunning) {
            if (ruleKeepAliveEnabled) {
                return AcidLocale.tr("MCP :" + resolvedPort + " 在线 · 远程中继重连中 · " + safeCount + " 条规则");
            }
            return AcidLocale.tr("MCP 在线 · 远程中继重连中");
        }
        return AcidLocale.tr(mcpRelayConnected ? "远程中继在线 · 等待本地 MCP" : "远程中继重连中 · 点击返回浏览器");
    }

    public static void setMcpStopHandler(Runnable handler) {
        synchronized (STATE_LOCK) {
            sMcpStopHandlerRef = new WeakReference<Runnable>(handler);
        }
    }

    public static void resetStateForTests() {
        synchronized (STATE_LOCK) {
            sRuleKeepAliveEnabled = false;
            sActiveRuleCount = 0;
            sMcpRunning = false;
            sMcpPort = HttpControlServer.DEFAULT_PORT;
            sMcpHost = "127.0.0.1";
            sMcpRelayEnabled = false;
            sMcpRelayConnected = false;
            sMcpStopHandlerRef = new WeakReference<Runnable>(null);
        }
        sRunning = false;
    }

    public static void syncServiceState(Context context, boolean enabled, int activeRuleCount) {
        synchronized (STATE_LOCK) {
            sRuleKeepAliveEnabled = enabled;
            sActiveRuleCount = Math.max(0, activeRuleCount);
        }
        applyCombinedServiceState(context);
    }

    public static void syncMcpState(Context context, boolean running, int port) {
        syncMcpState(context, running, port, null);
    }

    public static void syncMcpState(Context context, boolean running, int port, String host) {
        synchronized (STATE_LOCK) {
            sMcpRunning = running;
            if (port > 0) {
                sMcpPort = port;
            }
            if (host != null && !host.trim().isEmpty()) {
                sMcpHost = host.trim();
            }
        }
        applyCombinedServiceState(context);
    }

    public static void syncMcpRelayState(Context context, boolean enabled, boolean connected) {
        synchronized (STATE_LOCK) {
            sMcpRelayEnabled = enabled;
            sMcpRelayConnected = enabled && connected;
        }
        applyCombinedServiceState(context);
    }

    private static void applyCombinedServiceState(Context context) {
        if (context == null) return;
        final boolean ruleEnabled;
        final int ruleCount;
        final boolean mcpRunning;
        final int mcpPort;
        final String mcpHost;
        final boolean relayEnabled;
        final boolean relayConnected;
        synchronized (STATE_LOCK) {
            ruleEnabled = sRuleKeepAliveEnabled;
            ruleCount = sActiveRuleCount;
            mcpRunning = sMcpRunning;
            mcpPort = sMcpPort;
            mcpHost = sMcpHost;
            relayEnabled = sMcpRelayEnabled;
            relayConnected = sMcpRelayConnected;
        }
        Context app;
        try {
            app = context.getApplicationContext();
            if (app == null) app = context;
        } catch (Throwable t) {
            app = context;
        }

        if (shouldServiceRun(ruleEnabled, mcpRunning, relayEnabled)) {
            try {
                Intent intent = new Intent(app, VeilKeepAliveService.class);
                intent.setAction(ACTION_START);
                intent.putExtra(EXTRA_RULE_ENABLED, ruleEnabled);
                intent.putExtra(EXTRA_RULE_COUNT, ruleCount);
                intent.putExtra(EXTRA_MCP_RUNNING, mcpRunning);
                intent.putExtra(EXTRA_MCP_PORT, mcpPort);
                intent.putExtra(EXTRA_MCP_HOST, mcpHost);
                intent.putExtra(EXTRA_MCP_RELAY_ENABLED, relayEnabled);
                intent.putExtra(EXTRA_MCP_RELAY_CONNECTED, relayConnected);
                if (Build.VERSION.SDK_INT >= 26) {
                    app.startForegroundService(intent);
                } else {
                    app.startService(intent);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed to start/update VeilKeepAliveService", t);
            }
        } else {
            try {
                app.stopService(new Intent(app, VeilKeepAliveService.class));
            } catch (Throwable t) {
                Log.w(TAG, "Failed to stop VeilKeepAliveService", t);
            }
        }
    }

    public static void stopServiceNow(Context context) {
        synchronized (STATE_LOCK) {
            sRuleKeepAliveEnabled = false;
            sActiveRuleCount = 0;
            sMcpRunning = false;
            sMcpRelayEnabled = false;
            sMcpRelayConnected = false;
        }
        if (context == null) return;
        Context app;
        try {
            app = context.getApplicationContext();
            if (app == null) app = context;
        } catch (Throwable t) {
            app = context;
        }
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

        if (ACTION_STOP_MCP.equals(action)) {
            final boolean ruleEnabled;
            final int ruleCount;
            final int mcpPort;
            final String mcpHost;
            final Runnable handler;
            synchronized (STATE_LOCK) {
                sMcpRunning = false;
                sMcpRelayEnabled = false;
                sMcpRelayConnected = false;
                ruleEnabled = sRuleKeepAliveEnabled;
                ruleCount = sActiveRuleCount;
                mcpPort = sMcpPort;
                mcpHost = sMcpHost;
                handler = sMcpStopHandlerRef.get();
            }
            dispatchMcpStopRequested(handler);
            if (shouldServiceRun(ruleEnabled, false, false)) {
                enterForegroundSafely(ruleEnabled, ruleCount, false, mcpPort, mcpHost, false, false);
                return START_STICKY;
            }
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }

        final boolean ruleEnabled;
        final int ruleCount;
        final boolean mcpRunning;
        final int mcpPort;
        final String mcpHost;
        final boolean relayEnabled;
        final boolean relayConnected;
        synchronized (STATE_LOCK) {
            if (intent != null && intent.hasExtra(EXTRA_RULE_ENABLED)) {
                sRuleKeepAliveEnabled = intent.getBooleanExtra(EXTRA_RULE_ENABLED, sRuleKeepAliveEnabled);
            }
            if (intent != null && intent.hasExtra(EXTRA_RULE_COUNT)) {
                sActiveRuleCount = Math.max(0, intent.getIntExtra(EXTRA_RULE_COUNT, sActiveRuleCount));
            }
            if (intent != null && intent.hasExtra(EXTRA_MCP_RUNNING)) {
                sMcpRunning = intent.getBooleanExtra(EXTRA_MCP_RUNNING, sMcpRunning);
            }
            if (intent != null && intent.hasExtra(EXTRA_MCP_PORT)) {
                int p = intent.getIntExtra(EXTRA_MCP_PORT, sMcpPort);
                if (p > 0) sMcpPort = p;
            }
            if (intent != null && intent.hasExtra(EXTRA_MCP_HOST)) {
                String h = intent.getStringExtra(EXTRA_MCP_HOST);
                if (h != null && !h.trim().isEmpty()) sMcpHost = h.trim();
            }
            if (intent != null && intent.hasExtra(EXTRA_MCP_RELAY_ENABLED)) {
                sMcpRelayEnabled = intent.getBooleanExtra(EXTRA_MCP_RELAY_ENABLED, sMcpRelayEnabled);
            }
            if (intent != null && intent.hasExtra(EXTRA_MCP_RELAY_CONNECTED)) {
                sMcpRelayConnected = intent.getBooleanExtra(EXTRA_MCP_RELAY_CONNECTED, sMcpRelayConnected);
            }
            ruleEnabled = sRuleKeepAliveEnabled;
            ruleCount = sActiveRuleCount;
            mcpRunning = sMcpRunning;
            mcpPort = sMcpPort;
            mcpHost = sMcpHost;
            relayEnabled = sMcpRelayEnabled;
            relayConnected = sMcpRelayConnected;
        }

        boolean shouldRun = shouldServiceRun(ruleEnabled, mcpRunning, relayEnabled);
        if (!shouldRun && intent == null) {
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }

        enterForegroundSafely(ruleEnabled, ruleCount, mcpRunning, mcpPort, mcpHost, relayEnabled, relayConnected);
        if (!shouldRun) {
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    private void dispatchMcpStopRequested(final Runnable handler) {
        if (handler != null) {
            try {
                Looper mainLooper = Looper.getMainLooper();
                if (mainLooper != null) {
                    new Handler(mainLooper).post(handler);
                } else {
                    handler.run();
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed invoking MCP stop handler", t);
            }
        }
        try {
            Intent bcast = new Intent(ACTION_BROADCAST_STOP_MCP);
            bcast.setPackage(getPackageName());
            sendBroadcast(bcast);
        } catch (Throwable t) {
            Log.w(TAG, "Failed broadcasting MCP stop request", t);
        }
    }

    private void enterForegroundSafely(
        boolean ruleEnabled,
        int ruleCount,
        boolean mcpRunning,
        int mcpPort,
        String mcpHost,
        boolean relayEnabled,
        boolean relayConnected
    ) {
        try {
            Notification notification = buildNotification(
                ruleEnabled, ruleCount, mcpRunning, mcpPort, mcpHost, relayEnabled, relayConnected
            );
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

    private Notification buildNotification(
        boolean ruleEnabled,
        int ruleCount,
        boolean mcpRunning,
        int mcpPort,
        String mcpHost,
        boolean relayEnabled,
        boolean relayConnected
    ) {
        ensureNotificationChannel();

        Intent launch = new Intent(this, BrowserActivity.class);
        launch.setAction(Intent.ACTION_MAIN);
        launch.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0, launch, piFlags);

        String title = buildNotificationTitle(ruleEnabled, mcpRunning, relayEnabled, relayConnected);
        String body = buildNotificationText(
            ruleEnabled, ruleCount, mcpRunning, mcpPort, mcpHost, relayEnabled, relayConnected
        );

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

        if (mcpRunning || relayEnabled) {
            Intent stopMcpIntent = new Intent(this, VeilKeepAliveService.class);
            stopMcpIntent.setAction(ACTION_STOP_MCP);
            PendingIntent stopMcpPi = PendingIntent.getService(this, 1, stopMcpIntent, piFlags);
            String stopLabel = AcidLocale.tr("停止 MCP");
            if (Build.VERSION.SDK_INT >= 23) {
                Notification.Action stopAction = new Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                    stopLabel,
                    stopMcpPi
                ).build();
                builder.addAction(stopAction);
            } else {
                builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, stopLabel, stopMcpPi);
            }
        }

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
                    AcidLocale.tr("后台保活与 MCP 服务"),
                    NotificationManager.IMPORTANCE_LOW
                );
                ch.setDescription(AcidLocale.tr("用于 MCP 本地网关及锁屏/后台多容器保活心跳"));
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
