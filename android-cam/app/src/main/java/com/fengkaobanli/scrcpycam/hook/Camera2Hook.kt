package com.fengkaobanli.scrcpycam.hook

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.media.ImageWriter
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.view.Surface
import com.fengkaobanli.scrcpycam.stream.YuvConverter
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.nio.ByteBuffer
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Camera2 & CameraX virtual camera hook.
 *
 * Key architecture:
 * 1. Tracks all [ImageReader] instances created via `newInstance(...)` and API 33+ `Builder.build()`
 *    so `YUV_420_888` analyzer readers (WeChat/Alipay/CameraX ImageAnalysis QR scanners) and `JPEG`
 *    capture readers are accurately distinguished from preview Surfaces.
 * 2. Performs a <150ms transparent-bypass probe in `createCaptureSession(...)` before touching
 *    any Surface. When no remote iPhone stream is active, physical camera operates 100% natively.
 * 3. When active, substitutes a lightweight dummy Surface for the physical Camera2 HAL, redirects
 *    `CaptureRequest.Builder.addTarget/removeTarget` transparently, draws oriented frames to preview
 *    Surfaces via Canvas, pushes exact-dimension stride-aligned YUV frames via [ImageWriter] into
 *    `YUV_420_888` [ImageReader] Surfaces, and fulfills `JPEG` still captures cleanly.
 */
object Camera2Hook {

    private enum class SurfaceRole {
        PREVIEW,
        YUV_READER,
        JPEG_READER,
    }

    private data class TrackedImageReader(
        val reader: ImageReader,
        val surface: Surface,
        val width: Int,
        val height: Int,
        val format: Int,
        val maxImages: Int,
    )

    private data class SurfaceRedirect(
        val session: Camera2SessionState,
        val dummySurface: Surface,
        val role: SurfaceRole,
        val trackedReader: TrackedImageReader?,
    )

    private class Camera2SessionState(val device: CameraDevice, val isFrontCamera: Boolean?) {
        val dummyTexture: SurfaceTexture = SurfaceTexture(0).apply {
            setDefaultBufferSize(640, 480)
        }
        val dummySurface: Surface = Surface(dummyTexture)
        val previewSurfaces = CopyOnWriteArrayList<Surface>()
        val yuvReaders = CopyOnWriteArrayList<TrackedImageReader>()
        val jpegReaders = CopyOnWriteArrayList<TrackedImageReader>()
        val registeredRealSurfaces = CopyOnWriteArrayList<Surface>()

        private val yuvWriters = Collections.synchronizedMap(HashMap<Surface, ImageWriter>())
        private val jpegWriters = Collections.synchronizedMap(HashMap<Surface, ImageWriter>())

        val running = AtomicBoolean(false)
        private val closed = AtomicBoolean(false)
        @Volatile var pumpThread: Thread? = null

        fun startPump() {
            if (!running.compareAndSet(false, true)) return
            RemoteFrameProvider.acquire()

            // Eagerly create ImageWriters for YUV ImageReaders
            for (tr in yuvReaders) {
                createWriterSafely(tr, isYuv = true)?.let { yuvWriters[tr.surface] = it }
            }

            pumpThread = Thread({
                var lastTimestampNs = 0L
                while (running.get()) {
                    try {
                        if (RemoteFrameProvider.isStreamCurrentlyActive &&
                            RemoteFrameProvider.isLensAllowed(isFrontCamera)
                        ) {
                            // 1. Render to preview Surfaces
                            for (surface in previewSurfaces) {
                                if (surface.isValid) {
                                    RemoteFrameProvider.drawLatestFrameToSurface(surface)
                                }
                            }

                            // 2. Push stride-aligned YUV_420_888 frames to analyzer ImageReaders
                            var ts = SystemClock.elapsedRealtimeNanos()
                            if (ts <= lastTimestampNs) ts = lastTimestampNs + 1_000_000L
                            lastTimestampNs = ts

                            for (tr in yuvReaders) {
                                pushYuvFrameToReader(tr, ts)
                            }
                        }
                    } catch (t: Throwable) {
                        HookLogger.warnThrottled("Camera2.pump", "Pump loop error: ${t.message}")
                    }
                    try {
                        Thread.sleep(33L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }, "ScrcpyCam-Camera2Pump").apply {
                isDaemon = true
                start()
            }
        }

        private fun createWriterSafely(tr: TrackedImageReader, isYuv: Boolean): ImageWriter? {
            if (!tr.surface.isValid) return null
            val maxImgs = tr.maxImages.coerceIn(2, 6)
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val fmt = if (isYuv) ImageFormat.YUV_420_888 else ImageFormat.JPEG
                    try {
                        ImageWriter.newInstance(tr.surface, maxImgs, fmt)
                    } catch (_: Throwable) {
                        ImageWriter.newInstance(tr.surface, maxImgs)
                    }
                } else {
                    ImageWriter.newInstance(tr.surface, maxImgs)
                }
            } catch (t: Throwable) {
                HookLogger.warnThrottled("Camera2.writer", "ImageWriter.newInstance failed (${tr.format}): ${t.message}")
                null
            }
        }

        private fun pushYuvFrameToReader(tr: TrackedImageReader, timestampNs: Long) {
            val writer = yuvWriters[tr.surface]
                ?: createWriterSafely(tr, isYuv = true)?.also { yuvWriters[tr.surface] = it }
                ?: return
            val yuv = RemoteFrameProvider.getLatestYuv420ForSize(tr.width, tr.height) ?: return

            var image: Image? = null
            try {
                image = writer.dequeueInputImage()
                val planes = image.planes
                if (planes.size >= 3) {
                    YuvConverter.writeYuv420ToPlanes(
                        yuv = yuv,
                        yOut = planes[0].buffer,
                        yRowStride = planes[0].rowStride,
                        yPixelStride = planes[0].pixelStride,
                        uOut = planes[1].buffer,
                        uRowStride = planes[1].rowStride,
                        uPixelStride = planes[1].pixelStride,
                        vOut = planes[2].buffer,
                        vRowStride = planes[2].rowStride,
                        vPixelStride = planes[2].pixelStride,
                    )
                    image.timestamp = timestampNs
                    writer.queueInputImage(image)
                    image = null // Ownership transferred to ImageWriter
                }
            } catch (_: IllegalStateException) {
                // Consumer still holds all maxImages buffers; skip this tick cleanly
            } catch (t: Throwable) {
                HookLogger.warnThrottled("Camera2.yuvPush", "YUV push failed: ${t.message}")
            } finally {
                try {
                    image?.close()
                } catch (_: Throwable) {
                }
            }
        }

        fun injectJpegStillCapture(tr: TrackedImageReader) {
            stillCaptureExecutor.execute {
                try {
                    val jpegBytes = RemoteFrameProvider.getLatestJpegBytes(92) ?: return@execute
                    val writer = jpegWriters[tr.surface]
                        ?: createWriterSafely(tr, isYuv = false)?.also { jpegWriters[tr.surface] = it }
                    if (writer != null) {
                        var image: Image? = null
                        try {
                            image = writer.dequeueInputImage()
                            val planeBuf = image.planes[0].buffer
                            planeBuf.clear()
                            if (planeBuf.remaining() >= jpegBytes.size) {
                                planeBuf.put(jpegBytes)
                                image.timestamp = SystemClock.elapsedRealtimeNanos()
                                writer.queueInputImage(image)
                                image = null
                                return@execute
                            }
                        } catch (t: Throwable) {
                            HookLogger.warnThrottled("Camera2.jpegPush", "JPEG ImageWriter push failed: ${t.message}")
                        } finally {
                            try {
                                image?.close()
                            } catch (_: Throwable) {
                            }
                        }
                    }
                    // Fallback: stash latest JPEG bytes for acquireNextImage/acquireLatestImage hook
                    pendingFallbackJpeg[tr.reader] = jpegBytes
                } catch (t: Throwable) {
                    HookLogger.warnThrottled("Camera2.jpegStill", "JPEG capture failed: ${t.message}")
                }
            }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            val wasRunning = running.getAndSet(false)
            pumpThread?.interrupt()
            pumpThread = null

            synchronized(yuvWriters) {
                for (w in yuvWriters.values) {
                    try {
                        w.close()
                    } catch (_: Throwable) {
                    }
                }
                yuvWriters.clear()
            }
            synchronized(jpegWriters) {
                for (w in jpegWriters.values) {
                    try {
                        w.close()
                    } catch (_: Throwable) {
                    }
                }
                jpegWriters.clear()
            }
            synchronized(surfaceRedirects) {
                for (s in registeredRealSurfaces) {
                    if (surfaceRedirects[s]?.session === this) {
                        surfaceRedirects.remove(s)
                    }
                }
            }
            try {
                dummySurface.release()
            } catch (_: Throwable) {
            }
            try {
                dummyTexture.release()
            } catch (_: Throwable) {
            }
            if (wasRunning) {
                RemoteFrameProvider.release()
            }
        }
    }

    private val installed = AtomicBoolean(false)
    private val cameraIdFacingCache = Collections.synchronizedMap(HashMap<String, Boolean>())
    private val trackedReaders = Collections.synchronizedMap(WeakHashMap<Surface, TrackedImageReader>())
    private val activeDeviceSessions = Collections.synchronizedMap(WeakHashMap<CameraDevice, Camera2SessionState>())
    private val captureSessionOwners = Collections.synchronizedMap(WeakHashMap<CameraCaptureSession, Camera2SessionState>())
    private val surfaceRedirects = Collections.synchronizedMap(WeakHashMap<Surface, SurfaceRedirect>())
    private val builderRealTargets = Collections.synchronizedMap(WeakHashMap<CaptureRequest.Builder, MutableSet<Surface>>())
    private val requestRealTargets = Collections.synchronizedMap(WeakHashMap<CaptureRequest, Set<Surface>>())
    private val pendingFallbackJpeg = Collections.synchronizedMap(WeakHashMap<ImageReader, ByteArray>())
    private val stillCaptureExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ScrcpyCam-StillJpeg").apply { isDaemon = true }
    }

    fun install(classLoader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        hookCameraManagerLensFacing(classLoader)
        hookImageReaderTracking(classLoader)
        hookCameraDeviceSessions(classLoader)
        hookCaptureRequestBuilder(classLoader)
        hookCaptureSessionImpl(classLoader)
    }

    private fun hookCameraManagerLensFacing(classLoader: ClassLoader) {
        HookLogger.safeHook("Camera2.CameraManager") {
            val mgrClass = XposedHelpers.findClass("android.hardware.camera2.CameraManager", classLoader)
            val recordFacingHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    HookLogger.safeHook("Camera2.openCamera.facing") {
                        val mgr = param.thisObject as? CameraManager ?: return
                        val cameraId = param.args.firstOrNull() as? String ?: return
                        if (cameraIdFacingCache.containsKey(cameraId)) return
                        try {
                            val facing = mgr.getCameraCharacteristics(cameraId)
                                .get(CameraCharacteristics.LENS_FACING)
                            if (facing != null) {
                                cameraIdFacingCache[cameraId] = (facing == CameraCharacteristics.LENS_FACING_FRONT)
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
            XposedBridge.hookAllMethods(mgrClass, "openCamera", recordFacingHook)
            XposedBridge.hookAllMethods(mgrClass, "openCameraForUid", recordFacingHook)
        }
    }

    private fun resolveDeviceIsFront(device: CameraDevice): Boolean? {
        val id = try {
            device.id
        } catch (_: Throwable) {
            return null
        }
        return cameraIdFacingCache[id]
    }

    private fun hookImageReaderTracking(classLoader: ClassLoader) {
        HookLogger.safeHook("Camera2.ImageReader") {
            val irClass = XposedHelpers.findClass("android.media.ImageReader", classLoader)

            val trackHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HookLogger.safeHook("ImageReader.track") {
                        val reader = param.result as? ImageReader ?: return
                        registerImageReader(reader)
                    }
                }
            }

            XposedBridge.hookAllMethods(irClass, "newInstance", trackHook)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                try {
                    val builderClass = XposedHelpers.findClass("android.media.ImageReader\$Builder", classLoader)
                    XposedBridge.hookAllMethods(builderClass, "build", trackHook)
                } catch (_: Throwable) {
                }
            }

            // Fallback hook for JPEG acquireNextImage / acquireLatestImage when ImageWriter cannot push JPEG
            val jpegAcquireHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HookLogger.safeHook("ImageReader.acquireFallback") {
                        val reader = param.thisObject as? ImageReader ?: return
                        val fallbackJpeg = pendingFallbackJpeg.remove(reader) ?: return
                        val image = param.result as? Image ?: return
                        val planes = image.planes
                        if (planes.isNotEmpty()) {
                            val buf = planes[0].buffer
                            if (!buf.isReadOnly && buf.capacity() >= fallbackJpeg.size) {
                                buf.clear()
                                buf.put(fallbackJpeg)
                                buf.flip()
                            } else {
                                // Hook this plane instance's getBuffer() if underlying native buffer is read-only
                                val targetPlane = planes[0]
                                XposedHelpers.findAndHookMethod(
                                    targetPlane.javaClass,
                                    "getBuffer",
                                    object : XC_MethodHook() {
                                        override fun afterHookedMethod(p: MethodHookParam) {
                                            if (p.thisObject === targetPlane) {
                                                p.result = ByteBuffer.wrap(fallbackJpeg)
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
            XposedBridge.hookAllMethods(irClass, "acquireNextImage", jpegAcquireHook)
            XposedBridge.hookAllMethods(irClass, "acquireLatestImage", jpegAcquireHook)
        }
    }

    private fun registerImageReader(reader: ImageReader) {
        val surface = try {
            reader.surface
        } catch (_: Throwable) {
            null
        } ?: return
        val info = TrackedImageReader(
            reader = reader,
            surface = surface,
            width = reader.width,
            height = reader.height,
            format = reader.imageFormat,
            maxImages = reader.maxImages,
        )
        trackedReaders[surface] = info
    }

    private fun hookCameraDeviceSessions(classLoader: ClassLoader) {
        HookLogger.safeHook("Camera2.CameraDeviceImpl") {
            val deviceImplClass = XposedHelpers.findClass(
                "android.hardware.camera2.impl.CameraDeviceImpl",
                classLoader,
            )

            // Hook all overloads of createCaptureSession
            XposedBridge.hookAllMethods(
                deviceImplClass,
                "createCaptureSession",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        HookLogger.safeHook("Camera2.createCaptureSession") {
                            val device = param.thisObject as? CameraDevice ?: return
                            if (param.args.isEmpty()) return

                            val firstArg = param.args[0]
                            val isFront = resolveDeviceIsFront(device)
                            when {
                                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && firstArg is SessionConfiguration -> {
                                    if (!RemoteFrameProvider.isRemoteStreamActiveQuick(isFront)) {
                                        closeExistingSession(device)
                                        return
                                    }
                                    val realSurfaces = extractSurfacesFromOutputConfigs(firstArg.outputConfigurations)
                                    if (realSurfaces.isEmpty()) return
                                    val session = createHijackedSession(device, realSurfaces, isFront)
                                    val dummyCfg = OutputConfiguration(session.dummySurface)
                                    val newSessionCfg = SessionConfiguration(
                                        firstArg.sessionType,
                                        listOf(dummyCfg),
                                        firstArg.executor,
                                        firstArg.stateCallback,
                                    ).apply {
                                        firstArg.sessionParameters?.let { sessionParameters = it }
                                        firstArg.inputConfiguration?.let { inputConfiguration = it }
                                    }
                                    param.args[0] = newSessionCfg
                                    session.startPump()
                                }

                                firstArg is List<*> -> {
                                    if (!RemoteFrameProvider.isRemoteStreamActiveQuick(isFront)) {
                                        closeExistingSession(device)
                                        return
                                    }
                                    val realSurfaces = firstArg.filterIsInstance<Surface>()
                                    if (realSurfaces.isEmpty()) return
                                    val session = createHijackedSession(device, realSurfaces, isFront)
                                    param.args[0] = listOf(session.dummySurface)
                                    session.startPump()
                                }
                            }
                        }
                    }
                },
            )

            // createCaptureSessionByOutputConfigurations
            XposedBridge.hookAllMethods(
                deviceImplClass,
                "createCaptureSessionByOutputConfigurations",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        HookLogger.safeHook("Camera2.createByOutputConfigs") {
                            val device = param.thisObject as? CameraDevice ?: return
                            val configs = (param.args.firstOrNull() as? List<*>)
                                ?.filterIsInstance<OutputConfiguration>() ?: return
                            val isFront = resolveDeviceIsFront(device)
                            if (!RemoteFrameProvider.isRemoteStreamActiveQuick(isFront)) {
                                closeExistingSession(device)
                                return
                            }
                            val realSurfaces = extractSurfacesFromOutputConfigs(configs)
                            if (realSurfaces.isEmpty()) return
                            val session = createHijackedSession(device, realSurfaces, isFront)
                            param.args[0] = listOf(OutputConfiguration(session.dummySurface))
                            session.startPump()
                        }
                    }
                },
            )

            // createConstrainedHighSpeedCaptureSession
            XposedBridge.hookAllMethods(
                deviceImplClass,
                "createConstrainedHighSpeedCaptureSession",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        HookLogger.safeHook("Camera2.createHighSpeed") {
                            val device = param.thisObject as? CameraDevice ?: return
                            val realSurfaces = (param.args.firstOrNull() as? List<*>)
                                ?.filterIsInstance<Surface>() ?: return
                            val isFront = resolveDeviceIsFront(device)
                            if (!RemoteFrameProvider.isRemoteStreamActiveQuick(isFront)) {
                                closeExistingSession(device)
                                return
                            }
                            val session = createHijackedSession(device, realSurfaces, isFront)
                            param.args[0] = listOf(session.dummySurface)
                            session.startPump()
                        }
                    }
                },
            )

            // CameraDeviceImpl.close()
            XposedHelpers.findAndHookMethod(
                deviceImplClass,
                "close",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        HookLogger.safeHook("Camera2.deviceClose") {
                            val device = param.thisObject as? CameraDevice ?: return
                            closeExistingSession(device)
                        }
                    }
                },
            )
        }
    }

    private fun hookCaptureRequestBuilder(classLoader: ClassLoader) {
        HookLogger.safeHook("Camera2.CaptureRequestBuilder") {
            val builderClass = XposedHelpers.findClass(
                "android.hardware.camera2.CaptureRequest\$Builder",
                classLoader,
            )

            XposedHelpers.findAndHookMethod(
                builderClass,
                "addTarget",
                Surface::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        HookLogger.safeHook("Camera2.addTarget") {
                            val builder = param.thisObject as? CaptureRequest.Builder ?: return
                            val surface = param.args[0] as? Surface ?: return
                            val redirect = surfaceRedirects[surface] ?: return
                            synchronized(builderRealTargets) {
                                builderRealTargets.getOrPut(builder) { LinkedHashSet() }.add(surface)
                            }
                            param.args[0] = redirect.dummySurface
                        }
                    }
                },
            )

            XposedHelpers.findAndHookMethod(
                builderClass,
                "removeTarget",
                Surface::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        HookLogger.safeHook("Camera2.removeTarget") {
                            val builder = param.thisObject as? CaptureRequest.Builder ?: return
                            val surface = param.args[0] as? Surface ?: return
                            val redirect = surfaceRedirects[surface] ?: return
                            synchronized(builderRealTargets) {
                                builderRealTargets[builder]?.remove(surface)
                            }
                            param.args[0] = redirect.dummySurface
                        }
                    }
                },
            )

            XposedHelpers.findAndHookMethod(
                builderClass,
                "build",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HookLogger.safeHook("Camera2.buildRequest") {
                            val builder = param.thisObject as? CaptureRequest.Builder ?: return
                            val request = param.result as? CaptureRequest ?: return
                            val targets = synchronized(builderRealTargets) {
                                builderRealTargets[builder]?.toSet()
                            }
                            if (!targets.isNullOrEmpty()) {
                                requestRealTargets[request] = targets
                            }
                        }
                    }
                },
            )
        }
    }

    private fun hookCaptureSessionImpl(classLoader: ClassLoader) {
        HookLogger.safeHook("Camera2.CaptureSessionImpl") {
            val sessionImplClass = XposedHelpers.findClass(
                "android.hardware.camera2.impl.CameraCaptureSessionImpl",
                classLoader,
            )

            val captureHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    HookLogger.safeHook("Camera2.capture") {
                        val sessionObj = param.thisObject as? CameraCaptureSession
                        if (sessionObj != null) {
                            bindCaptureSessionOwner(sessionObj)
                        }
                        val first = param.args.firstOrNull() ?: return
                        val requests: List<CaptureRequest> = when (first) {
                            is CaptureRequest -> listOf(first)
                            is List<*> -> first.filterIsInstance<CaptureRequest>()
                            else -> emptyList()
                        }
                        for (req in requests) {
                            val realTargets = requestRealTargets[req] ?: continue
                            for (surface in realTargets) {
                                val redirect = surfaceRedirects[surface] ?: continue
                                if (redirect.role == SurfaceRole.JPEG_READER && redirect.trackedReader != null) {
                                    redirect.session.injectJpegStillCapture(redirect.trackedReader)
                                }
                            }
                        }
                    }
                }
            }

            val repeatingHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    HookLogger.safeHook("Camera2.repeating") {
                        val sessionObj = param.thisObject as? CameraCaptureSession ?: return
                        bindCaptureSessionOwner(sessionObj)
                    }
                }
            }

            XposedBridge.hookAllMethods(sessionImplClass, "capture", captureHook)
            XposedBridge.hookAllMethods(sessionImplClass, "captureBurst", captureHook)
            XposedBridge.hookAllMethods(sessionImplClass, "captureSingleRequest", captureHook)
            XposedBridge.hookAllMethods(sessionImplClass, "captureBurstRequests", captureHook)
            XposedBridge.hookAllMethods(sessionImplClass, "setRepeatingRequest", repeatingHook)
            XposedBridge.hookAllMethods(sessionImplClass, "setRepeatingBurst", repeatingHook)
            XposedBridge.hookAllMethods(sessionImplClass, "setSingleRepeatingRequest", repeatingHook)
            XposedBridge.hookAllMethods(sessionImplClass, "setRepeatingBurstRequests", repeatingHook)

            XposedHelpers.findAndHookMethod(
                sessionImplClass,
                "close",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        HookLogger.safeHook("Camera2.sessionClose") {
                            val sessionObj = param.thisObject as? CameraCaptureSession ?: return
                            val owner = synchronized(captureSessionOwners) {
                                captureSessionOwners.remove(sessionObj)
                            }
                            if (owner != null) {
                                synchronized(activeDeviceSessions) {
                                    if (activeDeviceSessions[owner.device] === owner) {
                                        activeDeviceSessions.remove(owner.device)
                                    }
                                }
                                owner.close()
                            }
                        }
                    }
                },
            )
        }
    }

    private fun createHijackedSession(
        device: CameraDevice,
        realSurfaces: List<Surface>,
        isFrontCamera: Boolean?,
    ): Camera2SessionState {
        closeExistingSession(device)
        val session = Camera2SessionState(device, isFrontCamera)
        activeDeviceSessions[device] = session

        for (surface in realSurfaces) {
            val tracked = trackedReaders[surface]
            val role = when {
                tracked == null -> SurfaceRole.PREVIEW
                tracked.format == ImageFormat.JPEG -> SurfaceRole.JPEG_READER
                tracked.format == ImageFormat.YUV_420_888 ||
                    tracked.format == ImageFormat.NV21 ||
                    tracked.format == ImageFormat.YV12 -> SurfaceRole.YUV_READER
                else -> SurfaceRole.PREVIEW
            }

            when (role) {
                SurfaceRole.PREVIEW -> session.previewSurfaces.add(surface)
                SurfaceRole.YUV_READER -> if (tracked != null) session.yuvReaders.add(tracked)
                SurfaceRole.JPEG_READER -> if (tracked != null) session.jpegReaders.add(tracked)
            }

            session.registeredRealSurfaces.add(surface)
            surfaceRedirects[surface] = SurfaceRedirect(
                session = session,
                dummySurface = session.dummySurface,
                role = role,
                trackedReader = tracked,
            )
        }

        HookLogger.info(
            "Camera2 hijacked session: preview=${session.previewSurfaces.size}, " +
                "yuvReaders=${session.yuvReaders.size}, jpegReaders=${session.jpegReaders.size}"
        )
        return session
    }

    private fun bindCaptureSessionOwner(sessionObj: CameraCaptureSession) {
        synchronized(captureSessionOwners) {
            if (captureSessionOwners.containsKey(sessionObj)) return
            val device = try {
                sessionObj.device
            } catch (_: Throwable) {
                null
            } ?: return
            val active = activeDeviceSessions[device] ?: return
            captureSessionOwners[sessionObj] = active
        }
    }

    private fun closeExistingSession(device: CameraDevice) {
        val prev = synchronized(activeDeviceSessions) {
            activeDeviceSessions.remove(device)
        }
        prev?.close()
    }

    private fun extractSurfacesFromOutputConfigs(configs: List<OutputConfiguration>): List<Surface> {
        val result = ArrayList<Surface>()
        for (cfg in configs) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val surfaces = cfg.surfaces
                    if (surfaces.isNotEmpty()) {
                        result.addAll(surfaces)
                        continue
                    }
                }
                cfg.surface?.let { result.add(it) }
            } catch (_: Throwable) {
            }
        }
        return result
    }
}
