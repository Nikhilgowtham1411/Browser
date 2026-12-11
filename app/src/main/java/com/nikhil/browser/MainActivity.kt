package com.nikhil.browser

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.*
import android.widget.*
import java.util.Collections

private const val SNIFF_JS = """
(function(){
 if(window.__stealthSniff)return;window.__stealthSniff=1;
 var seen={};
 function scan(){try{
  var vs=document.querySelectorAll('video,video source');
  if(vs.length&&window.__stealthMedia&&!seen.__v){seen.__v=1;__stealthMedia.hasVideo();}
  vs.forEach(function(v){
   var s=v.currentSrc||v.src; if(s&&!seen[s]&&s.indexOf('http')==0&&window.__stealthMedia){seen[s]=1;__stealthMedia.found(s);}
  });
  var ifr=document.querySelectorAll('iframe');
  for(var i=0;i<ifr.length;i++){try{var d=ifr[i].contentDocument;if(d)d.querySelectorAll('video').forEach(function(v){var s=v.currentSrc||v.src;if(s&&!seen[s]&&s.indexOf('http')==0){seen[s]=1;__stealthMedia.found(s);}});}catch(e){}}
 }catch(e){}}
 function rep(u){u=u.replace(/\\\//g,'/').replace(/\\u0026/g,'&').replace(/&amp;/g,'&');
  if(!seen[u]&&window.__stealthMedia){seen[u]=1;__stealthMedia.found(u);}}
 window.__stealthDeep=function(){try{
  scan();
  Object.keys(window).forEach(function(k){
   if(k.indexOf('flashvars')==0||k.indexOf('playerObj')==0){var f=window[k];
    if(f&&f.mediaDefinitions)f.mediaDefinitions.forEach(function(d){if(d&&d.videoUrl)rep(d.videoUrl);});}
  });
  var h=document.documentElement.innerHTML,re=/https?:(?:\\?\/){2}[^"'\s<>]+?(?:\.m3u8|\.mp4|get_media)[^"'\s<>]*/gi,m,c=0;
  while((m=re.exec(h))&&c<80){c++;rep(m[0]);}
 }catch(e){}};
 scan(); setInterval(scan,2500);
 setTimeout(window.__stealthDeep,1500);
 document.addEventListener('play',function(){scan();window.__stealthDeep();},true);
})();
"""

class MainActivity : Activity() {

    inner class Tab(val web: WebView) {
        val media: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
        @Volatile var blocked = 0
        @Volatile var hasVideo = false
        @Volatile var pageUrl: String? = null
        var injected = false
        var desktop = false
    }

    inner class MediaBridge(private val tab: Tab) {
        @JavascriptInterface fun found(url: String?) { if (url != null) addMedia(tab, url, true) }
        @JavascriptInterface fun hasVideo() {
            tab.hasVideo = true
            if (tab === cur) runOnUiThread { updateFab() }
        }
    }

    inner class AdBridge(private val tab: Tab) {
        @JavascriptInterface fun css(host: String?): String = try { AdBlocker.cssFor(host) } catch (_: Throwable) { "" }
        @JavascriptInterface fun allowPopup(url: String?, page: String?): Boolean {
            val ok = url == null || !AdBlocker.isAd(url, page)
            if (!ok) blockedPopup(tab)
            return ok
        }
        @JavascriptInterface fun allowOpen(url: String?, page: String?): Boolean {
            val ok = url != null && AdBlocker.allowOpen(url, page)
            if (!ok) { Log.d("Stealth", "blocked popup $url"); blockedPopup(tab) }
            return ok
        }
    }

    private fun blockedPopup(tab: Tab) {
        tab.blocked++
        AdBlocker.totalBlocked.incrementAndGet()
        if (tab === cur) runOnUiThread { updateShield() }
    }

    private val tabs = ArrayList<Tab>()
    private lateinit var cur: Tab
    private val web: WebView get() = cur.web

    private lateinit var container: FrameLayout
    private lateinit var urlBar: EditText
    private lateinit var progress: ProgressBar
    private lateinit var shield: TextView
    private lateinit var fullscreen: FrameLayout
    private lateinit var fab: TextView
    private lateinit var tabBtn: TextView
    private lateinit var prefs: SharedPreferences

    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var mobileUA = ""
    private var pendingDownload: (() -> Unit)? = null

    private val mediaExt = Regex("\\.(mp4|webm|mkv|mov|m4v|3gp|flv)(\\?|/|&|$)", RegexOption.IGNORE_CASE)
    private val segmentExt = Regex("\\.(ts|m4s|aac|m4a|mp3|vtt|key|jpg|jpeg|png|gif|webp|js|css)(\\?|$)", RegexOption.IGNORE_CASE)
    private val privacyHeaders = mapOf("DNT" to "1", "Sec-GPC" to "1")
    private val desktopUA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val engines = linkedMapOf(
        "google" to ("Google" to "https://www.google.com/search?q="),
        "bing" to ("Bing" to "https://www.bing.com/search?q="),
        "ddg" to ("DuckDuckGo" to "https://duckduckgo.com/?q="),
        "brave" to ("Brave" to "https://search.brave.com/search?q=")
    )
    private val engine get() = prefs.getString("engine", "google") ?: "google"
    private fun homeUrl() = "file:///android_asset/home.html?e=$engine"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!isTestMode()) window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        window.setFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED, WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("settings", MODE_PRIVATE)

        AdBlocker.init(this)

        container = findViewById(R.id.webContainer)
        urlBar = findViewById(R.id.urlBar)
        progress = findViewById(R.id.progress)
        shield = findViewById(R.id.btnShield)
        fullscreen = findViewById(R.id.fullscreen)
        fab = findViewById(R.id.fabVideo)
        tabBtn = findViewById(R.id.btnTabs)

        fab.setOnClickListener { showVideoOptions() }
        tabBtn.setOnClickListener { showTabs() }
        findViewById<View>(R.id.btnBack).setOnClickListener { if (web.canGoBack()) web.goBack() }
        findViewById<View>(R.id.btnReload).setOnClickListener { web.reload() }
        findViewById<View>(R.id.btnMenu).setOnClickListener { showMenu(it) }
        shield.setOnClickListener {
            toast("${cur.blocked} ads/trackers blocked on this page • ${AdBlocker.totalBlocked.get()} total")
        }
        urlBar.setOnEditorActionListener { _, id, ev ->
            if (id == EditorInfo.IME_ACTION_GO || ev?.keyCode == KeyEvent.KEYCODE_ENTER) {
                go(urlBar.text.toString()); true
            } else false
        }

        if (Build.VERSION.SDK_INT >= 24) {
            try {
                ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
                    override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                        val u = request.url.toString()
                        if (AdBlocker.shouldBlock(u, if (::cur.isInitialized) cur.pageUrl else null)) return AdBlocker.blockedResponse()
                        if (::cur.isInitialized) {
                            val range = request.requestHeaders["Range"] ?: request.requestHeaders["range"]
                            addMedia(cur, u, range != null && range.trim() == "bytes=0-")
                        }
                        return null
                    }
                })
            } catch (_: Throwable) {}
        }

        newTab(intentUrl(intent))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val testHls = intent.getStringExtra("testHls")
        if (testHls != null && isTestMode()) {
            val t = DownloadTask(Downloads.nextId(), testHls, "hls-test.mp4", null, mobileUA, null, null)
            t.hlsVideo = testHls
            DownloadService.start(this, t); return
        }
        intentUrl(intent)?.let { newTab(it) }
    }

    private fun intentUrl(i: Intent?): String? = when (i?.action) {
        Intent.ACTION_VIEW -> i.dataString
        Intent.ACTION_WEB_SEARCH -> i.getStringExtra("query")
        else -> null
    }

    // ---------------- tabs ----------------

    private fun createTab(): Tab {
        val w = WebView(this)
        val t = Tab(w)
        configure(t)
        tabs.add(t)
        updateTabBtn()
        return t
    }

    private fun newTab(input: String?) {
        val t = createTab()
        switchTo(t)
        if (input == null) w(t).loadUrl(homeUrl()) else go(input)
    }

    private fun w(t: Tab) = t.web

    private fun switchTo(t: Tab) {
        if (::cur.isInitialized && cur !== t) {
            cur.web.onPause()
            container.removeView(cur.web)
        }
        cur = t
        if (t.web.parent == null) container.addView(t.web, FrameLayout.LayoutParams(-1, -1))
        t.web.onResume()
        urlBar.setText(displayUrl(t.web.url))
        progress.visibility = View.GONE
        updateShield(); updateFab(); updateTabBtn()
    }

    private fun closeTab(t: Tab) {
        val idx = tabs.indexOf(t)
        if (idx < 0) return
        tabs.removeAt(idx)
        container.removeView(t.web)
        t.web.stopLoading()
        t.web.destroy()
        if (tabs.isEmpty()) newTab(null)
        else if (t === cur) switchTo(tabs[minOf(idx, tabs.size - 1)])
        updateTabBtn()
    }

    private fun updateTabBtn() { tabBtn.text = tabs.size.toString() }

    private fun showTabs() {
        val d = resources.displayMetrics.density
        val list = ListView(this)
        lateinit var dialog: AlertDialog
        val adapter = object : BaseAdapter() {
            override fun getCount() = tabs.size
            override fun getItem(p: Int) = tabs[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, cv: View?, parent: ViewGroup): View {
                val t = tabs[p]
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding((16 * d).toInt(), (10 * d).toInt(), (6 * d).toInt(), (10 * d).toInt())
                    if (t === cur) setBackgroundColor(0x223DDC97)
                }
                val texts = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
                texts.addView(TextView(this@MainActivity).apply {
                    text = t.web.title?.takeIf { it.isNotBlank() && !it.startsWith("Stealth") } ?: "New tab"
                    setTextColor(0xFFE6EDF3.toInt()); textSize = 15f; maxLines = 1
                })
                texts.addView(TextView(this@MainActivity).apply {
                    text = displayUrl(t.web.url).ifEmpty { "Home" }
                    setTextColor(0xFF8B949E.toInt()); textSize = 12f; maxLines = 1
                })
                row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(TextView(this@MainActivity).apply {
                    text = "✕"; textSize = 18f; setTextColor(0xFFE6EDF3.toInt()); gravity = Gravity.CENTER
                    setPadding((14 * d).toInt(), (6 * d).toInt(), (14 * d).toInt(), (6 * d).toInt())
                    setOnClickListener {
                        closeTab(t)
                        notifyDataSetChanged()
                    }
                })
                row.setOnClickListener { switchTo(t); dialog.dismiss() }
                return row
            }
        }
        list.adapter = adapter
        dialog = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Tabs")
            .setView(list)
            .setPositiveButton("+ New tab") { _, _ -> newTab(null) }
            .setNeutralButton("Close all") { _, _ -> closeAllTabs() }
            .setNegativeButton("Done", null)
            .show()
    }

    private fun closeAllTabs() {
        tabs.toList().forEach { container.removeView(it.web); it.web.destroy() }
        tabs.clear()
        newTab(null)
    }

    // ---------------- webview setup ----------------

    @SuppressLint("SetJavaScriptEnabled")
    private fun configure(tab: Tab) {
        val w = tab.web
        val s = w.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = false
        s.setGeolocationEnabled(false)
        s.allowFileAccess = false
        s.allowContentAccess = true
        s.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        s.javaScriptCanOpenWindowsAutomatically = false
        s.setSupportMultipleWindows(true)
        s.mediaPlaybackRequiresUserGesture = true
        s.loadWithOverviewMode = true
        s.useWideViewPort = true
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.cacheMode = WebSettings.LOAD_DEFAULT
        s.offscreenPreRaster = true            // smoother scrolling
        @Suppress("DEPRECATION")
        s.saveFormData = false
        if (Build.VERSION.SDK_INT >= 26) {
            s.safeBrowsingEnabled = false
            w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true)
        }
        if (mobileUA.isEmpty())
            mobileUA = s.userAgentString.replace("; wv", "").replace(Regex("Version/\\d+\\.\\d+ "), "")
        s.userAgentString = mobileUA
        w.overScrollMode = View.OVER_SCROLL_NEVER
        w.setBackgroundColor(0xFF0E1116.toInt())

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, false)
        w.addJavascriptInterface(MediaBridge(tab), "__stealthMedia")
        w.addJavascriptInterface(AdBridge(tab), "__stealthAd")
        if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try { androidx.webkit.WebViewCompat.addDocumentStartJavaScript(w, AdBlocker.DOC_START_JS, setOf("*")) }
            catch (e: Throwable) { Log.w("Stealth", "doc start script failed", e) }
        }

        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (request.isForMainFrame) return null
                val u = request.url.toString()
                if (AdBlocker.shouldBlock(u, tab.pageUrl)) {
                    tab.blocked++
                    return AdBlocker.blockedResponse()
                }
                val range = request.requestHeaders["Range"] ?: request.requestHeaders["range"]
                addMedia(tab, u, range != null && range.trim() == "bytes=0-")
                return null
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                val scheme = uri.scheme?.lowercase() ?: return false
                if (scheme == "http") {
                    view.loadUrl(uri.toString().replaceFirst("http://", "https://"), privacyHeaders); return true
                }
                if (scheme == "https" || scheme == "file" || scheme == "about" || scheme == "data" || scheme == "blob") {
                    if (request.isForMainFrame && AdBlocker.isAd(uri.toString(), view.url)) {
                        Log.d("Stealth", "blocked ad navigation $uri"); tab.blocked++; AdBlocker.blockedResponse(); return true
                    }
                    return false
                }
                if (scheme == "intent") {
                    try {
                        val i = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                        val fb = i.getStringExtra("browser_fallback_url")
                        try { i.addCategory(Intent.CATEGORY_BROWSABLE); i.component = null; i.selector = null; startActivity(i) }
                        catch (_: Exception) { if (fb != null) view.loadUrl(fb) }
                    } catch (_: Exception) {}
                    return true
                }
                if (request.hasGesture()) {
                    try { startActivity(Intent(Intent.ACTION_VIEW, uri)) } catch (_: Exception) {}
                }
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                // popup/new tab that turns out to be an ad → close it
                if (url != null && AdBlocker.isAd(url) && !view.canGoBack() && tabs.size > 1) {
                    tab.blocked++; AdBlocker.blockedResponse()
                    view.post { closeTab(tab) }
                    return
                }
                tab.blocked = 0
                tab.pageUrl = url
                tab.injected = false
                if (!androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT))
                    view.evaluateJavascript(AdBlocker.DOC_START_JS, null)
                tab.hasVideo = false
                tab.media.clear()
                if (tab === cur) {
                    updateShield(); updateFab()
                    if (!urlBar.hasFocus()) urlBar.setText(displayUrl(url))
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                inject(tab)
                if (tab === cur) {
                    updateShield()
                    if (!urlBar.hasFocus()) urlBar.setText(displayUrl(url))
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) Log.w("Stealth", "page error ${error.errorCode} ${error.description} ${request.url}")
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                if (tab === cur && !urlBar.hasFocus()) urlBar.setText(displayUrl(url))
            }
        }

        w.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, p: Int) {
                if (tab === cur) {
                    progress.visibility = if (p < 100) View.VISIBLE else View.GONE
                    progress.progress = p
                    updateShield()
                }
                if (p >= 60 && !tab.injected) inject(tab)
            }

            // New windows → new tab (only when YOU tapped something)
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                if (!isUserGesture) { tab.blocked++; AdBlocker.blockedResponse(); updateShield(); return false }
                val nt = createTab()
                (resultMsg.obj as WebView.WebViewTransport).webView = nt.web
                resultMsg.sendToTarget()
                switchTo(nt)
                return true
            }

            override fun onCloseWindow(window: WebView) {
                tabs.firstOrNull { it.web === window }?.let { closeTab(it) }
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                customView = view; customCallback = callback
                fullscreen.addView(view)
                fullscreen.visibility = View.VISIBLE
                fab.visibility = View.GONE
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
            }

            override fun onHideCustomView() { exitFullscreen() }

            override fun onShowFileChooser(v: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = cb
                return try { startActivityForResult(params.createIntent(), 77); true }
                catch (_: Exception) { fileCallback = null; false }
            }

            override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback) {
                callback.invoke(origin, false, false)
            }
        }

        w.setDownloadListener { url, ua, cd, mime, len ->
            Log.i("Stealth", "download listener: $url mime=$mime len=$len cd=$cd")
            if (url.startsWith("blob:") || url.startsWith("data:")) {
                toast("This site uses an in-page download that can't be accelerated"); return@setDownloadListener
            }
            val name = URLUtil.guessFileName(url, cd, mime)
            val task = DownloadTask(
                Downloads.nextId(), url, name, mime, ua ?: mobileUA,
                CookieManager.getInstance().getCookie(url), w.url
            )
            runWithDownloadPermission {
                DownloadService.start(this, task)
                toast("⚡ Turbo download started: $name")
            }
            // a tab opened only to trigger a download → close it
            if (!w.canGoBack() && (w.url == null || w.url == "about:blank") && tabs.size > 1) w.post { closeTab(tab) }
        }
    }

    private fun inject(tab: Tab) {
        tab.injected = true
        tab.web.evaluateJavascript(AdBlocker.HIDE_JS + SNIFF_JS, null)
    }

    private fun addMedia(tab: Tab, url: String, likelyMedia: Boolean = false) {
        if (!url.startsWith("http")) return
        val clean = url.substringBefore('#')
        val isHls = clean.contains(".m3u8", true)
        if (!isHls) {
            if (segmentExt.containsMatchIn(clean)) return
            if (!likelyMedia && !clean.contains("get_media") && !mediaExt.containsMatchIn(clean)) return
        }
        if (AdBlocker.isAd(url)) return
        if (tab.media.add(url)) {
            Log.d("Stealth", "media found: ${url.take(160)}")
            if (tab === cur) runOnUiThread { updateFab() }
        }
    }

    private fun updateFab() {
        val n = cur.media.size
        fab.visibility = if ((n > 0 || cur.hasVideo) && customView == null) View.VISIBLE else View.GONE
        fab.text = if (n > 1) "⬇ Video ($n)" else "⬇ Video"
    }

    private fun updateShield() {
        val txt = "🛡 ${cur.blocked}"
        if (shield.text != txt) shield.text = txt
    }

    // ---------------- permissions / results ----------------

    private fun runWithDownloadPermission(action: () -> Unit) {
        val need = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT <= 28 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
            need += Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (need.isEmpty()) { action(); return }
        pendingDownload = action
        requestPermissions(need.toTypedArray(), 42)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (code == 42) {
            val storageDenied = perms.indices.any {
                perms[it] == Manifest.permission.WRITE_EXTERNAL_STORAGE && res[it] != PackageManager.PERMISSION_GRANTED
            }
            if (storageDenied) toast("Storage permission needed to save downloads")
            else pendingDownload?.invoke()
            pendingDownload = null
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 77) {
            fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            fileCallback = null
        }
    }

    // ---------------- navigation ----------------

    private fun go(input: String) {
        Log.i("Stealth", "go: $input")
        val t = input.trim()
        if (t.isEmpty()) return
        val url = when {
            t.startsWith("http://") -> t.replaceFirst("http://", "https://")
            t.startsWith("https://") || t.startsWith("file:///android_asset") -> t
            !t.contains(' ') && Regex("\\.[a-zA-Z]{2,}").containsMatchIn(t) && !t.endsWith('.') -> "https://$t"
            else -> engines[engine]!!.second + Uri.encode(t)
        }
        web.loadUrl(url, privacyHeaders)
        urlBar.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(urlBar.windowToken, 0)
        web.requestFocus()
    }

    private fun displayUrl(url: String?) = if (url == null || url.startsWith("file:///android_asset") || url == "about:blank") "" else url

    private fun showMenu(anchor: View) {
        val pm = PopupMenu(this, anchor)
        val m = pm.menu
        m.add(0, 10, 0, "+ New tab")
        m.add(0, 11, 1, "Tabs (${tabs.size})")
        m.add(0, 1, 2, "Home")
        m.add(0, 2, 3, "Forward")
        m.add(0, 3, 4, "⚡ Downloads")
        m.add(0, 12, 4, "⬇ Download video on this page")
        m.add(0, 8, 5, "Search engine: ${engines[engine]!!.first}")
        m.add(0, 9, 6, "Download connections: ${prefs.getInt("conn", 16)}")
        m.add(0, 4, 7, if (cur.desktop) "✓ Desktop site" else "Desktop site")
        m.add(0, 5, 8, "🔒 Hide from ISP (setup)")
        m.add(0, 6, 9, "Wipe everything now")
        m.add(0, 7, 10, "Exit & wipe")
        pm.setOnMenuItemClickListener {
            when (it.itemId) {
                10 -> newTab(null)
                11 -> showTabs()
                1 -> web.loadUrl(homeUrl())
                2 -> if (web.canGoForward()) web.goForward()
                3 -> startActivity(Intent(this, DownloadsActivity::class.java))
                4 -> toggleDesktop()
                5 -> showPrivacyHelp()
                6 -> { wipe(); closeAllTabs(); toast("History, cookies, cache wiped") }
                7 -> { wipe(); finishAndRemoveTask() }
                8 -> chooseEngine()
                9 -> chooseConnections()
                12 -> showVideoOptions()
            }
            true
        }
        pm.show()
    }

    private fun chooseEngine() {
        val keys = engines.keys.toList()
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Search engine")
            .setSingleChoiceItems(keys.map { engines[it]!!.first }.toTypedArray(), keys.indexOf(engine)) { d, i ->
                prefs.edit().putString("engine", keys[i]).apply()
                d.dismiss()
                if (displayUrl(web.url).isEmpty()) web.loadUrl(homeUrl())
            }.show()
    }

    private fun chooseConnections() {
        val opts = intArrayOf(4, 8, 16, 24, 32)
        val now = prefs.getInt("conn", 16)
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Connections per download")
            .setSingleChoiceItems(opts.map { "$it connections" + if (it == 16) " (recommended)" else "" }.toTypedArray(),
                opts.indexOf(now).coerceAtLeast(0)) { d, i ->
                prefs.edit().putInt("conn", opts[i]).apply(); d.dismiss()
            }.show()
    }

    private fun toggleDesktop() {
        cur.desktop = !cur.desktop
        web.settings.userAgentString = if (cur.desktop) desktopUA else mobileUA
        web.reload()
    }

    private fun showPrivacyHelp() {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Hide your browsing from your ISP")
            .setMessage(
                "Already on in this browser:\n" +
                "• No history, cookies or cache kept — wiped every time you exit\n" +
                "• HTTPS-only: page content is encrypted, ISP can't read it\n" +
                "• Downloads use encrypted DNS (DNS-over-HTTPS)\n" +
                "• Screenshots & recent-apps preview blocked\n\n" +
                "One-time setup (recommended):\n" +
                "Settings → Connection & sharing → Private DNS → enter:\n\n" +
                "dns.adguard-dns.com\n\n" +
                "This encrypts ALL website lookups so your ISP can't see the list of sites you open, " +
                "and also blocks ads in every app.\n\n" +
                "Honest note: your ISP can still see the IP address of servers you connect to. " +
                "To hide even that, use a trusted VPN together with this browser."
            )
            .setPositiveButton("Open settings") { _, _ ->
                try { startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) }
                catch (_: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
            }
            .setNeutralButton("Copy DNS") { _, _ ->
                val cb = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cb.setPrimaryClip(android.content.ClipData.newPlainText("dns", "dns.adguard-dns.com"))
                toast("Copied: dns.adguard-dns.com")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun wipe() {
        tabs.forEach { it.web.clearHistory(); it.web.clearFormData() }
        if (tabs.isNotEmpty()) tabs[0].web.clearCache(true)
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()
        WebViewDatabase.getInstance(this).clearHttpAuthUsernamePassword()
        @Suppress("DEPRECATION")
        WebViewDatabase.getInstance(this).clearFormData()
    }

    private fun exitFullscreen() {
        customView?.let { fullscreen.removeView(it) }
        customView = null
        fullscreen.visibility = View.GONE
        customCallback?.onCustomViewHidden()
        customCallback = null
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        updateFab()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            customView != null -> exitFullscreen()
            web.canGoBack() -> web.goBack()
            tabs.size > 1 -> closeTab(cur)
            else -> { wipe(); @Suppress("DEPRECATION") super.onBackPressed() }
        }
    }

    override fun onPause() { super.onPause(); if (::cur.isInitialized) cur.web.onPause() }
    override fun onResume() { super.onResume(); if (::cur.isInitialized) cur.web.onResume() }

    override fun onDestroy() {
        wipe()
        tabs.forEach { it.web.destroy() }
        tabs.clear()
        super.onDestroy()
    }

    // ---------------- video downloader ----------------

    private data class Option(val label: String, val url: String, val hls: Boolean, val audio: String?, val quality: String)

    private fun pageTitle(): String {
        val t = (web.title ?: "video").replace(Regex("[\\\\/:*?\"<>|#&'%]"), " ").replace(Regex("\\s+"), " ").trim()
        return t.take(80).ifEmpty { "video" }
    }

    private fun showVideoOptions() {
        // deep scan page source + player data first, then collect
        web.evaluateJavascript("window.__stealthDeep&&__stealthDeep()", null)
        val dlg = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Finding video qualities…").setMessage("Scanning page…").show()
        fab.postDelayed({ collectOptions(dlg) }, 700)
    }

    private fun collectOptions(dlg: AlertDialog) {
        val found = synchronized(cur.media) { cur.media.toList() }
        if (found.isEmpty()) {
            dlg.dismiss()
            web.evaluateJavascript("(function(){var v=document.querySelector('video');if(v){v.play();}})()", null)
            toast("Video play avvanivvandi (2-3 sec), tarvata malli tap cheyyandi")
            return
        }
        val title = pageTitle()
        val ua = web.settings.userAgentString
        val referer = web.url
        // priority: player data / HLS first, then direct files
        val ordered = found.sortedBy {
            when {
                it.contains("get_media") -> 0
                it.contains(".m3u8", true) -> 1
                else -> 2
            }
        }.take(24)
        Thread {
            val opts = Collections.synchronizedList(ArrayList<Option>())
            val children: MutableSet<String> = Collections.synchronizedSet(HashSet())
            val errors = Collections.synchronizedList(ArrayList<String>())
            val probe = DownloadTask(0, "", "", null, ua, null, referer)
            val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
            for (u in ordered) pool.execute {
                try {
                    when {
                        u.contains("get_media") -> {
                            val body = Net.client.newCall(probeReq(probe, u)).execute().use { it.body?.string() ?: "" }
                            val arr = org.json.JSONArray(body.trim())
                            for (i in 0 until arr.length()) {
                                val o = arr.getJSONObject(i)
                                val vu = o.optString("videoUrl").takeIf { it.startsWith("http") } ?: continue
                                val q = o.opt("quality")?.toString()?.trim('[', ']', '"')?.takeIf { it.isNotEmpty() }?.let { "${it}p" } ?: ""
                                val hls = vu.contains(".m3u8", true) || o.optString("format") == "hls"
                                opts += Option(if (hls) "🎬 $q (stream)" else "📼 MP4 $q", vu, hls, null, q)
                            }
                        }
                        u.contains(".m3u8", true) -> {
                            val text = try {
                                Net.client.newCall(probeReq(probe, u)).execute().use { r ->
                                    if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code}")
                                    r.body?.string() ?: ""
                                }
                            } catch (e: Exception) { errors += (e.message ?: "error"); "" }
                            if (Hls.isMaster(text)) {
                                Hls.parseMaster(u, text).forEach { v ->
                                    children += v.url
                                    val q = if (v.height > 0) "${v.height}p" else "auto"
                                    val mb = if (v.bandwidth > 0) String.format(" • %.1f Mbps", v.bandwidth / 1e6) else ""
                                    opts += Option("🎬 $q$mb (stream)", v.url, true, v.audioUrl, q)
                                }
                            } else {
                                val q = Regex("(\\d{3,4})[pP]").find(u)?.groupValues?.get(1)?.let { "${it}p" } ?: ""
                                opts += Option("🎬 Stream video $q".trim(), u, true, null, q)
                            }
                        }
                        else -> {
                            var size = -1L
                            try {
                                Net.client.newCall(probeReq(probe, u, true)).execute().use { r ->
                                    if (r.isSuccessful) size = r.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: r.body?.contentLength() ?: -1
                                    else errors += "HTTP ${r.code}"
                                }
                            } catch (e: Exception) { errors += (e.message ?: "error") }
                            val q = Regex("(\\d{3,4})[pP]").find(u)?.groupValues?.get(1)?.let { "${it}p" } ?: ""
                            val ext = mediaExt.find(u)?.groupValues?.get(1)?.uppercase() ?: "VIDEO"
                            val sz = if (size > 0) " • " + DownloadTask.fmtSize(size) else ""
                            if (size < 0 || size > 1_000_000) opts += Option("📼 $ext $q$sz".replace("  ", " "), u, false, null, q)
                        }
                    }
                } catch (e: Exception) { errors += (e.message ?: "error") }
            }
            pool.shutdown()
            pool.awaitTermination(25, java.util.concurrent.TimeUnit.SECONDS)
            val finalOpts = synchronized(opts) { opts.toList() }
                .filter { !(it.label.startsWith("🎬 Stream video") && it.url in children) }
                .distinctBy { it.url }
                .sortedByDescending { it.quality.removeSuffix("p").toIntOrNull() ?: 0 }
            runOnUiThread {
                dlg.dismiss()
                if (isFinishing) return@runOnUiThread
                if (finalOpts.isEmpty()) {
                    val why = errors.firstOrNull()?.let { " ($it)" } ?: ""
                    AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                        .setTitle("Video dorakaledu$why")
                        .setMessage("• Video ni konchem play cheyyandi, tarvata malli try cheyyandi\n" +
                                "• Site block ayyi unte WARP (1.1.1.1) on cheyyandi\n" +
                                "• Netflix/Hotstar lanti DRM videos save avvavu")
                        .setPositiveButton("OK", null).show()
                    return@runOnUiThread
                }
                AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("⬇ Download video")
                    .setItems(finalOpts.map { it.label }.toTypedArray()) { _, i -> startVideo(finalOpts[i], title, ua, referer) }
                    .setNegativeButton("Close", null)
                    .show()
            }
        }.start()
    }

    private fun probeReq(t: DownloadTask, url: String, range: Boolean = false): okhttp3.Request {
        val b = okhttp3.Request.Builder().url(url).header("Accept", "*/*").header("Accept-Encoding", "identity")
        t.userAgent?.let { b.header("User-Agent", it) }
        t.referer?.takeIf { it.startsWith("http") }?.let { b.header("Referer", it) }
        CookieManager.getInstance().getCookie(url)?.let { b.header("Cookie", it) }
        if (range) b.header("Range", "bytes=0-0")
        return b.build()
    }

    private fun startVideo(o: Option, title: String, ua: String, referer: String?) {
        val q = if (o.quality.isNotEmpty()) " ${o.quality}" else ""
        val ext = if (o.hls) "mp4" else (mediaExt.find(o.url)?.groupValues?.get(1)?.lowercase() ?: "mp4")
        val task = DownloadTask(Downloads.nextId(), o.url, "$title$q.$ext", if (o.hls) null else "video/$ext",
            ua, CookieManager.getInstance().getCookie(o.url), referer)
        if (o.hls) { task.hlsVideo = o.url; task.hlsAudio = o.audio }
        runWithDownloadPermission {
            DownloadService.start(this, task)
            toast("⚡ Downloading: ${task.fileName}")
        }
    }

    @SuppressLint("PrivateApi")
    private fun isTestMode(): Boolean = try {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            .invoke(null, "debug.stealth.test") == "1"
    } catch (_: Throwable) { false }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
