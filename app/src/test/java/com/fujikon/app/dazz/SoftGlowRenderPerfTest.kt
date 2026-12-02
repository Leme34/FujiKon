package com.fujikon.app.dazz

import android.graphics.Bitmap
import com.fujikon.app.render.ImageRenderer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 柔光预设必须走「3D LUT + 降采样光晕」的快路径，不能退化到分钟级。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SoftGlowRenderPerfTest {

    @Test
    fun softGlowRendersQuickly() = runBlocking {
        val w = 1200; val h = 800 // ≈1M 像素，接近预览尺寸
        val pixels = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            val r = (x * 255 / w)
            val g = (y * 255 / h)
            val b = (x * 3 + y * 5) and 0xFF
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        fun source() = Bitmap.createBitmap(pixels.copyOf(), w, h, Bitmap.Config.ARGB_8888)
        val renderer = ImageRenderer()
        val soft = builtInDazzFujiPresets().first { it.filmLook == DazzFilmLut.LOOK_SOFT_GLOW }

        repeat(2) { renderer.render(source(), soft, false) }
        val samples = LongArray(5)
        repeat(samples.size) {
            val t0 = System.nanoTime()
            renderer.render(source(), soft, false)
            samples[it] = (System.nanoTime() - t0) / 1_000_000L
        }
        samples.sort()
        val median = samples[samples.size / 2]
        assertTrue("柔光渲染退化到 ${median}ms（${w}x${h}）", median < 600L)
    }
}
