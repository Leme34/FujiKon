package com.fujikon.app.render

import android.graphics.Bitmap
import com.fujikon.app.data.EditAdjustments
import com.fujikon.app.data.Preset
import com.fujikon.app.dazz.DazzFilmLut
import com.fujikon.app.dazz.builtInDazzFujiPresets
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 1.6.111 效率优化回归：
 *  - 降噪预计算表 / 一次算好的柔光网格必须与整帧快照版本逐像素等价；
 *  - 24bit 精确点链缓存（跨帧复用）必须与串行路径逐像素零误差；
 *  - 并行度自适应，避免固定 8 协程在真机上争抢内存带宽。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RenderEfficiencyTest {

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

    @Test
    fun denoiseRowsMatchFullFrameSnapshotExactly() {
        val w = 64; val h = 48
        val src = IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            (0xFF shl 24) or (((x * 17 + y * 7) and 0xFF) shl 16) or
                (((y * 29 + x * 3) and 0xFF) shl 8) or ((x * y * 5) and 0xFF)
        }
        val params = QualityOperators.prepareDenoise(80f)!!
        val expected = src.copyOf()
        QualityOperators.applyDenoise(expected, w, h, 80f, null, src.copyOf())
        val actual = src.copyOf()
        val snapshot = src.copyOf()
        for (from in 0 until h step 11) {
            QualityOperators.applyDenoiseWithSnapshot(
                actual, w, h, params, snapshot, from, minOf(h, from + 11), null
            )
        }
        assertArrayEquals("分段降噪必须与整帧一次调用逐像素等价", expected, actual)
    }

    @Test
    fun softGlowGridMatchesLegacyFullPassExactly() {
        val w = 80; val h = 60
        val src = IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            (0xFF shl 24) or (((x * 200 / w) and 0xFF) shl 16) or
                (((y * 220 / h) and 0xFF) shl 8) or ((x * 3 + y * 5) and 0xFF)
        }
        val expected = src.copyOf()
        QualityOperators.applySoftGlow(expected, w, h, 70f, src, null)
        val actual = src.copyOf()
        val grid = QualityOperators.prepareGlowGrid(src, w, h, 70f, null)!!
        QualityOperators.applyGlowRows(actual, w, grid, null)
        assertArrayEquals("一次算好的光晕网格必须与旧全量 pass 逐像素等价", expected, actual)
    }

    @Test
    fun exact24BitCacheMatchesSerialPixelForPixel() = runBlocking {
        val film = builtInDazzFujiPresets().first { it.filmLook == DazzFilmLut.LOOK_FXN_R }
        val bw = 1365; val bh = 2048
        val heavy = film.copy(adjustments = film.adjustments.copy(
            exposure = 0.35f, contrast = 18f, temperature = 12f,
            vibrance = 15f, vignette = -15f, grain = 20f
        ))
        val renderer = ImageRenderer()
        val cachedResult = renderer.render(photo(bw, bh), heavy, false)
        // 同参数第二次渲染命中跨帧缓存
        val warmResult = renderer.render(photo(bw, bh), heavy, false)
        val exactResult = renderer.run {
            parallelRowsEnabled = false
            render(photo(bw, bh), heavy, false)
        }
        val a = IntArray(bw * bh)
        val b = IntArray(bw * bh)
        val c = IntArray(bw * bh)
        cachedResult.getPixels(a, 0, bw, 0, 0, bw, bh)
        warmResult.getPixels(b, 0, bw, 0, 0, bw, bh)
        exactResult.getPixels(c, 0, bw, 0, 0, bw, bh)
        assertArrayEquals("24bit 精确缓存必须与串行点链逐像素完全相同", c, a)
        assertArrayEquals("跨帧复用必须与首次渲染逐像素完全相同", a, b)
    }

    @Test
    fun parallelThreadsIsAdaptive() {
        val renderer = ImageRenderer()
        assertEquals("默认自适应", 0, renderer.parallelThreads)
    }
}
