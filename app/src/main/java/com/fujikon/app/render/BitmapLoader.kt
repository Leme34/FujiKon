package com.fujikon.app.render

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import java.io.BufferedInputStream
import java.io.InputStream

/** Decodes gallery images with EXIF rotation applied and sane memory limits. */
object BitmapLoader {

    private const val HEADER_MARK_LIMIT = JpegDecodeHeader.SCAN_LIMIT

    /**
     * 1.6.112：一次打开 URI 流完成「轻量 JPEG 头部解析（方向/尺寸）→ reset → 解码」，
     * 取代原来先 ExifInterface 全文件读取 + decodeBounds + decodeStream 三次打开。
     * 非 JPEG 或 reset 失败自动回退原兼容路径，解码参数与输出像素逐位不变。
     */
    private fun <T> withDecodedHeader(
        context: Context,
        uri: Uri,
        fast: (InputStream, JpegDecodeHeader.Info) -> T?,
        fallback: () -> T?
    ): T? {
        val first = context.contentResolver.openInputStream(uri) ?: return null
        first.use { raw ->
            val buffered = BufferedInputStream(raw, 64 * 1024)
            buffered.mark(HEADER_MARK_LIMIT)
            val header = JpegDecodeHeader.read(buffered)
            if (header != null) {
                try {
                    buffered.reset()
                    return fast(buffered, header)
                } catch (_: Exception) {
                    // mark 失效或流不支持 reset：落入兼容路径
                }
            }
        }
        return fallback()
    }

    /** 与 1.6.110 完全相同的预览采样与密度精调参数。 */
    private fun previewOptions(decodedLongest: Int, maxDimension: Int): BitmapFactory.Options {
        var sample = 1
        while (decodedLongest / (sample * 2) >= maxDimension) sample *= 2
        val sampledLongest = decodedLongest / sample
        val densityBase = 1000
        val targetDensity = if (sampledLongest > maxDimension) {
            (densityBase.toFloat() * maxDimension / sampledLongest)
                .roundToInt().coerceAtLeast(1)
        } else densityBase
        return BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = true
            inDensity = densityBase
            inTargetDensity = targetDensity
        }
    }

    private fun finishPreview(decoded: Bitmap, orientation: Int, maxDimension: Int): Bitmap {
        val oriented = applyOrientation(decoded, orientation)
        val longest = max(oriented.width, oriented.height)
        return if (longest > maxDimension) {
            val scale = maxDimension.toFloat() / longest
            Bitmap.createScaledBitmap(
                oriented,
                (oriented.width * scale).roundToInt().coerceAtLeast(1),
                (oriented.height * scale).roundToInt().coerceAtLeast(1),
                true
            ).also { if (it !== oriented) oriented.recycle() }
        } else oriented
    }

    /**
     * 预览解码（1.6.67 性能重写）。
     *
     * 旧实现有一次数量级性能事故：sample 公式用 `maxDimension * 2` 做阈值，
     * 对 3384×6016 这类竖拍大图（长边 6016）在 4096 上限下算出 sample=1，
     * 于是**全分辨率解码 2000 万像素**；随后 applyOrientation 做一次 2000 万
     * 像素整图旋转拷贝，createScaledBitmap 又做一次整图缩放拷贝。三次大分配
     * 在低内存真机上引发剧烈 GC 抖动，点一次预设预览要转很久。
     *
     * 新实现三点改进：
     *  1) sample 公式按「解码后最长边 >= maxDimension 的最小 2 的幂」反推，
     *     配合 inScaled/inTargetDensity 让解码器一步到位缩到目标附近，从源头
     *     避免全分辨率解码（配合下调后的预览上限，6016 竖拍走 sample=2）。
     *  2) 旋转与缩放合并为**一次** Matrix 变换，只分配一张目标位图，彻底
     *     消除中间的两份整图拷贝。
     *  3) 输出尺寸语义不变：最长边 <= maxDimension，EXIF 旋转生效。
     */
    suspend fun decodePreview(context: Context, uri: Uri, maxDimension: Int = 1800): Bitmap? =
        withContext(Dispatchers.IO) {
            runCatching {
                withDecodedHeader(
                    context, uri,
                    fast = { stream, header ->
                        // 长边不随 90° 旋转改变（只是宽高互换），故直接用解码坐标的长边。
                        val decodedLongest = max(header.width, header.height)
                        val options = previewOptions(decodedLongest, maxDimension)
                        val decoded = BitmapFactory.decodeStream(stream, null, options)
                            ?: return@withDecodedHeader null
                        finishPreview(decoded, header.orientation, maxDimension)
                    },
                    fallback = {
                        val orientation = readOrientation(context, uri)
                        val bounds = readBounds(context, uri) ?: return@withDecodedHeader null
                        val options = previewOptions(max(bounds.first, bounds.second), maxDimension)
                        val decoded = context.contentResolver.openInputStream(uri)?.use {
                            BitmapFactory.decodeStream(it, null, options)
                        } ?: return@withDecodedHeader null
                        finishPreview(decoded, orientation, maxDimension)
                    }
                )
            }.getOrNull()
        }

    suspend fun decodeFull(context: Context, uri: Uri, maxPixels: Long = maxExportPixels()): Bitmap? =
        withContext(Dispatchers.IO) {
            runCatching {
                withDecodedHeader(
                    context, uri,
                    fast = { stream, header ->
                        var sample = 1
                        while ((header.width.toLong() / sample) * (header.height.toLong() / sample) > maxPixels) {
                            sample *= 2
                        }
                        val options = BitmapFactory.Options().apply {
                            inSampleSize = sample
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                        }
                        val decoded = BitmapFactory.decodeStream(stream, null, options)
                            ?: return@withDecodedHeader null
                        applyOrientation(decoded, header.orientation)
                    },
                    fallback = {
                        val orientation = readOrientation(context, uri)
                        val bounds = readBounds(context, uri) ?: return@withDecodedHeader null
                        var sample = 1
                        while ((bounds.first.toLong() / sample) * (bounds.second.toLong() / sample) > maxPixels) {
                            sample *= 2
                        }
                        val options = BitmapFactory.Options().apply {
                            inSampleSize = sample
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                        }
                        val decoded = context.contentResolver.openInputStream(uri)?.use {
                            BitmapFactory.decodeStream(it, null, options)
                        } ?: return@withDecodedHeader null
                        applyOrientation(decoded, orientation)
                    }
                )
            }.getOrNull()
        }

    /**
     * 把最长边缩放到 [maxLongest] 像素后解码整图，用于导出（含 OOM 降级重试）。
     *
     * 1.6.71 画质修复：旧实现只用 2 的幂采样
     * `while (longest / sample > maxLongest) sample *= 2`，会把尺寸断崖式砍到
     * 「大于 maxLongest 的最小 2 的幂分之一」。例如 6016 长图、上限 4900 时
     * 算出 sample=2 → 实际只有 3008px（比上限少 39%），叠加旧并发再砍半后
     * 十几 MP 原图只剩约 1.5MP，导出仅几百 K。
     *
     * 新实现两步：先用 2 的幂采样保证「解码后仍 >= 上限」（不过度解码），
     * 再用 inDensity/inTargetDensity 在**同一次解码**里精确缩放到上限，
     * 使输出最长边尽可能贴近 [maxLongest]，画质最大化。永不放大。
     */
    suspend fun decodeFullLimited(
        context: Context,
        uri: Uri,
        maxLongest: Int = maxExportLongest()
    ): Bitmap? = withContext(Dispatchers.IO) {
        // 1.6.97：OOM 必须透传给导出端的逐级降级重试，不能被吞成 null
        // （吞掉会把「内存不足」误报为「无法读取照片」并放弃保真降级）。
        // 其余解码异常仍按既有语义返回 null。
        try {
            withDecodedHeader(
                context, uri,
                fast = { stream, header ->
                    val options = previewOptions(max(header.width, header.height), maxLongest)
                    val decoded = BitmapFactory.decodeStream(stream, null, options)
                        ?: return@withDecodedHeader null
                    applyOrientation(decoded, header.orientation)
                },
                fallback = {
                    val orientation = readOrientation(context, uri)
                    val bounds = readBounds(context, uri) ?: return@withDecodedHeader null
                    val options = previewOptions(max(bounds.first, bounds.second), maxLongest)
                    val decoded = context.contentResolver.openInputStream(uri)?.use {
                        BitmapFactory.decodeStream(it, null, options)
                    } ?: return@withDecodedHeader null
                    applyOrientation(decoded, orientation)
                }
            )
        } catch (e: OutOfMemoryError) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    fun readOrientation(context: Context, uri: Uri): Int {
        // 1.6.112：JPEG 只读头部拿方向，不再让 ExifInterface 把整张原图读进内存；
        // 非 JPEG / 头部异常回退 ExifInterface 兼容路径。
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { raw ->
                val buffered = BufferedInputStream(raw, 64 * 1024)
                buffered.mark(HEADER_MARK_LIMIT)
                val header = JpegDecodeHeader.read(buffered)
                if (header != null) return header.orientation
            }
        }
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    }

    fun readBounds(context: Context, uri: Uri): Pair<Int, Int>? {
        // 1.6.112：JPEG 只读 SOF 头拿尺寸，免去 decodeBounds 打开并扫描流；
        // 非 JPEG / 异常头回退原 decodeBounds 兼容路径。
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { raw ->
                val buffered = BufferedInputStream(raw, 64 * 1024)
                buffered.mark(HEADER_MARK_LIMIT)
                val header = JpegDecodeHeader.read(buffered)
                if (header != null) return header.width to header.height
            }
        }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        }
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        return options.outWidth to options.outHeight
    }

    private fun applyOrientation(source: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(270f)
            else -> return source
        }
        return runCatching {
            Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
                .also { if (it !== source) source.recycle() }
        }.getOrDefault(source)
    }

    fun scaleForPreview(source: Bitmap, maxDimension: Int): Bitmap {
        val longest = max(source.width, source.height)
        if (longest <= maxDimension) return source
        val scale = maxDimension.toFloat() / longest
        return Bitmap.createScaledBitmap(
            source,
            (source.width * scale).roundToInt().coerceAtLeast(1),
            (source.height * scale).roundToInt().coerceAtLeast(1),
            true
        )
    }

    fun thumbnailSize(width: Int, height: Int, target: Int): Pair<Int, Int> {
        val longest = max(width, height)
        if (longest <= 0) return target to target
        val scale = min(1f, target.toFloat() / longest)
        return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
    }

    /**
     * 全分辨率导出时的安全像素上限。
     *
     * 旧实现把 `maxMemory() / 10` 当成「像素数」使用：maxMemory() 是字节数
     * （largeHeap 设备可达 512MB），/10 得到约 53M，随后又被 clamp 到 36M 像素。
     * 而渲染管线同一时刻实际持有的全帧副本约为 16~20 字节/像素
     * （pixels 4B + 输出 Bitmap 4B + 解码临时 4B + 可选的降噪快照 / 原图副本 /
     * 亮度平面），所以 36M 像素 ≈ 600MB，远超 heap → 必然 OOM、进程被杀、
     * 弹窗消失。这里按「可用堆 × 余量系数 ÷ 峰值字节/像素」反推一个真实
     * 安全上限：内存够就尽量保留原分辨率，内存不够才降，绝不硬扛到 OOM。
     */
    fun maxExportPixels(): Long {
        val maxMem = Runtime.getRuntime().maxMemory().coerceAtLeast(64_000_000L)
        val peakBytesPerPixel = 18L // 含降噪快照 / 原图副本等可选副本的保守峰值
        val usable = (maxMem * 0.55).toLong() // 留 45% 给系统与其他对象 / 碎片
        return (usable / peakBytesPerPixel).coerceIn(8_000_000L, 24_000_000L)
    }

    /** 与 [maxExportPixels] 配套的最长边上限（按面积反推），用于 [decodeFullLimited]。 */
    fun maxExportLongest(): Int {
        val px = maxExportPixels()
        // 取正方形近似的最长边
        return kotlin.math.sqrt(px.toDouble()).toInt().coerceIn(2600, 4900)
    }
}
