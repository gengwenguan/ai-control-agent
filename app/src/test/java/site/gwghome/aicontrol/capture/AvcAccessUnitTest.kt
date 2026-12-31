package site.gwghome.aicontrol.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer

class AvcAccessUnitTest {
    @Test
    fun annexBStartCodesArePreserved() {
        // ITU-T H.264 Annex B permits both three-byte and four-byte start codes.
        for (nal in listOf(byteArrayOf(0, 0, 1, 0x65, 9), byteArrayOf(0, 0, 0, 1, 0x41, 8))) {
            assertSame(nal, AvcAccessUnit.annexB(nal))
        }
    }

    @Test
    fun lengthPrefixedAccessUnitPreservesAllNalPayloads() {
        val input = byteArrayOf(0, 0, 0, 2, 0x67, 0x42, 0, 0, 0, 3, 0x68, 8, 9)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0, 0, 1, 0x68, 8, 9),
            AvcAccessUnit.annexB(input))
    }

    @Test
    fun invalidLengthsAndIncompletePayloadAreRejected() {
        for (input in listOf(
            byteArrayOf(0, 0, 0, 0),
            byteArrayOf(-1, -1, -1, -1),
            byteArrayOf(0, 0, 0, 2, 0x65),
            byteArrayOf(0, 0, 0, 2, 0x65, 1, 0),
        )) {
            assertThrows(IllegalArgumentException::class.java) { AvcAccessUnit.annexB(input) }
        }
    }

    @Test
    fun codecUsesActualSpsProfileCompatibilityAndLevel() {
        // RFC 6381 AVC codec identifier: avc1.PPCCLL, not the requested encoder profile.
        assertEquals("avc1.42801f", AvcAccessUnit.codec(
            byteArrayOf(0, 0, 0, 1, 0x67, 0x42, -128, 0x1f)))
        assertEquals("avc1.640028", AvcAccessUnit.codec(
            byteArrayOf(0, 0, 1, 0x68, 1, 2, 3, 0, 0, 1, 0x67, 0x64, 0, 0x28)))
    }

    @Test
    fun missingSpsCannotInventCodecConfiguration() {
        assertThrows(IllegalStateException::class.java) {
            AvcAccessUnit.codec(byteArrayOf(0, 0, 0, 1, 0x68, 0x42, 0, 0x1f))
        }
    }

    @Test
    fun copyAccessUnitHandlesAnnexBWithAndWithoutPrefixWithoutMutatingBuffer() {
        val raw = byteArrayOf(9, 9, 0, 0, 0, 1, 0x65, 1, 2, 3, 7)
        val buf = ByteBuffer.wrap(raw)
        buf.position(2)
        buf.limit(10)

        val nonKey = AvcAccessUnit.copyAccessUnit(buf)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 1, 2, 3), nonKey)
        assertEquals(2, buf.position())
        assertEquals(10, buf.limit())

        val prefix = byteArrayOf(0, 0, 0, 1, 0x67, 0x4d, 0, 0x28)
        val key = AvcAccessUnit.copyAccessUnit(buf, prefix)
        assertArrayEquals(prefix + byteArrayOf(0, 0, 0, 1, 0x65, 1, 2, 3), key)
        assertEquals(2, buf.position())
        assertEquals(10, buf.limit())
    }

    @Test
    fun copyAccessUnitConvertsLengthPrefixedAvccWithPrefix() {
        val avcc = byteArrayOf(0, 0, 0, 2, 0x65, 0x11, 0, 0, 0, 3, 0x41, 0x22, 0x33)
        val buf = ByteBuffer.wrap(avcc)
        val prefix = byteArrayOf(0, 0, 0, 1, 0x67, 0x4d)
        val out = AvcAccessUnit.copyAccessUnit(buf, prefix)
        assertArrayEquals(
            prefix + byteArrayOf(0, 0, 0, 1, 0x65, 0x11, 0, 0, 0, 1, 0x41, 0x22, 0x33),
            out,
        )
        assertEquals(0, buf.position())
        assertEquals(avcc.size, buf.limit())
    }
}
