package com.gemini.filemanager.core.bookmark

import android.app.DownloadManager
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.URLUtil
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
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
    val statusDetail: String = "",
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
    val typeLabel: String,
    val isVideo: Boolean = false,
    val suggestedFileName: String = ""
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

    private val VIDEO_EXT_REGEX = Regex("""\.(mp4|m3u8|webm|mov|m4v|mkv|flv|avi|3gp|wmv)(\?|$|#|&)""", RegexOption.IGNORE_CASE)
    private val M3U8_REGEX = Regex("""\.m3u8(\?|$|#|&)""", RegexOption.IGNORE_CASE)
    private val TS_SEGMENT_REGEX = Regex("""\.(ts|m4s)(\?|$|#|&)""", RegexOption.IGNORE_CASE)

    private val GENERIC_VIDEO_BASENAMES = setOf(
        "index", "playlist", "master", "chunklist", "manifest", "hls",
        "play", "stream", "video", "media", "downloadfile", "default", "v", "src"
    )

    private fun extractUrlFileName(url: String): String? {
        return runCatching {
            val path = Uri.parse(url).lastPathSegment ?: return@runCatching null
            val decoded = Uri.decode(path).substringAfterLast('/').substringAfterLast('\\')
            decoded.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun isGenericPlaceholderName(fileName: String): Boolean {
        val base = fileName.substringBeforeLast('.', fileName).trim().lowercase(Locale.ROOT)
        if (base.isBlank()) return true
        if (GENERIC_VIDEO_BASENAMES.contains(base)) return true
        if (base.matches(Regex("^[0-9a-f]{24,}$")) || base.matches(Regex("^\\d{1,6}$"))) return true
        return false
    }

    /**
     * 计算与原影片一致的安全文件名：
     * 1. 若 URL 自带真实影片文件名（非 index.m3u8 / playlist.m3u8 / play 等占位名），直接完整保留原文件名；
     * 2. 若 URL 为流媒体索引或动态接口名，则直接保留网页/标签上的原影片名称。
     */
    fun buildMatchedVideoFileName(
        url: String,
        preferredTitle: String? = null,
        mimeType: String? = null
    ): String {
        val isM3u8 = M3U8_REGEX.containsMatchIn(url) || mimeType?.contains("mpegurl", true) == true
        val rawUrlName = extractUrlFileName(url)
        val cleanTitle = preferredTitle
            ?.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            ?.trim()
            ?.takeIf { it.isNotBlank() && it != "加载中..." && it != "网页视频" && it != "嗅探视频" }

        if (!rawUrlName.isNullOrBlank() && !isGenericPlaceholderName(rawUrlName)) {
            if (isM3u8) {
                val base = rawUrlName.substringBeforeLast('.', rawUrlName)
                return "$base.mp4"
            }
            if (rawUrlName.contains('.')) {
                return rawUrlName
            }
            return "$rawUrlName.mp4"
        }

        if (!cleanTitle.isNullOrBlank()) {
            val baseTitle = cleanTitle.take(80)
            val hasExt = VIDEO_EXT_REGEX.containsMatchIn(baseTitle)
            if (hasExt) {
                return if (isM3u8) "${baseTitle.substringBeforeLast('.')}.mp4" else baseTitle
            }
            val ext = if (isM3u8) "mp4" else {
                rawUrlName?.substringAfterLast('.', "")
                    ?.takeIf { it.isNotBlank() && it.length <= 5 && it != "m3u8" && it != "php" && it != "jsp" }
                    ?: "mp4"
            }
            return "$baseTitle.$ext"
        }

        return resolveSafeFileName(url = url, mimeType = mimeType ?: "video/mp4", fallbackPrefix = "video")
    }

    /**
     * 网络拦截阶段实时识别视频请求（含 H5 播放器后台动态拉取的 mp4 / m3u8 地址）
     */
    fun detectVideoResourceFromRequest(url: String?, pageTitle: String? = null): SniffedWebResource? {
        if (url.isNullOrBlank()) return null
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return null
        }
        val lower = url.lowercase(Locale.ROOT)
        // 排除 m3u8 碎片切片，避免列表被数百个 .ts 分片刷屏
        if (TS_SEGMENT_REGEX.containsMatchIn(lower)) return null

        val isM3u8 = M3U8_REGEX.containsMatchIn(lower) || lower.contains("mpegurl")
        val isVideoFile = VIDEO_EXT_REGEX.containsMatchIn(lower) ||
            lower.contains("mime=video") ||
            lower.contains("video/mp4") ||
            lower.contains("video/webm")

        if (!isM3u8 && !isVideoFile) return null
        if (AdBlocker.shouldBlockRequest(url, isForMainFrame = false)) return null

        val matchedFileName = buildMatchedVideoFileName(
            url = url,
            preferredTitle = pageTitle,
            mimeType = if (isM3u8) "application/x-mpegURL" else "video/mp4"
        )
        val badge = if (isM3u8) "M3U8转MP4" else "视频直链"

        return SniffedWebResource(
            url = url,
            title = matchedFileName,
            typeLabel = badge,
            isVideo = true,
            suggestedFileName = matchedFileName
        )
    }

    val SNIFF_MEDIA_LINKS_JS: String = """
        (function() {
            try {
                var results = [];
                var seen = {};
                function addItem(url, title, typeLabel, isVideo) {
                    if (!url || typeof url !== 'string') return;
                    if (url.indexOf('http://') !== 0 && url.indexOf('https://') !== 0 && url.indexOf('data:image/') !== 0) return;
                    if (seen[url]) return;
                    seen[url] = true;
                    results.push({ url: url, title: (title || '').trim(), type: typeLabel, isVideo: !!isVideo });
                }
                // 1. 优先扫描视频播放器标签与 source 子节点
                document.querySelectorAll('video').forEach(function(v) {
                    var label = v.title || v.getAttribute('aria-label') || document.title || '网页视频';
                    if (v.currentSrc) addItem(v.currentSrc, label, v.currentSrc.toLowerCase().indexOf('.m3u8') >= 0 ? 'M3U8转MP4' : '网页视频', true);
                    if (v.src) addItem(v.src, label, v.src.toLowerCase().indexOf('.m3u8') >= 0 ? 'M3U8转MP4' : '网页视频', true);
                    v.querySelectorAll('source').forEach(function(s) {
                        if (s.src) addItem(s.src, label, s.src.toLowerCase().indexOf('.m3u8') >= 0 ? 'M3U8转MP4' : '网页视频', true);
                    });
                });
                // 2. 扫描 OpenGraph / Meta 视频标签
                document.querySelectorAll('meta[property="og:video"], meta[property="og:video:url"], meta[property="og:video:secure_url"]').forEach(function(m) {
                    var c = m.getAttribute('content');
                    if (c) addItem(c, document.title || '页面主视频', '网页视频', true);
                });
                // 3. 扫描内联脚本或数据属性中暴露的 mp4 / m3u8 直链
                var rawHtml = document.documentElement ? document.documentElement.innerHTML : '';
                if (rawHtml && rawHtml.length < 1500000) {
                    var mediaRegex = /https?:\/\/[^\s"'<>\\]+?\.(?:mp4|m3u8|webm|mov)(?:\?[^\s"'<>\\]*)?/gi;
                    var matches = rawHtml.match(mediaRegex) || [];
                    for (var i = 0; i < Math.min(matches.length, 20); i++) {
                        var u = matches[i].replace(/\\\//g, '/');
                        var isHls = u.toLowerCase().indexOf('.m3u8') >= 0;
                        addItem(u, document.title || '嗅探视频', isHls ? 'M3U8转MP4' : 'MP4视频', true);
                    }
                }
                // 4. 扫描音频及常见文件链接
                document.querySelectorAll('audio').forEach(function(a) {
                    if (a.currentSrc) addItem(a.currentSrc, a.title || '音频', '音频', false);
                    if (a.src) addItem(a.src, a.title || '音频', '音频', false);
                });
                var videoExts = /\.(mp4|mkv|webm|mov|m3u8|flv|avi)(\?|$)/i;
                var fileExts = /\.(mp3|flac|wav|m4a|apk|zip|rar|7z|pdf|doc|docx|xls|xlsx|ppt|pptx|txt)(\?|$)/i;
                document.querySelectorAll('a[href]').forEach(function(a) {
                    var href = a.href || '';
                    if (videoExts.test(href)) {
                        addItem(href, a.innerText || a.getAttribute('download') || '视频链接', href.toLowerCase().indexOf('.m3u8') >= 0 ? 'M3U8转MP4' : '视频链接', true);
                    } else if (fileExts.test(href) || a.hasAttribute('download')) {
                        addItem(href, a.innerText || a.getAttribute('download') || '文件链接', '文件', false);
                    }
                });
                return JSON.stringify(results.slice(0, 35));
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
        fallbackPrefix: String = "video"
    ): String {
        val guessedFromDisposition = if (!contentDisposition.isNullOrBlank()) {
            runCatching { URLUtil.guessFileName(url, contentDisposition, mimeType) }.getOrNull()
        } else {
            null
        }
        val directUrlName = extractUrlFileName(url)
        val rawCandidate = guessedFromDisposition
            ?: directUrlName?.takeIf { !isGenericPlaceholderName(it) }
            ?: runCatching { URLUtil.guessFileName(url, contentDisposition, mimeType) }.getOrNull()

        var clean = (rawCandidate ?: "")
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
        val isM3u8 = M3U8_REGEX.containsMatchIn(url)
        if (isM3u8) {
            val base = clean.substringBeforeLast('.', clean)
                .takeIf { it.isNotBlank() && !isGenericPlaceholderName(it) }
                ?: fallbackPrefix.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "video_${System.currentTimeMillis()}" }
            return "$base.mp4"
        }

        if (clean.isBlank() || clean == "downloadfile.bin" || clean == "downloadfile") {
            val hostPart = runCatching { Uri.parse(url).host }.getOrNull().orEmpty()
            val ext = when {
                mimeType?.contains("mp4", true) == true || VIDEO_EXT_REGEX.containsMatchIn(url) -> "mp4"
                mimeType?.contains("html", true) == true -> "html"
                mimeType?.contains("jpeg", true) == true || mimeType?.contains("jpg", true) == true -> "jpg"
                mimeType?.contains("png", true) == true -> "png"
                mimeType?.contains("apk", true) == true -> "apk"
                mimeType?.contains("pdf", true) == true -> "pdf"
                else -> "mp4"
            }
            val base = fallbackPrefix.ifBlank { hostPart.ifBlank { "video" } }
                .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            clean = if (base.contains('.')) base else "$base.$ext"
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
        val isM3u8 = M3U8_REGEX.containsMatchIn(url) || mimeType?.contains("mpegurl", true) == true
        if (isM3u8) {
            return downloadM3u8AsMp4(
                context = context,
                m3u8Url = url,
                suggestedFileName = suggestedFileName,
                userAgent = userAgent,
                refererUrl = refererUrl
            )
        }

        val appCtx = context.applicationContext
        val taskId = UUID.randomUUID().toString()
        val initialName = suggestedFileName?.takeIf { it.isNotBlank() }
            ?: resolveSafeFileName(url, contentDisposition, mimeType)

        val initialTask = WebDownloadTask(
            id = taskId,
            url = url,
            fileName = initialName,
            status = WebDownloadStatus.DOWNLOADING,
            statusDetail = "正在下载..."
        )
        _tasks.update { listOf(initialTask) + it.take(29) }

        return withContext(Dispatchers.IO) {
            try {
                val targetDir = getDownloadDirectory()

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
                        statusDetail = "已完成",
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

                    val dispositionFileName = if (!respContentDisp.isNullOrBlank()) {
                        runCatching { URLUtil.guessFileName(url, respContentDisp, respMime) }
                            .getOrNull()
                            ?.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                            ?.trim()
                            ?.takeIf { it.isNotBlank() && !isGenericPlaceholderName(it) }
                    } else {
                        null
                    }
                    val chosenName = dispositionFileName
                        ?: suggestedFileName?.takeIf { it.isNotBlank() }
                        ?: resolveSafeFileName(url, respContentDisp, respMime)

                    // 若重定向或响应 Content-Type 指向 m3u8 播放列表，转交 FFmpeg 合并为 MP4
                    if (respMime?.contains("mpegurl", true) == true) {
                        return@withContext downloadM3u8AsMp4Internal(
                            appCtx = appCtx,
                            taskId = taskId,
                            m3u8Url = resp.request.url.toString(),
                            suggestedFileName = chosenName,
                            userAgent = userAgent,
                            refererUrl = refererUrl
                        )
                    }

                    val finalName = chosenName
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
                                            status = WebDownloadStatus.DOWNLOADING,
                                            statusDetail = "正在下载..."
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
                        statusDetail = "已完成",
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

    private suspend fun downloadM3u8AsMp4(
        context: Context,
        m3u8Url: String,
        suggestedFileName: String? = null,
        userAgent: String? = null,
        refererUrl: String? = null
    ): WebDownloadTask {
        val appCtx = context.applicationContext
        val taskId = UUID.randomUUID().toString()
        val rawName = suggestedFileName?.takeIf { it.isNotBlank() }
            ?: resolveSafeFileName(m3u8Url, mimeType = "video/mp4", fallbackPrefix = "web_video")
        val mp4Name = if (rawName.endsWith(".mp4", ignoreCase = true)) rawName else "${rawName.substringBeforeLast('.')}.mp4"

        val initialTask = WebDownloadTask(
            id = taskId,
            url = m3u8Url,
            fileName = mp4Name,
            status = WebDownloadStatus.DOWNLOADING,
            statusDetail = "正在拉取 M3U8 视频流并合并 MP4..."
        )
        _tasks.update { listOf(initialTask) + it.take(29) }

        return withContext(Dispatchers.IO) {
            downloadM3u8AsMp4Internal(appCtx, taskId, m3u8Url, mp4Name, userAgent, refererUrl)
        }
    }

    private fun downloadM3u8AsMp4Internal(
        appCtx: Context,
        taskId: String,
        m3u8Url: String,
        suggestedFileName: String?,
        userAgent: String?,
        refererUrl: String?
    ): WebDownloadTask {
        val targetDir = getDownloadDirectory()
        val baseName = suggestedFileName?.takeIf { it.isNotBlank() }
            ?: resolveSafeFileName(m3u8Url, mimeType = "video/mp4", fallbackPrefix = "web_video")
        val mp4Name = if (baseName.endsWith(".mp4", ignoreCase = true)) baseName else "${baseName.substringBeforeLast('.')}.mp4"
        val destFile = buildUniqueDestFile(targetDir, mp4Name)

        return try {
            val headers = buildString {
                if (!refererUrl.isNullOrBlank()) append("Referer: $refererUrl\r\n")
                runCatching { CookieManager.getInstance().getCookie(m3u8Url) }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { append("Cookie: $it\r\n") }
            }
            val uaArg = if (!userAgent.isNullOrBlank()) "-user_agent \"${escapeArg(userAgent)}\" " else ""
            val headerArg = if (headers.isNotBlank()) "-headers \"${escapeArg(headers)}\" " else ""
            val safeInput = escapeArg(m3u8Url)
            val safeOut = escapeArg(destFile.absolutePath)

            val cmdCopy = "-y $uaArg$headerArg-allowed_extensions ALL -protocol_whitelist file,http,https,tcp,tls,crypto -i \"$safeInput\" -c copy -bsf:a aac_adtstoasc -movflags +faststart \"$safeOut\""
            var session = FFmpegKit.execute(cmdCopy)
            if (!ReturnCode.isSuccess(session.returnCode) || !destFile.exists() || destFile.length() == 0L) {
                if (destFile.exists()) destFile.delete()
                val cmdAudioTranscode = "-y $uaArg$headerArg-allowed_extensions ALL -protocol_whitelist file,http,https,tcp,tls,crypto -i \"$safeInput\" -c:v copy -c:a aac -movflags +faststart \"$safeOut\""
                session = FFmpegKit.execute(cmdAudioTranscode)
            }

            if (ReturnCode.isSuccess(session.returnCode) && destFile.exists() && destFile.length() > 0L) {
                MediaScannerConnection.scanFile(appCtx, arrayOf(destFile.absolutePath), null, null)
                val size = destFile.length()
                val done = WebDownloadTask(
                    id = taskId,
                    url = m3u8Url,
                    fileName = destFile.name,
                    downloadedBytes = size,
                    totalBytes = size,
                    status = WebDownloadStatus.COMPLETED,
                    statusDetail = "MP4 合并完成",
                    localPath = destFile.absolutePath
                )
                updateTask(done)
                done
            } else {
                if (destFile.exists()) destFile.delete()
                val errMsg = session.failStackTrace?.lineSequence()?.lastOrNull { it.isNotBlank() }
                    ?: "M3U8 视频流下载合并失败"
                val failed = WebDownloadTask(
                    id = taskId,
                    url = m3u8Url,
                    fileName = destFile.name,
                    status = WebDownloadStatus.FAILED,
                    errorMessage = errMsg
                )
                updateTask(failed)
                failed
            }
        } catch (e: Exception) {
            if (destFile.exists()) destFile.delete()
            val failed = WebDownloadTask(
                id = taskId,
                url = m3u8Url,
                fileName = destFile.name,
                status = WebDownloadStatus.FAILED,
                errorMessage = e.message ?: "M3U8 视频流处理异常"
            )
            updateTask(failed)
            failed
        }
    }

    private fun escapeArg(input: String): String {
        return input.replace("\"", "\\\"")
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
            val exists = list.any { it.id == updated.id }
            if (exists) {
                list.map { if (it.id == updated.id) updated else it }
            } else {
                listOf(updated) + list
            }
        }
    }
}
