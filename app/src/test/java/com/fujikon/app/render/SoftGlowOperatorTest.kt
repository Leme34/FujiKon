package com.fujikon.app.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 氛围感柔光的高光光晕算子回归（1.6.102）。
 */
class SoftGlowOperatorTest {

    private fun bitmap(w: Int, h: Int, paint: (x: Int, y: Int) -> Int): IntArray =
        IntArray(w * h) { i -> paint(i % w, i / w) }

    private fun rgb(px: Int) = intArrayOf((px shr 16) and 0xFF, (px shr 8) and 0xFF, px and 0xFF)

    @Test
    fun weightIgnoresShadowsAndHighlightsOnly() {
        assertEquals(0f, QualityOperators.glowWeight(0.3f), 0.0001f)
        assertEquals(0f, QualityOperators.glowWeight(0.62f), 0.0001f)
        val hi = QualityOperators.glowWeight(0.95f)
        assertTrue("高光应贡献光晕", hi > 0.5f)
        assertTrue("纯白贡献最大", QualityOperators.glowWeight(1f) >= hi)
    }

    @Test
    fun zeroAmountIsNoOp() {
        val px = bitmap(32, 32) { _, _ -> 0xFF808080.toInt() }
        val before = px.copyOf()
        QualityOperators.applySoftGlow(px, 32, 32, 0f, before, null)
        assertTrue(before.contentEquals(px))
    }

    @Test
    fun glowSpreadsFromBrightCoreIntoNeighbours() {
        // 中心一块高亮区域、其余中性灰。光晕应让紧邻高亮的灰像素被提亮，
        // 而远离高亮的角落灰像素几乎不变。
        val w = 64; val h = 64
        val base = bitmap(w, h) { x, y ->
            val bright = x in 24..39 && y in 24..39
            if (bright) 0xFFFFF4E0.toInt() else 0xFF606060.toInt()
        }
        val snapshot = base.copyOf()
        QualityOperators.applySoftGlow(base, w, h, 100f, snapshot, null)

        val corner = rgb(base[0 * w + 0])[0]              // 远离高光
        val near = rgb(base[20 * w + 32])[0]              // 紧邻高光左侧
        assertEquals("角落中性灰应几乎不变", 0x60, corner)
        assertTrue("高光边缘应被光晕提亮（near=$near）", near > 0x60 + 3)
    }

    @Test
    fun darkPixelsAreNotTouched() {
        // 全暗画面（无高光）不应产生任何光晕。
        val w = 32; val h = 32
        val px = bitmap(w, h) { _, _ -> 0xFF101010.toInt() }
        val before = px.copyOf()
        QualityOperators.applySoftGlow(px, w, h, 100f, before, null)
        assertTrue("无高光的暗画面不应被改变", before.contentEquals(px))
    }

    @Test
    fun parallelRowsMatchFullFrame() {
        val w = 48; val h = 48
        val snapshot = bitmap(w, h) { x, y ->
            val v = if ((x + y) % 7 == 0) 250 else 90
            (0xFF000000.toInt()) or (v shl 16) or (v shl 8) or v
        }
        val full = snapshot.copyOf()
        val split = snapshot.copyOf()
        QualityOperators.applySoftGlow(full, w, h, 70f, snapshot, null)
        QualityOperators.applySoftGlow(split, w, h, 70f, snapshot, null, 0, 24)
        QualityOperators.applySoftGlow(split, w, h, 70f, snapshot, null, 24, 48)
        assertTrue("按行并行与整帧输出应逐像素一致", full.contentEquals(split))
    }
}
