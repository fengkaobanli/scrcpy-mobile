package com.fengkaobanli.scrcpycam.stream

/**
 * Pure power-management and adaptive-polling policy for [RemoteCamForegroundService].
 * Kept side-effect free so unit tests can exhaustively verify lock acquisition/release,
 * lease renewal, and foreground/background polling intervals.
 */
internal object ServicePowerPolicy {
    /** Safety cap for each WakeLock acquire() call to guarantee no permanent leak on crashes. */
    const val WAKE_LOCK_LEASE_MS = 10L * 60L * 1000L

    /** Renew the WakeLock lease while active streaming continues after this elapsed duration. */
    const val WAKE_LOCK_RENEW_INTERVAL_MS = 5L * 60L * 1000L

    /** Fast status polling while MainActivity is visible in the foreground. */
    const val FOREGROUND_POLL_INTERVAL_MS = 1_000L

    /** Moderate notification refresh interval when app is backgrounded during active streaming. */
    const val BACKGROUND_STREAMING_POLL_INTERVAL_MS = 4_000L

    /** Low-frequency status polling when app is backgrounded and idle (no active client). */
    const val BACKGROUND_IDLE_POLL_INTERVAL_MS = 12_000L

    /**
     * Hold CPU WakeLock only when the service is running AND a stream is actively connected
     * (within the 3s liveness window). Never hold WakeLock while idle.
     */
    fun shouldHoldWakeLock(snapshot: StreamStatusSnapshot): Boolean {
        return snapshot.serviceRunning && snapshot.streamActive
    }

    /**
     * Hold low-latency WifiLock only in LSPosed mode while actively receiving a stream.
     * In System ReCam mode, TCP reception runs inside the detached root feeder daemon.
     */
    fun shouldHoldWifiLock(snapshot: StreamStatusSnapshot): Boolean {
        return snapshot.serviceRunning &&
            snapshot.config.engine == VirtualCamEngine.LSPOSED &&
            snapshot.streamActive
    }

    /**
     * Returns true when a WakeLock should be (re-)acquired with [WAKE_LOCK_LEASE_MS].
     */
    fun shouldAcquireOrRenewWakeLock(
        currentlyHeld: Boolean,
        lastAcquiredUptimeMs: Long,
        nowUptimeMs: Long,
    ): Boolean {
        if (!currentlyHeld) return true
        if (lastAcquiredUptimeMs <= 0L) return true
        return (nowUptimeMs - lastAcquiredUptimeMs) >= WAKE_LOCK_RENEW_INTERVAL_MS
    }

    /**
     * Computes the next status-polling interval based on UI visibility and stream activity.
     */
    fun statusPollIntervalMs(
        uiForeground: Boolean,
        snapshot: StreamStatusSnapshot,
    ): Long {
        if (uiForeground) return FOREGROUND_POLL_INTERVAL_MS
        val activeOrConnected = snapshot.streamActive || snapshot.clientConnected
        return if (activeOrConnected) {
            BACKGROUND_STREAMING_POLL_INTERVAL_MS
        } else {
            BACKGROUND_IDLE_POLL_INTERVAL_MS
        }
    }
}
