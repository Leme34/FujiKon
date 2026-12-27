package com.fujikon.app.render

import android.graphics.Bitmap
import androidx.exifinterface.media.ExifInterface
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class JpegExifInjectionTest {

    private fun sampleBytes(): ByteArray =
        javaClass.getResourceAsStream("/test_photo.jpg")!!.use { it.readBytes() }

    @Test
    fun headerReadsOrientationDimensionsDateAndExif() {
        val info = JpegHeaderReader.read(ByteArrayInputStream(sampleBytes()))
        assertNotNull(info)
        assertEquals(64, info!!.width)
        assertEquals(48, info.height)
        assertEquals(ExifInterface.ORIENTATION_ROTATE_90, info.orientation)
        assertNotNull(info.app1)
        assertNotNull(info.dateTaken)
        assertEquals("20250504_102030", ExifWriter.formatDate(info.dateTaken!!))
    }

    @Test
    fun streamInjectionPreservesExifAndImageBytesExactly() {
        val info = JpegHeaderReader.read(ByteArrayInputStream(sampleBytes()))!!
        val app1 = ExifInjector.prepare(info, 120, 90)
        assertNotNull("完整 APP1 必须可注入", app1)

        val w = 120; val h = 90
        val pixels = IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            (0xFF shl 24) or (((x * 2) and 0xFF) shl 16) or (((y * 2) and 0xFF) shl 8) or ((x + y) and 0xFF)
        }
        val bitmap = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)

        val plain = ByteArrayOutputStream()
        assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, plain))

        val injected = ByteArrayOutputStream()
        val wrapped = ExifInjector.WrappedOutputStream(injected, app1!!)
        assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, wrapped))
        assertTrue("必须完成 APP1 注入", wrapped.injected)
        val bytes = injected.toByteArray()

        val file = File.createTempFile("fujikon_exif_test", ".jpg")
        try {
            file.writeBytes(bytes)
            val exif = ExifInterface(file.absolutePath)
            assertEquals("NIKON CORPORATION", exif.getAttribute(ExifInterface.TAG_MAKE))
            assertEquals("NIKON Z 6", exif.getAttribute(ExifInterface.TAG_MODEL))
            assertEquals("2025:05:04 10:20:30", exif.getAttribute(ExifInterface.TAG_DATETIME))
            assertEquals(
                ExifInterface.ORIENTATION_NORMAL.toString(),
                exif.getAttribute(ExifInterface.TAG_ORIENTATION)
            )
            // 轻量解析器同样能读回时间与方向（方向已从 6 原地修正为 1）。
            val parsed = JpegHeaderReader.read(ByteArrayInputStream(bytes))!!
            assertEquals(ExifInterface.ORIENTATION_NORMAL, parsed.orientation)
            assertEquals("20250504_102030", ExifWriter.formatDate(parsed.dateTaken!!))
        } finally {
            file.delete()
            bitmap.recycle()
        }

        // EXIF 段只插在 SOI 之后，JPEG 熵数据逐字节不变 → 解码像素完全一致。
        val a = decodeJpeg(plain.toByteArray())
        val b = decodeJpeg(bytes)
        assertArrayEquals(a, b)
    }

    private fun decodeJpeg(bytes: ByteArray): IntArray {
        val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        val out = IntArray(bmp.width * bmp.height)
        bmp.getPixels(out, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        bmp.recycle()
        return out
    }
}
