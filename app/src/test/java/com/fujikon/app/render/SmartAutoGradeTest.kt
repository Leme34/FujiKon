package com.fujikon.app.render

import android.app.Application
import android.graphics.Bitmap
import com.fujikon.app.data.EditAdjustments
import com.fujikon.app.data.Preset
import com.fujikon.app.data.PortraitRetouch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 1.6.113 四维智能「一键优化」像素级验收。
 *
 * 所有「优化后」数值都来自真实 [ImageRenderer] 渲染的像素，而不是参数预测。
 * 覆盖四维（影调 / 层次 / 色调 / 色彩）、死白死黑修复、场景氛围保护、
 * 幂等与结构性编辑保留。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SmartAutoGradeTest {

    private fun bitmap(
        w: Int,
        h: Int,
        f: (nx: Float, ny: Float, x: Int, y: Int) -> Triple<Float, Float, Float>
    ): Bitmap {
        val px = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val (r, g, b) = f(x / w.toFloat(), y / h.toFloat(), x, y)
                px[y * w + x] = (0xFF shl 24) or
                    ((r.coerceIn(0f, 1f) * 255).toInt() shl 16) or
                    ((g.coerceIn(0f, 1f) * 255).toInt() shl 8) or
                    (b.coerceIn(0f, 1f) * 255).toInt()
            }
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    /** 偏暗 + 冷偏 + 低反差灰雾 + 色彩发淡的综合「废片」。 */
    private fun fourDimProblem() = bitmap(160, 120) { nx, ny, x, y ->
        val wave = 0.015f * sin(x * 0.28f) * cos(y * 0.22f) // 低细节 / 灰雾
        val radial = 1f - sqrt((nx - 0.5f) * (nx - 0.5f) + (ny - 0.5f) * (ny - 0.5f))
        val l = (0.18f + 0.16f * radial.coerceIn(0f, 1f) + wave).coerceIn(0.06f, 0.44f)
        val (cr, cg, cb) = when {
            nx < 0.14f && ny < 0.14f -> Triple(1.00f, 1.00f, 1.00f) // 灰卡锚点
            ny < 0.38f -> Triple(0.78f, 0.94f, 1.18f)               // 偏冷天空
            ny < 0.70f -> Triple(0.84f, 1.10f, 0.82f)               // 灰绿植物
            else -> Triple(1.12f, 0.96f, 0.86f)                     // 偏淡暖主体
        }
        // 全局冷色偏 + 灰雾提亮（压缩反差与彩度）
        val r = l * (cr * 0.86f * 0.72f + 0.28f)
        val g = l * (cg * 0.99f * 0.72f + 0.28f)
        val b = l * (cb * 1.12f * 0.72f + 0.28f)
        Triple(r, g, b)
    }

    /** 大面积无色死白 + 彩色亮部。 */
    private fun blownSky() = bitmap(160, 120) { _, ny, x, _ ->
        val j = 0.010f * sin(x * 0.4f)
        when {
            ny < 0.22f -> Triple(1.0f, 1.0f, 1.0f)
            ny < 0.55f -> Triple(0.84f + j, 0.90f + j, 0.98f + j)
            ny < 0.78f -> Triple(0.26f, 0.44f, 0.28f)
            else -> Triple(0.88f, 0.70f, 0.34f)
        }
    }

    /** 暗部大面积死黑。 */
    private fun crushedBlacks() = bitmap(160, 120) { _, ny, x, y ->
        val j = 0.012f * sin(x * 0.35f) * cos(y * 0.28f)
        when {
            ny < 0.58f -> Triple(0.006f, 0.008f, 0.010f)
            else -> Triple(0.26f + j, 0.34f + j, 0.28f + j)
        }
    }

    /** 冷蓝夜景：氛围必须保留。 */
    private fun nightScene() = bitmap(120, 96) { _, _, x, y ->
        val l = 0.12f + 0.05f * sin(x * 0.3f) * cos(y * 0.2f)
        Triple(l * 0.68f, l * 0.86f, l * 1.28f)
    }

    /** 纯蓝天：不得被白平衡拉黄。 */
    private fun blueSky() = bitmap(120, 96) { _, _, x, y ->
        val j = 0.02f * sin(x * 0.2f) * cos(y * 0.15f)
        Triple(0.36f + j, 0.62f + j, 0.94f)
    }

    private fun fmt(s: ImageStats) =
        "mean=${"%.3f".format(s.meanLuma)} std=${"%.3f".format(s.stdLuma)} " +
            "p5=${"%.3f".format(s.p5)} p95=${"%.3f".format(s.p95)} " +
            "spread=${"%.3f".format(s.spread)} warmth=${"%.3f".format(s.warmth)} " +
            "cast=${"%.3f".format(s.greenCast)} sat=${"%.3f".format(s.meanSaturation)} " +
            "detail=${"%.4f".format(s.detail)} lc=${"%.3f".format(s.localContrast)} " +
            "dead=${"%.4f".format(s.blownWhiteClip)} lo=${"%.4f".format(s.shadowClip)}"

    private suspend fun renderStats(source: Bitmap, a: EditAdjustments): ImageStats =
        AutoEnhance.analyse(
            ImageRenderer().render(source, Preset.none().copy(adjustments = a), false)
        )!!

    @Test
    fun oneTapImprovesAllFourDimensionsOnRealPixels() = runBlocking {
        val source = fourDimProblem()
        val before = AutoEnhance.analyse(source)!!
        val result = AutoEnhance.optimizeOneTap(source)
        val after = renderStats(source, result.adjustments)
        println("DIAG 4D before=${fmt(before)}")
        println("DIAG 4D after =${fmt(after)}")
        println("DIAG 4D adj=${result.adjustments.toJson()}")
        println("DIAG 4D summary=${result.summary} report=${result.report}")

        assertTrue("应检出影调问题", result.findings.isNotEmpty())
        assertTrue("应产出改动", result.changed)
        // ① 影调：亮度靠近中灰、反差与层次拉开
        assertTrue(
            "亮度应更接近中灰: ${before.meanLuma} -> ${after.meanLuma}",
            abs(after.meanLuma - 0.47f) < abs(before.meanLuma - 0.47f) - 0.06f
        )
        assertTrue(
            "整体反差应提升: ${before.stdLuma} -> ${after.stdLuma}",
            after.stdLuma > before.stdLuma + 0.03f
        )
        assertTrue(
            "动态层次应拉开: ${before.spread} -> ${after.spread}",
            after.spread > before.spread + 0.05f
        )
        // ② 层次：局部细节应增强，且无新死黑死白
        assertTrue(
            "细节应增强: ${before.detail} -> ${after.detail}",
            after.detail >= before.detail
        )
        assertTrue("不应制造死黑", after.shadowClip <= OptimizationStandard.MAX_SHADOW_CLIP + 0.005f)
        assertTrue("不应制造死白", after.blownWhiteClip <= OptimizationStandard.MAX_BLOWN_WHITE + 0.005f)
        // ③ 色调：偏蓝冷色偏应被收敛，不引入新偏色
        assertTrue(
            "冷偏应收敛: ${before.warmth} -> ${after.warmth}",
            abs(after.warmth) < abs(before.warmth) - 0.03f
        )
        // ④ 色彩：发淡的色彩应恢复到自然区间，不洗白不过艳
        assertTrue(
            "自然饱和度应提升: ${before.meanSaturation} -> ${after.meanSaturation}",
            after.meanSaturation > before.meanSaturation + 0.02f
        )
        assertTrue("色彩不应过艳: ${after.meanSaturation}", after.meanSaturation < 0.72f)
        assertTrue("摘要应体现四维", result.summary.contains("影调层次") &&
            result.summary.contains("色调色彩") && result.summary.contains("可二次调整"))
    }

    @Test
    fun oneTapRecoversDeadWhiteWithoutLosingLight() = runBlocking {
        val source = blownSky()
        val before = AutoEnhance.analyse(source)!!
        val result = AutoEnhance.optimizeOneTap(source)
        val after = renderStats(source, result.adjustments)
        println("DIAG WHITE before=${fmt(before)}")
        println("DIAG WHITE after =${fmt(after)}")
        println("DIAG WHITE report=${result.report}")

        assertTrue("死白应显著收敛", after.blownWhiteClip < before.blownWhiteClip * 0.45f)
        assertTrue("亮部光感不得压灰", after.p95 >= before.p95 * 0.88f)
        assertTrue("色彩不得被洗掉", after.meanSaturation >= before.meanSaturation * 0.80f)
        assertTrue("层次不得压平", after.spread >= before.spread * 0.85f)
    }

    @Test
    fun oneTapLiftsCrushedShadowsWithoutWashout() = runBlocking {
        val source = crushedBlacks()
        val before = AutoEnhance.analyse(source)!!
        val result = AutoEnhance.optimizeOneTap(source)
        val after = renderStats(source, result.adjustments)
        println("DIAG BLACK before=${fmt(before)}")
        println("DIAG BLACK after =${fmt(after)}")
        println("DIAG BLACK report=${result.report}")

        assertTrue("死黑应显著恢复", after.shadowClip < before.shadowClip * 0.35f)
        assertTrue("整体应提亮", after.meanLuma > before.meanLuma + 0.05f)
        assertTrue("不得压灰过曝", after.meanLuma < 0.72f)
        assertTrue("层次应保持", after.spread >= before.spread * 0.85f)
    }

    @Test
    fun oneTapPreservesNightAndBlueSkyMood() = runBlocking {
        val night = nightScene()
        val n = AutoEnhance.optimizeOneTap(
            night, scene = SceneEvidence(PhotoScene.NIGHT, 0.8f, "测试")
        )
        val ns = AutoEnhance.analyse(night)!!
        val na = renderStats(night, n.adjustments)
        println("DIAG NIGHT before=${fmt(ns)} after=${fmt(na)} temp=${n.adjustments.temperature}")
        assertTrue("夜景不应被大幅加暖", n.adjustments.temperature <= 6f)
        assertFalse("夜景摘要不得声称美颜", n.summary.contains("人像美颜美白"))

        val sky = blueSky()
        val s = AutoEnhance.optimizeOneTap(sky)
        println("DIAG SKY temp=${s.adjustments.temperature} tint=${s.adjustments.tint}")
        assertTrue("蓝天不应被拉黄", s.adjustments.temperature <= 8f)
    }

    @Test
    fun oneTapIsIdempotentAndKeepsStructuralEdits() = runBlocking {
        val source = fourDimProblem()
        val current = EditAdjustments.Neutral.copy(
            grain = 18f, presetStrength = 70f, denoise = 12f,
            portrait = PortraitRetouch(smooth = 40f)
        )
        val first = AutoEnhance.optimizeOneTap(source, current = current)
        val second = AutoEnhance.optimizeOneTap(source, current = first.adjustments)
        assertEquals("重复点击不得累加漂移", first.adjustments, second.adjustments)
        assertEquals(18f, first.adjustments.grain, 0.001f)
        assertEquals(70f, first.adjustments.presetStrength, 0.001f)
        assertEquals(12f, first.adjustments.denoise, 0.001f)
        assertEquals(40f, first.adjustments.portrait.smooth, 0.001f)
    }

    @Test
    fun hintAndButtonUseTheSameFourDimCore() = runBlocking {
        val source = fourDimProblem()
        val stats = AutoEnhance.analyse(source)!!
        val hint = AutoEnhance.suggestOneTapHint(source, stats, EditAdjustments.Neutral)
        val button = AutoEnhance.optimizeOneTap(source)
        println("DIAG HINT summary=${hint.summary} changed=${hint.changed}")
        println("DIAG BUTTON summary=${button.summary} changed=${button.changed}")
        assertEquals("提示与按钮的影调核心须一致", hint.adjustments.toneCurve, button.adjustments.toneCurve)
        assertEquals("提示与按钮的白平衡须一致", hint.adjustments.temperature, button.adjustments.temperature, 0.001f)
        assertEquals("提示与按钮的人像门控须一致", hint.adjustments.portrait, button.adjustments.portrait)
    }
}
