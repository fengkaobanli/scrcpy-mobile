package com.fengkaobanli.scrcpycam.stream

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/**
 * Strict Big-Endian SCAM v1 wire protocol implementation.
 *
 * Fixed 20-byte header followed by [ScamHeader.payloadLen] bytes:
 * - Bytes 0..3   (4B): ASCII Magic "SCAM" (0x53, 0x43, 0x41, 0x4D)
 * - Byte  4      (1B): version = 0x01
 * - Byte  5      (1B): codec (0x01=H.264 Annex-B, 0x02=JPEG, 0x03=RAW NV12, 0x04=H.265/HEVC Annex-B, 0x7F=Heartbeat)
 * - Byte  6      (1B): flags (bit0=is_keyframe, bit1=is_config, bit2=mirror_horizontal)
 * - Byte  7      (1B): rotation_quarters (0=0°, 1=90°, 2=180°, 3=270° clockwise)
 * - Bytes 8..9   (2B, uint16 BE): width
 * - Bytes 10..11 (2B, uint16 BE): height
 * - Bytes 12..15 (4B, uint32 BE): pts_ms
 * - Bytes 16..19 (4B, uint32 BE): payload_len (0..16_777_216)
 */
object ScamProtocol {
    const val DEFAULT_PORT = 19527
    const val HEADER_SIZE = 20
    const val MAX_PAYLOAD_LEN = 16 * 1024 * 1024 // 16 MiB hard cap (supports 1080p RAW NV12 & All-Intra H.264)
    const val IDLE_TIMEOUT_MS = 3_000L

    val MAGIC = byteArrayOf(0x53, 0x43, 0x41, 0x4D) // "SCAM"
    const val VERSION: Byte = 0x01

    const val CODEC_H264: Byte = 0x01
    const val CODEC_JPEG: Byte = 0x02
    const val CODEC_RAW_NV12: Byte = 0x03
    const val CODEC_H265: Byte = 0x04
    const val CODEC_HEARTBEAT: Byte = 0x7F

    const val FLAG_KEYFRAME = 0x01
    const val FLAG_CONFIG = 0x02
    const val FLAG_MIRROR_HORIZONTAL = 0x04

    sealed class ProtocolException(message: String) : Exception(message) {
        class InvalidMagic(actual: ByteArray) : ProtocolException(
            "Invalid SCAM magic: ${actual.joinToString(" ") { "%02X".format(it) }}"
        )

        class UnsupportedVersion(version: Int) : ProtocolException(
            "Unsupported SCAM version: 0x${"%02X".format(version)}"
        )

        class UnsupportedCodec(codec: Int) : ProtocolException(
            "Unsupported SCAM codec: 0x${"%02X".format(codec)}"
        )

        class PayloadTooLarge(length: Long) : ProtocolException(
            "SCAM payload length $length exceeds max $MAX_PAYLOAD_LEN"
        )

        class InvalidHeader(message: String) : ProtocolException(message)
    }

    data class ScamHeader(
        val version: Int = VERSION.toInt(),
        val codec: Byte,
        val flags: Int = 0,
        val rotationQuarters: Int = 0,
        val width: Int = 0,
        val height: Int = 0,
        val ptsMs: Long = 0L,
        val payloadLen: Int = 0,
    ) {
        val isKeyframe: Boolean get() = (flags and FLAG_KEYFRAME) != 0
        val isConfig: Boolean get() = (flags and FLAG_CONFIG) != 0
        val mirrorHorizontal: Boolean get() = (flags and FLAG_MIRROR_HORIZONTAL) != 0
        val rotationDegrees: Int get() = (rotationQuarters and 0x03) * 90

        fun codecDisplayName(): String = when (codec) {
            CODEC_H264 -> "H.264"
            CODEC_JPEG -> "JPEG"
            CODEC_RAW_NV12 -> "RAW NV12"
            CODEC_H265 -> "H.265"
            CODEC_HEARTBEAT -> "HEARTBEAT"
            else -> "0x${"%02X".format(codec.toInt() and 0xFF)}"
        }
    }

    data class ScamPacket(
        val header: ScamHeader,
        val payload: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ScamPacket) return false
            return header == other.header && payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int = 31 * header.hashCode() + payload.contentHashCode()
    }

    fun encodeHeader(header: ScamHeader): ByteArray {
        require(header.version in 0..0xFF) { "Invalid version: ${header.version}" }
        require(header.width in 0..0xFFFF) { "Width out of uint16 range: ${header.width}" }
        require(header.height in 0..0xFFFF) { "Height out of uint16 range: ${header.height}" }
        require(header.ptsMs in 0L..0xFFFF_FFFFL) { "pts_ms out of uint32 range: ${header.ptsMs}" }
        require(header.payloadLen in 0..MAX_PAYLOAD_LEN) {
            "payload_len out of range: ${header.payloadLen}"
        }

        val out = ByteArray(HEADER_SIZE)
        out[0] = MAGIC[0]
        out[1] = MAGIC[1]
        out[2] = MAGIC[2]
        out[3] = MAGIC[3]
        out[4] = (header.version and 0xFF).toByte()
        out[5] = header.codec
        out[6] = (header.flags and 0xFF).toByte()
        out[7] = (header.rotationQuarters and 0x03).toByte()

        // width uint16 BE
        out[8] = ((header.width ushr 8) and 0xFF).toByte()
        out[9] = (header.width and 0xFF).toByte()

        // height uint16 BE
        out[10] = ((header.height ushr 8) and 0xFF).toByte()
        out[11] = (header.height and 0xFF).toByte()

        // pts_ms uint32 BE
        out[12] = ((header.ptsMs ushr 24) and 0xFFL).toByte()
        out[13] = ((header.ptsMs ushr 16) and 0xFFL).toByte()
        out[14] = ((header.ptsMs ushr 8) and 0xFFL).toByte()
        out[15] = (header.ptsMs and 0xFFL).toByte()

        // payload_len uint32 BE
        out[16] = ((header.payloadLen ushr 24) and 0xFF).toByte()
        out[17] = ((header.payloadLen ushr 16) and 0xFF).toByte()
        out[18] = ((header.payloadLen ushr 8) and 0xFF).toByte()
        out[19] = (header.payloadLen and 0xFF).toByte()
        return out
    }

    fun encodePacket(packet: ScamPacket): ByteArray {
        val normalizedHeader = packet.header.copy(payloadLen = packet.payload.size)
        val headerBytes = encodeHeader(normalizedHeader)
        val result = ByteArray(HEADER_SIZE + packet.payload.size)
        System.arraycopy(headerBytes, 0, result, 0, HEADER_SIZE)
        if (packet.payload.isNotEmpty()) {
            System.arraycopy(packet.payload, 0, result, HEADER_SIZE, packet.payload.size)
        }
        return result
    }

    fun parseHeader(bytes: ByteArray, offset: Int = 0): ScamHeader {
        if (bytes.size - offset < HEADER_SIZE) {
            throw ProtocolException.InvalidHeader(
                "Header requires $HEADER_SIZE bytes, got ${bytes.size - offset}"
            )
        }
        if (bytes[offset] != MAGIC[0] ||
            bytes[offset + 1] != MAGIC[1] ||
            bytes[offset + 2] != MAGIC[2] ||
            bytes[offset + 3] != MAGIC[3]
        ) {
            throw ProtocolException.InvalidMagic(bytes.copyOfRange(offset, offset + 4))
        }

        val version = bytes[offset + 4].toInt() and 0xFF
        if (version != VERSION.toInt()) {
            throw ProtocolException.UnsupportedVersion(version)
        }

        val codec = bytes[offset + 5]
        if (codec != CODEC_H264 && codec != CODEC_JPEG && codec != CODEC_RAW_NV12 &&
            codec != CODEC_H265 && codec != CODEC_HEARTBEAT
        ) {
            throw ProtocolException.UnsupportedCodec(codec.toInt() and 0xFF)
        }

        val flags = bytes[offset + 6].toInt() and 0xFF
        val rotationQuarters = bytes[offset + 7].toInt() and 0x03

        val width = ((bytes[offset + 8].toInt() and 0xFF) shl 8) or
            (bytes[offset + 9].toInt() and 0xFF)
        val height = ((bytes[offset + 10].toInt() and 0xFF) shl 8) or
            (bytes[offset + 11].toInt() and 0xFF)

        val ptsMs = ((bytes[offset + 12].toLong() and 0xFFL) shl 24) or
            ((bytes[offset + 13].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 14].toLong() and 0xFFL) shl 8) or
            (bytes[offset + 15].toLong() and 0xFFL)

        val payloadLenUnsigned = ((bytes[offset + 16].toLong() and 0xFFL) shl 24) or
            ((bytes[offset + 17].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 18].toLong() and 0xFFL) shl 8) or
            (bytes[offset + 19].toLong() and 0xFFL)

        if (payloadLenUnsigned > MAX_PAYLOAD_LEN.toLong()) {
            throw ProtocolException.PayloadTooLarge(payloadLenUnsigned)
        }

        val payloadLen = payloadLenUnsigned.toInt()
        if (codec == CODEC_HEARTBEAT && payloadLen != 0) {
            throw ProtocolException.InvalidHeader("Heartbeat packet must have payload_len=0, got $payloadLen")
        }
        if (codec == CODEC_RAW_NV12) {
            if (width < 2 || height < 2 || (width and 1) != 0 || (height and 1) != 0) {
                throw ProtocolException.InvalidHeader(
                    "RAW NV12 requires positive even dimensions, got ${width}x${height}"
                )
            }
            val expectedLen = width.toLong() * height.toLong() * 3L / 2L
            if (payloadLenUnsigned != expectedLen) {
                throw ProtocolException.InvalidHeader(
                    "RAW NV12 payload_len mismatch for ${width}x${height}: got $payloadLenUnsigned, expected $expectedLen"
                )
            }
        }

        return ScamHeader(
            version = version,
            codec = codec,
            flags = flags,
            rotationQuarters = rotationQuarters,
            width = width,
            height = height,
            ptsMs = ptsMs,
            payloadLen = payloadLen,
        )
    }

    /**
     * Reads one complete SCAM packet from [input], handling arbitrary TCP fragmentation.
     * Returns null on clean EOF before any header byte is read.
     * Throws [EOFException] if EOF occurs mid-packet.
     */
    fun readPacket(input: InputStream): ScamPacket? {
        val headerBuf = ByteArray(HEADER_SIZE)
        val firstByte = input.read()
        if (firstByte < 0) return null
        headerBuf[0] = firstByte.toByte()
        readFully(input, headerBuf, 1, HEADER_SIZE - 1)

        val header = parseHeader(headerBuf, 0)
        val payload = if (header.payloadLen == 0) {
            ByteArray(0)
        } else {
            ByteArray(header.payloadLen).also { buf ->
                readFully(input, buf, 0, buf.size)
            }
        }
        return ScamPacket(header, payload)
    }

    fun writePacket(output: OutputStream, packet: ScamPacket) {
        val headerBytes = encodeHeader(packet.header.copy(payloadLen = packet.payload.size))
        output.write(headerBytes)
        if (packet.payload.isNotEmpty()) {
            output.write(packet.payload)
        }
        output.flush()
    }

    fun readFully(input: InputStream, buffer: ByteArray, offset: Int, length: Int) {
        var remaining = length
        var pos = offset
        while (remaining > 0) {
            val read = input.read(buffer, pos, remaining)
            if (read < 0) {
                throw EOFException("Unexpected EOF after reading ${length - remaining} of $length bytes")
            }
            pos += read
            remaining -= read
        }
    }
}
