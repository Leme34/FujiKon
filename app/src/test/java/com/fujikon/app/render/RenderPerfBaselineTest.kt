package com.fujikon.app.render

import android.graphics.Bitmap
import com.fujikon.app.data.EditAdjustments
import com.fujikon.app.data.Preset
import com.fujikon.app.dazz.DazzFilmLut
import com.fujikon.app.dazz.builtInDazzFujiPresets
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 1.6.96 性能记录：用「接近相机照片分辨率」的合成图记录整条管线的耗时，
 * 供 C(邻域/pass) / D(3D LUT 采样) 优化前后对比。这里只设宽松上界防止
 * 算法级退化（例如邻域采样从 O(1) 退化到 O(n)），真机耗时以实测为准。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RenderPerfBaselineTest {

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

    private suspend fun medianMs(repeat: Int, block: suspend () -> Unit): Long {
        repeat(2) { block() } // warmup
        val s = LongArray(repeat)
        repeat(repeat) {
            val t0 = System.nanoTime()
            block()
            s[it] = (System.nanoTime() - t0) / 1_000_000L
        }
        s.sort()
        return s[s.size / 2]
    }

    @Test
    fun pipelineOnCameraSizedPhotoIsBounded() = runBlocking {
        // 观察用尺寸：长边 2000（接近预览上限 2048）；导出真机走更长边，
        // 但算子复杂度与像素数线性，此尺寸足以暴露算法级退化。
        val w = 1500
        val h = 2000
        val src = photo(w, h)
        val renderer = ImageRenderer()
        val film = builtInDazzFujiPresets().first { it.filmLook == DazzFilmLut.LOOK_FXN_R }

        val plainMs = medianMs(3) { renderer.render(src, film, false) }
        val heavy = film.copy(
            adjustments = film.adjustments.copy(denoise = 70f, clarity = 45f, texture = 30f)
        )
        val heavyMs = medianMs(3) { renderer.render(src, heavy, false) }
        println("PERF ${w}x${h}: plain=${plainMs}ms heavy=${heavyMs}ms")

        // 只防算法级灾难：2000 长边、多核下即便模拟器也应在数秒内。
        assertTrue("纯胶片 look 渲染退化到 ${plainMs}ms", plainMs < 20_000L)
        assertTrue("重型调节(降噪+清晰度+纹理)渲染退化到 ${heavyMs}ms", heavyMs < 40_000L)
    }
}
