package com.fujikon.app.render

import android.content.Context
import android.net.Uri
import com.fujikon.app.data.AppSettings
import com.fujikon.app.data.PhotoItem
import com.fujikon.app.data.Preset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext

/** Renders and saves a batch of photos, each with its own resulting preset. */
class ExportManager(
    private val context: Context,
    private val renderer: ImageRenderer,
    private val settings: AppSettings
) {

    data class Options(
        val format: String = "JPEG",
        val album: String = "FujiKon",
        val preserveExif: Boolean = true
    )

    data class Progress(
        val done: Int,
        val total: Int,
        val currentName: String,
        /** 单张内的阶段：""（总览）/ "解码" / "渲染" / "写入相册"，用于让用户看到进度在动。 */
        val stage: String = ""
    )

    data class Result(
        val saved: List<Uri>,
        val failures: List<String>
    )

    /** 批量导出的并发度（内存安全前提下算得）。 */
    private data class Parallelism(val permits: Int)

    suspend fun export(
        photos: List<PhotoItem>,
        /** Fallback for photos without an entry in [presetsByPhoto]. */
        preset: Preset,
        options: Options,
        /**
         * Final images produced by one-tap AI retouching. When a photo has an
         * entry here the local renderer is skipped entirely: the AI output is
         * already the finished photo and must not have the preset applied again.
         */
        finalImageUris: Map<Long, Uri> = emptyMap(),
        /**
         * Per-photo grades produced by individual editing. Batch apply only
         * happens once, when the gallery's "下一步" seeds every selected photo
         * with the chosen preset; afterwards each photo is edited on its own,
         * so exporting must use each photo's own look instead of one shared
         * preset. Empty means the legacy single-preset behaviour.
         */
        presetsByPhoto: Map<Long, Preset> = emptyMap(),
        onProgress: (Progress) -> Unit
    ): Result = withContext(Dispatchers.Default) {
        // 1.6.68: 批量导出由「逐张串行」改为「受内存约束的有界并发」。
        // 旧实现一张一张走完 解码→渲染→JPEG100 编码→写相册，多核完全闲置，
        // 十几张大图要累加十几张的单张耗时。
        //
        // 关键约束：单张全分辨率导出峰值约占可用堆的 55%（见
        // BitmapLoader.maxExportPixels），直接并发多张必然 OOM。这里按
        // 「并发数 P × 单张像素 ≈ 原单张像素」把单张解码最长边下调 √P，
        // 使总内存基本恒定，却让多张的单线程阶段（JPEG 解码 / quality100
        // 编码 / 相册写入）在多个核心上重叠。render 内部本就多核并行，
        // 外层并发的主要收益来自这些原本串行的单线程阶段。
        //
        // 每张仍独立走 [exportOne] 的 OOM 逐级降级重试，因此并发不会牺牲
        // 成功率；信号量限制在途张数，进度用原子计数只增不减。
        // 1.6.97 保真：预读每张原图最长边（inJustDecodeBounds，开销极小）。
        // 首档一律按原图全分辨率导出，绝不预先缩水；只有当原图超过安全上限
        // 且存在多张大图时才改串行，避免并发全分辨率位图触发 OOM 降级。
        val originalBounds = photos.map { photo ->
            val w = photo.width
            val h = photo.height
            if (w > 0 && h > 0) {
                w to h
            } else {
                BitmapLoader.readBounds(context, photo.uri) ?: run {
                    val safe = BitmapLoader.maxExportLongest()
                    safe to safe
                }
            }
        }
        val originalLongests = originalBounds.map { maxOf(it.first, it.second) }
        val parallel = parallelism(photos.size, originalLongests)
        val saved = Collections.synchronizedList(mutableListOf<Uri>())
        val failures = Collections.synchronizedList(mutableListOf<String>())
        val doneCount = AtomicInteger(0)
        val gate = Semaphore(parallel.permits)

        // 1.6.71：并发下多张照片的进度回调可能乱序到达（实测 4→3），进度条倒退。
        // 统一在此串行化并取 done 的历史最大值，保证对外发出的 done 单调不减。
        val progressLock = Any()
        var lastReported = 0
        val emit: (Progress) -> Unit = { p ->
            synchronized(progressLock) {
                val monotonic = maxOf(p.done, lastReported)
                lastReported = monotonic
                onProgress(p.copy(done = monotonic))
            }
        }

        emit(Progress(0, photos.size, "", ""))
        coroutineScope {
            photos.mapIndexed { index, photo ->
                async {
                    gate.withPermit {
                        coroutineContext.ensureActive()
                        val inFlight = doneCount.get()
                        emit(Progress(inFlight, photos.size, photo.displayName, ""))
                        val photoPreset = presetFor(photo.id, preset, presetsByPhoto)
                        val result = exportOne(
                            photo, photoPreset, options, originalBounds[index], finalImageUris,
                            inFlight, photos.size, emit
                        )
                        when (result) {
                            is OneResult.Saved -> saved.add(result.uri)
                            is OneResult.Failed -> failures.add(result.message)
                        }
                        val finished = doneCount.incrementAndGet()
                        emit(Progress(finished, photos.size, photo.displayName, ""))
                    }
                }
            }.awaitAll()
        }
        emit(Progress(photos.size, photos.size, "", ""))
        Result(saved, failures)
    }

    /**
     * 计算导出的 (并发度, 单张解码最长边上限)。
     *
     * 1.6.97 保真优先：单张上限不再硬性压到 4900，而是每张按自身原图全分辨率
     * 导出（见 [exportOne] 的降级阶梯），因此这里只决定「并发几张」：
     * - 只有一张：单张全分辨率，无需并发。
     * - 多张且原图都不大（最长边 <= 安全上限）：2 并发，张与张的解码/写入
     *   在双核上重叠提速（1.6.68 的诉求）。
     * - 多张且含大图（最长边 > 安全上限，如 6016 的 20M 相机原图）：改串行。
     *   两张全分辨率大图同时在堆会远超安全像素上限而触发 OOM 逐级降级
     *   （降级同样损画质、且重试更慢），串行反而「不缩水 + 不重试」更快。
     */
    private fun parallelism(photoCount: Int, originalLongests: List<Int>): Parallelism {
        val safe = BitmapLoader.maxExportLongest()
        val hasOversized = originalLongests.any { it > safe }
        val permits = if (photoCount <= 1 || hasOversized) 1 else 2
        return Parallelism(permits = permits)
    }

    private sealed interface OneResult {
        data class Saved(val uri: Uri) : OneResult
        data class Failed(val message: String) : OneResult
    }

    /**
     * 导出单张照片，并在内存不足(OOM)时按最长边逐级降级重试，保证「不失败」。
     * 非 OOM 错误（解码失败 / 编码失败）直接记为失败、不重试。
     */
    private suspend fun exportOne(
        photo: PhotoItem,
        preset: Preset,
        options: Options,
        originalBounds: Pair<Int, Int>,
        finalImageUris: Map<Long, Uri>,
        index: Int,
        total: Int,
        onProgress: (Progress) -> Unit
    ): OneResult {
        val finalUri = finalImageUris[photo.id]
        if (finalUri != null) {
            // AI 精修成片通常较小，直接走原路径，不做降级（降级反而损质）。
            var source: android.graphics.Bitmap? = null
            var rendered: android.graphics.Bitmap? = null
            return try {
                onProgress(Progress(index, total, photo.displayName, "解码"))
                rendered = BitmapLoader.decodeFull(context, finalUri)
                    ?: throw IllegalStateException("无法读取 AI 修图结果")
                onProgress(Progress(index, total, photo.displayName, "写入相册"))
                val uri = GallerySaver.save(
                    context = context, bitmap = rendered, format = options.format,
                    album = options.album, baseName = photo.displayName,
                    presetName = preset.name, sourceUri = photo.uri,
                    // GallerySaver 在复制 EXIF 时顺带取回拍摄时间，避免二次打开大图流。
                    dateTaken = null,
                    preserveExif = options.preserveExif
                )
                OneResult.Saved(uri)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                OneResult.Failed("${photo.displayName}：${e.message ?: "导出失败"}")
            } finally {
                if (rendered != null && rendered !== source) rendered.recycle()
                source?.recycle()
            }
        }

        // 1.6.110 提速：首档直接按「设备可用堆的安全像素上限」一次选准，
        // 而不是盲目先试全分辨率再 OOM 重试。旧实现 20M 原图首档 24M 像素
        // 峰值需 >400MB，真机先解码/渲染几十秒才 OOM，触发 GC 卡顿后再缩到
        // 0.7 档重试，是「导出要等 5 分钟」的主要来源。现在按原图宽高比把
        // 首档精确压到安全上限（通常仍保留 15M+ 像素，肉眼与原图无差），
        // 一次成功；0.7 / 0.5 / 0.36 仅作为极端低内存设备的兜底。
        val (bw, bh) = originalBounds
        val originalLongest = maxOf(bw, bh)
        val originalPixels = bw.toLong() * bh
        val safePixels = BitmapLoader.maxExportPixels()
        val firstLongest = if (originalPixels <= safePixels || bw <= 0 || bh <= 0) {
            originalLongest
        } else {
            kotlin.math.sqrt(safePixels.toDouble() * originalLongest / minOf(bw, bh))
                .toInt().coerceIn(1, originalLongest)
        }
        val steps = listOf(
            firstLongest,
            (firstLongest * 0.7f).toInt(),
            (firstLongest * 0.5f).toInt(),
            (firstLongest * 0.36f).toInt()
        ).distinct().sortedDescending()
        var lastErr: String? = null
        for (longest in steps) {
            var source: android.graphics.Bitmap? = null
            var rendered: android.graphics.Bitmap? = null
            try {
                onProgress(Progress(index, total, photo.displayName, "解码"))
                source = BitmapLoader.decodeFullLimited(context, photo.uri, longest)
                    ?: throw IllegalStateException("无法读取照片")
                onProgress(Progress(index, total, photo.displayName, "渲染"))
                rendered = renderer.render(source, preset, forExport = true)
                onProgress(Progress(index, total, photo.displayName, "写入相册"))
                val uri = GallerySaver.save(
                    context = context, bitmap = rendered, format = options.format,
                    album = options.album, baseName = photo.displayName,
                    presetName = preset.name, sourceUri = photo.uri,
                    // GallerySaver 在复制 EXIF 时顺带取回拍摄时间，避免二次打开大图流。
                    dateTaken = null,
                    preserveExif = options.preserveExif
                )
                return OneResult.Saved(uri)
            } catch (e: OutOfMemoryError) {
                lastErr = "${photo.displayName}：内存不足，已自动降级重试"
                rendered?.recycle()
                source?.recycle()
                System.gc()
                yield()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastErr = "${photo.displayName}：${e.message ?: "导出失败"}"
                break
            } finally {
                if (rendered != null && rendered !== source) rendered.recycle()
                source?.recycle()
            }
        }
        return OneResult.Failed(lastErr ?: "${photo.displayName}：导出失败")
    }

    fun defaultOptions(): Options = Options(
        format = settings.exportFormat,
        album = settings.albumName,
        preserveExif = settings.preserveExif
    )

    companion object {
        /**
         * Resolves the look used for ONE photo in a batch. [preset] is only a
         * fallback: after individual editing every photo must export with its
         * own grade, never with a single look shared by the whole selection.
         */
        fun presetFor(photoId: Long, fallback: Preset, presetsByPhoto: Map<Long, Preset>): Preset =
            presetsByPhoto[photoId] ?: fallback
    }
}
