package com.jgx.downloader

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.net.URLEncoder

/** Navegador liviano para páginas que no son descarga directa. Detecta enlaces de descarga. */
class BrowserActivity : Activity() {

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_HINT = "hint"
        private const val HOME = "https://www.google.com/"

        private val AD_HOSTS = listOf(
            "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.com",
            "a.pub.network", "adnxs.com", "popads.net", "popcash.net", "propellerads.com", "adsterra.com",
            "exoclick.com", "juicyads.com", "onclickads.net", "hilltopads.net", "mgid.com", "taboola.com",
            "outbrain.com", "revcontent.com", "trafficjunky.net", "clickadu.com", "adcash.com",
            "highperformanceformat.com", "profitablecpmrate.com", "effectivegatecpm.com", "a-ads.com"
        )

        // Busca enlaces de descarga en la página y los ordena por probabilidad.
        private const val SCAN_JS = """(function(){try{var out=[],seen={};var a=document.querySelectorAll('a[href]');
for(var i=0;i<a.length&&i<3000;i++){var e=a[i],u=e.href||'';if(!/^https?:/i.test(u)||seen[u])continue;
var p=u.split('#')[0].split('?')[0].toLowerCase(),t=(e.textContent||e.title||'').replace(/\s+/g,' ').trim(),s=0;
if(/\.(apk|xapk|apks|apkm)$/.test(p)||/download\d*\.mediafire\.com/.test(u))s=5;
else if(e.hasAttribute('download'))s=4;
else if(/\.(zip|rar|7z|obb|mp4|mkv|avi|mp3|pdf|m3u8?|txt|json)$/.test(p))s=3;
else if(/(descarg|download|baixar|get apk)/i.test(t))s=2;
if(s>0){seen[u]=1;out.push({u:u,t:t.slice(0,80),s:s});}}
out.sort(function(x,y){return y.s-x.s});return JSON.stringify(out.slice(0,25));}catch(x){return '[]';}})()"""
    }

    private class Link(val url: String, val text: String, val score: Int)

    private var web: WebView? = null
    private lateinit var urlBar: EditText
    private lateinit var loadBar: ProgressBar
    private lateinit var foundBar: TextView
    private var found: List<Link> = emptyList()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browser)
        urlBar = findViewById(R.id.urlBar)
        loadBar = findViewById(R.id.loadBar)
        foundBar = findViewById(R.id.foundBar)
        val host = findViewById<FrameLayout>(R.id.webHost)

        val w = try {
            WebView(this)
        } catch (e: Throwable) {
            Ui.toast(this, "Este equipo no tiene WebView instalado: no se puede abrir el navegador")
            finish(); return
        }
        web = w
        host.addView(w, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(true)
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        w.webViewClient = Client()
        w.webChromeClient = Chrome()
        w.setDownloadListener { url, ua, cd, _, _ -> download(url, ua, cd) }

        val btnBack = findViewById<ImageButton>(R.id.btnBack)
        val btnReload = findViewById<ImageButton>(R.id.btnReload)
        val btnScan = findViewById<Button>(R.id.btnScan)
        btnBack.setOnClickListener { goBack() }
        btnReload.setOnClickListener { w.reload() }
        btnScan.setOnClickListener { scan(auto = false) }
        foundBar.setOnClickListener { showFound() }
        Ui.zoomOnFocus(btnBack, btnReload, btnScan, foundBar)
        urlBar.setOnEditorActionListener { _, id, ev ->
            if (id == EditorInfo.IME_ACTION_GO || id == EditorInfo.IME_ACTION_DONE ||
                ev?.keyCode == KeyEvent.KEYCODE_ENTER && ev.action == KeyEvent.ACTION_UP) {
                navigate(urlBar.text.toString()); true
            } else false
        }

        val start = intent.getStringExtra(EXTRA_URL)
        if (intent.getBooleanExtra(EXTRA_HINT, false)) {
            Ui.toast(this, "Esto es una página web, no un archivo. Buscá el botón de descarga o usá «Descargas».")
        }
        if (savedInstanceState == null) w.loadUrl(start ?: HOME) else w.restoreState(savedInstanceState)
        if (start == null) urlBar.requestFocus() else w.requestFocus()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web?.saveState(outState)
    }

    override fun onPause() {
        super.onPause()
        web?.onPause()
        CookieManager.getInstance().flush()
    }

    override fun onResume() {
        super.onResume()
        web?.onResume()
    }

    override fun onDestroy() {
        web?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.stopLoading()
            it.destroy()
        }
        web = null
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = goBack()

    private fun goBack() {
        val w = web
        if (w != null && w.canGoBack()) w.goBack() else finish()
    }

    private fun navigate(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(urlBar.windowToken, 0)
        if (Resolver.isCode(t)) {
            DownloadActivity.start(this, t); return
        }
        val url = if (!t.contains(' ') && t.contains('.')) Resolver.normalizeUrl(t) else null
        web?.loadUrl(url ?: "https://www.google.com/search?q=" + URLEncoder.encode(t, "UTF-8"))
        web?.requestFocus()
    }

    private fun download(url: String, ua: String?, cd: String?) {
        if (!url.startsWith("http")) {
            Ui.toast(this, "Este tipo de descarga no es compatible"); return
        }
        startActivity(Intent(this, DownloadActivity::class.java)
            .putExtra(DownloadActivity.EXTRA_URL, url)
            .putExtra(DownloadActivity.EXTRA_UA, ua)
            .putExtra(DownloadActivity.EXTRA_CD, cd)
            .putExtra(DownloadActivity.EXTRA_COOKIE, CookieManager.getInstance().getCookie(url))
            .putExtra(DownloadActivity.EXTRA_REFERER, web?.url))
    }

    // ------------------------------------------------------------------ detección de descargas

    private fun scan(auto: Boolean) {
        val w = web ?: return
        w.evaluateJavascript(SCAN_JS) { raw ->
            val links = parse(raw)
            found = links
            if (auto) {
                val good = links.count { it.score >= 4 }
                if (good > 0) {
                    foundBar.text = if (good == 1) "1 descarga encontrada · Ver" else "$good descargas encontradas · Ver"
                    foundBar.visibility = View.VISIBLE
                }
            } else if (links.isEmpty()) {
                Ui.toast(this, "No se encontraron enlaces de descarga en esta página")
            } else {
                showFound()
            }
        }
    }

    private fun parse(raw: String?): List<Link> = try {
        val s = JSONTokener(raw ?: "\"[]\"").nextValue() as? String ?: "[]"
        val arr = JSONArray(s)
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Link(o.getString("u"), o.optString("t"), o.optInt("s"))
        }
    } catch (_: Exception) {
        emptyList()
    }

    private fun showFound() {
        val links = found
        if (links.isEmpty()) return
        val labels = links.map { l ->
            val file = Uri.parse(l.url).lastPathSegment ?: l.url
            val t = l.text.ifBlank { file }
            if (t == file) t else "$t\n$file"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Descargas en esta página")
            .setItems(labels) { _, i ->
                val l = links[i]
                if (l.score >= 3) download(l.url, web?.settings?.userAgentString, null)
                else web?.loadUrl(l.url)
            }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    // ------------------------------------------------------------------ clientes WebView

    private fun isAd(url: String): Boolean {
        val h = Uri.parse(url).host?.lowercase() ?: return false
        return AD_HOSTS.any { h == it || h.endsWith(".$it") }
    }

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
            val url = req.url.toString()
            val scheme = req.url.scheme?.lowercase()
            if (scheme == "http" || scheme == "https") return isAd(url)
            try {
                val i = if (scheme == "intent") Intent.parseUri(url, Intent.URI_INTENT_SCHEME) else Intent(Intent.ACTION_VIEW, req.url)
                i.addCategory(Intent.CATEGORY_BROWSABLE)
                i.component = null
                startActivity(i)
            } catch (_: Exception) {
            }
            return true
        }

        override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? =
            if (isAd(req.url.toString())) WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
            else null

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            if (!urlBar.hasFocus()) urlBar.setText(url)
            foundBar.visibility = View.GONE
            found = emptyList()
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (!urlBar.hasFocus()) urlBar.setText(url)
            scan(auto = true)
        }
    }

    private inner class Chrome : WebChromeClient() {
        override fun onProgressChanged(view: WebView, p: Int) {
            loadBar.progress = p
            loadBar.visibility = if (p >= 100) View.INVISIBLE else View.VISIBLE
        }

        // Ventanas nuevas (target=_blank): solo si el usuario hizo clic; se abren en la misma vista.
        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
            if (!isUserGesture) return false
            val temp = WebView(this@BrowserActivity)
            temp.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(v: WebView, req: WebResourceRequest): Boolean {
                    val u = req.url.toString()
                    if (!isAd(u)) web?.loadUrl(u)
                    v.destroy()
                    return true
                }
            }
            temp.setDownloadListener { url, ua, cd, _, _ -> download(url, ua, cd); temp.destroy() }
            (resultMsg.obj as WebView.WebViewTransport).webView = temp
            resultMsg.sendToTarget()
            return true
        }
    }
}
