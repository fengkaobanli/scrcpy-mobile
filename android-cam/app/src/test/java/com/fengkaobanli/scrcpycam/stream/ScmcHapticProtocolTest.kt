package com.fengkaobanli.scrcpycam.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScmcHapticProtocolTest {

    @Test
    fun encodeAndDecode_transientImePacketMatchesExactByteLayout() {
        val packet = ScmcHapticProtocol.HapticPacket(
            kind = ScmcHapticProtocol.Kind.TRANSIENT,
            intensity = 163,
            sharpness = 209,
            usage = ScmcHapticProtocol.Usage.IME,
            durationMs = 10,
            effectId = 110,
            seq = 0x01020304L,
        )

        val raw = ScmcHapticProtocol.encode(packet)
        assertEquals(20, raw.size)
        assertEquals('S'.code.toByte(), raw[0])
        assertEquals('C'.code.toByte(), raw[1])
        assertEquals('M'.code.toByte(), raw[2])
        assertEquals('C'.code.toByte(), raw[3])
        assertEquals(0x01.toByte(), raw[4])
        assertEquals(0x11.toByte(), raw[5])
        assertEquals(0x00.toByte(), raw[6])
        assertEquals(0x0C.toByte(), raw[7])
        assertEquals(0x01.toByte(), raw[8])  // TRANSIENT
        assertEquals(163.toByte(), raw[9])
        assertEquals(209.toByte(), raw[10])
        assertEquals(0x02.toByte(), raw[11]) // IME
        assertEquals(0x00.toByte(), raw[12])
        assertEquals(0x0A.toByte(), raw[13]) // 10ms
        assertEquals(0x00.toByte(), raw[14])
        assertEquals(0x6E.toByte(), raw[15]) // effect 110
        assertEquals(0x01.toByte(), raw[16])
        assertEquals(0x02.toByte(), raw[17])
        assertEquals(0x03.toByte(), raw[18])
        assertEquals(0x04.toByte(), raw[19])

        val decoded = ScmcHapticProtocol.decode(raw)
        assertEquals(packet, decoded)
        assertEquals(163f / 255f, decoded!!.normalizedIntensity, 1e-4f)
        assertEquals(209f / 255f, decoded.normalizedSharpness, 1e-4f)
    }

    @Test
    fun encodeAndDecode_continuousAndStopPacketsClampAndNormalize() {
        val cont = ScmcHapticProtocol.HapticPacket(
            kind = ScmcHapticProtocol.Kind.CONTINUOUS,
            intensity = 255,
            sharpness = 107,
            usage = ScmcHapticProtocol.Usage.NOTIFICATION,
            durationMs = 9999, // clamped to 5000ms
            effectId = -1,
            seq = 0x80000001L, // unsigned uint32 > Int.MAX_VALUE
        )
        val rawCont = ScmcHapticProtocol.encode(cont)
        val decCont = ScmcHapticProtocol.decode(rawCont)!!
        assertEquals(ScmcHapticProtocol.Kind.CONTINUOUS, decCont.kind)
        assertEquals(5000, decCont.durationMs)
        assertEquals(-1, decCont.effectId)
        assertEquals(0xFF.toByte(), rawCont[14])
        assertEquals(0xFF.toByte(), rawCont[15])
        assertEquals(0x80000001L, decCont.seq)

        val stop = ScmcHapticProtocol.HapticPacket(
            kind = ScmcHapticProtocol.Kind.STOP,
            intensity = 123,
            sharpness = 88,
            usage = ScmcHapticProtocol.Usage.UNKNOWN,
            durationMs = 200,
            effectId = 7,
            seq = 5L,
        )
        val decStop = ScmcHapticProtocol.decode(ScmcHapticProtocol.encode(stop))!!
        assertEquals(ScmcHapticProtocol.Kind.STOP, decStop.kind)
        assertEquals(0, decStop.intensity)
        assertEquals(0, decStop.sharpness)
        assertEquals(0, decStop.durationMs)
        assertEquals(-1, decStop.effectId)
        assertEquals(5L, decStop.seq)
    }

    @Test
    fun decode_rejectsBadMagicOrType() {
        val valid = ScmcHapticProtocol.encode(
            ScmcHapticProtocol.HapticPacket(
                kind = ScmcHapticProtocol.Kind.TRANSIENT,
                intensity = 128,
                sharpness = 180,
                usage = ScmcHapticProtocol.Usage.TOUCH,
                durationMs = 15,
                effectId = 0,
                seq = 1L,
            )
        )
        val wrongType = valid.copyOf().apply { this[5] = ScmcHapticProtocol.EVT_CAMERA_STATE.toByte() }
        assertNull(ScmcHapticProtocol.decode(wrongType))

        val badMagic = valid.copyOf().apply { this[0] = 'X'.code.toByte() }
        assertNull(ScmcHapticProtocol.decode(badMagic))
    }
}
