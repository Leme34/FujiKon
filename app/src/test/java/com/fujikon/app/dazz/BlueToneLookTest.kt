package com.fujikon.app.dazz

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 蓝调人像（1.6.109）：按 10 张赛里木湖冬日蓝调作品的色彩指纹回归。
 *
 * 样片指纹（10 张逐像素分区统计）：
 *  - 全图冷调 R-B=-28~-87；暗部 R-B≈-59、中间调≈-85、高光≈-20（近中性白）；
 *  - 天空 R-B≈-109~-153、湖水≈-130~-148，蓝而通透；
 *  - 人像肤色 R-B≈+25~+32、白皙低饱和；枯草暖色 R-B≈+14~+22（温和的暖）。
 *
 * 本测试锁住：环境蓝调随亮度递减、雪地/白物干净不染蓝、肤色白皙仍暖调不泛青，
 * 以及 Python 拟合与 Kotlin 渲染逐位一致（防止参数漂移）。
 */
class BlueToneLookTest {

    private fun sample(r: Int, g: Int, b: Int): IntArray {
        val lut = DazzFilmLut.get(DazzFilmLut.LOOK_BLUE_TONE)!!
        val packed = DazzFilmLut.sample(lut, r, g, b)
        return intArrayOf((packed shr 16) and 0xFF, (packed shr 8) and 0xFF, packed and 0xFF)
    }

    @Test
    fun lutAndSamplerAvailable() {
        assertNotNull("蓝调 LUT 应可用", DazzFilmLut.get(DazzFilmLut.LOOK_BLUE_TONE))
        assertNotNull("蓝调采样器应可用", DazzFilmLut.sampler(DazzFilmLut.LOOK_BLUE_TONE))
        assertTrue("蓝调 look 应在合法范围", DazzFilmLut.LOOK_BLUE_TONE > DazzFilmLut.LOOK_SOFT_GLOW)
    }

    @Test
    fun environmentIsBlueAndBlueFadesTowardHighlights() {
        val shadow = sample(30, 50, 75)   // 深蓝暗部
        val mid = sample(128, 128, 128)   // 中灰
        val high = sample(210, 220, 230)  // 雪地亮部
        val rbShadow = shadow[0] - shadow[2]
        val rbMid = mid[0] - mid[2]
        val rbHigh = high[0] - high[2]
        assertTrue("暗部应明显青蓝（R-B=$rbShadow）", rbShadow < -40)
        assertTrue("中灰应冷调（R-B=$rbMid）", rbMid < -15)
        assertTrue("高光雪地应近中性微蓝（R-B=$rbHigh）", rbHigh < 0 && rbHigh > -50)
        // 蓝偏随亮度递减：高光的蓝偏绝对值应明显小于暗部（白物干净）。
        assertTrue("蓝偏应随亮度递减（暗=$rbShadow 高=$rbHigh）", kotlin.math.abs(rbHigh) < kotlin.math.abs(rbShadow))
    }

    @Test
    fun skyAndLakeAreBlueButTransparent() {
        val sky = sample(70, 140, 190)
        val lake = sample(45, 110, 150)
        assertTrue("天空应蓝（R-B=${sky[0] - sky[2]}）", sky[0] - sky[2] < -90)
        assertTrue("天空蓝通道应提亮通透（B=${sky[2]}）", sky[2] >= 190)
        assertTrue("湖水应蓝（R-B=${lake[0] - lake[2]}）", lake[0] - lake[2] < -90)
        assertTrue("湖水蓝通道应提亮（B=${lake[2]}）", lake[2] >= 160)
    }

    @Test
    fun skinIsWhitenedButStaysWarmNotCyan() {
        val skinBright = sample(220, 175, 150)
        val skinMid = sample(190, 145, 120)
        val skinPink = sample(235, 185, 170)
        for ((name, out) in listOf("亮肤色" to skinBright, "中肤色" to skinMid, "粉嫩肤色" to skinPink)) {
            val rb = out[0] - out[2]
            assertTrue("$name 应白皙偏暖不泛青（R-B=$rb）", rb in 25..50)
            assertTrue("$name 蓝通道应提亮白皙（B=${out[2]}）", out[2] >= 150)
        }
    }

    @Test
    fun warmObjectsConvergeToMildWarmNotRed() {
        // 枯草/暖色物体被椭圆判为肤色，应收敛到温和低饱和（R-B≈+14~22），不过度提红。
        val grass = sample(190, 175, 145)
        val rb = grass[0] - grass[2]
        assertTrue("枯草暖色应温和（R-B=$rb）", rb in 8..30)
    }

    @Test
    fun darksAreLiftedNotCrushed() {
        // 蓝调样片暗部不死黑（RGB≈[12,45,71]，有蓝调层次）。
        val dark = sample(30, 50, 75)
        assertTrue("暗部蓝通道应保留层次（B=${dark[2]}）", dark[2] >= 85)
    }

    @Test
    fun pythonFitMatchesKotlinBitwise() {
        // 锁定 Python 拟合参数在 Kotlin 里逐位一致，防止参数漂移。
        assertArrayEquals(intArrayOf(8, 50, 96), sample(30, 50, 75))
        assertArrayEquals(intArrayOf(57, 148, 214), sample(70, 140, 190))
        assertArrayEquals(intArrayOf(126, 137, 153), sample(128, 128, 128))
        assertArrayEquals(intArrayOf(217, 230, 246), sample(210, 220, 230))
        assertArrayEquals(intArrayOf(240, 240, 245), sample(235, 232, 228))
        assertArrayEquals(intArrayOf(221, 189, 183), sample(220, 175, 150))
        assertArrayEquals(intArrayOf(188, 157, 153), sample(190, 145, 120))
        assertArrayEquals(intArrayOf(238, 200, 201), sample(235, 185, 170))
        assertArrayEquals(intArrayOf(193, 187, 177), sample(190, 175, 145))
    }

    @Test
    fun lutIsFiniteAndInRange() {
        val lut = DazzFilmLut.get(DazzFilmLut.LOOK_BLUE_TONE)!!
        assertEquals(DazzFilmLut.N * DazzFilmLut.N * DazzFilmLut.N * 3, lut.size)
        assertTrue("LUT 应全为有限值且落在 0..1", lut.all { it >= 0f && it <= 1f && !it.isNaN() })
    }
}
