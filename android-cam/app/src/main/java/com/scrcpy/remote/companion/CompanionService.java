package com.scrcpy.remote.companion;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import com.fengkaobanli.scrcpycam.MainActivity;
import com.fengkaobanli.scrcpycam.R;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Unified Android Companion Service hosted inside Scrcpy Cam (`com.fengkaobanli.scrcpycam`),
 * listening on `localabstract:scrcpy_companion` with exact protocol v3 compatibility.
 *
 * Zero Wi-Fi port exposure, zero `adb reverse` needed: iOS/iPadOS connects directly over
 * ADB (`localabstract:scrcpy_companion`) to query authentic home-screen themed icons,
 * cloned/multi-user apps, custom clone labels, real-time telemetry, notifications,
 * media controls, and volume controls.
 */
public final class CompanionService extends Service {

    private static final String TAG = "ScrcpyCompanion-Service";

    public static final String SOCKET_NAME = "scrcpy_companion";
    public static final int PROTOCOL_VERSION = 3;
    public static final String CHANNEL_ID = "scrcpy_companion_channel";
    public static final int NOTIFICATION_ID = 41021;

    public static final String ACTION_START = "com.fengkaobanli.scrcpycam.action.COMPANION_START";
    public static final String ACTION_STOP = "com.fengkaobanli.scrcpycam.action.COMPANION_STOP";

    private static final long SUBSCRIBE_TICK_MS = 2500L;
    private static final long EVENT_COALESCE_MS = 40L;

    public interface RunningStateListener {
        void onCompanionRunningChanged(boolean running);
    }

    private static final AtomicBoolean GLOBAL_RUNNING = new AtomicBoolean(false);
    private static final CopyOnWriteArraySet<RunningStateListener> RUNNING_LISTENERS =
            new CopyOnWriteArraySet<>();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final CopyOnWriteArraySet<Runnable> telemetryWakeups = new CopyOnWriteArraySet<>();
    private LocalServerSocket serverSocket;
    private Thread acceptThread;
    private ExecutorService clientPool;

    public static boolean isRunning() {
        return GLOBAL_RUNNING.get();
    }

    public static void addRunningStateListener(RunningStateListener listener) {
        if (listener != null) {
            RUNNING_LISTENERS.add(listener);
        }
    }

    public static void removeRunningStateListener(RunningStateListener listener) {
        if (listener != null) {
            RUNNING_LISTENERS.remove(listener);
        }
    }

    private static void publishRunningState(boolean active) {
        boolean changed = GLOBAL_RUNNING.getAndSet(active) != active;
        if (!changed) return;
        for (RunningStateListener listener : RUNNING_LISTENERS) {
            try {
                listener.onCompanionRunningChanged(active);
            } catch (Throwable ignored) {}
        }
    }

    public static void start(Context context) {
        if (context == null) return;
        Intent intent = new Intent(context, CompanionService.class);
        intent.setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    public static void stop(Context context) {
        if (context == null) return;
        Intent intent = new Intent(context, CompanionService.class);
        intent.setAction(ACTION_STOP);
        context.startService(intent);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        startForegroundSilent();
        startSocketServer();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSocketServer();
            try {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } catch (Throwable ignored) {}
            stopSelf();
            return START_NOT_STICKY;
        }
        startForegroundSilent();
        startSocketServer();
        return START_STICKY;
    }

    /**
     * Android 15+ (targetSdk 35) `dataSync` foreground service timeout callback.
     * Gracefully closes `localabstract:scrcpy_companion`, wakes up any active SUBSCRIBE clients,
     * removes the foreground notification, and calls `stopSelf(startId)` to prevent
     * `RemoteServiceException` when the 6-hour system quota expires.
     */
    @Override
    public void onTimeout(int startId, int fgsType) {
        Log.w(TAG, "Android 15+ dataSync 前台服务超时 onTimeout(startId=" + startId + ", fgsType=" + fgsType + ")：优雅停止伴生服务");
        stopSocketServer();
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Throwable ignored) {}
        stopSelf(startId);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        stopSocketServer();
        super.onDestroy();
    }

    private void startForegroundSilent() {
        try {
            Notification.Builder builder;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm != null) {
                    NotificationChannel ch = new NotificationChannel(
                            CHANNEL_ID,
                            getString(R.string.companion_notif_channel_name),
                            NotificationManager.IMPORTANCE_MIN
                    );
                    ch.setDescription(getString(R.string.companion_notif_channel_desc));
                    ch.setShowBadge(false);
                    nm.createNotificationChannel(ch);
                }
                builder = new Notification.Builder(this, CHANNEL_ID);
            } else {
                builder = new Notification.Builder(this);
            }

            PendingIntent openIntent = PendingIntent.getActivity(
                    this,
                    41021,
                    new Intent(this, MainActivity.class),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );
            PendingIntent stopIntent = PendingIntent.getService(
                    this,
                    41022,
                    new Intent(this, CompanionService.class).setAction(ACTION_STOP),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );

            Notification notif = builder
                    .setContentTitle(getString(R.string.companion_notif_title))
                    .setContentText(getString(R.string.companion_notif_text))
                    .setSmallIcon(R.drawable.ic_m3_devices)
                    .setContentIntent(openIntent)
                    .addAction(new Notification.Action.Builder(
                            null,
                            getString(R.string.notif_action_stop),
                            stopIntent
                    ).build())
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .build();

            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIFICATION_ID, notif);
            }
        } catch (Throwable t) {
            Log.w(TAG, "启动伴生前台通知失败: " + t.getMessage());
        }
    }

    private synchronized void startSocketServer() {
        if (running.get() && serverSocket != null) return;
        try {
            serverSocket = new LocalServerSocket(SOCKET_NAME);
            running.set(true);
            clientPool = Executors.newCachedThreadPool();
            acceptThread = new Thread(this::acceptLoop, "scrcpy-companion-accept");
            acceptThread.start();
            publishRunningState(true);
            Log.i(TAG, "伴生服务已开始监听 localabstract:" + SOCKET_NAME + " (protocol v" + PROTOCOL_VERSION + ")");
        } catch (Throwable t) {
            running.set(false);
            publishRunningState(false);
            Log.w(TAG, "无法绑定 localabstract:" + SOCKET_NAME + ": " + t.getMessage());
        }
    }

    private synchronized void stopSocketServer() {
        running.set(false);
        publishRunningState(false);
        notifyTelemetrySubscribers();
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
        } catch (Throwable ignored) {}
        serverSocket = null;
        if (acceptThread != null) {
            acceptThread.interrupt();
            acceptThread = null;
        }
        if (clientPool != null) {
            clientPool.shutdownNow();
            clientPool = null;
        }
    }

    private void acceptLoop() {
        while (running.get()) {
            try {
                LocalServerSocket ss = serverSocket;
                if (ss == null) break;
                LocalSocket client = ss.accept();
                ExecutorService pool = clientPool;
                if (client != null && pool != null && !pool.isShutdown()) {
                    pool.execute(() -> handleClient(client));
                }
            } catch (Throwable t) {
                if (!running.get()) break;
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ignored) {
                    break;
                }
            }
        }
    }

    private void handleClient(LocalSocket socket) {
        try (LocalSocket s = socket;
             BufferedReader reader = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
             BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8))) {

            String requestLine = reader.readLine();
            if (requestLine == null) return;
            String trimmed = requestLine.trim();
            if (trimmed.isEmpty()) return;

            String[] tokens = trimmed.split("\\s+");
            String cmd = tokens[0].toUpperCase(Locale.ROOT);
            Map<String, String> opts = parseOpts(tokens, 1);

            Set<String> extraClones = parseExtraClones(opts.get("extra_clones"));

            if ("PING".equals(cmd)) {
                writer.write(buildPongLine(Build.BRAND, Build.VERSION.SDK_INT));
                writer.flush();
            } else if ("LIST".equals(cmd)) {
                CompanionAppScanner.ScanSnapshot snap = CompanionAppScanner.scanAll(this, extraClones);
                writeListResponse(writer, snap);
            } else if ("ICONS".equals(cmd)) {
                CompanionAppScanner.ScanSnapshot snap = CompanionAppScanner.scanAll(this, extraClones);
                writeIconsResponse(writer, snap, opts);
            } else if ("SUBSCRIBE".equals(cmd)) {
                handleSubscribe(reader, writer);
            } else if ("CMD".equals(cmd)) {
                String jsonPayload = extractCmdJsonPayload(trimmed);
                handleCmd(writer, jsonPayload);
            } else if ("STOP".equals(cmd)) {
                writer.write("BYE\n");
                writer.flush();
                stopSocketServer();
                try {
                    stopForeground(STOP_FOREGROUND_REMOVE);
                } catch (Throwable ignored) {}
                stopSelf();
            } else {
                writer.write("HELPER_ERR\tUnknown command: " + cmd + "\n");
                writer.flush();
            }
        } catch (Throwable ignored) {}
    }

    private void handleSubscribe(BufferedReader reader, BufferedWriter writer) throws Exception {
        final AtomicBoolean alive = new AtomicBoolean(true);
        final AtomicBoolean notifOrMediaDirty = new AtomicBoolean(false);
        final AtomicBoolean telemetryDirty = new AtomicBoolean(false);
        final Object signalLock = new Object();

        Runnable onNotifOrMediaChanged = () -> {
            notifOrMediaDirty.set(true);
            synchronized (signalLock) {
                signalLock.notifyAll();
            }
        };
        Runnable onTelemetryChanged = () -> {
            telemetryDirty.set(true);
            synchronized (signalLock) {
                signalLock.notifyAll();
            }
        };

        // Watch client socket EOF in background so disconnect wakes the push loop immediately
        ExecutorService pool = clientPool;
        if (pool != null && !pool.isShutdown()) {
            try {
                pool.execute(() -> {
                    try {
                        while (running.get() && alive.get()) {
                            int ch = reader.read();
                            if (ch == -1) break;
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        alive.set(false);
                        synchronized (signalLock) {
                            signalLock.notifyAll();
                        }
                    }
                });
            } catch (Throwable ignored) {}
        }

        CompanionNotificationListener.addChangeListener(onNotifOrMediaChanged);
        telemetryWakeups.add(onTelemetryChanged);
        try {
            // Initial full snapshot: permissions, telemetry, notifications, media
            writeJsonLine(writer, CompanionTelemetryCollector.buildPermissionsJson(this));
            writeJsonLine(writer, CompanionTelemetryCollector.buildTelemetryJson(this));
            writeJsonLine(writer, CompanionTelemetryCollector.buildNotificationsJson(this));
            writeJsonLine(writer, CompanionTelemetryCollector.buildMediaJson(this));

            long lastPeriodicMs = SystemClock.elapsedRealtime();

            while (running.get() && alive.get()) {
                long now = SystemClock.elapsedRealtime();
                long waitMs = SUBSCRIBE_TICK_MS - (now - lastPeriodicMs);

                if (!notifOrMediaDirty.get() && !telemetryDirty.get() && waitMs > 0L) {
                    synchronized (signalLock) {
                        if (running.get() && alive.get() && !notifOrMediaDirty.get() && !telemetryDirty.get()) {
                            try {
                                signalLock.wait(waitMs);
                            } catch (InterruptedException ignored) {
                                break;
                            }
                        }
                    }
                }

                if (!running.get() || !alive.get()) {
                    break;
                }

                boolean pushedMediaThisCycle = false;
                boolean pushedTelemetryThisCycle = false;

                if (notifOrMediaDirty.getAndSet(false)) {
                    // Brief coalescing window for bursty notification/media callbacks
                    try {
                        Thread.sleep(EVENT_COALESCE_MS);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                    notifOrMediaDirty.set(false);
                    if (!running.get() || !alive.get()) break;

                    writeJsonLine(writer, CompanionTelemetryCollector.buildNotificationsJson(this));
                    writeJsonLine(writer, CompanionTelemetryCollector.buildMediaJson(this));
                    pushedMediaThisCycle = true;
                }

                if (telemetryDirty.getAndSet(false)) {
                    if (!running.get() || !alive.get()) break;
                    writeJsonLine(writer, CompanionTelemetryCollector.buildTelemetryJson(this));
                    pushedTelemetryThisCycle = true;
                }

                now = SystemClock.elapsedRealtime();
                if (now - lastPeriodicMs >= SUBSCRIBE_TICK_MS) {
                    lastPeriodicMs = now;
                    if (!pushedTelemetryThisCycle) {
                        writeJsonLine(writer, CompanionTelemetryCollector.buildTelemetryJson(this));
                    }
                    if (!pushedMediaThisCycle) {
                        writeJsonLine(writer, CompanionTelemetryCollector.buildMediaJson(this));
                    }
                    writeJsonLine(writer, CompanionTelemetryCollector.buildPermissionsJson(this));
                }
            }
        } finally {
            alive.set(false);
            CompanionNotificationListener.removeChangeListener(onNotifOrMediaChanged);
            telemetryWakeups.remove(onTelemetryChanged);
        }
    }

    private void handleCmd(BufferedWriter writer, String jsonPayload) throws Exception {
        if (jsonPayload == null || jsonPayload.isEmpty()) {
            writeCmdError(writer, "Empty CMD JSON payload");
            return;
        }
        try {
            JSONObject req = new JSONObject(jsonPayload);
            String action = req.optString("action", "").trim();
            if (action.isEmpty()) {
                writeCmdError(writer, "Missing action");
                return;
            }

            if ("media_play_pause".equals(action)) {
                boolean ok = CompanionNotificationListener.dispatchMediaAction(this, "play_pause");
                if (ok) {
                    writeCmdOk(writer, action);
                } else {
                    writeCmdError(writer, "Failed to dispatch media_play_pause");
                }
            } else if ("media_play".equals(action)) {
                boolean ok = CompanionNotificationListener.dispatchMediaAction(this, "play");
                if (ok) {
                    writeCmdOk(writer, action);
                } else {
                    writeCmdError(writer, "Failed to dispatch media_play");
                }
            } else if ("media_pause".equals(action)) {
                boolean ok = CompanionNotificationListener.dispatchMediaAction(this, "pause");
                if (ok) {
                    writeCmdOk(writer, action);
                } else {
                    writeCmdError(writer, "Failed to dispatch media_pause");
                }
            } else if ("media_next".equals(action)) {
                boolean ok = CompanionNotificationListener.dispatchMediaAction(this, "next");
                if (ok) {
                    writeCmdOk(writer, action);
                } else {
                    writeCmdError(writer, "Failed to dispatch media_next");
                }
            } else if ("media_prev".equals(action)) {
                boolean ok = CompanionNotificationListener.dispatchMediaAction(this, "previous");
                if (ok) {
                    writeCmdOk(writer, action);
                } else {
                    writeCmdError(writer, "Failed to dispatch media_prev");
                }
            } else if ("set_volume".equals(action)) {
                String stream = req.optString("stream", "").trim();
                if (stream.isEmpty() || !req.has("value")) {
                    writeCmdError(writer, "Missing stream or value");
                    return;
                }
                int value = req.getInt("value");
                boolean ok = CompanionTelemetryCollector.setStreamVolume(this, stream, value);
                if (ok) {
                    notifyTelemetrySubscribers();
                    writeCmdOk(writer, action);
                } else {
                    writeCmdError(writer, "Failed to set volume for stream: " + stream);
                }
            } else if ("dismiss_notification".equals(action)) {
                String key = req.optString("key", "");
                if (key.isEmpty()) {
                    writeCmdError(writer, "Missing notification key");
                    return;
                }
                boolean ok = CompanionNotificationListener.dismissNotification(key);
                if (ok) {
                    writeCmdOk(writer, action);
                } else {
                    writeCmdError(writer, "Notification listener not active or dismiss failed");
                }
            } else if ("clear_all_notifications".equals(action)) {
                boolean ok = CompanionNotificationListener.dismissAllNotifications();
                if (ok) {
                    writeCmdOk(writer, action);
                } else {
                    writeCmdError(writer, "Notification listener not active or clear_all failed");
                }
            } else if ("open_notification_settings".equals(action)) {
                try {
                    Intent intent = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(intent);
                    writeCmdOk(writer, action);
                } catch (Throwable t) {
                    writeCmdError(writer, "Failed to open notification settings: " + t.getMessage());
                }
            } else {
                writeCmdError(writer, "Unknown action: " + action);
            }
        } catch (Throwable t) {
            writeCmdError(writer, "Invalid CMD JSON: " + t.getMessage());
        }
    }

    private void notifyTelemetrySubscribers() {
        for (Runnable r : telemetryWakeups) {
            try {
                r.run();
            } catch (Throwable ignored) {}
        }
    }

    private static void writeJsonLine(BufferedWriter writer, String json) throws Exception {
        writer.write(json);
        writer.write('\n');
        writer.flush();
    }

    private static void writeCmdOk(BufferedWriter writer, String action) throws Exception {
        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("action", action);
        writeJsonLine(writer, resp.toString());
    }

    private static void writeCmdError(BufferedWriter writer, String error) throws Exception {
        JSONObject resp = new JSONObject();
        resp.put("ok", false);
        resp.put("error", error != null ? error : "Unknown error");
        writeJsonLine(writer, resp.toString());
    }

    private void writeListResponse(BufferedWriter writer, CompanionAppScanner.ScanSnapshot snap) throws Exception {
        writer.write("HELPER_OK\t3\n");
        for (CompanionAppScanner.UserRecord u : snap.users) {
            writer.write("USER\t" + u.userId + "\t" + CompanionAppScanner.sanitizeSingleLine(u.name) + "\n");
        }
        for (CompanionAppScanner.IconPackMeta pack : snap.iconPacks) {
            writer.write("PACK\t" + pack.packageName + "\t"
                    + CompanionAppScanner.b64(pack.displayName) + "\t"
                    + (pack.isActive ? "1" : "0") + "\n");
        }
        for (CompanionAppScanner.AppRecord app : snap.apps) {
            writer.write("APP\t"
                    + app.userId + "\t"
                    + app.packageName + "\t"
                    + (app.isSystem ? "1" : "0") + "\t"
                    + CompanionAppScanner.sanitizeSingleLine(app.activityName) + "\t"
                    + CompanionAppScanner.b64(app.label) + "\t"
                    + CompanionAppScanner.b64(app.customAlias) + "\n");
        }
        writer.write("HELPER_END\n");
        writer.flush();
    }

    private void writeIconsResponse(
            BufferedWriter writer,
            CompanionAppScanner.ScanSnapshot snap,
            Map<String, String> opts
    ) throws Exception {
        String mode = opts.getOrDefault("mode", "auto");
        final int targetIconSize = parseIconSize(opts);

        // Always stream ALL launchable apps in priority order:
        // cloned apps -> third-party apps -> system apps, so toggling "Show System Apps"
        // never reveals missing icons while visible third-party/cloned apps still appear first!
        java.util.List<CompanionAppScanner.AppRecord> prioritized = new java.util.ArrayList<>(snap.apps);
        java.util.Collections.sort(prioritized, (a, b) -> {
            int rankA = (a.userId != 0) ? 0 : (!a.isSystem ? 1 : 2);
            int rankB = (b.userId != 0) ? 0 : (!b.isSystem ? 1 : 2);
            if (rankA != rankB) return Integer.compare(rankA, rankB);
            return a.label.compareToIgnoreCase(b.label);
        });

        CompanionIconEngine.RenderContext rc = CompanionIconEngine.prepare(this, snap, mode, targetIconSize);
        ExecutorService renderPool = Executors.newFixedThreadPool(4);
        final Object writeLock = new Object();
        try {
            String activePkg = rc.activePack != null ? rc.activePack.packageName : "";
            String activeLabel = rc.activePack != null ? rc.activePack.displayName : "";
            writer.write("HELPER_ICONS_BEGIN\t" + activePkg + "\t" + CompanionAppScanner.b64(activeLabel) + "\n");
            writer.flush();

            java.util.List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>(prioritized.size());
            for (final CompanionAppScanner.AppRecord app : prioritized) {
                futures.add(renderPool.submit(() -> {
                    try {
                        String b64Png = CompanionIconEngine.renderIconBase64Png(this, snap, rc, app, targetIconSize);
                        if (b64Png != null && !b64Png.isEmpty()) {
                            synchronized (writeLock) {
                                writer.write("ICON\t" + app.userId + "\t" + app.packageName + "\t" + b64Png + "\n");
                                writer.flush();
                            }
                        }
                    } catch (Throwable ignored) {}
                }));
            }
            for (java.util.concurrent.Future<?> f : futures) {
                try { f.get(); } catch (Throwable ignored) {}
            }
            synchronized (writeLock) {
                writer.write("HELPER_ICONS_END\n");
                writer.flush();
            }
        } finally {
            renderPool.shutdownNow();
            rc.recycle();
        }
    }

    public static String buildPongLine(String brand, int sdkInt) {
        return "PONG\t" + PROTOCOL_VERSION + "\t"
                + CompanionAppScanner.sanitizeSingleLine(brand) + "\t"
                + sdkInt + "\n";
    }

    public static String extractCmdJsonPayload(String trimmedRequestLine) {
        if (trimmedRequestLine == null) return "";
        int firstSpace = trimmedRequestLine.indexOf(' ');
        if (firstSpace > 0 && firstSpace + 1 < trimmedRequestLine.length()) {
            return trimmedRequestLine.substring(firstSpace + 1).trim();
        }
        return "";
    }

    public static int parseIconSize(Map<String, String> opts) {
        int iconSize = 112;
        if (opts == null || !opts.containsKey("size")) return iconSize;
        try {
            iconSize = Math.max(48, Math.min(192, Integer.parseInt(opts.get("size"))));
        } catch (Throwable ignored) {}
        return iconSize;
    }

    public static Map<String, String> parseOpts(String[] tokens, int start) {
        Map<String, String> map = new HashMap<>();
        if (tokens == null) return map;
        for (int i = Math.max(0, start); i < tokens.length; i++) {
            String token = tokens[i];
            if (token == null) continue;
            int eq = token.indexOf('=');
            if (eq > 0) {
                map.put(token.substring(0, eq), token.substring(eq + 1));
            }
        }
        return map;
    }

    public static Set<String> parseExtraClones(String raw) {
        Set<String> set = new HashSet<>();
        if (raw == null || raw.isEmpty()) return set;
        for (String item : Arrays.asList(raw.split(","))) {
            String clean = item.trim();
            if (CompanionAppScanner.isValidPkg(clean)) set.add(clean);
        }
        return set;
    }
}
