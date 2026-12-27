package com.fujikon.app.render

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.roundToInt

/**
 * 1.6.112：轻量头部解析必须与 v1.6.110 的 ExifInterface + decodeBounds
 * 给出完全一致的方向/尺寸与解码像素，确保 IO 提速零画质影响。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class JpegDecodeHeaderTest {

    private lateinit var context: Application
    private lateinit var source: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        source = File(context.cacheDir, "header_source.jpg")
        javaClass.getResourceAsStream("/test_photo.jpg")!!.use { input ->
            source.outputStream().use { output -> input.copyTo(output) }
        }
    }

    @After
    fun tearDown() {
        source.delete()
        File(context.cacheDir, "header_plain.jpg").delete()
    }

    @Test
    fun headerMatchesExifInterfaceAndBounds() {
        val info = source.inputStream().use { JpegDecodeHeader.read(it) }
        assertNotNull(info)
        val exif = ExifInterface(source.absolutePath)
        val bounds = BitmapLoader.readBounds(context, Uri.fromFile(source))!!
        assertEquals("宽高必须与 decodeBounds 一致", bounds.first, info!!.width)
        assertEquals("高必须与 decodeBounds 一致", bounds.second, info.height)
        assertEquals(
            "方向必须与 ExifInterface 一致",
            exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL),
            info.orientation
        )
        assertEquals(
            "readOrientation 必须与 ExifInterface 一致",
            exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL),
            BitmapLoader.readOrientation(context, Uri.fromFile(source))
        )
    }

    @Test
    fun previewPixelsMatchV16110Reference() = runBlocking {
        // 带 EXIF 旋转的样本：快路径尺寸必须与 1.6.110 一致
        val rotated = BitmapLoader.decodePreview(context, Uri.fromFile(source), maxDimension = 256)
        assertNotNull(rotated)
        assertEquals(48, rotated!!.width)
        assertEquals(64, rotated.height)
        rotated.recycle()

        // 剥离 APP1 得到无 EXIF 图后逐像素对比快路径与 1.6.110 参考解码实现
        // （Robolectric 的 matrix 变换位图不支持 getPixels，故在无旋转图上比对像素）
        val plain = File(context.cacheDir, "header_plain.jpg")
        val src = source.readBytes()
        var pos = 2
        var app1Start = -1
        var app1End = -1
        while (pos + 4 < src.size && src[pos] == 0xFF.toByte()) {
            val marker = src[pos + 1].toInt() and 0xFF
            val len = ((src[pos + 2].toInt() and 0xFF) shl 8) or (src[pos + 3].toInt() and 0xFF)
            if (marker == 0xDA) break
            if (marker == 0xE1 && app1Start < 0) {
                app1Start = pos
                app1End = pos + 2 + len
                pos = app1End
                continue
            }
            pos += 2 + len
        }
        plain.writeBytes(
            if (app1Start >= 0) src.copyOfRange(0, app1Start) + src.copyOfRange(app1End, src.size)
            else src
        )
        val uri = Uri.fromFile(plain)
        val fast = BitmapLoader.decodePreview(context, uri, maxDimension = 256)
        assertNotNull(fast)

        // v1.6.110 原始解码逻辑作为参考实现
        val orientation = ExifInterface(plain.absolutePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
        )
        val bounds = BitmapLoader.readBounds(context, uri)!!
        val decodedLongest = maxOf(bounds.first, bounds.second)
        val maxDimension = 256
        var sample = 1
        while (decodedLongest / (sample * 2) >= maxDimension) sample *= 2
        val sampledLongest = decodedLongest / sample
        val densityBase = 1000
        val targetDensity = if (sampledLongest > maxDimension) {
            (densityBase.toFloat() * maxDimension / sampledLongest).roundToInt().coerceAtLeast(1)
        } else densityBase
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = true
            inDensity = densityBase
            inTargetDensity = targetDensity
        }
        // 无 EXIF 时 0/1 均表示不旋转，二者对 applyOrientation 等价
        assertTrue(orientation == 0 || orientation == 1)
        val decoded = plain.inputStream().use { BitmapFactory.decodeStream(it, null, options) }!!
        val oriented = decoded
        val longest = maxOf(oriented.width, oriented.height)
        val reference = if (longest > maxDimension) {
            val scale = maxDimension.toFloat() / longest
            Bitmap.createScaledBitmap(
                oriented,
                (oriented.width * scale).roundToInt().coerceAtLeast(1),
                (oriented.height * scale).roundToInt().coerceAtLeast(1),
                true
            )
        } else oriented

        assertEquals(reference.width, fast!!.width)
        assertEquals(reference.height, fast.height)
        val a = IntArray(reference.width * reference.height)
        val b = IntArray(fast.width * fast.height)
        reference.getPixels(a, 0, reference.width, 0, 0, reference.width, reference.height)
        fast.getPixels(b, 0, fast.width, 0, 0, fast.width, fast.height)
        assertArrayEquals("解码像素必须与 1.6.110 逐位一致", a, b)
        fast.recycle()
    }
}
