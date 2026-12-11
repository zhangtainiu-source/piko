package dev.piko.ui.screens.drive

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedToggleButton
import androidx.compose.material3.OutlinedToggleButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.data.repository.PathBreadcrumb
import dev.piko.data.repository.isPreviewableImage
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.data.isDriveFolderId
import dev.piko.shared.i18n.tr
import dev.piko.shared.naming.av.canonicalAvName
import dev.piko.shared.naming.av.canonicalAvNameOf
import dev.piko.shared.naming.av.parseAvForRename
import dev.piko.shared.naming.av.withAvFlags
import dev.piko.shared.scrape.MetaTubeService
import dev.piko.shared.notice.PikoErrorMapper
import dev.piko.shared.presentation.localizedName
import dev.piko.shared.state.DriveScreenState
import dev.piko.shared.state.FolderVaultSession
import dev.piko.shared.state.InfuseCoverPlan
import dev.piko.shared.state.applyInfuseFolderCovers
import dev.piko.shared.state.planInfuseFolderCovers
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.components.CopyTargetDialog
import dev.piko.ui.components.DownloadLauncher
import dev.piko.ui.components.FeedExitConfirmCheckbox
import dev.piko.ui.components.FileNameField
import dev.piko.ui.components.MoveTargetDialog
import dev.piko.ui.components.PikoDialog
import dev.piko.ui.components.PikoDialogConfirm
import dev.piko.ui.components.PikoSheet
import dev.piko.ui.components.SegmentDownloadSheet
import dev.piko.ui.components.SegmentSession
import dev.piko.ui.components.SheetAction
import dev.piko.ui.components.UnsupportedNameDialog
import dev.piko.ui.components.connectedToggleShapes
import dev.piko.ui.components.driveNameHint
import dev.piko.ui.components.isUnfixableDriveName
import dev.piko.ui.components.previewImageCoverUrl
import dev.piko.ui.components.submitDriveName
import dev.piko.ui.theme.LocalAppearance
import dev.piko.ui.theme.isEInk
import dev.piko.ui.i18n.stringResource
import dev.piko.ui.resources.Res
import dev.piko.ui.resources.common_cancel
import dev.piko.ui.resources.common_close
import dev.piko.ui.resources.text_close_gallery
import dev.piko.ui.resources.text_closing_exits_the_gallery_and_clears_browsing_progress
import dev.piko.ui.resources.text_enter_a_path_in_the_address_bar_or_choose_a_recent_or_pinned_folder
import dev.piko.ui.resources.text_go_to_path
import dev.piko.ui.resources.text_normalize_names_by_catalog_code
import dev.piko.ui.screens.archive.ArchiveBrowsePasswordDialog
import dev.piko.ui.screens.rename.BatchRenameDialog
import dev.piko.ui.screens.rename.CanonicalFolderRenameDialog
import dev.piko.ui.screens.rename.MetaTubeTitleRow
import dev.piko.ui.screens.share.ShareDialog
import io.github.nihildigit.pikpak.FileStat
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

/**
 * 网盘页用户触发对话框宿主：仅当 `dialog != null` 时渲染对应对话框；
 * 输入框草稿文本作为 UI element state 完全内聚在对应弹窗内部，打字不触发网盘主列表重组。
 */
@Composable
internal fun DriveDialogHost(
    dialog: DriveDialog?,
    state: DriveScreenState,
    vaultSession: FolderVaultSession,
    metaTube: MetaTubeService?,
    activeFolderId: String,
    activeFolderName: String,
    displayedFiles: List<FileStat>,
    onDismiss: () -> Unit,
    onConfirmNewFolder: (String) -> Unit,
    onConfirmSingleRename: (id: String, newName: String) -> Unit,
    onBatchRenameFinished: (String) -> Unit,
    onInfuseCoversFinished: (String) -> Unit,
    onFolderStructureAvailability: (List<FileStat>) -> String?,
    onFolderStructureFinished: (String) -> Unit,
    onShareCopied: () -> Unit,
    onConfirmMove: (ids: List<String>, targetId: String, targetName: String) -> Boolean,
    onConfirmCopy: (ids: List<String>, targetId: String, targetName: String) -> Boolean,
    onConfirmLibraryAction: (LibraryConfirm) -> Unit,
    onConfirmCloseGallery: (DriveViewMode?) -> Unit,
) {
    when (dialog) {
        null -> return
        DriveDialog.NewFolder -> {
            var folderName by rememberSaveable { mutableStateOf("") }
            NameInputDialog(
                title = tr("新建文件夹", "New folder", "新規フォルダー", "새 폴더", "新增資料夾"),
                label = tr("文件夹名称", "Folder name", "フォルダー名", "폴더 이름", "資料夾名稱"),
                value = folderName,
                onValueChange = { folderName = it },
                confirmLabel = tr("创建", "Create", "作成", "만들기", "建立"),
                confirmEnabled = folderName.isNotBlank(),
                onDismiss = onDismiss,
                onConfirm = onConfirmNewFolder,
            )
        }
        is DriveDialog.SingleRename -> {
            val metaTubeEnabled by remember(metaTube) { metaTube?.enabled ?: flowOf(false) }
                .collectAsStateWithLifecycle(initialValue = false)
            DriveSingleRenameDialog(
                dialog = dialog,
                metaTubeEnabled = metaTubeEnabled,
                metaTube = metaTube,
                onDismiss = onDismiss,
                onConfirmRename = onConfirmSingleRename,
            )
        }
        is DriveDialog.BatchRename -> {
            BatchRenameDialog(
                files = dialog.files,
                onDismiss = onDismiss,
                onFinished = onBatchRenameFinished,
                startWithAvNaming = dialog.startWithAvNaming,
                currentFolder = PathBreadcrumb(activeFolderId, activeFolderName).takeIf { isDriveFolderId(it.id) },
            )
        }
        is DriveDialog.CanonicalFolder -> {
            CanonicalFolderRenameDialog(
                root = dialog.root,
                onDismiss = onDismiss,
                onFinished = onBatchRenameFinished,
            )
        }
        is DriveDialog.InfuseCovers -> {
            InfuseCoversDialog(
                root = dialog.root,
                onDismiss = onDismiss,
                onFinished = onInfuseCoversFinished,
            )
        }
        is DriveDialog.Share -> {
            ShareDialog(
                files = dialog.files,
                onDismiss = onDismiss,
                onCopied = onShareCopied,
            )
        }
        is DriveDialog.Move -> {
            val pendingIds = dialog.targetIds
            MoveTargetDialog(
                itemCount = pendingIds.size,
                movingIds = pendingIds,
                sourceParentId = activeFolderId,
                onDismiss = onDismiss,
                onConfirm = { targetId, targetName -> onConfirmMove(pendingIds.toList(), targetId, targetName) },
            )
        }
        is DriveDialog.Copy -> {
            val pendingIds = dialog.targetIds
            CopyTargetDialog(
                itemCount = pendingIds.size,
                copyingIds = pendingIds,
                onDismiss = onDismiss,
                onConfirm = { targetId, targetName -> onConfirmCopy(pendingIds.toList(), targetId, targetName) },
            )
        }
        is DriveDialog.Vault -> {
            val targetIds = dialog.scope.folders.map { it.id } + dialog.scope.files.map { it.id }
            VaultDialog(
                dialog.scope,
                vaultSession,
                onArchive = { if (targetIds.any { it in state.selectedFileIds }) state.exitSelection() },
                onDismiss = onDismiss,
            )
        }
        is DriveDialog.RestoreVault -> {
            RestoreVaultFolderDialog(
                PathBreadcrumb(dialog.folder.id, state.itemName(dialog.folder).headingText),
                vaultSession,
                onDismiss = onDismiss,
            )
        }
        is DriveDialog.LibraryAction -> {
            LibraryConfirmDialog(
                request = dialog.confirm,
                onConfirm = { onConfirmLibraryAction(dialog.confirm) },
                onDismiss = onDismiss,
            )
        }
        is DriveDialog.CloseGalleryConfirm -> {
            val preferences = LocalPikoServices.current.preferences
            val scope = rememberCoroutineScope()
            var dontAskAgain by remember { mutableStateOf(false) }
            PikoDialog(
                onDismissRequest = onDismiss,
                title = { Text(stringResource(Res.string.text_close_gallery)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(Res.string.text_closing_exits_the_gallery_and_clears_browsing_progress))
                        FeedExitConfirmCheckbox(
                            checked = dontAskAgain,
                            onCheckedChange = { dontAskAgain = it },
                        )
                    }
                },
                confirmButton = {
                    PikoDialogConfirm(
                        tr("关闭", "Close", "閉じる", "닫기", "關閉"),
                        destructive = true,
                        onClick = {
                            if (dontAskAgain) {
                                scope.launch { preferences.setSkipFeedExitConfirm(true) }
                            }
                            onConfirmCloseGallery(dialog.nextViewMode)
                        },
                    )
                },
                dismissButton = {
                    TextButton(onClick = onDismiss) { Text(stringResource(Res.string.common_cancel)) }
                },
            )
        }
        is DriveDialog.ImagePreview -> {
            val previewables = remember(displayedFiles, dialog.initialFile) {
                val peers = displayedFiles.filter { it.isPreviewableImage() && it.previewImageCoverUrl().isNotBlank() }
                if (peers.any { it.id == dialog.initialFile.id }) peers else listOf(dialog.initialFile)
            }
            val startIndex = previewables.indexOfFirst { it.id == dialog.initialFile.id }.coerceAtLeast(0)
            dev.piko.ui.LocalInAppImageViewer.current?.invoke(previewables, startIndex, onDismiss)
        }
        is DriveDialog.FolderStructure -> {
            FolderStructureDialog(
                workingFolderId = activeFolderId,
                workingFolderName = activeFolderName,
                selectedFolders = dialog.folders,
                initialMode = dialog.initialMode,
                availabilityCheck = { onFolderStructureAvailability(dialog.folders) },
                onDismiss = onDismiss,
                onFinished = onFolderStructureFinished,
            )
        }
    }
}

/**
 * 网盘页操作面板宿主（单条目面板、多选面板、窄屏跳转路径面板与窄屏目录图面板）。
 */
@Composable
internal fun DriveSheetHost(
    sheet: DriveSheet?,
    state: DriveScreenState,
    driveRepo: PikoDriveRepository,
    inTrash: Boolean,
    pathInTopBar: Boolean,
    displayedFiles: List<FileStat>,
    rowNotes: Map<String, String>,
    folderStack: List<PathBreadcrumb>,
    folderMap: FolderMapState,
    addressBar: @Composable () -> Unit,
    itemActionsOf: (FileStat) -> List<SheetAction>,
    selectionActionsOf: (List<FileStat>) -> List<SheetAction>,
    onCopySource: (FileStat) -> Unit,
    onUpdateFolderStack: (List<PathBreadcrumb>) -> Unit,
    onOpenFromMap: (List<PathBreadcrumb>, FileStat) -> Unit,
    onDismissSheet: () -> Unit,
) {
    when (sheet) {
        is DriveSheet.SelectionActions -> {
            val targets = remember(displayedFiles, sheet.targetIds) {
                displayedFiles.filter { it.id in sheet.targetIds }
            }
            if (targets.isEmpty() || !state.isSelectionMode) {
                onDismissSheet()
            } else {
                val target = PropertiesTarget.Selection(
                    targets,
                    targets.map { locationLabelOf(it, rowNotes, folderStack) }.distinct().singleOrNull()
                        ?: tr("多个位置", "Multiple locations", "複数の場所", "여러 위치", "多個位置"),
                )
                FileActionsSheet(
                    target = target,
                    actions = selectionActionsOf(targets),
                    onDismiss = onDismissSheet,
                )
            }
        }
        is DriveSheet.SingleItemActions -> {
            val target = sheet.file
            FileActionsSheet(
                name = state.itemName(target),
                locationLabel = rowNotes[target.id],
                folderUsage = remember(target.id, inTrash) {
                    if (target.isFolder && !inTrash && isDriveFolderId(target.id)) driveRepo.folderUsage(target.id) else null
                },
                actions = itemActionsOf(target),
                onDismiss = onDismissSheet,
                onCopySource = {
                    onDismissSheet()
                    onCopySource(target)
                },
            )
        }
        DriveSheet.MobileGoToPath -> {
            if (!pathInTopBar) {
                PikoSheet(
                    onDismissRequest = onDismissSheet,
                    sideSheetTitle = tr("转到路径", "Go to path", "パスへ移動", "경로로 이동", "前往路徑"),
                ) {
                    val sideSheet = isSideSheet
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (!sideSheet) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(stringResource(Res.string.text_go_to_path), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                                TextButton(onClick = onDismissSheet, shapes = ButtonDefaults.shapes()) { Text(stringResource(Res.string.common_close)) }
                            }
                        }
                        addressBar()
                        Text(stringResource(Res.string.text_enter_a_path_in_the_address_bar_or_choose_a_recent_or_pinned_folder), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        null -> Unit
    }

    if (!pathInTopBar && folderMap.presence != FolderMapPresence.Closed && folderMap.presence != FolderMapPresence.Collapsed) {
        FolderMapSheet(folderMap, folderStack, onUpdateFolderStack, onOpenFromMap)
    }
}

/** 压缩包密码请求与片段截取面板。 */
@Composable
internal fun DriveSystemOverlays(
    state: DriveScreenState,
    segmentSession: SegmentSession,
    downloads: DownloadLauncher,
    onOpenTransfers: () -> Unit,
) {
    state.archivePasswordRequest?.let { request ->
        ArchiveBrowsePasswordDialog(
            archiveName = request.archiveName,
            incorrect = request.incorrect,
            onSubmit = state::submitArchivePassword,
            onDismiss = state::dismissArchivePassword,
        )
    }

    val services = LocalPikoServices.current
    val segmentTarget = segmentSession.file
    if (segmentTarget != null) {
        SegmentDownloadSheet(
            session = segmentSession,
            onConfirmDownload = { startByte, lengthBytes, timeLabel, startMs, endMs, streamUrl, quality ->
                downloads.downloadSegment(
                    file = segmentTarget,
                    startMs = startMs,
                    endMs = endMs,
                    timeRangeLabel = timeLabel,
                    streamUrl = streamUrl,
                    startByte = startByte,
                    lengthBytes = lengthBytes,
                    quality = quality,
                    onNotice = services::noticeOnTransfers,
                    onQueued = {
                        segmentSession.end()
                        onOpenTransfers()
                    },
                )
            },
            itemName = state.itemName(segmentTarget).headingText,
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun DriveSingleRenameDialog(
    dialog: DriveDialog.SingleRename,
    metaTubeEnabled: Boolean,
    metaTube: MetaTubeService?,
    onDismiss: () -> Unit,
    onConfirmRename: (String, String) -> Unit,
) {
    val target = dialog.target
    var renameNewName by rememberSaveable(target.id, dialog.initialName) { mutableStateOf(dialog.initialName) }
    var canonicalRename by rememberSaveable(target.id, dialog.startCanonical) { mutableStateOf(dialog.startCanonical) }

    val initialAv = remember(target.id, target.name, target.isFolder) {
        parseAvForRename(target.name, target.isFolder)
    }
    val canonicalName = remember(target.id, target.name, target.isFolder, initialAv) {
        when {
            target.isFolder -> initialAv?.let { canonicalAvName(target.name, it, isFolder = true) }
            else -> canonicalAvNameOf(target.name)
        }
    }
    val liveAv = remember(renameNewName, target.isFolder) {
        parseAvForRename(renameNewName, target.isFolder)
    }
    val normalizedWithCurrentFlags = remember(canonicalName, target.isFolder, liveAv?.uncensored, liveAv?.chineseSubtitles) {
        when {
            canonicalName == null -> null
            liveAv == null -> canonicalName
            else -> withAvFlags(canonicalName, isFolder = target.isFolder, uncensored = liveAv.uncensored, chineseSubtitles = liveAv.chineseSubtitles) ?: canonicalName
        }
    }
    val isAlreadyCanonical = normalizedWithCurrentFlags != null && renameNewName == normalizedWithCurrentFlags
    val hasInitialAv = canonicalName != null || initialAv != null
    val showAvControls = hasInitialAv || liveAv != null
    val canOfferMetaTube = canonicalName != null && metaTubeEnabled && metaTube != null
    val showMetaTubeRow = canOfferMetaTube && (canonicalRename || isAlreadyCanonical)

    NameInputDialog(
        title = tr("重命名", "Rename", "名前を変更", "이름 변경", "重新命名"),
        label = tr("新名称", "New name", "新しい名前", "새 이름", "新名稱"),
        value = renameNewName,
        onValueChange = { renameNewName = it },
        confirmLabel = tr("确定", "Confirm", "確認", "확인", "確定"),
        confirmEnabled = renameNewName.isNotBlank() && renameNewName != target.name,
        initialSelection = TextRange(0, if (target.isFolder) target.name.length else target.name.lastIndexOf('.').takeIf { it > 0 } ?: target.name.length),
        onDismiss = onDismiss,
        onConfirm = { name -> onConfirmRename(target.id, name) },
        extra = if (!showAvControls) null else {
            {
                val colors = MaterialTheme.colorScheme
                val isEInk = LocalAppearance.current.isEInk
                val toggleColors = OutlinedToggleButtonDefaults.colors(
                    containerColor = if (isEInk) Color.White else Color.Transparent,
                    contentColor = if (isEInk) Color.Black else colors.onSurfaceVariant,
                    checkedContainerColor = if (isEInk) Color.Black else colors.secondaryContainer,
                    checkedContentColor = if (isEInk) Color.White else colors.onSecondaryContainer,
                )
                val toggleBorder = if (isEInk) BorderStroke(1.dp, Color.Black) else null
                val hasU = liveAv?.uncensored == true
                val hasC = liveAv?.chineseSubtitles == true
                Column(
                    modifier = Modifier.heightIn(min = if (canOfferMetaTube) 80.dp else 40.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
                            OutlinedToggleButton(
                                checked = hasU,
                                enabled = liveAv != null,
                                onCheckedChange = {
                                    withAvFlags(
                                        name = renameNewName,
                                        isFolder = target.isFolder,
                                        uncensored = !hasU,
                                        chineseSubtitles = hasC,
                                    )?.let { renameNewName = it }
                                },
                                shapes = connectedToggleShapes(0, 2),
                                colors = toggleColors,
                                border = toggleBorder ?: OutlinedToggleButtonDefaults.border(enabled = liveAv != null, checked = hasU),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                modifier = Modifier.height(34.dp),
                            ) {
                                Text("-U")
                            }
                            OutlinedToggleButton(
                                checked = hasC,
                                enabled = liveAv != null,
                                onCheckedChange = {
                                    withAvFlags(
                                        name = renameNewName,
                                        isFolder = target.isFolder,
                                        uncensored = hasU,
                                        chineseSubtitles = !hasC,
                                    )?.let { renameNewName = it }
                                },
                                shapes = connectedToggleShapes(1, 2),
                                colors = toggleColors,
                                border = toggleBorder ?: OutlinedToggleButtonDefaults.border(enabled = liveAv != null, checked = hasC),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                modifier = Modifier.height(34.dp),
                            ) {
                                Text("-C")
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        if (normalizedWithCurrentFlags != null && !showMetaTubeRow) {
                            TextButton(
                                enabled = !isAlreadyCanonical,
                                shapes = ButtonDefaults.shapes(),
                                onClick = {
                                    renameNewName = normalizedWithCurrentFlags
                                    canonicalRename = true
                                },
                            ) { Text(stringResource(Res.string.text_normalize_names_by_catalog_code)) }
                        }
                    }
                    if (showMetaTubeRow && metaTube != null) {
                        MetaTubeTitleRow(renameNewName, metaTube, isFolder = target.isFolder) { foundName ->
                            renameNewName = if (liveAv != null) {
                                withAvFlags(foundName, isFolder = target.isFolder, uncensored = liveAv.uncensored, chineseSubtitles = liveAv.chineseSubtitles) ?: foundName
                            } else {
                                foundName
                            }
                        }
                    }
                }
            }
        },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun NameInputDialog(
    title: String,
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    confirmLabel: String,
    confirmEnabled: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    initialSelection: TextRange? = null,
    extra: (@Composable () -> Unit)? = null,
) {
    val autoClean by LocalPikoServices.current.preferences.autoCleanNamesFlow.collectAsStateWithLifecycle(initialValue = false)
    var pendingName by remember { mutableStateOf<String?>(null) }
    val unfixable = isUnfixableDriveName(value)
    val canConfirm = confirmEnabled && !unfixable
    fun confirm() {
        pendingName = submitDriveName(value, autoClean, onConfirm)
    }
    PikoDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                FileNameField(
                    value = value,
                    onValueChange = onValueChange,
                    label = label,
                    modifier = Modifier.fillMaxWidth(),
                    isError = unfixable,
                    supportingText = driveNameHint(value, autoClean),
                    onDone = { if (canConfirm) confirm() },
                    autoFocus = true,
                    initialSelection = initialSelection,
                )
                extra?.invoke()
            }
        },
        confirmButton = {
            PikoDialogConfirm(confirmLabel, onClick = ::confirm, enabled = canConfirm)
        },
        dismissButton = {
            TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) { Text(stringResource(Res.string.common_cancel)) }
        },
    )
    pendingName?.let { name ->
        UnsupportedNameDialog(
            name = name,
            onUseCleaned = { cleaned ->
                pendingName = null
                onConfirm(cleaned)
            },
            onDismiss = { pendingName = null },
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun InfuseCoversDialog(
    root: PathBreadcrumb,
    onDismiss: () -> Unit,
    onFinished: (String) -> Unit,
) {
    val driveRepo = LocalPikoServices.current.driveRepository
    val scope = rememberCoroutineScope()
    var scanAttempt by remember(root.id) { mutableIntStateOf(0) }
    var scanning by remember(root.id) { mutableStateOf(true) }
    var scanError by remember(root.id) { mutableStateOf<String?>(null) }
    var plan by remember(root.id) { mutableStateOf<InfuseCoverPlan?>(null) }
    var applying by remember(root.id) { mutableStateOf(false) }
    var progressDone by remember(root.id) { mutableIntStateOf(0) }

    LaunchedEffect(root.id, scanAttempt) {
        scanning = true
        scanError = null
        plan = null
        planInfuseFolderCovers(driveRepo, root)
            .onSuccess {
                plan = it
                scanning = false
            }
            .onFailure { err ->
                scanError = PikoErrorMapper.failure(
                    tr("扫描文件夹", "Scan folders", "フォルダーのスキャン", "폴더 스캔", "掃描資料夾"),
                    err,
                )
                scanning = false
            }
    }

    val folderName = root.localizedName
    PikoDialog(
        onDismissRequest = { if (!applying) onDismiss() },
        title = {
            Text(
                tr(
                    "适配 Infuse 封面",
                    "Adapt Infuse covers",
                    "Infuse カバーを最適化",
                    "Infuse 커버 맞추기",
                    "適配 Infuse 封面",
                ),
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    tr(
                        "目标目录：$folderName",
                        "Target folder: $folderName",
                        "対象フォルダー：$folderName",
                        "대상 폴더: $folderName",
                        "目標資料夾：$folderName",
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                when {
                    scanning -> {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(
                            tr(
                                "正在扫描子文件夹与封面图…",
                                "Scanning subfolders and cover images…",
                                "サブフォルダーとカバー画像をスキャンしています…",
                                "하위 폴더와 커버 이미지를 스캔하는 중…",
                                "正在掃描子資料夾與封面圖片…",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    scanError != null -> {
                        Text(
                            scanError.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    plan != null -> {
                        val current = plan!!
                        val skippedTotal = current.skippedAlreadyHasCover + current.skippedNoImage
                        Text(
                            tr(
                                "已扫描 ${current.scannedFolderCount} 个文件夹：将为 ${current.tasks.size} 个文件夹零流量云端秒建 folder 封面副本（不修改原图文件名），跳过 $skippedTotal 个（已有封面 ${current.skippedAlreadyHasCover}，无可用图片 ${current.skippedNoImage}）。",
                                "Scanned ${current.scannedFolderCount} folders: will create ${current.tasks.size} folder cover copies without modifying original names, skipping $skippedTotal (${current.skippedAlreadyHasCover} already have covers, ${current.skippedNoImage} have no images).",
                                "${current.scannedFolderCount} 個のフォルダーをスキャンしました。元の画像名を変更せず ${current.tasks.size} 件の folder カバーを作成し、${skippedTotal} 件をスキップします（既存 ${current.skippedAlreadyHasCover}、画像なし ${current.skippedNoImage}）。",
                                "${current.scannedFolderCount}개 폴더를 스캔했습니다. 원본 파일명을 유지한 채 ${current.tasks.size}개 폴더에 folder 커버를 생성하고 ${skippedTotal}개를 건너뜁니다(이미 있음 ${current.skippedAlreadyHasCover}, 이미지 없음 ${current.skippedNoImage}).",
                                "已掃描 ${current.scannedFolderCount} 個資料夾：將為 ${current.tasks.size} 個資料夾零流量雲端秒建 folder 封面副本（不修改原圖檔名），略過 $skippedTotal 個（已有封面 ${current.skippedAlreadyHasCover}，無可用圖片 ${current.skippedNoImage}）。",
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (applying) {
                            val total = current.tasks.size.coerceAtLeast(1)
                            LinearProgressIndicator(
                                progress = { progressDone.toFloat() / total.toFloat() },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Text(
                                tr(
                                    "正在适配 $progressDone / ${current.tasks.size}",
                                    "Applying $progressDone / ${current.tasks.size}",
                                    "適用中 $progressDone / ${current.tasks.size}",
                                    "적용 중 $progressDone / ${current.tasks.size}",
                                    "正在適配 $progressDone / ${current.tasks.size}",
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            val current = plan
            when {
                scanError != null -> {
                    PikoDialogConfirm(
                        tr("重试", "Retry", "再試行", "다시 시도", "重試"),
                        onClick = { scanAttempt++ },
                    )
                }
                current != null && current.tasks.isNotEmpty() -> {
                    PikoDialogConfirm(
                        tr("开始适配", "Apply covers", "適用する", "적용", "開始適配"),
                        enabled = !applying,
                        onClick = {
                            if (applying) return@PikoDialogConfirm
                            applying = true
                            progressDone = 0
                            scope.launch {
                                val result = applyInfuseFolderCovers(driveRepo, current) { done, _ ->
                                    progressDone = done
                                }
                                applying = false
                                onDismiss()
                                val summary = if (result.failedCount == 0) {
                                    tr(
                                        "已为 ${result.createdCount} 个文件夹适配 Infuse 封面",
                                        "Adapted Infuse covers for ${result.createdCount} folders",
                                        "${result.createdCount} 個のフォルダーに Infuse カバーを適用しました",
                                        "${result.createdCount}개 폴더에 Infuse 커버를 적용했습니다",
                                        "已為 ${result.createdCount} 個資料夾適配 Infuse 封面",
                                    )
                                } else {
                                    tr(
                                        "封面适配完成：成功 ${result.createdCount} 个，失败 ${result.failedCount} 个",
                                        "Cover adaptation finished: ${result.createdCount} succeeded, ${result.failedCount} failed",
                                        "カバー適用完了：成功 ${result.createdCount} 件、失敗 ${result.failedCount} 件",
                                        "커버 적용 완료: 성공 ${result.createdCount}개, 실패 ${result.failedCount}개",
                                        "封面適配完成：成功 ${result.createdCount} 個，失敗 ${result.failedCount} 個",
                                    )
                                }
                                onFinished(summary)
                            }
                        },
                    )
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !applying,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(if (plan?.tasks?.isEmpty() == true) Res.string.common_close else Res.string.common_cancel))
            }
        },
    )
}
