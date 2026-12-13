package com.gemini.filemanager.core.bookmark

import android.app.DownloadManager
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.URLUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

data class WebDownloadTask(
    val id: String,
    val url: String,
    val fileName: String,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val status: WebDownloadStatus = WebDownloadStatus.DOWNLOADING,
    val localPath: String? = null,
    val errorMessage: String? = null
)

enum class WebDownloadStatus {
    DOWNLOADING,
    COMPLETED,
    FAILED
}

data class SniffedWebResource(
    val url: String,
    val title: String,
    val typeLabel: String
)

object WebDownloadHelper {

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val _tasks = MutableStateFlow<List<WebDownloadTask>>(emptyList())
    val tasks: StateFlow<List<WebDownloadTask>> = _tasks.asStateFlow()

    val SNIFF_MEDIA_LINKS_JS: String = """
        (function() {
            try {
                var results = [];
                var seen = {};
                function addItem(url, title, typeLabel) {
                    if (!url || typeof url !== 'string') return;
                    if (url.indexOf('http://') !== 0 && url.indexOf('https://') !== 0 && url.indexOf('data:image/') !== 0) return;
                    if (seen[url]) return;
                    seen[url] = true;
                    results.push({ url: url, title: (title || '').trim(), type: typeLabel });
                }
                document.querySelectorAll('video, audio').forEach(function(el) {
                    if (el.currentSrc) addItem(el.currentSrc, el.title || el.getAttribute('aria-label') || '媒体流', el.tagName === 'VIDEO' ? '视频' : '音频');
                    if (el.src) addItem(el.src, el.title || '媒体资源', el.tagName === 'VIDEO' ? '视频' : '音频');
                    el.querySelectorAll('source').forEach(function(s) {
                        if (s.src) addItem(s.src, el.title || '媒体源', el.tagName === 'VIDEO' ? '视频' : '音频');
                    });
                });
                var fileExts = /\.(mp4|mkv|webm|mov|m3u8|mp3|flac|wav|m4a|apk|zip|rar|7z|pdf|doc|docx|xls|xlsx|ppt|pptx|txt)(\?|$)/i;
                document.querySelectorAll('a[href]').forEach(function(a) {
                    var href = a.href || '';
                    if (fileExts.test(href) || a.hasAttribute('download')) {
                        addItem(href, a.innerText || a.getAttribute('download') || '网页文件', '文件链接');
                    }
                });
                document.querySelectorAll('img[src]').forEach(function(img) {
                    var w = img.naturalWidth || img.width || 0;
                    var h = img.naturalHeight || img.height || 0;
                    if (w >= 160 && h >= 160) {
                        addItem(img.src, img.alt || '网页图片', '图片');
                    }
                });
                return JSON.stringify(results.slice(0, 30));
            } catch (e) {
                return '[]';
            }
        })();
    """.trimIndent()

    fun getDownloadDirectory(): File {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "QFileManager"
        )
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun resolveSafeFileName(
        url: String,
        contentDisposition: String? = null,
        mimeType: String? = null,
        fallbackPrefix: String = "download"
    ): String {
        val guessed = runCatching {
            URLUtil.guessFileName(url, contentDisposition, mimeType)
        }.getOrNull()

        var clean = (guessed ?: "")
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
        if (clean.isBlank() || clean == "downloadfile.bin") {
            val hostPart = runCatching { Uri.parse(url).host }.getOrNull().orEmpty()
            val ext = when {
                mimeType?.contains("html", true) == true -> "html"
                mimeType?.contains("mp4", true) == true -> "mp4"
                mimeType?.contains("jpeg", true) == true || mimeType?.contains("jpg", true) == true -> "jpg"
                mimeType?.contains("png", true) == true -> "png"
                mimeType?.contains("apk", true) == true -> "apk"
                mimeType?.contains("pdf", true) == true -> "pdf"
                else -> ""
            }
            val base = hostPart.ifBlank { fallbackPrefix }.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            clean = if (ext.isNotEmpty()) "${base}_${System.currentTimeMillis()}.$ext" else "${base}_${System.currentTimeMillis()}"
        }
        return clean
    }

    private fun buildUniqueDestFile(dir: File, fileName: String): File {
        var dest = File(dir, fileName)
        if (!dest.exists()) return dest
        val base = fileName.substringBeforeLast('.', fileName)
        val ext = fileName.substringAfterLast('.', "")
        val suffix = if (ext.isNotEmpty() && ext != fileName) ".$ext" else ""
        var idx = 1
        while (dest.exists()) {
            dest = File(dir, "${base}_($idx)$suffix")
            idx++
        }
        return dest
    }

    suspend fun downloadInApp(
        context: Context,
        url: String,
        suggestedFileName: String? = null,
        contentDisposition: String? = null,
        mimeType: String? = null,
        userAgent: String? = null,
        refererUrl: String? = null
    ): WebDownloadTask {
        val appCtx = context.applicationContext
        val taskId = UUID.randomUUID().toString()
        val initialName = suggestedFileName?.takeIf { it.isNotBlank() }
            ?: resolveSafeFileName(url, contentDisposition, mimeType)

        val initialTask = WebDownloadTask(
            id = taskId,
            url = url,
            fileName = initialName,
            status = WebDownloadStatus.DOWNLOADING
        )
        _tasks.update { listOf(initialTask) + it.take(29) }

        return withContext(Dispatchers.IO) {
            try {
                val targetDir = getDownloadDirectory()

                // 兼容 data:image/png;base64,... 内嵌资源直接落盘保存
                if (url.startsWith("data:", ignoreCase = true)) {
                    val commaIdx = url.indexOf(',')
                    if (commaIdx <= 0) throw IllegalArgumentException("无效的数据地址")
                    val header = url.substring(5, commaIdx).lowercase(Locale.ROOT)
                    val payload = url.substring(commaIdx + 1)
                    val ext = when {
                        header.contains("png") -> "png"
                        header.contains("webp") -> "webp"
                        header.contains("gif") -> "gif"
                        header.contains("jpeg") || header.contains("jpg") -> "jpg"
                        else -> "bin"
                    }
                    val finalName = if (initialName.contains('.')) initialName else "${initialName}.$ext"
                    val destFile = buildUniqueDestFile(targetDir, finalName)
                    val bytes = if (header.contains(";base64")) {
                        Base64.decode(payload, Base64.DEFAULT)
                    } else {
                        Uri.decode(payload).toByteArray(Charsets.UTF_8)
                    }
                    FileOutputStream(destFile).use { it.write(bytes) }
                    MediaScannerConnection.scanFile(appCtx, arrayOf(destFile.absolutePath), null, null)
                    val done = initialTask.copy(
                        fileName = destFile.name,
                        downloadedBytes = bytes.size.toLong(),
                        totalBytes = bytes.size.toLong(),
                        status = WebDownloadStatus.COMPLETED,
                        localPath = destFile.absolutePath
                    )
                    updateTask(done)
                    return@withContext done
                }

                val requestBuilder = Request.Builder().url(url)
                if (!userAgent.isNullOrBlank()) {
                    requestBuilder.header("User-Agent", userAgent)
                }
                if (!refererUrl.isNullOrBlank()) {
                    requestBuilder.header("Referer", refererUrl)
                }
                runCatching { CookieManager.getInstance().getCookie(url) }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { cookie -> requestBuilder.header("Cookie", cookie) }

                val response = client.newCall(requestBuilder.build()).execute()
                response.use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("HTTP ${resp.code} ${resp.message}")
                    }
                    val body = resp.body ?: throw IllegalStateException("响应体为空")
                    val respContentDisp = resp.header("Content-Disposition") ?: contentDisposition
                    val respMime = resp.header("Content-Type")?.substringBefore(';')?.trim() ?: mimeType
                    val finalName = suggestedFileName?.takeIf { it.isNotBlank() }
                        ?: resolveSafeFileName(url, respContentDisp, respMime)
                    val destFile = buildUniqueDestFile(targetDir, finalName)
                    val total = body.contentLength()

                    updateTask(initialTask.copy(fileName = destFile.name, totalBytes = total))

                    val buf = ByteArray(64 * 1024)
                    var downloaded = 0L
                    var lastReportMs = 0L
                    body.byteStream().use { input ->
                        FileOutputStream(destFile).use { output ->
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                                downloaded += n
                                val now = System.currentTimeMillis()
                                if (now - lastReportMs >= 200L) {
                                    lastReportMs = now
                                    updateTask(
                                        initialTask.copy(
                                            fileName = destFile.name,
                                            downloadedBytes = downloaded,
                                            totalBytes = total,
                                            status = WebDownloadStatus.DOWNLOADING
                                        )
                                    )
                                }
                            }
                            output.flush()
                        }
                    }

                    MediaScannerConnection.scanFile(appCtx, arrayOf(destFile.absolutePath), null, null)
                    val done = initialTask.copy(
                        fileName = destFile.name,
                        downloadedBytes = downloaded,
                        totalBytes = if (total > 0L) total else downloaded,
                        status = WebDownloadStatus.COMPLETED,
                        localPath = destFile.absolutePath
                    )
                    updateTask(done)
                    done
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val failed = initialTask.copy(
                    status = WebDownloadStatus.FAILED,
                    errorMessage = e.message ?: "下载失败"
                )
                updateTask(failed)
                failed
            }
        }
    }

    fun enqueueSystemDownload(
        context: Context,
        url: String,
        fileName: String,
        userAgent: String? = null,
        mimeType: String? = null
    ): Boolean {
        return try {
            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return false
            val request = DownloadManager.Request(Uri.parse(url)).apply {
                setTitle(fileName)
                setDescription("正在通过系统下载器保存...")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "QFileManager/$fileName")
                if (!mimeType.isNullOrBlank()) setMimeType(mimeType)
                if (!userAgent.isNullOrBlank()) addRequestHeader("User-Agent", userAgent)
                runCatching { CookieManager.getInstance().getCookie(url) }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { addRequestHeader("Cookie", it) }
            }
            dm.enqueue(request)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun updateTask(updated: WebDownloadTask) {
        _tasks.update { list ->
            list.map { if (it.id == updated.id) updated else it }
        }
    }
}

