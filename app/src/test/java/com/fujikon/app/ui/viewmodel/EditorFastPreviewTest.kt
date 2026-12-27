package com.fujikon.app.ui.viewmodel

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.fujikon.app.agnes.AgnesImageService
import com.fujikon.app.data.AppSettings
import com.fujikon.app.data.EditAdjustments
import com.fujikon.app.data.PhotoItem
import com.fujikon.app.data.Preset
import com.fujikon.app.data.PresetRepository
import com.fujikon.app.data.SelectionStore
import com.fujikon.app.render.ExportManager
import com.fujikon.app.render.ImageRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * 1.6.96 交互分级预览：拖动滑块用低分辨率即时渲染（跟手），松手后高清覆盖。
 * 这里验证「快速预览不改正式编辑状态/历史」且「渲染确实在更小的图上进行」。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EditorFastPreviewTest {

    private class RecordingRenderer : ImageRenderer() {
        val calls = AtomicInteger(0)
        @Volatile var lastSourceWidth = 0
        override suspend fun render(source: Bitmap, preset: Preset, forExport: Boolean): Bitmap {
            calls.incrementAndGet()
            lastSourceWidth = source.width
            return Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
                .also { it.setPixel(0, 0, calls.get()) }
        }
    }

    private lateinit var context: Context
    private lateinit var sourceFile: File
    private lateinit var cacheDir: File
    private lateinit var renderer: RecordingRenderer
    private lateinit var vm: EditorViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("fujikon_settings", Context.MODE_PRIVATE)
            .edit().clear().commit()
        sourceFile = File(context.cacheDir, "fast_preview_source.jpg")
        javaClass.getResourceAsStream("/test_photo.jpg")!!.use { input ->
            sourceFile.outputStream().use { output -> input.copyTo(output) }
        }
        cacheDir = File(context.cacheDir, "fast_preview_test").apply { mkdirs() }

        val photo = PhotoItem(
            id = 7L, uri = Uri.fromFile(sourceFile), displayName = "photo.jpg",
            dateTaken = 0L, dateAdded = 0L, bucketId = "b", bucketName = "b",
            width = 48, height = 64, mimeType = "image/jpeg", size = sourceFile.length()
        )
        val settings = AppSettings(context)
        renderer = RecordingRenderer()
        vm = EditorViewModel(
            context = context,
            presetRepository = PresetRepository(context),
            selectionStore = SelectionStore().apply {
                setPhotos(listOf(photo))
                setPreset(Preset.NONE_ID)
            },
            renderer = renderer,
            exportManager = ExportManager(context, ImageRenderer(), settings),
            settings = settings,
            agnesImageService = AgnesImageService(),
            aiCacheDir = cacheDir
        ).also { it.fastPreviewThrottleMs = 0L }
    }

    @After
    fun tearDown() {
        Thread.sleep(150)
        Dispatchers.resetMain()
        sourceFile.delete()
        cacheDir.deleteRecursively()
    }

    private suspend fun await(label: String, predicate: (EditorViewModel.UiState) -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            if (predicate(vm.state.value)) return
            delay(10)
        }
        throw AssertionError("等待超时：$label | ${vm.state.value}")
    }

    @Test
    fun fastPreviewUpdatesRenderedWithoutTouchingStateOrHistory() = runBlocking {
        await("首帧") { !it.loading && it.rendered != null && it.historyIndex == 0 }
        val adjustmentsBefore = vm.state.value.adjustments
        val historyBefore = vm.state.value.historyEntries.size
        val callsBefore = renderer.calls.get()

        vm.setAdjustmentsFast(EditAdjustments(contrast = 30f))

        await("快速预览落定") { !it.loading && renderer.calls.get() > callsBefore }
        // 快速预览只换画面，不改正式编辑状态与历史。
        assertEquals(adjustmentsBefore, vm.state.value.adjustments)
        assertEquals(historyBefore, vm.state.value.historyEntries.size)
        assertNotNull(vm.state.value.rendered)
        // 快速渲染确实在更小的原图上跑（fastPreviewMaxDimension <= 1024）。
        assertTrue(
            "快速预览源图应更小，实际 ${renderer.lastSourceWidth}",
            renderer.lastSourceWidth <= vm.fastPreviewMaxDimension
        )
    }

    @Test
    fun releaseRendersFullResolutionOverFastPreview() = runBlocking {
        await("首帧") { !it.loading && it.rendered != null && it.historyIndex == 0 }
        val historySizeAtStart = vm.state.value.historyEntries.size

        val callsBefore = renderer.calls.get()
        vm.setAdjustmentsFast(EditAdjustments(contrast = 30f))
        await("快速预览落定") { !it.loading && renderer.calls.get() > callsBefore }
        val callsAfterFast = renderer.calls.get()

        // 松手：正式渲染应更新正式状态、记历史，并再渲染一次。
        vm.setAdjustments(EditAdjustments(contrast = 30f), "对比度")
        await("高清渲染落定") {
            !it.loading && renderer.calls.get() > callsAfterFast &&
                it.adjustments.contrast == 30f && it.historyIndex >= 1
        }
        // 松手后正式状态与历史都已更新（快速预览阶段不会做这两件事）。
        assertEquals(30f, vm.state.value.adjustments.contrast, 0.001f)
        assertTrue("松手应记入历史", vm.state.value.historyEntries.size > historySizeAtStart)
    }
}
