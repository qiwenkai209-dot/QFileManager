package com.gemini.filemanager.ui.screens.explorer

import android.app.Application
import android.net.Uri
import android.os.Environment
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gemini.filemanager.core.file.ExternalStorageDevice
import com.gemini.filemanager.core.file.FileUtils
import com.gemini.filemanager.core.file.RawUsbMassStorageInfo
import com.gemini.filemanager.core.file.UsbStorageHelper
import com.gemini.filemanager.data.model.FileCategory
import com.gemini.filemanager.data.model.FileItem
import com.gemini.filemanager.ui.screens.category.ClipboardAction
import com.gemini.filemanager.ui.screens.category.SortOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

data class ExplorerBreadcrumb(
    val label: String,
    val path: String,
    val uri: Uri? = null
)

data class ClipboardEntry(
    val file: File? = null,
    val uri: Uri? = null,
    val name: String,
    val mimeType: String = "*/*",
    val isDirectory: Boolean = false
)

data class ExplorerUiState(
    val currentPath: String = "",
    val activeVolumeId: String = "primary",
    val activeVolumeLabel: String = "手机存储",
    val isSafMode: Boolean = false,
    val storageDevices: List<ExternalStorageDevice> = emptyList(),
    val rawUsbDevices: List<RawUsbMassStorageInfo> = emptyList(),
    val breadcrumbs: List<ExplorerBreadcrumb> = emptyList(),
    val files: List<FileItem> = emptyList(),
    val filteredFiles: List<FileItem> = emptyList(),
    val searchQuery: String = "",
    val sortOption: SortOption = SortOption.NAME_ASC,
    val isLoading: Boolean = false,
    val isSelectionMode: Boolean = false,
    val selectedFilePaths: Set<String> = emptySet(),
    val clipboardAction: ClipboardAction? = null,
    val clipboardEntries: List<ClipboardEntry> = emptyList(),
    val errorMessage: String? = null
)

class StorageExplorerViewModel(application: Application) : AndroidViewModel(application) {

    private val primaryRootDirectory: File = Environment.getExternalStorageDirectory()
    private var currentVolumeRootDir: File = primaryRootDirectory
    private var currentVolumeLabel: String = "手机存储"
    private var safTreeRootUri: Uri? = null
    private var safBreadcrumbStack: List<ExplorerBreadcrumb> = emptyList()
    private var safDocStack: List<DocumentFile> = emptyList()
    private var currentSafChildrenByPath: Map<String, DocumentFile> = emptyMap()

    private val _uiState = MutableStateFlow(ExplorerUiState())
    val uiState: StateFlow<ExplorerUiState> = _uiState.asStateFlow()

    private var directoryLoadJob: Job? = null
    private var deviceScanJob: Job? = null
    private var filterJob: Job? = null

    init {
        refreshStorageDevices()
        openDirectory(primaryRootDirectory)
    }

    fun refreshStorageDevices() {
        deviceScanJob?.cancel()
        deviceScanJob = viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val devices = UsbStorageHelper.discoverStorageDevices(ctx)
            val rawUsb = UsbStorageHelper.discoverRawUsbMassStorage(ctx)
            currentCoroutineContext().ensureActive()

            val currentState = _uiState.value
            val activeStillExists = devices.any { it.id == currentState.activeVolumeId }

            _uiState.update {
                it.copy(
                    storageDevices = devices,
                    rawUsbDevices = rawUsb
                )
            }

            if (!activeStillExists && currentState.activeVolumeId != "primary") {
                withContext(Dispatchers.Main) {
                    switchToPrimary()
                }
            }
        }
    }

    fun switchToPrimary() {
        currentVolumeRootDir = primaryRootDirectory
        currentVolumeLabel = "手机存储"
        safTreeRootUri = null
        safBreadcrumbStack = emptyList()
        safDocStack = emptyList()
        currentSafChildrenByPath = emptyMap()
        _uiState.update {
            it.copy(
                activeVolumeId = "primary",
                activeVolumeLabel = "手机存储",
                isSafMode = false
            )
        }
        openDirectory(primaryRootDirectory)
    }

    fun selectStorageDevice(
        device: ExternalStorageDevice,
        onNeedSafAuthorization: (ExternalStorageDevice) -> Unit
    ) {
        if (device.canReadDirectFile && !device.directFilePath.isNullOrBlank()) {
            val targetDir = File(device.directFilePath)
            if (targetDir.exists() && targetDir.isDirectory && targetDir.listFiles() != null) {
                currentVolumeRootDir = targetDir
                currentVolumeLabel = device.label
                safTreeRootUri = null
                safBreadcrumbStack = emptyList()
                safDocStack = emptyList()
                currentSafChildrenByPath = emptyMap()
                _uiState.update {
                    it.copy(
                        activeVolumeId = device.id,
                        activeVolumeLabel = device.label,
                        isSafMode = false
                    )
                }
                openDirectory(targetDir)
                return
            }
        }

        if (device.safTreeUri != null) {
            openSafRoot(device.id, device.label, device.safTreeUri)
            return
        }

        onNeedSafAuthorization(device)
    }

    fun onSafTreeGranted(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            UsbStorageHelper.persistSafUriPermission(ctx, uri)
            val devices = UsbStorageHelper.discoverStorageDevices(ctx)
            val rawUsb = UsbStorageHelper.discoverRawUsbMassStorage(ctx)
            val matched = devices.firstOrNull { it.safTreeUri == uri }
                ?: devices.firstOrNull { !it.isPrimary && it.safTreeUri != null }

            _uiState.update {
                it.copy(
                    storageDevices = devices,
                    rawUsbDevices = rawUsb
                )
            }

            withContext(Dispatchers.Main) {
                val docName = DocumentFile.fromTreeUri(ctx, uri)?.name?.takeIf { it.isNotBlank() } ?: "外挂 U 盘"
                val id = matched?.id ?: "saf_$uri"
                val label = matched?.label ?: if (docName.contains("U盘", true) || docName.contains("USB", true)) docName else "U盘 · $docName"
                openSafRoot(id, label, uri)
            }
        }
    }

    private fun openSafRoot(volumeId: String, volumeLabel: String, treeUri: Uri) {
        val ctx = getApplication<Application>()
        val rootDoc = DocumentFile.fromTreeUri(ctx, treeUri)
        val rootDocUri = rootDoc?.uri ?: treeUri
        safTreeRootUri = treeUri
        currentVolumeLabel = volumeLabel
        val rootCrumb = ExplorerBreadcrumb(label = volumeLabel, path = rootDocUri.toString(), uri = rootDocUri)
        safBreadcrumbStack = listOf(rootCrumb)
        safDocStack = if (rootDoc != null) listOf(rootDoc) else emptyList()

        _uiState.update {
            it.copy(
                activeVolumeId = volumeId,
                activeVolumeLabel = volumeLabel,
                isSafMode = true,
                currentPath = rootDocUri.toString(),
                breadcrumbs = safBreadcrumbStack,
                searchQuery = "",
                isLoading = true,
                isSelectionMode = false,
                selectedFilePaths = emptySet(),
                errorMessage = null
            )
        }
        loadSafCurrentTop()
    }

    fun openSafItem(item: FileItem) {
        val targetDoc = currentSafChildrenByPath[item.path] ?: return
        val targetUri = targetDoc.uri
        val crumb = ExplorerBreadcrumb(label = item.name, path = targetUri.toString(), uri = targetUri)
        safBreadcrumbStack = safBreadcrumbStack + crumb
        safDocStack = safDocStack + targetDoc
        _uiState.update {
            it.copy(
                isSafMode = true,
                currentPath = targetUri.toString(),
                breadcrumbs = safBreadcrumbStack,
                searchQuery = "",
                isLoading = true,
                isSelectionMode = false,
                selectedFilePaths = emptySet(),
                errorMessage = null
            )
        }
        loadSafCurrentTop()
    }

    fun openDirectory(dir: File) {
        if (!dir.exists() || !dir.isDirectory) return
        val path = dir.absolutePath
        val crumbs = buildBreadcrumbs(dir)

        _uiState.update {
            it.copy(
                isSafMode = false,
                currentPath = path,
                breadcrumbs = crumbs,
                searchQuery = "",
                isLoading = true,
                isSelectionMode = false,
                selectedFilePaths = emptySet(),
                errorMessage = null
            )
        }

        loadCurrentDirectory(dir)
    }

    fun navigateUp(): Boolean {
        if (_uiState.value.isSafMode) {
            if (safBreadcrumbStack.size > 1 && safDocStack.size > 1) {
                safBreadcrumbStack = safBreadcrumbStack.dropLast(1)
                safDocStack = safDocStack.dropLast(1)
                val target = safBreadcrumbStack.last()
                _uiState.update {
                    it.copy(
                        currentPath = target.path,
                        breadcrumbs = safBreadcrumbStack,
                        searchQuery = "",
                        isLoading = true,
                        isSelectionMode = false,
                        selectedFilePaths = emptySet(),
                        errorMessage = null
                    )
                }
                loadSafCurrentTop()
                return true
            }
            if (_uiState.value.activeVolumeId != "primary") {
                switchToPrimary()
                return true
            }
            return false
        }

        val current = File(_uiState.value.currentPath)
        val rootPath = currentVolumeRootDir.absolutePath
        if (current.absolutePath == rootPath) {
            if (_uiState.value.activeVolumeId != "primary") {
                switchToPrimary()
                return true
            }
            return false // 已在根目录
        }
        val parent = current.parentFile
        if (parent != null && parent.exists() && parent.absolutePath.startsWith(rootPath)) {
            openDirectory(parent)
            return true
        } else if (parent != null && parent.absolutePath == rootPath) {
            openDirectory(currentVolumeRootDir)
            return true
        }
        return false
    }

    fun navigateToBreadcrumb(index: Int) {
        val crumbs = _uiState.value.breadcrumbs
        if (index !in crumbs.indices) return
        if (_uiState.value.isSafMode) {
            safBreadcrumbStack = crumbs.take(index + 1)
            if (safDocStack.size > index + 1) {
                safDocStack = safDocStack.take(index + 1)
            }
            val target = safBreadcrumbStack.last()
            _uiState.update {
                it.copy(
                    currentPath = target.path,
                    breadcrumbs = safBreadcrumbStack,
                    searchQuery = "",
                    isLoading = true,
                    isSelectionMode = false,
                    selectedFilePaths = emptySet(),
                    errorMessage = null
                )
            }
            loadSafCurrentTop()
            return
        }

        val target = File(crumbs[index].path)
        if (target.exists() && target.isDirectory) {
            openDirectory(target)
        }
    }

    fun refreshCurrentDirectory() {
        refreshStorageDevices()
        if (_uiState.value.isSafMode) {
            _uiState.update { it.copy(isLoading = true) }
            loadSafCurrentTop()
            return
        }
        val current = File(_uiState.value.currentPath)
        if (current.exists() && current.isDirectory) {
            loadCurrentDirectory(current)
        }
    }

    private fun loadCurrentDirectory(dir: File) {
        directoryLoadJob?.cancel()
        directoryLoadJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val subFiles = dir.listFiles()?.toList() ?: emptyList()
                val items = ArrayList<FileItem>(subFiles.size)
                for (index in subFiles.indices) {
                    if (index % 64 == 0) {
                        currentCoroutineContext().ensureActive()
                    }
                    val f = subFiles[index]
                    val isDir = f.isDirectory
                    val ext = if (isDir) "" else f.extension.lowercase(Locale.ROOT)
                    val cat = if (isDir) FileCategory.DOCUMENT else FileUtils.getCategory(ext)
                    // 使用 f.list()?.size 避免为每个子目录创建大量临时 File 对象
                    val subCount = if (isDir) (f.list()?.size ?: 0) else 0

                    items.add(
                        FileItem(
                            path = f.absolutePath,
                            name = f.name,
                            size = if (isDir) subCount.toLong() else f.length(),
                            lastModified = f.lastModified(),
                            isDirectory = isDir,
                            mimeType = if (isDir) "resource/folder" else FileUtils.getMimeType(f),
                            extension = ext,
                            category = cat,
                            uri = Uri.fromFile(f)
                        )
                    )
                }

                currentCoroutineContext().ensureActive()
                val snapshot = _uiState.value
                val sorted = withContext(Dispatchers.Default) {
                    applyFilterAndSort(items, snapshot.searchQuery, snapshot.sortOption)
                }

                _uiState.update {
                    it.copy(
                        files = items,
                        filteredFiles = sorted,
                        isLoading = false
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = "读取目录失败: ${e.message}"
                    )
                }
            }
        }
    }

    private fun loadSafCurrentTop() {
        directoryLoadJob?.cancel()
        directoryLoadJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val docDir = safDocStack.lastOrNull()
                if (docDir == null || !docDir.exists()) {
                    _uiState.update {
                        it.copy(
                            files = emptyList(),
                            filteredFiles = emptyList(),
                            isLoading = false,
                            errorMessage = "无法读取外挂存储目录，请重新授权"
                        )
                    }
                    return@launch
                }

                val children = docDir.listFiles().toList()
                val childMap = HashMap<String, DocumentFile>(children.size)
                val items = ArrayList<FileItem>(children.size)
                for (index in children.indices) {
                    if (index % 32 == 0) {
                        currentCoroutineContext().ensureActive()
                    }
                    val doc = children[index]
                    val name = doc.name ?: continue
                    val key = doc.uri.toString()
                    childMap[key] = doc
                    val isDir = doc.isDirectory
                    val ext = if (isDir) "" else name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    val cat = if (isDir) FileCategory.DOCUMENT else FileUtils.getCategory(ext)
                    val mime = if (isDir) {
                        "resource/folder"
                    } else {
                        doc.type ?: FileUtils.getMimeType(File(name))
                    }

                    items.add(
                        FileItem(
                            path = key,
                            name = name,
                            size = if (isDir) 0L else doc.length(),
                            lastModified = doc.lastModified(),
                            isDirectory = isDir,
                            mimeType = mime,
                            extension = ext,
                            category = cat,
                            uri = doc.uri
                        )
                    )
                }

                currentCoroutineContext().ensureActive()
                currentSafChildrenByPath = childMap
                val snapshot = _uiState.value
                val sorted = withContext(Dispatchers.Default) {
                    applyFilterAndSort(items, snapshot.searchQuery, snapshot.sortOption)
                }
                _uiState.update {
                    it.copy(
                        files = items,
                        filteredFiles = sorted,
                        isLoading = false,
                        errorMessage = null
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = "读取外挂存储失败: ${e.message}"
                    )
                }
            }
        }
    }

    fun onSearchQueryChange(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
        scheduleFilterAndSort()
    }

    fun setSortOption(sort: SortOption) {
        _uiState.update { it.copy(sortOption = sort) }
        scheduleFilterAndSort()
    }

    private fun scheduleFilterAndSort() {
        filterJob?.cancel()
        val snapshot = _uiState.value
        filterJob = viewModelScope.launch(Dispatchers.Default) {
            val sorted = applyFilterAndSort(snapshot.files, snapshot.searchQuery, snapshot.sortOption)
            _uiState.update { current ->
                if (current.searchQuery == snapshot.searchQuery && current.sortOption == snapshot.sortOption) {
                    current.copy(filteredFiles = sorted)
                } else {
                    current
                }
            }
        }
    }

    private fun applyFilterAndSort(list: List<FileItem>, query: String, sort: SortOption): List<FileItem> {
        val filtered = if (query.isBlank()) list else {
            list.filter { it.name.contains(query, ignoreCase = true) }
        }

        val dirs = filtered.filter { it.isDirectory }
        val nonDirs = filtered.filter { !it.isDirectory }

        val sortComparator: Comparator<FileItem> = when (sort) {
            SortOption.TIME_DESC -> compareByDescending { it.lastModified }
            SortOption.TIME_ASC -> compareBy { it.lastModified }
            SortOption.SIZE_DESC -> compareByDescending { it.size }
            SortOption.SIZE_ASC -> compareBy { it.size }
            SortOption.NAME_ASC -> compareBy { it.name.lowercase(Locale.ROOT) }
            SortOption.NAME_DESC -> compareByDescending { it.name.lowercase(Locale.ROOT) }
        }

        return dirs.sortedWith(sortComparator) + nonDirs.sortedWith(sortComparator)
    }

    fun toggleSelection(path: String) {
        val currentSet = _uiState.value.selectedFilePaths.toMutableSet()
        if (currentSet.contains(path)) {
            currentSet.remove(path)
        } else {
            currentSet.add(path)
        }
        _uiState.update {
            it.copy(
                selectedFilePaths = currentSet,
                isSelectionMode = currentSet.isNotEmpty()
            )
        }
    }

    fun selectAll() {
        val allPaths = _uiState.value.filteredFiles.map { it.path }.toSet()
        _uiState.update {
            it.copy(
                selectedFilePaths = allPaths,
                isSelectionMode = true
            )
        }
    }

    fun clearSelection() {
        _uiState.update {
            it.copy(
                selectedFilePaths = emptySet(),
                isSelectionMode = false
            )
        }
    }

    fun copySelected() {
        val selected = buildSelectedClipboardEntries()
        _uiState.update {
            it.copy(
                clipboardAction = ClipboardAction.COPY,
                clipboardEntries = selected,
                isSelectionMode = false,
                selectedFilePaths = emptySet()
            )
        }
    }

    fun cutSelected() {
        val selected = buildSelectedClipboardEntries()
        _uiState.update {
            it.copy(
                clipboardAction = ClipboardAction.CUT,
                clipboardEntries = selected,
                isSelectionMode = false,
                selectedFilePaths = emptySet()
            )
        }
    }

    fun clearClipboard() {
        _uiState.update {
            it.copy(
                clipboardAction = null,
                clipboardEntries = emptyList()
            )
        }
    }

    private fun buildSelectedClipboardEntries(): List<ClipboardEntry> {
        val selectedPaths = _uiState.value.selectedFilePaths
        val byPath = _uiState.value.files.associateBy { it.path }
        return selectedPaths.mapNotNull { path ->
            val item = byPath[path]
            if (_uiState.value.isSafMode || path.startsWith("content://")) {
                val uri = item?.uri ?: runCatching { Uri.parse(path) }.getOrNull() ?: return@mapNotNull null
                ClipboardEntry(
                    file = null,
                    uri = uri,
                    name = item?.name ?: "file",
                    mimeType = item?.mimeType ?: "*/*",
                    isDirectory = item?.isDirectory == true
                )
            } else {
                val file = File(path)
                ClipboardEntry(
                    file = file,
                    uri = Uri.fromFile(file),
                    name = file.name,
                    mimeType = item?.mimeType ?: FileUtils.getMimeType(file),
                    isDirectory = file.isDirectory
                )
            }
        }
    }

    fun pasteClipboard(onComplete: (Int) -> Unit) {
        val action = _uiState.value.clipboardAction ?: return
        val entries = _uiState.value.clipboardEntries
        if (entries.isEmpty()) return

        val ctx = getApplication<Application>()

        if (_uiState.value.isSafMode) {
            val targetDoc = safDocStack.lastOrNull() ?: return
            viewModelScope.launch(Dispatchers.IO) {
                var successCount = 0
                if (targetDoc.exists()) {
                    for (entry in entries) {
                        if (entry.isDirectory) continue
                        val targetFileDoc = targetDoc.createFile(entry.mimeType, entry.name) ?: continue
                        val copied = try {
                            val input = if (entry.file != null && entry.file.exists()) {
                                entry.file.inputStream()
                            } else if (entry.uri != null) {
                                ctx.contentResolver.openInputStream(entry.uri)
                            } else null

                            if (input != null) {
                                input.use { inStream ->
                                    ctx.contentResolver.openOutputStream(targetFileDoc.uri)?.use { outStream ->
                                        inStream.copyTo(outStream)
                                    }
                                }
                                true
                            } else false
                        } catch (_: Exception) {
                            false
                        }
                        if (copied) {
                            successCount++
                            if (action == ClipboardAction.CUT) {
                                entry.file?.let { FileUtils.deleteFileOrDirectory(it) }
                                    ?: entry.uri?.let { uri ->
                                        (currentSafChildrenByPath[uri.toString()] ?: DocumentFile.fromSingleUri(ctx, uri))?.delete()
                                    }
                            }
                        } else {
                            targetFileDoc.delete()
                        }
                    }
                }
                clearClipboard()
                loadSafCurrentTop()
                withContext(Dispatchers.Main) {
                    onComplete(successCount)
                }
            }
            return
        }

        val targetDir = File(_uiState.value.currentPath)
        if (!targetDir.exists() || !targetDir.isDirectory) return

        viewModelScope.launch(Dispatchers.IO) {
            var successCount = 0
            for (entry in entries) {
                val srcFile = entry.file
                if (srcFile != null && srcFile.exists()) {
                    val result = if (action == ClipboardAction.COPY) {
                        FileUtils.copyFile(ctx, srcFile, targetDir)
                    } else {
                        FileUtils.moveFile(ctx, srcFile, targetDir)
                    }
                    if (result != null) successCount++
                } else if (entry.uri != null && !entry.isDirectory) {
                    var dest = File(targetDir, entry.name)
                    if (dest.exists()) {
                        val base = entry.name.substringBeforeLast('.')
                        val ext = entry.name.substringAfterLast('.', "")
                        val suffix = if (ext.isNotEmpty() && ext != entry.name) ".$ext" else ""
                        dest = File(targetDir, "${base}_${System.currentTimeMillis()}$suffix")
                    }
                    val ok = try {
                        ctx.contentResolver.openInputStream(entry.uri)?.use { inStream ->
                            dest.outputStream().use { outStream ->
                                inStream.copyTo(outStream)
                            }
                        }
                        dest.exists()
                    } catch (_: Exception) {
                        false
                    }
                    if (ok) {
                        successCount++
                        if (action == ClipboardAction.CUT) {
                            DocumentFile.fromSingleUri(ctx, entry.uri)?.delete()
                        }
                    }
                }
            }
            clearClipboard()
            loadCurrentDirectory(targetDir)
            withContext(Dispatchers.Main) {
                onComplete(successCount)
            }
        }
    }

    fun deleteSelectedFiles(onComplete: (Int) -> Unit) {
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val paths = _uiState.value.selectedFilePaths
            var deletedCount = 0
            if (_uiState.value.isSafMode) {
                paths.forEach { path ->
                    val doc = currentSafChildrenByPath[path]
                        ?: runCatching { Uri.parse(path) }.getOrNull()?.let { DocumentFile.fromSingleUri(ctx, it) }
                    if (doc?.delete() == true) {
                        deletedCount++
                    }
                }
                loadSafCurrentTop()
            } else {
                paths.forEach { path ->
                    if (FileUtils.deleteFileOrDirectory(File(path))) {
                        deletedCount++
                    }
                }
                val currentDir = File(_uiState.value.currentPath)
                loadCurrentDirectory(currentDir)
            }
            withContext(Dispatchers.Main) {
                onComplete(deletedCount)
            }
        }
    }

    fun deleteSingleItem(item: FileItem, onComplete: (Boolean) -> Unit) {
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            if (_uiState.value.isSafMode || item.path.startsWith("content://")) {
                val doc = currentSafChildrenByPath[item.path]
                    ?: (item.uri ?: runCatching { Uri.parse(item.path) }.getOrNull())?.let { DocumentFile.fromSingleUri(ctx, it) }
                val ok = doc?.delete() == true
                loadSafCurrentTop()
                withContext(Dispatchers.Main) { onComplete(ok) }
            } else {
                val success = FileUtils.deleteFileOrDirectory(File(item.path))
                val currentDir = File(_uiState.value.currentPath)
                loadCurrentDirectory(currentDir)
                withContext(Dispatchers.Main) { onComplete(success) }
            }
        }
    }

    fun renameItem(item: FileItem, newName: String, onResult: (Boolean, String?) -> Unit) {
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            if (_uiState.value.isSafMode || item.path.startsWith("content://")) {
                val doc = currentSafChildrenByPath[item.path]
                    ?: (item.uri ?: runCatching { Uri.parse(item.path) }.getOrNull())?.let { DocumentFile.fromSingleUri(ctx, it) }
                val ok = doc?.renameTo(newName.trim()) == true
                if (ok) {
                    loadSafCurrentTop()
                    withContext(Dispatchers.Main) { onResult(true, null) }
                } else {
                    withContext(Dispatchers.Main) { onResult(false, "外挂存储重命名失败") }
                }
                return@launch
            }

            val file = File(item.path)
            val safeName = FileUtils.resolveSafeNewFileName(file, newName)
            val parent = file.parentFile
            val targetFile = if (parent != null) File(parent, safeName) else null

            val resultFile: File? = if (file.exists()) {
                FileUtils.renameFile(ctx, file, safeName)
            } else if (targetFile != null && targetFile.exists()) {
                targetFile
            } else {
                null
            }

            if (resultFile != null) {
                val currentDir = File(_uiState.value.currentPath)
                loadCurrentDirectory(currentDir)
                withContext(Dispatchers.Main) {
                    onResult(true, null)
                }
            } else {
                withContext(Dispatchers.Main) {
                    onResult(false, "重命名失败，同名文件或文件夹已存在")
                }
            }
        }
    }

    fun createNewFolder(folderName: String, onResult: (Boolean, String?) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val trimmed = folderName.trim()
            if (trimmed.isBlank()) {
                withContext(Dispatchers.Main) { onResult(false, "文件夹名称不能为空") }
                return@launch
            }

            if (_uiState.value.isSafMode) {
                val dirDoc = safDocStack.lastOrNull()
                val createdDoc = dirDoc?.createDirectory(trimmed)
                if (createdDoc != null) {
                    loadSafCurrentTop()
                    withContext(Dispatchers.Main) { onResult(true, null) }
                } else {
                    withContext(Dispatchers.Main) { onResult(false, "在外挂存储中创建文件夹失败") }
                }
                return@launch
            }

            val currentDir = File(_uiState.value.currentPath)
            val newDir = File(currentDir, trimmed)
            if (newDir.exists()) {
                withContext(Dispatchers.Main) { onResult(false, "同名文件夹已存在") }
                return@launch
            }
            val created = newDir.mkdirs()
            if (created) {
                loadCurrentDirectory(currentDir)
                withContext(Dispatchers.Main) { onResult(true, null) }
            } else {
                withContext(Dispatchers.Main) { onResult(false, "创建文件夹失败") }
            }
        }
    }

    fun getSelectedFiles(): List<File> {
        return _uiState.value.selectedFilePaths
            .filterNot { it.startsWith("content://") }
            .map { File(it) }
    }

    private fun buildBreadcrumbs(dir: File): List<ExplorerBreadcrumb> {
        val rootPath = currentVolumeRootDir.absolutePath
        val dirPath = dir.absolutePath

        if (dirPath == rootPath) {
            return listOf(ExplorerBreadcrumb(currentVolumeLabel, rootPath))
        }

        val relative = if (dirPath.startsWith(rootPath)) {
            dirPath.removePrefix(rootPath).trim('/', '\\')
        } else {
            dirPath.trim('/', '\\')
        }

        val segments = relative.split('/', '\\').filter { it.isNotBlank() }
        val list = mutableListOf(ExplorerBreadcrumb(currentVolumeLabel, rootPath))

        var curPath = rootPath
        for (seg in segments) {
            curPath = "$curPath/$seg"
            list.add(ExplorerBreadcrumb(seg, curPath))
        }
        return list
    }
}
