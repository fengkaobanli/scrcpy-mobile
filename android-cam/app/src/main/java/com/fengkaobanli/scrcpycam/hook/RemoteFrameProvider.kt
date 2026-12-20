package com.fengkaobanli.scrcpycam.hook

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.Surface
import com.fengkaobanli.scrcpycam.stream.LensFilterMode
import com.fengkaobanli.scrcpycam.stream.LoopbackRelayClient
import com.fengkaobanli.scrcpycam.stream.LoopbackRelayProtocol
import com.fengkaobanli.scrcpycam.stream.YuvConverter
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Target-process frame consumer connecting to 127.0.0.1:19528 ([LoopbackRelayProtocol]).
 *
 * - Runs status probes on a background thread so calling from the target app's main thread
 *   never triggers [android.os.NetworkOnMainThreadException].
 * - Maintains a reference-counted subscription thread while one or more virtual camera sessions
 *   are active.
 * - Caches transformed Bitmap / YUV420 / NV21 outputs per frame sequence & requested dimensions
 *   for minimal GC pressure and crisp QR-code recognition.
 */
object RemoteFrameProvider {
    private val relayClient = LoopbackRelayClient()
    private val probeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ScrcpyCam-Probe").apply { isDaemon = true }
    }

    private val refCount = AtomicInteger(0)
    private val latestMessage = AtomicReference<LoopbackRelayProtocol.RelayFrameMessage?>(null)
    private val activeSocket = AtomicReference<Socket?>(null)

    @Volatile
    private var subscriberThread: Thread? = null

    @Volatile
    private var streamActiveFlag: Boolean = false

    @Volatile
    private var currentLensFilter: LensFilterMode = LensFilterMode.ALL

    private val cacheLock = Any()
    private var cachedBitmapSeq: Long = -1L
    private var cachedBitmap: Bitmap? = null

    private var cachedYuvKey: Triple<Long, Int, Int>? = null
    private var cachedYuvFrame: YuvConverter.Yuv420Frame? = null

    private var cachedNv21Key: Triple<Long, Int, Int>? = null
    private var cachedNv21Bytes: ByteArray? = null

    private val drawPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    val isStreamCurrentlyActive: Boolean
        get() = streamActiveFlag && latestMessage.get()?.isActiveFrame == true

    /**
     * Fast transparent-bypass check (<5ms typical, hard-bounded at [timeoutMs]).
     * Safe to invoke from ANY thread including Android main thread.
     *
     * @param isFrontCamera true if front-facing lens, false if back-facing, null if unknown.
     */
    fun isRemoteStreamActiveQuick(isFrontCamera: Boolean? = null, timeoutMs: Int = 150): Boolean {
        return try {
            val future = probeExecutor.submit<Boolean> {
                val status = relayClient.queryStatus(timeoutMs) ?: return@submit false
                currentLensFilter = status.lensFilter
                status.active && status.lensFilter.matchesLensFacing(isFrontCamera)
            }
            future.get((timeoutMs + 30).toLong(), TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            false
        }
    }

    fun isLensAllowed(isFrontCamera: Boolean?): Boolean {
        return currentLensFilter.matchesLensFacing(isFrontCamera)
    }

    @Synchronized
    fun acquire() {
        val count = refCount.incrementAndGet()
        if (count == 1) {
            streamActiveFlag = true
            startSubscriberLoop()
        }
    }

    @Synchronized
    fun release() {
        val count = refCount.decrementAndGet()
        if (count <= 0) {
            refCount.set(0)
            stopSubscriberLoop()
        }
    }

    private fun startSubscriberLoop() {
        val thread = Thread({
            while (refCount.get() > 0) {
                try {
                    relayClient.subscribe(
                        connectTimeoutMs = 250,
                        readTimeoutMs = 1500,
                        shouldContinue = { refCount.get() > 0 },
                        onSocketOpened = { sock -> activeSocket.set(sock) },
                        onMessage = { msg ->
                            currentLensFilter = msg.lensFilter
                            if (msg.msgType == LoopbackRelayProtocol.MSG_INACTIVE) {
                                streamActiveFlag = false
                                latestMessage.set(null)
                            } else if (msg.isActiveFrame) {
                                streamActiveFlag = true
                                latestMessage.set(msg)
                            }
                        },
                    )
                } catch (_: Throwable) {
                    streamActiveFlag = false
                    try {
                        Thread.sleep(250L)
                    } catch (_: InterruptedException) {
                        break
                    }
                } finally {
                    activeSocket.set(null)
                }
            }
        }, "ScrcpyCam-Subscriber").apply {
            isDaemon = true
            start()
        }
        subscriberThread = thread
    }

    private fun stopSubscriberLoop() {
        streamActiveFlag = false
        try {
            activeSocket.getAndSet(null)?.close()
        } catch (_: Throwable) {
        }
        subscriberThread?.interrupt()
        subscriberThread = null
        latestMessage.set(null)
        synchronized(cacheLock) {
            cachedBitmapSeq = -1L
            cachedBitmap = null
            cachedYuvKey = null
            cachedYuvFrame = null
            cachedNv21Key = null
            cachedNv21Bytes = null
        }
    }

    /**
     * Returns the latest remote frame as an oriented & mirrored ARGB [Bitmap].
     */
    fun getLatestBitmap(): Bitmap? {
        val msg = latestMessage.get() ?: return null
        if (!msg.isActiveFrame || msg.payload.isEmpty()) return null

        synchronized(cacheLock) {
            if (cachedBitmapSeq == msg.frameSeq && cachedBitmap != null && cachedBitmap?.isRecycled == false) {
                return cachedBitmap
            }
        }

        val rawBmp: Bitmap? = when (msg.msgType) {
            LoopbackRelayProtocol.MSG_FRAME_JPEG -> {
                BitmapFactory.decodeByteArray(msg.payload, 0, msg.payload.size)
            }

            LoopbackRelayProtocol.MSG_FRAME_YUV420_PLANAR -> {
                if (msg.width <= 0 || msg.height <= 0) return null
                val planar = YuvConverter.Yuv420Frame.fromPackedI420(msg.payload, msg.width, msg.height)
                val argb = YuvConverter.yuv420PlanarToArgb(planar)
                Bitmap.createBitmap(argb, msg.width, msg.height, Bitmap.Config.ARGB_8888)
            }

            else -> null
        }
        if (rawBmp == null) return null

        val rotDeg = (msg.rotationQuarters and 0x03) * 90
        val finalBmp = if (rotDeg == 0 && !msg.mirrorHorizontal) {
            rawBmp
        } else {
            val matrix = Matrix().apply {
                if (rotDeg != 0) postRotate(rotDeg.toFloat())
                if (msg.mirrorHorizontal) postScale(-1f, 1f)
            }
            val transformed = Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, matrix, true)
            if (transformed !== rawBmp) rawBmp.recycle()
            transformed
        }

        synchronized(cacheLock) {
            cachedBitmapSeq = msg.frameSeq
            cachedBitmap = finalBmp
        }
        return finalBmp
    }

    /**
     * Renders the latest remote frame onto a preview [Surface] using aspect-preserving center crop.
     */
    fun drawLatestFrameToSurface(surface: Surface?): Boolean {
        if (surface == null || !surface.isValid) return false
        val bmp = getLatestBitmap() ?: return false
        if (bmp.isRecycled) return false

        var canvas: Canvas? = null
        return try {
            canvas = surface.lockCanvas(null)
            if (canvas == null) return false
            val cw = canvas.width
            val ch = canvas.height
            if (cw <= 0 || ch <= 0) return false

            canvas.drawColor(Color.BLACK)
            val srcRect = computeCenterCropSrcRect(bmp.width, bmp.height, cw, ch)
            val dstRect = RectF(0f, 0f, cw.toFloat(), ch.toFloat())
            canvas.drawBitmap(bmp, srcRect, dstRect, drawPaint)
            true
        } catch (t: Throwable) {
            HookLogger.warnThrottled("drawSurface", "drawLatestFrameToSurface failed: ${t.message}")
            false
        } finally {
            if (canvas != null) {
                try {
                    surface.unlockCanvasAndPost(canvas)
                } catch (_: Throwable) {
                }
            }
        }
    }

    /**
     * Produces a planar YUV 4:2:0 frame matching exact target [dstWidth] x [dstHeight],
     * with rotation, mirroring, and aspect-preserving center crop already applied.
     */
    fun getLatestYuv420ForSize(dstWidth: Int, dstHeight: Int): YuvConverter.Yuv420Frame? {
        if (dstWidth <= 0 || dstHeight <= 0) return null
        val msg = latestMessage.get() ?: return null
        if (!msg.isActiveFrame || msg.payload.isEmpty()) return null

        val key = Triple(msg.frameSeq, dstWidth, dstHeight)
        synchronized(cacheLock) {
            if (cachedYuvKey == key && cachedYuvFrame != null) {
                return cachedYuvFrame
            }
        }

        val yuv: YuvConverter.Yuv420Frame = when (msg.msgType) {
            LoopbackRelayProtocol.MSG_FRAME_YUV420_PLANAR -> {
                if (msg.width <= 0 || msg.height <= 0) return null
                val srcPlanar = YuvConverter.Yuv420Frame.fromPackedI420(msg.payload, msg.width, msg.height)
                YuvConverter.transformAndScaleYuv420(
                    src = srcPlanar,
                    rotationDegrees = (msg.rotationQuarters and 0x03) * 90,
                    mirrorHorizontal = msg.mirrorHorizontal,
                    dstWidth = dstWidth,
                    dstHeight = dstHeight,
                )
            }

            LoopbackRelayProtocol.MSG_FRAME_JPEG -> {
                val orientedBmp = getLatestBitmap() ?: return null
                val argb = bitmapToCenterCroppedArgb(orientedBmp, dstWidth, dstHeight)
                YuvConverter.argbToYuv420Planar(argb, dstWidth, dstHeight)
            }

            else -> return null
        }

        synchronized(cacheLock) {
            cachedYuvKey = key
            cachedYuvFrame = yuv
        }
        return yuv
    }

    /**
     * Produces NV21 bytes matching exact target [dstWidth] x [dstHeight] for Camera1 preview callbacks.
     */
    fun getLatestNv21ForSize(dstWidth: Int, dstHeight: Int): ByteArray? {
        if (dstWidth <= 0 || dstHeight <= 0) return null
        val msg = latestMessage.get() ?: return null
        val key = Triple(msg.frameSeq, dstWidth, dstHeight)
        synchronized(cacheLock) {
            if (cachedNv21Key == key && cachedNv21Bytes != null) {
                return cachedNv21Bytes
            }
        }

        val yuv = getLatestYuv420ForSize(dstWidth, dstHeight) ?: return null
        val nv21 = YuvConverter.yuv420PlanarToNv21(yuv)
        synchronized(cacheLock) {
            cachedNv21Key = key
            cachedNv21Bytes = nv21
        }
        return nv21
    }

    /**
     * Produces JPEG bytes for Camera2 still capture requests.
     */
    fun getLatestJpegBytes(quality: Int = 92): ByteArray? {
        val msg = latestMessage.get() ?: return null
        if (!msg.isActiveFrame || msg.payload.isEmpty()) return null
        if (msg.msgType == LoopbackRelayProtocol.MSG_FRAME_JPEG &&
            (msg.rotationQuarters and 0x03) == 0 &&
            !msg.mirrorHorizontal
        ) {
            return msg.payload
        }
        val bmp = getLatestBitmap() ?: return null
        val baos = ByteArrayOutputStream(64 * 1024)
        bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(50, 100), baos)
        return baos.toByteArray()
    }

    private fun computeCenterCropSrcRect(srcW: Int, srcH: Int, dstW: Int, dstH: Int): Rect {
        val srcAspect = srcW.toFloat() / srcH.toFloat()
        val dstAspect = dstW.toFloat() / dstH.toFloat()
        return if (srcAspect > dstAspect) {
            val cropW = (srcH * dstAspect).toInt().coerceIn(1, srcW)
            val left = (srcW - cropW) / 2
            Rect(left, 0, left + cropW, srcH)
        } else {
            val cropH = (srcW / dstAspect).toInt().coerceIn(1, srcH)
            val top = (srcH - cropH) / 2
            Rect(0, top, srcW, top + cropH)
        }
    }

    private fun bitmapToCenterCroppedArgb(src: Bitmap, dstW: Int, dstH: Int): IntArray {
        val outBmp = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(outBmp)
            val srcRect = computeCenterCropSrcRect(src.width, src.height, dstW, dstH)
            val dstRect = RectF(0f, 0f, dstW.toFloat(), dstH.toFloat())
            canvas.drawBitmap(src, srcRect, dstRect, drawPaint)
            val pixels = IntArray(dstW * dstH)
            outBmp.getPixels(pixels, 0, dstW, 0, 0, dstW, dstH)
            return pixels
        } finally {
            outBmp.recycle()
        }
    }
}
