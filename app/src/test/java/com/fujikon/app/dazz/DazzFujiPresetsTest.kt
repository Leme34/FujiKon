package com.fujikon.app.dazz

import android.graphics.Bitmap
import com.fujikon.app.data.EditAdjustments
import com.fujikon.app.data.Preset
import com.fujikon.app.nic.builtInCloudPresets
import com.fujikon.app.render.ImageRenderer
import com.fujikon.app.render.MlMaps
import com.fujikon.app.render.SelectionAiProvider
import com.fujikon.app.render.SelectionMaskGenerator
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Dazz 富士风格预置的参数不变量 + 3D LUT 正确性 + 渲染健全性。
 *
 * 针对用户反馈的两点做回归：
 *  ① 「效果相差无几」→ [allLooksAreDistinct] 断言五款 LUT 在代表性
 *     颜色上输出拉得开（青影/冷绿/暖琥珀/褪色浅黄/直闪高反差方向不同）。
 *  ② 「皮肤太脏不够清透」→ [skinIsProtectedAcrossAllLooks] 断言肤色色样在五款
 *     下都几乎不被染色（RGB 偏移很小），而环境色仍被明显着色。
 * 另沿用「套用后仍可看」的渲染健全性，防止 3D LUT 出现此前 3D LUT 崩坏。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DazzFujiPresetsTest {

    private val presets = builtInDazzFujiPresets()

    private val expectedNames = listOf(
        "FXN R · 经典负片",
        "Classic U · 冷调胶片",
        "Nostalgic Neg · 怀旧负片",
        "OFM R · 理光负片",
        "Flash · 胶片直闪人像"
    )

    @Test
    fun exposesExactlyFiveDazzLooksInOrder() {
        assertEquals(5, presets.size)
        assertEquals(expectedNames, presets.map { it.name })
        assertTrue(presets.all { it.sourceName == DazzFujiPresets.SOURCE_NAME })
        assertTrue(presets.all { it.format == "NP3" })
    }

    @Test
    fun eachLookUsesA3dLutAndNoHeavy1dChains() {
        presets.forEach { p ->
            assertEquals("${p.name} filmLook 应为 1..5", true, p.filmLook in 1..5)
            assertTrue("${p.name} 必须挂载 3D LUT", DazzFilmLut.get(p.filmLook) != null)
            // 3D LUT 已含影调：1D curve 必须为 null，避免二次施加。
            assertEquals("${p.name} 不应再带 1D 曲线", null, p.curve)
            assertTrue("${p.name} 通道曲线应保持中性", p.channelCurves.isNeutral)
            assertTrue("${p.name} 不应有八色带", !p.hasColorBlender)
            assertTrue("${p.name} 不应有三分区分级", !p.hasColorGrading)
            val a = p.adjustments
            assertTrue("曝光应为 0（烘进 LUT）", a.exposure == 0f)
            assertTrue("颗粒应温和", a.grain in 0f..30f)
            // 直闪人像刻意叠加轻暗角模拟闪光衰减；其余胶片 look 不加暗角。
            if (p.filmLook == DazzFilmLut.LOOK_FLASH_PORTRAIT) {
                assertTrue("直闪人像应带轻暗角", a.vignette in 1f..60f)
            } else {
                assertEquals("不应保留暗角 pass", 0f, a.vignette)
            }
            assertEquals("不应保留清晰度卷积", 0f, a.clarity)
            assertTrue("强度为满档", a.presetStrength == 100f)
        }
        assertEquals("五款 filmLook 应互不相同", 5, presets.map { it.filmLook }.toSet().size)
    }

    @Test
    fun contentHashesAreStableUniqueAndNamespaced() {
        val hashes = presets.map { it.contentHash }
        assertEquals(5, hashes.toSet().size)
        assertTrue(hashes.all { it.startsWith("dazz3:") })
        assertTrue(hashes.none {
            it.startsWith("nic:") || it.startsWith("nikonpc:") ||
                it.startsWith("cloudlut:") || it.startsWith("dazz:")
        })
        assertEquals(
            listOf(
                "dazz3:fxn_r_classic_neg", "dazz3:classic_u_superia400",
                "dazz3:nostalgic_neg", "dazz3:ofm_r_ricoh_neg",
                DazzFujiPresets.FLASH_HASH_V2
            ),
            hashes
        )
    }

    @Test
    fun flashPortraitCarriesSubjectFlashAndPortraitRetouch() {
        val flash = presets.first { it.filmLook == DazzFilmLut.LOOK_FLASH_PORTRAIT }
        assertTrue("直闪预设应挂一层局部蒙版", flash.adjustments.local.layers.isNotEmpty())
        val layer = flash.adjustments.local.layers.first()
        assertTrue("必须是「选择主体」蒙版（AI 分割）", layer.mask is com.fujikon.app.data.LocalMask.SubjectMask)
        assertTrue("图层必须启用", layer.enabled)
        assertTrue("主体闪光强度应为显著正值", layer.strength > 50f)
        // 闪光/反光板提亮参数：整体提亮 + 高光强化，且为正向。
        assertTrue("brightness 应提亮主体", layer.params.brightness > 10f)
        assertTrue("highlights 应强化高光", layer.params.highlights > 10f)
        assertTrue("temperature 应为暖调", layer.params.temperature > 0f)
        // 人像美颜：磨皮/美白必须启用，且严格挂在同一主体图层上。
        assertTrue("应带局部人像美颜", !layer.portrait.isOff())
        assertTrue("磨皮应启用", layer.portrait.smooth > 20f)
        assertTrue("美白应启用", layer.portrait.whiten > 10f)
        assertTrue("红润应启用", layer.portrait.blush > 0f)
        assertTrue("局部蒙版应被判定为需要原图分析（AI 主体）", flash.adjustments.local.hasContentAwareMasks())
        // 其余四款胶片不应被牵连出主体闪光图层。
        presets.filter { it.filmLook != DazzFilmLut.LOOK_FLASH_PORTRAIT }.forEach {
            assertTrue("${it.name} 不应带主体闪光图层", it.adjustments.local.layers.isEmpty())
        }
    }

    @Test
    fun jsonRoundTripKeepsSubjectFlashLayer() = runBlocking {
        val flash = presets.first { it.filmLook == DazzFilmLut.LOOK_FLASH_PORTRAIT }
        val restored = Preset.fromJson(flash.toJson())
        assertEquals(1, restored.adjustments.local.layers.size)
        val layer = restored.adjustments.local.layers.first()
        assertTrue(layer.mask is com.fujikon.app.data.LocalMask.SubjectMask)
        assertEquals(layer.params.brightness, restored.adjustments.local.layers.first().params.brightness, 0.0001f)
        assertEquals(layer.portrait.smooth, restored.adjustments.local.layers.first().portrait.smooth, 0.0001f)
    }

    @Test
    fun builtInCloudPresetsIncludesAllFujiLooksExactlyOnce() {
        val all = builtInCloudPresets()
        val names = all.map { it.name }
        expectedNames.forEach { assertTrue("内置列表应包含 $it", it in names) }
        expectedNames.forEach { name ->
            assertEquals("${name} 不应重复", 1, names.count { it == name })
        }
        assertEquals(all.size, all.map { it.contentHash }.toSet().size)
    }

    @Test
    fun jsonRoundTripKeepsFilmLookAndAdjustments() = runBlocking {
        presets.forEach { p ->
            val restored = Preset.fromJson(p.toJson())
            assertEquals(p.name, restored.name)
            assertEquals(p.contentHash, restored.contentHash)
            assertEquals(p.filmLook, restored.filmLook)
            assertEquals(p.adjustments.grain, restored.adjustments.grain, 0.0001f)
        }
    }

    /** 代表性色样：阴影环境色、肤色、蓝天、绿叶、白墙。 */
    private data class Swatch(val name: String, val r: Int, val g: Int, val b: Int)

    private val swatches = listOf(
        Swatch("shadow", 60, 70, 80),
        Swatch("skin", 205, 168, 140),
        Swatch("blueSky", 120, 170, 225),
        Swatch("green", 70, 120, 60),
        Swatch("whiteWall", 235, 230, 225),
        Swatch("midGray", 128, 128, 128)
    )

    private fun sampleRgb(look: Int, r: Int, g: Int, b: Int): IntArray {
        val lut = DazzFilmLut.get(look)!!
        val packed = DazzFilmLut.sample(lut, r, g, b)
        return intArrayOf((packed shr 16) and 0xFF, (packed shr 8) and 0xFF, packed and 0xFF)
    }

    @Test
    fun allLooksAreDistinct() {
        // 取几个非肤色色样，五款两两之间必须拉开明显差异（任一通道差 > 6）。
        val env = swatches.filter { it.name in setOf("shadow", "blueSky", "green", "whiteWall") }
        val looks = presets.map { it.filmLook }
        var distinctPairs = 0
        for (i in looks.indices) for (j in i + 1 until looks.size) {
            var maxDiff = 0
            env.forEach { s ->
                val a = sampleRgb(looks[i], s.r, s.g, s.b)
                val c = sampleRgb(looks[j], s.r, s.g, s.b)
                for (k in 0..2) maxDiff = maxOf(maxDiff, kotlin.math.abs(a[k] - c[k]))
            }
            if (maxDiff > 6) distinctPairs++
        }
        assertTrue("五款 LUT 两两之间都应有明显差异（实际对数=$distinctPairs）", distinctPairs == 10)
    }

    @Test
    fun skinIsProtectedAcrossAllLooks() {
        // 肤色色样在三款下的通道偏移都应很小（<= 22），且不会被染成青绿或惨黄：
        // R-B 保持为正（暖调），不会出现 R-B 接近 0 或负值（发青发灰）。
        val skin = swatches.first { it.name == "skin" }
        val origRB = skin.r - skin.b
        looks@ for (p in presets) {
            val out = sampleRgb(p.filmLook, skin.r, skin.g, skin.b)
            val maxShift = maxOf(kotlin.math.abs(out[0] - skin.r), kotlin.math.abs(out[1] - skin.g), kotlin.math.abs(out[2] - skin.b))
            assertTrue("${p.name} 肤色不应被大改（shift=$maxShift）", maxShift <= 24)
            val rb = out[0] - out[2]
            assertTrue("${p.name} 肤色应保持暖调不泛青（R-B=$rb vs 原 $origRB）", rb >= origRB - 12)
        }
    }

    @Test
    fun lutIsFiniteAndInRange() {
        presets.forEach { p ->
            val lut = DazzFilmLut.get(p.filmLook)!!
            assertEquals("LUT 长度", DazzFilmLut.N * DazzFilmLut.N * DazzFilmLut.N * 3, lut.size)
            assertTrue("LUT 应全为有限值且落在 0..1", lut.all { it >= 0f && it <= 1f && !it.isNaN() })
        }
    }

    @Test
    fun eachFujiLookRendersToAusableImage() = runBlocking {
        val source = neutralSource()
        val renderer = ImageRenderer()
        val baseLuma = averageLuma(source)
        presets.forEach { p ->
            val out = renderer.render(source, p, forExport = false)
            assertEquals(source.width, out.width)
            assertEquals(source.height, out.height)
            val luma = averageLuma(out)
            val rb = averageChannel(out, 16) - averageChannel(out, 0)
            assertTrue("${p.name} 亮度不得整体死黑 ($luma)", luma > 30f)
            assertTrue("${p.name} 亮度不得整体惨白 ($luma)", luma < 235f)
            assertTrue("${p.name} 亮度不应大幅偏离原图 ($luma vs $baseLuma)", kotlin.math.abs(luma - baseLuma) < 55f)
            assertTrue("${p.name} 红蓝通道不得严重拉偏 ($rb)", kotlin.math.abs(rb) < 70f)
        }
    }

    /** 测试结束务必还原 provider，避免污染其它用例。 */
    @After
    fun clearAiProvider() {
        SelectionMaskGenerator.provider = null
    }

    /**
     * 端到端证明「主体闪光」真的生效：注入一个把画面中心判为 AI 主体的假 provider，
     * 分别渲染带闪光图层的直闪预设、与剥离了 local 图层的同一 LUT，中心区域应被
     * 明显打亮，而边缘背景几乎不变（局部蒙版的作用域正确）。
     */
    @Test
    fun subjectFlashBrightensAiSelectedSubjectOnly() = runBlocking {
        // 假 AI：中心椭圆内是主体（概率 1），四周为背景（0）。椭圆足够小，
        // 让「中心采样」完全落在主体内、「四角采样」完全落在主体外（含羽化带）。
        SelectionMaskGenerator.provider = SelectionAiProvider { _, _, _, side ->
            val n = side * side
            val s = FloatArray(n)
            for (y in 0 until side) for (x in 0 until side) {
                val u = (x + 0.5f) / side - 0.5f
                val v = (y + 0.5f) / side - 0.5f
                s[y * side + x] = if ((u * u) / 0.0256f + (v * v) / 0.0256f < 1f) 1f else 0f
            }
            MlMaps(side, s, FloatArray(n))
        }
        val flash = presets.first { it.filmLook == DazzFilmLut.LOOK_FLASH_PORTRAIT }
        val bare = flash.copy(adjustments = flash.adjustments.copy(local = com.fujikon.app.data.LocalAdjustments.Neutral))
        val src = subjectSource()
        val renderer = ImageRenderer()
        val withFlash = renderer.render(src, flash, forExport = false)
        val withoutFlash = renderer.render(src, bare, forExport = false)

        val cw = lumaPatch(withFlash, cx = true)
        val cwo = lumaPatch(withoutFlash, cx = true)
        val ew = lumaPatch(withFlash, cx = false)
        val ewo = lumaPatch(withoutFlash, cx = false)
        assertTrue("AI 主体中心应被闪光明显打亮（with=$cw vs without=$cwo）", cw - cwo > 6f)
        assertTrue("背景中心之外应几乎不受影响（with=$ew vs without=$ewo）", kotlin.math.abs(ew - ewo) < 4f)
    }

    /** 中性偏灰的大图，便于观察提亮；右上角为正方形构图。 */
    private fun subjectSource(): Bitmap {
        val width = 96
        val height = 96
        val pixels = IntArray(width * height) { (0xFF shl 24) or (110 shl 16) or (110 shl 8) or 110 }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    /** 取中心小方阵（主体）或四角小方阵（背景）的平均亮度。 */
    private fun lumaPatch(bitmap: Bitmap, cx: Boolean): Float {
        val w = bitmap.width; val h = bitmap.height
        val px = IntArray(w * h)
        bitmap.getPixels(px, 0, w, 0, 0, w, h)
        var sum = 0f; var count = 0
        for (y in 0 until h) for (x in 0 until w) {
            val inCenter = x in (w * 0.44f).toInt()..(w * 0.56f).toInt() &&
                y in (h * 0.44f).toInt()..(h * 0.56f).toInt()
            val inCorner = (x < w * 0.16f || x > w * 0.84f) && (y < h * 0.16f || y > h * 0.84f)
            val include = if (cx) inCenter else inCorner
            if (include) {
                val c = px[y * w + x]
                sum += ((c shr 16) and 0xFF) * 0.299f + ((c shr 8) and 0xFF) * 0.587f + (c and 0xFF) * 0.114f
                count++
            }
        }
        return sum / count.coerceAtLeast(1)
    }

    private fun neutralSource(): Bitmap {
        val width = 32
        val height = 32
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val base = 40 + x * 6
                pixels[y * width + x] = (0xFF shl 24) or
                    (base.coerceAtMost(255) shl 16) or
                    (base.coerceAtMost(255) shl 8) or
                    ((base + 8).coerceAtMost(255))
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun averageLuma(bitmap: Bitmap): Float {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return pixels.map {
            ((it shr 16) and 0xFF) * 0.299f +
                ((it shr 8) and 0xFF) * 0.587f +
                (it and 0xFF) * 0.114f
        }.average().toFloat()
    }

    private fun averageChannel(bitmap: Bitmap, shift: Int): Float {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return pixels.map { (it shr shift) and 0xFF }.average().toFloat()
    }
}
