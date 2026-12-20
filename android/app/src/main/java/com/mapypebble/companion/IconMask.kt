package com.mapypebble.companion

import kotlin.math.abs

/** 1-bit icon in the watch wire format: rows of ceil(w/8) bytes, MSB = leftmost pixel. */
class IconData(val w: Int, val h: Int, val bytes: ByteArray) {
    val hash: Int = bytes.contentHashCode() * 31 + w
    fun get(x: Int, y: Int): Boolean = bytes[y * ((w + 7) / 8) + (x shr 3)].toInt() and (0x80 shr (x and 7)) != 0
}

/** Turns an arbitrary ARGB icon into a 1-bit arrow. Pure Kotlin, unit testable. */
object IconMask {
    private fun lum(c: Int) = (((c shr 16) and 255) * 299 + ((c shr 8) and 255) * 587 + (c and 255) * 114) / 1000

    /** Otsu threshold over the luminance of the selected pixels; returns threshold and class means. */
    private fun otsu(lums: IntArray, sel: BooleanArray): Triple<Int, Double, Double> {
        val hist = IntArray(256)
        var n = 0
        for (i in lums.indices) if (sel[i]) { hist[lums[i]]++; n++ }
        if (n == 0) return Triple(128, 0.0, 0.0)
        var sumAll = 0.0
        for (i in 0..255) sumAll += i * hist[i].toDouble()
        var wB = 0.0; var sumB = 0.0; var bestVar = -1.0
        var best = Triple(128, 0.0, 0.0)
        for (t in 0..254) {
            wB += hist[t]; if (wB == 0.0) continue
            val wF = n - wB; if (wF == 0.0) break
            sumB += t * hist[t].toDouble()
            val mB = sumB / wB; val mF = (sumAll - sumB) / wF
            val v = wB * wF * (mB - mF) * (mB - mF)
            if (v > bestVar) { bestVar = v; best = Triple(t, mB, mF) }
        }
        return best
    }

    /** Foreground (arrow) mask of an ARGB image. */
    fun foreground(argb: IntArray, w: Int, h: Int): BooleanArray {
        val n = w * h
        val opaque = BooleanArray(n) { (argb[it] ushr 24) >= 128 }
        val lums = IntArray(n) { lum(argb[it]) }
        val opaqueCount = opaque.count { it }
        if (opaqueCount == 0) return opaque
        val (t, m0, m1) = otsu(lums, opaque)
        val dark = BooleanArray(n) { opaque[it] && lums[it] <= t }
        val darkCount = dark.count { it }
        val lightCount = opaqueCount - darkCount
        val twoTone = abs(m1 - m0) > 60 && minOf(darkCount, lightCount) > opaqueCount * 0.06

        if (opaqueCount < n * 0.97) {
            // Transparent background. A single-colour glyph is the arrow itself;
            // a two-tone image is an arrow on a badge -> the minority tone is the arrow.
            if (!twoTone) return opaque
            val arrowIsDark = darkCount < lightCount
            return BooleanArray(n) { opaque[it] && (dark[it] == arrowIsDark) }
        }
        // Fully opaque: background is whatever dominates the border.
        if (!twoTone) return BooleanArray(n)
        var borderDark = 0; var border = 0
        for (x in 0 until w) { border += 2; if (dark[x]) borderDark++; if (dark[(h - 1) * w + x]) borderDark++ }
        for (y in 0 until h) { border += 2; if (dark[y * w]) borderDark++; if (dark[y * w + w - 1]) borderDark++ }
        val bgIsDark = borderDark * 2 > border
        return BooleanArray(n) { dark[it] != bgIsDark }
    }

    /** Crops [mask] to its content, scales it to fit [size]x[size] and packs it. Null when empty. */
    fun pack(mask: BooleanArray, w: Int, h: Int, size: Int, invert: Boolean = false): IconData? {
        var x0 = w; var y0 = h; var x1 = -1; var y1 = -1
        for (y in 0 until h) for (x in 0 until w) if (mask[y * w + x]) {
            if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
        }
        if (x1 < 0) return null
        val cw = x1 - x0 + 1; val ch = y1 - y0 + 1
        val scale = minOf(size.toDouble() / cw, size.toDouble() / ch)
        val ow = maxOf(1, minOf(size, Math.round(cw * scale).toInt()))
        val oh = maxOf(1, minOf(size, Math.round(ch * scale).toInt()))
        val stride = (ow + 7) / 8
        val out = ByteArray(stride * oh)
        for (oy in 0 until oh) for (ox in 0 until ow) {
            // box filter over the source area covered by this output pixel
            val sx0 = x0 + (ox * cw) / ow; val sx1 = maxOf(sx0 + 1, x0 + ((ox + 1) * cw) / ow)
            val sy0 = y0 + (oy * ch) / oh; val sy1 = maxOf(sy0 + 1, y0 + ((oy + 1) * ch) / oh)
            var on = 0; var total = 0
            for (sy in sy0 until sy1) for (sx in sx0 until sx1) { total++; if (mask[sy * w + sx]) on++ }
            if ((on * 2 >= total) != invert) out[oy * stride + (ox shr 3)] =
                (out[oy * stride + (ox shr 3)].toInt() or (0x80 shr (ox and 7))).toByte()
        }
        return IconData(ow, oh, out)
    }

    fun convert(argb: IntArray, w: Int, h: Int, size: Int, invert: Boolean = false): IconData? =
        pack(foreground(argb, w, h), w, h, size, invert)
}
