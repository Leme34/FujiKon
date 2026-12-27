package com.fujikon.app.ui.viewmodel

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.fujikon.app.AppContainer
import com.fujikon.app.agnes.AgnesException
import com.fujikon.app.agnes.AgnesImageService
import com.fujikon.app.agnes.AgnesTextService
import com.fujikon.app.data.Album
import com.fujikon.app.data.AppSettings
import com.fujikon.app.data.ChannelToneCurves
import com.fujikon.app.data.EditAdjustments
import com.fujikon.app.data.EditCrop
import com.fujikon.app.data.EditHistory
import com.fujikon.app.data.EditSnapshot
import com.fujikon.app.data.LensBlur
import com.fujikon.app.data.PhotoItem
import com.fujikon.app.data.PhotoRepository
import com.fujikon.app.data.Preset
import com.fujikon.app.data.PresetRepository
import com.fujikon.app.data.PresetRepository.BinaryImportResult
import com.fujikon.app.data.PresetRepository.IncomingPreset
import com.fujikon.app.data.SelectionStore
import com.fujikon.app.data.ToneCurve
import com.fujikon.app.data.ToneCurveChannel
import com.fujikon.app.ncp.PictureControlParser
import com.fujikon.app.nikonpc.NikonPcPreset
import com.fujikon.app.nikonpc.NikonPcService
import com.fujikon.app.nikonpc.presetSummary
import com.fujikon.app.render.AutoEnhance
import com.fujikon.app.render.BitmapLoader
import com.fujikon.app.render.ExportManager
import com.fujikon.app.render.ExportCoordinator
import com.fujikon.app.render.ImageRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

class PresetsViewModel(private val repository: PresetRepository) : ViewModel() {
    /** 未删除的预设（编辑器 / 相册 / 选择预设列表共用）。 */
    val presets: StateFlow<List<Preset>> = repository.presets
    /** 「已删除」列表，供首页筛选查看与恢复。 */
    val deletedPresets: StateFlow<List<Preset>> = repository.deletedPresets
    val ready: StateFlow<Boolean> = repository.ready

    init {
        viewModelScope.launch { repository.load() }
    }

    suspend fun importUris(uris: List<Uri>): PresetRepository.ImportResult = repository.importUris(uris)

    suspend fun restoreSamples(): Int = repository.restoreSamples()

    suspend fun update(preset: Preset) = repository.update(preset)

    suspend fun toggleFavorite(preset: Preset) =
        repository.update(preset.copy(favorite = !preset.favorite))

    /** 软删除：移入「已删除」列表，文件与用户态保留，可恢复。 */
    suspend fun delete(id: String) = repository.delete(id)

    /** 从「已删除」列表恢复。 */
    suspend fun restore(id: String) = repository.restore(id)

    /** 彻底删除（仅在「已删除」列表里提供）。 */
    suspend fun deletePermanently(id: String) = repository.deletePermanently(id)

    /** 导出全量预设备份为 JSON 字符串。 */
    suspend fun exportBackupJson(): String = repository.exportBackupJson()

    /** 解析备份摘要（导入前预览）。 */
    fun inspectBackup(json: String) = repository.inspectBackup(json)

    /** 从备份全量恢复预设列表。 */
    suspend fun restoreFromBackup(json: String): PresetRepository.RestoreResult =
        repository.restoreFromBackup(json)
}

class NikonPcViewModel(
    private val service: NikonPcService,
    private val repository: PresetRepository
) : ViewModel() {

    sealed interface ItemState {
        data object Idle : ItemState
        data object Importing : ItemState
        data object Imported : ItemState
        data object Duplicate : ItemState
        data class Failed(val message: String) : ItemState
    }

    /**
     * Lazily built preview for one download row: the decoded preset plus the
     * summary built from its parameters.
     */
    sealed interface PreviewState {
        data object Loading : PreviewState
        data class Ready(val preset: Preset, val description: String) : PreviewState
        data class Failed(val message: String) : PreviewState
    }

    data class UiState(
        val catalog: List<NikonPcPreset> = emptyList(),
        val loading: Boolean = false,
        val error: String? = null,
        val query: String = "",
        val statuses: Map<String, ItemState> = emptyMap(),
        val previews: Map<String, PreviewState> = emptyMap(),
        /** Summaries fetched from `loadNpc`, keyed by preset path; powers search. */
        val descriptions: Map<String, String> = emptyMap(),
        /** Photo behind nikonpc.com's `cLutImage` preview canvas. */
        val previewPhoto: Bitmap? = null,
        val importingAll: Boolean = false,
        val progressDone: Int = 0,
        val progressTotal: Int = 0,
        val progressName: String = "",
        val notice: String? = null,
        val errors: List<String> = emptyList()
    ) {
        val filteredCatalog: List<NikonPcPreset>
            get() {
                val search = query.trim()
                if (search.isEmpty()) return catalog
                return catalog.filter { preset ->
                    val description = (previews[preset.path] as? PreviewState.Ready)?.description
                        ?: descriptions[preset.path]
                    preset.name.contains(search, ignoreCase = true) ||
                        preset.category.contains(search, ignoreCase = true) ||
                        preset.path.contains(search, ignoreCase = true) ||
                        preset.slot.contains(search, ignoreCase = true) ||
                        description?.contains(search, ignoreCase = true) == true
                }
            }

        val importableCount: Int
            get() = catalog.count { preset ->
                val status = statuses[preset.path]
                status !is ItemState.Imported && status !is ItemState.Duplicate
            }

        val allDone: Boolean
            get() = catalog.isNotEmpty() && importableCount == 0
    }

    private data class DownloadedPreset(
        val item: NikonPcPreset,
        val bytes: ByteArray
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var importAllJob: Job? = null

    private val previewSlots = Semaphore(2)
    private val previewJobs = mutableMapOf<String, Job>()
    private var descriptionJob: Job? = null

    init {
        loadCatalog()
    }

    fun loadCatalog(force: Boolean = false) {
        val current = _state.value
        if (current.loading) return
        if (!force && current.catalog.isNotEmpty()) return
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            try {
                val catalog = service.fetchCatalog()
                val previewPhoto = service.fetchPreviewImage()
                    ?.let { bytes ->
                        withContext(Dispatchers.Default) {
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        }
                    }
                _state.update {
                    it.copy(
                        catalog = catalog,
                        previewPhoto = previewPhoto ?: it.previewPhoto,
                        loading = false,
                        error = null
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        loading = false,
                        error = e.message ?: "加载 nikonpc 预设失败"
                    )
                }
            }
        }
    }

    fun setQuery(query: String) {
        _state.update { it.copy(query = query) }
        if (query.isNotBlank()) ensureDescriptions()
    }

    /**
     * Fetches `loadNpc` metadata for presets whose summary is not known yet so
     * that content search can match every preset, not only the rows that have
     * already been scrolled into view.
     */
    private fun ensureDescriptions() {
        if (descriptionJob?.isActive == true) return
        val state = _state.value
        val missing = state.catalog.filter { item ->
            state.descriptions[item.path] == null &&
                (state.previews[item.path] as? PreviewState.Ready)?.description == null
        }
        if (missing.isEmpty()) return
        descriptionJob = viewModelScope.launch {
            val slots = Semaphore(4)
            supervisorScope {
                missing.map { item ->
                    async {
                        slots.withPermit {
                            try {
                                val summary = presetSummary(service.fetchMetadata(item))
                                _state.update {
                                    it.copy(descriptions = it.descriptions + (item.path to summary))
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                // Keep the row searchable by name even if its note is unavailable.
                            }
                        }
                    }
                }.awaitAll()
            }
        }
    }

    /**
     * Builds the preview for a row in the download list.
     *
     * nikonpc.com has no per-preset sample image: its `cLutImage` canvas draws
     * the site's preview photo through the preset. The list therefore mimics it
     * by rendering the downloaded preset on that same photo, and summarises the
     * decoded parameters. Files are downloaded for visible rows only and cached
     * on disk, so importing a preset afterwards does not download it again.
     */
    fun requestPreview(item: NikonPcPreset, force: Boolean = false) {
        val preview = _state.value.previews[item.path]
        if (!force && (preview is PreviewState.Ready || preview is PreviewState.Loading)) return
        if (previewJobs[item.path]?.isActive == true) return

        _state.update { it.copy(previews = it.previews + (item.path to PreviewState.Loading)) }
        previewJobs[item.path] = viewModelScope.launch {
            try {
                val ready = previewSlots.withPermit {
                    val bytes = service.download(item)
                    val control = PictureControlParser.parse(bytes, item.name)
                    val preset = Preset.from(
                        control = control,
                        id = "nikonpc:${item.path}",
                        fileName = "",
                        fileSize = 0,
                        isSample = false,
                        contentHash = "",
                        sourceName = item.path
                    ).copy(name = item.name)
                    PreviewState.Ready(preset, presetSummary(control))
                }
                _state.update {
                    it.copy(
                        previews = it.previews + (item.path to ready),
                        descriptions = it.descriptions + (item.path to ready.description)
                    )
                }
            } catch (e: CancellationException) {
                _state.update { it.copy(previews = it.previews - item.path) }
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        previews = it.previews + (
                            item.path to PreviewState.Failed(e.message ?: "示例加载失败")
                            )
                    )
                }
            } finally {
                previewJobs.remove(item.path)
            }
        }
    }

    fun importOne(item: NikonPcPreset) {
        val current = _state.value
        if (current.importingAll) {
            _state.update { it.copy(notice = "请等待批量导入完成") }
            return
        }
        when (current.statuses[item.path]) {
            ItemState.Importing, ItemState.Imported, ItemState.Duplicate -> return
            else -> Unit
        }

        setStatus(item.path, ItemState.Importing)
        viewModelScope.launch {
            val bytes = try {
                service.download(item)
            } catch (e: CancellationException) {
                setStatus(item.path, ItemState.Idle)
                throw e
            } catch (e: Exception) {
                val message = e.message ?: "下载失败"
                setStatus(item.path, ItemState.Failed(message))
                _state.update { it.copy(notice = "${item.name}：$message") }
                return@launch
            }

            val result = try {
                repository.importBinaries(
                    listOf(IncomingPreset(item.path, item.name, bytes, item.path))
                )[item.path]
            } catch (e: CancellationException) {
                setStatus(item.path, ItemState.Idle)
                throw e
            } catch (e: Exception) {
                val message = e.message ?: "保存失败"
                setStatus(item.path, ItemState.Failed(message))
                _state.update { it.copy(notice = "${item.name}：$message") }
                return@launch
            }

            when (result) {
                is BinaryImportResult.Imported -> {
                    setStatus(item.path, ItemState.Imported)
                    _state.update { it.copy(notice = "已导入「${result.preset.name}」") }
                }
                is BinaryImportResult.Duplicate -> {
                    setStatus(item.path, ItemState.Duplicate)
                    _state.update { it.copy(notice = "「${item.name}」已在预设列表中") }
                }
                is BinaryImportResult.Failed -> {
                    setStatus(item.path, ItemState.Failed(result.message))
                    _state.update { it.copy(notice = result.message) }
                }
                null -> {
                    val message = "${item.name}：保存失败"
                    setStatus(item.path, ItemState.Failed(message))
                    _state.update { it.copy(notice = message) }
                }
            }
        }
    }

    fun importAll() {
        val current = _state.value
        if (importAllJob?.isActive == true || current.importingAll) return
        if (current.catalog.isEmpty()) {
            _state.update { it.copy(notice = "在线预设尚未加载") }
            return
        }
        if (current.statuses.values.any { it is ItemState.Importing }) {
            _state.update { it.copy(notice = "请等待当前导入完成") }
            return
        }

        val target = current.catalog.filter { preset ->
            val status = current.statuses[preset.path]
            status !is ItemState.Imported && status !is ItemState.Duplicate
        }
        if (target.isEmpty()) {
            _state.update { it.copy(notice = "全部预设都已导入") }
            return
        }

        _state.update {
            it.copy(
                importingAll = true,
                progressDone = 0,
                progressTotal = target.size,
                progressName = "",
                errors = emptyList(),
                statuses = it.statuses + target.associate { preset ->
                    preset.path to ItemState.Importing
                }
            )
        }
        importAllJob = viewModelScope.launch {
            runImportAll(target)
        }
    }

    fun cancelImportAll() {
        if (importAllJob?.isActive != true) return
        importAllJob?.cancel()
        _state.update { current ->
            current.copy(
                progressName = "正在取消…",
                notice = "正在取消导入"
            )
        }
    }

    fun clearNotice() {
        _state.update { if (it.notice == null) it else it.copy(notice = null) }
    }

    fun clearErrors() {
        _state.update { if (it.errors.isEmpty()) it else it.copy(errors = emptyList()) }
    }

    private suspend fun runImportAll(target: List<NikonPcPreset>) {
        val downloaded = Collections.synchronizedList(mutableListOf<DownloadedPreset>())
        val failures = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
        try {
            val semaphore = Semaphore(4)
            supervisorScope {
                target.map { item ->
                    async {
                        semaphore.withPermit {
                            ensureActive()
                            try {
                                val bytes = service.download(item)
                                downloaded += DownloadedPreset(item, bytes)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                val message = e.message ?: "下载失败"
                                failures += item.path to "${item.name}：$message"
                                setStatus(item.path, ItemState.Failed(message))
                            } finally {
                                _state.update { current ->
                                    current.copy(
                                        progressDone = (current.progressDone + 1)
                                            .coerceAtMost(current.progressTotal),
                                        progressName = item.name
                                    )
                                }
                            }
                        }
                    }
                }.awaitAll()
            }

            if (downloaded.isEmpty()) {
                val errors = failures.map { it.second }
                _state.update {
                    it.copy(
                        notice = importSummary(0, 0, errors.size),
                        errors = errors.take(12)
                    )
                }
                return
            }

            _state.update { it.copy(progressName = "正在保存到预设列表…") }
            val files = downloaded.map { downloadedPreset ->
                IncomingPreset(
                    key = downloadedPreset.item.path,
                    displayName = downloadedPreset.item.name,
                    bytes = downloadedPreset.bytes,
                    sourceName = downloadedPreset.item.path
                )
            }
            val results = repository.importBinaries(files)
            val errors = mutableListOf<String>()
            failures.forEach { (_, message) -> errors += message }

            var imported = 0
            var duplicates = 0
            files.forEach { file ->
                when (val result = results[file.key]) {
                    is BinaryImportResult.Imported -> {
                        imported++
                        setStatus(file.key, ItemState.Imported)
                    }
                    is BinaryImportResult.Duplicate -> {
                        duplicates++
                        setStatus(file.key, ItemState.Duplicate)
                    }
                    is BinaryImportResult.Failed -> {
                        errors += result.message
                        setStatus(file.key, ItemState.Failed(result.message))
                    }
                    null -> {
                        val message = "${file.displayName}：保存失败"
                        errors += message
                        setStatus(file.key, ItemState.Failed(message))
                    }
                }
            }

            _state.update {
                it.copy(
                    notice = importSummary(imported, duplicates, errors.size),
                    errors = errors.take(12)
                )
            }
        } catch (e: CancellationException) {
            resetImportingStatuses(target)
            _state.update { it.copy(notice = "已取消导入") }
            throw e
        } catch (e: Exception) {
            val message = e.message ?: "批量导入失败"
            target.forEach { setStatus(it.path, ItemState.Failed(message)) }
            _state.update {
                it.copy(
                    notice = message,
                    errors = listOf(message)
                )
            }
        } finally {
            _state.update { it.copy(importingAll = false, progressName = "") }
            importAllJob = null
        }
    }

    private fun resetImportingStatuses(target: List<NikonPcPreset>) {
        _state.update { current ->
            val statuses = current.statuses.toMutableMap()
            target.forEach { preset ->
                if (statuses[preset.path] is ItemState.Importing) {
                    statuses[preset.path] = ItemState.Idle
                }
            }
            current.copy(statuses = statuses)
        }
    }

    private fun setStatus(path: String, status: ItemState) {
        _state.update { current ->
            current.copy(statuses = current.statuses + (path to status))
        }
    }

    private fun importSummary(imported: Int, duplicates: Int, failed: Int): String = buildString {
        if (imported > 0) append("已导入 $imported 个预设")
        if (duplicates > 0) {
            if (isNotEmpty()) append("，")
            append("$duplicates 个已存在")
        }
        if (failed > 0) {
            if (isNotEmpty()) append("，")
            append("$failed 个失败")
        }
        if (isEmpty()) append("没有导入任何预设")
    }
}

class GalleryViewModel(
    private val photoRepository: PhotoRepository,
    private val selectionStore: SelectionStore
) : ViewModel() {

    data class UiState(
        val loading: Boolean = false,
        val permissionDenied: Boolean = false,
        val photos: List<PhotoItem> = emptyList(),
        val albums: List<Album> = emptyList(),
        val error: String? = null
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val _selectedIds = MutableStateFlow<Set<Long>>(emptySet())
    val selectedIds: StateFlow<Set<Long>> = _selectedIds.asStateFlow()

    /** Ids in the exact order the user picked them. The first one is the
     * preview source for every preset; a plain Set has no stable first item. */
    private val _selectionOrder = MutableStateFlow<List<Long>>(emptyList())
    val selectionOrder: StateFlow<List<Long>> = _selectionOrder.asStateFlow()

    /**
     * 系统图库（"没选照片点下一步→调起系统图库→选完返回"）返回的照片，
     * 它们不在 MediaStore 相册列表 [UiState.photos] 中，需单独保存，否则
     * [chosenPhotos] 按 id 查表会查不到、回到 app 后等于没选任何照片。
     */
    private val _externalPhotos = MutableStateFlow<List<PhotoItem>>(emptyList())
    val externalPhotos: StateFlow<List<PhotoItem>> = _externalPhotos.asStateFlow()

    private val _albumFilter = MutableStateFlow<String?>(null)
    val albumFilter: StateFlow<String?> = _albumFilter.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        if (!photoRepository.hasReadPermission()) {
            _state.update { it.copy(permissionDenied = true, loading = false) }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(loading = true, permissionDenied = false, error = null) }
            val photos = photoRepository.loadPhotos()
            _state.update {
                it.copy(
                    loading = false,
                    photos = photos,
                    albums = photoRepository.albums(photos),
                    error = if (photos.isEmpty()) "相册中没有找到照片" else null
                )
            }
        }
    }

    fun setAlbum(id: String?) {
        _albumFilter.value = id
    }

    fun toggle(id: Long) {
        val nowSelected = id !in _selectedIds.value
        _selectedIds.update { current ->
            if (nowSelected) current + id else current - id
        }
        _selectionOrder.update { order ->
            if (nowSelected) {
                if (id in order) order else order + id
            } else order - id
        }
    }

    fun selectAll(visible: List<PhotoItem>) {
        val ids = visible.map { it.id }
        _selectedIds.update { current -> current + ids }
        _selectionOrder.update { order -> order + ids.filterNot { it in order } }
    }

    /**
     * 采纳系统图库选完返回的照片作为当前批次：把它们置为已选（按返回顺序），
     * 并清掉之前在相册里的勾选，避免两批照片混在一起。随后 [chosenPhotos]
     * 会返回这一批，交给编辑器真正处理。
     */
    fun adoptExternalPhotos(photos: List<PhotoItem>) {
        _externalPhotos.value = photos
        _selectedIds.value = photos.map { it.id }.toSet()
        _selectionOrder.value = photos.map { it.id }
    }

    fun clearSelection() {
        _selectedIds.value = emptySet()
        _selectionOrder.value = emptyList()
        _externalPhotos.value = emptyList()
    }

    /** Selected photos in pick order, so [firstOrNull] is the preview photo. */
    fun chosenPhotos(): List<PhotoItem> {
        // 相册照片 + 系统图库导入的照片合并查表，覆盖两条选图路径。
        val byId = (_state.value.photos + _externalPhotos.value).associateBy { it.id }
        return _selectionOrder.value.mapNotNull { byId[it] }
    }
}

class EditorViewModel(
    @SuppressLint("StaticFieldLeak") private val context: Context,
    private val presetRepository: PresetRepository,
    private val selectionStore: SelectionStore,
        private val renderer: ImageRenderer,
        private val exportManager: ExportManager,
        private val exportCoordinator: ExportCoordinator =
            ExportCoordinator(exportManager, CoroutineScope(SupervisorJob() + Dispatchers.Default)),
        private val settings: AppSettings,
    private val agnesImageService: AgnesImageService,
    private val aiCacheDir: File,
    private val agnesTextService: AgnesTextService = AgnesTextService(),
    /**
     * 1.6.38: preview decoding AND every full-frame pixel pass run here
     * instead of inline on Main.immediate. Injectable so the off-main-thread
     * contract can be verified in tests.
     */
    private val renderDispatcher: CoroutineDispatcher = Dispatchers.Default
) : ViewModel() {

    /**
     * 交互预览的最长边（像素），按设备真实屏幕物理像素自适应。
     *
     * 1.6.52 之前固定为 1280：在高 DPI 手机上 fit-to-screen 会被放大显示，且
     * [ZoomableImage] 支持双指放大到 8x 查看细节，1280px 无论如何都极其模糊，
     * 用户无法按实际画质调参。现在让 fit 时接近 1:1 清晰，并预留约 1.5x 的
     * 缩放余量；同时受 [computePreviewMaxDimension] 的内存护栏约束，低内存机型
     * 自动回落，绝不硬扛到 OOM。1.6.50 把全帧多核并行提速约 4.5x，使这一更高
     * 分辨率下的交互渲染依然流畅。导出不受影响：ExportManager 仍走
     * BitmapLoader.decodeFull 全分辨率。
     *
     * 1.6.54 修复：这里**绝不能**用 `by lazy`。本类有多个 [init] 块声明在
     * renderCurrent() 之前，其中一个会用 viewModelScope.launch 在构造期直接
     * 调用 renderCurrent()，而 renderCurrent() 又 withContext(renderDispatcher)
     * 切到后台线程读取本属性。后台线程可能抢在构造函数执行到 `by lazy` 的
     * delegate 字段赋值之前读取它，触发「Attempt to invoke interface method
     * kotlin.Lazy.getValue() on a null object reference」——表现为选照片后
     * 偶发黑屏 + 报错。改为构造期立即计算（只依赖构造参数 [context] 与
     * companion 常量），并前置到所有 [init] 块之前，构造一完成即对所有线程
     * 可见，彻底消除竞态。
     */
    internal val previewMaxDimension: Int = computePreviewMaxDimension()

    /** 快速预览尾随节流窗口（毫秒）；纯 JVM 单测可置 0 关闭虚拟时钟等待。 */
    internal var fastPreviewThrottleMs: Long = 35L

    sealed interface AiEditState {
        data object Idle : AiEditState
        /** No API key saved; the UI offers a shortcut into Settings. */
        data object NeedApiKey : AiEditState
        data class Running(val prompt: String) : AiEditState
        data class Failed(val message: String) : AiEditState
        data class Done(val message: String) : AiEditState
    }

    /** State of the "生成提示词" action driven by the Agnes text model. */
    sealed interface PromptGenState {
        data object Idle : PromptGenState
        data object Running : PromptGenState
        /** [source] tells the UI whether this came from Agnes or local analysis. */
        data class Done(val prompt: String, val source: PromptSource) : PromptGenState
        data class Failed(val message: String) : PromptGenState
    }

    enum class PromptSource { AGNES, LOCAL }

    sealed interface ExportState {
        data object Idle : ExportState
        data class Running(
            val done: Int,
            val total: Int,
            val currentName: String,
            /** 单张内阶段："" / "解码" / "渲染" / "写入相册"，让用户看到进度在动。 */
            val stage: String = ""
        ) : ExportState
        data class Done(
            val saved: Int,
            val failures: List<String>,
            val firstUri: Uri? = null,
            val album: String = "FujiKon"
        ) : ExportState
        data class Failed(val message: String) : ExportState
    }

    /**
     * The look captured by "复制效果" — a photo-independent snapshot of every
     * editable effect. AI retouch results are deliberately excluded: they are
     * finished images bound to one source photo, not reusable settings.
     *
     * Only ONE copy exists at a time; copying again overwrites the previous
     * snapshot, so paste always uses the most recent copy ("以最新一次复制为准").
     * The clipboard survives switching photos, which is exactly how it is
     * used: copy on photo A, switch, paste onto photo B.
     */
    data class CopiedEffect(
        val presetId: String?,
        val toneCurveOverride: ToneCurve? = null,
        val channelCurvesOverride: ChannelToneCurves? = null,
        val adjustments: EditAdjustments = EditAdjustments.Neutral
    )

    data class UiState(
        val photos: List<PhotoItem> = emptyList(),
        val presets: List<Preset> = emptyList(),
        val index: Int = 0,
        val presetId: String? = null,
        val original: Bitmap? = null,
        val rendered: Bitmap? = null,
        /** Full adjusted preview, kept uncropped for the interactive crop editor. */
        val cropBase: Bitmap? = null,
        val loading: Boolean = true,
        val error: String? = null,
        val export: ExportState = ExportState.Idle,
        val seenCompareHint: Boolean = false,
        /**
         * Whether the one-shot "底部工具可右滑" hint was dismissed (1.6.31).
         * Read from [AppSettings] at startup so it persists across sessions;
         * the UI shows the floating hint only while this is false.
         */
        val seenSwipeHint: Boolean = false,
        /** Non-null while the user has an unsaved master curve edit for the session. */
        val toneCurveOverride: ToneCurve? = null,
        /** Non-null while the user has unsaved per-channel curve edits. */
        val channelCurvesOverride: ChannelToneCurves? = null,
        /** Adjustments of the photo currently being previewed (per-photo grade). */
        val adjustments: EditAdjustments = EditAdjustments.Neutral,
        /** Undo/redo stack of the photo currently being previewed. */
        val historyEntries: List<EditHistory.Entry> = emptyList(),
        val historyIndex: Int = -1,
        /** State of the one-tap Agnes AI retouch request. */
        val aiState: AiEditState = AiEditState.Idle,
        /** Final AI images, keyed by photo id; these bypass local rendering. */
        val aiResultUris: Map<Long, Uri> = emptyMap(),
        /** Last prompt, pre-filled into the AI dialog. */
        val aiPrompt: String = "",
        /** State of the Agnes text-model prompt generation. */
        val promptGen: PromptGenState = PromptGenState.Idle,
        /** Whether a key is configured, shown as a hint in the prompt editor. */
        val hasApiKey: Boolean = false,
        /** Latest "复制效果" snapshot; null until the user copies a look. */
        val copiedEffect: CopiedEffect? = null
    ) {
        val currentPhoto: PhotoItem? get() = photos.getOrNull(index)
        val selectedPreset: Preset? get() = when (presetId) {
            Preset.NONE_ID -> Preset.none()
            else -> presets.firstOrNull { it.id == presetId }
        }
        val currentPreset: Preset? get() = selectedPreset?.let { base ->
            base.copy(
                toneCurve = toneCurveOverride ?: base.toneCurve,
                channelCurves = channelCurvesOverride ?: base.channelCurves,
                adjustments = adjustments
            )
        }
        val effectiveToneCurve: ToneCurve
            get() = toneCurveOverride ?: selectedPreset?.toneCurve ?: ToneCurve.linear()
        val effectiveChannelCurves: ChannelToneCurves
            get() = channelCurvesOverride ?: selectedPreset?.channelCurves ?: ChannelToneCurves.Neutral
        val hasToneCurve: Boolean
            get() = !effectiveToneCurve.isLinear() || !effectiveChannelCurves.isNeutral
        val hasAdjustments: Boolean get() = !adjustments.isNeutral()
        val hasCrop: Boolean get() = !adjustments.crop.isFull()
        val hasLensBlur: Boolean get() = !adjustments.lensBlur.isOff()
        val canUndo: Boolean get() = historyIndex > 0
        val canRedo: Boolean get() = historyIndex in 0 until historyEntries.lastIndex
        val currentHistoryLabel: String? get() = historyEntries.getOrNull(historyIndex)?.label
        val hasAiResult: Boolean
            get() = currentPhoto?.let { aiResultUris.containsKey(it.id) } ?: false
        /** "粘贴效果" is only available after at least one successful copy. */
        val hasCopiedEffect: Boolean get() = copiedEffect != null
    }

    private val _state = MutableStateFlow(
        UiState(
            seenCompareHint = settings.hasSeenCompareHint,
            seenSwipeHint = settings.hasSeenSwipeHint,
            aiPrompt = settings.agnesPrompt
        )
    )
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val originalCache = object : LruCache<Long, Bitmap>(3) {
        override fun sizeOf(key: Long, value: Bitmap): Int = 1
        override fun entryRemoved(evicted: Boolean, key: Long, oldValue: Bitmap, newValue: Bitmap?) {
            // Keep evicted bitmaps for the GC; recycling here could race with drawing.
        }
    }

    private var renderJob: Job? = null
    private var aiJob: Job? = null

    /**
     * 1.6.96 交互分级预览：拖动调节滑块时的低分辨率原图缓存（最长边 1024）。
     * 与 2048 的 [originalCache] 分离，避免为每次拖动重新解码 20M JPEG：
     * 首次拖动解码一张 1024 小图常驻，后续拖动都在这张小图上跑渲染，
     * 松手后再由 [renderCurrent] 渲染 2048 高清成片覆盖。最终画质不变。
     */
    private val fastOriginalCache = object : LruCache<Long, Bitmap>(4) {
        override fun sizeOf(key: Long, value: Bitmap): Int = 1
        override fun entryRemoved(evicted: Boolean, key: Long, oldValue: Bitmap, newValue: Bitmap?) {}
    }

    /**
     * 1.6.110：拖动期间已渲染好的低分辨率帧按编辑状态暂存。松手触发
     * [renderCurrent] 时立即显示这一帧（零等待），高清成片随后在后台补齐，
     * 彻底消除「松手后还要再等一次全帧渲染」的卡顿感。
     */
    private val fastFrameCache = object : LruCache<FrameKey, Bitmap>(8) {
        override fun sizeOf(key: FrameKey, value: Bitmap): Int = 1
        override fun entryRemoved(
            evicted: Boolean, key: FrameKey, oldValue: Bitmap, newValue: Bitmap?
        ) {}
    }
    internal val fastPreviewMaxDimension: Int
        get() = (previewMaxDimension / 2).coerceIn(720, 1024)

    /**
     * 一帧渲染结果的完整身份：影响 `renderCurrent()` 输出的全部输入。
     *
     * 只要这组字段相同，渲染出的位图就逐像素相同，因此可以安全地复用缓存帧，
     * 免去对大图重跑十几个全帧 pass。presetId 单独列出是因为预设内容会在
     * 覆盖安装后原地升级（contentHash 变化），必须让旧帧失效。
     */
    private data class FrameKey(
        val photoId: Long,
        val presetId: String?,
        val presetHash: String,
        val toneCurve: ToneCurve?,
        val channelCurves: ChannelToneCurves?,
        val adjustments: EditAdjustments,
        val aiUri: String?
    )

    /** 一次渲染的可复用产物：原图 + 裁剪后成片 + 未裁剪全帧。 */
    private data class RenderedFrame(
        val original: Bitmap,
        val shown: Bitmap,
        val fullFrame: Bitmap
    )

    /**
     * 预览帧 LRU：撤销/重做/切换照片/重复调节时，若编辑状态对应的帧已渲染过就直接
     * 取位图，跳过整条渲染管线 —— 这是「历史步骤读缓存而非重渲染」的核心。
     *
     * 容量按字节而非固定帧数自适应设备：约为可用堆的 1/8（下限 32MB），clipse 大图
     * 每帧 shown+fullFrame 约 17~35MB，因此低端机也能缓存数帧、高端机缓存更多。
     * original 与 [originalCache] 共享引用，计入这里会重复计算，故 sizeOf 只算
     * shown/fullFrame（两者在无裁剪时是同一对象，也去重）。
     *
     * 淘汰时不 recycle：位图可能仍被 `_state` 或 Compose 引用，交给 GC 统一回收。
     */
    private val frameCacheMaxBytes = (Runtime.getRuntime().maxMemory() / 8)
        .coerceAtLeast(32L * 1024 * 1024).toInt()
    private val frameCache = object : LruCache<FrameKey, RenderedFrame>(frameCacheMaxBytes) {
        override fun sizeOf(key: FrameKey, value: RenderedFrame): Int {
            val shownBytes = value.shown.byteCount
            val fullBytes = if (value.fullFrame !== value.shown) value.fullFrame.byteCount else 0
            return (shownBytes + fullBytes).coerceAtLeast(1)
        }

        override fun entryRemoved(
            evicted: Boolean, key: FrameKey, oldValue: RenderedFrame, newValue: RenderedFrame?
        ) {
            // No recycle: a frame may still be displayed / referenced by state.
        }
    }

    /**
     * 把进程级导出协调器的状态镜像到本 ViewModel 的 UI 状态，使编辑器页面
     * 重建（旋转 / 被系统回收）后仍能恢复真实进度与结果弹窗，而不是从 Idle 重启。
     * 导出任务本身不随本 ViewModel 销毁而取消。
     */
    init {
        viewModelScope.launch {
            exportCoordinator.status.collect { st ->
                _state.update { ui ->
                    ui.copy(
                        export = when (st) {
                            ExportCoordinator.Status.Idle -> EditorViewModel.ExportState.Idle
                            is ExportCoordinator.Status.Running ->
                                EditorViewModel.ExportState.Running(st.done, st.total, st.currentName, st.stage)
                            is ExportCoordinator.Status.Done ->
                                EditorViewModel.ExportState.Done(st.saved, st.failures, st.firstUri, st.album)
                            is ExportCoordinator.Status.Failed ->
                                EditorViewModel.ExportState.Failed(st.message)
                        }
                    )
                }
            }
        }
    }
    private var renderGeneration = 0

    /**
     * One photo's private edit session.
     *
     * "下一步" is the ONLY batch operation: the preset chosen in the gallery is
     * copied once onto every selected photo as a shared baseline. From then on
     * each photo owns its own grade AND its own undo/redo stack, so editing,
     * undoing or changing the preset on one photo never touches another.
     */
    private data class PhotoEditSession(
        var presetId: String?,
        var toneCurveOverride: ToneCurve? = null,
        var channelCurvesOverride: ChannelToneCurves? = null,
        var adjustments: EditAdjustments = EditAdjustments.Neutral,
        val history: EditHistory = EditHistory()
    )

    /** Keyed by PhotoItem.id; [show] swaps the whole grade + history pair. */
    private val photoSessions = LinkedHashMap<Long, PhotoEditSession>()

    init {
        viewModelScope.launch {
            presetRepository.load()
            val loaded = presetRepository.presets.value
            val requestedId = selectionStore.presetId.value
            val selectedId = when {
                requestedId == Preset.NONE_ID -> Preset.NONE_ID
                requestedId != null && loaded.any { it.id == requestedId } -> requestedId
                // 用户没有选择预设时默认「无（保留原图）」，绝不擅自套上
                // 列表里的第一个滤镜。
                else -> Preset.NONE_ID
            }
            val selected = if (selectedId == Preset.NONE_ID) {
                Preset.none()
            } else {
                loaded.firstOrNull { it.id == selectedId }
            }
            val photos = selectionStore.photos.value
            // 选择预设时设定的强度跨页面传到此处，作为所有选中照片共享的
            // baseline：「一次选强度、批量套用全部生效」。「无（保留原图）」
            // 不涉及滤镜强度，保持默认满档不变。
            val chosenStrength = selectionStore.presetStrength.value.coerceIn(0f, 100f)
            val baseline = (selected?.adjustments ?: EditAdjustments.Neutral).let {
                if (selectedId == Preset.NONE_ID) it else it.copy(presetStrength = chosenStrength)
            }

            // Batch apply happens exactly here: every selected photo receives
            // its OWN copy of the chosen preset as step 0 of its OWN history.
            photoSessions.clear()
            photos.forEach { photo ->
                val session = PhotoEditSession(
                    presetId = selectedId,
                    adjustments = baseline
                )
                session.history.reset(
                    EditSnapshot(
                        photoId = photo.id,
                        presetId = selectedId,
                        toneCurve = null,
                        adjustments = baseline
                    ),
                    "打开照片"
                )
                photoSessions[photo.id] = session
            }

            _state.update {
                it.copy(
                    photos = photos,
                    presets = loaded,
                    presetId = selectedId,
                    adjustments = baseline
                )
            }
            if (photos.isEmpty()) {
                _state.update { it.copy(loading = false, error = "没有待处理的照片") }
            } else {
                selectionStore.setCurrentPhoto(_state.value.currentPhoto)
                syncHistoryState()
                renderCurrent()
            }
        }
        viewModelScope.launch {
            presetRepository.presets.collect { list ->
                // A preset deleted from the repository would otherwise leave a
                // stale id in a session and break that photo's export. Falling
                // back to 「无」 keeps the original instead of silently grading
                // the photo with an unrelated filter.
                val fallbackId = Preset.NONE_ID
                val fallbackAdjustments = Preset.none().adjustments
                photoSessions.values.forEach { session ->
                    val valid = session.presetId == Preset.NONE_ID ||
                        list.any { it.id == session.presetId }
                    if (!valid) {
                        session.presetId = fallbackId
                        session.toneCurveOverride = null
                        session.channelCurvesOverride = null
                        session.adjustments = fallbackAdjustments
                    }
                }
                val currentValid = _state.value.presetId == Preset.NONE_ID ||
                    list.any { it.id == _state.value.presetId }
                _state.update { current ->
                    if (currentValid) {
                        // Do not clobber an in-flight grade change (e.g. saving
                        // a look creates a new preset and re-emits this flow).
                        current.copy(presets = list)
                    } else {
                        val session = photoSessions[current.currentPhoto?.id]
                        current.copy(
                            presets = list,
                            presetId = session?.presetId ?: fallbackId,
                            toneCurveOverride = session?.toneCurveOverride,
                            channelCurvesOverride = session?.channelCurvesOverride,
                            adjustments = session?.adjustments ?: fallbackAdjustments
                        )
                    }
                }
            }
        }
    }

    fun markCompareHintSeen() {
        settings.hasSeenCompareHint = true
        _state.update { it.copy(seenCompareHint = true) }
    }

    /**
     * Dismisses the one-shot "底部工具可右滑" hint for good (1.6.31). The flag
     * is persisted in [AppSettings], so the floating hint never comes back —
     * not on a later photo, not after re-entering the editor, not after a
     * process restart. Called only when the user taps 「知道了」.
     */
    fun markSwipeHintSeen() {
        settings.hasSeenSwipeHint = true
        _state.update { it.copy(seenSwipeHint = true) }
    }

    // ------------------------------------------------------------- AI retouch

    /**
     * Checks whether AI retouching can start. With no saved key the state
     * becomes [AiEditState.NeedApiKey] so the UI can show a dialog that jumps
     * straight into Settings; no network request is made in that case.
     */
    fun requestAiEdit(): Boolean {
        // The AI dialog is a prompt editor and must stay reachable even with
        // no key: "生成提示词" can fall back to on-device analysis. The key is
        // only really required when the user taps 开始修图, where runAiEdit()
        // raises NeedApiKey and offers the Settings shortcut.
        _state.update {
            it.copy(aiState = AiEditState.Idle, hasApiKey = settings.hasAgnesApiKey)
        }
        return true
    }

    fun dismissAiState() {
        _state.update { it.copy(aiState = AiEditState.Idle) }
    }

    /** Runs a one-tap AI retouch with a user-supplied prompt on the current preview. */
    fun runAiEdit(prompt: String) {
        val trimmed = prompt.trim()
        if (trimmed.isEmpty()) {
            _state.update { it.copy(aiState = AiEditState.Failed("请输入修图提示词")) }
            return
        }
        val key = settings.agnesApiKey.trim()
        if (key.isEmpty()) {
            _state.update { it.copy(aiState = AiEditState.NeedApiKey) }
            return
        }
        val snapshot = _state.value
        val photo = snapshot.currentPhoto ?: return
        val preview = snapshot.rendered
        if (preview == null || preview.isRecycled) {
            _state.update { it.copy(aiState = AiEditState.Failed("当前没有可修图的预览图")) }
            return
        }
        aiJob?.cancel()
        aiJob = viewModelScope.launch {
            _state.update { it.copy(aiState = AiEditState.Running(trimmed)) }
            try {
                val bytes = withContext(Dispatchers.IO) {
                    val out = ByteArrayOutputStream()
                    check(preview.compress(Bitmap.CompressFormat.JPEG, 92, out)) { "图片编码失败" }
                    out.toByteArray()
                }
                val result = agnesImageService.editImage(
                    apiKey = key,
                    prompt = trimmed,
                    imageBytes = bytes,
                    mimeType = "image/jpeg",
                    size = "1K",
                    ratio = closestRatio(preview.width, preview.height)
                )
                val uri = withContext(Dispatchers.IO) {
                    // Validate the payload without allocating a Bitmap, then
                    // keep the original bytes: recompressing would lose the
                    // model's output quality and cost a full-size copy.
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(result.bytes, 0, result.bytes.size, bounds)
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                        throw AgnesException("Agnes 返回的不是有效图片")
                    }
                    if (!aiCacheDir.exists()) aiCacheDir.mkdirs()
                    val isPng = result.bytes.size >= 4 &&
                        result.bytes[0] == 0x89.toByte() &&
                        result.bytes[1] == 'P'.code.toByte() &&
                        result.bytes[2] == 'N'.code.toByte() &&
                        result.bytes[3] == 'G'.code.toByte()
                    val file = File(
                        aiCacheDir,
                        "ai_${photo.id}_${System.currentTimeMillis()}.${if (isPng) "png" else "jpg"}"
                    )
                    FileOutputStream(file).use { it.write(result.bytes) }
                    Uri.fromFile(file)
                }
                settings.agnesPrompt = trimmed
                _state.update { current ->
                    current.copy(
                        aiResultUris = current.aiResultUris + (photo.id to uri),
                        aiPrompt = trimmed,
                        aiState = AiEditState.Done("AI 修图完成，导出将直接使用这张成品图")
                    )
                }
                recordHistory("应用 AI 修图结果")
                renderCurrent()
            } catch (e: CancellationException) {
                throw e
            } catch (e: AgnesException) {
                _state.update {
                    it.copy(aiState = AiEditState.Failed(e.message ?: "AI 修图失败"))
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(aiState = AiEditState.Failed(e.message ?: "AI 修图失败"))
                }
            }
        }
    }

    fun cancelAiEdit() {
        aiJob?.cancel()
        aiJob = null
        _state.update { it.copy(aiState = AiEditState.Idle) }
    }

    /**
     * Hides the AI result for the current photo and returns to local rendering.
     * The cached bytes are kept (not deleted) so that **redo** through the
     * history stack can bring the AI layer back; the cache directory is cleaned
     * up with the rest of the app cache.
     */
    fun clearAiResult() {
        val id = _state.value.currentPhoto?.id ?: return
        if (_state.value.aiResultUris[id] == null) return
        _state.update {
            it.copy(aiResultUris = it.aiResultUris - id, aiState = AiEditState.Idle)
        }
        recordHistory("隐藏 AI 修图结果")
        renderCurrent()
    }

    private fun closestRatio(width: Int, height: Int): String {
        val value = width.toFloat() / height.coerceAtLeast(1)
        return SUPPORTED_RATIOS.minByOrNull { abs(it.second - value) }?.first ?: "1:1"
    }

    // --------------------------------------------------- prompt generation

    private var promptJob: Job? = null

    /**
     * Asks Agnes 3.0 Flash to look at the current preview and write an editing
     * prompt. The result flows through [UiState.promptGen] so the dialog can
     * fill its text field and the user can keep editing before submitting.
     *
     * 3.0 Flash is generally available. If the gateway still reports the model
     * unavailable or the request fails transiently, we fall back to on-device
     * photo analysis (same measured statistics as 一键优化) instead of leaving
     * the button dead, and the source is surfaced so the user is never misled.
     */
    fun generateEditPrompt() {
        val preview = _state.value.rendered
        if (preview == null || preview.isRecycled) {
            _state.update { it.copy(promptGen = PromptGenState.Failed("当前没有可分析的预览图")) }
            return
        }
        val key = settings.agnesApiKey.trim()
        promptJob?.cancel()
        promptJob = viewModelScope.launch {
            _state.update { it.copy(promptGen = PromptGenState.Running) }
            // No key: still produce a usable prompt from on-device analysis so
            // the button never leaves the user with an empty, dead input.
            if (key.isEmpty()) {
                emitLocalPrompt(preview, "尚未配置 Agnes 密钥")
                return@launch
            }
            try {
                val bytes = withContext(Dispatchers.IO) { encodeForAnalysis(preview) }
                val prompt = agnesTextService.generateEditPrompt(
                    apiKey = key,
                    imageBytes = bytes,
                    mimeType = "image/jpeg",
                    imageUrlOverride = settings.agnesImagePublicUrl.takeIf { it.isNotBlank() }
                )
                _state.update {
                    it.copy(promptGen = PromptGenState.Done(prompt, PromptSource.AGNES))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AgnesException) {
                if (!modelUnavailable(e)) {
                    _state.update {
                        it.copy(promptGen = PromptGenState.Failed(e.message ?: "生成提示词失败"))
                    }
                } else {
                    emitLocalPrompt(preview, e.message)
                }
            } catch (e: Exception) {
                emitLocalPrompt(preview, e.message)
            }
        }
    }

    /**
     * Fallback used when the cloud model is not reachable / not enabled for this account.
     * The prompt is derived from the very same measured pixel statistics that
     * drive 一键优化, so it is specific to this photo rather than generic.
     */
    private suspend fun emitLocalPrompt(preview: Bitmap, reason: String?) {
        val local = withContext(Dispatchers.Default) {
            AutoEnhance.analyse(preview)?.let { AutoEnhance.describeForPrompt(it) }
        }
        _state.update {
            if (local == null) {
                it.copy(promptGen = PromptGenState.Failed(reason ?: "生成提示词失败"))
            } else {
                it.copy(promptGen = PromptGenState.Done(local, PromptSource.LOCAL))
            }
        }
    }

    /** Clears a delivered result/error so the dialog can accept another run. */
    fun consumePromptGen() {
        _state.update {
            if (it.promptGen is PromptGenState.Idle) it
            else it.copy(promptGen = PromptGenState.Idle)
        }
    }

    fun cancelPromptGen() {
        promptJob?.cancel()
        promptJob = null
        consumePromptGen()
    }

    /** Auth / quota errors must surface, not be masked by a local fallback. */
    private fun modelUnavailable(e: AgnesException): Boolean {
        val code = e.httpCode
        if (code == null || code == 404 || code >= 500) return true
        if (code == 400) {
            val text = ((e.serverMessage ?: "") + " " + (e.message ?: "")).lowercase()
            return "model" in text || "模型" in text || "not found" in text
        }
        return false
    }

    /** Downscale to <= 768 px and JPEG-encode to keep the vision request small. */
    private fun encodeForAnalysis(bitmap: Bitmap): ByteArray {
        val longest = maxOf(bitmap.width, bitmap.height).coerceAtLeast(1)
        val scaled = if (longest > 768) {
            val scale = 768f / longest
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1),
                true
            )
        } else {
            bitmap
        }
        try {
            val out = ByteArrayOutputStream()
            check(scaled.compress(Bitmap.CompressFormat.JPEG, 82, out)) { "图片编码失败" }
            return out.toByteArray()
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    // ------------------------------------------------------------- history

    /** Private session of the photo currently shown in the preview. */
    private fun currentSession(): PhotoEditSession? =
        _state.value.currentPhoto?.id?.let { photoSessions[it] }

    /** Copies the visible grade back into the current photo's session. */
    private fun persistCurrentSession() {
        val session = currentSession() ?: return
        val visible = _state.value
        session.presetId = visible.presetId
        session.toneCurveOverride = visible.toneCurveOverride
        session.channelCurvesOverride = visible.channelCurvesOverride
        session.adjustments = visible.adjustments
    }

    private fun currentSnapshot(): EditSnapshot? {
        val snapshot = _state.value
        val photo = snapshot.currentPhoto ?: return null
        return EditSnapshot(
            photoId = photo.id,
            presetId = snapshot.presetId,
            toneCurve = snapshot.toneCurveOverride,
            adjustments = snapshot.adjustments,
            channelCurves = snapshot.channelCurvesOverride,
            // The AI result is part of the edit state, so undo / redo restore
            // it together with the local grade instead of replacing the editor.
            aiResultUri = snapshot.aiResultUris[photo.id]?.toString()
        )
    }

    /**
     * 计算当前状态对应的渲染帧身份。字段与 [renderCurrent] 读取的输入严格一致：
     * 任何会让成片变化的状态都必须进入 key，否则撤销后会显示错误的旧帧。
     */
    private fun currentFrameKey(state: EditorViewModel.UiState = _state.value): FrameKey? {
        val photo = state.currentPhoto ?: return null
        val preset = state.currentPreset ?: return null
        return FrameKey(
            photoId = photo.id,
            presetId = state.presetId,
            presetHash = preset.contentHash,
            toneCurve = state.toneCurveOverride,
            channelCurves = state.channelCurvesOverride,
            adjustments = state.adjustments,
            aiUri = state.aiResultUris[photo.id]?.toString()
        )
    }

    /** Records one step in the CURRENT photo's own history. */
    private fun recordHistory(label: String, coalesceKey: String? = null) {
        val session = currentSession() ?: return
        val snapshot = currentSnapshot() ?: return
        persistCurrentSession()
        session.history.record(label, snapshot, coalesceKey)
        syncHistoryState()
    }

    /** Mirrors the current photo's history into the UI state. */
    private fun syncHistoryState() {
        val history = currentSession()?.history
        _state.update {
            it.copy(
                historyEntries = history?.entries?.toList() ?: emptyList(),
                historyIndex = history?.index ?: -1
            )
        }
    }

    /**
     * Restores one step of the CURRENT photo's history.
     *
     * History is PER PHOTO: neither `index` (which photo is previewed) nor any
     * other photo's grade is touched. [show] is the only place that swaps in a
     * different photo's grade + history pair. Undoing on a non-first photo can
     * therefore never teleport back to photo #1 (1.6.27) and can never change
     * what another photo will export (1.6.28).
     */
    private fun jumpHistory(target: Int): Boolean {
        val session = currentSession() ?: return false
        val entry = session.history.entries.getOrNull(target) ?: return false
        val snapshot = entry.snapshot
        val photoId = _state.value.currentPhoto?.id ?: return false

        val presetStillExists = snapshot.presetId == Preset.NONE_ID ||
            _state.value.presets.any { it.id == snapshot.presetId }
        // Re-attach the AI layer that belonged to this step, but only when its
        // cached file still exists (a purged cache degrades cleanly).
        val restoredAi = snapshot.aiResultUri
            ?.takeIf { snapshot.aiResultVisible && snapshot.aiResultOpacity > 0.001f }
            ?.let { Uri.parse(it) }
            ?.takeIf { it.path?.let { path -> File(path).exists() } == true }
        _state.update { current ->
            current.copy(
                // `index` intentionally left untouched: undo / redo / jumpTo
                // operate on the photo the user is editing right now.
                presetId = if (presetStillExists) snapshot.presetId else current.presetId,
                toneCurveOverride = snapshot.toneCurve,
                channelCurvesOverride = snapshot.channelCurves,
                adjustments = snapshot.adjustments,
                aiResultUris = if (restoredAi != null) {
                    current.aiResultUris + (photoId to restoredAi)
                } else {
                    current.aiResultUris - photoId
                }
            )
        }
        session.history.jumpTo(target)
        persistCurrentSession()
        selectionStore.setPreset(
            _state.value.presetId,
            _state.value.adjustments.presetStrength
        )
        syncHistoryState()
        renderCurrent()
        return true
    }

    fun undo() {
        val history = currentSession()?.history ?: return
        if (history.canUndo) jumpHistory(history.index - 1)
    }

    fun redo() {
        val history = currentSession()?.history ?: return
        if (history.canRedo) jumpHistory(history.index + 1)
    }

    fun jumpToHistory(index: Int) {
        val history = currentSession()?.history ?: return
        if (index == history.index) return
        jumpHistory(index)
    }

    /**
     * Copies the CURRENT photo's complete editable look into the single-slot
     * clipboard. Copying again overwrites the previous snapshot, so a later
     * paste always uses the most recent copy.
     *
     * AI retouch results are not copied: they are finished, photo-specific
     * images rather than reusable settings.
     */
    fun copyEffect() {
        val snapshot = _state.value
        if (snapshot.currentPhoto == null) return
        _state.update {
            it.copy(
                copiedEffect = CopiedEffect(
                    presetId = snapshot.presetId,
                    toneCurveOverride = snapshot.toneCurveOverride,
                    channelCurvesOverride = snapshot.channelCurvesOverride,
                    adjustments = snapshot.adjustments
                )
            )
        }
    }

    /**
     * Applies the copied look to the photo currently being previewed.
     *
     * Per 1.6.28 semantics this is an INDIVIDUAL edit: only the current
     * photo's grade and history change. Other photos, the previewed index and
     * the clipboard itself are untouched. The step is undoable, and the
     * clipboard survives switching photos so a look can be carried across the
     * whole selection one photo at a time.
     *
     * @return true when a look was actually applied, false when there is
     * nothing to paste or the current photo already has exactly that look.
     */
    fun pasteEffect(): Boolean {
        val effect = _state.value.copiedEffect ?: return false
        val snapshot = _state.value
        if (snapshot.currentPhoto == null) return false

        // A preset may have been deleted after the copy. Falling back to the
        // current photo's preset keeps currentPreset non-null so preview and
        // export never break; the copied curves / adjustments still apply.
        val targetPresetId = when {
            effect.presetId == Preset.NONE_ID -> Preset.NONE_ID
            effect.presetId != null && snapshot.presets.any { it.id == effect.presetId } -> effect.presetId
            else -> snapshot.presetId
        }
        val targetAdjustments = effect.adjustments.normalized()
        if (snapshot.presetId == targetPresetId &&
            snapshot.toneCurveOverride == effect.toneCurveOverride &&
            snapshot.channelCurvesOverride == effect.channelCurvesOverride &&
            snapshot.adjustments == targetAdjustments
        ) return false

        _state.update {
            it.copy(
                presetId = targetPresetId,
                toneCurveOverride = effect.toneCurveOverride,
                channelCurvesOverride = effect.channelCurvesOverride,
                adjustments = targetAdjustments
            )
        }
        selectionStore.setPreset(
            targetPresetId,
            _state.value.adjustments.presetStrength
        )
        recordHistory("粘贴效果")
        renderCurrent()
        return true
    }

    /**
     * [strength] 为「选择预设」面板设定的套用强度（0..100）；null 表示沿用
     * 预设自带强度，保持既有调用方行为不变。仅对非「无」预设生效。
     */
    fun selectPreset(id: String, strength: Float? = null) {
        if (_state.value.presetId == id && strength == null) return
        val preset = if (id == Preset.NONE_ID) {
            Preset.none()
        } else {
            _state.value.presets.firstOrNull { it.id == id }
        }
        _state.update { current ->
            // 1.6.72：切换预设只替换「滤镜/色调」类参数，几何构图（裁剪）是
            // 正交的用户编辑，必须保留。旧实现用 preset.adjustments 整体覆盖，
            // 把 crop 重置成 EditCrop.Full，导致「裁剪后换预设裁剪丢失」。
            // 预设自身若碰巧带 crop 也忽略——裁剪永远属于当前照片的编辑状态。
            var incoming = preset?.adjustments ?: EditAdjustments.Neutral
            if (strength != null && id != Preset.NONE_ID) {
                incoming = incoming.copy(presetStrength = strength.coerceIn(0f, 100f))
            }
            current.copy(
                presetId = id,
                toneCurveOverride = null,
                channelCurvesOverride = null,
                adjustments = incoming.copy(crop = current.adjustments.crop)
            )
        }
        selectionStore.setPreset(id, strength ?: preset?.adjustments?.presetStrength ?: 100f)
        recordHistory("套用预设：${preset?.name ?: "未知预设"}")
        renderCurrent()
    }

    fun setToneCurve(curve: ToneCurve) {
        val normalized = ToneCurve(curve.normalizedPoints)
        if (_state.value.toneCurveOverride == normalized) return
        _state.update { it.copy(toneCurveOverride = normalized) }
        recordHistory("曲线调整", coalesceKey = "tone-curve")
        renderCurrent()
    }

    /**
     * Updates one colour channel of the tone curve set. The other channels are
     * taken from the currently effective set, so switching channels never
     * discards work done on a different channel.
     */
    fun setChannelCurves(channel: ToneCurveChannel, curve: ToneCurve) {
        if (channel.isMaster) {
            setToneCurve(curve)
            return
        }
        val normalized = ToneCurve(curve.normalizedPoints)
        val next = _state.value.effectiveChannelCurves
            .withCurve(channel, normalized)
            .normalized()
        if (_state.value.channelCurvesOverride == next) return
        _state.update { it.copy(channelCurvesOverride = next) }
        recordHistory("曲线调整 · ${channel.label} 通道", coalesceKey = "channel-curve:${channel.key}")
        renderCurrent()
    }

    fun setAdjustments(adjustments: EditAdjustments, changedField: String? = null) {
        val normalized = adjustments.normalized()
        if (_state.value.adjustments == normalized) return
        _state.update { it.copy(adjustments = normalized) }
        val label = if (changedField.isNullOrBlank()) "调节" else "调节 · $changedField"
        val key = if (changedField.isNullOrBlank()) "adjust" else "adjust:$changedField"
        recordHistory(label, coalesceKey = key)
        renderCurrent()
    }

    /**
     * 1.6.96 交互分级预览：调节滑块拖动过程中即时给出的低分辨率预览。
     * 只更新画面（[UiState.rendered]），不改正式编辑状态、不记历史、不写帧缓存、
     * 不污染高清成片；松手时的 [setAdjustments] 会用同样的参数渲染 2048 高清覆盖。
     * 渲染在 1024 小图上跑，配合 [fastOriginalCache] 免去重复解码 20M JPEG，
     * 因此拖动跟手、不再每次都等大图解码 + 全尺寸渲染。
     */
    fun setAdjustmentsFast(adjustments: EditAdjustments) {
        val snapshot = _state.value
        val photo = snapshot.currentPhoto ?: return
        val preset = snapshot.currentPreset ?: return
        val normalized = adjustments.normalized()
        // 尾随节流：一次 pointer 事件序列会发射几十次，旧任务在 delay 期即被
        // 取消、完全不进入像素计算；每个 35ms 窗口只渲染最新一组参数，避免
        // 多个全帧渲染在后台堆积争抢 CPU 造成的「越拖越卡」。
        renderJob?.cancel()
        val generation = ++renderGeneration
        renderJob = viewModelScope.launch {
            if (fastPreviewThrottleMs > 0L) delay(fastPreviewThrottleMs)
            if (generation != renderGeneration) return@launch
            withContext<Unit>(renderDispatcher) {
                try {
                    ensureActive()
                    val fastOriginal = fastOriginalCache.get(photo.id) ?: run {
                        val decoded = BitmapLoader.decodePreview(
                            context, photo.uri, fastPreviewMaxDimension
                        ) ?: return@withContext
                        fastOriginalCache.put(photo.id, decoded)
                        decoded
                    }
                    ensureActive()
                    val fastPreset = preset.copy(adjustments = adjustments.normalized())
                    val fastFrame = renderer.render(fastOriginal, fastPreset, forExport = false)
                    if (generation == renderGeneration &&
                        _state.value.currentPhoto?.id == photo.id
                    ) {
                        val fastKey = currentFrameKey(
                            snapshot.copy(adjustments = adjustments.normalized())
                        )
                        if (fastKey != null) fastFrameCache.put(fastKey, fastFrame)
                        _state.update { current ->
                            if (generation != renderGeneration ||
                                current.currentPhoto?.id != photo.id
                            ) current else current.copy(rendered = fastFrame, loading = false)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // 快速预览失败被忽略：松手后的正式渲染会给出正确高清结果。
                }
            }
        }
    }

    /**
     * 编辑器「选择预设」面板里拖动强度滑条结束时即时应用：不必再点一次
     * 滤镜，强度当场作用到当前照片并渲染。历史按字段合并，连续拖动只留一步。
     */
    fun setPresetStrength(strength: Float) {
        setAdjustments(
            _state.value.adjustments.copy(presetStrength = strength.coerceIn(0f, 100f)),
            "预设强度"
        )
        selectionStore.setPresetStrength(strength)
    }

    /**
     * Reverts only the master RGB curve. The adjustments sheet uses this for
     * its "reset tone" action, so resetting the master curve never discards
     * per-channel curves edited in the dedicated curve sheet.
     */
    fun clearToneCurveOverride() {
        if (_state.value.toneCurveOverride == null) return
        _state.update { it.copy(toneCurveOverride = null) }
        recordHistory("还原预设曲线")
        renderCurrent()
    }

    /** Reverts every curve (master + red / green / blue) to the preset's own. */
    fun clearAllCurveOverrides() {
        if (_state.value.toneCurveOverride == null && _state.value.channelCurvesOverride == null) return
        _state.update { it.copy(toneCurveOverride = null, channelCurvesOverride = null) }
        recordHistory("还原预设曲线")
        renderCurrent()
    }

    /**
     * Commits a crop / straighten change from the interactive editor. Crop is
     * part of the adjustments, so preview, presets and batch export all share
     * the same framing.
     */
    fun setCrop(crop: EditCrop) {
        setAdjustments(_state.value.adjustments.copy(crop = crop), "裁剪")
    }

    /** Applies the Lightroom-style lens blur edited in the full-screen editor. */
    fun setLensBlur(lensBlur: LensBlur) {
        setAdjustments(_state.value.adjustments.copy(lensBlur = lensBlur), "镜头模糊")
    }

    /**
     * Saves the current look as a new, binary-less preset. The original preset
     * and its NCP/NP3 file are left untouched.
     */
    suspend fun saveCurrentLookPreset(name: String): Preset? {
        val snapshot = _state.value
        val base = snapshot.selectedPreset ?: return null
        val curve = snapshot.effectiveToneCurve
        val channelCurves = snapshot.effectiveChannelCurves
        val saved = presetRepository.add(
            base.copy(
                name = name.trim().ifBlank { "${base.name} 调整" }.take(40),
                fileName = "",
                fileSize = 0,
                sourceName = "由 ${base.name} 调整",
                toneCurve = curve.takeUnless { it.isLinear() },
                channelCurves = channelCurves,
                adjustments = snapshot.adjustments,
                note = base.note,
                importedAt = System.currentTimeMillis(),
                isSample = false,
                contentHash = ""
            )
        )
        // Keep working with the saved copy on the next launch instead of the
        // original preset plus transient overrides.
        _state.update {
            it.copy(
                presets = presetRepository.presets.value,
                presetId = saved.id,
                toneCurveOverride = null,
                channelCurvesOverride = null,
                adjustments = saved.adjustments
            )
        }
        selectionStore.setPreset(saved.id, saved.adjustments.presetStrength)
        recordHistory("保存预设：${saved.name}")
        // The saved copy has a new ID, so an in-flight render for the original
        // preset will be discarded by the generation guard. Render again with
        // the persisted look.
        renderCurrent()
        return saved
    }

    /**
     * Switches to another photo for individual editing.
     *
     * The batch preset was already applied once on "下一步"; from here on every
     * photo is graded on its own, so switching swaps in that photo's private
     * grade AND its private history stack. Switching itself records no step.
     */
    fun show(index: Int) {
        if (index !in _state.value.photos.indices || index == _state.value.index) return
        persistCurrentSession()
        val targetId = _state.value.photos[index].id
        val target = photoSessions[targetId]
        _state.update { current ->
            if (target == null) {
                current.copy(index = index)
            } else {
                current.copy(
                    index = index,
                    presetId = target.presetId,
                    toneCurveOverride = target.toneCurveOverride,
                    channelCurvesOverride = target.channelCurvesOverride,
                    adjustments = target.adjustments,
                    historyEntries = target.history.entries.toList(),
                    historyIndex = target.history.index
                )
            }
        }
        selectionStore.setCurrentPhoto(_state.value.currentPhoto)
        renderCurrent()
    }

    fun retry() = renderCurrent()

    fun next() = show(_state.value.index + 1)

    fun previous() = show(_state.value.index - 1)

    /** Result of one off-main-thread preview render; all state writes stay on Main. */
    private sealed interface RenderOutcome {
        data class Ai(val original: Bitmap, val finalImage: Bitmap, val aiUri: Uri) : RenderOutcome
        data class Frame(val original: Bitmap, val shown: Bitmap, val fullFrame: Bitmap) : RenderOutcome
    }

    // previewMaxDimension 的实现已前置到类体开头（1.6.54 构造期竞态修复）；
    // 此处只保留其自适应反推算法。

    /**
     * 反推预览最长边：
     *  - 想要值 = 屏幕最长边物理像素 × 1.5（fit 清晰 + 约 1.5x 缩放余量）；
     *  - 内存护栏 = 可用堆 × 0.45 ÷ 峰值字节/像素（预览需同时常驻 original +
     *    rendered/cropBase 多份整帧，渲染瞬间还额外分配 pixels 整帧、原图副本、
     *    降噪快照、亮度平面、输出 Bitmap，保守按 30 字节/像素估算），正方形
     *    近似取最长边，夹在 [PREVIEW_MIN_DIMENSION, PREVIEW_MAX_CAP] 之间；
     *  - 最终 = 想要值夹在 [地板, 护栏上限] 之间。
     */
    internal fun computePreviewMaxDimension(): Int {
        val metrics = context.resources.displayMetrics
        val screenLong = max(metrics.widthPixels, metrics.heightPixels)
        val wanted = (screenLong * 1.5f).roundToInt()
        val maxMem = Runtime.getRuntime().maxMemory().coerceAtLeast(64_000_000L)
        val peakBytesPerPixel = 30.0
        val safePixels = ((maxMem * 0.45) / peakBytesPerPixel)
            .coerceIn(6_000_000.0, 24_000_000.0)
        val cap = sqrt(safePixels.toDouble()).toInt()
            .coerceIn(PREVIEW_MIN_DIMENSION, PREVIEW_MAX_CAP)
        return wanted.coerceIn(PREVIEW_MIN_DIMENSION, cap)
    }

    private fun renderCurrent() {
        val snapshot = _state.value
        val photo = snapshot.currentPhoto ?: run {
            renderJob?.cancel()
            renderGeneration++
            return
        }
        renderJob?.cancel()
        val generation = ++renderGeneration
        val preset = snapshot.currentPreset ?: run {
            _state.update { it.copy(loading = false, error = "请先导入一个预设") }
            return
        }
        val crop = snapshot.adjustments.crop
        val aiUri = snapshot.aiResultUris[photo.id]

        // 1.6.92 性能：撤销/重做/切回照片/重复调节时，若该编辑状态已渲染过，
        // 直接复用缓存帧，免去对大图重跑十几个全帧 pass（原来每次都要数秒）。
        // 缓存帧的 original 也从 originalCache 取，整条路径不碰 decode / renderer。
        val frameKey = currentFrameKey(snapshot)
        val cached = frameKey?.let { frameCache.get(it) }
        if (cached != null) {
            _state.update { current ->
                if (current.currentPhoto?.id != photo.id) current
                else current.copy(
                    original = cached.original,
                    rendered = cached.shown,
                    cropBase = cached.fullFrame,
                    loading = false,
                    error = null
                )
            }
            return
        }

        // 1.6.110：松手/撤销/重做时先把拖动阶段已算好的低分辨率帧立即显示，
        // 高清帧仍在后台继续渲染并覆盖，用户不再感知「再等一遍」。
        val fast = frameKey?.let { fastFrameCache.get(it) }
        if (fast != null) {
            _state.update { current ->
                if (current.currentPhoto?.id != photo.id) current
                else current.copy(rendered = fast, loading = false, error = null)
            }
        }

        renderJob = viewModelScope.launch {
            _state.update { it.copy(loading = fast == null, error = null) }
            try {
                // 1.6.38 performance fix: decoding AND every full-frame pixel
                // pass run on the background dispatcher. They used to execute
                // inline on Main.immediate, which froze the UI, delayed the
                // cancellation of superseded renders and left the "渲染中"
                // chip spinning for seconds after each adjustment.
                // Export is untouched: ExportManager decodes full-res and
                // already renders under Dispatchers.Default.
                val outcome = withContext<RenderOutcome>(renderDispatcher) {
                    ensureActive()
                    val original = originalCache.get(photo.id) ?: run {
                        val decoded = BitmapLoader.decodePreview(
                            context, photo.uri, previewMaxDimension
                        ) ?: throw IllegalStateException("无法读取这张照片")
                        originalCache.put(photo.id, decoded)
                        decoded
                    }
                    ensureActive()
                    // A finished AI edit is the final photo: show and export it
                    // as-is instead of applying the local preset a second time.
                    if (aiUri != null) {
                        val finalImage = BitmapLoader.decodePreview(
                            context, aiUri, previewMaxDimension
                        ) ?: throw IllegalStateException("无法读取 AI 修图结果")
                        return@withContext RenderOutcome.Ai(original, finalImage, aiUri)
                    }
                    // 1.6.70：预设「无」且没有任何调节时没有可施加的处理，解码出的
                    // 预览本身就是成片。直接复用，跳过整条多 pass 渲染管线及其多份
                    // 全帧拷贝（这也是截图里「无」预设仍转圈一分钟的元凶之一）。
                    // 解码位图只读共享：渲染严格产生新位图，缩放/裁剪不改变源像素。
                    if (preset.isNone && snapshot.adjustments.isNeutral() &&
                        !snapshot.hasToneCurve
                    ) {
                        return@withContext RenderOutcome.Frame(original, original, original)
                    }
                    // Render the uncropped frame once: it is both the base for
                    // the interactive crop editor and the source of the crop.
                    val basePreset = if (crop.isFull()) {
                        preset
                    } else {
                        preset.copy(adjustments = preset.adjustments.copy(crop = EditCrop.Full))
                    }
                    val fullFrame = renderer.render(original, basePreset, forExport = false)
                    ensureActive()
                    val shown = if (crop.isFull()) fullFrame else renderer.crop(fullFrame, crop)
                    RenderOutcome.Frame(original, shown, fullFrame)
                }
                // 只有仍是最新的那次渲染才写入缓存，避免被取消的旧结果污染。
                if (generation == renderGeneration && frameKey != null) {
                    val frame = when (outcome) {
                        is RenderOutcome.Ai -> RenderedFrame(
                            outcome.original, outcome.finalImage, outcome.finalImage
                        )
                        is RenderOutcome.Frame -> RenderedFrame(
                            outcome.original, outcome.shown, outcome.fullFrame
                        )
                    }
                    frameCache.put(frameKey, frame)
                    fastFrameCache.remove(frameKey)
                }
                _state.update { current ->
                    if (generation != renderGeneration ||
                        current.currentPhoto?.id != photo.id
                    ) return@update current
                    when (outcome) {
                        is RenderOutcome.Ai ->
                            if (current.aiResultUris[photo.id] == outcome.aiUri) {
                                current.copy(
                                    original = outcome.original,
                                    rendered = outcome.finalImage,
                                    cropBase = outcome.finalImage,
                                    loading = false,
                                    error = null
                                )
                            } else current
                        is RenderOutcome.Frame ->
                            if (current.presetId == preset.id) {
                                current.copy(
                                    original = outcome.original,
                                    rendered = outcome.shown,
                                    cropBase = outcome.fullFrame,
                                    loading = false
                                )
                            } else current
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                _state.update { current ->
                    if (generation == renderGeneration) {
                        current.copy(loading = false, error = "内存不足，无法渲染这张照片")
                    } else {
                        current
                    }
                }
                System.gc()
            } catch (e: Exception) {
                _state.update { current ->
                    if (generation == renderGeneration) {
                        current.copy(loading = false, error = e.message ?: "渲染失败")
                    } else {
                        current
                    }
                }
            }
        }
    }

    /**
     * Builds the export preset for every selected photo from its OWN session.
     *
     * The batch "下一步" only seeds a shared baseline. After that, a preset /
     * curve / adjustment change on one photo must never be exported onto any
     * other photo. Batch export still processes the whole selection in one run
     * — it is the EDITING that is per-photo, not the export loop.
     */
    fun exportPresetsByPhoto(): Map<Long, Preset> {
        persistCurrentSession()
        val state = _state.value
        val result = LinkedHashMap<Long, Preset>()
        state.photos.forEach { photo ->
            val session = photoSessions[photo.id] ?: return@forEach
            val base = when (session.presetId) {
                Preset.NONE_ID -> Preset.none()
                else -> state.presets.firstOrNull { it.id == session.presetId }
            } ?: return@forEach
            result[photo.id] = base.copy(
                toneCurve = session.toneCurveOverride ?: base.toneCurve,
                channelCurves = session.channelCurvesOverride ?: base.channelCurves,
                adjustments = session.adjustments
            )
        }
        return result
    }

    /** 导出全部照片（更多菜单「导出所有照片」）。 */
    fun export(options: ExportManager.Options) {
        exportPhotos(options, onlyCurrent = false)
    }

    /** 仅导出当前预览的照片（更多菜单「导出当前照片」）。 */
    fun exportCurrent(options: ExportManager.Options) {
        exportPhotos(options, onlyCurrent = true)
    }

    private fun exportPhotos(options: ExportManager.Options, onlyCurrent: Boolean) {
        if (exportCoordinator.status.value is ExportCoordinator.Status.Running) return
        // Snapshot every photo's own grade before the (long) export starts.
        // 即使只导出当前照片也要持久化会话：perPhoto 里携带该照片的独立编辑结果。
        val perPhoto = exportPresetsByPhoto()
        val fallback = _state.value.currentPreset
        if (fallback == null) {
            _state.update { it.copy(export = ExportState.Failed("请选择一个预设")) }
            return
        }
        val targets = if (onlyCurrent) {
            val current = _state.value.currentPhoto
            if (current == null) {
                _state.update { it.copy(export = ExportState.Failed("没有可导出的照片")) }
                return
            }
            listOf(current)
        } else {
            _state.value.photos
        }
        if (targets.isEmpty()) {
            _state.update { it.copy(export = ExportState.Failed("没有可导出的照片")) }
            return
        }
        // 委托给进程级协调器：任务运行于 Application 作用域，不随本页面销毁而取消。
        exportCoordinator.export(
            photos = targets,
            preset = fallback,
            options = options,
            finalImageUris = _state.value.aiResultUris,
            presetsByPhoto = perPhoto
        )
    }

    fun cancelExport() {
        exportCoordinator.cancel()
    }

    fun dismissExportResult() {
        exportCoordinator.reset()
    }

    fun currentOptions(): ExportManager.Options = exportManager.defaultOptions()

    override fun onCleared() {
        renderJob?.cancel()
        aiJob?.cancel()
        // 注意：导出任务交由进程级 ExportCoordinator 管理，不在此取消，
        // 否则页面被回收（旋转 / 内存压力）会中断导出并让弹窗消失。
        super.onCleared()
    }

    companion object {
        /**
         * 预览分辨率地板：任意设备都不低于此值，避免低分屏 / 低内存机型反而
         * 比旧版（1280）更糊。
         */
        const val PREVIEW_MIN_DIMENSION = 1600

        /**
         * 预览最长边的内存护栏上限：再高就会逼近低内存机型的 OOM 红线，因此
         * 由 [computePreviewMaxDimension] 按可用堆反推，绝不硬扛。
         *
         * 1.6.67 从 4096 下调到 2560：4096 会让 3384×6016 这类竖拍大图在
         * 解码时因「长边 6016 < 4096×2」而取 sample=1（全分辨率解码 2000 万
         * 像素），再叠加旋转/缩放的整图拷贝，真机上点一次预设预览要转很久。
         *
         * 1.6.92 再下调到 2048：20M 相机原图（6016×4000）在 2560 预览下仍有
         * 约 440 万像素要跑十几个全帧 pass，套用预设/调一次滑块要数秒。2048
         * 使像素再降约 36%，配合渲染帧缓存，交互接近即时。2048 长边在手机屏幕
         * 上依旧清晰，且仅影响交互预览——导出仍走 ExportManager 的全分辨率
         * 路径（最长边约 4900），成片画质完全不变。
         */
        const val PREVIEW_MAX_CAP = 2048

        private val SUPPORTED_RATIOS = listOf(
            "1:1" to 1f,
            "3:4" to 0.75f,
            "4:3" to 4f / 3f,
            "16:9" to 16f / 9f,
            "9:16" to 9f / 16f,
            "2:3" to 2f / 3f,
            "3:2" to 3f / 2f,
            "21:9" to 21f / 9f
        )
    }
}

class FujiKonViewModelFactory(private val container: AppContainer) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T = when {
        modelClass.isAssignableFrom(PresetsViewModel::class.java) ->
            PresetsViewModel(container.presetRepository) as T
        modelClass.isAssignableFrom(NikonPcViewModel::class.java) ->
            NikonPcViewModel(container.nikonPcService, container.presetRepository) as T
        modelClass.isAssignableFrom(NikonCloudViewModel::class.java) ->
            NikonCloudViewModel(container.nikonCloudService, container.presetRepository) as T
        modelClass.isAssignableFrom(GalleryViewModel::class.java) ->
            GalleryViewModel(container.photoRepository, container.selectionStore) as T
        modelClass.isAssignableFrom(EditorViewModel::class.java) ->
            EditorViewModel(
                context = container.appContext,
                presetRepository = container.presetRepository,
                selectionStore = container.selectionStore,
                renderer = container.imageRenderer,
                exportManager = container.exportManager,
                exportCoordinator = container.exportCoordinator,
                settings = container.settings,
                agnesImageService = container.agnesImageService,
                aiCacheDir = container.aiEditCacheDir,
                agnesTextService = container.agnesTextService
            ) as T
        else -> throw IllegalArgumentException("Unknown ViewModel: ${modelClass.name}")
    }
}
