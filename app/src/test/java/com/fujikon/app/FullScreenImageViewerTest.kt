package com.fujikon.app

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.test.down
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.up
import com.fujikon.app.ui.components.FullScreenImageViewer
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FullScreenImageViewerTest {

    @get:Rule
    val rule = createComposeRule()

    private fun sampleBitmap() = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.GREEN)
    }

    @Test
    fun viewerShowsPreviewAndCloseButtonDismisses() {
        var dismissed = 0
        rule.setContent {
            FullScreenImageViewer(bitmap = sampleBitmap(), onDismiss = { dismissed++ })
        }

        rule.onNodeWithTag("fullscreen_preview").assertExists()
        rule.onNodeWithTag("fullscreen_close").assertExists()
        rule.onNodeWithTag("fullscreen_close").performClick()
        rule.waitForIdle()
        assertEquals("close button should dismiss the full-screen viewer", 1, dismissed)
    }

    @Test
    fun doubleTapZoomDoesNotDismiss() {
        var dismissed = 0
        rule.setContent {
            FullScreenImageViewer(bitmap = sampleBitmap(), onDismiss = { dismissed++ })
        }

        // 全屏内双击用于放大，不应误触关闭。
        rule.onNodeWithTag("fullscreen_preview").performTouchInput {
            down(center)
            up()
            down(center)
            up()
        }
        Thread.sleep(500)
        rule.waitForIdle()
        assertEquals("double-tap zoom must not dismiss the viewer", 0, dismissed)
    }

    @Test
    fun singleTapOnPictureDismisses() {
        var dismissed = 0
        rule.setContent {
            FullScreenImageViewer(bitmap = sampleBitmap(), onDismiss = { dismissed++ })
        }

        // 单击（等裁决窗口结束）应关闭全屏。
        rule.onNodeWithTag("fullscreen_preview").performTouchInput { down(center); up() }
        rule.waitUntil(3_000) { dismissed == 1 }
        assertEquals("single tap on picture should dismiss the viewer", 1, dismissed)
    }

    @Test
    fun longPressShowsOriginalInFullScreen() {
        var comparing: Boolean? = null
        rule.setContent {
            FullScreenImageViewer(
                bitmap = sampleBitmap(),
                original = sampleBitmap(),
                onDismiss = {},
                onComparingChange = { comparing = it }
            )
        }

        // 长按超过阈值应进入对比状态，松手后退出。
        rule.onNodeWithTag("fullscreen_preview").performTouchInput { down(center) }
        rule.waitUntil(3_000) { comparing == true }
        assertEquals("long press in full-screen should show the original", true, comparing)

        rule.onNodeWithTag("fullscreen_preview").performTouchInput { up() }
        rule.waitUntil(3_000) { comparing == false }
        assertEquals("release should return to the rendered image", false, comparing)
    }
}
