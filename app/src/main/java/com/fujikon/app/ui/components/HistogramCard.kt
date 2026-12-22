package com.fujikon.app.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.fujikon.app.data.EditAdjustments
import com.fujikon.app.data.Preset
import com.fujikon.app.render.AutoEnhance
import com.fujikon.app.render.AutoEnhanceResult
import com.fujikon.app.render.ImageStats
import com.fujikon.app.render.MlPersonDetector
import com.fujikon.app.render.PhotoUnderstanding
import com.fujikon.app.render.PortraitRegionRegistry
import com.fujikon.app.render.understandPhoto
import com.fujikon.app.render.OptimizationReport
import com.fujikon.app.render.PresetRecommendation
import com.fujikon.app.render.PresetRecommender
import com.fujikon.app.ui.theme.Amber
import com.fujikon.app.ui.theme.InkElevated
import com.fujikon.app.ui.theme.Outline
import com.fujikon.app.ui.theme.TextPrimary
import com.fujikon.app.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 分区与推荐默认收起，初次进入编辑器不被说明文字占满。 */
internal const val AUTO_ENHANCE_DETAILS_DEFAULT_EXPANDED = false

/** 一键优化按钮底色：全透明，取代旧的浅黄填充。 */
internal val AutoEnhanceButtonFill: Color = Color.Transparent


/** One-line, explainable summary of what the closed loop actually measured. */
private fun reportLine(r: OptimizationReport): String {
    val rounds = if (r.iterations == 0) {
        "原片已达标 · 无需调整"
    } else {
        "闭环 ${r.iterations} 轮" + if (r.converged) "达标" else "取最优"
    }
    // Report the colourless dead-white fraction, not the old "highlight" one:
    // a bright but colourful sky is a feature, not a defect to be eliminated.
    return "$rounds · 死白 ${"%.1f".format(r.blownWhiteClip * 100)}% / " +
        "暗部 ${"%.1f".format(r.shadowClip * 100)}%"
}

/**
 * Lightroom-style live histogram overlaid on the preview.
 *
 * The card uses the same translucent gradient as the adjustments panel and is
 * always visible while a preview is rendered. Below the chart it shows the
 * problems actually measured in the pixels and a one-tap "一键优化" button.
 *
 * 1.6.53 起「一键优化」是**纯参数化、内容感知**的闭环：不再预套「通透胶片」
 * 或任何滤镜，也不切换当前预设。它在原图（降采样副本）上智能求解 App 现有的
 * 调节参数——影调氛围 / 光感质感层次 / 人像美颜美白——并在真实渲染像素上
 * 闭环验证不过曝 / 不死黑，见 [AutoEnhance.optimizeOneTap]。求得的参数通过
 * [onApplyAdjustments] 同步进调节列表，用户可逐项二次调整。
 * 分区说明、收敛报告与离线预设推荐合并为一个可折叠白字面板。
 */
@Composable
fun HistogramCard(
    bitmap: Bitmap?,
    currentAdjustments: EditAdjustments,
    onApplyAdjustments: (EditAdjustments) -> Unit,
    /** Presets available for the offline, explainable recommendation. */
    presets: List<Preset> = emptyList(),
    onSelectPreset: (String) -> Unit = {},
    /** Unedited original: the closed loop must verify against this, not the
     *  already-graded preview, or repeated taps would drift. */
    sourceBitmap: Bitmap? = null,
    /** Kept for API compatibility; 1.6.53 起一键优化不套任何滤镜基准，
     *  该参数不再参与求解（渲染基准恒为 Preset.none()）。 */
    basePreset: Preset? = null,
    modifier: Modifier = Modifier,
    width: Dp = 190.dp
) {
    var data by remember { mutableStateOf<ImageStats?>(null) }
    var optimised by remember { mutableStateOf<AutoEnhanceResult?>(null) }
    var appliedSummary by remember { mutableStateOf<String?>(null) }
    var recommendations by remember { mutableStateOf<List<PresetRecommendation>>(emptyList()) }
    var report by remember { mutableStateOf<OptimizationReport?>(null) }
    var optimizing by remember { mutableStateOf(false) }
    /**
     * 1.6.57：照片理解结果（人体 + 场景 + 人脸），按「照片」只算一次。
     * 提示与按钮共用同一结论，保证「是否做美颜 / 用哪套场景策略」两处
     * 完全一致；美食/风景/文档/夜景场景或无人体一律不美颜。
     */
    var understanding by remember { mutableStateOf<PhotoUnderstanding?>(null) }
    /** Whether the zone description + report + preset picks panel is expanded. */
    var detailsExpanded by remember { mutableStateOf(AUTO_ENHANCE_DETAILS_DEFAULT_EXPANDED) }
    val scope = rememberCoroutineScope()

    // Reset only when the PHOTO changes, not on every preview re-render, so the
    // "已优化 · 闭环 N 轮达标" confirmation stays visible after applying.
    LaunchedEffect(sourceBitmap) {
        appliedSummary = null
        report = null
        // 1.6.57：一次推理得到人脸 / 场景 / 人体三路证据（后台只跑一次）。
        // 先清空，避免上一张照片的结论被短暂误用；美食/风景/文档/夜景
        // 场景或识别不到人体时，一键优化完全不启用人像美颜。
        understanding = null
        // 换照片先清空上一张的人像蒙版，避免串图。
        PortraitRegionRegistry.clear()
        val u = withContext(Dispatchers.Default) { understandPhoto(sourceBitmap) }
        // 1.6.57 阶段一：仅确证有人体（且场景允许美颜）时，安装人像区域
        // 蒙版，让渲染器把磨皮/美白限定在人体上；美食/风景/文档一律不装。
        if (u.beautyAllowed) {
            val mask = withContext(Dispatchers.Default) { MlPersonDetector.personMaskFor(sourceBitmap) }
            PortraitRegionRegistry.install(sourceBitmap, mask)
        }
        understanding = u
    }
    // 1.6.98 提速：把「预设推荐」与「一键优化提示」合并到同一次 analyse。
    // 旧实现是两个独立 LaunchedEffect 各自对 bitmap（2048 预览）跑一遍
    // AutoEnhance.analyse —— 每次预览重渲染、每次调节都会白跑一次全尺寸遍历。
    // 现在统计只算一次，推荐与提示共用；昂贵的 render→verify 闭环仍只在按钮
    // 点击时执行，滑块拖动不会卡顿。输出与合并前逐项一致。
    LaunchedEffect(bitmap, presets, currentAdjustments, understanding) {
        // 1.6.110 提速：连续调节时新值会取消上一次协程，120ms 防抖保证
        // 只在手指停下后算一次直方图/建议/推荐，不再随每个中间参数重复全帧分析。
        delay(120)
        val result = withContext(Dispatchers.Default) {
            val stats = AutoEnhance.analyse(bitmap)
            if (stats == null) {
                Triple<ImageStats?, AutoEnhanceResult?, List<PresetRecommendation>>(null, null, emptyList())
            } else {
                // 与一键优化按钮共用同一套内容感知增强 + 同一次照片理解，
                // 保证「建议优化」的提示与按钮实际结果一致。
                val u = understanding ?: PhotoUnderstanding.UNKNOWN
                val seed = AutoEnhance.suggestZoned(bitmap, stats, currentAdjustments)
                val enriched = AutoEnhance.enrichOneTap(
                    seed, stats, currentAdjustments,
                    personEvidence = if (u.beautyAllowed) u.person else null,
                    scene = u.scene
                )
                val picks = if (presets.isEmpty()) emptyList()
                    else PresetRecommender.rank(stats, presets)
                Triple(stats, enriched, picks)
            }
        }
        data = result.first
        optimised = result.second
        recommendations = result.third
    }

    val shape = RoundedCornerShape(16.dp)
    val hasDetails = optimised?.zones?.isNotEmpty() == true ||
        recommendations.isNotEmpty() || report != null
    val whiteOnPhoto = MaterialTheme.typography.labelSmall.copy(
        shadow = Shadow(Color.Black.copy(alpha = 0.55f), blurRadius = 3f)
    )
    Column(
        modifier = modifier
            .width(width)
            .background(
                brush = Brush.verticalGradient(
                    0f to InkElevated.copy(alpha = 0.10f),
                    0.30f to InkElevated.copy(alpha = 0.28f),
                    1f to InkElevated.copy(alpha = 0.52f)
                ),
                shape = shape
            )
            .border(1.dp, Outline.copy(alpha = 0.55f), shape)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(54.dp)
        ) {
            val w = size.width
            val h = size.height
            val bins = 64
            val bw = w / bins

            for (i in 1..3) {
                val x = w * i / 4f
                drawLine(
                    color = TextSecondary.copy(alpha = 0.16f),
                    start = Offset(x, 0f),
                    end = Offset(x, h),
                    strokeWidth = 1f
                )
            }
            drawLine(
                color = TextSecondary.copy(alpha = 0.20f),
                start = Offset(0f, h),
                end = Offset(w, h),
                strokeWidth = 1f
            )

            fun channel(values: FloatArray, color: Color) {
                val path = Path()
                path.moveTo(0f, h)
                for (i in 0 until bins) {
                    val x = i * bw + bw / 2f
                    val y = h - values[i].coerceIn(0f, 1f) * (h - 2f)
                    path.lineTo(x, y)
                }
                path.lineTo(w, h)
                path.close()
                drawPath(path, color.copy(alpha = 0.42f))
            }

            val d = data
            if (d != null) {
                channel(d.red, Color(0xFFFF5252))
                channel(d.green, Color(0xFF69D96F))
                channel(d.blue, Color(0xFF5A9BFF))
            } else {
                drawLine(
                    color = TextSecondary.copy(alpha = 0.25f),
                    start = Offset(0f, h),
                    end = Offset(w, h),
                    strokeWidth = 1f
                )
            }
        }

        Text(
            text = appliedSummary?.let { "已优化：$it" } ?: optimised?.let { res ->
                if (!res.changed || res.findings.isEmpty()) {
                    "曝光均衡，色调自然，无需优化"
                } else {
                    res.findings.take(2).joinToString(" · ") + "，建议一键优化"
                }
            } ?: "分析中…",
            style = MaterialTheme.typography.labelSmall.copy(
                shadow = Shadow(Color.Black.copy(alpha = 0.55f), blurRadius = 3f)
            ),
            color = if (appliedSummary != null) Amber else TextPrimary,
            maxLines = 2,
            modifier = Modifier.testTag("auto_enhance_hint")
        )

        // Collapsible panel: convergence report + zone description + presets.
        if (hasDetails) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { detailsExpanded = !detailsExpanded }
                        .padding(vertical = 2.dp)
                        .testTag("auto_enhance_details_toggle"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "分区与推荐",
                        style = whiteOnPhoto,
                        color = Color.White,
                        modifier = Modifier.testTag("auto_enhance_details_label")
                    )
                    Icon(
                        imageVector = if (detailsExpanded) {
                            Icons.Filled.ExpandLess
                        } else {
                            Icons.Filled.ExpandMore
                        },
                        contentDescription = if (detailsExpanded) "隐藏分区与推荐" else "显示分区与推荐",
                        tint = Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                }

                if (detailsExpanded) {
                    report?.let { r ->
                        Text(
                            text = reportLine(r),
                            style = whiteOnPhoto,
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.testTag("auto_enhance_report")
                        )
                    }
                    optimised?.let { res ->
                        if (res.zones.isNotEmpty()) {
                            Text(
                                text = "分区：" + res.zones.joinToString("、") +
                                    if (res.providerLabel.isNotEmpty()) "\n" + res.providerLabel else "",
                                style = whiteOnPhoto,
                                color = Color.White,
                                maxLines = 2,
                                modifier = Modifier.testTag("auto_enhance_zones")
                            )
                        }
                    }
                    if (recommendations.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "推荐预设（本机匹配）",
                                style = whiteOnPhoto,
                                color = Color.White,
                                modifier = Modifier.testTag("preset_recommendation_header")
                            )
                            recommendations.forEach { rec ->
                                Text(
                                    text = "· ${rec.presetName} — ${rec.reason}",
                                    style = whiteOnPhoto,
                                    color = Color.White,
                                    maxLines = 1,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onSelectPreset(rec.presetId) }
                                        .testTag("preset_recommendation")
                                )
                            }
                        }
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(28.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(AutoEnhanceButtonFill)
                .border(1.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(14.dp))
                .clickable(enabled = optimised != null && !optimizing) {
                    optimised ?: return@clickable
                    scope.launch {
                        optimizing = true
                        try {
                            // 1.6.53：纯参数化内容感知闭环，取消「先套通透胶片」，
                            // 也不切换当前预设。求解影调氛围 / 光感质感层次 /
                            // 人像美颜美白的整套参数，并在真实渲染像素上闭环验证
                            // 不死黑、不发灰、不过曝。
                            val result = withContext(Dispatchers.Default) {
                                // 与提示共用同一次照片理解；若刚进页面识别尚未
                                // 完成就点击，这里补算一次，绝不凭肤色占比猜测
                                // 而误加人像美颜。美食/风景/文档/夜景场景由
                                // scene 门控再次兜底。
                                val src = sourceBitmap ?: bitmap
                                val u = understanding ?: understandPhoto(src)
                                AutoEnhance.optimizeOneTap(
                                    source = src,
                                    current = currentAdjustments,
                                    personEvidence = if (u.beautyAllowed) u.person else null,
                                    scene = u.scene
                                )
                            }
                            // 结果是一组普通调节参数：同步进调节列表，用户可
                            // 逐项二次调整；不再 onSelectPreset 切换任何滤镜。
                            appliedSummary = result.summary
                            report = result.report
                            onApplyAdjustments(result.adjustments)
                        } finally {
                            optimizing = false
                        }
                    }
                }
                .testTag("auto_enhance_button"),
            contentAlignment = Alignment.Center
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Filled.AutoAwesome,
                    contentDescription = null,
                    tint = Amber,
                    modifier = Modifier.size(13.dp)
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    if (optimizing) "优化中…" else "一键优化",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = Amber
                )
            }
        }
    }
}
