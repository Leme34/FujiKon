package com.fujikon.app.render

import android.graphics.Bitmap
import com.fujikon.app.data.EditAdjustments
import com.fujikon.app.data.HslAdjustments
import com.fujikon.app.data.HslBand
import com.fujikon.app.data.LocalAdjustments
import com.fujikon.app.data.LocalLayer
import com.fujikon.app.data.LocalMask
import com.fujikon.app.data.LocalParams
import com.fujikon.app.data.ToneCurve
import com.fujikon.app.data.ToneCurvePoint
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 1.6.113 全自动智能「一键优化」四维求解引擎。
 *
 * 对标头部修图产品「智能优化 / 一键去灰 / 色调分离 / 智能补光」的算法本质，
 * 并落在 [EditAdjustments] 这一套可撤销、可二次编辑的参数上：
 *
 *  1. **影调 (Tone)**：分位数锚定 (p5 / p10 / p25 / p50 / p75 / p90 / p95) 的
 *     保色单调主曲线，配合线性光曝光与高光/阴影/白场/黑场微调。曲线承载主要
 *     修复，避免「曝光 + 对比」双重大幅度推拉造成过曝或发灰。
 *  2. **层次 (Depth)**：以局部梯度能量对全局反差的比值识别「闷 / 灰 / 雾」，
 *     自适应求解纹理、清晰度、去朦胧，并用证据门控的天空/主体/背景分区层
 *     完成逆光与局部动态范围压缩。
 *  3. **色调 (Color grading)**：灰世界 + 近中性锚点融合估计光源偏色，双向求解
 *     色温/色调，并以记忆色（蓝天、夕阳、雪景、夜色、肤色）门控；暗部偏暖发闷
 *     时以 [EditAdjustments.shadowTint] 做冷暖分离。
 *  4. **色彩 (Colour)**：与渲染器八色带严格对齐的 HSL 频带统计，逐带收敛过艳、
 *     提振欠艳、保护肤色，叠加基于色彩丰富度的自然饱和度目标。
 *
 * 所有量都是**实测缺陷的连续函数**，从原图绝对重算 → 幂等，无预设滤镜、无云端、
 * 无额外推理开销。闭环验证在 [verify] 中同时检查四维，防止只修亮度却洗掉色彩
 * 或把白平衡推偏。
 */
object SmartAutoGrade {

    /**
     * 一次求解的四维核心参数。场景策略 / 人像美颜 / 分区层由上层统一叠加，
     * 保证提示与按钮使用完全相同的结论。
     */
    fun solve(
        stats: ImageStats,
        current: EditAdjustments,
        scene: SceneEvidence? = null
    ): AutoEnhanceResult {
        val findings = AutoEnhance.describe(stats)
        // 好照片的「修复力度」低但非 0：仍然做温和的通透 / 色彩 / 层次精修，
        // 真正做到「全自动一键到位」，同时绝不 overturn 已经正确的曝光与色调。
        val deficit = (1f - AutoEnhance.ramp(stats.toneQuality, 0.68f, 0.96f)).coerceIn(0.16f, 1f)
        val dark = AutoEnhance.ramp(0.46f - stats.meanLuma, 0f, 0.28f)
        val highKey = AutoEnhance.ramp(stats.meanLuma, 0.66f, 0.86f)
        val lowKey = AutoEnhance.ramp(0.28f - stats.meanLuma, 0f, 0.18f)
        val keyGuard = 1f - 0.78f * lowKey

        // ===== ① 影调：分位数驱动的保色单调主曲线 ==========================
        val curve = solveQuantileCurve(stats, deficit, dark, highKey, lowKey, keyGuard)

        // 线性光曝光只补曲线之后仍然明显偏离该基调目标亮度的帧。
        val afterCurve = AutoEnhance.predictStats(
            stats.lumaHistogram,
            AutoEnhance.adjustmentLut(0f, curve)
        )
        val targetMean = 0.47f * keyGuard + stats.meanLuma * (1f - keyGuard)
        val exposure = when {
            afterCurve.mean < targetMean - 0.04f ->
                min(1.20f, (targetMean - afterCurve.mean) * 1.55f * deficit)
            afterCurve.mean > 0.74f -> max(-0.55f, (0.70f - afterCurve.mean) * 0.85f * deficit)
            else -> 0f
        }
        val predicted = AutoEnhance.predictStats(
            stats.lumaHistogram,
            AutoEnhance.adjustmentLut(exposure, curve)
        )
        val contrast = (
            AutoEnhance.ramp(0.56f - predicted.spread, 0f, 0.30f) *
                22f * deficit * (1f - 0.70f * highKey) * (1f - 0.25f * dark)
            ).coerceIn(0f, 22f)

        // 分区滑块只做曲线的轻量补充，绝不叠加出二次大提亮。
        val hiDef = 0.50f * AutoEnhance.ramp(stats.blownWhiteClip - 0.002f, 0f, 0.05f) +
            0.30f * AutoEnhance.ramp(stats.highlightClip - 0.02f, 0f, 0.10f) +
            0.20f * AutoEnhance.ramp(stats.p95 - 0.93f, 0f, 0.07f)
        val highlights = -(hiDef * 12f * (0.40f + 0.60f * deficit)).coerceIn(-12f, 0f)
        val shDef = 0.55f * AutoEnhance.ramp(stats.shadowClip - 0.004f, 0f, 0.08f) +
            0.45f * AutoEnhance.ramp(0.12f - stats.p5, 0f, 0.12f)
        val shadows = (shDef * 20f * deficit * (1f - 0.40f * highKey)).coerceIn(0f, 20f)
        val whites = -(AutoEnhance.ramp(stats.blownWhiteClip - 0.01f, 0f, 0.06f) * 8f)
            .coerceIn(-8f, 0f)
        val blacks = (AutoEnhance.ramp(stats.shadowClip - 0.02f, 0f, 0.10f) * 10f)
            .coerceIn(0f, 10f)

        // ===== ② 层次：局部对比度 / 通透感 / 质感 ==========================
        val flat = 0.55f * AutoEnhance.ramp(0.62f - stats.spread, 0f, 0.34f) +
            0.45f * AutoEnhance.ramp(0.16f - stats.stdLuma, 0f, 0.11f)
        val hazy = AutoEnhance.ramp(0.115f - stats.localContrast, 0f, 0.075f) *
            (0.40f + 0.60f * flat)
        val soft = AutoEnhance.ramp(0.018f - stats.detail, 0f, 0.014f)
        val texture = (3f + soft * 10f + hazy * 5f).coerceIn(0f, 18f)
        // Hazy / soft frames need local contrast (positive clarity), not blur;
        // only high-ISO night frames get a whisper of softening to hide noise.
        val clarity = when {
            scene?.scene == PhotoScene.NIGHT -> -(1.5f + soft * 3f).coerceIn(-5f, 0f)
            else -> (hazy * 14f + soft * 6f + flat * 4f * deficit).coerceIn(0f, 18f)
        }
        val dehaze = when (scene?.scene) {
            PhotoScene.LANDSCAPE -> (6f + hazy * 6f).coerceIn(0f, 12f)
            PhotoScene.NIGHT, PhotoScene.FOOD -> 0f
            else -> (hazy * 10f * (1f - 0.50f * lowKey)).coerceIn(0f, 10f)
        }

        // ===== ③ 色调：融合白平衡 + 记忆色保护 + 阴影冷暖分离 ==============
        val (temperature, tint) = solveWhiteBalance(stats, scene)
        val shadowTint = solveSplitTone(stats, scene)

        // ===== ④ 色彩：八色带自适应 HSL + 自然饱和度 ======================
        val vibrance = solveVibrance(stats)
        val hsl = solveHsl(stats, scene)

        val next = EditAdjustments(
            temperature = temperature,
            tint = tint,
            vibrance = vibrance,
            exposure = exposure,
            contrast = contrast,
            highlights = highlights,
            shadows = shadows,
            whites = whites,
            blacks = blacks,
            texture = texture,
            clarity = clarity,
            dehaze = dehaze,
            toneCurve = if (curve.isLinear()) null else curve,
            shadowTint = shadowTint,
            hsl = hsl,
            // 结构性 / 画质 / 用户手动字段一律保留（幂等契约）。
            crop = current.crop,
            lensBlur = current.lensBlur,
            portrait = current.portrait,
            creativeFilter = current.creativeFilter,
            filterStrength = current.filterStrength,
            denoise = current.denoise,
            grain = current.grain,
            vignette = current.vignette,
            pointColor = current.pointColor,
            local = current.local,
            presetStrength = current.presetStrength
        ).normalized()

        return AutoEnhanceResult(
            adjustments = next,
            findings = findings,
            summary = buildFourDimSummary(next),
            changed = next != current
        )
    }

    // ---------------------------------------------------------- ① 影调曲线

    /**
     * Builds a smooth, monotone master curve from the frame's REAL percentiles
     * and clipping statistics. The percentiles diagnose *how much* toe lift,
     * shoulder roll-off, mid-grey shift and midtone separation are needed; those
     * four continuous terms are then applied on a uniform x grid, so a narrow
     * histogram can never create the pathological steep step that a direct
     * percentile-to-target mapping would.
     *
     * Endpoints are free (y(0) = toe, y(1) = 1 - roll) so crushed blacks and
     * colourless dead whites can genuinely be recovered.
     */
    private fun solveQuantileCurve(
        stats: ImageStats,
        deficit: Float,
        dark: Float,
        highKey: Float,
        lowKey: Float,
        keyGuard: Float
    ): ToneCurve {
        val shadowDeficit = max(
            0.60f * AutoEnhance.ramp(0.12f - stats.p5, 0f, 0.12f) +
                0.40f * AutoEnhance.ramp(stats.shadowClip - 0.004f, 0f, 0.08f),
            AutoEnhance.ramp(stats.shadowClip - 0.004f, 0f, 0.08f)
        )
        val toe = (0.052f * shadowDeficit + 0.016f * dark) *
            deficit * (1f - 0.55f * highKey) * (1f - 0.35f * lowKey)
        val blown = AutoEnhance.ramp(stats.blownWhiteClip - 0.003f, 0f, 0.045f)
        val hiExcess = AutoEnhance.ramp(stats.p95 - 0.92f, 0f, 0.08f)
        val roll = (
            0.050f * hiExcess +
                0.072f * blown +
                0.018f * AutoEnhance.ramp(stats.highlightClip - 0.02f, 0f, 0.10f)
            ).coerceIn(0f, 0.098f) * (0.40f + 0.60f * deficit)
        val midNeed = when {
            stats.p50 < 0.40f -> min(0.200f, (0.47f - stats.p50) * 0.75f) * deficit
            stats.p50 > 0.62f -> -min(0.085f, (stats.p50 - 0.62f) * 0.42f) * deficit
            else -> 0f
        }
        val midShift = midNeed * keyGuard
        val flat = 0.55f * AutoEnhance.ramp(0.55f - stats.spread, 0f, 0.34f) +
            0.45f * AutoEnhance.ramp(0.15f - stats.stdLuma, 0f, 0.11f)
        // A genuinely dark frame needs lifting before S-stretch, otherwise the
        // dark half of the S pushes it further down and fights the exposure.
        val darkGuard = 1f - 0.45f * AutoEnhance.ramp(0.42f - stats.p50, 0f, 0.25f)
        val s = (0.95f * flat * deficit * keyGuard * darkGuard * (1f - 0.65f * highKey))
            .coerceIn(0f, 0.95f)
        // Center the S-stretch on the frame's actual median, not a fixed 0.5:
        // a dim frame then gains separation around its own midtone instead of
        // being darkened by a pivot that lies above all of its pixels.
        val pivot = stats.p50.coerceIn(0.22f, 0.72f)

        val n = 32
        val points = ArrayList<ToneCurvePoint>(n + 1)
        var prevY = -1f
        for (i in 0..n) {
            val x = i / n.toFloat()
            val wShadow = (1f - smoothstep(0f, 0.48f, x)).let { it * it }
            // Only the very top of the scale rolls off, so luminous colour and
            // p95 are preserved while colourless clipped white recovers.
            val wHigh = smoothstep(0.62f, 1f, x).let { it * it }
            val bell = kotlin.math.sin(kotlin.math.PI.toFloat() * x).let { it * it }
            var y = x + toe * wShadow - roll * wHigh +
                midShift * bell + s * (x - pivot) * bell
            y = y.coerceIn(0f, 1f)
            if (prevY >= 0f && y < prevY + 0.002f) y = (prevY + 0.002f).coerceAtMost(1f)
            points.add(ToneCurvePoint(x, y))
            prevY = y
        }
        return ToneCurve(points)
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    // --------------------------------------------------- ③ 色调 / 白平衡

    /**
     * Fuses the near-neutral grey anchor with a linear-light grey-world estimate
     * and solves BOTH warm and cool casts. Memory colours (blue sky, sunset,
     * snow, night, skin) damp the correction so a mood is never "corrected away".
     */
    private fun solveWhiteBalance(stats: ImageStats, scene: SceneEvidence?): Pair<Float, Float> {
        val hasAnchor = stats.neutralCoverage >= 0.006f
        val gainR = if (hasAnchor) {
            0.72f * stats.neutralGainR + 0.28f * stats.grayWorldR
        } else stats.grayWorldR
        val gainB = if (hasAnchor) {
            0.72f * stats.neutralGainB + 0.28f * stats.grayWorldB
        } else stats.grayWorldB
        // Renderer: R = 1 + 0.12T + 0.035tint, B = 1 - 0.12T + 0.035tint
        val rawT = (gainR - gainB) / 0.24f

        val blueBand = stats.bandCoverage.getOrElse(5) { 0f } +
            stats.bandCoverage.getOrElse(6) { 0f } * 0.4f
        // A clear blue sky with no grey card is a memory colour, not a cast.
        if (blueBand > 0.18f && stats.neutralCoverage < 0.03f) {
            return 0f to solveTint(stats, 0.45f)
        }

        var trust = when {
            stats.meanLuma > 0.68f -> 0.35f // snow / high-key cool whites
            stats.meanLuma < 0.24f -> 0.18f // night cool ambience
            else -> 1f
        }
        if (stats.greenCoverage > 0.22f) trust *= 0.75f
        if (stats.skinCoverage > 0.15f) trust *= 0.65f
        when (scene?.scene) {
            PhotoScene.NIGHT -> trust *= 0.25f
            PhotoScene.FOOD -> trust *= 0.85f
            PhotoScene.DOCUMENT -> trust *= 0.50f
            else -> Unit
        }

        val temperature = when {
            rawT > 0f && stats.warmth > 0.06f -> 0f // preserve warm mood
            rawT > 0f -> (rawT * 100f * 0.62f * trust).coerceIn(0f, 48f)
            else -> (rawT * 100f * 0.24f * trust).coerceIn(-22f, 0f)
        }
        return temperature to solveTint(stats, trust)
    }

    private fun solveTint(stats: ImageStats, trust: Float): Float {
        if (stats.neutralCoverage >= 0.006f) {
            val avgRB = (stats.neutralR + stats.neutralB) * 0.5f
            val u = stats.neutralG / max(avgRB, 0.01f) - 1f
            // Renderer G = 1 + 0.004T - 0.065*tint → positive tint removes green.
            return (u * 60f * trust).coerceIn(-10f, 10f)
        }
        return (stats.greenCast * 55f * trust).coerceIn(-8f, 8f)
    }

    /**
     * Cool-blue split tone for warm, muddy shadows only. Outdoor foliage and
     * generic warm-dark frames get a gentle lift; night / food / document keep
     * their own ambience.
     */
    private fun solveSplitTone(stats: ImageStats, scene: SceneEvidence?): Float {
        if (scene?.scene == PhotoScene.NIGHT ||
            scene?.scene == PhotoScene.FOOD ||
            scene?.scene == PhotoScene.DOCUMENT
        ) return 0f
        val outdoor = AutoEnhance.ramp(stats.greenCoverage, 0.02f, 0.14f)
        val generic = AutoEnhance.ramp(stats.shadowWarmth, 0.02f, 0.12f) *
            AutoEnhance.ramp(stats.shadowFraction, 0.15f, 0.50f) * 0.45f
        val need = max(
            outdoor * AutoEnhance.ramp(stats.shadowWarmth, 0.004f, 0.09f) *
                AutoEnhance.ramp(stats.shadowFraction, 0.12f, 0.45f),
            generic
        )
        return (need * 38f).coerceIn(0f, 38f)
    }

    // --------------------------------------------------- ④ 色彩 / HSL

    private fun solveVibrance(stats: ImageStats): Float {
        val cov = stats.bandCoverage
        val richness = if (cov.isEmpty()) 0.45f else cov.count { it > 0.015f } / 8f
        // Flat, washed-out frames deserve a richer natural-saturation target
        // than already-colourful ones; skin guard keeps complexions natural.
        val mutedBoost = 0.11f * AutoEnhance.ramp(0.26f - stats.meanSaturation, 0f, 0.12f)
        val target = 0.28f + 0.05f * richness + mutedBoost
        val skinGuard = 1f - 0.45f * AutoEnhance.ramp(stats.skinCoverage, 0.12f, 0.35f)
        return ((target - stats.meanSaturation) * 140f * skinGuard).coerceIn(-22f, 45f)
    }

    /** Eight-band colour balance + evidence-gated outdoor palette + skin guard. */
    private fun solveHsl(stats: ImageStats, scene: SceneEvidence?): HslAdjustments {
        if (stats.bandCoverage.isEmpty()) return HslAdjustments.Neutral
        var out = HslAdjustments.Neutral
        val preserveFood = scene?.scene == PhotoScene.FOOD
        for (b in 0 until 8) {
            val coverage = stats.bandCoverage[b]
            if (coverage < 0.025f) continue
            val sat = stats.bandSaturation[b]
            val lum = stats.bandLuma[b]
            var satAdj = 0f
            var lumAdj = 0f
            if (sat > 0.62f) satAdj -= (sat - 0.62f) * 26f
            else if (sat < 0.35f && stats.meanSaturation < 0.32f) satAdj += (0.35f - sat) * 22f
            if (lum < 0.20f && !preserveFood) lumAdj += (0.20f - lum) * 12f
            // Red / orange skin bands: keep natural complexion, avoid orange face.
            if (b <= 1 && stats.skinCoverage > 0.10f) {
                satAdj -= stats.skinCoverage * 12f
                lumAdj += stats.skinCoverage * 6f
            }
            out = out.withBand(
                b,
                HslBand(
                    saturation = satAdj.coerceIn(-18f, 12f),
                    luminance = lumAdj.coerceIn(0f, 6f)
                )
            )
        }
        val green = AutoEnhance.ramp(stats.greenCoverage, 0.08f, 0.34f)
        if (green > 0f) {
            val b3 = out.band(3)
            out = out.withBand(
                3,
                b3.copy(
                    hue = b3.hue + green * 16f,
                    saturation = b3.saturation - green * 10f,
                    luminance = b3.luminance + green * 4f
                )
            )
            val b4 = out.band(4)
            out = out.withBand(
                4,
                b4.copy(hue = b4.hue + green * 6f, saturation = b4.saturation - green * 5f)
            )
        }
        val warm = AutoEnhance.ramp(stats.warmCoverage, 0.05f, 0.28f)
        if (warm > 0f && !preserveFood) {
            val b2 = out.band(2)
            out = out.withBand(
                2,
                b2.copy(saturation = b2.saturation - warm * 8f, luminance = b2.luminance + warm * 3f)
            )
            val b1 = out.band(1)
            out = out.withBand(1, b1.copy(saturation = b1.saturation - warm * 5f))
        }
        return out.normalized()
    }

    // --------------------------------------------------- ② 证据门控分区层

    /**
     * Zone-scoped depth repair: sky dead-white recovery, backlit subject shadow
     * lift, and over-saturated background restraint. Every layer is gated by
     * measured evidence; previously auto-generated layers are replaced while
     * user-painted layers survive untouched (idempotent).
     */
    fun solveZones(
        source: Bitmap?,
        stats: ImageStats,
        base: EditAdjustments,
        provider: SegmentationProvider = HeuristicSegmentationProvider
    ): AutoEnhanceResult {
        val masks = provider.segment(source, stats) ?: return AutoEnhanceResult(
            base, AutoEnhance.describe(stats), buildFourDimSummary(base), base != EditAdjustments.Neutral
        )
        val sky = masks.coverage(SemanticRegion.SKY)
        val foliage = max(masks.coverage(SemanticRegion.FOLIAGE), stats.greenCoverage)
        val centroid = masks.centroid(SemanticRegion.SUBJECT)
        val skyBottom = (masks.centroid(SemanticRegion.SKY).second * 1.9f + 0.18f).coerceIn(0.25f, 0.80f)

        val hiDef = 0.50f * AutoEnhance.ramp(stats.blownWhiteClip - 0.002f, 0f, 0.05f) +
            0.30f * AutoEnhance.ramp(stats.highlightClip - 0.02f, 0f, 0.10f) +
            0.20f * AutoEnhance.ramp(stats.p95 - 0.93f, 0f, 0.07f)
        val shDef = 0.55f * AutoEnhance.ramp(stats.shadowClip - 0.004f, 0f, 0.08f) +
            0.45f * AutoEnhance.ramp(0.12f - stats.p5, 0f, 0.12f)

        val zones = ArrayList<String>(3)
        val auto = ArrayList<LocalLayer>(3)

        if (sky > 0.05f && stats.blownWhiteClip > 0.004f && hiDef > 0.04f) {
            val amount = (hiDef * 11f * AutoEnhance.ramp(sky, 0.05f, 0.28f)).coerceIn(0f, 11f)
            if (amount > 0.5f) {
                auto += LocalLayer(
                    id = "${AutoEnhance.AUTO_PREFIX}sky",
                    name = "天空 · 收敛死白",
                    mask = LocalMask.LinearGradient(
                        startX = 0.5f, startY = 0f, endX = 0.5f, endY = skyBottom,
                        feather = 0.55f, invert = true
                    ),
                    params = LocalParams(highlights = -amount),
                    strength = 100f
                )
                zones += "天空（覆盖 ${(sky * 100).roundToInt()}%）收敛死白"
            }
        }
        if (shDef > 0.05f) {
            val amount = (shDef * 16f).coerceIn(0f, 16f)
            if (amount > 0.5f) {
                auto += LocalLayer(
                    id = "${AutoEnhance.AUTO_PREFIX}subject",
                    name = "主体 · 提阴影",
                    mask = LocalMask.ControlPoint(
                        x = centroid.first.coerceIn(0.1f, 0.9f),
                        y = centroid.second.coerceIn(0.1f, 0.9f),
                        radius = 0.44f,
                        feather = 0.78f
                    ),
                    params = LocalParams(
                        shadows = amount,
                        brightness = if (stats.meanLuma < 0.42f) amount * 0.22f else 0f,
                        clarity = amount * 0.16f
                    ),
                    strength = 100f
                )
                zones += "主体区域提阴影"
            }
        }
        if (foliage > 0.10f && stats.meanSaturation > 0.46f) {
            val amount = (AutoEnhance.ramp(stats.meanSaturation, 0.46f, 0.72f) * 9f *
                AutoEnhance.ramp(foliage, 0.10f, 0.30f)).coerceIn(0f, 9f)
            if (amount > 0.5f) {
                auto += LocalLayer(
                    id = "${AutoEnhance.AUTO_PREFIX}background",
                    name = "背景 · 收敛过饱和",
                    mask = LocalMask.RadialGradient(
                        x = centroid.first.coerceIn(0.15f, 0.85f),
                        y = centroid.second.coerceIn(0.15f, 0.85f),
                        radiusX = 0.42f, radiusY = 0.48f,
                        feather = 0.72f, invert = true
                    ),
                    params = LocalParams(saturation = -amount),
                    strength = 100f
                )
                zones += "绿色背景收敛过饱和"
            }
        }
        if (auto.isEmpty()) {
            return AutoEnhanceResult(
                base, AutoEnhance.describe(stats), buildFourDimSummary(base),
                base != EditAdjustments.Neutral
            )
        }
        val userLayers = base.local.layers.filterNot { it.id.startsWith(AutoEnhance.AUTO_PREFIX) }
        val next = base.copy(local = LocalAdjustments(userLayers + auto).normalized()).normalized()
        return AutoEnhanceResult(
            adjustments = next,
            findings = AutoEnhance.describe(stats),
            summary = buildFourDimSummary(next),
            changed = next != EditAdjustments.Neutral,
            zones = zones,
            providerLabel = provider.label
        )
    }

    private fun buildFourDimSummary(a: EditAdjustments): String = buildList {
        if (a.toneCurve != null || abs(a.exposure) > 0.05f) add("影调")
        if (a.texture > 3f || a.clarity != 0f || a.dehaze > 0f || a.local.activeLayers().isNotEmpty()) add("层次")
        if (a.temperature != 0f || a.tint != 0f || a.shadowTint > 0f) add("色调")
        if (a.vibrance != 0f || !a.hsl.isNeutral()) add("色彩")
    }.let { dims ->
        if (dims.isEmpty()) "四维均衡，微调质感" else "四维智能优化（${dims.joinToString(" · ")}）"
    }

    // -------------------------------------------------- 四维闭环标准与修正

    /**
     * Four-dimensional acceptance on REAL rendered pixels. Extends the legacy
     * endpoint standard with colour-fidelity (cast must not worsen, saturation
     * must not be washed out) and depth-fidelity (tonal separation must survive).
     */
    /** Low-key frames keep their dark mood: only require ~35% relative lift. */
    private fun keyFloor(ref: ImageStats): Float =
        min(OptimizationStandard.MIN_MEAN, ref.meanLuma * 1.35f)

    private data class FourDimTarget(
        val mean: Float,
        val spread: Float,
        val saturation: Float,
        val cast: Float
    )

    /**
     * Key-dependent "done" targets. A dim, flat, cool frame is not merely
     * "not violating ceilings" — the loop keeps refining until exposure,
     * separation, white balance and colour actually arrive. A dark night frame
     * or a bright sunny frame gets proportionally gentler targets so its mood
     * is never overwritten by a fixed mid-grey goal.
     */
    private fun targetFor(ref: ImageStats): FourDimTarget {
        val keyGuard = 1f - 0.78f * AutoEnhance.ramp(0.28f - ref.meanLuma, 0f, 0.18f)
        val meanFloor = max(keyFloor(ref), ref.meanLuma * OptimizationStandard.MIN_MEAN_RETENTION)
        val satTarget = if (ref.meanSaturation < 0.34f) {
            min(0.38f, max(ref.meanSaturation * 1.25f, 0.28f * keyGuard))
        } else ref.meanSaturation * 0.92f
        return FourDimTarget(
            mean = min(0.47f, max(meanFloor + 0.06f, ref.meanLuma * 1.45f)),
            spread = min(OptimizationStandard.TARGET_SPREAD, max(ref.spread * 1.35f, 0.42f * keyGuard)),
            saturation = satTarget,
            // Low-key / night coolness is ambience, not a cast to correct.
            cast = if (ref.meanLuma < 0.24f) {
                abs(ref.warmth) + abs(ref.greenCast) * 0.8f
            } else {
                max(0.075f, (abs(ref.warmth) + abs(ref.greenCast) * 0.8f) * 0.55f)
            }
        )
    }

    fun meetsStandard(m: ImageStats, ref: ImageStats): Boolean {
        if (!AutoEnhance.meetsStandard(m, ref, keyFloor(ref))) return false
        val t = targetFor(ref)
        val origCast = abs(ref.warmth) + abs(ref.greenCast) * 0.8f
        val newCast = abs(m.warmth) + abs(m.greenCast) * 0.8f
        if (newCast > origCast + 0.025f) return false
        val satFloor = if (ref.meanLuma > 0.35f) {
            min(ref.meanSaturation * 0.85f, OptimizationStandard.SAT_FLOOR_CAP + 0.02f)
        } else 0f
        if (m.meanSaturation < satFloor) return false
        if (m.spread < min(ref.spread * 0.90f, OptimizationStandard.SPREAD_FLOOR_CAP)) return false
        if (m.stdLuma < ref.stdLuma * 0.90f) return false
        // Goal-directed convergence: the frame must actually arrive, not just
        // happen to sit above the anti-clipping ceilings.
        if (m.meanLuma < t.mean - 0.075f) return false
        if (m.spread < t.spread * 0.72f) return false
        if (newCast > t.cast + 0.06f && newCast >= origCast * 0.85f) return false
        return true
    }

    fun defect(m: ImageStats, ref: ImageStats): Float {
        val t = targetFor(ref)
        val base = AutoEnhance.defect(m, ref, keyFloor(ref))
        val origCast = abs(ref.warmth) + abs(ref.greenCast) * 0.8f
        val newCast = abs(m.warmth) + abs(m.greenCast) * 0.8f
        val cast = max(0f, newCast - origCast - 0.02f) / 0.08f
        val satFloor = if (ref.meanLuma > 0.35f) {
            min(ref.meanSaturation * 0.88f, OptimizationStandard.SAT_FLOOR_CAP + 0.02f)
        } else 0f
        val dull = max(0f, satFloor - m.meanSaturation) / 0.10f
        // Luminous frames keep their light: recovering dead white must not
        // flatten the colourful highlight end of the histogram.
        val lostLight = if (ref.p95 > 0.95f) {
            max(0f, min(ref.p95 * 0.90f, 0.88f) - m.p95) / 0.06f
        } else 0f
        val meanGap = max(0f, t.mean - m.meanLuma) / 0.12f
        val spreadGap = max(0f, t.spread * 0.85f - m.spread) / 0.16f
        val satGap = max(0f, t.saturation - m.meanSaturation) / 0.08f
        return base + cast * 1.8f + dull * 1.5f + lostLight * 2.5f +
            meanGap * 1.4f + spreadGap * 0.9f + satGap * 0.8f
    }

    /**
     * Corrects tone (legacy endpoint loop) AND rolls back colour parameters when
     * the real render drifted in hue / saturation. Colour is only ever pulled
     * back toward fidelity, never pushed further.
     */
    fun refine(
        candidate: EditAdjustments,
        m: ImageStats,
        ref: ImageStats,
        round: Int
    ): EditAdjustments {
        var out = AutoEnhance.refine(candidate, m, round)
        // Priority order matters: a dark or over-pressed frame must be lifted
        // BEFORE contrast is stretched, because the renderer's contrast pivot
        // sits at 0.5 and would otherwise push every mid-dark pixel downward.
        val t = targetFor(ref)
        val meanFloor = max(keyFloor(ref), ref.meanLuma * OptimizationStandard.MIN_MEAN_RETENTION)
        when {
            m.meanLuma < meanFloor + 0.015f && m.blownWhiteClip <= OptimizationStandard.MAX_BLOWN_WHITE -> {
                val ev = min(0.45f, (meanFloor + 0.03f - m.meanLuma) * 1.8f / (1f + round * 0.4f))
                out = out.copy(
                    exposure = (out.exposure + ev).coerceIn(-2f, 2.2f),
                    contrast = min(out.contrast, 12f)
                )
            }
            m.meanLuma < t.mean - 0.045f && m.blownWhiteClip <= OptimizationStandard.MAX_BLOWN_WHITE -> {
                val ev = min(0.75f, (t.mean - m.meanLuma) * 1.6f / (1f + round * 0.45f))
                out = out.copy(
                    exposure = (out.exposure + ev).coerceIn(-2f, 2.2f),
                    contrast = min(out.contrast, 22f)
                )
            }
            m.meanLuma >= t.mean - 0.045f && m.spread < t.spread -> {
                val step = (t.spread - m.spread) * 55f / (1f + round * 0.45f)
                out = out.copy(contrast = (out.contrast + step).coerceIn(0f, 48f))
            }
        }
        val origCast = abs(ref.warmth) + abs(ref.greenCast) * 0.8f
        val newCast = abs(m.warmth) + abs(m.greenCast) * 0.8f
        // Colour is only ever pulled back toward fidelity — never pushed
        // further by the loop, so hint and button always agree on white balance.
        if (newCast > origCast + 0.015f) {
            out = out.copy(
                temperature = out.temperature * 0.55f,
                tint = out.tint * 0.55f,
                shadowTint = out.shadowTint * 0.55f,
                hsl = HslAdjustments.Neutral
            )
        }
        val satFloor = max(
            if (ref.meanLuma > 0.35f) {
                min(ref.meanSaturation * 0.88f, OptimizationStandard.SAT_FLOOR_CAP + 0.02f)
            } else 0f,
            min(t.saturation, 0.52f)
        )
        if (m.meanSaturation < satFloor - 0.01f) {
            out = out.copy(
                vibrance = (out.vibrance + (satFloor - m.meanSaturation) * 160f)
                    .coerceIn(-22f, 70f)
            )
        }
        return out.normalized()
    }
}
