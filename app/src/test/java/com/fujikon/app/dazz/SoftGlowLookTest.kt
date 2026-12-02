package com.fujikon.app.dazz

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 氛围感柔光（1.6.102 建立、1.6.103 按新增 3 张样片修订）指纹回归：按 8 张
 * 窗边侧逆光暖调人像样片的量化特征，断言新 3D LUT 落在「暖棕阴影 + 青绿中间调
 * + 暖黄高光 + 抬黑低对比 + 暖调肤色保护」方向，防止后续调参把它做回青冷 /
 * 洋红 / 灰蒙蒙，尤其防止 1.6.102 旧版「阴影推向青蓝」的方向错误复发。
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
    fun highlightsAreWarmYellowNotMagentaOrCyan() {
        // 样片高光 R-B +6~+31、G-B +3~+23：暖黄（红、绿都高于蓝）。
        val out = sample(235, 230, 225)
        assertTrue("高光应偏暖黄：R>B（R=${out[0]} B=${out[2]}）", out[0] > out[2])
        assertTrue("高光应偏暖黄：G>B（G=${out[1]} B=${out[2]}）", out[1] > out[2])
        val rb = out[0] - out[2]
        assertTrue("高光暖黄幅度应克制（R-B=$rb）", rb in 3..45)
    }

    @Test
    fun blacksAreLiftedForAiryContrast() {
        // 样片暗部不死黑：黑位抬到约 0.03（≈8/255），仍是低亮度而非灰雾。
        val out = sample(5, 5, 5)
        assertTrue("黑位应抬黑（输出=${out[0]}）", out[0] >= 6)
        assertTrue("抬黑应克制，不能变灰雾（输出=${out[0]}）", out[0] <= 24)
    }

    @Test
    fun shadowsAreWarmBrownNotCyan() {
        // 1.6.103 关键修正：8 张样片阴影 R-B 全为正 +6~+10（暖灰棕），
        // 1.6.102 旧版把中性暗部推向青蓝（B 最高）是方向错误。用一个中性暗色
        // 检验：柔光后红应不低于蓝，绝不能出现 B>R 的青蓝阴影。
        val out = sample(40, 38, 36)
        assertTrue(
            "阴影应暖棕而非青蓝：R>=B（R=${out[0]} B=${out[2]}）",
            out[0] >= out[2]
        )
        val rb = out[0] - out[2]
        assertTrue("阴影暖棕幅度应克制（R-B=$rb）", rb in 0..30)
    }

    @Test
    fun midtonesCarryGreenTealSeparation() {
        // 样片中间调 G-B +5~+25（新 n2 +17、n3 +16），非肤色区域应有青绿分离，
        // 1.6.102 旧版 mid 近中性。用一个低饱和中性中间调检验绿高于蓝。
        val out = sample(110, 108, 106)
        assertTrue(
            "中间调应青绿分离：G>B（G=${out[1]} B=${out[2]}）",
            out[1] >= out[2]
        )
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
