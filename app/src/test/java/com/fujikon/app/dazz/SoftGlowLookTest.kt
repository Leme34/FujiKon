package com.fujikon.app.dazz

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 氛围感柔光（1.6.102 建立、1.6.104 按抖音柔光配对视频重做）指纹回归：
 *
 * 1.6.104 用「原片 21430.mp4 — 抖音柔光成片 41399.mp4」配对帧逐像素反推
 * （15 对、222 万像素、相位相关配准）重新拟合 SOFT_GLOW 3D LUT。与 1.6.102~103
 * 的人像样片指纹方向不同：抖音这版是「压暗暗部增对比 + 暗部青绿冷调 + 中间调压蓝
 * + 高光暖黄 + 饱和度略增」，且几乎无光晕扩散。RMSE 从无滤镜基线 20.32 降到 12.38。
 *
 * 这些断言锁住反推出的方向，防止后续调参把它做回抬黑空气感 / 洋红 / 死灰。
 */
class SoftGlowLookTest {

    private fun sample(r: Int, g: Int, b: Int): IntArray {
        val lut = DazzFilmLut.get(DazzFilmLut.LOOK_SOFT_GLOW)!!
        val packed = DazzFilmLut.sample(lut, r, g, b)
        return intArrayOf((packed shr 16) and 0xFF, (packed shr 8) and 0xFF, packed and 0xFF)
    }

    @Test
    fun lookIsRegisteredAndFinite() {
        val lut = DazzFilmLut.get(DazzFilmLut.LOOK_SOFT_GLOW)
        assertTrue("柔光 look 应注册进缓存", lut != null)
        assertEquals(DazzFilmLut.N * DazzFilmLut.N * DazzFilmLut.N * 3, lut!!.size)
        assertTrue(lut.all { it >= 0f && it <= 1f && !it.isNaN() })
        assertTrue("柔光采样器应可用", DazzFilmLut.sampler(DazzFilmLut.LOOK_SOFT_GLOW) != null)
    }

    @Test
    fun shadowsArePressedDarkerNotLifted() {
        // 1.6.104：抖音 tone 是增对比曲线——暗部压暗（luma 60→47、84→71），
        // 与 1.6.102~103 的「抬黑 0.030」相反。中性暗色输出应比输入更暗。
        val out = sample(60, 60, 60)
        assertTrue("暗部应压暗而非抬黑（输入 60 → 输出 ${out[0]}）", out[0] < 58)
        assertTrue("压暗应克制，不能死黑（输出 ${out[0]}）", out[0] >= 30)
    }

    @Test
    fun shadowsLeanCoolGreenTeal() {
        // 反推暗部 ΔRGB -16/+7/-8：压红、提绿、压蓝 → 中性暗部偏青绿冷调，
        // 天空/水面更清透。这与 1.6.103「暖棕阴影」相反。
        val out = sample(70, 72, 74)
        assertTrue("暗部应偏青绿：G>=R（G=${out[1]} R=${out[0]}）", out[1] >= out[0])
    }

    @Test
    fun highlightsAreWarmYellowNotMagentaOrCyan() {
        // 反推高光 ΔRGB +13/+1/-14：中性亮部 170→184/169/157，暖黄（红高于蓝）。
        val out = sample(180, 178, 176)
        assertTrue("高光应偏暖黄：R>B（R=${out[0]} B=${out[2]}）", out[0] > out[2])
        val rb = out[0] - out[2]
        assertTrue("高光暖黄幅度应明显（R-B=$rb）", rb in 3..50)
    }

    @Test
    fun midtonesLoseBlueForWarmth() {
        // 反推中间调 ΔB 约 -18：以压蓝为主，整体转暖。
        val out = sample(130, 128, 126)
        assertTrue("中间调蓝应被压低（B=${out[2]} < 输入 126）", out[2] < 126)
    }

    @Test
    fun skinStaysWarmAndClean() {
        val skin = intArrayOf(205, 168, 140)
        val out = sample(skin[0], skin[1], skin[2])
        val rb = out[0] - out[2]
        assertTrue("肤色应保持暖调通透（R-B=$rb）", rb >= skin[0] - skin[2] - 16)
        val maxShift = maxOf(
            kotlin.math.abs(out[0] - skin[0]),
            kotlin.math.abs(out[1] - skin[1]),
            kotlin.math.abs(out[2] - skin[2])
        )
        assertTrue("肤色不应被大改（shift=$maxShift）", maxShift <= 26)
    }

    @Test
    fun fitValuesAreBitExactWithPythonCalibration() {
        // 1.6.105：Python least_squares 拟合器逐位复现了 Kotlin 的 build+sampleCore，
        // 用这几个锚点锁住「Python 标定的参数 == Kotlin 实际渲染结果」，防止漂移。
        // 期望值来自 sgfit2/lut.py 对最终 Spec 的 sample() 输出。
        assertArrayEquals(intArrayOf(54, 57, 48), sample(60, 60, 60))
        assertArrayEquals(intArrayOf(187, 172, 158), sample(180, 178, 176))
        assertArrayEquals(intArrayOf(138, 129, 115), sample(130, 128, 126))
        assertArrayEquals(intArrayOf(213, 165, 130), sample(205, 168, 140))
    }

    @Test
    fun distinctFromOtherFilmLooks() {
        val others = listOf(
            DazzFilmLut.LOOK_FXN_R, DazzFilmLut.LOOK_CLASSIC_U,
            DazzFilmLut.LOOK_NOSTALGIC_NEG, DazzFilmLut.LOOK_OFM_R,
            DazzFilmLut.LOOK_FLASH_PORTRAIT
        )
        val swatches = listOf(
            Triple(60, 70, 80), Triple(120, 170, 225), Triple(70, 120, 60), Triple(235, 230, 225)
        )
        val soft = DazzFilmLut.get(DazzFilmLut.LOOK_SOFT_GLOW)!!
        others.forEach { look ->
            val other = DazzFilmLut.get(look)!!
            var maxDiff = 0
            swatches.forEach { (r, g, b) ->
                val a = DazzFilmLut.sample(soft, r, g, b)
                val c = DazzFilmLut.sample(other, r, g, b)
                for (k in 0..2) {
                    maxDiff = maxOf(
                        maxDiff,
                        kotlin.math.abs(((a shr (16 - k * 8)) and 0xFF) - ((c shr (16 - k * 8)) and 0xFF))
                    )
                }
            }
            assertTrue("柔光应与 look=$look 明显不同（maxDiff=$maxDiff）", maxDiff > 6)
        }
    }
}
