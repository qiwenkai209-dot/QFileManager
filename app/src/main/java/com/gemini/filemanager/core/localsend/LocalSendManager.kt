package com.gemini.filemanager.core.localsend

import android.content.Context
import android.os.Build
import com.gemini.filemanager.core.background.AppBackgroundKeepAliveManager
import com.gemini.filemanager.data.model.DiscoveredDevice
import com.gemini.filemanager.data.model.TransferDirection
import com.gemini.filemanager.data.model.TransferItem
import com.gemini.filemanager.data.model.TransferStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

object LocalSendManager {

    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val lifecycleLock = Any()

    @Volatile
    private var isRunning = false
    @Volatile
    private var appContext: Context? = null

    private val _isServiceRunning = MutableStateFlow(false)
    val isServiceRunning = _isServiceRunning.asStateFlow()

    private val _discoveredDevices = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    val discoveredDevices = _discoveredDevices.asStateFlow()

    private val _transfers = MutableStateFlow<List<TransferItem>>(emptyList())
    val transfers = _transfers.asStateFlow()

    private var discovery: LocalSendDiscovery? = null
    private var server: LocalSendServer? = null
    private var client: LocalSendClient? = null

    val myAlias = "${Build.BRAND} ${Build.MODEL}".trim()
    private var _myFingerprint: String = ""
    val myFingerprint: String get() = _myFingerprint

    fun init(context: Context) {
        start(context)
    }

    fun start(context: Context) {
        val appCtx = context.applicationContext
        synchronized(lifecycleLock) {
            appContext = appCtx
            if (isRunning) return

            if (_myFingerprint.isBlank()) {
                val prefs = appCtx.getSharedPreferences("localsend_prefs", Context.MODE_PRIVATE)
                _myFingerprint = prefs.getString("device_fingerprint", null) ?: run {
                    val newFp = UUID.randomUUID().toString()
                    prefs.edit().putString("device_fingerprint", newFp).apply()
                    newFp
                }
            }

            // 每次启动新建干净的发现/传输局部作用域的子任务管理
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

            val newDiscovery = LocalSendDiscovery(
                context = appCtx,
                scope = scope,
                myAlias = myAlias,
                myFingerprint = myFingerprint,
                onDeviceFound = { device ->
                    _discoveredDevices.update { list ->
                        val filtered = list.filter { it.device.fingerprint != device.device.fingerprint }
                        filtered + device
                    }
                }
            )

            val newServer = LocalSendServer(
                context = appCtx,
                myAlias = myAlias,
                myFingerprint = myFingerprint,
                onDeviceDiscovered = { device ->
                    _discoveredDevices.update { list ->
                        val filtered = list.filter { it.device.fingerprint != device.device.fingerprint }
                        filtered + device
                    }
                },
                onReceiveProgress = { fileName, progress, totalBytes ->
                    updateReceiveProgress(fileName, progress, totalBytes)
                },
                onFileReceived = { file ->
                    markReceiveCompleted(file)
                }
            )

            val newClient = LocalSendClient(myAlias, myFingerprint)

            discovery = newDiscovery
            server = newServer
            client = newClient

            try {
                // 使用 60 秒读取超时替代 NanoHTTPD 默认 5 秒超时，防止大文件或慢网络握手中断
                newServer.start(60_000, false)
            } catch (e: Exception) {
                e.printStackTrace()
                // 若 53317 端口短时残留占用，清理一次后重试启动
                try {
                    newServer.stop()
                    newServer.start(60_000, false)
                } catch (retryEx: Exception) {
                    retryEx.printStackTrace()
                }
            }

            try {
                newDiscovery.start()
            } catch (e: Exception) {
                e.printStackTrace()
            }

            isRunning = true
            _isServiceRunning.value = true
        }
    }

    fun stop() {
        synchronized(lifecycleLock) {
            if (!isRunning && server == null && discovery == null) return
            isRunning = false
            _isServiceRunning.value = false

            try {
                discovery?.stop()
            } catch (_: Exception) {
            }
            discovery = null

            try {
                server?.stop()
            } catch (_: Exception) {
            }
            server = null
            client = null

            _discoveredDevices.value = emptyList()
            appContext?.let { ctx ->
                AppBackgroundKeepAliveManager.releaseLease(ctx, "localsend_send")
                AppBackgroundKeepAliveManager.releaseLease(ctx, "localsend_recv")
            }
        }
    }

    fun rescan() {
        if (!isRunning) {
            appContext?.let { start(it) }
        }
        _discoveredDevices.value = emptyList()
        discovery?.sendAnnouncement()
        discovery?.scanLocalSubnet()
    }

    fun scanSubnet(onProgress: (Int, Int) -> Unit) {
        if (!isRunning) {
            appContext?.let { start(it) }
        }
        discovery?.scanLocalSubnet(onProgress)
    }

    fun addDeviceByIp(ip: String, onResult: (Boolean) -> Unit) {
        if (!isRunning) {
            appContext?.let { start(it) }
        }
        scope.launch(Dispatchers.IO) {
            val device = discovery?.pingDevice(ip.trim())
            withContext(Dispatchers.Main) {
                onResult(device != null)
            }
        }
    }

    fun getLocalIp(): String {
        return discovery?.getLocalIpAddress()
            ?: LocalSendDiscovery.findBestLanIpv4Address()
            ?: "未连接局域网"
    }

    fun sendFilesTo(target: DiscoveredDevice, files: List<File>) {
        if (!isRunning) {
            appContext?.let { start(it) }
        }
        val transferItems = files.map { file ->
            TransferItem(
                id = UUID.randomUUID().toString(),
                fileName = file.name,
                filePath = file.absolutePath,
                size = file.length(),
                direction = TransferDirection.SEND,
                remoteDevice = target.device.alias,
                status = TransferStatus.CONNECTING
            )
        }

        _transfers.update { it + transferItems }

        scope.launch(Dispatchers.IO) {
            val c = client ?: return@launch
            val ctx = appContext
            if (ctx != null) {
                AppBackgroundKeepAliveManager.acquireLease(ctx, "localsend_send", "LocalSend 发送文件")
            }
            try {
                val result = c.sendFiles(target, files) { fileName, prog, speed ->
                    _transfers.update { list ->
                        list.map { item ->
                            if (item.fileName == fileName && item.direction == TransferDirection.SEND) {
                                item.copy(
                                    progress = prog,
                                    speed = speed,
                                    status = if (prog >= 1.0f) TransferStatus.COMPLETED else TransferStatus.TRANSFERRING
                                )
                            } else item
                        }
                    }
                }

                if (!result.success) {
                    _transfers.update { list ->
                        list.map { item ->
                            if (files.any { it.name == item.fileName } && item.direction == TransferDirection.SEND && item.status != TransferStatus.COMPLETED) {
                                item.copy(
                                    status = TransferStatus.FAILED,
                                    errorMessage = result.errorMessage ?: "发送中断或对端拒绝"
                                )
                            } else item
                        }
                    }
                }
            } finally {
                if (ctx != null) {
                    AppBackgroundKeepAliveManager.releaseLease(ctx, "localsend_send")
                }
            }
        }
    }

    private fun updateReceiveProgress(fileName: String, progress: Float, totalBytes: Long) {
        _transfers.update { list ->
            val existing = list.find { it.fileName == fileName && it.direction == TransferDirection.RECEIVE }
            if (existing != null) {
                list.map {
                    if (it.id == existing.id) {
                        it.copy(
                            progress = progress,
                            status = if (progress >= 1f) TransferStatus.COMPLETED else TransferStatus.TRANSFERRING
                        )
                    } else it
                }
            } else {
                val newItem = TransferItem(
                    id = UUID.randomUUID().toString(),
                    fileName = fileName,
                    filePath = "",
                    size = totalBytes,
                    progress = progress,
                    direction = TransferDirection.RECEIVE,
                    remoteDevice = "附近设备",
                    status = TransferStatus.TRANSFERRING
                )
                list + newItem
            }
        }
    }

    private fun markReceiveCompleted(file: File) {
        _transfers.update { list ->
            list.map {
                if (it.fileName == file.name && it.direction == TransferDirection.RECEIVE) {
                    it.copy(
                        filePath = file.absolutePath,
                        progress = 1.0f,
                        status = TransferStatus.COMPLETED
                    )
                } else it
            }
        }
    }

    fun onDestroy() {
        stop()
    }
}
