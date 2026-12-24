package com.fengkaobanli.scrcpycam.companion

import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.scrcpy.remote.companion.CompanionLaunchActivity
import com.scrcpy.remote.companion.CompanionNotificationListener
import com.scrcpy.remote.companion.CompanionService

/**
 * Unified Android Companion contract constants and lightweight UI/lifecycle helpers
 * for `com.fengkaobanli.scrcpycam`.
 */
object CompanionBridge {
    const val PACKAGE_NAME = "com.fengkaobanli.scrcpycam"
    const val SOCKET_NAME = CompanionService.SOCKET_NAME
    const val ABSTRACT_SOCKET_ADDRESS = "localabstract:${CompanionService.SOCKET_NAME}"
    const val PROTOCOL_VERSION = CompanionService.PROTOCOL_VERSION

    val SERVICE_CLASS_NAME: String = CompanionService::class.java.name
    val NOTIFICATION_LISTENER_CLASS_NAME: String = CompanionNotificationListener::class.java.name
    val LAUNCH_ACTIVITY_CLASS_NAME: String = CompanionLaunchActivity::class.java.name

    val SERVICE_COMPONENT: String = "$PACKAGE_NAME/$SERVICE_CLASS_NAME"
    val NOTIFICATION_LISTENER_COMPONENT: String = "$PACKAGE_NAME/$NOTIFICATION_LISTENER_CLASS_NAME"
    val LAUNCH_ACTIVITY_COMPONENT: String = "$PACKAGE_NAME/$LAUNCH_ACTIVITY_CLASS_NAME"

    fun isServiceRunning(): Boolean = CompanionService.isRunning()

    fun isNotificationAccessGranted(context: Context): Boolean =
        CompanionNotificationListener.isNotificationAccessEnabled(context)

    fun startService(context: Context) {
        CompanionService.start(context)
    }

    fun stopService(context: Context) {
        CompanionService.stop(context)
    }

    fun addRunningStateListener(listener: CompanionService.RunningStateListener) {
        CompanionService.addRunningStateListener(listener)
    }

    fun removeRunningStateListener(listener: CompanionService.RunningStateListener) {
        CompanionService.removeRunningStateListener(listener)
    }

    fun buildNotificationListenerSettingsIntent(): Intent =
        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
}
