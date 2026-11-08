package site.gwghome.aicontrol.tv

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.crypto.Cipher

class AdbIdentityTest {
    @Test
    fun signsAdbTokenUsingSha1DigestInfo() {
        val identity = AdbIdentity.generate()
        val token = ByteArray(20) { it.toByte() }

        val signature = identity.signToken(token)
        val decoded = Cipher.getInstance("RSA/ECB/NoPadding").run {
            init(Cipher.DECRYPT_MODE, identity.publicKeyForTests())
            doFinal(signature)
        }

        assertEquals(256, signature.size)
        assertEquals(0, decoded[0].toInt())
        assertEquals(1, decoded[1].toInt())
        val separator = decoded.indexOfFirstFrom(2) { it == 0.toByte() }
        assertTrue(separator >= 10)
        assertTrue(decoded.copyOfRange(2, separator).all { it == 0xff.toByte() })
        assertArrayEquals(SHA1_DIGEST_INFO + token, decoded.copyOfRange(separator + 1, decoded.size))
    }

    @Test
    fun emitsAndroidRsaPublicKeyPayload() {
        val identity = AdbIdentity.generate()
        val payload = identity.publicKeyPayload()
        val text = payload.copyOf(payload.size - 1).toString(StandardCharsets.US_ASCII)
        val encoded = text.substringBefore(' ')
        val raw = Base64.getDecoder().decode(encoded)

        assertEquals(0, payload.last().toInt())
        assertEquals("ai-control@android", text.substringAfter(' '))
        assertEquals(524, raw.size)
        assertEquals(64, raw.intLe(0))
        assertEquals(65537, raw.intLe(520))
        val modulusLittleEndian = raw.copyOfRange(8, 264)
        val modulus = BigInteger(1, modulusLittleEndian.reversedArray())
        assertEquals(identity.publicKeyForTests().modulus, modulus)
    }

    @Test
    fun reloadsPersistedPrivateKey() {
        val identity = AdbIdentity.generate()
        val restored = AdbIdentity.fromPrivateKey(identity.encodedPrivateKey)
        val token = ByteArray(20) { (it * 7).toByte() }

        assertArrayEquals(identity.signToken(token), restored.signToken(token))
        assertArrayEquals(identity.publicKeyPayload(), restored.publicKeyPayload())
    }

    private fun ByteArray.indexOfFirstFrom(start: Int, predicate: (Byte) -> Boolean): Int {
        for (index in start until size) if (predicate(this[index])) return index
        return -1
    }

    private fun ByteArray.intLe(offset: Int): Int =
        (this[offset].toInt() and 0xff) or
            ((this[offset + 1].toInt() and 0xff) shl 8) or
            ((this[offset + 2].toInt() and 0xff) shl 16) or
            ((this[offset + 3].toInt() and 0xff) shl 24)

    private companion object {
        val SHA1_DIGEST_INFO = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02,
            0x1a, 0x05, 0x00, 0x04, 0x14,
        )
    }
}
