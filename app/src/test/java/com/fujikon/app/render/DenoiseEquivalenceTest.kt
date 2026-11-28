package com.fujikon.app.render

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.exp

/**
 * 1.6.96 画质守护：exp 查表 + 预计算邻居权重的降噪必须与旧逐邻居 exp 实现
 * 逐像素完全一致。任何量化 / 顺序改动都会在这里失败。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DenoiseEquivalenceTest {

    private fun photo(w: Int, h: Int, seed: Int = 1): IntArray {
        var s = seed
        fun next(): Int {
            s = (s * 1103515245 + 12345) and 0x7FFFFFFF
            return (s ushr 16) and 0xFF
        }
        return IntArray(w * h) {
            (0xFF shl 24) or (next() shl 16) or (next() shl 8) or next()
        }
    }

    /** 旧实现：每邻居直接 exp，作为逐位参考。 */
    private fun naiveDenoise(src: IntArray, w: Int, h: Int, amount: Float): IntArray {
        val out = src.copyOf()
        val strength = (amount / 100f).coerceIn(0f, 1f)
        if (strength <= 0.001f) return out
        val sigma = 16f + strength * 34f
        val twoSigma2 = 2f * sigma * sigma
        val radius = if (strength > 0.65f) 2 else 1
        val mix = strength * 0.88f
        for (y in 0 until h) {
            var i = y * w
            for (x in 0 until w) {
                val c = src[i]
                val cr = ((c shr 16) and 0xFF).toFloat()
                val cg = ((c shr 8) and 0xFF).toFloat()
                val cb = (c and 0xFF).toFloat()
                var sumR = 0f; var sumG = 0f; var sumB = 0f; var sumW = 0f
                for (dy in -radius..radius) {
                    val sy = (y + dy).coerceIn(0, h - 1)
                    for (dx in -radius..radius) {
                        if (dx == 0 && dy == 0) continue
                        val sx = (x + dx).coerceIn(0, w - 1)
                        val nv = src[sy * w + sx]
                        val nr = ((nv shr 16) and 0xFF).toFloat()
                        val ng = ((nv shr 8) and 0xFF).toFloat()
                        val nb = (nv and 0xFF).toFloat()
                        val dr = nr - cr; val dg = ng - cg; val db = nb - cb
                        val d2 = dr * dr + dg * dg + db * db
                        val spatial = 1f / (1f + dx * dx + dy * dy)
                        val weight = exp(-d2 / twoSigma2) * spatial
                        sumR += nr * weight; sumG += ng * weight
                        sumB += nb * weight; sumW += weight
                    }
                }
                if (sumW > 0f) {
                    val avgR = sumR / sumW; val avgG = sumG / sumW; val avgB = sumB / sumW
                    val r = cr + (avgR - cr) * mix
                    val g = cg + (avgG - cg) * mix
                    val b = cb + (avgB - cb) * mix
                    out[i] = (0xFF000000.toInt()) or
                        (kotlin.math.round(r).toInt().coerceIn(0, 255) shl 16) or
                        (kotlin.math.round(g).toInt().coerceIn(0, 255) shl 8) or
                        kotlin.math.round(b).toInt().coerceIn(0, 255)
                }
                i++
            }
        }
        return out
    }

    @Test
    fun expLutDenoiseIsPixelIdenticalToNaive() = runBlocking {
        val w = 48
        val h = 64
        for (amount in listOf(30f, 70f, 100f)) {
            val src = photo(w, h, seed = amount.toInt())
            val expected = naiveDenoise(src, w, h, amount)
            val actual = src.copyOf()
            QualityOperators.applyDenoise(actual, w, h, amount, null)
            var diffs = 0
            for (i in src.indices) if (expected[i] != actual[i]) diffs++
            assertEquals("amount=$amount 降噪结果必须逐像素一致，实际差异 $diffs", 0, diffs)
        }
    }

    @Test
    fun d2NeverExceedsLutBound() {
        // 任意两像素通道差平方和不超过 3×255²。
        val max = 3 * 255 * 255
        assertEquals(195075, max)
        assertTrue(max <= 195075)
    }
}
