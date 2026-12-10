package com.nikhil.browser

import android.content.Context
import android.net.Uri
import android.util.Log
import android.webkit.WebResourceResponse
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Brave/uBlock-style content blocker.
 * Uses the same public filter lists (EasyList, EasyPrivacy, uBlock filters, StevenBlack hosts):
 *  - network rules (||host^, path patterns, $third-party, $domain=, $popup, @@exceptions)
 *  - cosmetic rules (##selector, site##selector) injected as CSS at document start
 */
object AdBlocker {
    private const val TAG = "Stealth"
    private const val WEEK = 7L * 24 * 60 * 60 * 1000

    private val LISTS = linkedMapOf(
        "easylist.txt" to "https://easylist.to/easylist/easylist.txt",
        "easyprivacy.txt" to "https://easylist.to/easylist/easyprivacy.txt",
        "ublock.txt" to "https://ublockorigin.github.io/uAssets/filters/filters.txt",
        "ublock-privacy.txt" to "https://ublockorigin.github.io/uAssets/filters/privacy.txt",
        "hosts.txt" to "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts"
    )

    // ---------------- rule model ----------------

    private class Rule(
        val pattern: String,
        val thirdParty: Int,               // 0 any, 1 third-party only, -1 first-party only
        val incl: Array<String>?,
        val excl: Array<String>?
    ) {
        @Volatile private var re: Regex? = null
        private var bad = false

        fun matches(url: String, reqHost: String, pageHost: String?): Boolean {
            if (thirdParty != 0 && pageHost != null) {
                val tp = baseDomain(reqHost) != baseDomain(pageHost)
                if (thirdParty == 1 && !tp) return false
                if (thirdParty == -1 && tp) return false
            }
            if (incl != null || excl != null) {
                val ph = pageHost ?: return false
                if (excl != null && excl.any { hostMatches(ph, it) }) return false
                if (incl != null && incl.none { hostMatches(ph, it) }) return false
            }
            if (pattern.isEmpty()) return true
            if (bad) return false
            val r = re ?: try { toRegex(pattern).also { re = it } } catch (_: Exception) { bad = true; return false }
            return r.containsMatchIn(url)
        }
    }

    private class Index {
        val byToken = HashMap<String, MutableList<Rule>>()
        val noToken = ArrayList<Rule>()
        val hostRules = HashMap<String, MutableList<Rule>>()
        val pureHosts = HashSet<String>()
        var count = 0

        fun add(r: Rule, host: String?) {
            count++
            if (host != null) {
                if (r.thirdParty == 0 && r.incl == null && r.excl == null) pureHosts.add(host)
                else hostRules.getOrPut(host) { ArrayList(1) }.add(r)
                return
            }
            val tok = bestToken(r.pattern)
            if (tok == null) noToken.add(r) else byToken.getOrPut(tok) { ArrayList(2) }.add(r)
        }

        fun match(url: String, reqHost: String, pageHost: String?, tokens: List<String>): Boolean {
            var h = reqHost
            while (true) {
                if (pureHosts.contains(h)) return true
                hostRules[h]?.let { list -> if (list.any { it.matches(url, reqHost, pageHost) }) return true }
                val i = h.indexOf('.')
                if (i < 0) break
                h = h.substring(i + 1)
            }
            for (t in tokens) byToken[t]?.let { list -> if (list.any { it.matches(url, reqHost, pageHost) }) return true }
            for (r in noToken) if (r.matches(url, reqHost, pageHost)) return true
            return false
        }
    }

    private class Snapshot {
        val block = Index()
        val allow = Index()
        val popup = Index()
        val docAllow = HashSet<String>()       // @@||site^$document → filtering off on site
        val hideAllow = HashSet<String>()      // @@||site^$elemhide/$generichide
        val generic = ArrayList<String>()
        val site = HashMap<String, MutableList<String>>()
        @Volatile var genericCss: String? = null
    }

    @Volatile private var snap = Snapshot()
    @Volatile var ready = false
        private set
    val totalBlocked = AtomicInteger(0)

    // ---------------- loading ----------------

    fun init(ctx: Context) {
        val app = ctx.applicationContext
        Thread {
            try {
                loadAll(app)
                val stale = LISTS.keys.any { val f = File(app.filesDir, "f_$it"); !f.exists() || System.currentTimeMillis() - f.lastModified() > WEEK }
                if (stale) {
                    var changed = false
                    for ((name, url) in LISTS) {
                        try {
                            Net.client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                                if (r.isSuccessful) {
                                    val tmp = File(app.filesDir, "f_$name.tmp")
                                    r.body!!.byteStream().use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
                                    if (tmp.length() > 1000) { tmp.renameTo(File(app.filesDir, "f_$name")); changed = true }
                                }
                            }
                        } catch (e: Exception) { Log.w(TAG, "list update failed $name: ${e.message}") }
                    }
                    if (changed) loadAll(app)
                }
            } catch (t: Throwable) { Log.e(TAG, "adblock init", t) }
        }.apply { priority = Thread.MIN_PRIORITY + 1 }.start()
    }

    private fun loadAll(app: Context) {
        val t0 = System.currentTimeMillis()
        val s = Snapshot()
        try { app.assets.open("adhosts.txt").bufferedReader().forEachLine { l -> val h = l.trim().lowercase(); if (h.isNotEmpty() && !h.startsWith("#")) s.block.pureHosts.add(h) } } catch (_: Exception) {}
        for (name in LISTS.keys) {
            val cached = File(app.filesDir, "f_$name")
            try {
                val reader = if (cached.exists() && cached.length() > 1000) cached.bufferedReader()
                             else app.assets.open("filters/$name").bufferedReader()
                reader.use { r -> r.forEachLine { parseLine(s, it) } }
            } catch (_: Exception) { Log.w(TAG, "no list $name") }
        }
        snap = s
        ready = true
        Log.i(TAG, "filters ready in ${System.currentTimeMillis() - t0}ms: block=${s.block.count + s.block.pureHosts.size} " +
                "allow=${s.allow.count} popup=${s.popup.count} generic=${s.generic.size} sites=${s.site.size}")
    }

    private val skipOpts = setOf("csp", "removeparam", "redirect-rule", "rewrite", "header", "permissions", "replace",
        "urltransform", "badfilter", "denyallow", "to", "method", "ipaddress", "uritransform", "responseheader", "urlskip")

    private fun parseLine(s: Snapshot, raw: String) {
        val line = raw.trim()
        if (line.isEmpty() || line[0] == '!' || line[0] == '[') return

        // hosts file format
        if (line.startsWith("0.0.0.0 ") || line.startsWith("127.0.0.1 ")) {
            val h = line.substringAfter(' ').trim().substringBefore(' ').substringBefore('#').lowercase()
            if (h.contains('.') && h != "0.0.0.0" && h != "localhost") s.block.pureHosts.add(h)
            return
        }

        // cosmetic
        val ci = line.indexOf("#")
        if (ci >= 0) {
            val hh = line.indexOf("##")
            if (line.contains("#@#") || line.contains("#?#") || line.contains("#$#") || line.contains("#%#")) return
            if (hh >= 0 && (hh == 0 || line[hh - 1] != '$')) {
                val sel = line.substring(hh + 2).trim()
                if (sel.isEmpty() || sel.startsWith("+js") || sel.startsWith("^") || !cssOk(sel)) return
                val doms = line.substring(0, hh)
                if (doms.isEmpty()) { s.generic.add(sel); return }
                val inc = doms.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() && !it.startsWith("~") }
                if (inc.isEmpty()) { s.generic.add(sel); return }
                for (d in inc) s.site.getOrPut(d.removeSuffix(".*")) { ArrayList(2) }.add(sel)
                return
            }
        }

        // network
        var text = line
        val exception = text.startsWith("@@")
        if (exception) text = text.substring(2)
        if (text.startsWith("/") && text.length > 2 && text.substringBefore('$').endsWith("/")) return // regex rules
        var opts: List<String> = emptyList()
        val di = text.lastIndexOf('$')
        if (di >= 0) {
            val o = text.substring(di + 1)
            if (o.isNotEmpty() && o.all { it.isLetterOrDigit() || it in "~=|,._-*:/" }) {
                opts = o.lowercase().split(',')
                text = text.substring(0, di)
            }
        }
        var tp = 0
        var incl: Array<String>? = null
        var excl: Array<String>? = null
        var popup = false
        var document = false
        var hide = false
        var otherType = false
        for (op in opts) {
            val name = op.substringBefore('=')
            when {
                name in skipOpts -> return
                name == "third-party" || name == "3p" -> tp = 1
                name == "~third-party" || name == "1p" || name == "first-party" || name == "~3p" -> tp = -1
                name == "domain" || name == "from" -> {
                    val ds = op.substringAfter('=').split('|').filter { it.isNotEmpty() }
                    incl = ds.filter { !it.startsWith("~") }.map { it.removeSuffix(".*") }.toTypedArray().takeIf { it.isNotEmpty() }
                    excl = ds.filter { it.startsWith("~") }.map { it.substring(1).removeSuffix(".*") }.toTypedArray().takeIf { it.isNotEmpty() }
                }
                name == "popup" -> popup = true
                name == "document" || name == "doc" || name == "all" -> document = true
                name == "elemhide" || name == "ehide" || name == "generichide" || name == "ghide" -> hide = true
                name == "important" || name == "match-case" || name == "redirect" || name.startsWith("~") -> {}
                else -> otherType = true
            }
        }

        val pat = text.lowercase()
        val host = pureHost(pat)

        if (exception) {
            if ((document || hide) && host != null) {
                if (document) s.docAllow.add(host)
                s.hideAllow.add(host)
                if (!otherType && !popup) return
            }
            if (hide && !document && !otherType) return
            s.allow.add(Rule(pat.removePrefix("*"), tp, incl, excl), host)
            return
        }
        if (popup && !otherType) { s.popup.add(Rule(pat, tp, incl, excl), host); return }
        if (document && !otherType) return // never block whole pages
        if (pat.isEmpty() || pat == "*") { if (incl == null) return }
        if (pat.length < 3 && incl == null) return
        s.block.add(Rule(pat.removePrefix("*").removeSuffix("*"), tp, incl, excl), host)
    }

    private fun pureHost(p: String): String? {
        if (!p.startsWith("||")) return null
        var h = p.substring(2)
        if (h.endsWith("^")) h = h.dropLast(1) else if (h.endsWith("^|")) h = h.dropLast(2) else return null
        if (h.isEmpty() || !h.contains('.') || h.any { !(it.isLetterOrDigit() || it == '.' || it == '-') }) return null
        return h
    }

    private val badCss = listOf(":-abp-", ":has-text(", ":xpath(", ":upward(", ":remove(", ":style(", ":matches-css",
        ":min-text-length", ":watch-attr", ":others(", ":matches-path", ":matches-attr", ":matches-prop", ":contains(", ":nth-ancestor", ":remove-attr", ":remove-class", ":matches-media", ":shadow")

    private fun cssOk(sel: String) = sel.length < 300 && badCss.none { sel.contains(it) } && !sel.contains("{") && !sel.contains("}")

    // ---------------- matching ----------------

    private val badTokens = setOf("com", "http", "https", "www", "net", "org", "html", "php", "js", "css", "jpg", "png", "gif")

    private fun isTokChar(c: Char) = c in 'a'..'z' || c in '0'..'9' || c == '%'

    private fun bestToken(p: String): String? {
        var best: String? = null
        var i = 0
        val n = p.length
        while (i < n) {
            if (!isTokChar(p[i])) { i++; continue }
            val st = i
            while (i < n && isTokChar(p[i])) i++
            val tok = p.substring(st, i)
            val before = if (st == 0) null else p[st - 1]
            val after = if (i >= n) null else p[i]
            val boundedL = when (before) {
                null -> false
                '*' -> false
                '|' -> true
                else -> true
            }
            val boundedR = when (after) {
                null -> false
                '*' -> false
                else -> true
            }
            if (boundedL && boundedR && tok.length >= 3 && tok !in badTokens && (best == null || tok.length > best.length)) best = tok
        }
        return best
    }

    private fun tokens(url: String): List<String> {
        val out = ArrayList<String>(24)
        var i = 0
        val n = url.length
        while (i < n) {
            if (!isTokChar(url[i])) { i++; continue }
            val st = i
            while (i < n && isTokChar(url[i])) i++
            if (i - st >= 3) out.add(url.substring(st, i))
        }
        return out
    }

    private fun toRegex(p: String): Regex {
        var s = p
        val sb = StringBuilder()
        when {
            s.startsWith("||") -> { sb.append("^[a-z][a-z0-9+.-]*://(?:[^/?#]*\\.)?"); s = s.substring(2) }
            s.startsWith("|") -> { sb.append("^"); s = s.substring(1) }
        }
        var end = false
        if (s.endsWith("|")) { end = true; s = s.dropLast(1) }
        for (c in s) {
            when {
                c == '*' -> sb.append(".*")
                c == '^' -> sb.append("(?:[^a-z0-9_.%-]|$)")
                c.isLetterOrDigit() -> sb.append(c)
                else -> sb.append('\\').append(c)
            }
        }
        if (end) sb.append('$')
        return Regex(sb.toString())
    }

    private fun hostMatches(host: String, dom: String) = host == dom || host.endsWith(".$dom")

    private val twoLevel = setOf("co", "com", "net", "org", "gov", "ac", "edu", "gen", "nic", "res", "ind")
    fun baseDomain(host: String): String {
        val p = host.split('.')
        if (p.size <= 2) return host
        val n = p.size
        return if (p[n - 1].length == 2 && p[n - 2] in twoLevel) p.subList(n - 3, n).joinToString(".")
               else p[n - 2] + "." + p[n - 1]
    }

    private fun host(url: String): String? = try { Uri.parse(url).host?.lowercase() } catch (_: Exception) { null }

    private fun siteAllowed(s: Snapshot, pageHost: String?): Boolean {
        var h = pageHost ?: return false
        while (true) {
            if (s.docAllow.contains(h)) return true
            val i = h.indexOf('.')
            if (i < 0) return false
            h = h.substring(i + 1)
        }
    }

    /** Should this sub-resource request be blocked? */
    fun shouldBlock(url: String, pageUrl: String?): Boolean {
        val s = snap
        val lurl = url.lowercase()
        val rh = host(lurl) ?: return false
        val ph = pageUrl?.let { host(it) }
        if (siteAllowed(s, ph)) return false
        val toks = tokens(lurl)
        if (!s.block.match(lurl, rh, ph, toks)) return false
        if (s.allow.match(lurl, rh, ph, toks)) return false
        return true
    }

    /** Is a navigation / popup to [url] an ad? */
    fun isAd(url: String?, pageUrl: String? = null): Boolean {
        if (url == null || !url.startsWith("http")) return false
        val s = snap
        val lurl = url.lowercase()
        val rh = host(lurl) ?: return false
        val ph = pageUrl?.let { host(it) }
        if (siteAllowed(s, ph)) return false
        val toks = tokens(lurl)
        // popup rules + pure ad hosts
        if (s.popup.match(lurl, rh, ph, toks)) return !s.allow.match(lurl, rh, ph, toks)
        var h = rh
        while (true) {
            if (s.block.pureHosts.contains(h)) return true
            val i = h.indexOf('.')
            if (i < 0) break
            h = h.substring(i + 1)
        }
        return false
    }

    /** CSS that hides ad elements for this site (generic + site-specific). */
    fun cssFor(host: String?): String {
        val s = snap
        if (!ready) return ""
        val h0 = host?.lowercase() ?: ""
        var h = h0
        var hideOff = false
        while (h.isNotEmpty()) {
            if (s.hideAllow.contains(h)) { hideOff = true; break }
            val i = h.indexOf('.'); if (i < 0) break; h = h.substring(i + 1)
        }
        if (hideOff) return ""
        val sb = StringBuilder()
        val g = s.genericCss ?: buildString {
            for (sel in s.generic) append(sel).append("{display:none!important}\n")
        }.also { s.genericCss = it }
        sb.append(g)
        h = h0
        while (h.isNotEmpty()) {
            s.site[h]?.forEach { sb.append(it).append("{display:none!important}\n") }
            // also "example.*" style entries stored without suffix
            val dot = h.indexOf('.')
            if (dot > 0) s.site[h.substring(0, dot)]?.forEach { sb.append(it).append("{display:none!important}\n") }
            if (dot < 0) break
            h = h.substring(dot + 1)
        }
        return sb.toString()
    }

    private val authHosts = listOf("google.com", "facebook.com", "apple.com", "microsoft.com", "live.com",
        "twitter.com", "x.com", "github.com", "paypal.com", "razorpay.com", "paytm.com", "phonepe.com", "gov.in", "nic.in")

    /** window.open from page scripts: allow same-site & login/payment popups, block the rest (pop-unders). */
    fun allowOpen(url: String, pageUrl: String?): Boolean {
        if (!url.startsWith("http")) return false
        if (isAd(url, pageUrl)) return false
        val h = host(url) ?: return false
        val ph = pageUrl?.let { host(it) } ?: return true
        if (baseDomain(h) == baseDomain(ph)) return true
        return authHosts.any { hostMatches(h, it) }
    }

    fun blockedResponse(): WebResourceResponse {
        totalBlocked.incrementAndGet()
        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
    }

    /** Runs at document start in every page: popup guard + early ad hiding. */
    const val DOC_START_JS = """
(function(){
 if(window.__stealthStart)return;window.__stealthStart=1;
 var B=window.__stealthAd; if(!B)return;
 var top=(window.top===window);
 if(top){try{
   var css=B.css(location.hostname);
   if(css){var st=document.createElement('style');st.id='__stealth_css';st.textContent=css;
     (document.head||document.documentElement).appendChild(st);}
 }catch(e){}}
 // block pop-ups / pop-unders opened by scripts
 try{
  var o=window.open;
  window.open=function(u){
    try{var abs=new URL(u||'about:blank',location.href).href;
      if(!B.allowOpen(abs,location.href)){return null;}}catch(e){}
    return o.apply(window,arguments);
  };
 }catch(e){}
 // block fake "click anywhere" anchors that open ad tabs
 document.addEventListener('click',function(e){
   try{
    var a=e.target&&e.target.closest?e.target.closest('a[target=_blank],a[target=_new]'):null;
    if(!e.isTrusted&&a){e.preventDefault();e.stopImmediatePropagation();return;}
    if(a&&a.href&&!B.allowPopup(a.href,location.href)){e.preventDefault();e.stopImmediatePropagation();}
   }catch(x){}
 },true);
})();
"""

    /** Hides leftover ad boxes + skips YouTube ads (runs after load). */
    const val HIDE_JS = """
(function(){
 if(window.__stealth)return;window.__stealth=1;
 if(!document.getElementById('__stealth_css')&&window.__stealthAd&&window.top===window){
   try{var css=__stealthAd.css(location.hostname);if(css){var st=document.createElement('style');st.id='__stealth_css';st.textContent=css;(document.head||document.documentElement).appendChild(st);}}catch(e){}
 }
 if(location.hostname.indexOf('youtube')<0)return;
 setInterval(function(){
   var b=document.querySelector('.ytp-ad-skip-button,.ytp-ad-skip-button-modern,.ytp-skip-ad-button');
   if(b)b.click();
   var v=document.querySelector('.ad-showing video');
   if(v&&v.duration&&isFinite(v.duration)){v.currentTime=v.duration;}
 },800);
})();
"""
}
