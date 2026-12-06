package com.fujikon.app.ui.screens

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import kotlinx.coroutines.launch
import com.fujikon.app.FujiKonApp
import com.fujikon.app.data.Preset
import com.fujikon.app.ui.Routes
import com.fujikon.app.ui.components.DateScrubber
import com.fujikon.app.ui.components.PhotoCell
import com.fujikon.app.ui.components.buildDateTicks
import com.fujikon.app.ui.components.PresetPickerSheet
import com.fujikon.app.ui.components.SelectedPhotoTile
import com.fujikon.app.ui.theme.Amber
import com.fujikon.app.ui.theme.Card
import com.fujikon.app.ui.theme.CardHigh
import com.fujikon.app.ui.theme.Ink
import com.fujikon.app.ui.theme.InkElevated
import com.fujikon.app.ui.theme.TextPrimary
import com.fujikon.app.ui.theme.TextSecondary
import com.fujikon.app.ui.viewmodel.FujiKonViewModelFactory
import com.fujikon.app.ui.viewmodel.GalleryViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryScreen(
    navController: NavHostController,
    factory: FujiKonViewModelFactory
) {
    val context = LocalContext.current
    val app = context.applicationContext as FujiKonApp
    val viewModel: GalleryViewModel = viewModel(factory = factory)
    val state by viewModel.state.collectAsStateWithLifecycle()
    val selectedIds by viewModel.selectedIds.collectAsStateWithLifecycle()
    val albumFilter by viewModel.albumFilter.collectAsStateWithLifecycle()
    val presets by app.container.presetRepository.presets.collectAsStateWithLifecycle()
    val presetId by app.container.selectionStore.presetId.collectAsStateWithLifecycle()
    val presetStrength by app.container.selectionStore.presetStrength.collectAsStateWithLifecycle()
    val currentPhoto by app.container.selectionStore.currentPhoto.collectAsStateWithLifecycle()
    // 预设预览固定用「最近一次选择的第一张照片」，不受编辑器翻页影响。
    val selectionPreview by app.container.selectionStore.previewPhoto.collectAsStateWithLifecycle()
    val orderedIds by viewModel.selectionOrder.collectAsStateWithLifecycle()
    val preset = presets.firstOrNull { it.id == presetId }
    // 不选预设（presetId == null）一律视为「无（保留原图）」，不强制用户
    // 必须挑一个滤镜才能进入编辑器；只有 presetId 指向一个已失效的预设时才
    // 重新弹出选择器。
    val noPresetSelected = presetId == null || presetId == Preset.NONE_ID
    val hasPresetChoice = preset != null || noPresetSelected
    val presetLabel = preset?.name ?: if (noPresetSelected) "无（原图）" else null

    var showPicker by remember { mutableStateOf(false) }
    var albumMenuOpen by remember { mutableStateOf(false) }
    var showingPhotoPicker by remember { mutableStateOf(false) }
    var showSelectedSheet by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { viewModel.refresh() }
    val scope = rememberCoroutineScope()

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        showingPhotoPicker = false
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        // 「没选照片点下一步 → 调起系统图库 → 选完返回」这条路径此前只 refresh()
        // 重新扫描 app 自己的相册，系统 URI 既没被选中、也未必在相册列表里，
        // 于是回到 app 点下一步仍判定没选照片、再次弹图库（死循环）。这里把系统
        // 返回的 URI 真正转成一批待处理照片并继续流程。
        scope.launch {
            val picked = app.container.photoRepository.photosFromUris(uris)
            if (picked.isEmpty()) {
                viewModel.refresh()
                return@launch
            }
            viewModel.adoptExternalPhotos(picked)
            app.container.selectionStore.setPreviewPhoto(picked.first())
            if (!hasPresetChoice) {
                showPicker = true
            } else {
                app.container.selectionStore.setPhotos(viewModel.chosenPhotos())
                navController.navigate(Routes.EDITOR)
            }
        }
    }

    LaunchedEffect(showingPhotoPicker) {
        if (showingPhotoPicker) {
            photoPickerLauncher.launch("image/*")
        }
    }

    // 重新勾选照片后立刻把预设预览切到新批次的第一张。选择为空时保留上一次
    // 的预览：从编辑器返回时 GalleryViewModel 会重建、选择为空，不能闪回样张。
    LaunchedEffect(orderedIds, state.photos) {
        val first = viewModel.chosenPhotos().firstOrNull()
        if (first != null) app.container.selectionStore.setPreviewPhoto(first)
    }

    LaunchedEffect(Unit) {
        if (!app.container.photoRepository.hasReadPermission()) {
            permissionLauncher.launch(app.container.photoRepository.requiredPermissions())
        }
    }

    val visible = remember(state.photos, albumFilter) {
        when {
            albumFilter == null -> state.photos
            // 「收藏」是跨文件夹虚拟相册：按 isFavorite 聚合，不能按 bucketId 过滤。
            albumFilter == com.fujikon.app.data.Album.FAVORITES_ID ->
                state.photos.filter { it.isFavorite }
            else -> state.photos.filter { it.bucketId == albumFilter }
        }
    }
    // 右侧日期快速定位轴：按可见照片的「具体某一天」生成刻度，拖动即滚动网格，
    // 松手吸附到当天第一张照片。
    val gridState = rememberLazyGridState()
    val dateTicks = remember(visible) { buildDateTicks(visible, System.currentTimeMillis()) }
    val selectionOrder = remember(orderedIds) {
        orderedIds.mapIndexed { index, id -> id to index + 1 }.toMap()
    }
    // Selected photos in the order they were picked, for the "已选" sheet.
    val selectedPhotos = remember(orderedIds, state.photos) {
        val byId = state.photos.associateBy { it.id }
        orderedIds.mapNotNull { byId[it] }
    }
    val allVisibleSelected = visible.isNotEmpty() && visible.all { it.id in selectedIds }
    // Prefer the photo of the latest selection, then the photo open in the
    // editor, then the first selected photo, then the built-in sample.
    val previewPhoto = selectionPreview ?: currentPhoto ?: state.photos.firstOrNull { it.id in selectedIds }

    Scaffold(
        containerColor = Ink,
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = TextPrimary)
                    }
                },
                title = {
                    Column {
                        Text("选择照片", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
                        Text(
                            if (presetLabel != null) "预设：$presetLabel" else "请选择预设",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (hasPresetChoice) TextSecondary else Amber,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                actions = {
                    if (visible.isNotEmpty()) {
                        TextButton(onClick = {
                            if (allVisibleSelected) viewModel.clearSelection()
                            else viewModel.selectAll(visible)
                        }) {
                            Text(
                                if (allVisibleSelected) "取消全选" else "全选",
                                color = Amber
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Ink)
            )
        },
        bottomBar = {
            Surface(color = InkElevated) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(enabled = selectedIds.isNotEmpty()) {
                                    showSelectedSheet = true
                                }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "已选 ${selectedIds.size} 张",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPrimary
                            )
                            if (selectedIds.isNotEmpty()) {
                                Spacer(Modifier.width(2.dp))
                                Icon(
                                    Icons.Filled.KeyboardArrowUp,
                                    contentDescription = "查看已选照片",
                                    tint = Amber,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                        TextButton(
                            onClick = { showPicker = true },
                            contentPadding = PaddingValues(0.dp)
                        ) {
                            Icon(
                                Icons.Filled.Tune,
                                contentDescription = null,
                                tint = if (hasPresetChoice) TextSecondary else Amber,
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                presetLabel ?: "选择预设",
                                color = if (hasPresetChoice) TextSecondary else Amber,
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Button(
                        onClick = {
                            if (selectedIds.isEmpty()) {
                                showingPhotoPicker = true
                            } else if (!hasPresetChoice) {
                                showPicker = true
                            } else {
                                // setPhotos() also resets the preview source to
                                // the first photo of this freshly picked batch.
                                app.container.selectionStore.setPhotos(viewModel.chosenPhotos())
                                navController.navigate(Routes.EDITOR)
                            }
                        },
                        enabled = true,
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Amber, contentColor = Ink)
                    ) {
                        Text("下一步", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    ) { padding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            when {
                state.permissionDenied && !app.container.photoRepository.hasReadPermission() -> PermissionGate(
                    onRequest = { permissionLauncher.launch(app.container.photoRepository.requiredPermissions()) },
                    onOpenSettings = {
                        val intent = Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:${context.packageName}")
                        )
                        context.startActivity(intent)
                    }
                )

                state.loading && state.photos.isEmpty() -> Box(
                    Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(color = Amber, strokeWidth = 2.dp)
                }

                state.photos.isEmpty() -> Column(
                    Modifier.fillMaxSize().padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        Icons.Filled.PhotoLibrary,
                        contentDescription = null,
                        tint = TextSecondary,
                        modifier = Modifier.size(44.dp)
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        state.error ?: "相册中没有找到照片",
                        color = TextSecondary,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(12.dp))
                    TextButton(onClick = { viewModel.refresh() }) { Text("重新扫描", color = Amber) }
                }

                else -> Column(Modifier.fillMaxSize()) {
                    if (state.loading) {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = Amber,
                            trackColor = CardHigh
                        )
                    }
                    val selectedAlbum = state.albums.firstOrNull { it.id == albumFilter }
                    val albumLabel = selectedAlbum
                        ?.let { "${it.name} (${it.count})" }
                        ?: "全部照片 (${state.photos.size})"
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.weight(1f)) {
                            OutlinedButton(
                                onClick = { albumMenuOpen = true },
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(
                                    Icons.Filled.PhotoLibrary,
                                    contentDescription = null,
                                    tint = Amber,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    "相册：$albumLabel",
                                    color = TextPrimary,
                                    style = MaterialTheme.typography.labelLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    Icons.Filled.ArrowDropDown,
                                    contentDescription = "选择相册",
                                    tint = TextSecondary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            DropdownMenu(
                                expanded = albumMenuOpen,
                                onDismissRequest = { albumMenuOpen = false },
                                modifier = Modifier.heightIn(max = 420.dp)
                            ) {
                                DropdownMenuItem(
                                    text = { Text("全部照片 (${state.photos.size})") },
                                    onClick = {
                                        viewModel.setAlbum(null)
                                        albumMenuOpen = false
                                    },
                                    trailingIcon = {
                                        if (albumFilter == null) {
                                            Icon(Icons.Filled.Check, contentDescription = null, tint = Amber)
                                        }
                                    }
                                )
                                state.albums.forEach { album ->
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                "${album.name} (${album.count})",
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        },
                                        onClick = {
                                            viewModel.setAlbum(album.id)
                                            albumMenuOpen = false
                                        },
                                        trailingIcon = {
                                            if (albumFilter == album.id) {
                                                Icon(Icons.Filled.Check, contentDescription = null, tint = Amber)
                                            }
                                        }
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(
                            "${visible.size} 张",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextSecondary
                        )
                    }
                    Row(modifier = Modifier.fillMaxSize()) {
                        LazyVerticalGrid(
                            state = gridState,
                            columns = GridCells.Fixed(3),
                            contentPadding = PaddingValues(start = 2.dp, end = 2.dp, bottom = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            items(visible, key = { it.id }) { photo ->
                                PhotoCell(
                                    uri = photo.uri,
                                    selected = photo.id in selectedIds,
                                    selectionNumber = selectionOrder[photo.id],
                                    onClick = { viewModel.toggle(photo.id) }
                                )
                            }
                        }
                        // 右侧日期轴：照片较多时显示，拖动快速按日期跳转。
                        if (dateTicks.isNotEmpty() && visible.size > 12) {
                            DateScrubber(
                                photos = visible,
                                ticks = dateTicks,
                                onTargetIndex = { index ->
                                    scope.launch {
                                        gridState.animateScrollToItem(index.coerceIn(0, visible.size - 1))
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    if (showSelectedSheet) {
        ModalBottomSheet(
            onDismissRequest = { showSelectedSheet = false },
            containerColor = InkElevated,
            contentColor = TextPrimary,
            dragHandle = {
                BottomSheetDefaults.DragHandle(color = TextSecondary.copy(alpha = 0.5f))
            }
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = 18.dp)
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "已选照片",
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPrimary
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        "共 ${selectedPhotos.size} 张",
                        style = MaterialTheme.typography.labelMedium,
                        color = TextSecondary
                    )
                }
                Spacer(Modifier.height(12.dp))
                if (selectedPhotos.isEmpty()) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 28.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            "还没有选择照片",
                            style = MaterialTheme.typography.bodyMedium,
                            color = TextSecondary
                        )
                    }
                } else {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 18.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(selectedPhotos, key = { it.id }) { photo ->
                            SelectedPhotoTile(
                                uri = photo.uri,
                                index = selectionOrder[photo.id] ?: 0,
                                onRemove = { viewModel.toggle(photo.id) }
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    TextButton(
                        onClick = { viewModel.clearSelection() },
                        modifier = Modifier.padding(horizontal = 10.dp)
                    ) {
                        Text("清空已选", color = TextSecondary)
                    }
                }
            }
        }
    }

    if (showPicker) {
        PresetPickerSheet(
            presets = presets,
            selectedId = presetId,
            onSelect = { selected ->
                // 选中的 preset 已烘入面板里设定的强度，一并写回 selectionStore，
                // 供编辑器 init 批量套用到所有勾选照片。
                app.container.selectionStore.setPreset(
                    selected.id,
                    selected.adjustments.presetStrength
                )
                showPicker = false
            },
            onDismiss = { showPicker = false },
            photo = previewPhoto,
            initialStrength = presetStrength,
            // 拖动强度松手即保存，进编辑器时批量套用到所有勾选照片。
            onStrengthChange = { app.container.selectionStore.setPresetStrength(it) },
            thumbnailStore = app.container.presetThumbnailStore,
            onOpenDetail = { selected ->
                showPicker = false
                navController.navigate(Routes.presetDetail(selected.id))
            }
        )
    }
}

@Composable
private fun PermissionGate(
    onRequest: () -> Unit,
    onOpenSettings: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            Modifier
                .size(84.dp)
                .padding(0.dp),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Filled.PhotoLibrary,
                contentDescription = null,
                tint = Amber,
                modifier = Modifier.size(52.dp)
            )
        }
        Spacer(Modifier.height(16.dp))
        Text(
            "需要访问手机相册",
            style = MaterialTheme.typography.headlineSmall,
            color = TextPrimary
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "FujiKon 只在本机读取你选择的照片，不会上传照片或本地预设。请授予照片访问权限后继续。",
            style = MaterialTheme.typography.bodyMedium,
            color = TextSecondary,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(24.dp))
        Button(
            onClick = onRequest,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Amber, contentColor = Ink)
        ) {
            Text("授予照片访问权限", fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(10.dp))
        TextButton(onClick = onOpenSettings) { Text("打开系统设置", color = TextSecondary) }
        Spacer(Modifier.height(6.dp))
        Text(
            "Android 14 及以上可选择「仅允许访问部分照片」",
            style = MaterialTheme.typography.labelSmall,
            color = TextSecondary,
            textAlign = TextAlign.Center
        )
    }
}
