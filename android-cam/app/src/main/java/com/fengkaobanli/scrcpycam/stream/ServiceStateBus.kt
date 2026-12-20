package com.fengkaobanli.scrcpycam.stream

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persists user settings via SharedPreferences and shares live receiver state & preview bitmap
 * with [com.fengkaobanli.scrcpycam.MainActivity].
 */
object ServiceStateBus {
    private const val PREFS_NAME = "scrcpy_cam_prefs"
    private const val KEY_ENABLED = "virtual_cam_enabled"
    private const val KEY_PORT = "listen_port"
    private const val KEY_ROTATION_OVERRIDE = "rotation_override"
    private const val KEY_MIRROR_HORIZONTAL = "mirror_horizontal"
    private const val KEY_ENGINE = "virtual_cam_engine"
    private const val KEY_LENS_FILTER = "lens_filter_mode"

    val frameStore: FrameStore = FrameStore()

    private val _status = MutableStateFlow(StreamStatusSnapshot())
    val status: StateFlow<StreamStatusSnapshot> = _status.asStateFlow()

    private val _previewBitmap = MutableStateFlow<Bitmap?>(null)
    val previewBitmap: StateFlow<Bitmap?> = _previewBitmap.asStateFlow()

    @Volatile
    var previewVisible: Boolean = false

    fun loadConfig(context: Context): VirtualCamConfig {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cfg = VirtualCamConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, true),
            listenPort = prefs.getInt(KEY_PORT, ScamProtocol.DEFAULT_PORT)
                .coerceIn(1024, 65535),
            rotationOverrideDegrees = prefs.getInt(KEY_ROTATION_OVERRIDE, VirtualCamConfig.ROTATION_AUTO),
            mirrorHorizontal = prefs.getBoolean(KEY_MIRROR_HORIZONTAL, false),
            engine = VirtualCamEngine.fromPrefValue(prefs.getString(KEY_ENGINE, VirtualCamEngine.SYSTEM_RECAM.prefValue)),
            lensFilter = LensFilterMode.fromWireValue(prefs.getString(KEY_LENS_FILTER, LensFilterMode.ALL.wireValue)),
        )
        frameStore.updateConfig(cfg)
        return cfg
    }

    fun saveConfig(context: Context, config: VirtualCamConfig) {
        val safeConfig = config.copy(listenPort = config.listenPort.coerceIn(1024, 65535))
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, safeConfig.enabled)
            .putInt(KEY_PORT, safeConfig.listenPort)
            .putInt(KEY_ROTATION_OVERRIDE, safeConfig.rotationOverrideDegrees)
            .putBoolean(KEY_MIRROR_HORIZONTAL, safeConfig.mirrorHorizontal)
            .putString(KEY_ENGINE, safeConfig.engine.prefValue)
            .putString(KEY_LENS_FILTER, safeConfig.lensFilter.wireValue)
            .apply()
        frameStore.updateConfig(safeConfig)
        _status.value = _status.value.copy(config = safeConfig)
    }

    fun publishStatus(snapshot: StreamStatusSnapshot) {
        _status.value = snapshot
    }

    fun publishPreview(bitmap: Bitmap?) {
        _previewBitmap.value = bitmap
    }
}
