package com.gemini.filemanager.ui.screens.bookmark

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.gemini.filemanager.core.bookmark.AdBlocker
import com.gemini.filemanager.core.bookmark.BookmarkStore
import com.gemini.filemanager.core.bookmark.SniffedWebResource
import com.gemini.filemanager.core.bookmark.WebDownloadHelper
import com.gemini.filemanager.core.bookmark.WebDownloadStatus
import com.gemini.filemanager.core.bookmark.WebDownloadTask
import com.gemini.filemanager.core.file.FileUtils
import com.gemini.filemanager.data.model.BookmarkItem
import com.gemini.filemanager.ui.components.VideoPlayerDialog
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BookmarkScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val store = remember(context) { BookmarkStore(context) }

    var bookmarks by remember { mutableStateOf(store.getBookmarks()) }
    var searchQuery by remember { mutableStateOf("") }
    var showSearch by remember { mutableStateOf(false) }
    var quickUrlInput by remember { mutableStateOf("") }

    var editingBookmark by remember { mutableStateOf<BookmarkItem?>(null) }
    var showAddEditDialog by remember { mutableStateOf(false) }
    var bookmarkToDelete by remember { mutableStateOf<BookmarkItem?>(null) }

    // 非空时进入内置浏览器网页视图
    var activeBrowserUrl by remember { mutableStateOf<String?>(null) }

    val filteredBookmarks = remember(bookmarks, searchQuery) {
        if (searchQuery.isBlank()) {
            bookmarks
        } else {
            bookmarks.filter {
                it.title.contains(searchQuery, ignoreCase = true) ||
                    it.url.contains(searchQuery, ignoreCase = true) ||
                    it.note.contains(searchQuery, ignoreCase = true)
            }
        }
    }

    if (activeBrowserUrl != null) {
        BuiltInWebBrowserView(
            initialUrl = activeBrowserUrl!!,
            store = store,
            onBookmarksUpdated = { bookmarks = it },
            onClose = { activeBrowserUrl = null }
        )
        return
    }

    BackHandler {
        if (showSearch) {
            showSearch = false
            searchQuery = ""
        } else {
            onBack()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    if (showSearch) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = { Text("搜索书签标题或网址...") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = 8.dp),
                            trailingIcon = {
                                if (searchQuery.isNotEmpty()) {
                                    IconButton(onClick = { searchQuery = "" }) {
                                        Icon(Icons.Default.Close, contentDescription = "清除")
                                    }
                                }
                            }
                        )
                    } else {
                        Column {
                            Text(
                                text = "网页书签",
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "共 ${bookmarks.size} 个收藏 · 点击即可内置浏览或外部打开",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = {
                        if (showSearch) {
                            showSearch = false
                            searchQuery = ""
                        } else {
                            onBack()
                        }
                    }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { showSearch = !showSearch }) {
                        Icon(Icons.Default.Search, contentDescription = "搜索书签")
                    }
                    IconButton(onClick = {
                        editingBookmark = null
                        showAddEditDialog = true
                    }) {
                        Icon(Icons.Default.Add, contentDescription = "添加书签")
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = {
                    editingBookmark = null
                    showAddEditDialog = true
                }
            ) {
                Icon(Icons.Default.BookmarkAdd, contentDescription = "添加书签")
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            // 顶部快速网址输入直达栏
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Language,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    OutlinedTextField(
                        value = quickUrlInput,
                        onValueChange = { quickUrlInput = it },
                        placeholder = { Text("输入网址直接访问（如 github.com）", fontSize = 13.sp) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Go
                        ),
                        keyboardActions = KeyboardActions(
                            onGo = {
                                if (quickUrlInput.isNotBlank()) {
                                    activeBrowserUrl = BookmarkStore.normalizeUrl(quickUrlInput)
                                }
                            }
                        ),
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = {
                            if (quickUrlInput.isBlank()) {
                                Toast.makeText(context, "请输入要打开的网址", Toast.LENGTH_SHORT).show()
                            } else {
                                activeBrowserUrl = BookmarkStore.normalizeUrl(quickUrlInput)
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("打开", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            if (filteredBookmarks.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = Icons.Default.Bookmarks,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                            modifier = Modifier.size(64.dp)
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = if (searchQuery.isNotBlank()) "未找到匹配的书签" else "暂无网页书签，点击右下角 + 添加",
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(filteredBookmarks, key = { it.id }) { item ->
                        BookmarkCard(
                            item = item,
                            onOpenInternal = { activeBrowserUrl = BookmarkStore.normalizeUrl(item.url) },
                            onOpenExternal = { openUrlInExternalBrowser(context, item.url) },
                            onEdit = {
                                editingBookmark = item
                                showAddEditDialog = true
                            },
                            onDelete = { bookmarkToDelete = item }
                        )
                    }
                    item { Spacer(modifier = Modifier.height(72.dp)) }
                }
            }
        }
    }

    if (showAddEditDialog) {
        AddOrEditBookmarkDialog(
            initialItem = editingBookmark,
            onDismiss = { showAddEditDialog = false },
            onSave = { title, url, note ->
                bookmarks = store.addOrUpdateBookmark(
                    id = editingBookmark?.id,
                    title = title,
                    rawUrl = url,
                    note = note
                )
                showAddEditDialog = false
                Toast.makeText(
                    context,
                    if (editingBookmark == null) "已添加书签" else "已更新书签",
                    Toast.LENGTH_SHORT
                ).show()
            }
        )
    }

    if (bookmarkToDelete != null) {
        AlertDialog(
            onDismissRequest = { bookmarkToDelete = null },
            title = { Text("删除书签") },
            text = { Text("确定要删除书签「${bookmarkToDelete?.title}」吗？") },
            confirmButton = {
                Button(
                    onClick = {
                        bookmarkToDelete?.let {
                            bookmarks = store.deleteBookmark(it.id)
                            Toast.makeText(context, "已删除书签", Toast.LENGTH_SHORT).show()
                        }
                        bookmarkToDelete = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { bookmarkToDelete = null }) {
                    Text("取消")
                }
            }
        )
    }
}

@Composable
private fun BookmarkCard(
    item: BookmarkItem,
    onOpenInternal: () -> Unit,
    onOpenExternal: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val badgeColor = remember(item.id) {
        val palette = listOf(
            Color(0xFF1976D2),
            Color(0xFF00897B),
            Color(0xFF7B1FA2),
            Color(0xFFE65100),
            Color(0xFF388E3C),
            Color(0xFF303F9F)
        )
        palette[(item.id.hashCode() and 0x7FFFFFFF) % palette.size]
    }
    val initialChar = item.title.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "W"

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable { onOpenInternal() },
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(badgeColor.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = initialChar,
                    color = badgeColor,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.title,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = item.url,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (item.note.isNotBlank()) {
                    Text(
                        text = item.note,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            IconButton(onClick = onOpenExternal) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = "系统浏览器打开",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }
            IconButton(onClick = onEdit) {
                Icon(
                    imageVector = Icons.Default.Edit,
                    contentDescription = "编辑",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }
            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = Icons.Default.DeleteOutline,
                    contentDescription = "删除",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun AddOrEditBookmarkDialog(
    initialItem: BookmarkItem?,
    onDismiss: () -> Unit,
    onSave: (title: String, url: String, note: String) -> Unit
) {
    val context = LocalContext.current
    var title by remember(initialItem) { mutableStateOf(initialItem?.title ?: "") }
    var url by remember(initialItem) { mutableStateOf(initialItem?.url ?: "") }
    var note by remember(initialItem) { mutableStateOf(initialItem?.note ?: "") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initialItem == null) "添加网页书签" else "编辑网页书签") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("书签名称（留空则自动提取域名）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("网址 URL（例如 https://...）") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    trailingIcon = {
                        TextButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                val clipText = cm?.primaryClip?.getItemAt(0)?.text?.toString()?.trim()
                                if (!clipText.isNullOrBlank()) {
                                    url = clipText
                                } else {
                                    Toast.makeText(context, "剪贴板为空", Toast.LENGTH_SHORT).show()
                                }
                            }
                        ) {
                            Text("粘贴", fontSize = 12.sp)
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text("备注（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (url.isBlank()) {
                        Toast.makeText(context, "请填写网址 URL", Toast.LENGTH_SHORT).show()
                    } else {
                        onSave(title, url, note)
                    }
                }
            ) {
                Text("保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BuiltInWebBrowserView(
    initialUrl: String,
    store: BookmarkStore,
    onBookmarksUpdated: (List<BookmarkItem>) -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    var currentUrl by remember(initialUrl) { mutableStateOf(BookmarkStore.normalizeUrl(initialUrl)) }
    var pageTitle by remember { mutableStateOf("加载中...") }
    var loadProgress by remember { mutableIntStateOf(0) }
    var isLoading by remember { mutableStateOf(true) }
    var canGoBack by remember { mutableStateOf(false) }
    var canGoForward by remember { mutableStateOf(false) }
    var showUrlEditDialog by remember { mutableStateOf(false) }
    var urlEditInput by remember { mutableStateOf(currentUrl) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var webUserAgent by remember { mutableStateOf<String?>(null) }

    // 广告拦截状态
    var adBlockEnabled by remember { mutableStateOf(true) }
    val adBlockEnabledState by rememberUpdatedState(adBlockEnabled)
    var blockedAdsCount by remember { mutableIntStateOf(0) }

    // 网页视频与文件下载中心状态
    val downloadTasks by WebDownloadHelper.tasks.collectAsState()
    var showDownloadSheet by remember { mutableStateOf(false) }
    var networkSniffedVideos by remember { mutableStateOf<List<SniffedWebResource>>(emptyList()) }
    var domSniffedResources by remember { mutableStateOf<List<SniffedWebResource>>(emptyList()) }
    var isSniffing by remember { mutableStateOf(false) }
    var pendingDownloadUrl by remember { mutableStateOf<PendingDownloadRequest?>(null) }
    var playingDownloadedVideo by remember { mutableStateOf<File?>(null) }
    val latestPageTitle by rememberUpdatedState(pageTitle)

    val mergedSniffedResources = remember(networkSniffedVideos, domSniffedResources) {
        val byUrl = LinkedHashMap<String, SniffedWebResource>()
        // 网络实时嗅探视频置顶，其次 DOM 嗅探视频，最后其他文件
        networkSniffedVideos.forEach { byUrl[it.url] = it }
        domSniffedResources.filter { it.isVideo }.forEach { byUrl.putIfAbsent(it.url, it) }
        domSniffedResources.filterNot { it.isVideo }.forEach { byUrl.putIfAbsent(it.url, it) }
        byUrl.values.toList()
    }
    val detectedVideoCount = mergedSniffedResources.count { it.isVideo }

    var existingBookmark by remember(currentUrl) {
        mutableStateOf(store.findByUrl(currentUrl))
    }

    fun startInAppDownload(
        targetUrl: String,
        suggestedName: String? = null,
        contentDisposition: String? = null,
        mimeType: String? = null
    ) {
        val isM3u8 = targetUrl.contains(".m3u8", ignoreCase = true)
        Toast.makeText(
            context,
            if (isM3u8) "开始下载 M3U8 并自动合并为 MP4..." else "开始下载视频/文件到 Download/QFileManager...",
            Toast.LENGTH_SHORT
        ).show()
        scope.launch {
            val result = WebDownloadHelper.downloadInApp(
                context = context,
                url = targetUrl,
                suggestedFileName = suggestedName,
                contentDisposition = contentDisposition,
                mimeType = mimeType,
                userAgent = webUserAgent,
                refererUrl = currentUrl
            )
            if (result.status == WebDownloadStatus.COMPLETED) {
                Toast.makeText(context, "下载完成：${result.fileName}", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(context, "下载失败：${result.errorMessage ?: "请尝试系统下载器"}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun openDownloadPanel() {
        showDownloadSheet = true
        val wv = webViewRef ?: return
        isSniffing = true
        val curTitle = pageTitle
        wv.evaluateJavascript(WebDownloadHelper.SNIFF_MEDIA_LINKS_JS) { rawJson ->
            isSniffing = false
            domSniffedResources = parseSniffedResources(rawJson, curTitle)
        }
    }

    BackHandler {
        val wv = webViewRef
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
        } else {
            onClose()
        }
    }

    // 退出或切后台时暂停/停止网页音视频播放并释放资源
    DisposableEffect(lifecycleOwner, webViewRef) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                webViewRef?.onPause()
            } else if (event == Lifecycle.Event.ON_RESUME) {
                webViewRef?.onResume()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.let { wv ->
                try {
                    wv.stopLoading()
                    wv.clearHistory()
                    wv.loadUrl("about:blank")
                    wv.onPause()
                    wv.removeAllViews()
                    wv.destroy()
                } catch (_: Exception) {
                }
            }
            webViewRef = null
        }
    }

    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    urlEditInput = currentUrl
                                    showUrlEditDialog = true
                                }
                        ) {
                            Text(
                                text = pageTitle.ifBlank { currentUrl },
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = currentUrl,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = onClose) {
                            Icon(Icons.Default.Close, contentDescription = "关闭网页")
                        }
                    },
                    actions = {
                        // 广告拦截盾牌开关与计数
                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .clickable {
                                    adBlockEnabled = !adBlockEnabled
                                    Toast.makeText(
                                        context,
                                        if (adBlockEnabled) "已开启广告拦截" else "已暂停广告拦截",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    webViewRef?.reload()
                                },
                            color = if (adBlockEnabled) {
                                Color(0xFF00897B).copy(alpha = 0.14f)
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            shape = RoundedCornerShape(50)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Shield,
                                    contentDescription = "广告拦截",
                                    tint = if (adBlockEnabled) Color(0xFF00897B) else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(modifier = Modifier.width(3.dp))
                                Text(
                                    text = if (adBlockEnabled) {
                                        if (blockedAdsCount > 0) "已拦截 $blockedAdsCount" else "去广告"
                                    } else {
                                        "未屏蔽"
                                    },
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (adBlockEnabled) Color(0xFF00897B) else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        IconButton(
                            onClick = {
                                val found = store.findByUrl(currentUrl)
                                if (found != null) {
                                    val updated = store.deleteBookmark(found.id)
                                    onBookmarksUpdated(updated)
                                    existingBookmark = null
                                    Toast.makeText(context, "已取消收藏", Toast.LENGTH_SHORT).show()
                                } else {
                                    val updated = store.addOrUpdateBookmark(
                                        title = pageTitle,
                                        rawUrl = currentUrl
                                    )
                                    onBookmarksUpdated(updated)
                                    existingBookmark = store.findByUrl(currentUrl)
                                    Toast.makeText(context, "已加入书签", Toast.LENGTH_SHORT).show()
                                }
                            }
                        ) {
                            Icon(
                                imageVector = if (existingBookmark != null) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
                                contentDescription = "收藏当前网页",
                                tint = if (existingBookmark != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(onClick = { openUrlInExternalBrowser(context, currentUrl) }) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                contentDescription = "系统浏览器打开"
                            )
                        }
                    }
                )
                if (isLoading && loadProgress in 1..99) {
                    LinearProgressIndicator(
                        progress = { loadProgress / 100f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp)
                    )
                }
            }
        },
        bottomBar = {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 4.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceAround,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        enabled = canGoBack,
                        onClick = { webViewRef?.goBack() }
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "后退",
                            tint = if (canGoBack) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f)
                        )
                    }
                    IconButton(
                        enabled = canGoForward,
                        onClick = { webViewRef?.goForward() }
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = "前进",
                            tint = if (canGoForward) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f)
                        )
                    }
                    IconButton(onClick = {
                        if (isLoading) webViewRef?.stopLoading() else webViewRef?.reload()
                    }) {
                        Icon(
                            imageVector = if (isLoading) Icons.Default.Close else Icons.Default.Refresh,
                            contentDescription = if (isLoading) "停止" else "刷新"
                        )
                    }
                    IconButton(onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("url", currentUrl))
                        Toast.makeText(context, "已复制当前网址", Toast.LENGTH_SHORT).show()
                    }) {
                        Icon(Icons.Default.ContentCopy, contentDescription = "复制网址")
                    }
                    val activeDownloadCount = downloadTasks.count { it.status == WebDownloadStatus.DOWNLOADING }
                    val badgeNum = if (activeDownloadCount > 0) activeDownloadCount else detectedVideoCount
                    Box(contentAlignment = Alignment.TopEnd) {
                        IconButton(onClick = { openDownloadPanel() }) {
                            Icon(
                                imageVector = Icons.Default.Download,
                                contentDescription = "下载视频",
                                tint = if (activeDownloadCount > 0 || detectedVideoCount > 0) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                }
                            )
                        }
                        if (badgeNum > 0) {
                            Badge(modifier = Modifier.padding(top = 4.dp, end = 4.dp)) {
                                Text("$badgeNum", fontSize = 9.sp)
                            }
                        }
                    }
                }
            }
        }
    ) { padding ->
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            factory = { ctx ->
                WebView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        cacheMode = WebSettings.LOAD_DEFAULT
                        loadWithOverviewMode = true
                        useWideViewPort = true
                        setSupportZoom(true)
                        builtInZoomControls = true
                        displayZoomControls = false
                        setSupportMultipleWindows(true)
                        javaScriptCanOpenWindowsAutomatically = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    }
                    webUserAgent = settings.userAgentString

                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): WebResourceResponse? {
                            if (request != null) {
                                val reqUrl = request.url?.toString()
                                if (adBlockEnabledState && AdBlocker.shouldBlockRequest(reqUrl, request.isForMainFrame)) {
                                    mainHandler.post { blockedAdsCount++ }
                                    return AdBlocker.emptyBlockedResponse()
                                }
                                // 实时嗅探播放器发起的 MP4 / M3U8 视频流量请求
                                val videoRes = WebDownloadHelper.detectVideoResourceFromRequest(reqUrl, latestPageTitle)
                                if (videoRes != null) {
                                    mainHandler.post {
                                        if (networkSniffedVideos.none { it.url == videoRes.url }) {
                                            networkSniffedVideos = (listOf(videoRes) + networkSniffedVideos).take(25)
                                        }
                                    }
                                }
                            }
                            return super.shouldInterceptRequest(view, request)
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            val reqUri = request?.url ?: return false
                            val scheme = reqUri.scheme?.lowercase() ?: return false
                            if (scheme == "http" || scheme == "https") {
                                if (adBlockEnabledState && AdBlocker.isAdHost(reqUri.host)) {
                                    mainHandler.post { blockedAdsCount++ }
                                    return true
                                }
                                return false
                            }
                            if (adBlockEnabledState && AdBlocker.isBlockedAppScheme(scheme)) {
                                mainHandler.post {
                                    blockedAdsCount++
                                    Toast.makeText(ctx, "已拦截第三方广告跳转 ($scheme)", Toast.LENGTH_SHORT).show()
                                }
                                return true
                            }
                            return try {
                                ctx.startActivity(Intent(Intent.ACTION_VIEW, reqUri).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                })
                                true
                            } catch (_: Exception) {
                                true
                            }
                        }

                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            isLoading = true
                            if (!url.isNullOrBlank()) {
                                if (url != currentUrl) {
                                    networkSniffedVideos = emptyList()
                                    domSniffedResources = emptyList()
                                }
                                currentUrl = url
                                existingBookmark = store.findByUrl(url)
                            }
                            canGoBack = view?.canGoBack() == true
                            canGoForward = view?.canGoForward() == true
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            isLoading = false
                            if (!url.isNullOrBlank()) {
                                currentUrl = url
                                existingBookmark = store.findByUrl(url)
                            }
                            view?.title?.takeIf { it.isNotBlank() }?.let { pageTitle = it }
                            canGoBack = view?.canGoBack() == true
                            canGoForward = view?.canGoForward() == true
                            if (adBlockEnabledState) {
                                view?.evaluateJavascript(AdBlocker.INJECT_AD_CLEANUP_JS, null)
                            }
                        }
                    }

                    webChromeClient = object : WebChromeClient() {
                        override fun onProgressChanged(view: WebView?, newProgress: Int) {
                            loadProgress = newProgress
                            isLoading = newProgress < 100
                        }

                        override fun onReceivedTitle(view: WebView?, title: String?) {
                            if (!title.isNullOrBlank()) {
                                pageTitle = title
                            }
                        }

                        override fun onCreateWindow(
                            view: WebView?,
                            isDialog: Boolean,
                            isUserGesture: Boolean,
                            resultMsg: Message?
                        ): Boolean {
                            if (adBlockEnabledState && !isUserGesture) {
                                mainHandler.post { blockedAdsCount++ }
                                return false
                            }
                            val targetUrl = view?.hitTestResult?.extra
                            if (!targetUrl.isNullOrBlank()) {
                                if (adBlockEnabledState && AdBlocker.shouldBlockRequest(targetUrl, false)) {
                                    mainHandler.post { blockedAdsCount++ }
                                    return false
                                }
                                view.loadUrl(targetUrl)
                            }
                            return false
                        }
                    }

                    setOnLongClickListener { v ->
                        val hit = (v as? WebView)?.hitTestResult
                        val extra = hit?.extra
                        if (!extra.isNullOrBlank() && (
                                hit.type == WebView.HitTestResult.IMAGE_TYPE ||
                                hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE ||
                                hit.type == WebView.HitTestResult.SRC_ANCHOR_TYPE
                            )
                        ) {
                            pendingDownloadUrl = PendingDownloadRequest(
                                url = extra,
                                fileName = WebDownloadHelper.resolveSafeFileName(extra),
                                mimeType = if (hit.type == WebView.HitTestResult.IMAGE_TYPE) "image/*" else "*/*"
                            )
                            true
                        } else {
                            false
                        }
                    }

                    setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
                        webUserAgent = userAgent
                        pendingDownloadUrl = PendingDownloadRequest(
                            url = url,
                            fileName = WebDownloadHelper.resolveSafeFileName(url, contentDisposition, mimetype),
                            contentDisposition = contentDisposition,
                            mimeType = mimetype
                        )
                    }
                    loadUrl(currentUrl)
                    webViewRef = this
                }
            }
        )
    }

    if (showUrlEditDialog) {
        AlertDialog(
            onDismissRequest = { showUrlEditDialog = false },
            title = { Text("前往网址") },
            text = {
                OutlinedTextField(
                    value = urlEditInput,
                    onValueChange = { urlEditInput = it },
                    label = { Text("输入 URL") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Go
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(onClick = {
                    val target = BookmarkStore.normalizeUrl(urlEditInput)
                    currentUrl = target
                    webViewRef?.loadUrl(target)
                    showUrlEditDialog = false
                }) {
                    Text("打开")
                }
            },
            dismissButton = {
                TextButton(onClick = { showUrlEditDialog = false }) {
                    Text("取消")
                }
            }
        )
    }

    pendingDownloadUrl?.let { req ->
        AlertDialog(
            onDismissRequest = { pendingDownloadUrl = null },
            title = { Text("下载网页文件") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = req.fileName,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = req.url,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "文件将保存至手机「Download/QFileManager」目录",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    startInAppDownload(
                        targetUrl = req.url,
                        suggestedName = req.fileName,
                        contentDisposition = req.contentDisposition,
                        mimeType = req.mimeType
                    )
                    pendingDownloadUrl = null
                    showDownloadSheet = true
                }) {
                    Text("内置高速下载")
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = {
                        val ok = WebDownloadHelper.enqueueSystemDownload(
                            context = context,
                            url = req.url,
                            fileName = req.fileName,
                            userAgent = webUserAgent,
                            mimeType = req.mimeType
                        )
                        Toast.makeText(
                            context,
                            if (ok) "已提交至系统下载器" else "调用系统下载器失败",
                            Toast.LENGTH_SHORT
                        ).show()
                        pendingDownloadUrl = null
                    }) {
                        Text("系统下载")
                    }
                    TextButton(onClick = { pendingDownloadUrl = null }) {
                        Text("取消")
                    }
                }
            }
        )
    }

    if (showDownloadSheet) {
        WebDownloadCenterDialog(
            currentUrl = currentUrl,
            pageTitle = pageTitle,
            sniffedResources = mergedSniffedResources,
            isSniffing = isSniffing,
            tasks = downloadTasks,
            onDownloadUrl = { url, name ->
                startInAppDownload(targetUrl = url, suggestedName = name)
            },
            onSystemDownload = { url, name ->
                val ok = WebDownloadHelper.enqueueSystemDownload(
                    context = context,
                    url = url,
                    fileName = name ?: WebDownloadHelper.resolveSafeFileName(url),
                    userAgent = webUserAgent
                )
                Toast.makeText(
                    context,
                    if (ok) "已提交至系统下载器" else "调用系统下载器失败",
                    Toast.LENGTH_SHORT
                ).show()
            },
            onOpenDownloadedFile = { path ->
                val f = File(path)
                val ext = f.extension.lowercase()
                if (FileUtils.isVideoExtension(ext) || FileUtils.isAudioExtension(ext)) {
                    showDownloadSheet = false
                    playingDownloadedVideo = f
                } else {
                    FileUtils.openFile(context, f)
                }
            },
            onDismiss = { showDownloadSheet = false }
        )
    }

    playingDownloadedVideo?.let { videoFile ->
        VideoPlayerDialog(
            videoFile = videoFile,
            title = videoFile.name,
            isAudio = FileUtils.isAudioExtension(videoFile.extension),
            onDismissRequest = { playingDownloadedVideo = null }
        )
    }
}

private data class PendingDownloadRequest(
    val url: String,
    val fileName: String,
    val contentDisposition: String? = null,
    val mimeType: String? = null
)

private fun parseSniffedResources(rawJson: String?, pageTitle: String? = null): List<SniffedWebResource> {
    if (rawJson.isNullOrBlank() || rawJson == "null") return emptyList()
    return try {
        // evaluateJavascript 返回带引号的 JSON 字符串，先解一层字符串包装
        val unwrapped = if (rawJson.startsWith("\"") && rawJson.endsWith("\"")) {
            org.json.JSONTokener(rawJson).nextValue().toString()
        } else {
            rawJson
        }
        val array = JSONArray(unwrapped)
        val result = mutableListOf<SniffedWebResource>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val url = obj.optString("url").takeIf { it.isNotBlank() } ?: continue
            val rawTitle = obj.optString("title")
            val type = obj.optString("type").ifBlank { "资源" }
            val isVideo = obj.optBoolean("isVideo", false)
            val suggestedName = if (isVideo) {
                WebDownloadHelper.buildMatchedVideoFileName(
                    url = url,
                    preferredTitle = rawTitle.ifBlank { pageTitle }
                )
            } else {
                WebDownloadHelper.resolveSafeFileName(
                    url = url,
                    fallbackPrefix = rawTitle.ifBlank { pageTitle ?: "download" }
                )
            }
            result.add(
                SniffedWebResource(
                    url = url,
                    title = suggestedName,
                    typeLabel = type,
                    isVideo = isVideo,
                    suggestedFileName = suggestedName
                )
            )
        }
        result
    } catch (_: Exception) {
        emptyList()
    }
}

@Composable
private fun WebDownloadCenterDialog(
    currentUrl: String,
    pageTitle: String,
    sniffedResources: List<SniffedWebResource>,
    isSniffing: Boolean,
    tasks: List<WebDownloadTask>,
    onDownloadUrl: (url: String, fileName: String?) -> Unit,
    onSystemDownload: (url: String, fileName: String?) -> Unit,
    onOpenDownloadedFile: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var manualUrl by remember(currentUrl) { mutableStateOf(currentUrl) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.VideoLibrary, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.width(8.dp))
                Text("网页视频下载与资源嗅探", fontSize = 17.sp, fontWeight = FontWeight.Bold)
            }
        },
        text = {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                item {
                    OutlinedTextField(
                        value = manualUrl,
                        onValueChange = { manualUrl = it },
                        label = { Text("下载链接 / 当前网页地址") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                if (manualUrl.isBlank()) {
                                    Toast.makeText(context, "请输入下载地址", Toast.LENGTH_SHORT).show()
                                } else {
                                    val normalized = BookmarkStore.normalizeUrl(manualUrl)
                                    val defaultName = if (normalized == currentUrl && pageTitle.isNotBlank()) {
                                        "${pageTitle.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(40)}.html"
                                    } else {
                                        null
                                    }
                                    onDownloadUrl(normalized, defaultName)
                                }
                            },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(vertical = 8.dp)
                        ) {
                            Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("立即下载", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                if (manualUrl.isNotBlank()) {
                                    onSystemDownload(BookmarkStore.normalizeUrl(manualUrl), null)
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                        ) {
                            Text("系统下载器", fontSize = 12.sp)
                        }
                    }
                }

                val videoCount = sniffedResources.count { it.isVideo }
                item {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = when {
                            isSniffing && videoCount == 0 -> "正在嗅探网页视频与可下载资源..."
                            videoCount > 0 -> "已捕获本页视频 ($videoCount 个 · 含实时流量嗅探)"
                            else -> "页面资源 (${sniffedResources.size})"
                        },
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                if (sniffedResources.isEmpty() && !isSniffing) {
                    item {
                        Text(
                            text = "暂无捕获到视频流；建议先点击播放网页视频，播放器加载流后会自动嗅探到 MP4 / M3U8 地址",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    items(sniffedResources, key = { it.url }) { res ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (res.isVideo) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(4.dp),
                                    color = if (res.isVideo) {
                                        Color(0xFF00897B).copy(alpha = 0.16f)
                                    } else {
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                                    }
                                ) {
                                    Text(
                                        text = res.typeLabel,
                                        fontSize = 10.sp,
                                        color = if (res.isVideo) Color(0xFF00897B) else MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = res.title,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = res.url,
                                        fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                IconButton(onClick = {
                                    val targetFileName = res.suggestedFileName.ifBlank { res.title }
                                    onDownloadUrl(res.url, targetFileName)
                                }) {
                                    Icon(
                                        Icons.Default.Download,
                                        contentDescription = "下载",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                if (tasks.isNotEmpty()) {
                    item {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "下载任务（保存至 Download/QFileManager）",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    items(tasks, key = { it.id }) { task ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = task.status == WebDownloadStatus.COMPLETED && task.localPath != null) {
                                    task.localPath?.let { onOpenDownloadedFile(it) }
                                }
                        ) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = task.fileName,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = when (task.status) {
                                            WebDownloadStatus.DOWNLOADING -> if (task.totalBytes > 0L) {
                                                "${(task.downloadedBytes * 100 / task.totalBytes).coerceIn(0, 100)}%"
                                            } else if (task.statusDetail.isNotBlank()) {
                                                task.statusDetail
                                            } else {
                                                FileUtils.formatFileSize(task.downloadedBytes)
                                            }
                                            WebDownloadStatus.COMPLETED -> "已完成 · 点击播放/打开"
                                            WebDownloadStatus.FAILED -> "失败"
                                        },
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = when (task.status) {
                                            WebDownloadStatus.DOWNLOADING -> MaterialTheme.colorScheme.primary
                                            WebDownloadStatus.COMPLETED -> Color(0xFF00897B)
                                            WebDownloadStatus.FAILED -> MaterialTheme.colorScheme.error
                                        }
                                    )
                                }
                                if (task.status == WebDownloadStatus.DOWNLOADING) {
                                    Spacer(modifier = Modifier.height(4.dp))
                                    if (task.totalBytes > 0L) {
                                        LinearProgressIndicator(
                                            progress = { (task.downloadedBytes.toFloat() / task.totalBytes).coerceIn(0f, 1f) },
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                    } else {
                                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                    }
                                } else if (task.status == WebDownloadStatus.FAILED && !task.errorMessage.isNullOrBlank()) {
                                    Text(
                                        text = task.errorMessage,
                                        fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭")
            }
        }
    )
}

private fun openUrlInExternalBrowser(context: Context, rawUrl: String) {
    try {
        val target = BookmarkStore.normalizeUrl(rawUrl)
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(target)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    } catch (e: Exception) {
        Toast.makeText(context, "无法打开网页: ${e.message ?: "未找到可用浏览器"}", Toast.LENGTH_SHORT).show()
    }
}

