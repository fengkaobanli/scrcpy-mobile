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
import android.net.wifi.WifiManager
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
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Foreground service hosting:
 * 1. [RemoteCamServer] listening on `0.0.0.0:<port>` (default 19527) for iOS SCAM v1 video.
 * 2. In [VirtualCamEngine.SYSTEM_RECAM] mode: manages the Root-level ReCam cameraserver engine
 *    and bridges SCAM v1 H.264 Annex-B streams directly to `127.0.0.1:27183`.
 * 3. In [VirtualCamEngine.LSPOSED] mode: hosts [LoopbackRelayServer] on `127.0.0.1:19528`
 *    feeding live frames, bypass state, and lens filter mode to LSPosed hooks.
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
    private val lockSync = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockAcquiredAtUptimeMs: Long = 0L
    private var wifiLock: WifiManager.WifiLock? = null

    private val schedulerLock = Any()
    private var scheduler: ScheduledExecutorService? = null
    private var pendingTickFuture: ScheduledFuture<*>? = null
    private val statusTickInFlight = AtomicBoolean(false)
    private val immediateRefreshRequested = AtomicBoolean(false)

    private val engineExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "RemoteCam-RecamEngine").apply { isDaemon = true }
    }
    private val previewExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "RemoteCam-Preview").apply { isDaemon = true }
    }

    private val serviceRunning = AtomicBoolean(false)
    private val explicitStopRequested = AtomicBoolean(false)
    private val previewBusy = AtomicBoolean(false)
    private val recamStatusRef = AtomicReference(RecamRuntimeStatus())
    private var lastPreviewRenderedSeq = -1L
    private var lastPreviewRenderMs = 0L
    private var currentPort = ScamProtocol.DEFAULT_PORT
    private var activeEngine = VirtualCamEngine.SYSTEM_RECAM
    private var lastObservedEnabled: Boolean = true
    private var lastObservedLensFilter: LensFilterMode = LensFilterMode.ALL
    private var lastObservedRotation: Int = VirtualCamConfig.ROTATION_AUTO
    private var lastObservedMirror: Boolean = false
    private var lastObservedHapticSync: Boolean = true
    @Volatile
    private var lastNotificationSignature: String? = null

    private val frameListener: () -> Unit = {
        maybeHandleConfigChange()
        maybeSchedulePreviewUpdate()
    }

    private val uiForegroundListener: (Boolean) -> Unit = { foreground ->
        onUiForegroundChanged(foreground)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val cfg = ServiceStateBus.loadConfig(this)
        lastObservedEnabled = cfg.enabled
        lastObservedLensFilter = cfg.lensFilter
        lastObservedRotation = cfg.rotationOverrideDegrees
        lastObservedMirror = cfg.mirrorHorizontal
        lastObservedHapticSync = cfg.hapticSyncEnabled
        ServiceStateBus.frameStore.addListener(frameListener)
        ServiceStateBus.addUiForegroundListener(uiForegroundListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                explicitStopRequested.set(true)
                stopServers(stopRecamDaemon = true)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_RESTART -> {
                explicitStopRequested.set(false)
                stopServers(stopRecamDaemon = true)
                startServers(forceRestartRecam = true)
            }

            else -> {
                explicitStopRequested.set(false)
                if (!serviceRunning.get()) {
                    startServers(forceRestartRecam = false)
                }
            }
        }
        return START_STICKY
    }

    /**
     * Android 15+ (targetSdk 35) `dataSync` foreground service timeout callback.
     * Gracefully releases locks, removes the foreground notification, and calls [stopSelf]
     * so the system does not raise `RemoteServiceException` when the 6-hour quota expires.
     * In System ReCam mode, this is treated as a passive system stop and never kills the
     * detached `uid=0` `recam feed` daemon so ongoing camera streams stay uninterrupted.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        val modeDesc = if (activeEngine == VirtualCamEngine.SYSTEM_RECAM) {
            "系统级 ReCam 模式：优雅释放锁并退出 App 前台服务，保留独立 uid=0 recam 守护进程以确保推流不断"
        } else {
            "LSPosed 模式：优雅释放锁并停止本地接收与中继服务"
        }
        Log.w(
            TAG,
            "Android 15+ dataSync 前台服务触发系统超时 onTimeout(startId=$startId, fgsType=$fgsType)：$modeDesc",
        )
        explicitStopRequested.set(false)
        stopServers(stopRecamDaemon = false)
        releasePowerAndWifiLocks()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (t: Throwable) {
            Log.w(TAG, "onTimeout 停止前台通知异常: ${t.message}")
        }
        stopSelf(startId)
    }

    private fun startServers(forceRestartRecam: Boolean) {
        val cfg = ServiceStateBus.loadConfig(this)
        currentPort = cfg.listenPort
        activeEngine = cfg.engine
        lastObservedEnabled = cfg.enabled
        lastObservedLensFilter = cfg.lensFilter
        lastObservedRotation = cfg.rotationOverrideDegrees
        lastObservedMirror = cfg.mirrorHorizontal
        lastObservedHapticSync = cfg.hapticSyncEnabled
        serviceRunning.set(true)
        lastNotificationSignature = null

        val initialSnap = buildCurrentSnapshot()
        val (initialNotif, initialSig) = buildNotificationWithSignature(initialSnap)
        lastNotificationSignature = initialSig
        startForegroundWithNotification(initialNotif)
        updatePowerAndWifiLocks(initialSnap)

        if (activeEngine == VirtualCamEngine.SYSTEM_RECAM) {
            // Ensure no in-app sockets hold the port or trigger LSPosed hooks while ReCam owns the camera.
            remoteCamServer?.stop()
            remoteCamServer = null
            loopbackRelayServer?.stop()
            loopbackRelayServer = null

            val appCtx = applicationContext
            val port = currentPort
            val initialFilter = cfg.lensFilter
            val initialEnabled = cfg.enabled
            val initialRotation = cfg.rotationOverrideDegrees
            val initialMirror = cfg.mirrorHorizontal
            val initialHapticSync = cfg.hapticSyncEnabled
            engineExecutor.execute {
                val st = RecamEngineManager.startEngine(
                    context = appCtx,
                    listenPort = port,
                    initialFilter = initialFilter,
                    initialEnabled = initialEnabled,
                    initialRotationDegrees = initialRotation,
                    initialMirrorHorizontal = initialMirror,
                    initialHapticSyncEnabled = initialHapticSync,
                    forceRestart = forceRestartRecam,
                )
                recamStatusRef.set(st)
                refreshStatusAndNotification()
            }
        } else {
            // Ensure ReCam is stopped when user chooses LSPosed mode so both engines never conflict.
            engineExecutor.execute {
                RecamEngineManager.stopEngine()
                recamStatusRef.set(RecamEngineManager.queryStatus())
                refreshStatusAndNotification()
            }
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
                    recamBridge = null,
                    shouldDecodeH264Locally = { true },
                    onIdleTimeout = {},
                    onStatusChanged = {
                        refreshStatusAndNotification()
                        if (!ServiceStateBus.uiForeground && serviceRunning.get()) {
                            scheduleFollowUpTick()
                        }
                    },
                )
                server.start()
                remoteCamServer = server
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to start RemoteCamServer on port $currentPort: ${t.message}")
            }
        }

        synchronized(schedulerLock) {
            pendingTickFuture?.cancel(false)
            pendingTickFuture = null
            scheduler?.shutdownNow()
            scheduler = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "RemoteCam-StatusTick").apply { isDaemon = true }
            }
        }
        statusTickInFlight.set(false)
        immediateRefreshRequested.set(false)
        rescheduleStatusTick(delayMs = 500L)
        refreshStatusAndNotification()
    }

    private fun onUiForegroundChanged(foreground: Boolean) {
        if (!serviceRunning.get()) return
        if (foreground) {
            Log.d(TAG, "UI 回到前台：立即触发状态刷新并切回 ${ServicePowerPolicy.FOREGROUND_POLL_INTERVAL_MS}ms 轮询")
            rescheduleStatusTick(delayMs = 0L)
        } else {
            val nextDelay = ServicePowerPolicy.statusPollIntervalMs(
                uiForeground = false,
                snapshot = buildCurrentSnapshot(),
            )
            Log.d(TAG, "UI 退入后台：状态轮询降频至 ${nextDelay}ms")
            rescheduleStatusTick(delayMs = nextDelay)
        }
    }

    private fun scheduleFollowUpTick() {
        if (!serviceRunning.get()) return
        val delayMs = if (immediateRefreshRequested.getAndSet(false)) {
            0L
        } else {
            ServicePowerPolicy.statusPollIntervalMs(
                uiForeground = ServiceStateBus.uiForeground,
                snapshot = buildCurrentSnapshot(),
            )
        }
        rescheduleStatusTick(delayMs = delayMs)
    }

    private fun rescheduleStatusTick(delayMs: Long) {
        if (!serviceRunning.get()) return
        synchronized(schedulerLock) {
            val exec = scheduler ?: return
            if (exec.isShutdown) return
            pendingTickFuture?.cancel(false)
            pendingTickFuture = try {
                exec.schedule(
                    { executeStatusTick() },
                    delayMs.coerceAtLeast(0L),
                    TimeUnit.MILLISECONDS,
                )
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun executeStatusTick() {
        if (!serviceRunning.get()) return
        if (activeEngine == VirtualCamEngine.SYSTEM_RECAM) {
            if (!statusTickInFlight.compareAndSet(false, true)) {
                if (ServiceStateBus.uiForeground) {
                    immediateRefreshRequested.set(true)
                }
                return
            }
            try {
                engineExecutor.execute {
                    try {
                        if (!serviceRunning.get()) return@execute
                        val live = RecamEngineManager.queryStatus()
                        val prev = recamStatusRef.get()
                        recamStatusRef.set(
                            live.copy(
                                errorMessage = if (live.active && live.feederRunning) null else prev.errorMessage,
                            )
                        )
                        refreshStatusAndNotification()
                    } catch (t: Throwable) {
                        Log.w(TAG, "ReCam status tick failed: ${t.message}")
                    } finally {
                        statusTickInFlight.set(false)
                        scheduleFollowUpTick()
                    }
                }
            } catch (_: Throwable) {
                statusTickInFlight.set(false)
            }
        } else {
            refreshStatusAndNotification()
            scheduleFollowUpTick()
        }
    }

    private fun stopServers(stopRecamDaemon: Boolean) {
        serviceRunning.set(false)
        synchronized(schedulerLock) {
            pendingTickFuture?.cancel(false)
            pendingTickFuture = null
            scheduler?.shutdownNow()
            scheduler = null
        }
        statusTickInFlight.set(false)
        immediateRefreshRequested.set(false)

        remoteCamServer?.stop()
        remoteCamServer = null

        loopbackRelayServer?.stop()
        loopbackRelayServer = null

        releasePowerAndWifiLocks()

        if (stopRecamDaemon && activeEngine == VirtualCamEngine.SYSTEM_RECAM) {
            try {
                val future = engineExecutor.submit<RecamRuntimeStatus> {
                    RecamEngineManager.stopEngine()
                }
                recamStatusRef.set(future.get(6L, TimeUnit.SECONDS))
            } catch (t: Throwable) {
                Log.w(TAG, "Timed out or failed while stopping ReCam engine: ${t.message}")
            }
        }

        lastNotificationSignature = null
        ServiceStateBus.publishPreview(null)
        ServiceStateBus.publishStatus(buildCurrentSnapshot())
    }

    private fun maybeHandleConfigChange() {
        if (!serviceRunning.get()) return
        val cfg = ServiceStateBus.frameStore.getConfig()

        val prevEnabled = lastObservedEnabled
        val prevFilter = lastObservedLensFilter
        val prevRot = lastObservedRotation
        val prevMirror = lastObservedMirror
        val prevHapticSync = lastObservedHapticSync
        if (cfg.enabled == prevEnabled &&
            cfg.lensFilter == prevFilter &&
            cfg.rotationOverrideDegrees == prevRot &&
            cfg.mirrorHorizontal == prevMirror &&
            cfg.hapticSyncEnabled == prevHapticSync
        ) return

        lastObservedEnabled = cfg.enabled
        lastObservedLensFilter = cfg.lensFilter
        lastObservedRotation = cfg.rotationOverrideDegrees
        lastObservedMirror = cfg.mirrorHorizontal
        lastObservedHapticSync = cfg.hapticSyncEnabled

        if (activeEngine == VirtualCamEngine.SYSTEM_RECAM) {
            if (cfg.enabled != prevEnabled) {
                val newEnabled = cfg.enabled
                engineExecutor.execute {
                    RecamEngineManager.setSubstituteEnabled(newEnabled)
                    if (!newEnabled) {
                        RecamEngineManager.clearFramesImmediately()
                    }
                    recamStatusRef.set(RecamEngineManager.queryStatus())
                    refreshStatusAndNotification()
                }
            }
            if (cfg.lensFilter != prevFilter) {
                val newFilter = cfg.lensFilter
                engineExecutor.execute {
                    RecamEngineManager.applyLensFilter(newFilter)
                    recamStatusRef.set(RecamEngineManager.queryStatus())
                    refreshStatusAndNotification()
                }
            }
            if (cfg.rotationOverrideDegrees != prevRot || cfg.mirrorHorizontal != prevMirror) {
                val newRot = cfg.rotationOverrideDegrees
                val newMirror = cfg.mirrorHorizontal
                engineExecutor.execute {
                    RecamEngineManager.applyTransform(newRot, newMirror)
                    recamStatusRef.set(RecamEngineManager.queryStatus())
                    refreshStatusAndNotification()
                }
            }
            if (cfg.hapticSyncEnabled != prevHapticSync) {
                val newHaptic = cfg.hapticSyncEnabled
                engineExecutor.execute {
                    RecamEngineManager.setHapticSyncEnabled(newHaptic)
                    recamStatusRef.set(RecamEngineManager.queryStatus())
                    refreshStatusAndNotification()
                }
            }
        }
        refreshStatusAndNotification()
    }

    override fun onDestroy() {
        ServiceStateBus.frameStore.removeListener(frameListener)
        ServiceStateBus.removeUiForegroundListener(uiForegroundListener)
        // If killed by OEM background killer (e.g. ColorOS Athena/Hans), keep the detached uid=0
        // ReCam daemon alive so active camera/WeChat streams never break. Only stop it on explicit ACTION_STOP.
        stopServers(stopRecamDaemon = explicitStopRequested.get())
        previewExecutor.shutdownNow()
        engineExecutor.shutdownNow()
        releasePowerAndWifiLocks()
        super.onDestroy()
    }

    private fun buildCurrentSnapshot(): StreamStatusSnapshot {
        val running = serviceRunning.get()
        val recam = recamStatusRef.get()
        val cfg = ServiceStateBus.frameStore.getConfig()
        if (activeEngine == VirtualCamEngine.SYSTEM_RECAM) {
            val active = running && cfg.enabled && recam.streamActive
            return StreamStatusSnapshot(
                serviceRunning = running,
                listenPort = currentPort,
                clientConnected = running && recam.streamConnected,
                clientAddress = recam.clientIp,
                streamActive = active,
                codecName = if (recam.streamConnected) recam.streamCodec else "NONE",
                width = recam.streamWidth,
                height = recam.streamHeight,
                fps = recam.streamFps,
                bitrateKbps = recam.streamBitrateKbps,
                config = cfg,
                recamStatus = recam,
            )
        }
        return ServiceStateBus.frameStore.snapshot(running, currentPort, recam)
    }

    private fun refreshStatusAndNotification() {
        val snap = buildCurrentSnapshot()
        updatePowerAndWifiLocks(snap)
        ServiceStateBus.publishStatus(snap)
        if (!snap.streamActive) {
            ServiceStateBus.publishPreview(null)
        }
        if (snap.serviceRunning) {
            val (notification, signature) = buildNotificationWithSignature(snap)
            if (signature != lastNotificationSignature) {
                lastNotificationSignature = signature
                val nm = getSystemService(NotificationManager::class.java)
                nm?.notify(NOTIFICATION_ID, notification)
            }
        }
    }

    private fun maybeSchedulePreviewUpdate() {
        if (!ServiceStateBus.previewVisible) return
        val frame = ServiceStateBus.frameStore.getLatestFrame() ?: return
        if (frame.seq == lastPreviewRenderedSeq) return
        if (frame.jpegBytes == null && frame.yuv420 == null) return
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

    private fun buildNotificationWithSignature(snap: StreamStatusSnapshot): Pair<Notification, String> {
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
            "H.265" -> getString(R.string.codec_h265)
            else -> snap.codecName
        }

        val engineShort = if (snap.config.engine == VirtualCamEngine.SYSTEM_RECAM) {
            getString(R.string.engine_short_recam)
        } else {
            getString(R.string.engine_short_lsposed)
        }
        val lensShort = when (snap.config.lensFilter) {
            LensFilterMode.ALL -> getString(R.string.lens_all)
            LensFilterMode.FRONT_ONLY -> getString(R.string.lens_front)
            LensFilterMode.BACK_ONLY -> getString(R.string.lens_back)
        }

        val bitrateText = snap.formattedBitrate()
        val title = if (snap.streamActive) {
            if (bitrateText != null) {
                getString(
                    R.string.notif_title_streaming_with_bitrate,
                    codecLabel,
                    snap.fps,
                    bitrateText,
                    snap.width,
                    snap.height,
                )
            } else {
                getString(
                    R.string.notif_title_streaming,
                    codecLabel,
                    snap.fps,
                    snap.width,
                    snap.height,
                )
            }
        } else {
            getString(R.string.notif_title_ready, engineShort, ips)
        }
        val text = when {
            snap.recamStatus.jpegFallbackWarning && snap.config.engine == VirtualCamEngine.SYSTEM_RECAM -> {
                getString(R.string.notif_text_jpeg_warning)
            }
            snap.streamActive -> getString(
                R.string.notif_text_streaming,
                engineShort,
                lensShort,
                snap.clientAddress ?: "iPhone",
            )
            snap.clientConnected && !snap.config.enabled -> getString(
                R.string.notif_text_bypassed,
                snap.clientAddress ?: "iPhone",
            )
            else -> getString(R.string.notif_text_waiting, lensShort)
        }

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_videocam)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.notif_action_stop), stopIntent)
            .build()
        return notification to "$title\u0000$text"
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

    private fun updatePowerAndWifiLocks(snap: StreamStatusSnapshot) {
        val wantWake = ServicePowerPolicy.shouldHoldWakeLock(snap)
        val wantWifi = ServicePowerPolicy.shouldHoldWifiLock(snap)
        synchronized(lockSync) {
            if (wantWake) {
                ensureWakeLockHeldLocked()
            } else {
                releaseWakeLockLocked(reason = "idle_or_stopped")
            }
            if (wantWifi) {
                ensureWifiLockHeldLocked()
            } else {
                releaseWifiLockLocked(reason = "idle_or_non_lsposed")
            }
        }
    }

    private fun ensureWakeLockHeldLocked() {
        try {
            val now = SystemClock.uptimeMillis()
            val held = wakeLock?.isHeld == true
            if (!ServicePowerPolicy.shouldAcquireOrRenewWakeLock(held, wakeLockAcquiredAtUptimeMs, now)) {
                return
            }
            val lock = wakeLock ?: getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScrcpyCam::ReceiverLock")
                ?.apply { setReferenceCounted(false) }
                ?.also { wakeLock = it }
                ?: return
            lock.acquire(ServicePowerPolicy.WAKE_LOCK_LEASE_MS)
            wakeLockAcquiredAtUptimeMs = now
            Log.i(
                TAG,
                "${if (held) "续期" else "按需获取"} WakeLock (ScrcpyCam::ReceiverLock, lease=${ServicePowerPolicy.WAKE_LOCK_LEASE_MS}ms)",
            )
        } catch (t: Throwable) {
            Log.w(TAG, "获取 WakeLock 异常: ${t.message}")
        }
    }

    private fun releaseWakeLockLocked(reason: String) {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
                Log.i(TAG, "释放 WakeLock (ScrcpyCam::ReceiverLock, reason=$reason)")
            }
        } catch (_: Throwable) {
        }
        wakeLockAcquiredAtUptimeMs = 0L
    }

    private fun ensureWifiLockHeldLocked() {
        try {
            if (wifiLock?.isHeld == true) return
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            val lock = wifiLock ?: wm.createWifiLock(mode, "ScrcpyCam::WifiLowLatencyLock")
                .apply { setReferenceCounted(false) }
                .also { wifiLock = it }
            lock.acquire()
            Log.i(TAG, "按需获取 WifiLock (ScrcpyCam::WifiLowLatencyLock, mode=$mode)")
        } catch (t: Throwable) {
            Log.w(TAG, "获取 WifiLock 异常: ${t.message}")
        }
    }

    private fun releaseWifiLockLocked(reason: String) {
        try {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
                Log.i(TAG, "释放 WifiLock (ScrcpyCam::WifiLowLatencyLock, reason=$reason)")
            }
        } catch (_: Throwable) {
        }
    }

    private fun releasePowerAndWifiLocks() {
        synchronized(lockSync) {
            releaseWakeLockLocked(reason = "service_stop_or_destroy")
            releaseWifiLockLocked(reason = "service_stop_or_destroy")
            wakeLock = null
            wifiLock = null
        }
    }
}
