package me.gabix.mvplauncher

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.util.concurrent.Executors

/**
 * Microsoft-fiók bejelentkezés a PojavLauncher-féle folyamattal.
 *
 * A [WebView] a `login.live.com` bejelentkezési oldalát tölti be. A sikeres
 * bejelentkezés után a Live SDK a `ms-xal-00000000402b5328://` sémára (vagy a
 * `login.live.com/oauth20_desktop.srf` címre) irányít `code` paraméterrel; ezt
 * elkapjuk, a kódot a Rust magnak adjuk ([NativeBridge.microsoftLogin]), amely
 * végigviszi a tokenláncot (MSA -> Xbox Live -> XSTS -> Minecraft), és elmenti
 * a profilt. A tokenek soha nem kerülnek ki a beállításfájlból.
 *
 * Csak Android framework nézeteket használ (nincs AndroidX). A fő folyamatban
 * fut, a [MainActivity] hívja `startActivityForResult`-ral; siker esetén
 * `RESULT_OK` és [EXTRA_NAME] (a Minecraft-játékosnév) az eredmény.
 */
class MicrosoftLoginActivity : Activity() {

    companion object {
        const val EXTRA_NAME = "name"
        const val EXTRA_ERROR = "error"

        private const val LIVE_CLIENT_ID = "00000000402b5328"
        private const val LIVE_REDIRECT_SCHEME = "ms-xal-00000000402b5328"

        /** Ugyanaz az URL, amit a Rust `microsoft::AUTHORIZE_URL` konstansa tartalmaz. */
        private const val AUTHORIZE_URL =
            "https://login.live.com/oauth20_authorize.srf" +
                "?client_id=00000000402b5328" +
                "&response_type=code" +
                "&scope=service%3A%3Auser.auth.xboxlive.com%3A%3AMBI_SSL" +
                "&redirect_url=https%3A%2F%2Flogin.live.com%2Foauth20_desktop.srf"

        private val COLOR_BG = Color.parseColor("#101219")
        private val COLOR_CARD = Color.parseColor("#1B1E2A")
        private val COLOR_CARD_HIGH = Color.parseColor("#2A2F45")
        private val COLOR_STROKE = Color.parseColor("#2D3247")
        private val COLOR_ACCENT = Color.parseColor("#5B6CFF")
        private val COLOR_ERROR = Color.parseColor("#FF6B7A")
        private val COLOR_TEXT = Color.parseColor("#ECEFF6")
        private val COLOR_MUTED = Color.parseColor("#9AA0B4")
    }

    private val bg = Executors.newSingleThreadExecutor()

    private lateinit var webView: WebView
    private lateinit var overlay: FrameLayout
    private lateinit var overlaySpinner: ProgressBar
    private lateinit var overlayText: TextView
    private lateinit var retryButton: TextView
    private lateinit var backButton: TextView

    private var exchanging = false
    private var destroyed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A fő folyamatban általában a MainActivity már inicializálta a Rust
        // magot; csak akkor inicializálunk, ha még nincs (pl. új folyamat).
        // Az init felülírná a futó globális állapotot, ezért nem hívjuk vakon.
        ensureNative()
        buildUi()
        startAuthFlow()
    }

    private fun ensureNative() {
        if (NativeBridge.getSettings().optBoolean("ok", false)) return
        val abi = pickAbi()
        NativeBridge.init(filesDir.absolutePath, abi, NativeBridge.runtimeInfo(this))
    }

    private fun pickAbi(): String {
        val supported = setOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
        return Build.SUPPORTED_ABIS.firstOrNull { it in supported }
            ?: Build.SUPPORTED_ABIS.firstOrNull()
            ?: "arm64-v8a"
    }

    // --- Felület --------------------------------------------------------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, strokeColor: Int = Color.TRANSPARENT, strokeDp: Int = 0, radiusDp: Int = 12): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
            if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
        }

    private fun label(text: String, size: Float, color: Int = COLOR_TEXT, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

    private fun barButton(text: String): TextView =
        label(text, 13f, COLOR_TEXT, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = rounded(COLOR_CARD_HIGH, Color.TRANSPARENT, 0, 10)
            isClickable = true
            isFocusable = true
        }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
        }

        // Felső sáv: vissza / cím / mégse
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(COLOR_CARD)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        backButton = barButton("← Vissza").apply {
            setOnClickListener { goBackOrCancel() }
        }
        bar.addView(backButton)
        val title = label("Microsoft-fiók bejelentkezés", 16f, COLOR_TEXT, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
        }
        bar.addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val cancel = barButton("Mégse").apply {
            setOnClickListener { cancelAndFinish() }
        }
        bar.addView(cancel)
        root.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Tartalom: WebView + overlay
        val host = FrameLayout(this)
        webView = WebView(this)
        webView.setBackgroundColor(COLOR_BG)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        webView.webViewClient = object : WebViewClient() {
            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                if (url == null) return false
                return handleUrl(url)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                return handleUrl(url)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (!exchanging && !destroyed) {
                    showLoading("Bejelentkezési oldal betöltése…")
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!exchanging && !destroyed) hideOverlay()
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true && !exchanging && !destroyed) {
                    val desc = error?.description?.toString()?.takeIf { it.isNotEmpty() } ?: "ismeretlen hiba"
                    showError("A bejelentkezési oldal nem tölthető be: $desc. Ellenőrizd az internetkapcsolatot, majd próbáld újra.")
                }
            }
        }
        host.addView(webView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(230, 16, 18, 25))
            visibility = View.GONE
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = rounded(COLOR_CARD, COLOR_STROKE, 1, 14)
            setPadding(dp(20), dp(18), dp(20), dp(18))
        }
        overlaySpinner = ProgressBar(this).apply {
            indeterminateTintList = android.content.res.ColorStateList.valueOf(COLOR_ACCENT)
        }
        panel.addView(overlaySpinner, LinearLayout.LayoutParams(dp(40), dp(40)))
        panel.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp(10)) })
        overlayText = label("", 14f, COLOR_TEXT).apply { gravity = Gravity.CENTER }
        panel.addView(overlayText, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        panel.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp(12)) })
        retryButton = barButton("Újrapróbálás").apply {
            background = rounded(COLOR_ACCENT, Color.TRANSPARENT, 0, 10)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener { startAuthFlow() }
        }
        panel.addView(retryButton, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        overlay.addView(
            panel,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER).apply {
                setMargins(dp(24), dp(16), dp(24), dp(16))
            },
        )
        host.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        root.addView(host, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun showLoading(text: String) {
        overlay.visibility = View.VISIBLE
        overlaySpinner.visibility = View.VISIBLE
        retryButton.visibility = View.GONE
        overlayText.text = text
        overlayText.setTextColor(COLOR_TEXT)
    }

    private fun showError(text: String) {
        overlay.visibility = View.VISIBLE
        overlaySpinner.visibility = View.GONE
        retryButton.visibility = View.VISIBLE
        overlayText.text = text
        overlayText.setTextColor(COLOR_ERROR)
    }

    private fun hideOverlay() {
        overlay.visibility = View.GONE
    }

    // --- Bejelentkezési folyamat ---------------------------------------------

    /** A sütik törlése (a Pojav is így tesz), majd a bejelentkezési oldal betöltése. */
    private fun startAuthFlow() {
        exchanging = false
        showLoading("Bejelentkezési oldal betöltése…")
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(webView, true)
        cookies.removeAllCookies {
            runOnUiThread {
                if (destroyed || isFinishing) return@runOnUiThread
                webView.clearHistory()
                webView.clearCache(true)
                webView.clearFormData()
                webView.loadUrl(AUTHORIZE_URL)
            }
        }
    }

    /**
     * A Live SDK átirányításának elkapása. Igaz, ha a cím bejelentkezési
     * válasz (tovább nem töltjük be).
     */
    private fun handleUrl(rawUrl: String): Boolean {
        val uri = Uri.parse(rawUrl)
        val isRedirect = rawUrl.startsWith(LIVE_REDIRECT_SCHEME) ||
            (uri.host == "login.live.com" && (uri.path ?: "").startsWith("/oauth20_desktop.srf"))
        if (!isRedirect) return false
        if (rawUrl.contains("res=cancel")) {
            cancelAndFinish()
            return true
        }
        val code = uri.getQueryParameter("code")
        val error = uri.getQueryParameter("error")
        val errorDesc = uri.getQueryParameter("error_description")
        when {
            !code.isNullOrBlank() -> beginExchange(code)
            !error.isNullOrBlank() || !errorDesc.isNullOrBlank() -> {
                val detail = listOfNotNull(
                    error?.takeIf { it.isNotBlank() },
                    errorDesc?.takeIf { it.isNotBlank() },
                ).joinToString(": ")
                showError("A Microsoft bejelentkezés nem sikerült ($detail). Próbáld újra.")
            }
            else -> showError("A Microsoft bejelentkezés megszakadt vagy érvénytelen választ adott. Próbáld újra.")
        }
        return true
    }

    /** A `code` tokenre cserélése háttérszálon, majd az eredmény visszaadása. */
    private fun beginExchange(code: String) {
        if (exchanging) return
        exchanging = true
        showLoading("Bejelentkezés feldolgozása…")
        bg.execute {
            val r = NativeBridge.microsoftLogin(code)
            runOnUiThread {
                if (destroyed || isFinishing) return@runOnUiThread
                exchanging = false
                if (r.optBoolean("ok", false)) {
                    val name = if (r.isNull("name")) "" else r.optString("name", "")
                    setResult(RESULT_OK, Intent().putExtra(EXTRA_NAME, name))
                    finish()
                } else {
                    val msg = if (r.isNull("error")) "" else r.optString("error", "")
                    showError(msg.ifEmpty { "A Microsoft bejelentkezés nem sikerült." })
                }
            }
        }
    }

    private fun cancelAndFinish() {
        setResult(RESULT_CANCELED)
        finish()
    }

    private fun goBackOrCancel() {
        if (!exchanging && webView.canGoBack()) {
            webView.goBack()
        } else {
            cancelAndFinish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        goBackOrCancel()
    }

    override fun onDestroy() {
        destroyed = true
        bg.shutdownNow()
        try {
            webView.stopLoading()
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }
}