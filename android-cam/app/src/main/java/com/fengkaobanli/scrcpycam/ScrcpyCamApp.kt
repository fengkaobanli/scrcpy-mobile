package com.fengkaobanli.scrcpycam

import android.app.Application
import com.google.android.material.color.DynamicColors

/**
 * Application entry enabling Material You (Android 12+ Dynamic Color) across activities
 * while falling back cleanly to the custom Material 3 palette on older Android versions.
 */
class ScrcpyCamApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
    }
}
