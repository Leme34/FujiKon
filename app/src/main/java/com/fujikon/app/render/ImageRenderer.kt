package com.fujikon.app.render

import android.graphics.Bitmap
import com.fujikon.app.data.CreativeFilter
import com.fujikon.app.data.EditAdjustments
import com.fujikon.app.data.EditCrop
import com.fujikon.app.data.FilterProfile
import com.fujikon.app.data.Preset
import com.fujikon.app.data.buildChannelLuts
import com.fujikon.app.data.withFilterLook
import com.fujikon.app.dazz.DazzFilmLut
import com.fujikon.app.ncp.BaseProfiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * CPU image pipeline that approximates Nikon's Picture Control rendering.
 *
 * Pipeline: tone LUT (the file's 256-point curve) -> base-look saturation ->
 * contrast / brightness / highlight / shadow / white / black -> saturation ->
 * hue -> color blender -> color grading -> monochrome toning -> unsharp mask.
 *
 * The 256x256 LUT is built once per preset, then applied per channel.
 * Work is split across CPU cores; previews use a downscaled bitmap.
 */
open class ImageRenderer {

    /**
     * Pluggable backend descriptor. Only [CpuRenderBackend] ships today; the
     * quality operators below run in float precision regardless of backend.
     */
    var backend: RenderBackend = CpuRenderBackend

    /**
     * 1.6.50 性能：是否把各全帧像素 pass 按行并行到多核。默认开启。
     * 关闭时所有 pass 走单段串行（用于逐像素等价性回归测试，也是极端
     * 单核设备的降级开关）。并行与串行对同一像素的计算完全一致：各 pass
     * 只读自己的行区间，邻域算子读的是并行前一次性算好的只读快照。
     */
    var parallelRowsEnabled: Boolean = true

    open suspend fun render(source: Bitmap, preset: Preset, forExport: Boolean): Bitmap {
        val job = currentCoroutineContext()[Job]
        val width = source.width
        val height = source.height
        val pixels = IntArray(width * height)
        source.getPixels(pixels, 0, width, 0, 0, width, height)
        if (forExport) {
            // The export path no longer needs the source bitmap; freeing it here
            // keeps peak memory low on high-resolution photos.
            source.recycle()
        }
        checkCancelled(job)

        // Resolve a filter's composite look (HSL / skin retouch / softening)
        // once, then use the same effective adjustments for every stage below.
        // A stock film look resolves to itself, so its rendering is unchanged.
        val adjustments = preset.adjustments.normalized().withFilterLook()
        // 预设强度：满强度（默认 100）走原有零开销路径；低于 100 时保留一份
        // 未编辑像素，最后按强度把成片与原图线性混合。
        val strength = (adjustments.presetStrength / 100f).coerceIn(0f, 1f)
        val originalPixels = if (strength < 0.999f) pixels.copyOf() else null
        // Content-aware selections (subject / sky / colour range) must be
        // derived from the UNEDITED photo. Capture the feature grid here,
        // BEFORE any grade / retouch mutates `pixels`. It is resolution-
        // independent and shared by all selection layers in this render.
        val selectionAnalysis = if (adjustments.local.hasContentAwareMasks()) {
            SelectionMaskGenerator.analyze(pixels, width, height)
        } else null
        val plan = buildPlan(preset, forExport, width, height, adjustments)

        // Skin retouch runs before the grade so the mask sees natural skin
        // tones; strong looks (monochrome, filters) would otherwise hide it.
        // 1.6.57：仅当照片理解确证有人体并安装了人像蒙版时才传入，把美颜
        // 限定在人体区域；注册表为空（默认/单测/手动美颜）时完全走既有路径。
        val portraitRegion = if (adjustments.portrait.isOff()) null
        else PortraitRegionRegistry.forPixels(pixels, width, height)
        applyPortrait(pixels, width, height, adjustments.portrait, job, portraitRegion)

        // 1.6.58：局部图层（含「选择主体」的局部人像美颜与选区 region）提前
        // 统一 prepare 一次，grade 前的局部美颜与 grade 后的局部影调共用同一
        // 份选区，作用域完全一致。prepare 只读原图 analysis 与蒙版几何，不
        // 依赖当前 pixels，提前执行对既有影调结果逐像素不变。
        val localLayers = LocalMaskRenderer.prepare(adjustments.local, width, height, job, selectionAnalysis)
        // 「选择主体」图层的局部美颜：同样在 grade 之前、全局美颜之后执行，
        // 用各自选区 region 把磨皮/美白严格限制在选区内。
        LocalMaskRenderer.applyLocalPortrait(pixels, width, height, localLayers, job)

        // 1.6.110 核心提速：processRows 的全部算子都是「逐像素点算子」
        // （不依赖坐标、不读邻域），可完全烘焙成一张 3D 颜色查找表。
        // 大图（预览/导出）只跑一遍三线性插值，取代原先十几趟全帧乘加；
        // 烘焙基准直接调用同一个 processRows，逐位等价；并做精度自检，
        // 一旦插值误差超过肉眼不可见阈值就自动回退精确路径，画质绝不劣化。
        val framePixels = width.toLong() * height
        val baked = if (parallelRowsEnabled && framePixels >= BAKED_LUT_MIN_PIXELS &&
            !plan.isSimpleFilmPass()
        ) {
            bakePointChainLut(
                plan,
                if (framePixels >= BAKED_HIRES_PIXELS) BAKED_LUT_SIZE_HI else BAKED_LUT_SIZE_LO
            )
        } else null
        if (baked != null) {
            parallelRows(height) { from, to ->
                processRowsBaked(pixels, width, from, to, baked, job)
            }
        } else {
            parallelRows(height) { from, to ->
                processRows(pixels, width, from, to, plan, job)
            }
        }

        // 1.6.50: 以下每个全帧 pass 现在都按行并行到多核。它们之间保持
        // 严格串行（每段 parallelRows 自带 barrier），只对同一份 pixels 依次
        // 施加变换。任何需要「整帧只读」的算子（denoise 双边、detail 亮度
        // 平面、local 平均亮度）都在进入并行块前算好一份快照，使并行与
        // 串行对每个像素的输入完全一致 —— 画质逐像素不变。

        // Independent denoise runs BEFORE the existing unsharp mask so the
        // sharpening stage cannot amplify sensor noise. 双边滤波读邻域，
        // 必须读一份并行前固定的整帧快照。
        if (adjustments.denoise > 0.001f) {
            // 参数表（19.5 万项 exp）整次渲染只算一次；只读整帧快照保证邻域并行无竞态。
            val denoiseParams = QualityOperators.prepareDenoise(adjustments.denoise)
            if (denoiseParams != null) {
                val denoiseSnapshot = pixels.copyOf()
                parallelRows(height) { from, to ->
                    QualityOperators.applyDenoiseWithSnapshot(
                        pixels, width, height, denoiseParams, denoiseSnapshot, from, to, job
                    )
                }
            }
        }

        if (plan.needsDetail) {
            val luma = buildDetailLuma(pixels, job)
            parallelRows(height) { from, to ->
                applyDetail(pixels, width, height, plan, luma, from, to, job)
            }
        }

        // 1.6.102 氛围感柔光：高光光晕扩散。基于当前整帧快照提取高光并模糊，
        // 再按行并行 screen 叠回。快照保证各行的光晕来源一致（并行/串行等价）。
        // 仅柔光预设（softGlow>0）进入，其余预设零开销。
        if (adjustments.softGlow > 0.001f) {
            // 高光提取与盒模糊在整帧上一次完成，随后各区间只读光晕网格叠回；
            // 既不需要整帧 pixels.copyOf()，也消除了每个并行区间重复提取/模糊。
            val glowGrid = QualityOperators.prepareGlowGrid(
                pixels, width, height, adjustments.softGlow, job
            )
            if (glowGrid != null) {
                parallelRows(height) { from, to ->
                    QualityOperators.applyGlowRows(pixels, width, glowGrid, job, from, to)
                }
            }
        }

        // Colour / zone / finishing operators. All keep float precision until
        // their single final write, so stacking layers cannot cause banding.
        // 这些算子对每个像素只读自身、只写自身（pointColor / grain /
        // vignette），可安全按行并行；local 的平均亮度是整帧归约，前置算好。
        // 只在中立项之外才进入并行块：绝大多数「纯套滤镜」场景这些质量算子
        // 全为 0，跳过可省去若干空协程。guard 用宽松超集，算子内部各自的阈值
        // 负责精确早退，绝不漏跑 → 画质与串行逐像素一致。
        if (!adjustments.pointColor.isNeutral()) {
            parallelRows(height) { from, to ->
                QualityOperators.applyPointColor(
                    pixels, width, height, adjustments.pointColor, job, from, to
                )
            }
        }
        if (localLayers.isNotEmpty()) {
            // meanLuma 是整帧归约，必须在并行块前基于「pointColor 之后」的
            // pixels 算好（与原串行顺序一致），再作为常量传给每个行区间。
            val meanLuma = LocalMaskRenderer.computeMeanLuma(pixels)
            parallelRows(height) { from, to ->
                LocalMaskRenderer.apply(pixels, width, height, localLayers, job, meanLuma, from, to)
            }
        }
        if (adjustments.flash > 0f || adjustments.grain != 0f || adjustments.vignette != 0f) {
            parallelRows(height) { from, to ->
                // 1.6.82：闪光 → 颗粒 → 暗角合并为一趟逐像素等价 pass，
                // 每步取整/钳制顺序与原三次独立调用一致，画质无损、少两轮全帧读写。
                QualityOperators.applyFinish(
                    pixels, width, height, adjustments.flash,
                    adjustments.grain, adjustments.vignette, job, from, to
                )
            }
        }

        applyLensBlur(pixels, width, height, adjustments.lensBlur, job)
        checkCancelled(job)

        // Blend toward the untouched original last, so every tone / colour /
        // quality stage is faded uniformly and the crop still uses full-frame
        // coordinates. Linear RGB interpolation at the same pixel cannot
        // stretch channel ratios, so strength never introduces a colour cast.
        if (originalPixels != null) {
            parallelRows(height) { from, to ->
                blendWithSource(pixels, originalPixels, strength, job, width, from, to)
            }
        }
        return cropPixels(pixels, width, height, adjustments.crop, job)
    }

    /**
     * Fades the fully graded frame back toward the original.
     * 0 -> exact original, 1 -> unchanged full look, in between linear.
     * Alpha is taken from the source; only RGB is interpolated.
     */
    private fun blendWithSource(
        pixels: IntArray,
        original: IntArray,
        strength: Float,
        job: Job?,
        width: Int,
        fromRow: Int = 0,
        toRow: Int = -1
    ) {
        val start = fromRow * width
        val end = if (toRow < 0) pixels.size else min(pixels.size, toRow * width)
        if (strength <= 0f) {
            original.copyInto(pixels, start, start, end)
            return
        }
        val effect = strength
        val base = 1f - effect
        var from = start
        while (from < end) {
            val to = min(end, from + 65_536)
            for (i in from until to) {
                val a = original[i]
                val b = pixels[i]
                val r = (((a shr 16) and 0xFF) * base + ((b shr 16) and 0xFF) * effect)
                    .roundToInt().coerceIn(0, 255)
                val g = (((a shr 8) and 0xFF) * base + ((b shr 8) and 0xFF) * effect)
                    .roundToInt().coerceIn(0, 255)
                val bl = ((a and 0xFF) * base + (b and 0xFF) * effect)
                    .roundToInt().coerceIn(0, 255)
                pixels[i] = (a and -0x1000000) or (r shl 16) or (g shl 8) or bl
            }
            from = to
            if (from < end) checkCancelled(job)
        }
    }

    /**
     * Applies a crop / straighten state to an already rendered bitmap without
     * touching the rest of the pipeline. Used by the preview so the crop editor
     * can work on the uncropped frame.
     */
    suspend fun crop(source: Bitmap, crop: EditCrop): Bitmap {
        val state = crop.normalized()
        if (state.isFull()) return source
        val width = source.width
        val height = source.height
        val pixels = IntArray(width * height)
        source.getPixels(pixels, 0, width, 0, 0, width, height)
        return cropPixels(pixels, width, height, state, currentCoroutineContext()[Job])
    }

    private suspend fun cropPixels(
        pixels: IntArray,
        width: Int,
        height: Int,
        crop: EditCrop,
        job: Job?
    ): Bitmap {
        if (crop.isFull()) return bitmapFrom(pixels, width, height)

        // A ratio-only crop is pixel-exact and much faster than resampling.
        if (crop.rotation == 0 && abs(crop.straighten) <= 0.001f) {
            val rect = crop.rect(width.toFloat(), height.toFloat())
            val left = (rect.left * width).roundToInt().coerceIn(0, width - 1)
            val top = (rect.top * height).roundToInt().coerceIn(0, height - 1)
            val right = (rect.right * width).roundToInt().coerceIn(left + 1, width)
            val bottom = (rect.bottom * height).roundToInt().coerceIn(top + 1, height)
            val cropWidth = right - left
            val cropHeight = bottom - top
            val cropped = Bitmap.createBitmap(cropWidth, cropHeight, Bitmap.Config.ARGB_8888)
            cropped.setPixels(pixels, top * width + left, width, 0, 0, cropWidth, cropHeight)
            return cropped
        }

        return if (crop.customRect != null) {
            renderFreeCrop(pixels, width, height, crop, job)
        } else {
            renderRotatedCrop(pixels, width, height, crop, job)
        }
    }

    /**
     * Crops a free rectangle out of the rotated / straightened display frame.
     * [EditCrop.customRect] is normalized to that frame, so the output size is
     * the rectangle size in display pixels and the inverse rotation maps every
     * output pixel back into the source bitmap.
     */
    private suspend fun renderFreeCrop(
        pixels: IntArray,
        width: Int,
        height: Int,
        crop: EditCrop,
        job: Job?
    ): Bitmap {
        val state = crop.normalized()
        val rect = state.rect(width.toFloat(), height.toFloat())
        val displayWidth = state.displayWidth(width, height)
        val displayHeight = state.displayHeight(width, height)
        val outputWidth = (rect.width * displayWidth).roundToInt().coerceIn(1, max(width, displayWidth))
        val outputHeight = (rect.height * displayHeight).roundToInt().coerceIn(1, max(height, displayHeight))
        val scale = state.coverScale(width, height)
        val angle = Math.toRadians(state.effectiveAngleDegrees().toDouble()).toFloat()
        val cosAngle = cos(angle)
        val sinAngle = sin(angle)
        val sourceCenterX = (width - 1) * 0.5f
        val sourceCenterY = (height - 1) * 0.5f
        val frameCenterX = (displayWidth - 1) * 0.5f
        val frameCenterY = (displayHeight - 1) * 0.5f
        val left = rect.left * displayWidth
        val top = rect.top * displayHeight
        val output = IntArray(outputWidth * outputHeight)

        parallelRows(outputHeight) { from, to ->
            for (y in from until to) {
                checkCancelled(job)
                val dy = top + y - frameCenterY
                var outputIndex = y * outputWidth
                for (x in 0 until outputWidth) {
                    val dx = left + x - frameCenterX
                    val sourceX = sourceCenterX + (dx * cosAngle + dy * sinAngle) / scale
                    val sourceY = sourceCenterY + (-dx * sinAngle + dy * cosAngle) / scale
                    output[outputIndex] = sampleBilinear(pixels, width, height, sourceX, sourceY)
                    outputIndex++
                }
            }
        }

        return bitmapFrom(output, outputWidth, outputHeight)
    }

    /**
     * Rotates and crops in one pass. Output pixels are mapped back into the
     * source with the inverse rotation; the crop geometry is chosen so the
     * result never contains empty corners.
     */
    private suspend fun renderRotatedCrop(
        pixels: IntArray,
        width: Int,
        height: Int,
        crop: EditCrop,
        job: Job?
    ): Bitmap {
        val geometry = crop.geometry(width, height)
        val outputWidth = geometry.outputWidth
        val outputHeight = geometry.outputHeight
        val output = IntArray(outputWidth * outputHeight)
        val sourceCenterX = (width - 1) * 0.5f
        val sourceCenterY = (height - 1) * 0.5f
        val outputCenterX = (outputWidth - 1) * 0.5f
        val outputCenterY = (outputHeight - 1) * 0.5f
        val cosAngle = geometry.cosAngle
        val sinAngle = geometry.sinAngle

        parallelRows(outputHeight) { from, to ->
            for (y in from until to) {
                checkCancelled(job)
                val dy = y - outputCenterY
                var outputIndex = y * outputWidth
                for (x in 0 until outputWidth) {
                    val dx = x - outputCenterX
                    val sourceX = sourceCenterX + dx * cosAngle + dy * sinAngle
                    val sourceY = sourceCenterY - dx * sinAngle + dy * cosAngle
                    output[outputIndex] = sampleBilinear(pixels, width, height, sourceX, sourceY)
                    outputIndex++
                }
            }
        }

        return bitmapFrom(output, outputWidth, outputHeight)
    }

    private fun bitmapFrom(pixels: IntArray, width: Int, height: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        return bitmap
    }

    private fun sampleBilinear(
        pixels: IntArray,
        width: Int,
        height: Int,
        x: Float,
        y: Float
    ): Int {
        val sx = x.coerceIn(0f, (width - 1).toFloat())
        val sy = y.coerceIn(0f, (height - 1).toFloat())
        val x0 = floor(sx).toInt().coerceIn(0, width - 1)
        val y0 = floor(sy).toInt().coerceIn(0, height - 1)
        val x1 = (x0 + 1).coerceAtMost(width - 1)
        val y1 = (y0 + 1).coerceAtMost(height - 1)
        val fx = sx - x0
        val fy = sy - y0

        val p00 = pixels[y0 * width + x0]
        val p10 = pixels[y0 * width + x1]
        val p01 = pixels[y1 * width + x0]
        val p11 = pixels[y1 * width + x1]

        fun channel(shift: Int): Int {
            val c00 = (p00 shr shift) and 0xFF
            val c10 = (p10 shr shift) and 0xFF
            val c01 = (p01 shr shift) and 0xFF
            val c11 = (p11 shr shift) and 0xFF
            val top = c00 + (c10 - c00) * fx
            val bottom = c01 + (c11 - c01) * fx
            return (top + (bottom - top) * fy).roundToInt().coerceIn(0, 255)
        }

        return 0xFF000000.toInt() or
            (channel(16) shl 16) or
            (channel(8) shl 8) or
            channel(0)
    }

    // ---------------------------------------------------------------- plan

    private class Plan(
        val lut: IntArray,
        /** Dazz 富士 3D LUT（33³，RGB→RGB）。非 null 时跳过 1D 预设颜色链，
         *  直接三线性插值；用户调整（WB/影调/HSL）仍在其后叠加。 */
        val filmToneLut: FloatArray?,
        /** 与 [filmToneLut] 共享的线程安全色值缓存采样器；未命中时逐像素等价插值。 */
        val filmSampler: DazzFilmLut.Sampler?,
        /** 3D LUT 之后的 1D 链为恒等时可整段跳过（预设自身无 1D 处理且用户未动曲线）。 */
        val filmChainIdentity: Boolean,
        /** Red / green / blue LUTs, or null when no per-channel curve is active. */
        val channelLuts: Array<IntArray>?,
        val saturation: Float,
        val hueMatrix: FloatArray?,
        val monochrome: Boolean,
        val monoWeights: FloatArray,
        val toningTint: FloatArray?,
        val toningStrength: Float,
        /**
         * 八色带 blender 预计算表：色相 bin(0..[BLENDER_BINS)-1, 0.25°) →
         * (hueShift, chromaAdd, brightAdd)。八色带权重只依赖色相，与 s/l 无关，
         * 故可在 buildPlan 阶段一次性算好，热循环内由 8 次循环降为 3 次查表。
         */
        val blenderLut: FloatArray?,
        /**
         * 三分区色彩分级预计算表：亮度 bin(0..[GRADING_BINS)-1, 0.25 灰阶) →
         * (dr, dg, db)，已乘 255，热循环内直接相加。分区权重只依赖亮度，
         * 消除逐像素 2 次 smoothstep 与全部乘加。
         */
        val gradingLut: FloatArray?,
        val sharpenFine: Float,
        val sharpenClarity: Float,
        val clarityRadius: Int,
        val adjustToneLut: IntArray?,
        val whiteBalance: FloatArray?,
        val vibrance: Float,
        val texture: Float,
        val adjustmentClarity: Float,
        val textureRadius: Int,
        val hsl: FloatArray?,
        val shadowTint: Float,
        val filter: FilterPlan?
    ) {
        val needsColor: Boolean
            get() = monochrome || abs(saturation - 1f) > 0.001f || hueMatrix != null ||
                blenderLut != null || gradingLut != null || hsl != null ||
                shadowTint > 0.001f || filter != null

        val needsDetail: Boolean
            get() = abs(sharpenFine) > 0.01f || abs(sharpenClarity) > 0.01f ||
                abs(texture) > 0.01f || abs(adjustmentClarity) > 0.01f

        /**
         * 纯 3D LUT 预设且用户未叠加任何点调节：processRows 只剩一次带缓存的
         * 3D LUT 采样，烘焙反而增加构建成本，直接走精确路径最快。
         */
        fun isSimpleFilmPass(): Boolean =
            filmToneLut != null && filmChainIdentity &&
                adjustToneLut == null && whiteBalance == null && hsl == null &&
                shadowTint <= 0.001f && abs(vibrance) <= 0.001f && filter == null &&
                !monochrome && abs(saturation - 1f) <= 0.001f && hueMatrix == null &&
                blenderLut == null && gradingLut == null
    }

    private class FilterPlan(
        val toneLut: IntArray?,
        val whiteBalance: FloatArray?,
        val vibrance: Float,
        val saturation: Float,
        val monochrome: Float,
        val shadowTint: FloatArray?,
        val highlightTint: FloatArray?,
        val splitStrength: Float
    )

    private fun buildPlan(
        preset: Preset,
        forExport: Boolean,
        width: Int,
        height: Int,
        adjustments: EditAdjustments
    ): Plan {
        val isNcp = preset.format == "NCP" || preset.format == "NP2"
        val scale = if (isNcp) 3f else 100f

        val baseSaturation = when (preset.baseProfile) {
            BaseProfiles.STANDARD -> 1.05f
            BaseProfiles.VIVID -> 1.20f
            BaseProfiles.PORTRAIT -> 1.03f
            BaseProfiles.LANDSCAPE -> 1.14f
            BaseProfiles.MONOCHROME -> 0f
            else -> 1f
        }
        val baseContrast = when (preset.baseProfile) {
            BaseProfiles.STANDARD -> 0.08f
            BaseProfiles.VIVID -> 0.18f
            BaseProfiles.PORTRAIT -> -0.05f
            BaseProfiles.LANDSCAPE -> 0.12f
            else -> 0f
        }

        val lut = buildToneLut(
            preset = preset,
            baseContrast = if (preset.hasCurve) 0f else baseContrast,
            contrastScale = scale
        )
        // Per-channel curves are folded into a LUT once per preset, so the
        // per-pixel hot loop stays a single table lookup per channel.
        val channelLuts = preset.channelCurves
            .takeIf { !it.isNeutral }
            ?.let { buildChannelLuts(lut, it) }

        val monochrome = preset.baseProfile == BaseProfiles.MONOCHROME
        val saturation = if (monochrome) 0f else (baseSaturation * (1f + preset.saturation / scale)).coerceIn(0f, 2.4f)
        val hueDegrees = if (isNcp) preset.hue / 3f * 10f else preset.hue / 100f * 30f
        val hueMatrix = if (abs(hueDegrees) > 0.1f) buildHueMatrix(hueDegrees) else null

        // 八色带权重只依赖色相 h，与饱和度/亮度无关。预先把每个色相桶的
        // (hueShift, chromaAdd, brightAdd) 累加和算好，热循环内只做一次查表，
        // 省掉每像素 8 次 abs/分支/除法。量化到 0.25°，肉眼不可见。
        val blenderLut = if (preset.colorBlender.size >= 8 && preset.hasColorBlender) {
            val cfg = FloatArray(24) { i ->
                val value = preset.colorBlender[i / 3]
                when (i % 3) {
                    0 -> value.hue / 100f
                    1 -> value.chroma / 100f
                    else -> value.brightness / 100f
                }
            }
            FloatArray(BLENDER_BINS * 3) { idx ->
                val h = (idx / 3) * (360f / BLENDER_BINS)
                var hueShift = 0f
                var chromaAdd = 0f
                var brightAdd = 0f
                for (band in 0 until 8) {
                    var diff = abs(h - BAND_CENTERS[band])
                    if (diff > 180f) diff = 360f - diff
                    if (diff >= BAND_WIDTH) continue
                    val weight = 1f - diff / BAND_WIDTH
                    hueShift += cfg[band * 3] * weight
                    chromaAdd += cfg[band * 3 + 1] * weight
                    brightAdd += cfg[band * 3 + 2] * weight
                }
                when (idx % 3) {
                    0 -> hueShift
                    1 -> chromaAdd
                    else -> brightAdd
                }
            }
        } else null

        // 三分区权重（high/mid/shadow）只依赖亮度与固定的 blend/balance/chroma。
        // 预先把每个亮度桶的三通道最终加数（已乘 255）算好，热循环内直接相加，
        // 省掉每像素 2 次 smoothstep + 约 30 次乘加。0.25 灰阶量化不可见。
        val grading = preset.colorGrading
        val gradingLut = if (preset.hasColorGrading) {
            val zones = listOf(grading.highlights, grading.midtones, grading.shadows)
            val tint = FloatArray(9) { i ->
                val packed = hslToRgb(zones[i / 3].hue.toFloat(), 0.78f, 0.5f)
                val channel = when (i % 3) {
                    0 -> (packed shr 16) and 0xFF
                    1 -> (packed shr 8) and 0xFF
                    else -> packed and 0xFF
                }
                channel / 255f
            }
            val chroma = FloatArray(3) { zones[it].chroma / 100f }
            val bright = FloatArray(3) { zones[it].brightness / 100f }
            val blend = grading.blending / 100f
            val balance = grading.balance / 100f
            FloatArray(GRADING_BINS * 3) { idx ->
                val luma = (idx / 3) / (GRADING_BINS - 1).toFloat()
                val adjusted = (luma + balance * 0.18f).coerceIn(0f, 1f)
                val soft = 0.18f + blend * 0.42f
                val high = smoothstep(0.58f - soft * 0.35f, 1f, adjusted)
                val shadow = 1f - smoothstep(0f, 0.42f + soft * 0.35f, adjusted)
                val mid = (1f - high - shadow).coerceAtLeast(0f)
                val s0 = chroma[0] * high
                val s1 = chroma[1] * mid
                val s2 = chroma[2] * shadow
                var dr = 0f
                var dg = 0f
                var db = 0f
                dr += (tint[0] - 0.5f) * s0 * 0.55f
                dg += (tint[1] - 0.5f) * s0 * 0.55f
                db += (tint[2] - 0.5f) * s0 * 0.55f
                dr += (tint[3] - 0.5f) * s1 * 0.55f
                dg += (tint[4] - 0.5f) * s1 * 0.55f
                db += (tint[5] - 0.5f) * s1 * 0.55f
                dr += (tint[6] - 0.5f) * s2 * 0.55f
                dg += (tint[7] - 0.5f) * s2 * 0.55f
                db += (tint[8] - 0.5f) * s2 * 0.55f
                val brightAdd = bright[0] * high + bright[1] * mid + bright[2] * shadow
                if (brightAdd != 0f) {
                    dr += brightAdd * 0.09f
                    dg += brightAdd * 0.09f
                    db += brightAdd * 0.09f
                }
                when (idx % 3) {
                    0 -> dr * 255f
                    1 -> dg * 255f
                    else -> db * 255f
                }
            }
        } else null

        val monoWeights = when (preset.filter) {
            1 -> floatArrayOf(0.50f, 0.45f, 0.05f)  // yellow
            2 -> floatArrayOf(0.62f, 0.33f, 0.05f)  // orange
            3 -> floatArrayOf(0.82f, 0.15f, 0.03f)  // red
            4 -> floatArrayOf(0.18f, 0.72f, 0.10f)  // green
            else -> floatArrayOf(0.299f, 0.587f, 0.114f)
        }

        val toning = toningTint(preset.toning)
        val toningStrength = if (toning != null) {
            val raw = if (preset.toningStrength > 0) preset.toningStrength / 100f else 0.65f
            raw.coerceIn(0.1f, 1f)
        } else 0f

        val temperature = adjustments.temperature / EditAdjustments.TONE_RANGE
        val tint = adjustments.tint / EditAdjustments.TONE_RANGE
        val whiteBalance = if (abs(temperature) > 0.001f || abs(tint) > 0.001f) {
            floatArrayOf(
                (1f + temperature * 0.12f + tint * 0.035f).coerceIn(0.65f, 1.4f),
                (1f + temperature * 0.004f - tint * 0.065f).coerceIn(0.65f, 1.4f),
                (1f - temperature * 0.12f + tint * 0.035f).coerceIn(0.65f, 1.4f)
            )
        } else null
        val hasToneAdjustment =
            abs(adjustments.exposure) > 0.001f ||
                abs(adjustments.contrast) > 0.001f ||
                abs(adjustments.highlights) > 0.001f ||
                abs(adjustments.shadows) > 0.001f ||
                abs(adjustments.whites) > 0.001f ||
                abs(adjustments.blacks) > 0.001f ||
                abs(adjustments.dehaze) > 0.001f ||
                (adjustments.toneCurve != null && !adjustments.toneCurve.isLinear())
        // 保色影调预置自带 LUT：与用户调节串联（先预置、后用户），共用同一条
        // 亮度耦合路径。逐通道 curve 会拉伸彩色像素的 RGB 比例而引入色偏；
        // 这条路径按 luma 查表、三通道同 scale + lift，色相/饱和度严格不变。
        val userToneLut = if (hasToneAdjustment) buildAdjustmentToneLut(adjustments) else null
        val presetToneLut = preset.lumaToneLut?.takeIf { it.size >= 256 }
        val adjustToneLut = when {
            presetToneLut != null && userToneLut != null ->
                IntArray(256) { i -> userToneLut[presetToneLut[i].coerceIn(0, 255)] }
            presetToneLut != null -> presetToneLut
            else -> userToneLut
        }
        val vibrance = adjustments.vibrance / EditAdjustments.TONE_RANGE +
            adjustments.dehaze / EditAdjustments.TONE_RANGE * 0.18f
        val texture = adjustments.texture / EditAdjustments.TONE_RANGE
        val adjustmentClarity = adjustments.clarity / EditAdjustments.TONE_RANGE
        val hsl = buildUserHsl(adjustments)
        // Split-tone blue for shadows only. Normalised to 0..1 here; the pixel
        // loop further caps the actual channel shift at ~5% of full scale.
        val shadowTint = (adjustments.shadowTint / EditAdjustments.TONE_RANGE).coerceIn(0f, 1f)
        val filter = buildFilterPlan(adjustments)

        val maxDimension = max(width, height)
        val unit = (maxDimension / 1400f).coerceIn(0.35f, 4f)
        val sharp = preset.sharpening.coerceAtLeast(0f) / 9f
        val mid = preset.midRangeSharpening.coerceAtLeast(0f) / 5f
        val presetClarity = preset.clarity.coerceAtLeast(0f) / 5f
        val previewScale = if (forExport) 1f else 0.7f
        val fineAmount = (sharp * 1.10f + mid * 0.55f) * previewScale
        val clarityAmount = (presetClarity * 0.85f) * previewScale
        val clarityRadius = (5f * unit).roundToInt().coerceIn(2, 18)
        val textureRadius = (2.2f * unit).roundToInt().coerceIn(1, 6)

        // Dazz 富士 3D LUT：filmLook 非 0 时载入缓存的 33³ 映射。此映射已含
        // 影调/色相分离/肤色保护，processRows 会跳过 1D 预设颜色链。
        val filmToneLut = if (preset.filmLook != 0) DazzFilmLut.get(preset.filmLook) else null
        val filmSampler = if (preset.filmLook != 0) DazzFilmLut.sampler(preset.filmLook) else null
        // 3D LUT 预设自身不带 1D 颜色链；只要用户没有逐通道曲线、主影调 LUT 为
        // 恒等，其后那三次 redLut/greenLut/blueLut 查表就是纯空操作，可整段跳过。
        val filmChainIdentity = filmToneLut != null && channelLuts == null &&
            (0 until 256).all { lut[it] == it }

        return Plan(
            lut = lut,
            filmToneLut = filmToneLut,
            filmSampler = filmSampler,
            filmChainIdentity = filmChainIdentity,
            channelLuts = channelLuts,
            saturation = saturation,
            hueMatrix = hueMatrix,
            monochrome = monochrome,
            monoWeights = monoWeights,
            toningTint = toning,
            toningStrength = toningStrength,
            blenderLut = blenderLut,
            gradingLut = gradingLut,
            sharpenFine = fineAmount,
            sharpenClarity = clarityAmount,
            clarityRadius = clarityRadius,
            adjustToneLut = adjustToneLut,
            whiteBalance = whiteBalance,
            vibrance = vibrance,
            texture = texture,
            adjustmentClarity = adjustmentClarity,
            textureRadius = textureRadius,
            hsl = hsl,
            shadowTint = shadowTint,
            filter = filter
        )
    }

    /**
     * Builds the user-adjustment tone map. The preset's own LUT has already
     * been applied at this point, so this map only contains the extra exposure,
     * contrast, zone and dehaze controls.
     */
    private fun buildAdjustmentToneLut(adjustments: EditAdjustments): IntArray {
        val exposure = adjustments.exposure.coerceIn(
            -EditAdjustments.EXPOSURE_RANGE,
            EditAdjustments.EXPOSURE_RANGE
        )
        val exposureScale = 2f.pow(exposure)
        val contrast = adjustments.contrast / EditAdjustments.TONE_RANGE
        val highlights = adjustments.highlights / EditAdjustments.TONE_RANGE
        val shadows = adjustments.shadows / EditAdjustments.TONE_RANGE
        val whites = adjustments.whites / EditAdjustments.TONE_RANGE
        val blacks = adjustments.blacks / EditAdjustments.TONE_RANGE
        val dehaze = adjustments.dehaze / EditAdjustments.TONE_RANGE

        return IntArray(256) { i ->
            var x = i / 255f
            if (abs(exposure) > 0.001f) {
                // Exposure belongs in linear light; the rest of the pipeline is
                // display-referred, so convert in and out of gamma space.
                x = (x.pow(2.2f) * exposureScale).pow(1f / 2.2f)
            }
            if (abs(dehaze) > 0.001f) {
                x = ((x - 0.5f) * (1f + dehaze * 0.55f) + 0.5f).coerceIn(0f, 1f)
                if (dehaze > 0f) {
                    x -= dehaze * (1f - smoothstep(0f, 0.45f, x)) * 0.06f
                }
            }
            x = contrastCurve(x, contrast * 0.75f)
            if (abs(highlights) > 0.001f) {
                x += highlights * smoothstep(0.48f, 1f, x) * 0.24f
            }
            if (abs(shadows) > 0.001f) {
                x += shadows * (1f - smoothstep(0f, 0.52f, x)) * 0.24f
            }
            if (abs(whites) > 0.001f) {
                x += whites * smoothstep(0.70f, 1f, x) * 0.18f
            }
            if (abs(blacks) > 0.001f) {
                x += blacks * (1f - smoothstep(0f, 0.30f, x)) * 0.18f
            }
            // The master tone curve is the primary optimisation handle: it shapes
            // light sense, lifts crushed shadows and rolls off blown highlights in
            // display space, after the linear controls — exactly like preset.toneCurve.
            val curve = adjustments.toneCurve
            if (curve != null && !curve.isLinear()) x = curve.apply(x)
            (x.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        }
    }

    private fun buildUserHsl(adjustments: EditAdjustments): FloatArray? {
        if (adjustments.hsl.isNeutral()) return null
        val hsl = adjustments.hsl.normalized()
        return FloatArray(24) { index ->
            val band = hsl.band(index / 3)
            when (index % 3) {
                0 -> band.hue / EditAdjustments.TONE_RANGE
                1 -> band.saturation / EditAdjustments.TONE_RANGE
                else -> band.luminance / EditAdjustments.TONE_RANGE
            }
        }
    }

    private fun buildFilterPlan(adjustments: EditAdjustments): FilterPlan? {
        val choice = CreativeFilter.fromId(adjustments.creativeFilter)
        val strength = (adjustments.filterStrength / 100f).coerceIn(0f, 1f)
        if (choice.isNone || strength <= 0.001f) return null
        val profile = choice.profile

        val toneLut = buildFilterToneLut(profile, strength)
        val temperature = profile.temperature
        val tint = profile.tint
        val whiteBalance = if (abs(temperature) > 0.001f || abs(tint) > 0.001f) {
            floatArrayOf(
                1f + (temperature * 0.12f + tint * 0.035f) * strength,
                1f + (temperature * 0.004f - tint * 0.065f) * strength,
                1f + (-temperature * 0.12f + tint * 0.035f) * strength
            )
        } else null
        val vibrance = profile.vibrance * strength
        val saturation = (1f + profile.saturation * strength).coerceIn(0f, 2f)
        val monochrome = if (profile.monochrome) strength else 0f
        val shadowTint = profile.shadowTint?.let(::filterColorChannels)
        val highlightTint = profile.highlightTint?.let(::filterColorChannels)
        val splitStrength = profile.splitStrength * strength

        val hasColor = abs(vibrance) > 0.001f || abs(saturation - 1f) > 0.001f ||
            monochrome > 0.001f || shadowTint != null || highlightTint != null
        if (toneLut == null && whiteBalance == null && !hasColor) return null

        return FilterPlan(
            toneLut = toneLut,
            whiteBalance = whiteBalance,
            vibrance = vibrance,
            saturation = saturation,
            monochrome = monochrome,
            shadowTint = shadowTint,
            highlightTint = highlightTint,
            splitStrength = splitStrength
        )
    }

    private fun buildFilterToneLut(profile: FilterProfile, strength: Float): IntArray? {
        val hasTone = abs(profile.exposure) > 0.001f ||
            abs(profile.contrast) > 0.001f ||
            abs(profile.highlights) > 0.001f ||
            abs(profile.shadows) > 0.001f ||
            abs(profile.whites) > 0.001f ||
            abs(profile.blacks) > 0.001f ||
            abs(profile.fade) > 0.001f
        if (!hasTone) return null

        return IntArray(256) { i ->
            val original = i / 255f
            var x = original
            if (abs(profile.exposure) > 0.001f) {
                x = (x.pow(2.2f) * 2f.pow(profile.exposure)).pow(1f / 2.2f)
            }
            x = contrastCurve(x, profile.contrast * 0.8f)
            if (abs(profile.highlights) > 0.001f) {
                x += profile.highlights * smoothstep(0.48f, 1f, x) * 0.20f
            }
            if (abs(profile.shadows) > 0.001f) {
                x += profile.shadows * (1f - smoothstep(0f, 0.52f, x)) * 0.20f
            }
            if (abs(profile.whites) > 0.001f) {
                x += profile.whites * smoothstep(0.70f, 1f, x) * 0.14f
            }
            if (abs(profile.blacks) > 0.001f) {
                x += profile.blacks * (1f - smoothstep(0f, 0.30f, x)) * 0.14f
            }
            if (profile.fade > 0.001f) {
                x = x * (1f - profile.fade * 0.35f) + profile.fade * 0.10f
            }
            x = original + (x.coerceIn(0f, 1f) - original) * strength
            (x.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        }
    }

    private fun filterColorChannels(color: Int): FloatArray = floatArrayOf(
        ((color shr 16) and 0xFF) / 255f,
        ((color shr 8) and 0xFF) / 255f,
        (color and 0xFF) / 255f
    )

    private fun buildToneLut(preset: Preset, baseContrast: Float, contrastScale: Float): IntArray {
        val curve = preset.curve
        val contrast = (preset.contrast / contrastScale + baseContrast).coerceIn(-1f, 1f)
        val ncpScale = preset.format == "NCP" || preset.format == "NP2"
        val brightness = preset.brightness / if (ncpScale) 1f else 100f
        val highlights = preset.highlights / 100f
        val shadows = preset.shadows / 100f
        val whites = preset.whites / 100f
        val blacks = preset.blacks / 100f
        val toneCurve = preset.toneCurve

        return IntArray(256) { i ->
            var x = if (curve != null && curve.size >= 256) {
                curve[i].coerceIn(0, 32767) / 32767f
            } else {
                i / 255f
            }
            x = contrastCurve(x, contrast)
            if (abs(brightness) > 0.001f) x += brightness * 0.16f
            if (abs(highlights) > 0.001f) x += highlights * smoothstep(0.48f, 1f, x) * 0.22f
            if (abs(shadows) > 0.001f) x += shadows * (1f - smoothstep(0f, 0.52f, x)) * 0.22f
            if (abs(whites) > 0.001f) x += whites * smoothstep(0.72f, 1f, x) * 0.16f
            if (abs(blacks) > 0.001f) x += blacks * (1f - smoothstep(0f, 0.28f, x)) * 0.16f
            x = x.coerceIn(0f, 1f)
            if (toneCurve != null) x = toneCurve.apply(x)
            (x * 255f).roundToInt().coerceIn(0, 255)
        }
    }

    // -------------------------------------------------------------- pixels

    private fun processRows(
        pixels: IntArray,
        width: Int,
        from: Int,
        to: Int,
        plan: Plan,
        job: Job?
    ) {
        val hslScratch = FloatArray(3)
        val low = plan.lut
        val channels = plan.channelLuts
        val redLut = channels?.get(0) ?: low
        val greenLut = channels?.get(1) ?: low
        val blueLut = channels?.get(2) ?: low
        val sat = plan.saturation
        val hueMatrix = plan.hueMatrix
        val mono = plan.monochrome
        val monoWeights = plan.monoWeights
        val toningTint = plan.toningTint
        val toningStrength = plan.toningStrength
        val blenderLut = plan.blenderLut
        val gradingLut = plan.gradingLut
        val whiteBalance = plan.whiteBalance
        val adjustToneLut = plan.adjustToneLut
        val vibrance = plan.vibrance
        val userHsl = plan.hsl
        val shadowTint = plan.shadowTint
        val filter = plan.filter
        val filmLut = plan.filmToneLut
        val filmSampler = plan.filmSampler
        val filmChainIdentity = plan.filmChainIdentity

        for (y in from until to) {
            if ((y and 0x0F) == 0) checkCancelled(job)
            var index = y * width
            val end = index + width
            while (index < end) {
                val color = pixels[index]
                var r: Int
                var g: Int
                var b: Int
                if (filmLut != null) {
                    // Dazz 富士 3D LUT：影调/色相分离/肤色保护已全部烘进映射，
                    // 一次三线性插值取代整条 1D 预设颜色链。用户调整在其后叠加。
                    val sr = (color shr 16) and 0xFF
                    val sg = (color shr 8) and 0xFF
                    val sb = color and 0xFF
                    // 1.6.82：共享色值缓存命中时一次原子读取代整段插值；未命中
                    // 走与原 sample 完全相同的插值路径，像素结果逐位一致。
                    val packed = if (filmSampler != null) filmSampler.sample(sr, sg, sb)
                    else DazzFilmLut.sample(filmLut, sr, sg, sb)
                    r = (packed shr 16) and 0xFF
                    g = (packed shr 8) and 0xFF
                    b = packed and 0xFF
                    // 用户手动曲线（主曲线 + 逐通道曲线）烘在 1D LUT 里。此前
                    // 3D LUT 分支直接采用插值结果，跳过了这条链，导致套用 3D LUT
                    // 胶片滤镜后调曲线完全无效。Dazz 等 3D LUT 预设自身影调已全部
                    // 烘进映射、curve=null、其 1D 链为恒等，因此恒等时整段跳过、
                    // 非恒等时串接只会施加用户手调的曲线，不会二次叠加预设影调。
                    if (!filmChainIdentity) {
                        r = redLut[r]
                        g = greenLut[g]
                        b = blueLut[b]
                    }
                } else {
                    r = redLut[(color shr 16) and 0xFF]
                    g = greenLut[(color shr 8) and 0xFF]
                    b = blueLut[color and 0xFF]

                if (mono) {
                    var luma = r * monoWeights[0] + g * monoWeights[1] + b * monoWeights[2]
                    if (toningTint != null && toningStrength > 0f) {
                        val tr = luma * toningTint[0]
                        val tg = luma * toningTint[1]
                        val tb = luma * toningTint[2]
                        r = (luma + (tr - luma) * toningStrength).roundToInt()
                        g = (luma + (tg - luma) * toningStrength).roundToInt()
                        b = (luma + (tb - luma) * toningStrength).roundToInt()
                    } else {
                        r = luma.roundToInt(); g = r; b = r
                    }
                } else {
                    if (abs(sat - 1f) > 0.001f) {
                        val luma = r * 0.299f + g * 0.587f + b * 0.114f
                        r = (luma + (r - luma) * sat).roundToInt()
                        g = (luma + (g - luma) * sat).roundToInt()
                        b = (luma + (b - luma) * sat).roundToInt()
                    }

                    if (hueMatrix != null) {
                        val nr = r * hueMatrix[0] + g * hueMatrix[1] + b * hueMatrix[2]
                        val ng = r * hueMatrix[3] + g * hueMatrix[4] + b * hueMatrix[5]
                        val nb = r * hueMatrix[6] + g * hueMatrix[7] + b * hueMatrix[8]
                        r = nr.roundToInt(); g = ng.roundToInt(); b = nb.roundToInt()
                    }

                    if (blenderLut != null) {
                        rgbToHsl(r, g, b, hslScratch)
                        val h = hslScratch[0]
                        val s = hslScratch[1]
                        var l = hslScratch[2]
                        // 色相量化到色带表桶（0.25°）；一次查表取回三项累加和。
                        val bin = (h * (BLENDER_BINS / 360f)).toInt().coerceIn(0, BLENDER_BINS - 1) * 3
                        val hueShift = blenderLut[bin]
                        val chromaAdd = blenderLut[bin + 1]
                        val brightAdd = blenderLut[bin + 2]
                        if (hueShift != 0f || chromaAdd != 0f || brightAdd != 0f) {
                            val shiftedH = (h + hueShift * 28f + 360f) % 360f
                            val shiftedS = (s * (1f + chromaAdd * 0.75f)).coerceIn(0f, 1f)
                            l = (l + brightAdd * 0.075f).coerceIn(0f, 1f)
                            val packed = hslToRgb(shiftedH, shiftedS, l)
                            r = (packed shr 16) and 0xFF
                            g = (packed shr 8) and 0xFF
                            b = packed and 0xFF
                        }
                    }

                    if (gradingLut != null) {
                        // 亮度量化到分级表桶（0.25 灰阶）；三通道加数已乘 255，
                        // 直接 round 相加，热循环内不再有任何 smoothstep / 乘加。
                        val lumaIdx = ((r * 0.299f + g * 0.587f + b * 0.114f) *
                            ((GRADING_BINS - 1) / 255f)).toInt().coerceIn(0, GRADING_BINS - 1) * 3
                        r = (r + gradingLut[lumaIdx]).roundToInt().coerceIn(0, 255)
                        g = (g + gradingLut[lumaIdx + 1]).roundToInt().coerceIn(0, 255)
                        b = (b + gradingLut[lumaIdx + 2]).roundToInt().coerceIn(0, 255)
                    }
                }
                } // end of if (filmLut != null) / else

                // User white balance is applied after the Picture Control
                // colour work so it can also tint a monochrome preset.
                if (whiteBalance != null) {
                    r = (r * whiteBalance[0]).roundToInt()
                    g = (g * whiteBalance[1]).roundToInt()
                    b = (b * whiteBalance[2]).roundToInt()
                }

                // Apply the preset / user tone LUT through luminance so hue and
                // saturation stay EXACTLY unchanged. Three channels share the same
                // scale + lift; when the brightest channel would clip, rescale all
                // three by the same factor instead of clipping per channel — a
                // per-channel clamp is what stretched RGB ratios and caused the
                // notorious colour cast in 1.6.33.
                if (adjustToneLut != null) {
                    val luma = r * 0.299f + g * 0.587f + b * 0.114f
                    val toneIndex = luma.roundToInt().coerceIn(0, 255)
                    val mapped = adjustToneLut[toneIndex].toFloat()
                    if (abs(mapped - luma) > 0.01f) {
                        var scale = if (luma > 8f) mapped / luma else 1f
                        val lift = mapped - luma * scale
                        val maxc = max(r, max(g, b)).toFloat()
                        val top = maxc * scale + lift
                        if (top > 255f) scale = (255f - lift) / maxc.coerceAtLeast(1f)
                        r = (r * scale + lift).roundToInt().coerceIn(0, 255)
                        g = (g * scale + lift).roundToInt().coerceIn(0, 255)
                        b = (b * scale + lift).roundToInt().coerceIn(0, 255)
                    }
                }

                // User HSL is applied after the preset colour blender and before
                // vibrance so the two colour stages remain independent.
                if (userHsl != null && !mono) {
                    rgbToHsl(r, g, b, hslScratch)
                    var h = hslScratch[0]
                    var s = hslScratch[1]
                    var l = hslScratch[2]
                    var hueShift = 0f
                    var satAdd = 0f
                    var lumAdd = 0f
                    for (band in 0 until 8) {
                        var diff = abs(h - BAND_CENTERS[band])
                        if (diff > 180f) diff = 360f - diff
                        if (diff >= BAND_WIDTH) continue
                        val weight = 1f - diff / BAND_WIDTH
                        hueShift += userHsl[band * 3] * weight
                        satAdd += userHsl[band * 3 + 1] * weight
                        lumAdd += userHsl[band * 3 + 2] * weight
                    }
                    if (hueShift != 0f || satAdd != 0f || lumAdd != 0f) {
                        h = (h + hueShift * 30f + 360f) % 360f
                        s = (s * (1f + satAdd * 0.85f)).coerceIn(0f, 1f)
                        l = (l + lumAdd * 0.14f).coerceIn(0f, 1f)
                        val packed = hslToRgb(h, s, l)
                        r = (packed shr 16) and 0xFF
                        g = (packed shr 8) and 0xFF
                        b = packed and 0xFF
                    }
                }

                // Split-tone: a whisper of cool blue in the shadows only. The
                // weight vanishes by mid-tone, and the shift is capped at ~5%
                // of full scale, so it reads as "fresh / airy" rather than a cast.
                if (shadowTint > 0.001f) {
                    val lumN = (r * 0.299f + g * 0.587f + b * 0.114f) / 255f
                    val sw = 1f - smoothstep(0.05f, 0.45f, lumN)
                    if (sw > 0.001f) {
                        val shift = shadowTint * sw * 13f
                        r = (r - shift * 0.45f).roundToInt().coerceIn(0, 255)
                        g = (g + shift * 0.10f).roundToInt().coerceIn(0, 255)
                        b = (b + shift * 0.55f).roundToInt().coerceIn(0, 255)
                    }
                }

                if (abs(vibrance) > 0.001f) {
                    val luma = r * 0.299f + g * 0.587f + b * 0.114f
                    val maxChannel = max(r, max(g, b)).toFloat()
                    val minChannel = min(r, min(g, b)).toFloat()
                    val chroma = (maxChannel - minChannel) / 255f
                    val amount = if (vibrance >= 0f) {
                        vibrance * (1f - chroma) * 0.85f
                    } else {
                        vibrance * 0.85f
                    }
                    if (abs(amount) > 0.001f) {
                        r = (luma + (r - luma) * (1f + amount)).roundToInt()
                        g = (luma + (g - luma) * (1f + amount)).roundToInt()
                        b = (luma + (b - luma) * (1f + amount)).roundToInt()
                    }
                }

                if (filter != null) {
                    if (filter.toneLut != null) {
                        val luma = r * 0.299f + g * 0.587f + b * 0.114f
                        val mapped = filter.toneLut[luma.roundToInt().coerceIn(0, 255)].toFloat()
                        if (abs(mapped - luma) > 0.01f) {
                            val scale = if (luma > 8f) mapped / luma else 1f
                            val lift = mapped - luma * scale
                            r = (r * scale + lift).roundToInt()
                            g = (g * scale + lift).roundToInt()
                            b = (b * scale + lift).roundToInt()
                        }
                    }

                    if (filter.whiteBalance != null) {
                        r = (r * filter.whiteBalance[0]).roundToInt()
                        g = (g * filter.whiteBalance[1]).roundToInt()
                        b = (b * filter.whiteBalance[2]).roundToInt()
                    }

                    if (abs(filter.vibrance) > 0.001f) {
                        val luma = r * 0.299f + g * 0.587f + b * 0.114f
                        val chroma = (max(r, max(g, b)) - min(r, min(g, b))) / 255f
                        val amount = if (filter.vibrance >= 0f) {
                            filter.vibrance * (1f - chroma) * 0.85f
                        } else {
                            filter.vibrance * 0.85f
                        }
                        r = (luma + (r - luma) * (1f + amount)).roundToInt()
                        g = (luma + (g - luma) * (1f + amount)).roundToInt()
                        b = (luma + (b - luma) * (1f + amount)).roundToInt()
                    }

                    if (abs(filter.saturation - 1f) > 0.001f) {
                        val luma = r * 0.299f + g * 0.587f + b * 0.114f
                        r = (luma + (r - luma) * filter.saturation).roundToInt()
                        g = (luma + (g - luma) * filter.saturation).roundToInt()
                        b = (luma + (b - luma) * filter.saturation).roundToInt()
                    }

                    if (filter.monochrome > 0.001f) {
                        val luma = r * 0.299f + g * 0.587f + b * 0.114f
                        r = (r + (luma - r) * filter.monochrome).roundToInt()
                        g = (g + (luma - g) * filter.monochrome).roundToInt()
                        b = (b + (luma - b) * filter.monochrome).roundToInt()
                    }

                    if (filter.splitStrength > 0.001f &&
                        (filter.shadowTint != null || filter.highlightTint != null)
                    ) {
                        val luma = (r * 0.299f + g * 0.587f + b * 0.114f) / 255f
                        val high = smoothstep(0.55f, 1f, luma)
                        val shadow = 1f - smoothstep(0f, 0.45f, luma)
                        var dr = 0f
                        var dg = 0f
                        var db = 0f
                        val shadowAmount = filter.splitStrength * shadow
                        val highlightAmount = filter.splitStrength * high
                        filter.shadowTint?.let { tint ->
                            dr += (tint[0] - 0.5f) * shadowAmount * 0.55f
                            dg += (tint[1] - 0.5f) * shadowAmount * 0.55f
                            db += (tint[2] - 0.5f) * shadowAmount * 0.55f
                        }
                        filter.highlightTint?.let { tint ->
                            dr += (tint[0] - 0.5f) * highlightAmount * 0.55f
                            dg += (tint[1] - 0.5f) * highlightAmount * 0.55f
                            db += (tint[2] - 0.5f) * highlightAmount * 0.55f
                        }
                        r = (r + dr * 255f).roundToInt()
                        g = (g + dg * 255f).roundToInt()
                        b = (b + db * 255f).roundToInt()
                    }
                }

                pixels[index] = pack(r, g, b)
                index++
            }
        }
    }

    // ------------------------------------------------- baked point chain

    /**
     * 由真实点算子链烘焙出的 3D 颜色查找表（RGB 各 [size] 格，三线性插值）。
     * 每个格点存放 0..255 的 RGB 浮点值，避免格点量化叠加误差。
     */
    private inner class PointChainLut(
        val size: Int,
        val data: FloatArray
    ) {
        private val gIndex = IntArray(256)
        private val gFrac = FloatArray(256)
        /**
         * 24bit 色值 → 结果的直接映射缓存（4MB）。真实照片（尤其 JPEG）
         * 的色值种类远少于像素数，命中后一次原子读替代整段三线性插值，
         * 让烘焙路径即便对「单一 3D LUT 预设」也不慢于原有精确路径。
         */
        private val cache = LongArray(1 shl 19)

        init {
            val scale = (size - 1) / 255f
            for (i in 0 until 256) {
                val f = i * scale
                val idx = f.toInt().coerceAtMost(size - 2)
                gIndex[i] = idx
                gFrac[i] = f - idx
            }
        }

        fun sample(r: Int, g: Int, b: Int): Int {
            val key = (r shl 16) or (g shl 8) or b
            val slot = ((key * -1640531527) ushr 13) and (cache.size - 1)
            val cached = cache[slot]
            if (((cached ushr 32).toInt() - 1) == key) return cached.toInt()
            val value = interpolate(r, g, b)
            cache[slot] = ((key + 1).toLong() shl 32) or (value.toLong() and 0xFFFFFFFFL)
            return value
        }

        /** 三线性插值，逐通道返回打包后的 ARGB。 */
        private fun interpolate(r: Int, g: Int, b: Int): Int {
            val x0 = gIndex[r]; val y0 = gIndex[g]; val z0 = gIndex[b]
            val fx = gFrac[r]; val fy = gFrac[g]; val fz = gFrac[b]
            val s = size
            val s2 = s * s
            val w = 1f - fz
            val base = (z0 * s2 + y0 * s + x0) * 3
            val baseX = base + 3
            val baseY = base + s * 3
            val baseXY = baseY + 3
            // z0 平面
            val r00 = data[base] + (data[baseX] - data[base]) * fx
            val r10 = data[baseY] + (data[baseXY] - data[baseY]) * fx
            val g00 = data[base + 1] + (data[baseX + 1] - data[base + 1]) * fx
            val g10 = data[baseY + 1] + (data[baseXY + 1] - data[baseY + 1]) * fx
            val b00 = data[base + 2] + (data[baseX + 2] - data[base + 2]) * fx
            val b10 = data[baseY + 2] + (data[baseXY + 2] - data[baseY + 2]) * fx
            // z0+1 平面
            val z1 = base + s2 * 3
            val z1X = z1 + 3
            val z1Y = z1 + s * 3
            val z1XY = z1Y + 3
            val r01 = data[z1] + (data[z1X] - data[z1]) * fx
            val r11 = data[z1Y] + (data[z1XY] - data[z1Y]) * fx
            val g01 = data[z1 + 1] + (data[z1X + 1] - data[z1 + 1]) * fx
            val g11 = data[z1Y + 1] + (data[z1XY + 1] - data[z1Y + 1]) * fx
            val b01 = data[z1 + 2] + (data[z1X + 2] - data[z1 + 2]) * fx
            val b11 = data[z1Y + 2] + (data[z1XY + 2] - data[z1Y + 2]) * fx

            val rr = (r00 + (r10 - r00) * fy) * w + (r01 + (r11 - r01) * fy) * fz
            val gg = (g00 + (g10 - g00) * fy) * w + (g01 + (g11 - g01) * fy) * fz
            val bb = (b00 + (b10 - b00) * fy) * w + (b01 + (b11 - b01) * fy) * fz
            return pack(rr.roundToInt(), gg.roundToInt(), bb.roundToInt())
        }
    }

    /**
     * 调用原始 processRows 在单像素上求值，保证烘焙表与精确路径同源、逐位一致。
     * 仅构建查找表时使用，不进入每像素热循环。
     */
    private fun evaluatePointChain(plan: Plan, r: Int, g: Int, b: Int): Int {
        val one = intArrayOf(pack(r, g, b))
        processRows(one, 1, 0, 1, plan, null)
        return one[0]
    }

    /**
     * 烘焙点算子链并做精度自检。自检采样 16³=4096 个覆盖全色域的格点：
     * 平均绝对误差 <= 0.6 灰阶且最大误差 <= 3 灰阶（肉眼不可见）才采用烘焙表，
     * 否则返回 null 回退精确路径。这样任何极端参数组合都不会牺牲画质。
     */
    private fun bakePointChainLut(plan: Plan, size: Int): PointChainLut? {
        val data = FloatArray(size * size * size * 3)
        val step = 255f / (size - 1)
        var idx = 0
        for (bi in 0 until size) {
            val bv = (bi * step).roundToInt()
            for (gi in 0 until size) {
                val gv = (gi * step).roundToInt()
                for (ri in 0 until size) {
                    val rv = (ri * step).roundToInt()
                    val packed = evaluatePointChain(plan, rv, gv, bv)
                    data[idx++] = ((packed shr 16) and 0xFF).toFloat()
                    data[idx++] = ((packed shr 8) and 0xFF).toFloat()
                    data[idx++] = (packed and 0xFF).toFloat()
                }
            }
        }
        val lut = PointChainLut(size, data)
        // 24³ = 13824 个覆盖全色域的格点校验，步长 11 灰阶，足以抓住 HSL /
        // 硬钳制等强非线性处的插值偏差。仅当平均误差 <= 0.35 灰阶且最大 <= 2
        // 灰阶（远低于肉眼可辨阈值）才采用烘焙表，否则回退精确路径。
        var sumErr = 0f
        var maxErr = 0f
        var count = 0
        for (b in 0..255 step 11) {
            for (g in 0..255 step 11) {
                for (r in 0..255 step 11) {
                    val exact = evaluatePointChain(plan, r, g, b)
                    val approx = lut.sample(r, g, b)
                    val err = max(
                        abs(((exact shr 16) and 0xFF) - ((approx shr 16) and 0xFF)),
                        max(
                            abs(((exact shr 8) and 0xFF) - ((approx shr 8) and 0xFF)),
                            abs((exact and 0xFF) - (approx and 0xFF))
                        )
                    ).toFloat()
                    sumErr += err
                    if (err > maxErr) maxErr = err
                    count++
                }
            }
        }
        // 预览 65³（每 4 灰阶）放宽到 avg<=0.55/max<=2；导出 129³（每 2 灰阶）
        // 严控到 avg<=0.30/max<=1，保证成片误差不超过 1 灰阶（远低于 JPEG95 噪声）。
        val avgLimit = if (size >= BAKED_LUT_SIZE_HI) 0.30f else 0.55f
        val maxLimit = if (size >= BAKED_LUT_SIZE_HI) 1f else 2f
        return lut.takeIf { sumErr / count <= avgLimit && maxErr <= maxLimit }
    }

    private fun processRowsBaked(
        pixels: IntArray,
        width: Int,
        from: Int,
        to: Int,
        lut: PointChainLut,
        job: Job?
    ) {
        for (y in from until to) {
            if ((y and 0x0F) == 0) checkCancelled(job)
            var index = y * width
            val end = index + width
            while (index < end) {
                val color = pixels[index]
                pixels[index] = lut.sample(
                    (color shr 16) and 0xFF,
                    (color shr 8) and 0xFF,
                    color and 0xFF
                )
                index++
            }
        }
    }

    // ------------------------------------------------------------- detail

    /**
     * 1.6.50: 整帧亮度平面在进入并行块之前一次性算好。detail 的邻域采样
     * 只读这份快照、写只写自己的行区间，因此按行并行与串行逐像素一致。
     */
    private fun buildDetailLuma(pixels: IntArray, job: Job?): ByteArray {
        val luma = ByteArray(pixels.size)
        for (i in pixels.indices) {
            if ((i and 0xFFFF) == 0) checkCancelled(job)
            val color = pixels[i]
            val r = (color shr 16) and 0xFF
            val g = (color shr 8) and 0xFF
            val b = color and 0xFF
            luma[i] = ((r * 77 + g * 150 + b * 29) shr 8).toByte()
        }
        return luma
    }

    private fun applyDetail(
        pixels: IntArray,
        width: Int,
        height: Int,
        plan: Plan,
        luma: ByteArray,
        fromRow: Int,
        toRow: Int,
        job: Job?
    ) {
        val fine = plan.sharpenFine
        val clarity = plan.sharpenClarity + plan.adjustmentClarity * 0.85f
        val texture = plan.texture
        val radius = plan.clarityRadius
        val textureRadius = plan.textureRadius

        for (y in fromRow until toRow) {
            if ((y and 0x0F) == 0) checkCancelled(job)
            var i = y * width
            for (x in 0 until width) {
                val center = (luma[i].toInt() and 0xFF).toFloat()
                var delta = 0f
                if (abs(fine) > 0.01f) {
                    val avg = neighborAverage(luma, width, height, x, y, 1)
                    delta += (center - avg) * fine * 1.35f
                }
                if (abs(texture) > 0.01f) {
                    val avg = neighborAverage(luma, width, height, x, y, textureRadius)
                    delta += (center - avg) * texture * 0.95f
                }
                if (abs(clarity) > 0.01f) {
                    val avg = neighborAverage(luma, width, height, x, y, radius)
                    delta += (center - avg) * clarity * 0.9f
                }
                if (delta != 0f) {
                    val color = pixels[i]
                    val r = ((color shr 16) and 0xFF) + delta
                    val g = ((color shr 8) and 0xFF) + delta
                    val b = (color and 0xFF) + delta
                    pixels[i] = pack(r.roundToInt(), g.roundToInt(), b.roundToInt())
                }
                i++
            }
        }
    }

    private fun neighborAverage(luma: ByteArray, width: Int, height: Int, x: Int, y: Int, radius: Int): Float {
        var sum = 0
        var count = 0
        val x0 = (x - radius).coerceAtLeast(0)
        val x1 = (x + radius).coerceAtMost(width - 1)
        val y0 = (y - radius).coerceAtLeast(0)
        val y1 = (y + radius).coerceAtMost(height - 1)

        sum += luma[y * width + x0].toInt() and 0xFF; count++
        sum += luma[y * width + x1].toInt() and 0xFF; count++
        sum += luma[y0 * width + x].toInt() and 0xFF; count++
        sum += luma[y1 * width + x].toInt() and 0xFF; count++
        if (radius > 1) {
            val xm = (x - radius / 2).coerceIn(0, width - 1)
            val xp = (x + radius / 2).coerceIn(0, width - 1)
            val ym = (y - radius / 2).coerceIn(0, height - 1)
            val yp = (y + radius / 2).coerceIn(0, height - 1)
            sum += luma[ym * width + xm].toInt() and 0xFF; count++
            sum += luma[ym * width + xp].toInt() and 0xFF; count++
            sum += luma[yp * width + xm].toInt() and 0xFF; count++
            sum += luma[yp * width + xp].toInt() and 0xFF; count++
        }
        return sum.toFloat() / count
    }

    // --------------------------------------------------------------- utils

    private fun checkCancelled(job: Job?) {
        if (job != null && !job.isActive) throw CancellationException("Render cancelled")
    }

    /**
     * 把一个覆盖 [0, height) 的逐行任务切成若干行区间并行执行。
     * 关闭并行、或行数过小（调度开销大于收益）时退化为单段串行。
     * 每个区间只被一个协程处理一次，串行/并行对像素的读写顺序完全等价。
     */
    /**
     * 并行度上限（0 = 自适应）。1.6.110：旧实现固定 8 协程，在真机上多个核
     * 同时扫全帧 IntArray 会争抢内存带宽并加剧 GC，实测比 2~4 线程更慢；
     * 自适应按核心数留出 UI 余量，小图直接串行。
     */
    internal var parallelThreads: Int = 0

    private suspend fun parallelRows(height: Int, block: (Int, Int) -> Unit) {
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val threads = if (parallelThreads > 0) min(parallelThreads, cores)
        else if (height < PARALLEL_MIN_ROWS) 1
        else {
            // 预览留出核心给 Compose/系统；导出无 UI 交互，可多吃 2 个核心。
            val wanted = if (height >= 1800) 6 else 4
            min(wanted, cores - 1).coerceAtLeast(1)
        }
        if (!parallelRowsEnabled || threads <= 1) {
            block(0, height)
            return
        }
        coroutineScope {
            val chunk = (height + threads - 1) / threads
            (0 until threads).map { t ->
                async(Dispatchers.Default) {
                    val from = t * chunk
                    val to = min(height, from + chunk)
                    if (from < to) block(from, to)
                }
            }.awaitAll()
        }
    }

    private fun contrastCurve(x: Float, amount: Float): Float {
        if (abs(amount) < 0.001f) return x
        val s = x * x * (3f - 2f * x)
        val target = if (amount >= 0f) s else (2f * x - s)
        return (x + (target - x) * abs(amount)).coerceIn(0f, 1f)
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        if (edge0 == edge1) return if (x < edge0) 0f else 1f
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun pack(r: Int, g: Int, b: Int): Int =
        0xFF000000.toInt() or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    private fun rgbToHsl(r: Int, g: Int, b: Int, out: FloatArray) {
        val rf = r / 255f
        val gf = g / 255f
        val bf = b / 255f
        val max = max(rf, max(gf, bf))
        val min = min(rf, min(gf, bf))
        val l = (max + min) * 0.5f
        val d = max - min
        if (d < 1e-6f) {
            out[0] = 0f
            out[1] = 0f
            out[2] = l
            return
        }
        val s = d / (1f - abs(2f * l - 1f)).coerceAtLeast(1e-6f)
        var h = when (max) {
            rf -> ((gf - bf) / d + if (gf < bf) 6f else 0f) * 60f
            gf -> ((bf - rf) / d + 2f) * 60f
            else -> ((rf - gf) / d + 4f) * 60f
        }
        if (h < 0f) h += 360f
        out[0] = h
        out[1] = s.coerceIn(0f, 1f)
        out[2] = l
    }

    private fun hslToRgb(h: Float, s: Float, l: Float): Int {
        val c = (1f - abs(2f * l - 1f)) * s
        val hp = ((h % 360f) + 360f) % 360f / 60f
        val x = c * (1f - abs(hp % 2f - 1f))
        var r1 = 0f
        var g1 = 0f
        var b1 = 0f
        when {
            hp < 1f -> { r1 = c; g1 = x; b1 = 0f }
            hp < 2f -> { r1 = x; g1 = c; b1 = 0f }
            hp < 3f -> { r1 = 0f; g1 = c; b1 = x }
            hp < 4f -> { r1 = 0f; g1 = x; b1 = c }
            hp < 5f -> { r1 = x; g1 = 0f; b1 = c }
            else -> { r1 = c; g1 = 0f; b1 = x }
        }
        val m = l - c * 0.5f
        val r = ((r1 + m) * 255f).roundToInt().coerceIn(0, 255)
        val g = ((g1 + m) * 255f).roundToInt().coerceIn(0, 255)
        val b = ((b1 + m) * 255f).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun buildHueMatrix(degrees: Float): FloatArray {
        val rad = Math.toRadians(degrees.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        return floatArrayOf(
            0.213f + c * 0.787f - s * 0.213f,
            0.715f - c * 0.715f - s * 0.715f,
            0.072f - c * 0.072f + s * 0.928f,
            0.213f - c * 0.213f + s * 0.143f,
            0.715f + c * 0.285f + s * 0.140f,
            0.072f - c * 0.072f - s * 0.283f,
            0.213f - c * 0.213f - s * 0.787f,
            0.715f - c * 0.715f + s * 0.715f,
            0.072f + c * 0.928f + s * 0.072f
        )
    }

    private fun toningTint(toning: Int): FloatArray? {
        if (toning <= 0) return null
        return when (toning % 9) {
            1 -> floatArrayOf(1.08f, 0.98f, 0.82f)
            2 -> floatArrayOf(0.82f, 0.94f, 1.12f)
            3 -> floatArrayOf(1.10f, 0.86f, 0.84f)
            4 -> floatArrayOf(1.08f, 1.04f, 0.80f)
            5 -> floatArrayOf(0.86f, 1.08f, 0.88f)
            6 -> floatArrayOf(0.84f, 0.94f, 1.10f)
            7 -> floatArrayOf(1.02f, 0.86f, 1.08f)
            else -> floatArrayOf(1f, 1f, 1f)
        }
    }

    companion object {
        private val BAND_CENTERS = floatArrayOf(0f, 30f, 60f, 120f, 180f, 240f, 280f, 320f)
        private const val BAND_WIDTH = 52f
        /** 八色带 blender 色相查找表桶数：360° / 1440 = 0.25°/桶。 */
        private const val BLENDER_BINS = 1440
        /** 三分区 grading 亮度查找表桶数：255 灰阶 / 1023 ≈ 0.25/桶。 */
        private const val GRADING_BINS = 1024
        /** 低于此行数不并行：协程调度开销会大于像素计算收益（缩略图/小图）。 */
        private const val PARALLEL_MIN_ROWS = 96
        /** 低于此像素数不烘焙 3D LUT：小图构建成本大于收益，直接走精确路径。 */
        private const val BAKED_LUT_MIN_PIXELS = 1_200_000L
        /** 预览用 65³ 网格（每 4 灰阶一格），导出用 129³（每 2 灰阶一格）。 */
        private const val BAKED_LUT_SIZE_LO = 65
        private const val BAKED_LUT_SIZE_HI = 129
        private const val BAKED_HIRES_PIXELS = 6_000_000L
    }
}
