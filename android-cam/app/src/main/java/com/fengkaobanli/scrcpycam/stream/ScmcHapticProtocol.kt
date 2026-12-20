package com.fengkaobanli.scrcpycam.stream

/**
 * SCMC v1 wire codec for real-time Android-to-iPhone haptic synchronization (`EVT_HAPTIC = 0x11`),
 * multiplexed onto the existing SCAM TCP port (default 19527) alongside `EVT_CAMERA_STATE (0x10)`.
 *
 * All multi-byte integers are big-endian (network byte order).
 * Fixed 20-byte frame layout:
 *  - [0..3]   magic       : ASCII "SCMC" (`0x53 0x43 0x4D 0x43`)
 *  - [4]      version     : uint8 (`0x01`)
 *  - [5]      type        : uint8 (`0x11` = `EVT_HAPTIC`)
 *  - [6..7]   payload_len : uint16 (`12`, `0x00 0x0C`)
 *  - [8]      kind        : uint8 (`0x00` stop, `0x01` transient, `0x02` continuous)
 *  - [9]      intensity   : uint8 (`0..255` -> `0.0..1.0`; `0` on stop)
 *  - [10]     sharpness   : uint8 (`0..255` -> `0.0..1.0`; `0` on stop)
 *  - [11]     usage       : uint8 (`0` unknown, `1` touch, `2` ime, `3` notification, `4` ringtone, `5` alarm, `6` media)
 *  - [12..13] duration_ms : uint16 (`0..5000`; `0` on stop)
 *  - [14..15] effect_id   : int16 signed (`-1` / `0xFFFF` when absent or on stop)
 *  - [16..19] seq         : uint32 monotonically increasing event sequence
 */
object ScmcHapticProtocol {
    val MAGIC: ByteArray = byteArrayOf('S'.code.toByte(), 'C'.code.toByte(), 'M'.code.toByte(), 'C'.code.toByte())

    const val VERSION: Int = 0x01
    const val CMD_SUBSCRIBE: Int = 0x01
    const val CMD_PING: Int = 0x02
    const val CMD_PONG: Int = 0x03
    const val EVT_CAMERA_STATE: Int = 0x10
    const val EVT_HAPTIC: Int = 0x11

    const val HEADER_BYTES: Int = 8
    const val HAPTIC_PAYLOAD_BYTES: Int = 12
    const val HAPTIC_PACKET_BYTES: Int = HEADER_BYTES + HAPTIC_PAYLOAD_BYTES
    const val MAX_DURATION_MS: Int = 5000

    enum class Kind(val wireCode: Int) {
        STOP(0x00),
        TRANSIENT(0x01),
        CONTINUOUS(0x02);

        companion object {
            fun fromWireCode(code: Int): Kind? = entries.firstOrNull { it.wireCode == code }
        }
    }

    enum class Usage(val wireCode: Int) {
        UNKNOWN(0x00),
        TOUCH(0x01),
        IME(0x02),
        NOTIFICATION(0x03),
        RINGTONE(0x04),
        ALARM(0x05),
        MEDIA(0x06);

        companion object {
            fun fromWireCode(code: Int): Usage = entries.firstOrNull { it.wireCode == code } ?: UNKNOWN
        }
    }

    data class HapticPacket(
        val kind: Kind,
        val intensity: Int,
        val sharpness: Int,
        val usage: Usage,
        val durationMs: Int,
        val effectId: Int,
        val seq: Long,
    ) {
        val normalizedIntensity: Float get() = (intensity.coerceIn(0, 255)) / 255f
        val normalizedSharpness: Float get() = (sharpness.coerceIn(0, 255)) / 255f
    }

    fun encode(packet: HapticPacket): ByteArray {
        val out = ByteArray(HAPTIC_PACKET_BYTES)
        out[0] = MAGIC[0]
        out[1] = MAGIC[1]
        out[2] = MAGIC[2]
        out[3] = MAGIC[3]
        out[4] = VERSION.toByte()
        out[5] = EVT_HAPTIC.toByte()
        out[6] = ((HAPTIC_PAYLOAD_BYTES ushr 8) and 0xFF).toByte()
        out[7] = (HAPTIC_PAYLOAD_BYTES and 0xFF).toByte()

        val isStop = packet.kind == Kind.STOP
        val intensity = if (isStop) 0 else packet.intensity.coerceIn(0, 255)
        val sharpness = if (isStop) 0 else packet.sharpness.coerceIn(0, 255)
        val duration = if (isStop) 0 else packet.durationMs.coerceIn(0, MAX_DURATION_MS)
        val effect = if (isStop) -1 else packet.effectId.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())

        out[8] = packet.kind.wireCode.toByte()
        out[9] = intensity.toByte()
        out[10] = sharpness.toByte()
        out[11] = packet.usage.wireCode.toByte()
        out[12] = ((duration ushr 8) and 0xFF).toByte()
        out[13] = (duration and 0xFF).toByte()
        out[14] = ((effect ushr 8) and 0xFF).toByte()
        out[15] = (effect and 0xFF).toByte()
        out[16] = ((packet.seq ushr 24) and 0xFFL).toByte()
        out[17] = ((packet.seq ushr 16) and 0xFFL).toByte()
        out[18] = ((packet.seq ushr 8) and 0xFFL).toByte()
        out[19] = (packet.seq and 0xFFL).toByte()
        return out
    }

    fun decode(bytes: ByteArray, offset: Int = 0): HapticPacket? {
        if (offset < 0 || bytes.size - offset < HAPTIC_PACKET_BYTES) return null
        if (bytes[offset] != MAGIC[0] ||
            bytes[offset + 1] != MAGIC[1] ||
            bytes[offset + 2] != MAGIC[2] ||
            bytes[offset + 3] != MAGIC[3]
        ) {
            return null
        }
        val ver = bytes[offset + 4].toInt() and 0xFF
        val type = bytes[offset + 5].toInt() and 0xFF
        val payloadLen = ((bytes[offset + 6].toInt() and 0xFF) shl 8) or (bytes[offset + 7].toInt() and 0xFF)
        if (ver != VERSION || type != EVT_HAPTIC || payloadLen != HAPTIC_PAYLOAD_BYTES) return null

        val kind = Kind.fromWireCode(bytes[offset + 8].toInt() and 0xFF) ?: return null
        val intensity = bytes[offset + 9].toInt() and 0xFF
        val sharpness = bytes[offset + 10].toInt() and 0xFF
        val usage = Usage.fromWireCode(bytes[offset + 11].toInt() and 0xFF)
        val durationMs = ((bytes[offset + 12].toInt() and 0xFF) shl 8) or (bytes[offset + 13].toInt() and 0xFF)
        val effectId = ((bytes[offset + 14].toInt() shl 8) or (bytes[offset + 15].toInt() and 0xFF)).toShort().toInt()
        val seq = ((bytes[offset + 16].toLong() and 0xFFL) shl 24) or
            ((bytes[offset + 17].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 18].toLong() and 0xFFL) shl 8) or
            (bytes[offset + 19].toLong() and 0xFFL)

        return HapticPacket(
            kind = kind,
            intensity = intensity,
            sharpness = sharpness,
            usage = usage,
            durationMs = durationMs,
            effectId = effectId,
            seq = seq,
        )
    }
}
