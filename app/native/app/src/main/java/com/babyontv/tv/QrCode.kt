package com.babyontv.tv

import android.graphics.Bitmap
import android.graphics.Color

/**
 * 零依赖纯 Kotlin ISO/IEC 18004 QR Code Model 2 生成器（支持 Version 1–10，纠错 L/M，UTF-8 Byte 模式）。
 * 用于原生电视端家长验证页直接渲染清晰二维码，无需引入 ZXing 或启动 WebView。
 */
object QrCode {
    private val EXP = IntArray(512)
    private val LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            EXP[i] = x
            LOG[x] = i
            x = x shl 1
            if ((x and 0x100) != 0) x = x xor 0x11d
        }
        for (i in 255 until 512) EXP[i] = EXP[i - 255]
    }

    private fun gmul(a: Int, b: Int): Int = if (a == 0 || b == 0) 0 else EXP[LOG[a] + LOG[b]]

    // ISO/IEC 18004 Table 9 (L): [count1, total1, data1, ...]
    private val RS_L = arrayOf(
        intArrayOf(),
        intArrayOf(1, 26, 19),
        intArrayOf(1, 44, 34),
        intArrayOf(1, 70, 55),
        intArrayOf(1, 100, 80),
        intArrayOf(1, 134, 108),
        intArrayOf(2, 86, 68),
        intArrayOf(2, 98, 78),
        intArrayOf(2, 121, 97),
        intArrayOf(2, 146, 116),
        intArrayOf(2, 86, 68, 2, 87, 69)
    )

    private val ALIGN_POS = arrayOf(
        intArrayOf(),
        intArrayOf(),
        intArrayOf(6, 18),
        intArrayOf(6, 22),
        intArrayOf(6, 26),
        intArrayOf(6, 30),
        intArrayOf(6, 34),
        intArrayOf(6, 22, 38),
        intArrayOf(6, 24, 42),
        intArrayOf(6, 26, 46),
        intArrayOf(6, 28, 50)
    )

    private val VERSION_INFO = mapOf(7 to 0x07c94, 8 to 0x085bc, 9 to 0x09a99, 10 to 0x0a4d3)

    private data class BlockSpec(val total: Int, val data: Int, val ec: Int)

    private fun expandBlocks(spec: IntArray): List<BlockSpec> {
        val list = ArrayList<BlockSpec>()
        var i = 0
        while (i < spec.size) {
            val count = spec[i]; val total = spec[i + 1]; val data = spec[i + 2]
            repeat(count) { list.add(BlockSpec(total, data, total - data)) }
            i += 3
        }
        return list
    }

    private fun chooseVersion(byteLen: Int): Int {
        for (v in 1..10) {
            val totalData = expandBlocks(RS_L[v]).sumOf { it.data }
            val countBits = if (v <= 9) 8 else 16
            if (4 + countBits + byteLen * 8 <= totalData * 8) return v
        }
        throw IllegalArgumentException("QR data too long")
    }

    private fun rsGenerator(degree: Int): IntArray {
        var poly = intArrayOf(1)
        for (i in 0 until degree) {
            val next = IntArray(poly.size + 1)
            for (j in poly.indices) {
                next[j] = next[j] xor poly[j]
                next[j + 1] = next[j + 1] xor gmul(poly[j], EXP[i])
            }
            poly = next
        }
        return poly
    }

    private fun rsRemainder(data: IntArray, ecLen: Int): IntArray {
        val gen = rsGenerator(ecLen)
        val work = IntArray(data.size + ecLen)
        System.arraycopy(data, 0, work, 0, data.size)
        for (i in data.indices) {
            val factor = work[i]
            if (factor != 0) {
                for (j in 1 until gen.size) work[i + j] = work[i + j] xor gmul(gen[j], factor)
            }
        }
        return work.copyOfRange(data.size, work.size)
    }

    private fun encodeData(bytes: ByteArray): Pair<Int, IntArray> {
        val version = chooseVersion(bytes.size)
        val blocks = expandBlocks(RS_L[version])
        val totalData = blocks.sumOf { it.data }
        val maxBits = totalData * 8
        val bits = ArrayList<Int>(maxBits)
        fun pushBits(value: Int, len: Int) {
            for (b in len - 1 downTo 0) bits.add((value shr b) and 1)
        }
        pushBits(4, 4) // Byte mode
        pushBits(bytes.size, if (version <= 9) 8 else 16)
        for (b in bytes) pushBits(b.toInt() and 0xff, 8)
        repeat(minOf(4, maxBits - bits.size)) { bits.add(0) }
        while (bits.size % 8 != 0) bits.add(0)
        var padIdx = 0
        while (bits.size < maxBits) {
            pushBits(if (padIdx % 2 == 0) 0xec else 0x11, 8)
            padIdx++
        }
        val dataCodewords = IntArray(totalData) { i ->
            var cw = 0
            for (k in 0 until 8) cw = (cw shl 1) or bits[i * 8 + k]
            cw
        }
        var offset = 0
        val dataBlocks = ArrayList<IntArray>()
        val ecBlocks = ArrayList<IntArray>()
        var maxDataLen = 0
        var maxEcLen = 0
        for (b in blocks) {
            val d = dataCodewords.copyOfRange(offset, offset + b.data)
            offset += b.data
            val ec = rsRemainder(d, b.ec)
            dataBlocks.add(d)
            ecBlocks.add(ec)
            if (d.size > maxDataLen) maxDataLen = d.size
            if (ec.size > maxEcLen) maxEcLen = ec.size
        }
        val out = ArrayList<Int>()
        for (i in 0 until maxDataLen) for (db in dataBlocks) if (i < db.size) out.add(db[i])
        for (i in 0 until maxEcLen) for (eb in ecBlocks) if (i < eb.size) out.add(eb[i])
        return version to out.toIntArray()
    }

    private fun maskBit(mask: Int, r: Int, c: Int): Boolean = when (mask) {
        0 -> (r + c) % 2 == 0
        1 -> r % 2 == 0
        2 -> c % 3 == 0
        3 -> (r + c) % 3 == 0
        4 -> ((r / 2) + (c / 3)) % 2 == 0
        5 -> ((r * c) % 2) + ((r * c) % 3) == 0
        6 -> (((r * c) % 2) + ((r * c) % 3)) % 2 == 0
        7 -> (((r + c) % 2) + ((r * c) % 3)) % 2 == 0
        else -> false
    }

    private fun computeFormatBits(mask: Int): Int {
        val data = (1 shl 3) or mask // Level L = 01
        var rem = data
        repeat(10) { rem = (rem shl 1) xor ((rem shr 9) * 0x537) }
        return ((data shl 10) or rem) xor 0x5412
    }

    private fun buildMatrix(version: Int, codewords: IntArray, mask: Int): Array<BooleanArray> {
        val size = version * 4 + 17
        val m = Array(size) { BooleanArray(size) }
        val isFunc = Array(size) { BooleanArray(size) }
        fun setFunc(r: Int, c: Int, dark: Boolean) { m[r][c] = dark; isFunc[r][c] = true }

        fun drawFinder(r0: Int, c0: Int) {
            for (dr in -1..7) for (dc in -1..7) {
                val rr = r0 + dr; val cc = c0 + dc
                if (rr !in 0 until size || cc !in 0 until size) continue
                val inBox = dr in 0..6 && dc in 0..6
                val ring = maxOf(kotlin.math.abs(dr - 3), kotlin.math.abs(dc - 3))
                setFunc(rr, cc, inBox && ring != 2)
            }
        }
        drawFinder(0, 0); drawFinder(0, size - 7); drawFinder(size - 7, 0)

        for (i in 8 until size - 8) {
            setFunc(6, i, i % 2 == 0)
            setFunc(i, 6, i % 2 == 0)
        }

        val pos = ALIGN_POS[version]
        for (ar in pos) for (ac in pos) {
            if (isFunc[ar][ac]) continue
            for (dr in -2..2) for (dc in -2..2) {
                setFunc(ar + dr, ac + dc, maxOf(kotlin.math.abs(dr), kotlin.math.abs(dc)) != 1)
            }
        }

        val fmt = computeFormatBits(mask)
        for (i in 0..5) setFunc(8, i, ((fmt shr (14 - i)) and 1) == 1)
        setFunc(8, 7, ((fmt shr 8) and 1) == 1)
        setFunc(8, 8, ((fmt shr 7) and 1) == 1)
        setFunc(7, 8, ((fmt shr 6) and 1) == 1)
        for (i in 0..5) setFunc(5 - i, 8, ((fmt shr (5 - i)) and 1) == 1)
        for (i in 0..6) setFunc(size - 1 - i, 8, ((fmt shr (14 - i)) and 1) == 1)
        for (i in 0..7) setFunc(8, size - 8 + i, ((fmt shr (7 - i)) and 1) == 1)
        setFunc(size - 8, 8, true)

        if (version >= 7) {
            val vi = VERSION_INFO[version] ?: 0
            for (i in 0 until 18) {
                val dark = ((vi shr i) and 1) == 1
                val vr = i / 3; val vc = size - 11 + (i % 3)
                setFunc(vr, vc, dark); setFunc(vc, vr, dark)
            }
        }

        var bitIdx = 0
        val totalBits = codewords.size * 8
        var upward = true
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (step in 0 until size) {
                val row = if (upward) size - 1 - step else step
                for (dx in 0..1) {
                    val col = right - dx
                    if (isFunc[row][col]) continue
                    var bit = false
                    if (bitIdx < totalBits) {
                        bit = ((codewords[bitIdx shr 3] shr (7 - (bitIdx and 7))) and 1) == 1
                        bitIdx++
                    }
                    if (maskBit(mask, row, col)) bit = !bit
                    m[row][col] = bit
                }
            }
            upward = !upward
            right -= 2
        }
        return m
    }

    private fun penalty(m: Array<BooleanArray>): Int {
        val s = m.size
        var score = 0
        for (r in 0 until s) {
            var run = 1
            for (c in 1 until s) {
                if (m[r][c] == m[r][c - 1]) { run++; if (run == 5) score += 3 else if (run > 5) score += 1 }
                else run = 1
            }
        }
        for (c in 0 until s) {
            var run = 1
            for (r in 1 until s) {
                if (m[r][c] == m[r - 1][c]) { run++; if (run == 5) score += 3 else if (run > 5) score += 1 }
                else run = 1
            }
        }
        for (r in 0 until s - 1) for (c in 0 until s - 1) {
            val v = m[r][c]
            if (v == m[r][c + 1] && v == m[r + 1][c] && v == m[r + 1][c + 1]) score += 3
        }
        var dark = 0
        for (r in 0 until s) for (c in 0 until s) if (m[r][c]) dark++
        score += (kotlin.math.abs((dark * 100 / (s * s)) - 50) / 5) * 10
        return score
    }

    fun bitmap(text: String, cellPx: Int = 8, margin: Int = 4): Bitmap {
        val (version, codewords) = encodeData(text.toByteArray(Charsets.UTF_8))
        var best: Array<BooleanArray>? = null
        var bestScore = Int.MAX_VALUE
        for (mask in 0..7) {
            val cand = buildMatrix(version, codewords, mask)
            val sc = penalty(cand)
            if (sc < bestScore) { bestScore = sc; best = cand }
        }
        val m = best!!
        val size = m.size
        val total = (size + margin * 2) * cellPx
        val pixels = IntArray(total * total) { Color.WHITE }
        for (y in 0 until size) {
            for (x in 0 until size) {
                if (!m[y][x]) continue
                val py0 = (y + margin) * cellPx
                val px0 = (x + margin) * cellPx
                for (dy in 0 until cellPx) {
                    val rowStart = (py0 + dy) * total + px0
                    for (dx in 0 until cellPx) pixels[rowStart + dx] = Color.BLACK
                }
            }
        }
        return Bitmap.createBitmap(pixels, total, total, Bitmap.Config.ARGB_8888)
    }
}
