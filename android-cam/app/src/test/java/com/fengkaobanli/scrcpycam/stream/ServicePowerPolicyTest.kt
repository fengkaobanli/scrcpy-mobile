package com.fengkaobanli.scrcpycam.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServicePowerPolicyTest {

    @Test
    fun wakeLockPolicy_holdsOnlyDuringActiveStreaming() {
        val stopped = StreamStatusSnapshot(serviceRunning = false, streamActive = true)
        assertFalse(ServicePowerPolicy.shouldHoldWakeLock(stopped))

        val idleRecam = StreamStatusSnapshot(
            serviceRunning = true,
            clientConnected = false,
            streamActive = false,
            config = VirtualCamConfig(engine = VirtualCamEngine.SYSTEM_RECAM, enabled = true),
        )
        assertFalse(ServicePowerPolicy.shouldHoldWakeLock(idleRecam))

        val bypassedRecam = StreamStatusSnapshot(
            serviceRunning = true,
            clientConnected = true,
            streamActive = false,
            config = VirtualCamConfig(engine = VirtualCamEngine.SYSTEM_RECAM, enabled = false),
        )
        assertFalse(ServicePowerPolicy.shouldHoldWakeLock(bypassedRecam))

        val activeRecam = StreamStatusSnapshot(
            serviceRunning = true,
            clientConnected = true,
            streamActive = true,
            config = VirtualCamConfig(engine = VirtualCamEngine.SYSTEM_RECAM, enabled = true),
        )
        assertTrue(ServicePowerPolicy.shouldHoldWakeLock(activeRecam))

        val activeLsposed = activeRecam.copy(
            config = VirtualCamConfig(engine = VirtualCamEngine.LSPOSED, enabled = true),
        )
        assertTrue(ServicePowerPolicy.shouldHoldWakeLock(activeLsposed))
    }

    @Test
    fun wifiLockPolicy_holdsOnlyInLsposedActiveStreaming() {
        val activeRecam = StreamStatusSnapshot(
            serviceRunning = true,
            clientConnected = true,
            streamActive = true,
            config = VirtualCamConfig(engine = VirtualCamEngine.SYSTEM_RECAM, enabled = true),
        )
        assertFalse(ServicePowerPolicy.shouldHoldWifiLock(activeRecam))

        val idleLsposed = StreamStatusSnapshot(
            serviceRunning = true,
            clientConnected = false,
            streamActive = false,
            config = VirtualCamConfig(engine = VirtualCamEngine.LSPOSED, enabled = true),
        )
        assertFalse(ServicePowerPolicy.shouldHoldWifiLock(idleLsposed))

        val activeLsposed = idleLsposed.copy(clientConnected = true, streamActive = true)
        assertTrue(ServicePowerPolicy.shouldHoldWifiLock(activeLsposed))

        val stoppedLsposed = activeLsposed.copy(serviceRunning = false)
        assertFalse(ServicePowerPolicy.shouldHoldWifiLock(stoppedLsposed))
    }

    @Test
    fun wakeLockLeaseRenewal_renewsBeforeExpiry() {
        assertTrue(ServicePowerPolicy.WAKE_LOCK_LEASE_MS > ServicePowerPolicy.WAKE_LOCK_RENEW_INTERVAL_MS)

        // Not currently held -> acquire immediately
        assertTrue(
            ServicePowerPolicy.shouldAcquireOrRenewWakeLock(
                currentlyHeld = false,
                lastAcquiredUptimeMs = 10_000L,
                nowUptimeMs = 10_500L,
            )
        )

        // Held and recently acquired -> no redundant renew
        assertFalse(
            ServicePowerPolicy.shouldAcquireOrRenewWakeLock(
                currentlyHeld = true,
                lastAcquiredUptimeMs = 10_000L,
                nowUptimeMs = 10_000L + 60_000L,
            )
        )

        // Held and reached renew interval -> renew lease
        assertTrue(
            ServicePowerPolicy.shouldAcquireOrRenewWakeLock(
                currentlyHeld = true,
                lastAcquiredUptimeMs = 10_000L,
                nowUptimeMs = 10_000L + ServicePowerPolicy.WAKE_LOCK_RENEW_INTERVAL_MS,
            )
        )
    }

    @Test
    fun statusPollInterval_throttlesInBackgroundAndStaysFastInForeground() {
        val idle = StreamStatusSnapshot(serviceRunning = true, clientConnected = false, streamActive = false)
        val streaming = StreamStatusSnapshot(serviceRunning = true, clientConnected = true, streamActive = true)
        val connectedBypassed = StreamStatusSnapshot(serviceRunning = true, clientConnected = true, streamActive = false)

        assertEquals(
            ServicePowerPolicy.FOREGROUND_POLL_INTERVAL_MS,
            ServicePowerPolicy.statusPollIntervalMs(uiForeground = true, snapshot = idle),
        )
        assertEquals(
            ServicePowerPolicy.FOREGROUND_POLL_INTERVAL_MS,
            ServicePowerPolicy.statusPollIntervalMs(uiForeground = true, snapshot = streaming),
        )
        assertEquals(
            ServicePowerPolicy.BACKGROUND_IDLE_POLL_INTERVAL_MS,
            ServicePowerPolicy.statusPollIntervalMs(uiForeground = false, snapshot = idle),
        )
        assertEquals(
            ServicePowerPolicy.BACKGROUND_STREAMING_POLL_INTERVAL_MS,
            ServicePowerPolicy.statusPollIntervalMs(uiForeground = false, snapshot = streaming),
        )
        assertEquals(
            ServicePowerPolicy.BACKGROUND_STREAMING_POLL_INTERVAL_MS,
            ServicePowerPolicy.statusPollIntervalMs(uiForeground = false, snapshot = connectedBypassed),
        )
    }

    @Test
    fun serviceStateBus_uiForegroundTransitionsNotifyListenersOncePerChange() {
        val events = mutableListOf<Boolean>()
        val listener: (Boolean) -> Unit = { events.add(it) }
        ServiceStateBus.setUiForeground(false)
        ServiceStateBus.addUiForegroundListener(listener)
        try {
            ServiceStateBus.setUiForeground(true)
            ServiceStateBus.setUiForeground(true) // duplicate should not fire
            ServiceStateBus.setUiForeground(false)
            ServiceStateBus.setUiForeground(false) // duplicate should not fire

            assertEquals(listOf(true, false), events)
            assertFalse(ServiceStateBus.uiForeground)
            assertFalse(ServiceStateBus.previewVisible)
        } finally {
            ServiceStateBus.removeUiForegroundListener(listener)
        }
    }
}
