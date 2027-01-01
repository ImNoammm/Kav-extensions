package kav.kavapp.examples.songs

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

private const val MUSIC = "https://music.youtube.com"
private const val START = "https://accounts.google.com/ServiceLogin?continue=https%3A%2F%2Fmusic.youtube.com"

/**
 * Signing in to YouTube Music on Google's own page, over Kav: YouTube has no sign-in for other apps to its music. The page is
 * the phone's own WebView, its address in sight over it. Once YouTube Music itself opens signed in, its cookies are taken, and
 * Google's are deleted from what Kav's web pages share. The way Metrolist does it (MetrolistGroup/Metrolist, LoginScreen.kt,
 * GPL-3.0). done: once, on the main thread, with the sign-in, or null when the rider closed the page.
 */
@SuppressLint("SetJavaScriptEnabled")
class GooglePage(private val activity: Activity, private val look: Look, private val done: (Session?, JSONObject?) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val theme = if (look.light) android.R.style.Theme_Material_Light_NoActionBar else android.R.style.Theme_Material_NoActionBar
    private val address = look.text(activity, "subhead", 400, "textSecondary")
    private val waits = Waits(activity, look)
    private val problem = look.text(activity, "body", 400, "text", lines = 4)
    private val failed = look.column(activity)
    private val web: WebView
    private val dialog: Dialog
    // Every address the page went through: Google leaves cookies on some of its other names as well.
    private val hosts = ConcurrentHashMap.newKeySet<String>().apply { addAll(listOf("accounts.google.com", "www.google.com", "accounts.youtube.com", "www.youtube.com", "music.youtube.com")) }
    private val asButton = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) { super.onInitializeAccessibilityNodeInfo(host, info); info.className = "android.widget.Button" }
    }
    private var ended = false
    private var reading = false
    private var broke = false

    init {
        forget()
        // Light or dark as Kav is, and out of sight until there's a page to see.
        web = WebView(ContextThemeWrapper(activity, theme))
        web.setBackgroundColor(look.color("bg"))
        web.visibility = View.INVISIBLE
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            allowFileAccess = false
            allowContentAccess = false
        }
        web.webViewClient = Client()
        val pad = look.gap(activity, "gap4")
        val side = look.dp(activity, 20f).roundToInt()
        val top = look.row(activity).apply {
            setPadding(look.gap(activity, "gap2"), look.gap(activity, "gap2"), pad, look.gap(activity, "gap2"))
            // Its arrow points the way back, in Hebrew to the right. Kav's own buttons are for Kav's windows only.
            put(FrameLayout(activity).apply {
                contentDescription = look.words("Back", "חזרה")
                accessibilityDelegate = asButton
                foreground = ripple()
                addView(Chevron(activity, look, "text").apply { rotation = 180f }, FrameLayout.LayoutParams(side, side, Gravity.CENTER))
                setOnClickListener { end(null, null) }
            }, look.dp(activity, 48f).roundToInt(), look.dp(activity, 48f).roundToInt())
            put(look.column(activity).apply {
                put(look.text(activity, "headline", 600).apply { text = look.words("Sign in to YouTube Music", "כניסה לYouTube Music") }, FILL)
                put(address, FILL, top = look.dp(activity, 2f).roundToInt())
            }, 0, weight = 1f, start = look.gap(activity, "gap2"))
            put(waits, side, side)
        }
        failed.apply {
            visibility = View.GONE
            setPadding(pad, look.gap(activity, "gap6"), pad, pad)
            put(problem, FILL)
            put(look.text(activity, "body", 600).apply {
                text = look.words("Try again", "ניסיון נוסף")
                gravity = Gravity.CENTER
                textAlignment = View.TEXT_ALIGNMENT_GRAVITY
                minHeight = look.dp(activity, 48f).roundToInt()
                background = GradientDrawable().apply { setColor(look.color("fill")); cornerRadius = look.dp(activity, 24f) }
                accessibilityDelegate = asButton
                foreground = ripple()
                setOnClickListener { again() }
            }, FILL, top = pad)
        }
        val all = look.column(activity).apply {
            setBackgroundColor(look.color("bg"))
            put(top, FILL)
            put(FrameLayout(activity).apply { addView(web, FrameLayout.LayoutParams(FILL, FILL)); addView(failed) }, FILL, 0, weight = 1f)
            // Clear of the status bar, the navigation bar and the keyboard.
            setOnApplyWindowInsetsListener { v, i ->
                if (android.os.Build.VERSION.SDK_INT >= 30) i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()).let { v.setPadding(it.left, it.top, it.right, it.bottom) }
                else @Suppress("DEPRECATION") v.setPadding(i.systemWindowInsetLeft, i.systemWindowInsetTop, i.systemWindowInsetRight, i.systemWindowInsetBottom)
                i
            }
        }
        dialog = object : Dialog(activity, theme) {
            @Deprecated("Deprecated in Java")
            override fun onBackPressed() { if (!reading && web.canGoBack() && failed.visibility != View.VISIBLE) web.goBack() else end(null, null) }
        }
        dialog.setContentView(all, ViewGroup.LayoutParams(FILL, FILL))
        dialog.window?.apply {
            setLayout(FILL, FILL)
            setBackgroundDrawable(ColorDrawable(look.color("bg")))
            statusBarColor = Color.TRANSPARENT; navigationBarColor = Color.TRANSPARENT
            if (android.os.Build.VERSION.SDK_INT >= 30) setDecorFitsSystemWindows(false)
            @Suppress("DEPRECATION") setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            @Suppress("DEPRECATION") decorView.systemUiVisibility = if (look.light) View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0
            setWindowAnimations(android.R.style.Animation_InputMethod)
        }
        dialog.setOnDismissListener { end(null, null) }
    }

    private fun ripple() = activity.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackgroundBorderless)).let { a -> a.getDrawable(0).also { a.recycle() } }

    fun open() { dialog.show(); waits.show(true); web.loadUrl(START) }

    fun close() = end(null, null)

    private fun again() { broke = false; failed.visibility = View.GONE; waits.show(true); web.loadUrl(web.url?.takeIf { it.startsWith("https://") } ?: START) }

    private fun fail(offline: Boolean) {
        broke = true; reading = false
        problem.text = if (offline) look.words("Google can't be reached. Check your connection and try again.", "אין חיבור לGoogle. בדקו את החיבור לאינטרנט ונסו שוב.")
            else look.words("YouTube Music didn't open. Try again.", "האתר של YouTube Music לא נפתח. נסו שוב.")
        waits.show(false); web.visibility = View.INVISIBLE; failed.visibility = View.VISIBLE
    }

    private fun end(s: Session?, about: JSONObject?) {
        if (ended) return
        ended = true
        main.removeCallbacksAndMessages(null)
        web.stopLoading()
        web.clearCache(true); web.clearHistory()
        forget()
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
        if (!activity.isDestroyed) runCatching { dialog.dismiss() }
        done(s, about)
    }

    // The website, signed in: the cookies it has, and what its page says of itself.
    private fun read(tries: Int = 0) {
        if (ended || broke) return
        val cookies = Session.cookies(CookieManager.getInstance().getCookie(MUSIC).orEmpty())
        if (!Session.signs(cookies)) { reading = false; web.visibility = View.VISIBLE; waits.show(false); return }
        reading = true
        // Nothing for the rider to do on the website itself.
        web.visibility = View.INVISIBLE; waits.show(true)
        web.evaluateJavascript("(function(){var c=location.origin=='$MUSIC'&&window.yt&&yt.config_;return c&&c.INNERTUBE_CLIENT_VERSION&&c.LOGGED_IN?" +
            "{user:String(c.SESSION_INDEX||0),page:String(c.DELEGATED_SESSION_ID||''),version:c.INNERTUBE_CLIENT_VERSION,premium:c.IS_SUBSCRIBER}:null})()") { r ->
            if (ended || broke) return@evaluateJavascript
            val o = runCatching { JSONObject(r) }.getOrNull()
            if (o != null) end(Session(cookies, o.getString("user").filter(Char::isDigit).ifEmpty { "0" }, o.getString("page"), o.getString("version")), o)
            else if (tries < 80) main.postDelayed({ read(tries + 1) }, 250)
            else fail(false)
        }
    }

    // Google's and YouTube's cookies, taken from the ones all of Kav's web pages share.
    private fun forget() {
        val m = CookieManager.getInstance()
        for (h in hosts.toList()) {
            val url = "https://$h"
            val domains = listOf(null) + h.split('.').let { p -> (0..p.size - 2).map { p.drop(it).joinToString(".") } }
            for (path in listOf("/", "/recaptcha")) for (name in Session.cookies(m.getCookie(url + path).orEmpty()).keys) for (d in domains)
                m.setCookie(url, "$name=; Max-Age=0; Path=$path; Secure" + if (d == null) "" else "; Domain=$d")
            WebStorage.getInstance().deleteOrigin(url)
        }
        m.flush()
    }

    private inner class Client : WebViewClient() {
        // Told of everything the page asks for, on a thread of its own. Only the address is looked at.
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? { request.url.host?.let { hosts += it }; return null }
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (!request.isForMainFrame) return false
            val u = request.url
            // YouTube Music sends some phones to its app's page in the store: the desktop's page instead.
            if (u.scheme != "https" || u.host == "play.google.com") { desktop(); return true }
            return false
        }
        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) { seen(url); if (!broke) waits.show(true) }
        override fun onPageCommitVisible(view: WebView, url: String) { if (!broke && !reading) web.visibility = View.VISIBLE }
        override fun onPageFinished(view: WebView, url: String) { if (broke) return; if (!reading) waits.show(false); arrived(url) }
        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) { seen(url); arrived(url) }
        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) { if (request.isForMainFrame && request.url.scheme == "https") fail(true) }
        // The page's own process ended, which would end Kav with it.
        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean { end(null, null); return true }

        private fun seen(url: String) { Uri.parse(url).host?.let { address.text = it } }
        private fun arrived(url: String) { if (!reading && Uri.parse(url).run { scheme == "https" && host == "music.youtube.com" }) read() }
        private fun desktop() {
            val was = web.settings.userAgentString
            val now = was.replaceFirst(Regex("\\([^)]*\\)"), "(X11; Linux x86_64)").replace(Regex("Version/\\S+ "), "").replace(" Mobile ", " ")
            if (was == now) fail(false) else { web.settings.userAgentString = now; web.loadUrl(MUSIC) }
        }
    }
}
