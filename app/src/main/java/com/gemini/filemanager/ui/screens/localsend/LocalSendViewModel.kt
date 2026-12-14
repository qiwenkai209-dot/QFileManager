package com.gemini.filemanager.ui.screens.localsend

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gemini.filemanager.core.localsend.LocalSendManager
import com.gemini.filemanager.data.model.DiscoveredDevice
import com.gemini.filemanager.data.model.TransferItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class LocalSendViewModel(application: Application) : AndroidViewModel(application) {

    val discoveredDevices: StateFlow<List<DiscoveredDevice>> = LocalSendManager.discoveredDevices
    val transfers: StateFlow<List<TransferItem>> = LocalSendManager.transfers

    private val _pendingFilesToSend = MutableStateFlow<List<File>>(emptyList())
    val pendingFilesToSend: StateFlow<List<File>> = _pendingFilesToSend.asStateFlow()

    private val _isSubnetScanning = MutableStateFlow(false)
    val isSubnetScanning: StateFlow<Boolean> = _isSubnetScanning.asStateFlow()

    private val _subnetScanProgress = MutableStateFlow(0f)
    val subnetScanProgress: StateFlow<Float> = _subnetScanProgress.asStateFlow()

    val isServiceRunning: StateFlow<Boolean> = LocalSendManager.isServiceRunning

    val localIp: String
        get() = LocalSendManager.getLocalIp()

    fun startService() {
        LocalSendManager.start(getApplication())
    }

    fun stopService() {
        _isSubnetScanning.value = false
        LocalSendManager.stop()
    }

    fun setPendingFiles(files: List<File>) {
        _pendingFilesToSend.value = files
    }

    fun resolveAndAddSelectedUris(uris: List<Uri>, onDone: (Int) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val resolved = uris.mapNotNull { uri -> resolveUriToFile(ctx, uri) }
            withContext(Dispatchers.Main) {
                if (resolved.isNotEmpty()) {
                    _pendingFilesToSend.value = resolved
                }
                onDone(resolved.size)
            }
        }
    }

    private fun resolveUriToFile(ctx: Application, uri: Uri): File? {
        if ("file".equals(uri.scheme, ignoreCase = true)) {
            return uri.path?.let { File(it) }?.takeIf { it.exists() && it.isFile }
        }
        if ("content".equals(uri.scheme, ignoreCase = true)) {
            return try {
                var displayName = "localsend_${System.currentTimeMillis()}"
                ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) {
                            cursor.getString(idx)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                        }
                    }
                }
                val safeName = displayName.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                val dir = File(ctx.cacheDir, "localsend_pick").apply { if (!exists()) mkdirs() }
                val target = File(dir, safeName)
                ctx.contentResolver.openInputStream(uri)?.use { input ->
                    target.outputStream().buffered(64 * 1024).use { output ->
                        input.copyTo(output, 64 * 1024)
                    }
                }
                target.takeIf { it.exists() && it.isFile }
            } catch (_: Exception) {
                null
            }
        }
        return null
    }

    fun rescan() {
        _isSubnetScanning.value = true
        _subnetScanProgress.value = 0f
        LocalSendManager.rescan()
        LocalSendManager.scanSubnet { current, total ->
            _subnetScanProgress.value = current.toFloat() / total
            if (current >= total) {
                _isSubnetScanning.value = false
            }
        }
    }

    fun manualConnectIp(ip: String, onResult: (Boolean) -> Unit) {
        LocalSendManager.addDeviceByIp(ip) { success ->
            onResult(success)
        }
    }

    fun sendToDevice(target: DiscoveredDevice) {
        val files = _pendingFilesToSend.value
        if (files.isNotEmpty()) {
            LocalSendManager.sendFilesTo(target, files)
            _pendingFilesToSend.value = emptyList() // 清空待发送
        }
    }
}
