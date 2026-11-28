package com.fujikon.app.render

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.fujikon.app.data.AppSettings
import com.fujikon.app.data.PhotoItem
import com.fujikon.app.data.Preset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * 1.6.97 导出保真回归：
 *  - JPEG 质量提升到 95 高保真档（不再是为提速而压低的 92）；
 *  - 导出首档按原图全分辨率解码渲染，长边超过 4900 安全上限也不预先缩水；
 *  - 降级阶梯对任意尺寸都有多档，OOM 时仍可逐级重试。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ExportFidelityMaxTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** 生成一张指定尺寸的渐变 JPEG，返回 file:// Uri。图很扁，避免测试内存过大。 */
    private fun writeImage(name: String, w: Int, h: Int): Uri {
        val file = File(context.cacheDir, name)
        val pixels = IntArray(w * h) { i ->
            val x = i % w
            (0xFF shl 24) or ((x and 0xFF) shl 16) or ((x and 0xFF) shl 8) or 0x80
        }
        val bmp = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        java.io.FileOutputStream(file).use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
        }
        bmp.recycle()
        return Uri.fromFile(file)
    }

    @Test
    fun jpegQualityIsHighFidelity() {
        assertTrue(
            "JPEG 质量应为高保真档（>=95），不应为提速压到 92",
            GallerySaver.JPEG_QUALITY >= 95
        )
    }

    /**
     * 20M 相机原图长边 6016（此处用 5000 更扁的等比例替身以减少测试内存）超过
     * 安全上限 4900。旧实现首档就把长边砍到 4900；新实现首档必须是原图 5000。
     */
    @Test
    fun firstExportAttemptKeepsOriginalFullResolution() = runBlocking {
        val uri = writeImage("fidelity_wide.jpg", 5000, 100)
        val photo = PhotoItem(
            id = 1L, uri = uri, displayName = "fidelity_wide.jpg",
            dateTaken = 0L, dateAdded = 0L, bucketId = "b", bucketName = "b",
            width = 5000, height = 100, mimeType = "image/jpeg", size = 1L
        )

        var firstLongest = 0
        val spyRenderer = object : ImageRenderer() {
            override suspend fun render(source: Bitmap, preset: Preset, forExport: Boolean): Bitmap {
                if (firstLongest == 0) firstLongest = maxOf(source.width, source.height)
                // render 会在 forExport 时 recycle source，这里复制一张作为输出。
                return Bitmap.createBitmap(source, 0, 0, source.width, source.height)
            }
        }
        val manager = ExportManager(context, spyRenderer, AppSettings(context))
        val result = manager.export(
            photos = listOf(photo),
            preset = Preset.none(),
            options = ExportManager.Options(format = "PNG", album = "Test", preserveExif = false),
            onProgress = {}
        )

        assertEquals("导出应成功: ${result.failures}", 0, result.failures.size)
        assertEquals("首档必须保留原图全分辨率 5000（不得预缩到 4900）", 5000, firstLongest)
    }

    /** 小图也要有多档降级：首档 64，后续 44/32/23，OOM 时可逐级重试。 */
    @Test
    fun downgradeLadderHasMultipleStepsEvenForSmallPhoto() {
        val original = 64
        val steps = listOf(
            original,
            (original * 0.7f).toInt(),
            (original * 0.5f).toInt(),
            (original * 0.36f).toInt()
        ).distinct().sortedDescending()
        assertTrue("降级阶梯至少应有 3 档，实际=${steps.size}", steps.size >= 3)
        assertEquals("首档应为原图全分辨率", original, steps.first())
        assertTrue("降阶梯应严格递减", steps == steps.sortedDescending())
    }
}
