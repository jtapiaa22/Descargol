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
    private lateinit var host: FrameLayout
    private lateinit var btnScan: Button
    /**
     * Puntero tipo mouse para manejar la página con las flechas del control. En TV arranca activo; en el resto
     * se activa la primera vez que se usan las flechas (muchos TV Box dicen tener pantalla táctil y no la tienen)
     * y se esconde si se toca la pantalla con el dedo.
     */
    private var cursor: CursorView? = null
    private var cursorOn = false
    private var isTv = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browser)
        Ui.fitSystemBars(this)
        urlBar = findViewById(R.id.urlBar)
        loadBar = findViewById(R.id.loadBar)
        foundBar = findViewById(R.id.foundBar)
        host = findViewById(R.id.webHost)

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
        btnScan = findViewById(R.id.btnScan)
        btnBack.setOnClickListener { goBack() }
        btnReload.setOnClickListener { w.reload() }
        btnScan.setOnClickListener { scan(auto = false) }
        foundBar.setOnClickListener { showFound() }
        Ui.zoomOnFocus(btnBack, btnReload, btnScan, foundBar)
        urlBar.setOnEditorActionListener { _, id, ev ->
            val enter = ev?.keyCode == KeyEvent.KEYCODE_ENTER || ev?.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            when {
                id == EditorInfo.IME_ACTION_GO || id == EditorInfo.IME_ACTION_DONE -> { navigate(urlBar.text.toString()); true }
                // teclado físico: hay que aceptar el DOWN para que Android nos mande el UP
                enter && ev?.action == KeyEvent.ACTION_DOWN -> true
                enter && ev?.action == KeyEvent.ACTION_UP -> { navigate(urlBar.text.toString()); true }
                else -> false
            }
        }

        isTv = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK) ==
            android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
            !packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN)
        val c = CursorView(this)
        cursor = c
        cursorOn = isTv
        host.addView(c, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        c.visibility = View.INVISIBLE
        w.setOnFocusChangeListener { _, has -> c.visibility = if (has && cursorOn) View.VISIBLE else View.INVISIBLE }

        val start = intent.getStringExtra(EXTRA_URL)
        if (intent.getBooleanExtra(EXTRA_HINT, false)) {
            Ui.toast(this, if (isTv) "Mové el cursor con las flechas y apretá OK sobre el botón de descarga."
                else "Esto es una página web, no un archivo. Buscá el botón de descarga o usá «Descargas».")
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

    // ------------------------------------------------------------------ cursor (control remoto)

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val c = cursor
        val w = web
        if (c != null && w != null && w.hasFocus() && !cursorOn && isArrow(e.keyCode) && e.action == KeyEvent.ACTION_DOWN) {
            // Se está usando un control remoto: aparece el cursor (esta primera pulsación solo lo muestra).
            cursorOn = true
            c.visibility = View.VISIBLE
            Ui.toast(this, "Mové el cursor con las flechas y apretá OK para tocar")
            return true
        }
        if (c != null && w != null && w.hasFocus() && cursorOn) {
            val d = resources.displayMetrics.density
            // acelera mientras se mantiene apretada la flecha
            val step = (9f + minOf(e.repeatCount, 14) * 4f) * d
            val down = e.action == KeyEvent.ACTION_DOWN
            when (e.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { if (down) moveCursor(-step, 0f); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { if (down) moveCursor(step, 0f); return true }
                KeyEvent.KEYCODE_DPAD_UP -> { if (down) moveCursor(0f, -step); return true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { if (down) moveCursor(0f, step); return true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (e.action == KeyEvent.ACTION_UP) click() // un solo clic aunque se mantenga apretado
                    return true
                }
                KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    if (down) scrollPage(0f, host.height * 0.8f); return true
                }
                KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                    if (down) scrollPage(0f, -host.height * 0.8f); return true
                }
            }
        }
        return super.dispatchKeyEvent(e)
    }

    private fun isArrow(k: Int) = k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT ||
        k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_DPAD_DOWN

    /** Un toque real con el dedo (los clics del cursor no pasan por acá): en equipos con pantalla, se esconde el cursor. */
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (cursorOn && !isTv && ev.actionMasked == android.view.MotionEvent.ACTION_DOWN &&
            ev.isFromSource(android.view.InputDevice.SOURCE_TOUCHSCREEN)) {
            cursorOn = false
            cursor?.visibility = View.INVISIBLE
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun moveCursor(dx: Float, dy: Float) {
        val c = cursor ?: return
        val w = web ?: return
        val (ox, oy) = c.moveBy(dx, dy)
        val k = 2.5f
        when {
            // arriba de todo: si la página ya no sube, salimos a la barra (botón Descargas)
            oy < 0f -> if (w.canScrollVertically(-1)) scrollPage(0f, oy * k - 40f) else btnScan.requestFocus()
            oy > 0f -> scrollPage(0f, oy * k + 40f)
        }
        if (ox != 0f) scrollPage(ox * k + (if (ox > 0) 40f else -40f), 0f)
    }

    private fun scrollPage(dx: Float, dy: Float) {
        val w = web ?: return
        val d = resources.displayMetrics.density
        w.evaluateJavascript("window.scrollBy(${(dx / d).toInt()},${(dy / d).toInt()})", null)
    }

    /** Simula un toque en la posición del cursor (llega a la página o al aviso de descargas si está encima). */
    private fun click() {
        val c = cursor ?: return
        val x = c.cx
        val y = c.cy
        val t = android.os.SystemClock.uptimeMillis()
        val downEv = android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, x, y, 0)
        val upEv = android.view.MotionEvent.obtain(t, t + 50, android.view.MotionEvent.ACTION_UP, x, y, 0)
        downEv.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        upEv.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        host.dispatchTouchEvent(downEv)
        host.dispatchTouchEvent(upEv)
        downEv.recycle(); upEv.recycle()
        c.flashPress()
    }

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
