package com.fengkaobanli.scrcpycam.stream

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.fengkaobanli.scrcpycam.MainActivity
import com.fengkaobanli.scrcpycam.R
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground service hosting:
 * 1. [RemoteCamServer] listening on `0.0.0.0:<port>` (default 19527) for iOS SCAM v1 video.
 * 2. [LoopbackRelayServer] on `127.0.0.1:19528` feeding live frames & bypass state to LSPosed hooks.
 */
class RemoteCamForegroundService : Service() {

    companion object {
        private const val TAG = "ScrcpyCam-Service"
        private const val CHANNEL_ID = "scrcpy_cam_receiver_channel"
        private const val NOTIFICATION_ID = 19527

        const val ACTION_START = "com.fengkaobanli.scrcpycam.action.START"
        const val ACTION_STOP = "com.fengkaobanli.scrcpycam.action.STOP"
        const val ACTION_RESTART = "com.fengkaobanli.scrcpycam.action.RESTART"

        fun start(context: Context) {
            val intent = Intent(context, RemoteCamForegroundService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun restart(context: Context) {
            val intent = Intent(context, RemoteCamForegroundService::class.java).apply {
                action = ACTION_RESTART
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, RemoteCamForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private var remoteCamServer: RemoteCamServer? = null
    private var loopbackRelayServer: LoopbackRelayServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var scheduler: ScheduledExecutorService? = null
    private var previewExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "RemoteCam-Preview").apply { isDaemon = true }
    }
    private val previewBusy = AtomicBoolean(false)
    private var lastPreviewRenderedSeq = -1L
    private var lastPreviewRenderMs = 0L
    private var currentPort = ScamProtocol.DEFAULT_PORT

    private val frameListener: () -> Unit = {
        maybeSchedulePreviewUpdate()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        acquireWakeLock()
        ServiceStateBus.loadConfig(this)
        ServiceStateBus.frameStore.addListener(frameListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopServers()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_RESTART -> {
                stopServers()
                startServers()
            }

            else -> {
                if (remoteCamServer?.isRunning != true) {
                    startServers()
                }
            }
        }
        return START_STICKY
    }

    private fun startServers() {
        val cfg = ServiceStateBus.loadConfig(this)
        currentPort = cfg.listenPort

        startForegroundWithNotification(buildNotification(ServiceStateBus.frameStore.snapshot(true, currentPort)))

        try {
            val relay = LoopbackRelayServer(
                frameStore = ServiceStateBus.frameStore,
                port = LoopbackRelayProtocol.DEFAULT_RELAY_PORT,
            )
            relay.start()
            loopbackRelayServer = relay
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start LoopbackRelayServer: ${t.message}")
        }

        try {
            val server = RemoteCamServer(
                frameStore = ServiceStateBus.frameStore,
                listenPort = currentPort,
                onStatusChanged = { refreshStatusAndNotification() },
            )
            server.start()
            remoteCamServer = server
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start RemoteCamServer on port $currentPort: ${t.message}")
        }

        scheduler?.shutdownNow()
        scheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "RemoteCam-StatusTick").apply { isDaemon = true }
        }.also { exec ->
            exec.scheduleWithFixedDelay(
                { refreshStatusAndNotification() },
                500L,
                1000L,
                TimeUnit.MILLISECONDS,
            )
        }
        refreshStatusAndNotification()
    }

    private fun stopServers() {
        scheduler?.shutdownNow()
        scheduler = null
        remoteCamServer?.stop()
        remoteCamServer = null
        loopbackRelayServer?.stop()
        loopbackRelayServer = null
        ServiceStateBus.publishPreview(null)
        ServiceStateBus.publishStatus(
            ServiceStateBus.frameStore.snapshot(serviceRunning = false, listenPort = currentPort)
        )
    }

    override fun onDestroy() {
        ServiceStateBus.frameStore.removeListener(frameListener)
        stopServers()
        previewExecutor.shutdownNow()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun refreshStatusAndNotification() {
        val running = remoteCamServer?.isRunning == true
        val snap = ServiceStateBus.frameStore.snapshot(running, currentPort)
        ServiceStateBus.publishStatus(snap)
        if (!snap.streamActive) {
            ServiceStateBus.publishPreview(null)
        }
        if (running) {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIFICATION_ID, buildNotification(snap))
        }
    }

    private fun maybeSchedulePreviewUpdate() {
        if (!ServiceStateBus.previewVisible) return
        val frame = ServiceStateBus.frameStore.getLatestFrame() ?: return
        if (frame.seq == lastPreviewRenderedSeq) return
        val now = SystemClock.uptimeMillis()
        if (now - lastPreviewRenderMs < 40L) return // Cap UI preview at ~25 fps
        if (!previewBusy.compareAndSet(false, true)) return

        lastPreviewRenderedSeq = frame.seq
        lastPreviewRenderMs = now
        val cfg = ServiceStateBus.frameStore.getConfig()

        previewExecutor.execute {
            try {
                val bmp = decodePreviewBitmap(frame, cfg)
                if (bmp != null && ServiceStateBus.previewVisible) {
                    ServiceStateBus.publishPreview(bmp)
                }
            } catch (_: Throwable) {
            } finally {
                previewBusy.set(false)
            }
        }
    }

    private fun decodePreviewBitmap(frame: RemoteFrame, cfg: VirtualCamConfig): Bitmap? {
        val rotDegrees = cfg.resolveRotationQuarters(frame.senderRotationQuarters) * 90
        val mirror = cfg.resolveMirror(frame.senderMirror)

        val rawBmp: Bitmap? = when {
            frame.jpegBytes != null -> {
                BitmapFactory.decodeByteArray(frame.jpegBytes, 0, frame.jpegBytes.size)
            }
            frame.yuv420 != null -> {
                val argb = YuvConverter.yuv420PlanarToArgb(frame.yuv420)
                Bitmap.createBitmap(argb, frame.yuv420.width, frame.yuv420.height, Bitmap.Config.ARGB_8888)
            }
            else -> null
        }
        if (rawBmp == null) return null
        if (rotDegrees == 0 && !mirror) return rawBmp

        val matrix = Matrix().apply {
            if (rotDegrees != 0) postRotate(rotDegrees.toFloat())
            if (mirror) postScale(-1f, 1f)
        }
        val transformed = Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, matrix, true)
        if (transformed !== rawBmp) {
            rawBmp.recycle()
        }
        return transformed
    }

    private fun startForegroundWithNotification(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(snap: StreamStatusSnapshot): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, RemoteCamForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val ips = NetworkUtils.listLocalIpv4Endpoints()
            .take(2)
            .joinToString(" | ") { "${it.ipAddress}:$currentPort" }
            .ifEmpty { "0.0.0.0:$currentPort" }

        val codecLabel = when (snap.codecName) {
            "CONNECTED" -> getString(R.string.codec_connected)
            "NONE" -> getString(R.string.codec_none)
            else -> snap.codecName
        }

        val title = if (snap.streamActive) {
            getString(
                R.string.notif_title_streaming,
                codecLabel,
                snap.fps,
                snap.width,
                snap.height,
            )
        } else {
            getString(R.string.notif_title_ready, ips)
        }
        val text = when {
            snap.streamActive -> getString(
                R.string.notif_text_streaming,
                snap.clientAddress ?: "iPhone",
                ips,
            )
            snap.clientConnected && !snap.config.enabled -> getString(
                R.string.notif_text_bypassed,
                snap.clientAddress ?: "iPhone",
            )
            else -> getString(R.string.notif_text_waiting)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_videocam)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.notif_action_stop), stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.notif_channel_desc)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScrcpyCam::ReceiverLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
    }
}
