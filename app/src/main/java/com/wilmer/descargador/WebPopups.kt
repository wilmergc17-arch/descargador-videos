package com.wilmer.descargador

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Message
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast

/**
 * Ventanas emergentes dentro de la app. Los inicios de sesión con otra cuenta (por ejemplo «Entrar con
 * VK o Mail.ru» en Ok.ru) abren una ventana aparte y, al terminar, le avisan a la página original por
 * window.opener. Sin esto la página de regreso (ok.ru/web-api/socialAuth…) se queda en blanco.
 */
class WebPopups(private val activity: Activity, private val container: FrameLayout) {
    private val popups = ArrayList<WebView>()

    @SuppressLint("SetJavaScriptEnabled")
    fun attach(web: WebView, onProgress: ((Int) -> Unit)? = null) {
        web.settings.setSupportMultipleWindows(true)
        web.settings.javaScriptCanOpenWindowsAutomatically = true
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.webChromeClient = Chrome(onProgress)
    }

    /** Atrás: primero dentro de la ventana emergente, luego la cierra. Devuelve false si no había ninguna. */
    fun back(): Boolean {
        val top = popups.lastOrNull() ?: return false
        if (top.canGoBack()) top.goBack() else close(top)
        return true
    }

    fun destroy() {
        popups.toList().forEach { close(it) }
    }

    private fun close(popup: WebView) {
        popups.remove(popup)
        container.removeView(popup)
        popup.destroy()
    }

    private inner class Chrome(private val onProgress: ((Int) -> Unit)?) : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) {
            onProgress?.invoke(newProgress)
        }

        @SuppressLint("SetJavaScriptEnabled")
        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
            val popup = WebView(activity).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.userAgentString = view.settings.userAgentString
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean =
                        blocked(request) || !request.url.toString().startsWith("http")
                }
            }
            attach(popup)
            popups += popup
            container.addView(popup, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            (resultMsg.obj as WebView.WebViewTransport).webView = popup
            resultMsg.sendToTarget()
            return true
        }

        override fun onCloseWindow(window: WebView) {
            if (window in popups) close(window)
        }
    }

    /** Google y Apple no permiten iniciar sesión dentro de otras apps (la pantalla queda en blanco o con error). */
    fun blocked(request: WebResourceRequest): Boolean {
        val host = request.url.host.orEmpty()
        if (host.endsWith("accounts.google.com") || host.endsWith("appleid.apple.com")) {
            Toast.makeText(
                activity,
                "Google y Apple no permiten iniciar sesión dentro de otras apps. Entra con tu correo o teléfono y contraseña.",
                Toast.LENGTH_LONG
            ).show()
            return true
        }
        return false
    }
}
