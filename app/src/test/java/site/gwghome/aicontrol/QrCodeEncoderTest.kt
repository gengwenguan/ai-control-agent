package site.gwghome.aicontrol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QrCodeEncoderTest {
    private val gfExp = IntArray(512).also { exp ->
        var v = 1
        for (i in 0 until 255) {
            exp[i] = v
            v = v shl 1
            if ((v and 0x100) != 0) v = v xor 0x11d
        }
        for (i in 255 until 512) exp[i] = exp[i - 255]
    }
    private val gfLog = IntArray(256).also { log ->
        for (i in 0 until 255) log[gfExp[i]] = i
    }

    private fun gfMul(a: Int, b: Int): Int =
        if (a == 0 || b == 0) 0 else gfExp[gfLog[a] + gfLog[b]]

    private fun evalPolyAt(coeffs: IntArray, x: Int): Int {
        var acc = 0
        for (c in coeffs) {
            acc = gfMul(acc, x) xor c
        }
        return acc
    }

    @Test
    fun selectsCorrectVersionsAndRejectsOverflow() {
        assertEquals(21, QrCodeEncoder.encode("http://10.0.0.2:9")?.size)
        assertEquals(25, QrCodeEncoder.encode("http://192.168.1.50:9080")?.size)
        assertEquals(29, QrCodeEncoder.encode("http://[2001:db8::1234:5678]:9080/a")?.size)
        assertEquals(33, QrCodeEncoder.encode("a".repeat(78))?.size)
        assertNull(QrCodeEncoder.encode("a".repeat(79)))
    }

    @Test
    fun placesFinderTimingDarkModuleAndSymmetricFormatBits() {
        val qr = assertNotNullAndReturn(QrCodeEncoder.encode("http://192.168.1.50:9080"))
        val size = qr.size
        // Top-left, top-right, bottom-left finder corners and centers.
        for ((ox, oy) in listOf(0 to 0, size - 7 to 0, 0 to size - 7)) {
            assertTrue(qr.get(ox, oy))
            assertTrue(qr.get(ox + 6, oy))
            assertTrue(qr.get(ox, oy + 6))
            assertTrue(qr.get(ox + 6, oy + 6))
            assertFalse(qr.get(ox + 1, oy + 1))
            assertTrue(qr.get(ox + 3, oy + 3))
        }
        // Timing patterns.
        for (i in 8 until size - 8) {
            assertEquals((i % 2) == 0, qr.get(i, 6))
            assertEquals((i % 2) == 0, qr.get(6, i))
        }
        // Dark module.
        assertTrue(qr.get(8, size - 8))

        // Format info bits written to both locations match and correspond to a valid ECC-L mask.
        val topLeftX = intArrayOf(0, 1, 2, 3, 4, 5, 7, 8, 8, 8, 8, 8, 8, 8, 8)
        val topLeftY = intArrayOf(8, 8, 8, 8, 8, 8, 8, 8, 7, 5, 4, 3, 2, 1, 0)
        var fmtA = 0
        for (i in 0..14) {
            fmtA = (fmtA shl 1) or if (qr.get(topLeftX[i], topLeftY[i])) 1 else 0
        }
        var fmtB = 0
        for (i in 0..6) {
            fmtB = (fmtB shl 1) or if (qr.get(8, size - 1 - i)) 1 else 0
        }
        for (i in 0..7) {
            fmtB = (fmtB shl 1) or if (qr.get(size - 8 + i, 8)) 1 else 0
        }
        assertEquals(fmtA, fmtB)
        assertTrue(QrCodeEncoder.FORMAT_INFO_L.contains(fmtA))
    }

    @Test
    fun reedSolomonCodewordsEvaluateToZeroAtAllGeneratorRoots() {
        val data = "http://1.2.3.4:9".toByteArray(Charsets.UTF_8)
        val padded = IntArray(19)
        // Verify rsRemainder directly with 7 ECC codewords (V1-L).
        for (i in data.indices) padded[i] = data[i].toInt() and 0xff
        val ecc = QrCodeEncoder.rsRemainder(padded, 7)
        val full = padded + ecc
        var root = 1
        for (i in 0 until 7) {
            assertEquals("root alpha^$i", 0, evalPolyAt(full, root))
            root = gfMul(root, 2)
        }
    }

    private fun <T> assertNotNullAndReturn(value: T?): T {
        assertNotNull(value)
        return value!!
    }
}
