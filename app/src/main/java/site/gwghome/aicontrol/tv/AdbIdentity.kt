package site.gwghome.aicontrol.tv

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPublicKeySpec
import javax.crypto.Cipher

class AdbIdentity private constructor(
    private val privateKey: RSAPrivateCrtKey,
    private val publicKey: RSAPublicKey,
) {
    val encodedPrivateKey: ByteArray
        get() = privateKey.encoded.copyOf()

    fun signToken(token: ByteArray): ByteArray {
        require(token.size == SHA1_SIZE) { "ADB authentication token must be 20 bytes" }
        val digestInfo = SHA1_DIGEST_INFO + token
        val paddingLength = RSA_BYTES - digestInfo.size - 3
        require(paddingLength >= 8)
        val block = ByteArray(RSA_BYTES)
        block[0] = 0
        block[1] = 1
        block.fill(0xff.toByte(), 2, 2 + paddingLength)
        block[2 + paddingLength] = 0
        digestInfo.copyInto(block, 3 + paddingLength)
        return Cipher.getInstance("RSA/ECB/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, privateKey)
            doFinal(block)
        }
    }

    fun publicKeyPayload(): ByteArray {
        val raw = ByteArrayOutputStream(ANDROID_PUBLIC_KEY_BYTES)
        raw.writeLittleEndian(ANDROID_RSA_WORDS.toLong())
        val modulus = publicKey.modulus
        val modulusBase = BigInteger.ONE.shiftLeft(32)
        val lowWord = modulus.and(modulusBase.subtract(BigInteger.ONE))
        val n0Inverse = modulusBase.subtract(lowWord.modInverse(modulusBase)).and(modulusBase.subtract(BigInteger.ONE))
        raw.writeLittleEndian(n0Inverse.toLong())
        raw.write(modulus.toFixedLittleEndian(RSA_BYTES))
        raw.write(BigInteger.ONE.shiftLeft(RSA_BITS * 2).mod(modulus).toFixedLittleEndian(RSA_BYTES))
        raw.writeLittleEndian(publicKey.publicExponent.toLong())

        check(raw.size() == ANDROID_PUBLIC_KEY_BYTES)
        val encoded = Base64Codec.encode(raw.toByteArray()).toByteArray(StandardCharsets.US_ASCII)
        return encoded + PUBLIC_KEY_COMMENT.toByteArray(StandardCharsets.US_ASCII) + byteArrayOf(0)
    }

    internal fun publicKeyForTests(): RSAPublicKey = publicKey

    companion object {
        fun generate(): AdbIdentity {
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(RSA_BITS) }.generateKeyPair()
            return AdbIdentity(pair.private as RSAPrivateCrtKey, pair.public as RSAPublicKey)
        }

        fun fromPrivateKey(encoded: ByteArray): AdbIdentity {
            val factory = KeyFactory.getInstance("RSA")
            val privateKey = factory.generatePrivate(PKCS8EncodedKeySpec(encoded)) as RSAPrivateCrtKey
            require(privateKey.modulus.bitLength() == RSA_BITS) { "ADB key must be RSA-2048" }
            val publicKey = factory.generatePublic(
                RSAPublicKeySpec(privateKey.modulus, privateKey.publicExponent),
            ) as RSAPublicKey
            return AdbIdentity(privateKey, publicKey)
        }

        private const val RSA_BITS = 2048
        private const val RSA_BYTES = RSA_BITS / 8
        private const val ANDROID_RSA_WORDS = RSA_BITS / 32
        private const val ANDROID_PUBLIC_KEY_BYTES = 4 + 4 + RSA_BYTES + RSA_BYTES + 4
        private const val SHA1_SIZE = 20
        private const val PUBLIC_KEY_COMMENT = " ai-control@android"
        private val SHA1_DIGEST_INFO = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02,
            0x1a, 0x05, 0x00, 0x04, 0x14,
        )
    }
}

private fun ByteArrayOutputStream.writeLittleEndian(value: Long) {
    repeat(4) { write((value ushr (it * 8)).toInt() and 0xff) }
}

private fun BigInteger.toFixedLittleEndian(size: Int): ByteArray {
    val bigEndian = toByteArray().let {
        if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it
    }
    require(bigEndian.size <= size)
    return ByteArray(size).also { output ->
        bigEndian.indices.forEach { index ->
            output[index] = bigEndian[bigEndian.lastIndex - index]
        }
    }
}

private object Base64Codec {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun encode(input: ByteArray): String {
        val output = StringBuilder((input.size + 2) / 3 * 4)
        var offset = 0
        while (offset < input.size) {
            val remaining = input.size - offset
            val first = input[offset].toInt() and 0xff
            val second = if (remaining > 1) input[offset + 1].toInt() and 0xff else 0
            val third = if (remaining > 2) input[offset + 2].toInt() and 0xff else 0
            val value = (first shl 16) or (second shl 8) or third
            output.append(ALPHABET[(value ushr 18) and 0x3f])
            output.append(ALPHABET[(value ushr 12) and 0x3f])
            output.append(if (remaining > 1) ALPHABET[(value ushr 6) and 0x3f] else '=')
            output.append(if (remaining > 2) ALPHABET[value and 0x3f] else '=')
            offset += 3
        }
        return output.toString()
    }
}
