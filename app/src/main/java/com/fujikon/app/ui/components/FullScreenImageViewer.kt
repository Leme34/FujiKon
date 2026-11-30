package com.fujikon.app.ui.components

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/**
 * 全屏查看当前成片：复用 [ZoomableImage] 的双击 / 双指缩放与拖动平移手势。
 *
 * - 关闭：单击画面、点右上角关闭按钮，或按系统返回键（含 Android 13+ 预测式返回）。
 * - 双击缩放 / 双指缩放 / 拖动平移照常可用；单击与双击按时间窗区分，互不误触。
 * - 全屏下无「原图对比」语义，关闭长按对比以免误触发震动与回调。
 * - 展示的是编辑器传进来的当前预览位图，因此与用户屏幕上看到的成片一致。
 */
@Composable
fun FullScreenImageViewer(
    bitmap: Bitmap,
    onDismiss: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        BackHandler(enabled = true, onBack = onDismiss)
        Box(Modifier.fillMaxSize()) {
            ZoomableImage(
                bitmap = bitmap,
                original = null,
                comparing = false,
                onComparingChange = {},
                enableCompare = false,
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
