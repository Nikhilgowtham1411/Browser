package com.nikhil.browser

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceResponse
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

object AdBlocker {
    private const val LIST_URL =
        "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts"
    private const val WEEK = 7L * 24 * 60 * 60 * 1000

    @Volatile private var hosts: Set<String> = emptySet()
    val pageBlocked = AtomicInteger(0)
    val totalBlocked = AtomicInteger(0)

    fun init(ctx: Context) {
        val app = ctx.applicationContext
        Thread {
            val set = HashSet<String>(120_000)
            try {
                app.assets.open("adhosts.txt").bufferedReader().forEachLine { l ->
                    val h = l.trim().lowercase()
                    if (h.isNotEmpty() && !h.startsWith("#")) set.add(h)
                }
            } catch (_: Exception) {}
            val cache = File(app.filesDir, "hosts.txt")
            if (cache.exists()) parseHosts(cache, set)
            hosts = HashSet(set)

            if (!cache.exists() || System.currentTimeMillis() - cache.lastModified() > WEEK) {
                try {
                    Net.client.newCall(Request.Builder().url(LIST_URL).build()).execute().use { r ->
                        if (r.isSuccessful) {
                            val tmp = File(app.filesDir, "hosts.tmp")
                            r.body!!.byteStream().use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
                            tmp.renameTo(cache)
                            parseHosts(cache, set)
                            hosts = HashSet(set)
                        }
                    }
                } catch (_: Exception) {}
            }
        }.start()
    }

    private fun parseHosts(f: File, out: MutableSet<String>) {
        try {
            f.bufferedReader().forEachLine { line ->
                if (line.startsWith("0.0.0.0 ") || line.startsWith("127.0.0.1 ")) {
                    val parts = line.split(Regex("\\s+"))
                    if (parts.size >= 2) {
                        val h = parts[1].lowercase()
                        if (h != "0.0.0.0" && h != "localhost" && h.contains('.')) out.add(h)
                    }
                }
            }
        } catch (_: Exception) {}
    }

    fun isAd(url: String?): Boolean {
        if (url == null) return false
        val host = try { Uri.parse(url).host } catch (_: Exception) { null } ?: return false
        var h = host.lowercase()
        val set = hosts
        while (true) {
            if (set.contains(h)) return true
            val i = h.indexOf('.')
            if (i < 0) return false
            h = h.substring(i + 1)
            if (!h.contains('.')) return false
        }
    }

    fun blockedResponse(): WebResourceResponse {
        pageBlocked.incrementAndGet()
        totalBlocked.incrementAndGet()
        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
    }

    /** Hides leftover ad boxes on the page (cosmetic filtering). */
    const val HIDE_JS = """
(function(){
 if(window.__stealth)return;window.__stealth=1;
 var css='[id^="google_ads"],[id^="div-gpt-ad"],[class*="adsbygoogle"],ins.adsbygoogle,'+
 '[class*="ad-container"],[class*="ad-slot"],[class*="ad_wrapper"],[class*="advert"],'+
 '[id*="taboola"],[class*="taboola"],[id*="outbrain"],[class*="outbrain"],'+
 '[class*="sponsored"],[aria-label="Advertisement"],[data-ad],[data-ad-slot],'+
 'iframe[src*="doubleclick"],iframe[src*="googlesyndication"],.ytp-ad-module,.ytd-ad-slot-renderer,'+
 'ytd-promoted-sparkles-web-renderer,ytd-display-ad-renderer,ytm-promoted-sparkles-web-renderer,ad-slot-renderer'+
 '{display:none!important;height:0!important;}';
 var s=document.createElement('style');s.textContent=css;
 (document.head||document.documentElement).appendChild(s);
 setInterval(function(){
   var b=document.querySelector('.ytp-ad-skip-button,.ytp-ad-skip-button-modern,.ytp-skip-ad-button');
   if(b)b.click();
   var v=document.querySelector('.ad-showing video');
   if(v&&v.duration&&isFinite(v.duration)){v.currentTime=v.duration;}
 },500);
})();
"""
}
