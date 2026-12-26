package com.wilmer.descargador

import android.annotation.SuppressLint
import android.app.Activity
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Message
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat

/**
 * Ventanas emergentes dentro de la app. Los inicios de sesión con otra cuenta (por ejemplo «Entrar con
 * VK o Mail.ru» en Ok.ru) abren una ventana aparte y, al terminar, le avisan a la página original por
 * window.opener. Sin esto la página de regreso (ok.ru/web-api/socialAuth…) se queda en blanco.
 * Cada ventana lleva una barra con su dirección y una X para cerrarla y volver a la página.
 */
class WebPopups(private val activity: Activity, private val container: FrameLayout) {
    private class Popup(val web: WebView, val frame: View)

    private val popups = ArrayList<Popup>()
    private var warning: AlertDialog? = null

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
        if (top.web.canGoBack()) top.web.goBack() else close(top.web)
        return true
    }

    fun destroy() {
        warning?.dismiss()
        popups.toList().forEach { close(it.web) }
    }

    private fun close(web: WebView) {
        val p = popups.firstOrNull { it.web === web } ?: return
        popups.remove(p)
        container.removeView(p.frame)
        web.destroy()
    }

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    @SuppressLint("SetJavaScriptEnabled")
    private fun open(opener: WebView): WebView {
        val title = TextView(activity).apply {
            text = "Ventana de inicio de sesión"
            setTextAppearance(R.style.Text_Body)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val web = WebView(activity).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = opener.settings.userAgentString
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                    if (blocked(request)) {
                        // La ventana quedaría en blanco tapando la página: se cierra sola.
                        v.post { close(v) }
                        return true
                    }
                    return !request.url.toString().startsWith("http")
                }

                override fun onPageStarted(v: WebView, url: String, favicon: android.graphics.Bitmap?) {
                    // window.open("https://accounts.google.com/…") no pasa por shouldOverrideUrlLoading.
                    if (blockedHost(Uri.parse(url).host)) {
                        v.stopLoading()
                        showWarning()
                        v.post { close(v) }
                        return
                    }
                    title.text = Uri.parse(url).host?.removePrefix("www.") ?: url
                }
            }
        }
        attach(web)
        val closeButton = ImageButton(activity).apply {
            setImageResource(R.drawable.ic_close)
            contentDescription = "Cerrar ventana"
            imageTintList = ColorStateList.valueOf(ContextCompat.getColor(activity, R.color.text))
            val ripple = TypedValue()
            activity.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
            setBackgroundResource(ripple.resourceId)
            setOnClickListener { close(web) }
        }
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(16), 0)
            addView(closeButton, LinearLayout.LayoutParams(dp(44), dp(44)))
            addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(4) })
        }
        val frame = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(activity, R.color.bg))
            elevation = dp(16).toFloat()
            isClickable = true
            addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(web, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        popups += Popup(web, frame)
        container.addView(frame, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        return web
    }

    private inner class Chrome(private val onProgress: ((Int) -> Unit)?) : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) {
            onProgress?.invoke(newProgress)
        }

        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
            (resultMsg.obj as WebView.WebViewTransport).webView = open(view)
            resultMsg.sendToTarget()
            return true
        }

        override fun onCloseWindow(window: WebView) {
            close(window)
        }
    }

    private fun blockedHost(host: String?): Boolean {
        val h = host.orEmpty()
        return h.endsWith("accounts.google.com") || h.endsWith("appleid.apple.com")
    }

    /**
     * Google y Apple no permiten iniciar sesión dentro de otras apps (la pantalla queda en blanco o con error).
     * Solo cuenta cuando la página entera va a su inicio de sesión: los cuadritos de Google que algunas
     * páginas cargan solas (por ejemplo «One Tap») no muestran el aviso.
     */
    fun blocked(request: WebResourceRequest): Boolean {
        if (!request.isForMainFrame || !blockedHost(request.url.host)) return false
        showWarning()
        return true
    }

    private fun showWarning() {
        if (warning?.isShowing == true || activity.isFinishing) return
        warning = AlertDialog.Builder(activity)
            .setTitle("Google no deja entrar aquí")
            .setMessage(
                "Google y Apple bloquean su inicio de sesión dentro de cualquier app, no solo en esta.\n\n" +
                    "Entra con el correo o teléfono y la contraseña de esa misma página " +
                    "(en Ok.ru también funcionan VK y Mail.ru)."
            )
            .setPositiveButton("Entendido", null)
            .show()
    }
}
