package com.fengkaobanli.scrcpycam.stream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream

class ScamProtocolTest {

    @Test
    fun encodeAndParseHeader_bigEndianFieldsExact() {
        val header = ScamProtocol.ScamHeader(
            version = 1,
            codec = ScamProtocol.CODEC_H264,
            flags = ScamProtocol.FLAG_KEYFRAME or ScamProtocol.FLAG_MIRROR_HORIZONTAL,
            rotationQuarters = 3,
            width = 1920,
            height = 1080,
            ptsMs = 0x9A8B_7C6DL, // > Int.MAX_VALUE to verify unsigned uint32 handling
            payloadLen = 65537,
        )

        val raw = ScamProtocol.encodeHeader(header)
        assertEquals(20, raw.size)

        // Exact byte-level verification matching iOS SCAM v1 wire spec
        assertEquals('S'.code.toByte(), raw[0])
        assertEquals('C'.code.toByte(), raw[1])
        assertEquals('A'.code.toByte(), raw[2])
        assertEquals('M'.code.toByte(), raw[3])
        assertEquals(0x01.toByte(), raw[4])
        assertEquals(0x01.toByte(), raw[5])
        assertEquals(0x05.toByte(), raw[6]) // keyframe | mirror
        assertEquals(0x03.toByte(), raw[7]) // 270°
        // 1920 = 0x0780
        assertEquals(0x07.toByte(), raw[8])
        assertEquals(0x80.toByte(), raw[9])
        // 1080 = 0x0438
        assertEquals(0x04.toByte(), raw[10])
        assertEquals(0x38.toByte(), raw[11])
        // pts_ms = 0x9A8B7C6D
        assertEquals(0x9A.toByte(), raw[12])
        assertEquals(0x8B.toByte(), raw[13])
        assertEquals(0x7C.toByte(), raw[14])
        assertEquals(0x6D.toByte(), raw[15])
        // payload_len = 0x00010001
        assertEquals(0x00.toByte(), raw[16])
        assertEquals(0x01.toByte(), raw[17])
        assertEquals(0x00.toByte(), raw[18])
        assertEquals(0x01.toByte(), raw[19])

        val parsed = ScamProtocol.parseHeader(raw)
        assertEquals(header, parsed)
        assertTrue(parsed.isKeyframe)
        assertFalse(parsed.isConfig)
        assertTrue(parsed.mirrorHorizontal)
        assertEquals(270, parsed.rotationDegrees)
    }

    @Test
    fun readPacket_handlesExtremeTcpFragmentationAcrossMultiplePackets() {
        val p1 = ScamProtocol.ScamPacket(
            header = ScamProtocol.ScamHeader(
                codec = ScamProtocol.CODEC_JPEG,
                flags = ScamProtocol.FLAG_KEYFRAME,
                rotationQuarters = 1,
                width = 1280,
                height = 720,
                ptsMs = 12345L,
                payloadLen = 17,
            ),
            payload = ByteArray(17) { (it * 13 + 7).toByte() },
        )
        val p2 = ScamProtocol.ScamPacket(
            header = ScamProtocol.ScamHeader(
                codec = ScamProtocol.CODEC_HEARTBEAT,
                flags = 0,
                rotationQuarters = 0,
                width = 0,
                height = 0,
                ptsMs = 13000L,
                payloadLen = 0,
            ),
            payload = ByteArray(0),
        )
        val p3 = ScamProtocol.ScamPacket(
            header = ScamProtocol.ScamHeader(
                codec = ScamProtocol.CODEC_H264,
                flags = ScamProtocol.FLAG_CONFIG or ScamProtocol.FLAG_KEYFRAME,
                rotationQuarters = 2,
                width = 640,
                height = 480,
                ptsMs = 13033L,
                payloadLen = 1024,
            ),
            payload = ByteArray(1024) { (it and 0xFF).toByte() },
        )

        val baos = ByteArrayOutputStream()
        ScamProtocol.writePacket(baos, p1)
        ScamProtocol.writePacket(baos, p2)
        ScamProtocol.writePacket(baos, p3)

        // Wrap in a stream that yields only 1..5 bytes per read() call
        val fragmented = FragmentedInputStream(baos.toByteArray(), maxChunk = 3)
        val r1 = ScamProtocol.readPacket(fragmented)
        val r2 = ScamProtocol.readPacket(fragmented)
        val r3 = ScamProtocol.readPacket(fragmented)
        val r4 = ScamProtocol.readPacket(fragmented)

        assertEquals(p1, r1)
        assertEquals(p2, r2)
        assertEquals(p3, r3)
        assertNull(r4)
    }

    @Test(expected = ScamProtocol.ProtocolException.InvalidMagic::class)
    fun parseHeader_rejectsInvalidMagic() {
        val raw = ScamProtocol.encodeHeader(
            ScamProtocol.ScamHeader(codec = ScamProtocol.CODEC_HEARTBEAT)
        )
        raw[0] = 'X'.code.toByte()
        ScamProtocol.parseHeader(raw)
    }

    @Test(expected = ScamProtocol.ProtocolException.UnsupportedVersion::class)
    fun parseHeader_rejectsUnsupportedVersion() {
        val raw = ScamProtocol.encodeHeader(
            ScamProtocol.ScamHeader(codec = ScamProtocol.CODEC_HEARTBEAT)
        )
        raw[4] = 0x02
        ScamProtocol.parseHeader(raw)
    }

    @Test(expected = ScamProtocol.ProtocolException.UnsupportedCodec::class)
    fun parseHeader_rejectsUnknownCodec() {
        val raw = ScamProtocol.encodeHeader(
            ScamProtocol.ScamHeader(codec = ScamProtocol.CODEC_HEARTBEAT)
        )
        raw[5] = 0x09
        ScamProtocol.parseHeader(raw)
    }

    @Test
    fun parseHeader_rejectsPayloadOver16MiBAndUint32Overflow() {
        assertEquals(16 * 1024 * 1024, ScamProtocol.MAX_PAYLOAD_LEN)

        // Exact 16 MiB H.264 payload must be accepted
        val maxAllowed = ScamProtocol.encodeHeader(
            ScamProtocol.ScamHeader(
                codec = ScamProtocol.CODEC_H264,
                width = 1920,
                height = 1080,
                payloadLen = ScamProtocol.MAX_PAYLOAD_LEN,
            )
        )
        assertEquals(ScamProtocol.MAX_PAYLOAD_LEN, ScamProtocol.parseHeader(maxAllowed).payloadLen)

        val base = ScamProtocol.encodeHeader(
            ScamProtocol.ScamHeader(codec = ScamProtocol.CODEC_JPEG)
        )

        // 16_777_217 (1 byte over limit)
        val overByOne = base.copyOf()
        val len1 = ScamProtocol.MAX_PAYLOAD_LEN + 1
        overByOne[16] = ((len1 ushr 24) and 0xFF).toByte()
        overByOne[17] = ((len1 ushr 16) and 0xFF).toByte()
        overByOne[18] = ((len1 ushr 8) and 0xFF).toByte()
        overByOne[19] = (len1 and 0xFF).toByte()
        try {
            ScamProtocol.parseHeader(overByOne)
            fail("Expected PayloadTooLarge for MAX_PAYLOAD_LEN + 1")
        } catch (_: ScamProtocol.ProtocolException.PayloadTooLarge) {
            // expected
        }

        // 0xFFFFFFFF (unsigned uint32 max — would be negative if parsed as signed int)
        val maxUint32 = base.copyOf()
        maxUint32[16] = 0xFF.toByte()
        maxUint32[17] = 0xFF.toByte()
        maxUint32[18] = 0xFF.toByte()
        maxUint32[19] = 0xFF.toByte()
        try {
            ScamProtocol.parseHeader(maxUint32)
            fail("Expected PayloadTooLarge for 0xFFFFFFFF")
        } catch (_: ScamProtocol.ProtocolException.PayloadTooLarge) {
            // expected
        }
    }

    @Test
    fun encodeAndParseHeader_h265CodecExact() {
        val header = ScamProtocol.ScamHeader(
            version = 1,
            codec = ScamProtocol.CODEC_H265,
            flags = ScamProtocol.FLAG_KEYFRAME or ScamProtocol.FLAG_CONFIG,
            rotationQuarters = 1,
            width = 1920,
            height = 1080,
            ptsMs = 54321L,
            payloadLen = 4096,
        )
        val raw = ScamProtocol.encodeHeader(header)
        assertEquals(0x04.toByte(), raw[5])
        val parsed = ScamProtocol.parseHeader(raw)
        assertEquals(header, parsed)
        assertEquals("H.265", parsed.codecDisplayName())
        assertTrue(parsed.isKeyframe)
        assertTrue(parsed.isConfig)
        assertEquals(90, parsed.rotationDegrees)
    }

    @Test
    fun encodeAndParseHeader_rawNv12CodecExact() {
        val header720p = ScamProtocol.ScamHeader(
            version = 1,
            codec = ScamProtocol.CODEC_RAW_NV12,
            flags = ScamProtocol.FLAG_KEYFRAME or ScamProtocol.FLAG_MIRROR_HORIZONTAL,
            rotationQuarters = 1,
            width = 1280,
            height = 720,
            ptsMs = 42_000L,
            payloadLen = 1280 * 720 * 3 / 2,
        )
        val raw = ScamProtocol.encodeHeader(header720p)
        assertEquals(0x03.toByte(), raw[5])
        val parsed = ScamProtocol.parseHeader(raw)
        assertEquals(header720p, parsed)
        assertEquals("RAW NV12", parsed.codecDisplayName())
        assertTrue(parsed.mirrorHorizontal)
        assertEquals(90, parsed.rotationDegrees)

        // 1080p RAW NV12 (3,110,400 bytes) must also parse cleanly
        val header1080p = ScamProtocol.ScamHeader(
            codec = ScamProtocol.CODEC_RAW_NV12,
            width = 1920,
            height = 1080,
            payloadLen = 1920 * 1080 * 3 / 2,
        )
        assertEquals(header1080p, ScamProtocol.parseHeader(ScamProtocol.encodeHeader(header1080p)))
    }

    @Test
    fun parseHeader_rejectsInvalidRawNv12DimensionsOrLength() {
        // Odd width
        val oddDims = ScamProtocol.encodeHeader(
            ScamProtocol.ScamHeader(
                codec = ScamProtocol.CODEC_RAW_NV12,
                width = 641,
                height = 480,
                payloadLen = 641 * 480 * 3 / 2,
            )
        )
        try {
            ScamProtocol.parseHeader(oddDims)
            fail("Expected InvalidHeader for odd RAW NV12 width")
        } catch (_: ScamProtocol.ProtocolException.InvalidHeader) {
            // expected
        }

        // Mismatched payloadLen
        val badLen = ScamProtocol.encodeHeader(
            ScamProtocol.ScamHeader(
                codec = ScamProtocol.CODEC_RAW_NV12,
                width = 1280,
                height = 720,
                payloadLen = 1280 * 720 * 3 / 2 - 2,
            )
        )
        try {
            ScamProtocol.parseHeader(badLen)
            fail("Expected InvalidHeader for mismatched RAW NV12 payloadLen")
        } catch (_: ScamProtocol.ProtocolException.InvalidHeader) {
            // expected
        }
    }

    @Test(expected = EOFException::class)
    fun readPacket_throwsOnTruncatedPayload() {
        val hdr = ScamProtocol.encodeHeader(
            ScamProtocol.ScamHeader(
                codec = ScamProtocol.CODEC_JPEG,
                width = 100,
                height = 100,
                payloadLen = 50,
            )
        )
        val truncated = ByteArray(hdr.size + 10)
        System.arraycopy(hdr, 0, truncated, 0, hdr.size)
        ScamProtocol.readPacket(ByteArrayInputStream(truncated))
    }

    @Test
    fun h264NalUnitSplitter_handles3And4ByteStartCodes() {
        val decoder = H264Decoder()
        val sps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E)
        val pps = byteArrayOf(0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C)
        val idr = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
        val combined = sps + pps + idr

        val units = decoder.splitAnnexBNalUnits(combined)
        assertEquals(3, units.size)
        assertArrayEquals(sps, units[0])
        assertArrayEquals(pps, units[1])
        assertArrayEquals(idr, units[2])
    }

    private class FragmentedInputStream(
        private val data: ByteArray,
        private val maxChunk: Int,
    ) : InputStream() {
        private var pos = 0

        override fun read(): Int {
            return if (pos < data.size) (data[pos++].toInt() and 0xFF) else -1
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= data.size) return -1
            val toRead = minOf(len, maxChunk, data.size - pos)
            System.arraycopy(data, pos, b, off, toRead)
            pos += toRead
            return toRead
        }
    }
}
