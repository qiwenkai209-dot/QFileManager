package com.gemini.filemanager

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.VideoFrameDecoder
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.gemini.filemanager.core.background.AppBackgroundKeepAliveManager
import com.gemini.filemanager.core.smb.SmbStreamRegistry
import java.io.File

class FileManagerApp : Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        SmbStreamRegistry.attachAppContext(this)
        // 初始化后台防休眠管理；若系统允许则立即拉起常驻守护服务，否则在 Activity 进入前台时自动激活
        AppBackgroundKeepAliveManager.init(this, startServiceIfAllowed = true)
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.20)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "coil_image_cache"))
                    .maxSizeBytes(128L * 1024L * 1024L)
                    .build()
            }
            .respectCacheHeaders(false)
            .components {
                add(VideoFrameDecoder.Factory())
            }
            .crossfade(true)
            .build()
    }
}
