package site.gwghome.aicontrol

import android.graphics.Bitmap
import android.graphics.Color

/**
 * Pure-Kotlin ISO/IEC 18004 Byte-mode QR Code encoder (Versions 1–4, ECC Level L).
 * Supports up to 78 UTF-8 bytes — covers all LAN IPv4/IPv6 http://...:9080 URLs with zero deps.
 */
internal object QrCodeEncoder {
    data class QrMatrix(val size: Int, val modules: BooleanArray) {
        fun get(x: Int, y: Int): Boolean = modules[y * size + x]
    }

    private data class VersionSpec(
        val version: Int,
        val size: Int,
        val dataCodewords: Int,
        val eccCodewords: Int,
        val maxBytes: Int,
        val alignmentCenter: Int?,
    )

    private val VERSIONS = arrayOf(
        VersionSpec(1, 21, 19, 7, 17, null),
        VersionSpec(2, 25, 34, 10, 32, 18),
        VersionSpec(3, 29, 55, 15, 53, 22),
        VersionSpec(4, 33, 80, 20, 78, 26),
    )

    // Precomputed 15-bit BCH format info for ECC level L (01) and masks 0..7, XORed with 0x5412.
    internal val FORMAT_INFO_L = intArrayOf(
        0x77c4, 0x72f3, 0x7daa, 0x789d, 0x662f, 0x6318, 0x6c41, 0x6976,
    )

    private val GF_EXP = IntArray(512)
    private val GF_LOG = IntArray(256)

    init {
        var value = 1
        for (i in 0 until 255) {
            GF_EXP[i] = value
            GF_LOG[value] = i
            value = value shl 1
            if ((value and 0x100) != 0) value = value xor 0x11d
        }
        for (i in 255 until 512) {
            GF_EXP[i] = GF_EXP[i - 255]
        }
    }

    private fun gfMul(a: Int, b: Int): Int {
        if (a == 0 || b == 0) return 0
        return GF_EXP[GF_LOG[a] + GF_LOG[b]]
    }

    internal fun rsRemainder(data: IntArray, eccCount: Int): IntArray {
        // Build exact monic generator polynomial: prod_{i=0}^{eccCount-1} (x - alpha^i)
        var poly = intArrayOf(1)
        var root = 1
        for (i in 0 until eccCount) {
            val next = IntArray(poly.size + 1)
            for (j in poly.indices) {
                next[j] = next[j] xor poly[j]
                next[j + 1] = next[j + 1] xor gfMul(poly[j], root)
            }
            poly = next
            root = gfMul(root, 2)
        }

        val rem = IntArray(eccCount)
        for (cw in data) {
            val factor = cw xor rem[0]
            System.arraycopy(rem, 1, rem, 0, eccCount - 1)
            rem[eccCount - 1] = 0
            if (factor != 0) {
                for (j in 0 until eccCount) {
                    rem[j] = rem[j] xor gfMul(poly[j + 1], factor)
                }
            }
        }
        return rem
    }

    private fun buildCodewords(bytes: ByteArray, version: VersionSpec): IntArray {
        val dataBits = BooleanArray(version.dataCodewords * 8)
        var pos = 0
        fun appendBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                if (pos < dataBits.size) {
                    dataBits[pos++] = ((value ushr i) and 1) != 0
                }
            }
        }
        // Byte mode indicator (0100) + 8-bit length (valid for versions 1–9).
        appendBits(0b0100, 4)
        appendBits(bytes.size, 8)
        for (b in bytes) {
            appendBits(b.toInt() and 0xff, 8)
        }
        // Terminator (up to 4 zero bits).
        repeat(minOf(4, dataBits.size - pos)) { appendBits(0, 1) }
        // Byte alignment.
        while (pos % 8 != 0) appendBits(0, 1)
        // Pad codewords 0xEC, 0x11 alternating.
        val data = IntArray(version.dataCodewords)
        val byteLen = pos / 8
        for (i in 0 until byteLen) {
            var v = 0
            for (bit in 0 until 8) {
                v = (v shl 1) or if (dataBits[i * 8 + bit]) 1 else 0
            }
            data[i] = v
        }
        var pad = 0xec
        for (i in byteLen until version.dataCodewords) {
            data[i] = pad
            pad = if (pad == 0xec) 0x11 else 0xec
        }
        val ecc = rsRemainder(data, version.eccCodewords)
        return data + ecc
    }

    fun encode(text: String): QrMatrix? {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val spec = VERSIONS.firstOrNull { bytes.size <= it.maxBytes } ?: return null
        val codewords = buildCodewords(bytes, spec)
        val size = spec.size
        val baseModules = BooleanArray(size * size)
        val isFunction = BooleanArray(size * size)

        fun setFunc(x: Int, y: Int, dark: Boolean) {
            if (x in 0 until size && y in 0 until size) {
                val idx = y * size + x
                baseModules[idx] = dark
                isFunction[idx] = true
            }
        }

        fun drawFinder(ox: Int, oy: Int) {
            for (dy in -1..7) {
                for (dx in -1..7) {
                    val x = ox + dx
                    val y = oy + dy
                    val dark = dx in 0..6 && dy in 0..6 && (
                        dx == 0 || dx == 6 || dy == 0 || dy == 6 ||
                            (dx in 2..4 && dy in 2..4)
                        )
                    setFunc(x, y, dark)
                }
            }
        }

        drawFinder(0, 0)
        drawFinder(size - 7, 0)
        drawFinder(0, size - 7)

        spec.alignmentCenter?.let { c ->
            for (dy in -2..2) {
                for (dx in -2..2) {
                    val dark = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1
                    setFunc(c + dx, c + dy, dark)
                }
            }
        }

        for (i in 8 until size - 8) {
            val dark = (i % 2) == 0
            setFunc(i, 6, dark)
            setFunc(6, i, dark)
        }

        // Dark module.
        setFunc(8, size - 8, true)

        // Reserve format information cells.
        for (i in 0..8) {
            if (i != 6) {
                setFunc(i, 8, false)
                setFunc(8, i, false)
            }
        }
        for (i in 0..7) {
            setFunc(size - 1 - i, 8, false)
            if (i < 7) setFunc(8, size - 1 - i, false)
        }

        // Place data + ECC bits in standard 2-column zigzag.
        val totalBits = codewords.size * 8
        var bitIdx = 0
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (vert in 0 until size) {
                for (j in 0..1) {
                    val x = right - j
                    val upward = ((right + 1) and 2) == 0
                    val y = if (upward) size - 1 - vert else vert
                    val idx = y * size + x
                    if (!isFunction[idx] && bitIdx < totalBits) {
                        val cw = codewords[bitIdx ushr 3]
                        val dark = ((cw ushr (7 - (bitIdx and 7))) and 1) != 0
                        baseModules[idx] = dark
                        bitIdx++
                    }
                }
            }
            right -= 2
        }

        var bestPenalty = Int.MAX_VALUE
        var bestModules = baseModules
        for (mask in 0..7) {
            val candidate = baseModules.copyOf()
            for (y in 0 until size) {
                for (x in 0 until size) {
                    val idx = y * size + x
                    if (!isFunction[idx] && shouldInvert(mask, x, y)) {
                        candidate[idx] = !candidate[idx]
                    }
                }
            }
            writeFormatBits(candidate, size, FORMAT_INFO_L[mask])
            val penalty = computePenalty(candidate, size)
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                bestModules = candidate
            }
        }
        return QrMatrix(size, bestModules)
    }

    private fun shouldInvert(mask: Int, x: Int, y: Int): Boolean = when (mask) {
        0 -> (x + y) % 2 == 0
        1 -> y % 2 == 0
        2 -> x % 3 == 0
        3 -> (x + y) % 3 == 0
        4 -> (x / 3 + y / 2) % 2 == 0
        5 -> (x * y) % 2 + (x * y) % 3 == 0
        6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
        7 -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
        else -> false
    }

    private fun writeFormatBits(modules: BooleanArray, size: Int, bits: Int) {
        fun bit(i: Int): Boolean = ((bits ushr i) and 1) != 0
        // Around top-left finder (bit 14 at (0,8) .. bit 0 at (8,0)).
        val topLeftX = intArrayOf(0, 1, 2, 3, 4, 5, 7, 8, 8, 8, 8, 8, 8, 8, 8)
        val topLeftY = intArrayOf(8, 8, 8, 8, 8, 8, 8, 8, 7, 5, 4, 3, 2, 1, 0)
        for (i in 0..14) {
            val dark = bit(14 - i)
            modules[topLeftY[i] * size + topLeftX[i]] = dark
        }
        // Bottom-left vertical strip (bits 14..8) and top-right horizontal strip (bits 7..0).
        for (i in 0..6) {
            modules[(size - 1 - i) * size + 8] = bit(14 - i)
        }
        for (i in 0..7) {
            modules[8 * size + (size - 8 + i)] = bit(7 - i)
        }
    }

    private fun computePenalty(modules: BooleanArray, size: Int): Int {
        var penalty = 0
        // Rule 1: runs of 5+ same-color modules in rows and columns.
        for (y in 0 until size) {
            var run = 1
            var prev = modules[y * size]
            for (x in 1 until size) {
                val cur = modules[y * size + x]
                if (cur == prev) {
                    run++
                    if (run == 5) penalty += 3 else if (run > 5) penalty += 1
                } else {
                    prev = cur
                    run = 1
                }
            }
        }
        for (x in 0 until size) {
            var run = 1
            var prev = modules[x]
            for (y in 1 until size) {
                val cur = modules[y * size + x]
                if (cur == prev) {
                    run++
                    if (run == 5) penalty += 3 else if (run > 5) penalty += 1
                } else {
                    prev = cur
                    run = 1
                }
            }
        }
        // Rule 2: 2x2 blocks of same color.
        for (y in 0 until size - 1) {
            for (x in 0 until size - 1) {
                val c = modules[y * size + x]
                if (c == modules[y * size + x + 1] &&
                    c == modules[(y + 1) * size + x] &&
                    c == modules[(y + 1) * size + x + 1]
                ) {
                    penalty += 3
                }
            }
        }
        // Rule 4: dark module balance.
        var darkCount = 0
        for (m in modules) if (m) darkCount++
        val total = size * size
        val k = kotlin.math.abs(darkCount * 20 - total * 10) / total
        penalty += k * 10
        return penalty
    }

    fun toBitmap(text: String, pixelSize: Int): Bitmap? {
        val matrix = encode(text) ?: return null
        val quiet = 4
        val totalModules = matrix.size + quiet * 2
        val scale = maxOf(1, pixelSize / totalModules)
        val bitmapSize = totalModules * scale
        val pixels = IntArray(bitmapSize * bitmapSize) { Color.WHITE }
        for (y in 0 until matrix.size) {
            for (x in 0 until matrix.size) {
                if (!matrix.get(x, y)) continue
                val startX = (x + quiet) * scale
                val startY = (y + quiet) * scale
                for (dy in 0 until scale) {
                    val rowOffset = (startY + dy) * bitmapSize + startX
                    for (dx in 0 until scale) {
                        pixels[rowOffset + dx] = Color.BLACK
                    }
                }
            }
        }
        return Bitmap.createBitmap(pixels, bitmapSize, bitmapSize, Bitmap.Config.ARGB_8888)
    }
}
