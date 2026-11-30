package com.fujikon.app

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.down
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.up
import androidx.compose.ui.unit.dp
import com.fujikon.app.ui.components.ZoomableImage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ZoomableImageTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun holdToCompareSurvivesTheBitmapSwap() {
        val rendered = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.RED)
        }
        val original = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLUE)
        }
        var comparing by mutableStateOf(false)

        rule.setContent {
            ZoomableImage(
                bitmap = if (comparing) original else rendered,
                original = original,
                comparing = comparing,
                onComparingChange = { comparing = it },
                modifier = Modifier
                    .size(180.dp)
                    .testTag("zoom"),
                resetKey = "photo"
            )
        }

        rule.onNodeWithTag("zoom").performTouchInput { down(center) }
        rule.waitUntil(3_000) { comparing }
        rule.waitForIdle()
        assertTrue("holding should reveal the original", comparing)

        rule.onNodeWithTag("zoom").performTouchInput { up() }
        rule.waitUntil(3_000) { !comparing }
        assertFalse("releasing should return to the rendered image", comparing)
    }

    @Test
    fun singleTapInvokesCallback() {
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.RED)
        }
        var taps = 0

        rule.setContent {
            ZoomableImage(
                bitmap = bitmap,
                original = null,
                comparing = false,
                onComparingChange = {},
                modifier = Modifier
                    .size(180.dp)
                    .testTag("zoom"),
                onSingleTap = { taps++ }
            )
        }

        rule.onNodeWithTag("zoom").performTouchInput { down(center); up() }
        // 单击需等 300ms 裁决窗口结束（期间没有第二下）才触发。
        rule.waitUntil(3_000) { taps == 1 }
        assertTrue("a short single tap should fire the full-screen callback", taps == 1)
    }

    @Test
    fun doubleTapMustNotFireSingleTapCallback() {
        // 核心：双击缩放与单击共存，第二下必须撤销单击裁决。
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.RED)
        }
        var taps = 0

        rule.setContent {
            ZoomableImage(
                bitmap = bitmap,
                original = null,
                comparing = false,
                onComparingChange = {},
                modifier = Modifier
                    .size(180.dp)
                    .testTag("zoom"),
                onSingleTap = { taps++ }
            )
        }

        rule.onNodeWithTag("zoom").performTouchInput {
            down(center); up()
            down(center); up()
        }
        // 等过裁决窗口：若双击误触单击，taps 会变成 1。
        Thread.sleep(500)
        rule.waitForIdle()
        assertTrue("double tap must zoom, never fire the single-tap callback", taps == 0)
    }

    @Test
    fun compareDisabledSkipsLongPress() {
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.RED)
        }
        var compareCalls = 0

        rule.setContent {
            ZoomableImage(
                bitmap = bitmap,
                original = bitmap,
                comparing = false,
                onComparingChange = { compareCalls++ },
                modifier = Modifier
                    .size(180.dp)
                    .testTag("zoom"),
                enableCompare = false
            )
        }

        rule.onNodeWithTag("zoom").performTouchInput { down(center) }
        // 超过长按阈值（430ms），确认对比回调从未被触发。
        Thread.sleep(600)
        rule.onNodeWithTag("zoom").performTouchInput { up() }
        rule.waitForIdle()
        assertTrue("full-screen viewer must not trigger long-press compare", compareCalls == 0)
    }
}
