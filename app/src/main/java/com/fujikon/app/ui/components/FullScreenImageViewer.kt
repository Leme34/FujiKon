package com.fujikon.app.ui.components

import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog as ComposeDialog
import androidx.compose.ui.window.DialogProperties

/**
 * 全屏查看当前成片：复用 [ZoomableImage] 的双击 / 双指缩放、拖动平移与长按对比手势。
 *
 * - 关闭：单击画面、点右上角关闭按钮，或按系统返回键（含 Android 13+ 预测式返回）。
 * - 双击缩放 / 双指缩放 / 拖动平移照常可用；单击与双击按时间窗区分，互不误触。
 * - 长按画面显示原图（与编辑器预览区一致），松手回到成片；[onComparingChange] 可观测该状态。
 * - 展示的是编辑器传进来的当前预览位图，因此与用户屏幕上看到的成片一致。
 *
 * 位置：Compose Dialog 默认高度为 WRAP_CONTENT，仅靠内容 fillMaxSize 会让图片
 * 视觉上偏下；这里强制把 Dialog 窗口设为 MATCH_PARENT，图片便落在屏幕正中央。
 */
@Composable
fun FullScreenImageViewer(
    bitmap: Bitmap,
    original: Bitmap? = null,
    onDismiss: () -> Unit,
    onComparingChange: (Boolean) -> Unit = {}
) {
    var comparing by remember { mutableStateOf(false) }

    ComposeDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        val view = LocalView.current
        if (!view.isInEditMode) {
            SideEffect {
                // 向上找承载本内容的 Dialog，强制窗口铺满屏幕（宽高都 MATCH_PARENT）。
                // 否则 Dialog 默认 WRAP_CONTENT 高度会让图片只在内容区居中、整体偏下。
                var ctx: Context? = view.context
                while (ctx != null) {
                    if (ctx is Dialog) {
                        ctx.window?.setLayout(
                            WindowManager.LayoutParams.MATCH_PARENT,
                            WindowManager.LayoutParams.MATCH_PARENT
                        )
                        break
                    }
                    ctx = (ctx as? ContextWrapper)?.baseContext
                }
            }
        }

        BackHandler(enabled = true, onBack = onDismiss)
        Box(Modifier.fillMaxSize()) {
            ZoomableImage(
                bitmap = bitmap,
                original = original,
                comparing = comparing,
                onComparingChange = { active ->
                    comparing = active
                    onComparingChange(active)
                },
                enableCompare = true,
                // 单击（延迟裁决后）关闭全屏；双击仍走原有缩放逻辑。
                onSingleTap = onDismiss,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("fullscreen_preview")
            )
            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    // 窗口铺满屏幕（decorFitsSystemWindows=false），避开状态栏。
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .padding(12.dp)
                    .size(40.dp)
                    .testTag("fullscreen_close")
            ) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = "关闭全屏预览",
                    tint = Color.White
                )
            }
        }
    }
}
