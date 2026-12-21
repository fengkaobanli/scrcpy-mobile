package com.fengkaobanli.scrcpycam.hook

import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.view.Surface
import android.view.SurfaceHolder
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Legacy Camera1 ([android.hardware.Camera]) virtual camera hook.
 *
 * - Transparently bypasses when no remote iPhone stream is active (physical camera untouched).
 * - When active, redirects preview rendering to the app's Surface/SurfaceTexture and pumps
 *   properly sized & oriented NV21 buffers into PreviewCallback / PreviewCallbackWithBuffer /
 *   OneShotPreviewCallback so QR scanners decode seamlessly.
 */
@Suppress("DEPRECATION")
object Camera1Hook {

    private class Camera1State {
        @Volatile var previewTexture: SurfaceTexture? = null
        @Volatile var previewHolder: SurfaceHolder? = null
        @Volatile var ownedSurface: Surface? = null
        @Volatile var dummyTexture: SurfaceTexture? = null

        @Volatile var previewCallback: Camera.PreviewCallback? = null
        @Volatile var callbackWithBuffer: Boolean = false
        @Volatile var oneShotCallback: Boolean = false
        @Volatile var isFrontCamera: Boolean? = null
        val callbackBuffers = ConcurrentLinkedQueue<ByteArray>()

        val hijacked = AtomicBoolean(false)
        val pumpRunning = AtomicBoolean(false)
        @Volatile var pumpThread: Thread? = null

        fun stopAndCleanup() {
            pumpRunning.set(false)
            pumpThread?.interrupt()
            pumpThread = null
            if (hijacked.getAndSet(false)) {
                RemoteFrameProvider.release()
            }
            try {
                ownedSurface?.release()
            } catch (_: Throwable) {
            }
            ownedSurface = null
            try {
                dummyTexture?.release()
            } catch (_: Throwable) {
            }
            dummyTexture = null
        }
    }

    private val installed = AtomicBoolean(false)
    private val states = Collections.synchronizedMap(WeakHashMap<Camera, Camera1State>())
    private val internalBypass = ThreadLocal.withInitial { false }

    private fun stateFor(camera: Camera): Camera1State = synchronized(states) {
        states.getOrPut(camera) { Camera1State() }
    }

    fun install(classLoader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        HookLogger.safeHook("Camera1.install") {
            val cameraClass = XposedHelpers.findClass("android.hardware.Camera", classLoader)

            // Track opened camera lens facing via Camera.getCameraInfo
            XposedHelpers.findAndHookMethod(
                cameraClass,
                "open",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HookLogger.safeHook("Camera1.open(id)") {
                            val camera = param.result as? Camera ?: return
                            val cameraId = param.args[0] as? Int ?: return
                            stateFor(camera).isFrontCamera = resolveFacingForCameraId(cameraId)
                        }
                    }
                },
            )

            XposedHelpers.findAndHookMethod(
                cameraClass,
                "open",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HookLogger.safeHook("Camera1.open()") {
                            val camera = param.result as? Camera ?: return
                            // Camera.open() opens the first back-facing camera per Android API spec.
                            stateFor(camera).isFrontCamera = false
                        }
                    }
                },
            )

            // setPreviewTexture
            XposedHelpers.findAndHookMethod(
                cameraClass,
                "setPreviewTexture",
                SurfaceTexture::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (internalBypass.get() == true) return
                        HookLogger.safeHook("Camera1.setPreviewTexture") {
                            val camera = param.thisObject as? Camera ?: return
                            val st = param.args[0] as? SurfaceTexture
                            val stState = stateFor(camera)
                            stState.previewTexture = st
                            stState.previewHolder = null
                            if (stState.hijacked.get()) {
                                val dummy = ensureDummyTexture(stState)
                                param.args[0] = dummy
                            }
                        }
                    }
                },
            )

            // setPreviewDisplay
            XposedHelpers.findAndHookMethod(
                cameraClass,
                "setPreviewDisplay",
                SurfaceHolder::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (internalBypass.get() == true) return
                        HookLogger.safeHook("Camera1.setPreviewDisplay") {
                            val camera = param.thisObject as? Camera ?: return
                            val holder = param.args[0] as? SurfaceHolder
                            val stState = stateFor(camera)
                            stState.previewHolder = holder
                            stState.previewTexture = null
                            if (stState.hijacked.get()) {
                                // Detach real holder from physical HAL by substituting dummy SurfaceTexture
                                param.result = null
                                redirectCameraToDummyTexture(camera, stState)
                            }
                        }
                    }
                },
            )

            // Preview callbacks
            hookPreviewCallbackMethod(cameraClass, "setPreviewCallback", withBuffer = false, oneShot = false)
            hookPreviewCallbackMethod(cameraClass, "setPreviewCallbackWithBuffer", withBuffer = true, oneShot = false)
            hookPreviewCallbackMethod(cameraClass, "setOneShotPreviewCallback", withBuffer = false, oneShot = true)

            XposedHelpers.findAndHookMethod(
                cameraClass,
                "addCallbackBuffer",
                ByteArray::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        HookLogger.safeHook("Camera1.addCallbackBuffer") {
                            val camera = param.thisObject as? Camera ?: return
                            val buf = param.args[0] as? ByteArray ?: return
                            val stState = stateFor(camera)
                            stState.callbackBuffers.offer(buf)
                            if (stState.hijacked.get()) {
                                param.result = null
                            }
                        }
                    }
                },
            )

            // startPreview: transparent bypass decision happens right here
            XposedHelpers.findAndHookMethod(
                cameraClass,
                "startPreview",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        HookLogger.safeHook("Camera1.startPreview") {
                            val camera = param.thisObject as? Camera ?: return
                            val stState = stateFor(camera)
                            if (!RemoteFrameProvider.isRemoteStreamActiveQuick(stState.isFrontCamera)) {
                                // Transparent bypass: keep physical camera untouched
                                if (stState.hijacked.get()) {
                                    stState.stopAndCleanup()
                                }
                                return
                            }

                            if (stState.hijacked.compareAndSet(false, true)) {
                                RemoteFrameProvider.acquire()
                            }
                            HookLogger.info("Camera1 hijacked startPreview (remote stream active)")

                            // Detach real Surface & real preview callback from hardware HAL
                            redirectCameraToDummyTexture(camera, stState)
                            clearHardwarePreviewCallback(camera)
                            startPumpLoop(camera, stState)
                        }
                    }
                },
            )

            // stopPreview & release
            XposedHelpers.findAndHookMethod(
                cameraClass,
                "stopPreview",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        HookLogger.safeHook("Camera1.stopPreview") {
                            val camera = param.thisObject as? Camera ?: return
                            stateFor(camera).stopAndCleanup()
                        }
                    }
                },
            )

            XposedHelpers.findAndHookMethod(
                cameraClass,
                "release",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        HookLogger.safeHook("Camera1.release") {
                            val camera = param.thisObject as? Camera ?: return
                            synchronized(states) {
                                states.remove(camera)?.stopAndCleanup()
                            }
                        }
                    }
                },
            )
        }
    }

    private fun hookPreviewCallbackMethod(
        cameraClass: Class<*>,
        methodName: String,
        withBuffer: Boolean,
        oneShot: Boolean,
    ) {
        XposedHelpers.findAndHookMethod(
            cameraClass,
            methodName,
            Camera.PreviewCallback::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (internalBypass.get() == true) return
                    HookLogger.safeHook("Camera1.$methodName") {
                        val camera = param.thisObject as? Camera ?: return
                        val cb = param.args[0] as? Camera.PreviewCallback
                        val stState = stateFor(camera)
                        stState.previewCallback = cb
                        stState.callbackWithBuffer = withBuffer
                        stState.oneShotCallback = oneShot
                        if (stState.hijacked.get()) {
                            // Suppress physical HAL callbacks while remote pump is driving them
                            param.args[0] = null
                        }
                    }
                }
            },
        )
    }

    private fun ensureDummyTexture(state: Camera1State): SurfaceTexture {
        val existing = state.dummyTexture
        if (existing != null) return existing
        return SurfaceTexture(0).apply {
            setDefaultBufferSize(640, 480)
            state.dummyTexture = this
        }
    }

    private fun redirectCameraToDummyTexture(camera: Camera, state: Camera1State) {
        val dummy = ensureDummyTexture(state)
        internalBypass.set(true)
        try {
            camera.setPreviewTexture(dummy)
        } catch (_: Throwable) {
        } finally {
            internalBypass.set(false)
        }
    }

    private fun clearHardwarePreviewCallback(camera: Camera) {
        internalBypass.set(true)
        try {
            camera.setPreviewCallback(null)
        } catch (_: Throwable) {
        } finally {
            internalBypass.set(false)
        }
    }

    private fun startPumpLoop(camera: Camera, state: Camera1State) {
        if (!state.pumpRunning.compareAndSet(false, true)) return

        val (previewW, previewH) = resolvePreviewSize(camera)
        val targetSurface = resolvePreviewSurface(state)

        state.pumpThread = Thread({
            while (state.pumpRunning.get()) {
                try {
                    if (RemoteFrameProvider.isLensAllowed(state.isFrontCamera)) {
                        val surface = targetSurface ?: resolvePreviewSurface(state)
                        if (surface != null && surface.isValid) {
                            RemoteFrameProvider.drawLatestFrameToSurface(surface)
                        }

                        val cb = state.previewCallback
                        if (cb != null && RemoteFrameProvider.isStreamCurrentlyActive) {
                            val nv21 = RemoteFrameProvider.getLatestNv21ForSize(previewW, previewH)
                            if (nv21 != null) {
                                deliverNv21Callback(camera, state, cb, nv21)
                            }
                        }
                    }
                } catch (t: Throwable) {
                    HookLogger.warnThrottled("Camera1.pump", "Pump error: ${t.message}")
                }
                try {
                    Thread.sleep(33L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "ScrcpyCam-Camera1Pump").apply {
            isDaemon = true
            start()
        }
    }

    private fun deliverNv21Callback(
        camera: Camera,
        state: Camera1State,
        cb: Camera.PreviewCallback,
        nv21: ByteArray,
    ) {
        val payload: ByteArray = if (state.callbackWithBuffer) {
            val buf = state.callbackBuffers.poll() ?: return
            val copyLen = minOf(buf.size, nv21.size)
            System.arraycopy(nv21, 0, buf, 0, copyLen)
            buf
        } else {
            nv21.copyOf()
        }

        if (state.oneShotCallback) {
            state.previewCallback = null
            state.oneShotCallback = false
        }

        try {
            cb.onPreviewFrame(payload, camera)
        } catch (t: Throwable) {
            HookLogger.warnThrottled("Camera1.cb", "onPreviewFrame error: ${t.message}")
        }
    }

    private fun resolvePreviewSurface(state: Camera1State): Surface? {
        val holderSurface = state.previewHolder?.surface
        if (holderSurface != null && holderSurface.isValid) return holderSurface

        val existing = state.ownedSurface
        if (existing != null && existing.isValid) return existing

        val st = state.previewTexture ?: return null
        return try {
            Surface(st).also { state.ownedSurface = it }
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveFacingForCameraId(cameraId: Int): Boolean? {
        return try {
            val info = Camera.CameraInfo()
            Camera.getCameraInfo(cameraId, info)
            info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolvePreviewSize(camera: Camera): Pair<Int, Int> {
        return try {
            val size = camera.parameters?.previewSize
            if (size != null && size.width > 0 && size.height > 0) {
                size.width to size.height
            } else {
                1280 to 720
            }
        } catch (_: Throwable) {
            1280 to 720
        }
    }
}
