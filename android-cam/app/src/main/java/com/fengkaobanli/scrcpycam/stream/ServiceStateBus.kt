package com.fengkaobanli.scrcpycam.stream

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArrayList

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
    private const val KEY_HAPTIC_SYNC_ENABLED = "haptic_sync_enabled"

    val frameStore: FrameStore = FrameStore()

    private val _status = MutableStateFlow(StreamStatusSnapshot())
    val status: StateFlow<StreamStatusSnapshot> = _status.asStateFlow()

    private val _previewBitmap = MutableStateFlow<Bitmap?>(null)
    val previewBitmap: StateFlow<Bitmap?> = _previewBitmap.asStateFlow()

    private val uiForegroundListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    @Volatile
    var previewVisible: Boolean = false

    @Volatile
    var uiForeground: Boolean = false
        private set

    fun setUiForeground(foreground: Boolean) {
        previewVisible = foreground
        val changed = (uiForeground != foreground)
        uiForeground = foreground
        if (changed) {
            for (listener in uiForegroundListeners) {
                try {
                    listener(foreground)
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun addUiForegroundListener(listener: (Boolean) -> Unit) {
        uiForegroundListeners.add(listener)
    }

    fun removeUiForegroundListener(listener: (Boolean) -> Unit) {
        uiForegroundListeners.remove(listener)
    }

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
            hapticSyncEnabled = prefs.getBoolean(KEY_HAPTIC_SYNC_ENABLED, true),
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
            .putBoolean(KEY_HAPTIC_SYNC_ENABLED, safeConfig.hapticSyncEnabled)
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
