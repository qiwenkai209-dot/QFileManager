package com.gemini.filemanager.core.file

import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.gemini.filemanager.data.model.FileCategory
import com.gemini.filemanager.data.model.FileItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

object FileScanner {

    data class StorageStats(
        val totalBytes: Long,
        val availableBytes: Long,
        val categorySizes: Map<FileCategory, Long> = emptyMap(),
        val categoryCounts: Map<FileCategory, Int> = emptyMap()
    )

    fun getStorageOverview(): StorageStats {
        val root = Environment.getExternalStorageDirectory()
        val totalBytes = root.totalSpace
        val freeBytes = root.freeSpace
        return StorageStats(
            totalBytes = totalBytes,
            availableBytes = freeBytes
        )
    }

    suspend fun scanCategory(context: Context, category: FileCategory): List<FileItem> {
        return scanCategoryProgressive(context, category, null)
    }

    suspend fun scanCategoryProgressive(
        context: Context,
        category: FileCategory,
        onBatch: ((List<FileItem>) -> Unit)? = null
    ): List<FileItem> = withContext(Dispatchers.IO) {
        val results = mutableListOf<FileItem>()
        when (category) {
            FileCategory.IMAGE -> results.addAll(scanMediaStore(context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, FileCategory.IMAGE, onBatch))
            FileCategory.AUDIO -> results.addAll(scanMediaStore(context, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, FileCategory.AUDIO, onBatch))
            FileCategory.VIDEO -> results.addAll(scanMediaStore(context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, FileCategory.VIDEO, onBatch))
            FileCategory.DOCUMENT, FileCategory.APK, FileCategory.ARCHIVE, FileCategory.M3U8, FileCategory.OTHER -> {
                results.addAll(scanFileSystemForCategory(context, category, onBatch))
            }
        }
        val sorted = results.sortedByDescending { it.lastModified }
        sorted
    }

    private suspend fun scanMediaStore(
        context: Context,
        uri: Uri,
        category: FileCategory,
        onBatch: ((List<FileItem>) -> Unit)? = null
    ): List<FileItem> {
        val list = mutableListOf<FileItem>()
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.MIME_TYPE
        )

        try {
            val cursor: Cursor? = context.contentResolver.query(
                uri,
                projection,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )

            cursor?.use {
                val idCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val dataCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
                val nameCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val dateCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                val mimeCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)

                var count = 0
                var lastEmitMs = System.currentTimeMillis()
                while (it.moveToNext()) {
                    if (count % 64 == 0) {
                        currentCoroutineContext().ensureActive()
                    }
                    val id = it.getLong(idCol)
                    val path = it.getString(dataCol) ?: continue
                    val rawName = it.getString(nameCol)
                    val name = if (!rawName.isNullOrBlank()) rawName else path.substringAfterLast('/')
                    val msSize = it.getLong(sizeCol)
                    val msDate = it.getLong(dateCol)

                    // 仅当 MediaStore 缺少有效大小或修改时间时才回退 File stat()，消除海量文件逐个 stat() 卡顿
                    var fileSize = msSize
                    var actualModified = if (msDate > 0L) msDate * 1000L else 0L
                    if (fileSize <= 0L || actualModified <= 0L) {
                        val physicalFile = File(path)
                        if (fileSize <= 0L && physicalFile.exists()) {
                            fileSize = physicalFile.length()
                        }
                        if (actualModified <= 0L && physicalFile.exists()) {
                            actualModified = physicalFile.lastModified()
                        }
                    }

                    val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    val mime = it.getString(mimeCol) ?: "*/*"
                    val contentUri = ContentUris.withAppendedId(uri, id)

                    list.add(
                        FileItem(
                            path = path,
                            name = name,
                            size = fileSize,
                            lastModified = actualModified,
                            mimeType = mime,
                            extension = ext,
                            category = category,
                            uri = contentUri
                        )
                    )
                    count++
                    if (onBatch != null) {
                        val now = System.currentTimeMillis()
                        if (count == 40 || (count % 200 == 0 && now - lastEmitMs >= 180L)) {
                            lastEmitMs = now
                            onBatch(list.toList())
                        }
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return list
    }

    private val KNOWN_NON_OTHER_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "webp", "gif", "bmp", "svg", "heic", "raw",
        "mp3", "wav", "flac", "aac", "ogg", "m4a", "wma", "ape", "opus", "alac", "aiff", "dsf",
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "epub", "md", "csv", "log",
        "mp4", "mkv", "avi", "mov", "wmv", "flv", "webm", "ts", "m4v", "3gp", "3g2", "mpg", "mpeg", "vob", "m2ts", "mts", "rmvb", "rm", "asf", "ogv",
        "apk", "apks", "xapk",
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz",
        "m3u8"
    )

    private suspend fun scanFileSystemForCategory(
        context: Context,
        category: FileCategory,
        onBatch: ((List<FileItem>) -> Unit)? = null
    ): List<FileItem> {
        val list = mutableListOf<FileItem>()
        val root = Environment.getExternalStorageDirectory()
        val targetExtensions = when (category) {
            FileCategory.APK -> setOf("apk", "apks", "xapk")
            FileCategory.ARCHIVE -> setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz")
            FileCategory.DOCUMENT -> setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "epub", "md", "csv")
            FileCategory.M3U8 -> setOf("m3u8")
            else -> emptySet()
        }

        val lastEmitMs = longArrayOf(System.currentTimeMillis())
        scanDirRecursively(root, targetExtensions, list, context, category, lastEmitMs = lastEmitMs, onBatch = onBatch)
        return list
    }

    private suspend fun scanDirRecursively(
        dir: File,
        targetExtensions: Set<String>,
        results: MutableList<FileItem>,
        context: Context,
        category: FileCategory,
        depth: Int = 0,
        lastEmitMs: LongArray = longArrayOf(0L),
        onBatch: ((List<FileItem>) -> Unit)? = null
    ) {
        if (depth > 6) return // 深度保护
        currentCoroutineContext().ensureActive()
        val files = dir.listFiles() ?: return

        for (file in files) {
            if (file.isDirectory) {
                // 跳过隐藏目录以及 Android 11+ 受限的系统应用私有目录
                val name = file.name
                val isRestrictedAndroidSubdir = Build.VERSION.SDK_INT >= 30 &&
                    dir.name.equals("Android", ignoreCase = true) &&
                    (name.equals("data", ignoreCase = true) || name.equals("obb", ignoreCase = true))
                if (name.startsWith(".") || isRestrictedAndroidSubdir) {
                    continue
                }
                scanDirRecursively(file, targetExtensions, results, context, category, depth + 1, lastEmitMs, onBatch)
            } else {
                val ext = file.extension.lowercase(Locale.ROOT)
                val isMatch = if (category == FileCategory.OTHER) {
                    !KNOWN_NON_OTHER_EXTENSIONS.contains(ext)
                } else {
                    targetExtensions.contains(ext)
                }

                if (isMatch) {
                    var appName: String? = null
                    var pkg: String? = null
                    var ver: String? = null

                    if (category == FileCategory.APK) {
                        val apkInfo = ApkParser.parseApk(context, file)
                        appName = apkInfo?.appName
                        pkg = apkInfo?.packageName
                        ver = apkInfo?.versionName
                    }

                    results.add(
                        FileItem(
                            path = file.absolutePath,
                            name = file.name,
                            size = file.length(),
                            lastModified = file.lastModified(),
                            mimeType = FileUtils.getMimeType(file),
                            extension = ext,
                            category = category,
                            appName = appName,
                            packageName = pkg,
                            versionName = ver
                        )
                    )
                    if (onBatch != null) {
                        val now = System.currentTimeMillis()
                        if (results.size == 20 || (results.size % 60 == 0 && now - lastEmitMs[0] >= 180L)) {
                            lastEmitMs[0] = now
                            onBatch(results.toList())
                        }
                    }
                }
            }
        }
    }
}
