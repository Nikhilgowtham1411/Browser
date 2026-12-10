package com.nikhil.browser

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.*
import android.widget.*

class MainActivity : Activity() {

    private lateinit var web: WebView
    private lateinit var urlBar: EditText
    private lateinit var progress: ProgressBar
    private lateinit var shield: TextView
    private lateinit var fullscreen: FrameLayout
    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var desktopMode = false
    private var mobileUA = ""
    private var pendingDownload: (() -> Unit)? = null

    private val home = "file:///android_asset/home.html"
    private val privacyHeaders = mapOf("DNT" to "1", "Sec-GPC" to "1")

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Block screenshots / screen recording / recent-apps preview of your browsing
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_main)

        AdBlocker.init(this)

        web = findViewById(R.id.web)
        urlBar = findViewById(R.id.urlBar)
        progress = findViewById(R.id.progress)
        shield = findViewById(R.id.btnShield)
        fullscreen = findViewById(R.id.fullscreen)

        setupWebView()

        findViewById<View>(R.id.btnBack).setOnClickListener { if (web.canGoBack()) web.goBack() }
        findViewById<View>(R.id.btnReload).setOnClickListener { web.reload() }
        findViewById<View>(R.id.btnMenu).setOnClickListener { showMenu(it) }
        shield.setOnClickListener {
            toast("${AdBlocker.pageBlocked.get()} ads/trackers blocked on this page • ${AdBlocker.totalBlocked.get()} this session")
        }
        urlBar.setOnEditorActionListener { _, id, ev ->
            if (id == EditorInfo.IME_ACTION_GO || ev?.keyCode == KeyEvent.KEYCODE_ENTER) {
                go(urlBar.text.toString()); true
            } else false
        }

        val start = intentUrl(intent)
        if (start != null) go(start) else web.loadUrl(home)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intentUrl(intent)?.let { go(it) }
    }

    private fun intentUrl(i: Intent?): String? = when (i?.action) {
        Intent.ACTION_VIEW -> i.dataString
        Intent.ACTION_WEB_SEARCH -> i.getStringExtra("query")
        else -> null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val s = web.settings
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
        @Suppress("DEPRECATION")
        s.saveFormData = false
        if (Build.VERSION.SDK_INT >= 26) s.safeBrowsingEnabled = false // don't send URLs to Google
        // Look like normal Chrome (some sites block "wv")
        mobileUA = s.userAgentString.replace("; wv", "").replace(Regex("Version/\\d+\\.\\d+ "), "")
        s.userAgentString = mobileUA

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(web, false) // kill cross-site tracking cookies

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url.toString()
                if (!request.isForMainFrame && AdBlocker.isAd(u)) return AdBlocker.blockedResponse()
                return null
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                val scheme = uri.scheme?.lowercase() ?: return false
                if (scheme == "http") { // HTTPS-only mode
                    view.loadUrl(uri.toString().replaceFirst("http://", "https://"), privacyHeaders); return true
                }
                if (scheme == "https" || scheme == "file" || scheme == "about" || scheme == "data" || scheme == "blob") {
                    if (AdBlocker.isAd(uri.toString())) { AdBlocker.blockedResponse(); return true }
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
                // tel:, mailto:, upi:, whatsapp: etc → other apps (only on user tap)
                if (request.hasGesture()) {
                    try { startActivity(Intent(Intent.ACTION_VIEW, uri)) } catch (_: Exception) {}
                }
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                AdBlocker.pageBlocked.set(0)
                updateShield()
                if (url != null && !urlBar.hasFocus()) urlBar.setText(displayUrl(url))
            }

            override fun onPageFinished(view: WebView, url: String?) {
                view.evaluateJavascript(AdBlocker.HIDE_JS, null)
                updateShield()
                if (url != null && !urlBar.hasFocus()) urlBar.setText(displayUrl(url))
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                if (url != null && !urlBar.hasFocus()) urlBar.setText(displayUrl(url))
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, p: Int) {
                progress.visibility = if (p < 100) View.VISIBLE else View.GONE
                progress.progress = p
                updateShield()
                if (p > 30) view.evaluateJavascript(AdBlocker.HIDE_JS, null)
            }

            // Popups: only allowed when YOU tapped something, and never ad domains
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                if (!isUserGesture) { AdBlocker.blockedResponse(); updateShield(); return false }
                val temp = WebView(this@MainActivity)
                temp.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                        val u = r.url.toString()
                        if (AdBlocker.isAd(u)) AdBlocker.blockedResponse() else go(u)
                        return true
                    }
                    override fun onPageStarted(v: WebView, url: String?, f: Bitmap?) {
                        if (url != null && url != "about:blank") {
                            if (AdBlocker.isAd(url)) AdBlocker.blockedResponse() else go(url)
                            v.post { v.stopLoading() }
                        }
                    }
                }
                (resultMsg.obj as WebView.WebViewTransport).webView = temp
                resultMsg.sendToTarget()
                return true
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                customView = view; customCallback = callback
                fullscreen.addView(view)
                fullscreen.visibility = View.VISIBLE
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

        web.setDownloadListener { url, ua, cd, mime, _ ->
            if (url.startsWith("blob:") || url.startsWith("data:")) {
                toast("This site uses an in-page download that can't be accelerated"); return@setDownloadListener
            }
            val name = URLUtil.guessFileName(url, cd, mime)
            val task = DownloadTask(
                Downloads.nextId(), url, name, mime, ua ?: mobileUA,
                CookieManager.getInstance().getCookie(url), web.url
            )
            runWithDownloadPermission {
                DownloadService.start(this, task)
                toast("⚡ Turbo download started: $name")
            }
        }
    }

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

    private fun go(input: String) {
        val t = input.trim()
        if (t.isEmpty()) return
        val url = when {
            t.startsWith("http://") -> t.replaceFirst("http://", "https://")
            t.startsWith("https://") || t.startsWith("file:///android_asset") -> t
            !t.contains(' ') && t.contains('.') && !t.endsWith('.') -> "https://$t"
            else -> "https://duckduckgo.com/?q=" + Uri.encode(t)
        }
        web.loadUrl(url, privacyHeaders)
        urlBar.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(urlBar.windowToken, 0)
        web.requestFocus()
    }

    private fun displayUrl(url: String) = if (url.startsWith("file:///android_asset")) "" else url

    private fun updateShield() { shield.text = "🛡 ${AdBlocker.pageBlocked.get()}" }

    private fun showMenu(anchor: View) {
        val pm = PopupMenu(this, anchor)
        pm.menu.add(0, 1, 0, "Home")
        pm.menu.add(0, 2, 1, "Forward")
        pm.menu.add(0, 3, 2, "⚡ Downloads")
        pm.menu.add(0, 4, 3, if (desktopMode) "✓ Desktop site" else "Desktop site")
        pm.menu.add(0, 5, 4, "🔒 Hide from ISP (setup)")
        pm.menu.add(0, 6, 5, "Wipe everything now")
        pm.menu.add(0, 7, 6, "Exit & wipe")
        pm.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> web.loadUrl(home)
                2 -> if (web.canGoForward()) web.goForward()
                3 -> startActivity(Intent(this, DownloadsActivity::class.java))
                4 -> toggleDesktop()
                5 -> showPrivacyHelp()
                6 -> { wipe(); web.loadUrl(home); toast("History, cookies, cache wiped") }
                7 -> { wipe(); finishAndRemoveTask() }
            }
            true
        }
        pm.show()
    }

    private fun toggleDesktop() {
        desktopMode = !desktopMode
        web.settings.userAgentString = if (desktopMode)
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        else mobileUA
        web.reload()
    }

    private fun showPrivacyHelp() {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Hide your browsing from your ISP")
            .setMessage(
                "Already on in this browser:\n" +
                "• No history, cookies or cache kept — wiped every time you exit\n" +
                "• HTTPS-only: page content is encrypted, ISP can't read it\n" +
                "• Downloads use encrypted DNS (Cloudflare DoH)\n" +
                "• Screenshots & recent-apps preview blocked\n\n" +
                "One-time setup (recommended):\n" +
                "Settings → Connection & sharing → Private DNS → enter:\n\n" +
                "dns.adguard-dns.com\n\n" +
                "This encrypts ALL website lookups so your ISP can't see the list of sites you open, " +
                "and also blocks ads in every app.\n\n" +
                "Honest note: your ISP can still see the IP address of servers you connect to. " +
                "To hide even that, use a trusted VPN (e.g. Proton VPN free) together with this browser."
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
        web.clearHistory()
        web.clearCache(true)
        web.clearFormData()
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
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            customView != null -> exitFullscreen()
            web.canGoBack() -> web.goBack()
            else -> { wipe(); @Suppress("DEPRECATION") super.onBackPressed() }
        }
    }

    override fun onDestroy() {
        wipe()
        web.destroy()
        super.onDestroy()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
