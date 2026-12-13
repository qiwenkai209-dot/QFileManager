package com.gemini.filemanager.core.bookmark

import android.net.Uri
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.util.Locale

/**
 * 内置网页浏览器多层广告拦截器：
 * 1. 域名级广告联盟 / 跟踪 SDK / 弹窗跳转拦截
 * 2. 子资源广告路径特征识别拦截（保护主文档防误杀）
 * 3. 流氓 App 广告唤醒 Scheme 拦截
 * 4. 页面加载后 CSS / DOM 广告元素清理脚本
 */
object AdBlocker {

    private val AD_HOST_SUFFIXES: Set<String> = hashSetOf(
        // Google / DoubleClick / YouTube 广告与统计
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "adservice.google.com",
        "adservice.google.cn",
        "google-analytics.com",
        "googletagmanager.com",
        "googletagservices.com",
        "pagead2.googlesyndication.com",
        "tpc.googlesyndication.com",
        "ads.youtube.com",
        "2mdn.net",
        // 国内常见广告联盟与推送 SDK
        "pos.baidu.com",
        "cpro.baidu.com",
        "cpro.baidustatic.com",
        "eclick.baidu.com",
        "bzclk.baidu.com",
        "hm.baidu.com",
        "hmcdn.baidu.com",
        "mobads.baidu.com",
        "mobads-logs.baidu.com",
        "e.qq.com",
        "gdt.qq.com",
        "pgdt.gtimg.cn",
        "mi.gdt.qq.com",
        "v.gdt.qq.com",
        "adsmind.gdtimg.com",
        "qzs.gdtimg.com",
        "pangolin-sdk-toutiao.com",
        "pglstatp-toutiao.com",
        "toblog.ctobsnssdk.com",
        "ad.toutiao.com",
        "tanx.com",
        "mmstat.com",
        "atanx.alicdn.com",
        "unionsy.com",
        "umeng.com",
        "umengcloud.com",
        "lu.sogou.com",
        "theta.sogoucdn.com",
        "galaxy.sogoucdn.com",
        "mediav.com",
        "s.360.cn",
        "e.360.cn",
        "ad.xiaomi.com",
        "ad.mi.com",
        // 海外常见弹窗与信息流广告网络
        "taboola.com",
        "outbrain.com",
        "criteo.com",
        "criteo.net",
        "applovin.com",
        "unityads.unity3d.com",
        "pubmatic.com",
        "rubiconproject.com",
        "openx.net",
        "adnxs.com",
        "smartadserver.com",
        "casalemedia.com",
        "adsrvr.org",
        "advertising.com",
        "amazon-adsystem.com",
        "popads.net",
        "popcash.net",
        "propellerads.com",
        "adsterra.com",
        "monetag.com",
        "exoclick.com",
        "exosrv.com",
        "realsrv.com",
        "juicyads.com",
        "trafficjunky.net",
        "mgid.com",
        "revcontent.com",
        "scorecardresearch.com",
        "quantserve.com",
        "moatads.com",
        "chartbeat.net",
        "hotjar.com",
        "adsafeprotected.com",
        "sharethrough.com",
        "bidswitch.net",
        "adform.net",
        "adroll.com",
        "onclkds.com",
        "acint.net",
        "onclickalgo.com",
        "onclickmax.com",
        "highperformanceformat.com",
        "topcreativeformat.com"
    )

    private val AD_SUBRESOURCE_PATH_MARKERS = listOf(
        "/pagead/",
        "/adserver/",
        "/adsense/",
        "/popunder",
        "/pop_ad",
        "/ads.js",
        "/adframe",
        "/ad_banner",
        "/ad-banner",
        "/floatad",
        "google_ads",
        "show_ads.js"
    )

    private val BLOCKED_APP_SCHEMES = setOf(
        "intent",
        "market",
        "tbopen",
        "baiduboxapp",
        "snssdk",
        "snssdk1128",
        "aweme",
        "kwai",
        "ksnebula",
        "pinduoduo",
        "openapp.jdmobile",
        "meituan",
        "imeituan",
        "eleme",
        "xhsdiscover",
        "bilibili",
        "alipay",
        "alipays"
    )

    fun isAdHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        var current = host.lowercase(Locale.ROOT).trimEnd('.')
        while (current.isNotEmpty()) {
            if (AD_HOST_SUFFIXES.contains(current)) {
                return true
            }
            val dotIdx = current.indexOf('.')
            if (dotIdx < 0 || dotIdx == current.lastIndex) break
            current = current.substring(dotIdx + 1)
        }
        return false
    }

    fun shouldBlockRequest(url: String?, isForMainFrame: Boolean): Boolean {
        if (url.isNullOrBlank()) return false
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "http" && scheme != "https") return false

        val host = uri.host ?: return false
        if (isAdHost(host)) {
            return true
        }

        // 绝不因路径关键字误杀主页面访问
        if (!isForMainFrame) {
            val lowerUrl = url.lowercase(Locale.ROOT)
            if (AD_SUBRESOURCE_PATH_MARKERS.any { lowerUrl.contains(it) }) {
                return true
            }
        }
        return false
    }

    fun isBlockedAppScheme(scheme: String?): Boolean {
        if (scheme.isNullOrBlank()) return false
        return BLOCKED_APP_SCHEMES.contains(scheme.lowercase(Locale.ROOT))
    }

    fun emptyBlockedResponse(): WebResourceResponse {
        return WebResourceResponse(
            "text/plain",
            "utf-8",
            200,
            "Blocked",
            mapOf("Access-Control-Allow-Origin" to "*"),
            ByteArrayInputStream(ByteArray(0))
        )
    }

    /**
     * 注入网页后的轻量级 CSS 与 DOM 广告清理脚本：
     * - 隐藏常见广告容器与广告联盟 iframe
     * - 拦截无交互脚本自动弹窗 window.open
     */
    val INJECT_AD_CLEANUP_JS: String = """
        (function() {
            try {
                if (!document.getElementById('__qfm_adblock_style')) {
                    var style = document.createElement('style');
                    style.id = '__qfm_adblock_style';
                    style.textContent = [
                        'ins.adsbygoogle',
                        '.adsbygoogle',
                        '[id^="google_ads"]',
                        '[id^="div-gpt-ad"]',
                        'iframe[src*="doubleclick.net"]',
                        'iframe[src*="googlesyndication.com"]',
                        'iframe[src*="pos.baidu.com"]',
                        'iframe[src*="cpro.baidu.com"]',
                        'iframe[src*="gdt.qq.com"]',
                        '.ad-banner',
                        '.ad_banner',
                        '.ads-banner',
                        '.popup-ad',
                        '.floating-ad',
                        '.float-ad',
                        '[class*="ad-float"]',
                        '[id*="bottom_ad"]',
                        '[id*="top_ad"]'
                    ].join(',') + '{ display: none !important; visibility: hidden !important; height: 0 !important; width: 0 !important; pointer-events: none !important; }';
                    (document.head || document.documentElement).appendChild(style);
                }
                if (!window.__qfm_open_patched) {
                    window.__qfm_open_patched = true;
                    var rawOpen = window.open;
                    window.open = function(url, name, specs) {
                        if (!url || typeof url !== 'string') return null;
                        var lower = url.toLowerCase();
                        if (lower.indexOf('doubleclick') >= 0 ||
                            lower.indexOf('googlesyndication') >= 0 ||
                            lower.indexOf('popads') >= 0 ||
                            lower.indexOf('popcash') >= 0 ||
                            lower.indexOf('adsterra') >= 0 ||
                            lower.indexOf('exoclick') >= 0 ||
                            lower.indexOf('propellerads') >= 0) {
                            return null;
                        }
                        if (rawOpen) {
                            try { return rawOpen.apply(window, arguments); } catch (e) { return null; }
                        }
                        return null;
                    };
                }
            } catch (e) {}
        })();
    """.trimIndent()
}

