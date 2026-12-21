package com.fengkaobanli.scrcpycam.stream

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/**
 * Local loopback IPC protocol on 127.0.0.1:19528 for distributing decoded camera frames
 * and active/inactive bypass state from [RemoteCamForegroundService] to hooked target apps
 * without Scoped Storage, SELinux, or Binder 1MB TransactionTooLargeException issues.
 */
object LoopbackRelayProtocol {
    const val LOOPBACK_HOST = "127.0.0.1"
    const val DEFAULT_RELAY_PORT = 19528
    const val MAX_RELAY_PAYLOAD = 16 * 1024 * 1024 // 16 MiB cap (handles up to 4K YUV420)

    val MAGIC = byteArrayOf(0x52, 0x43, 0x4D, 0x31) // "RCM1"

    // Client -> Server 1-byte commands
    const val CMD_STATUS: Byte = 0x01
    const val CMD_SUBSCRIBE_FRAMES: Byte = 0x02

    // Server -> Client status response (8 bytes)
    const val STATUS_RESPONSE_SIZE = 8
    const val STATUS_INACTIVE: Byte = 0x00
    const val STATUS_ACTIVE: Byte = 0x01
    const val ROTATION_OVERRIDE_AUTO: Byte = 0xFF.toByte()

    // Server -> Client frame packet header (20 bytes)
    const val FRAME_HEADER_SIZE = 20
    const val MSG_INACTIVE: Byte = 0x00
    const val MSG_FRAME_JPEG: Byte = 0x01
    const val MSG_FRAME_YUV420_PLANAR: Byte = 0x02

    const val FLAG_MIRROR_HORIZONTAL = 0x01

    data class StatusResponse(
        val active: Boolean,
        /** -1 for Auto, otherwise 0..3 quarters clockwise. */
        val rotationOverrideQuarters: Int,
        val mirrorOverride: Boolean,
        val lensFilter: LensFilterMode = LensFilterMode.ALL,
    )

    data class RelayFrameMessage(
        val msgType: Byte,
        val mirrorHorizontal: Boolean,
        val rotationQuarters: Int,
        val width: Int,
        val height: Int,
        val frameSeq: Long,
        val payload: ByteArray,
        val lensFilter: LensFilterMode = LensFilterMode.ALL,
    ) {
        val isActiveFrame: Boolean
            get() = msgType == MSG_FRAME_JPEG || msgType == MSG_FRAME_YUV420_PLANAR

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is RelayFrameMessage) return false
            return msgType == other.msgType &&
                mirrorHorizontal == other.mirrorHorizontal &&
                rotationQuarters == other.rotationQuarters &&
                width == other.width &&
                height == other.height &&
                frameSeq == other.frameSeq &&
                lensFilter == other.lensFilter &&
                payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            var r = msgType.toInt()
            r = 31 * r + mirrorHorizontal.hashCode()
            r = 31 * r + rotationQuarters
            r = 31 * r + width
            r = 31 * r + height
            r = 31 * r + frameSeq.hashCode()
            r = 31 * r + lensFilter.hashCode()
            r = 31 * r + payload.contentHashCode()
            return r
        }
    }

    fun writeStatusResponse(output: OutputStream, status: StatusResponse) {
        val buf = ByteArray(STATUS_RESPONSE_SIZE)
        System.arraycopy(MAGIC, 0, buf, 0, 4)
        buf[4] = if (status.active) STATUS_ACTIVE else STATUS_INACTIVE
        buf[5] = if (status.rotationOverrideQuarters < 0) {
            ROTATION_OVERRIDE_AUTO
        } else {
            (status.rotationOverrideQuarters and 0x03).toByte()
        }
        buf[6] = if (status.mirrorOverride) FLAG_MIRROR_HORIZONTAL.toByte() else 0
        buf[7] = (status.lensFilter.protocolCode and 0xFF).toByte()
        output.write(buf)
        output.flush()
    }

    fun readStatusResponse(input: InputStream): StatusResponse {
        val buf = ByteArray(STATUS_RESPONSE_SIZE)
        ScamProtocol.readFully(input, buf, 0, STATUS_RESPONSE_SIZE)
        verifyMagic(buf)
        val active = buf[4] == STATUS_ACTIVE
        val rotRaw = buf[5]
        val rotOverride = if (rotRaw == ROTATION_OVERRIDE_AUTO) -1 else (rotRaw.toInt() and 0x03)
        val mirror = (buf[6].toInt() and FLAG_MIRROR_HORIZONTAL) != 0
        val lensFilter = LensFilterMode.fromProtocolCode(buf[7].toInt() and 0xFF)
        return StatusResponse(active, rotOverride, mirror, lensFilter)
    }

    fun writeRelayFrame(output: OutputStream, msg: RelayFrameMessage) {
        require(msg.payload.size <= MAX_RELAY_PAYLOAD) {
            "Relay payload too large: ${msg.payload.size}"
        }
        val hdr = ByteArray(FRAME_HEADER_SIZE)
        System.arraycopy(MAGIC, 0, hdr, 0, 4)
        hdr[4] = msg.msgType
        hdr[5] = if (msg.mirrorHorizontal) FLAG_MIRROR_HORIZONTAL.toByte() else 0
        hdr[6] = (msg.rotationQuarters and 0x03).toByte()
        hdr[7] = (msg.lensFilter.protocolCode and 0xFF).toByte()
        hdr[8] = ((msg.width ushr 8) and 0xFF).toByte()
        hdr[9] = (msg.width and 0xFF).toByte()
        hdr[10] = ((msg.height ushr 8) and 0xFF).toByte()
        hdr[11] = (msg.height and 0xFF).toByte()
        hdr[12] = ((msg.frameSeq ushr 24) and 0xFFL).toByte()
        hdr[13] = ((msg.frameSeq ushr 16) and 0xFFL).toByte()
        hdr[14] = ((msg.frameSeq ushr 8) and 0xFFL).toByte()
        hdr[15] = (msg.frameSeq and 0xFFL).toByte()
        val len = msg.payload.size
        hdr[16] = ((len ushr 24) and 0xFF).toByte()
        hdr[17] = ((len ushr 16) and 0xFF).toByte()
        hdr[18] = ((len ushr 8) and 0xFF).toByte()
        hdr[19] = (len and 0xFF).toByte()

        output.write(hdr)
        if (msg.payload.isNotEmpty()) {
            output.write(msg.payload)
        }
        output.flush()
    }

    fun readRelayFrame(input: InputStream): RelayFrameMessage? {
        val hdr = ByteArray(FRAME_HEADER_SIZE)
        val first = input.read()
        if (first < 0) return null
        hdr[0] = first.toByte()
        ScamProtocol.readFully(input, hdr, 1, FRAME_HEADER_SIZE - 1)
        verifyMagic(hdr)

        val msgType = hdr[4]
        val mirror = (hdr[5].toInt() and FLAG_MIRROR_HORIZONTAL) != 0
        val rotQuarters = hdr[6].toInt() and 0x03
        val lensFilter = LensFilterMode.fromProtocolCode(hdr[7].toInt() and 0xFF)
        val width = ((hdr[8].toInt() and 0xFF) shl 8) or (hdr[9].toInt() and 0xFF)
        val height = ((hdr[10].toInt() and 0xFF) shl 8) or (hdr[11].toInt() and 0xFF)
        val frameSeq = ((hdr[12].toLong() and 0xFFL) shl 24) or
            ((hdr[13].toLong() and 0xFFL) shl 16) or
            ((hdr[14].toLong() and 0xFFL) shl 8) or
            (hdr[15].toLong() and 0xFFL)
        val payloadLen = ((hdr[16].toLong() and 0xFFL) shl 24) or
            ((hdr[17].toLong() and 0xFFL) shl 16) or
            ((hdr[18].toLong() and 0xFFL) shl 8) or
            (hdr[19].toLong() and 0xFFL)

        if (payloadLen > MAX_RELAY_PAYLOAD.toLong()) {
            throw IllegalStateException("Relay payload length $payloadLen exceeds cap")
        }

        val payload = if (payloadLen == 0L) {
            ByteArray(0)
        } else {
            ByteArray(payloadLen.toInt()).also {
                ScamProtocol.readFully(input, it, 0, it.size)
            }
        }
        return RelayFrameMessage(
            msgType = msgType,
            mirrorHorizontal = mirror,
            rotationQuarters = rotQuarters,
            width = width,
            height = height,
            frameSeq = frameSeq,
            payload = payload,
            lensFilter = lensFilter,
        )
    }

    private fun verifyMagic(buf: ByteArray) {
        if (buf[0] != MAGIC[0] || buf[1] != MAGIC[1] || buf[2] != MAGIC[2] || buf[3] != MAGIC[3]) {
            throw EOFException("Invalid relay magic")
        }
    }
}
