package com.fujikon.app.render

import android.graphics.Bitmap
import com.fujikon.app.dazz.DazzFilmLut
import com.fujikon.app.dazz.builtInDazzFujiPresets
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 1.6.112 滤镜效果黄金基准：锁定 v1.6.110 的全部内置胶片观感。
 *
 * 任何效率优化（缓存、并行、IO、解码）都不得改变这 7 套预设的逐像素输出；
 * 一旦点链或保存前的渲染路径发生偏移，本测试立即失败。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PresetFidelityParityTest {

    /** v1.6.110 逐预设逐像素 FNV 指纹（96×72 标准测试图，串行精确路径）。 */
    private val golden110 = mapOf(
        "FXN R · 经典负片" to -7178797401281568607L,
        "Classic U · 冷调胶片" to 4632409095877321130L,
        "Nostalgic Neg · 怀旧负片" to 2298728084391983608L,
        "OFM R · 理光负片" to -2636408639398183366L,
        "Flash · 胶片直闪人像" to -1751872642056513784L,
        "柔光 · 氛围感" to 8033193107261635407L,
        "蓝调 · 冬日人像" to -9055491109661821518L
    )

    private fun photo(w: Int, h: Int): Bitmap {
        val pixels = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            val r = ((x * 977 + y * 31) and 0xFF)
            val g = ((y * 613 + x * 17) and 0xFF)
            val b = ((x * 3 + y * 5 + (x xor y)) and 0xFF)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun fingerprint(bitmap: Bitmap): Long {
        val px = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(px, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        var h = 1099511628211L
        for (v in px) h = (h xor (v.toLong() and 0xFFFFFFFFL)) * 0x100000001b3L
        return h
    }

    @Test
    fun allBuiltInLooksMatchV16110PixelForPixel() = runBlocking {
        val presets = builtInDazzFujiPresets()
        assertEquals("内置预设数量变化", golden110.size, presets.size)
        for (preset in presets) {
            val expected = golden110[preset.name]
                ?: throw AssertionError("新增预设需要登记 1.6.110 基准: ${preset.name}")
            for (parallel in listOf(false, true)) {
                val renderer = ImageRenderer()
                renderer.parallelRowsEnabled = parallel
                val actual = fingerprint(renderer.render(photo(96, 72), preset, false))
                assertEquals("${preset.name} (parallel=$parallel) 效果偏离 1.6.110", expected, actual)
            }
        }
    }

    @Test
    fun largeImageParallelMatchesSerialExactly() = runBlocking {
        val w = 1100; val h = 1100
        for (preset in builtInDazzFujiPresets()) {
            val serialRenderer = ImageRenderer().apply { parallelRowsEnabled = false }
            val serial = serialRenderer.render(photo(w, h), preset, false)
            val parallelRenderer = ImageRenderer().apply { parallelRowsEnabled = true }
            val parallel = parallelRenderer.render(photo(w, h), preset, false)
            assertEquals("${preset.name} 大图并行/串行像素不一致", fingerprint(serial), fingerprint(parallel))
        }
    }

    @Test
    fun heavyAdjustmentsParallelMatchesSerialExactly() = runBlocking {
        val w = 1100; val h = 1100
        val base = builtInDazzFujiPresets().first { it.filmLook == DazzFilmLut.LOOK_FXN_R }
        val heavy = base.copy(
            adjustments = base.adjustments.copy(
                exposure = 0.35f, contrast = 18f, temperature = 12f,
                vibrance = 15f, vignette = -15f, grain = 20f, denoise = 45f,
                softGlow = 30f, clarity = 25f, texture = 15f
            )
        )
        val serialRenderer = ImageRenderer().apply { parallelRowsEnabled = false }
        val serial = serialRenderer.render(photo(w, h), heavy, false)
        val parallelRenderer = ImageRenderer().apply { parallelRowsEnabled = true }
        val parallel = parallelRenderer.render(photo(w, h), heavy, false)
        assertEquals("重调节参数并行/串行像素不一致", fingerprint(serial), fingerprint(parallel))
    }
}
