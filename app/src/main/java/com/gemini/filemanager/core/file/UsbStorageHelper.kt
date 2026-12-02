package com.gemini.filemanager.core.file

import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.util.Locale

data class ExternalStorageDevice(
    val id: String,
    val label: String,
    val isPrimary: Boolean,
    val isRemovable: Boolean,
    val directFilePath: String? = null,
    val canReadDirectFile: Boolean = false,
    val safTreeUri: Uri? = null,
    val uuid: String? = null,
    val totalBytes: Long = 0L,
    val availableBytes: Long = 0L,
    val storageVolume: StorageVolume? = null
) {
    val hasAccess: Boolean
        get() = canReadDirectFile || safTreeUri != null
}

data class RawUsbMassStorageInfo(
    val deviceName: String,
    val displayName: String,
    val vendorId: Int,
    val productId: Int
)

object UsbStorageHelper {

    private const val PREFS_NAME = "usb_storage_prefs"
    private const val KEY_SAF_LABELS = "saf_labels_json"

    fun discoverStorageDevices(context: Context): List<ExternalStorageDevice> {
        val result = mutableListOf<ExternalStorageDevice>()
        val seenPaths = mutableSetOf<String>()
        val matchedSafUris = mutableSetOf<String>()

        // 1. 手机内部主存储
        val primaryDir = Environment.getExternalStorageDirectory()
        val primaryStats = readStatFs(primaryDir)
        seenPaths.add(primaryDir.absolutePath)
        result.add(
            ExternalStorageDevice(
                id = "primary",
                label = "手机内部存储",
                isPrimary = true,
                isRemovable = false,
                directFilePath = primaryDir.absolutePath,
                canReadDirectFile = primaryDir.exists() && primaryDir.isDirectory && primaryDir.listFiles() != null,
                totalBytes = primaryStats.first,
                availableBytes = primaryStats.second
            )
        )

        // 读取已持久化的 SAF 目录授权
        val persistedUris = runCatching {
            context.contentResolver.persistedUriPermissions
                .filter { it.isReadPermission }
                .map { it.uri }
        }.getOrDefault(emptyList())

        // 2. 通过系统 StorageManager 枚举所有存储卷（含 OTG U盘 / TF卡）
        val storageManager = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
        val systemVolumes = runCatching { storageManager?.storageVolumes.orEmpty() }.getOrDefault(emptyList())

        for (vol in systemVolumes) {
            if (vol.isPrimary) continue
            val state = vol.state
            if (state != Environment.MEDIA_MOUNTED && state != Environment.MEDIA_MOUNTED_READ_ONLY) {
                continue
            }

            val dir = resolveVolumeDirectory(vol)
            val path = dir?.absolutePath
            if (path != null && !seenPaths.add(path)) {
                continue
            }

            val uuid = vol.uuid
            val canDirect = dir != null && dir.exists() && dir.isDirectory && dir.listFiles() != null
            val matchedSaf = findMatchingSafUri(persistedUris, uuid)
            if (matchedSaf != null) {
                matchedSafUris.add(matchedSaf.toString())
            }

            val stats = if (dir != null) readStatFs(dir) else (0L to 0L)
            val desc = runCatching { vol.getDescription(context) }.getOrNull()?.takeIf { it.isNotBlank() }
            val label = buildVolumeLabel(desc, uuid, path)

            result.add(
                ExternalStorageDevice(
                    id = "vol_${uuid ?: path ?: vol.hashCode()}",
                    label = label,
                    isPrimary = false,
                    isRemovable = vol.isRemovable,
                    directFilePath = path,
                    canReadDirectFile = canDirect,
                    safTreeUri = matchedSaf,
                    uuid = uuid,
                    totalBytes = stats.first,
                    availableBytes = stats.second,
                    storageVolume = vol
                )
            )
        }

        // 3. 兜底扫描 getExternalFilesDirs 与常见挂载点，防止部分定制 ROM 未在 storageVolumes 返回目录
        val candidateRoots = linkedSetOf<File>()
        runCatching {
            context.getExternalFilesDirs(null).forEach { extDir ->
                if (extDir != null) {
                    // /storage/<UUID>/Android/data/<pkg>/files -> 向上 4 级得到 /storage/<UUID>
                    val rootCandidate = extDir.parentFile?.parentFile?.parentFile?.parentFile
                    if (rootCandidate != null && rootCandidate.exists() && rootCandidate.isDirectory) {
                        candidateRoots.add(rootCandidate)
                    }
                }
            }
        }

        listOf("/storage", "/mnt/media_rw", "/mnt/usb_storage", "/mnt/usbdisk", "/mnt/usb").forEach { basePath ->
            val baseDir = File(basePath)
            if (baseDir.exists() && baseDir.isDirectory) {
                baseDir.listFiles()?.forEach { child ->
                    val name = child.name.lowercase(Locale.ROOT)
                    if (child.isDirectory && name != "emulated" && name != "self" && name != "enc_emulated") {
                        candidateRoots.add(child)
                    }
                }
            }
        }

        for (candidate in candidateRoots) {
            val abs = candidate.absolutePath
            if (seenPaths.contains(abs)) continue
            if (abs.startsWith(primaryDir.absolutePath)) continue
            val readable = runCatching { candidate.listFiles() != null }.getOrDefault(false)
            if (!readable) continue

            seenPaths.add(abs)
            val uuid = candidate.name
            val matchedSaf = findMatchingSafUri(persistedUris, uuid)
            if (matchedSaf != null) {
                matchedSafUris.add(matchedSaf.toString())
            }
            val stats = readStatFs(candidate)
            result.add(
                ExternalStorageDevice(
                    id = "path_$abs",
                    label = buildVolumeLabel(null, uuid, abs),
                    isPrimary = false,
                    isRemovable = true,
                    directFilePath = abs,
                    canReadDirectFile = true,
                    safTreeUri = matchedSaf,
                    uuid = uuid,
                    totalBytes = stats.first,
                    availableBytes = stats.second
                )
            )
        }

        // 4. 追加已经通过 SAF 授权、且当前处于连接可访问状态的外部 USB 目录
        for (uri in persistedUris) {
            if (matchedSafUris.contains(uri.toString())) continue
            val doc = runCatching { DocumentFile.fromTreeUri(context, uri) }.getOrNull()
            if (doc != null && doc.exists() && doc.canRead()) {
                val docName = doc.name?.takeIf { it.isNotBlank() }
                    ?: extractSafLabel(uri)
                    ?: "外挂 USB 存储"
                result.add(
                    ExternalStorageDevice(
                        id = "saf_${uri}",
                        label = if (docName.contains("U盘", true) || docName.contains("USB", true)) {
                            docName
                        } else {
                            "U盘 · $docName"
                        },
                        isPrimary = false,
                        isRemovable = true,
                        directFilePath = null,
                        canReadDirectFile = false,
                        safTreeUri = uri,
                        uuid = extractUuidFromSafUri(uri)
                    )
                )
            }
        }

        return result
    }

    /**
     * 检测通过 USB Host API 接入的大容量存储设备（U盘/读卡器）
     */
    fun discoverRawUsbMassStorage(context: Context): List<RawUsbMassStorageInfo> {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return emptyList()
        val list = mutableListOf<RawUsbMassStorageInfo>()
        runCatching {
            for (device in usbManager.deviceList.values) {
                var isMassStorage = device.deviceClass == UsbConstants.USB_CLASS_MASS_STORAGE
                if (!isMassStorage) {
                    for (i in 0 until device.interfaceCount) {
                        if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE) {
                            isMassStorage = true
                            break
                        }
                    }
                }
                if (isMassStorage) {
                    val product = device.productName?.takeIf { it.isNotBlank() }
                    val manufacturer = device.manufacturerName?.takeIf { it.isNotBlank() }
                    val name = listOfNotNull(manufacturer, product).joinToString(" ").ifBlank {
                        "USB 大容量存储设备 (${device.vendorId}:${device.productId})"
                    }
                    list.add(
                        RawUsbMassStorageInfo(
                            deviceName = device.deviceName,
                            displayName = name,
                            vendorId = device.vendorId,
                            productId = device.productId
                        )
                    )
                }
            }
        }
        return list
    }

    fun buildOpenDocumentTreeIntent(volume: StorageVolume?): Intent {
        if (volume != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                return volume.createOpenDocumentTreeIntent()
            }
        }
        return Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
        }
    }

    fun persistSafUriPermission(context: Context, uri: Uri): Boolean {
        return try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            context.contentResolver.takePersistableUriPermission(uri, flags)
            true
        } catch (_: Exception) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun resolveVolumeDirectory(volume: StorageVolume): File? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { volume.directory }.getOrNull()?.let { return it }
        }
        runCatching {
            val method = volume.javaClass.getMethod("getPathFile")
            (method.invoke(volume) as? File)?.let { return it }
        }
        runCatching {
            val method = volume.javaClass.getMethod("getPath")
            val path = method.invoke(volume) as? String
            if (!path.isNullOrBlank()) return File(path)
        }
        return null
    }

    private fun readStatFs(dir: File): Pair<Long, Long> {
        return try {
            if (!dir.exists()) return 0L to 0L
            val stat = StatFs(dir.absolutePath)
            stat.totalBytes to stat.availableBytes
        } catch (_: Exception) {
            0L to 0L
        }
    }

    private fun findMatchingSafUri(persistedUris: List<Uri>, uuid: String?): Uri? {
        if (uuid.isNullOrBlank()) return null
        return persistedUris.firstOrNull { uri ->
            val extracted = extractUuidFromSafUri(uri)
            extracted != null && extracted.equals(uuid, ignoreCase = true)
        }
    }

    private fun extractUuidFromSafUri(uri: Uri): String? {
        return runCatching {
            val treeId = DocumentsContract.getTreeDocumentId(uri)
            val colonIdx = treeId.indexOf(':')
            val rawRoot = if (colonIdx >= 0) treeId.substring(0, colonIdx) else treeId
            rawRoot.takeIf { it.isNotBlank() && !it.equals("primary", ignoreCase = true) }
        }.getOrNull()
    }

    private fun extractSafLabel(uri: Uri): String? {
        return runCatching {
            val treeId = DocumentsContract.getTreeDocumentId(uri)
            treeId.trimEnd(':').takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun buildVolumeLabel(desc: String?, uuid: String?, path: String?): String {
        val base = when {
            !desc.isNullOrBlank() -> desc
            !uuid.isNullOrBlank() -> "外挂存储 ($uuid)"
            !path.isNullOrBlank() -> File(path).name.ifBlank { "外挂存储" }
            else -> "外挂 U 盘"
        }
        return if (base.contains("U盘", true) || base.contains("USB", true) || base.contains("外挂", true)) {
            base
        } else {
            "外挂设备 · $base"
        }
    }
}

