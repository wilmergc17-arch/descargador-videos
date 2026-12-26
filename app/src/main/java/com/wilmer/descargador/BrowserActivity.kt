package com.wilmer.descargador

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Navegador de la app con un botón flotante de descarga (al estilo de IDM): se puede arrastrar
 * a cualquier lado de la pantalla y, al tocarlo, muestra los formatos disponibles del video de la
 * página (calidades de video y MP3/M4A) junto con los archivos de video que la página fue pidiendo
 * mientras se reproducía (mp4, m3u8, webm…).
 */
class BrowserActivity : AppCompatActivity() {
    private lateinit var web: WebView
    private lateinit var address: EditText
    private lateinit var fab: FloatingActionButton
    private lateinit var fabBox: FrameLayout
    private lateinit var badge: TextView
    private val media = LinkedHashSet<String>()
    private lateinit var popups: WebPopups

    private val analyzer = Executors.newSingleThreadExecutor()
    private val analyses = ConcurrentHashMap<String, Analysis>()

    /** Partes de la hoja abierta que se rellenan cuando termina el análisis de [SheetParts.url]. */
    private class SheetParts(val dialog: BottomSheetDialog, val video: LinearLayout, val audio: LinearLayout, val url: String)
    private var openSheet: SheetParts? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Navegador"

        address = EditText(this).apply {
            hint = "Dirección de la página o búsqueda"
            setSingleLine()
            setPadding(dp(14), dp(14), dp(14), dp(14))
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_GO || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                    load(text.toString())
                    true
                } else false
            }
        }
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            addJavascriptInterface(Bridge(), "Descargador")
            webViewClient = Client()
        }

        val accent = ContextCompat.getColor(this, R.color.accent)
        fab = FloatingActionButton(this).apply {
            setImageResource(R.drawable.ic_download)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(accent)
            contentDescription = "Descargar de esta página"
            setOnClickListener { showSheet() }
        }
        badge = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minWidth = dp(20)
            setPadding(dp(5), 0, dp(5), 0)
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#1C1C1E"))
                setStroke(dp(2), Color.WHITE)
            }
            elevation = dp(12).toFloat()
            visibility = View.GONE
        }
        fabBox = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
            setPadding(dp(4), dp(4), dp(4), dp(4))
            addView(fab, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { setMargins(0, dp(6), dp(6), 0) })
            addView(badge, FrameLayout.LayoutParams(WRAP_CONTENT, dp(20), Gravity.TOP or Gravity.END))
        }
        makeDraggable()

        val page = FrameLayout(this).apply {
            clipChildren = false
            addView(web, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(fabBox, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                setMargins(dp(12), dp(12), dp(12), dp(24))
            })
        }
        popups = WebPopups(this, page)
        popups.attach(web)

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(address, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(page, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        })

        load(intent.getStringExtra(EXTRA_URL) ?: "https://www.google.com")
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun load(input: String) {
        val text = input.trim()
        val url = when {
            text.startsWith("http://") || text.startsWith("https://") -> text
            text.contains('.') && !text.contains(' ') -> "https://$text"
            else -> "https://www.google.com/search?q=" + Uri.encode(text)
        }
        address.setText(url)
        // TikTok manda a la Play Store a los navegadores de móvil; como escritorio muestra el video.
        web.settings.userAgentString = if (Uri.parse(url).host?.contains("tiktok") == true) DESKTOP_UA else null
        web.loadUrl(url)
    }

    private fun addMedia(url: String) {
        if (!isMedia(url)) return
        runOnUiThread {
            if (media.add(url)) {
                badge.text = if (media.size > 99) "99+" else media.size.toString()
                badge.visibility = View.VISIBLE
                // Un pequeño salto avisa que se encontró un video nuevo.
                fabBox.animate().scaleX(1.15f).scaleY(1.15f).setDuration(120).withEndAction {
                    fabBox.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                }.start()
            }
        }
    }

    /** El botón se arrastra con el dedo y al soltarlo se pega al borde más cercano; un toque abre los formatos. */
    @SuppressLint("ClickableViewAccessibility")
    private fun makeDraggable() {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var startX = 0f
        var startY = 0f
        var baseX = 0f
        var baseY = 0f
        var dragging = false
        fab.setOnTouchListener { v, e ->
            val parent = fabBox.parent as View
            val lp = fabBox.layoutParams as FrameLayout.LayoutParams
            val minX = -(parent.width - fabBox.width - lp.leftMargin - lp.rightMargin).toFloat()
            val minY = -(parent.height - fabBox.height - lp.topMargin - lp.bottomMargin).toFloat()
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = e.rawX; startY = e.rawY
                    baseX = fabBox.translationX; baseY = fabBox.translationY
                    dragging = false
                    v.isPressed = true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - startX
                    val dy = e.rawY - startY
                    if (!dragging && hypot(dx, dy) > slop) {
                        dragging = true
                        v.isPressed = false
                    }
                    if (dragging) {
                        fabBox.translationX = (baseX + dx).coerceIn(minX, 0f)
                        fabBox.translationY = (baseY + dy).coerceIn(minY, 0f)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    if (dragging) {
                        val toLeft = abs(fabBox.translationX) > abs(minX) / 2
                        fabBox.animate().translationX(if (toLeft) minX else 0f).setDuration(180).start()
                    } else {
                        v.performClick()
                    }
                }
                MotionEvent.ACTION_CANCEL -> v.isPressed = false
            }
            true
        }
    }

    // ---------- Hoja de formatos ----------

    /** Resultado de pedirle a yt-dlp los formatos del video de la página. */
    private class Analysis(
        val done: Boolean = false,
        val title: String? = null,
        val qualities: List<Quality> = emptyList(),
        val audioBytes: Long = 0,
        val error: String? = null,
    )

    private class Quality(val height: Int, val bytes: Long, val ext: String, val fps: Int)

    private fun showSheet() {
        val pageUrl = web.url ?: address.text.toString()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(24))
        }
        val dialog = BottomSheetDialog(this)
        dialog.setContentView(ScrollView(this).apply { addView(content) })
        dialog.setOnDismissListener { if (openSheet?.dialog === dialog) openSheet = null }

        content.addView(TextView(this).apply {
            text = web.title?.takeIf { it.isNotBlank() } ?: "Descargar de esta página"
            setTextAppearance(R.style.Text_Section)
            maxLines = 2
            setPadding(dp(20), dp(8), dp(20), 0)
        })
        content.addView(TextView(this).apply {
            text = Uri.parse(pageUrl).host?.removePrefix("www.") ?: pageUrl
            setTextAppearance(R.style.Text_Small)
            setPadding(dp(20), dp(2), dp(20), dp(8))
        })

        val videoBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val audioBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(header("Video"))
        content.addView(videoBox)
        content.addView(header("Audio"))
        content.addView(audioBox)
        content.addView(header("Archivos detectados en la página"))
        fillDetected(content, dialog)

        val current = analyses[pageUrl]
        if (current?.done == true) {
            fillFormats(videoBox, audioBox, pageUrl, current, dialog)
        } else {
            fillFormats(videoBox, audioBox, pageUrl, Analysis(), dialog)
            if (current == null) analyze(pageUrl)
        }
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        // Cuando termina el análisis se actualiza la hoja si sigue abierta para la misma página.
        openSheet = SheetParts(dialog, videoBox, audioBox, pageUrl)
        dialog.show()
    }

    private fun analyze(pageUrl: String) {
        analyses[pageUrl] = Analysis()
        analyzer.execute {
            val result = try {
                Engine.ensureReady(this)
                val request = YoutubeDLRequest(pageUrl).apply {
                    addOption("--no-playlist")
                    Cookies.fileIfAny(this@BrowserActivity)?.let { addOption("--cookies", it.absolutePath) }
                }
                val info = YoutubeDL.getInstance().getInfo(request)
                val formats = info.formats.orEmpty()
                fun size(f: com.yausername.youtubedl_android.mapper.VideoFormat) =
                    f.fileSize.takeIf { it > 0 } ?: f.fileSizeApproximate.coerceAtLeast(0)
                val bestAudio = formats
                    .filter { it.vcodec == "none" && it.acodec != null && it.acodec != "none" }
                    .maxOfOrNull { size(it) } ?: 0L
                val qualities = formats
                    .filter { it.height > 0 && it.vcodec != "none" && !it.formatId.orEmpty().contains("storyboard") }
                    .groupBy { it.height }
                    .map { (h, list) ->
                        val f = list.maxBy { it.tbr }
                        val audio = if (f.acodec == "none") bestAudio else 0L
                        Quality(h, size(f).let { if (it > 0) it + audio else 0L }, f.ext ?: "mp4", f.fps)
                    }
                    .sortedByDescending { it.height }
                Analysis(true, info.title, qualities, bestAudio)
            } catch (e: Exception) {
                Analysis(true, error = e.message?.lines()?.lastOrNull { it.startsWith("ERROR:") } ?: e.message)
            }
            analyses[pageUrl] = result
            runOnUiThread {
                val open = openSheet ?: return@runOnUiThread
                if (!isFinishing && open.dialog.isShowing && open.url == pageUrl) {
                    fillFormats(open.video, open.audio, pageUrl, result, open.dialog)
                }
            }
        }
    }

    private fun fillFormats(videoBox: LinearLayout, audioBox: LinearLayout, pageUrl: String, a: Analysis, dialog: BottomSheetDialog) {
        videoBox.removeAllViews()
        audioBox.removeAllViews()
        val pick = { label: String, format: Formato, audio: Boolean ->
            DownloadService.start(this, pageUrl, audio, format = format)
            Toast.makeText(this, "Descargando $label… mira la notificación", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }
        if (!a.done) {
            videoBox.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(20), dp(12), dp(20), dp(12))
                addView(CircularProgressIndicator(this@BrowserActivity).apply {
                    isIndeterminate = true
                    indicatorSize = dp(22)
                    trackThickness = dp(3)
                })
                addView(TextView(this@BrowserActivity).apply {
                    text = "Buscando los formatos disponibles…"
                    setTextAppearance(R.style.Text_Body)
                    setPadding(dp(16), 0, 0, 0)
                })
            })
        } else if (a.error != null) {
            videoBox.addView(note("No encontré un video en esta página. Abre el video, dale play y vuelve a tocar el botón, o elige uno de los archivos detectados abajo."))
            videoBox.addView(row(R.drawable.ic_video, "Intentar de todos modos", "Mejor calidad disponible") {
                pick("el video", Formato(), false)
            })
            analyses.remove(pageUrl) // al volver a abrir la hoja se analiza otra vez (la página pudo cambiar).
        } else {
            videoBox.addView(row(R.drawable.ic_video, "Mejor calidad", "MP4 · recomendado") { pick("el video", Formato(), false) })
            for (q in a.qualities) {
                val sub = listOfNotNull(
                    "MP4",
                    q.bytes.takeIf { it > 0 }?.let { "≈ ${mb(it)}" },
                    q.fps.takeIf { it > 30 }?.let { "$it fps" },
                ).joinToString(" · ")
                videoBox.addView(row(R.drawable.ic_video, qualityName(q.height), sub) {
                    pick(qualityName(q.height), Formato(height = q.height), false)
                })
            }
        }
        val audioSize = a.audioBytes.takeIf { it > 0 }?.let { " · ≈ ${mb(it)}" }.orEmpty()
        audioBox.addView(row(R.drawable.ic_music, "MP3", "Música en la mejor calidad$audioSize") {
            pick("el MP3", Formato(audio = "mp3"), true)
        })
        audioBox.addView(row(R.drawable.ic_music, "M4A (AAC)", "Audio original, sin volver a comprimir$audioSize") {
            pick("el M4A", Formato(audio = "m4a"), true)
        })
    }

    private fun fillDetected(content: LinearLayout, dialog: BottomSheetDialog) {
        if (media.isEmpty()) {
            content.addView(note("Si el video no aparece arriba, dale play en la página: los archivos que se reproduzcan aparecerán aquí."))
            return
        }
        val items = media.toList().asReversed()
        items.forEachIndexed { i, u ->
            val uri = Uri.parse(u)
            val kind = when {
                u.contains(".m3u8", true) -> "Stream HLS"
                u.contains(".mpd", true) -> "Stream DASH"
                else -> Http.guessExtension(u, null).uppercase(Locale.ROOT)
            }
            val sub = "${uri.host} · ${uri.lastPathSegment?.take(40) ?: ""}" + if (i == 0) " · el más reciente" else ""
            content.addView(row(R.drawable.ic_play, kind, sub) {
                DownloadService.start(this, u, audioOnly = false, referer = web.url ?: u)
                Toast.makeText(this, "Descargando… mira la notificación", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            })
        }
    }

    private fun header(text: String) = TextView(this).apply {
        this.text = text.uppercase(Locale.getDefault())
        setTextAppearance(R.style.Text_Small)
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.06f
        setTextColor(ContextCompat.getColor(this@BrowserActivity, R.color.accent))
        setPadding(dp(20), dp(16), dp(20), dp(4))
    }

    private fun note(text: String) = TextView(this).apply {
        this.text = text
        setTextAppearance(R.style.Text_Body)
        setPadding(dp(20), dp(8), dp(20), dp(8))
    }

    private fun row(icon: Int, title: String, sub: String, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(20), dp(10), dp(20), dp(10))
        minimumHeight = dp(56)
        val ripple = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
        setBackgroundResource(ripple.resourceId)
        isClickable = true
        setOnClickListener { onClick() }
        addView(FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ContextCompat.getColor(context, R.color.accent_soft))
            }
            addView(ImageView(context).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.accent))
            }, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        }, LinearLayout.LayoutParams(dp(40), dp(40)))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(8), 0)
            addView(TextView(context).apply {
                text = title
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge)
                setTextColor(ContextCompat.getColor(context, R.color.text))
            })
            addView(TextView(context).apply {
                text = sub
                setTextAppearance(R.style.Text_Small)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_download)
            imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.text_secondary))
        }, LinearLayout.LayoutParams(dp(20), dp(20)))
    }

    private fun qualityName(h: Int) = when {
        h >= 2160 -> "4K · ${h}p"
        h >= 1440 -> "2K · ${h}p"
        h >= 720 -> "HD · ${h}p"
        else -> "${h}p"
    }

    private fun mb(bytes: Long): String =
        if (bytes >= 1_000_000_000) String.format(Locale.US, "%.1f GB", bytes / 1e9)
        else String.format(Locale.US, "%.0f MB", (bytes / 1e6).coerceAtLeast(1.0))

    private inner class Client : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            addMedia(request.url.toString())
            return null
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            // Evita que anuncios o la propia red abran otras apps o la Play Store.
            val scheme = request.url.scheme
            return (scheme != "http" && scheme != "https") || Links.isAppStore(request.url.toString()) ||
                popups.blocked(request)
        }

        override fun onPageFinished(view: WebView, url: String) {
            address.setText(url)
            view.evaluateJavascript(SCAN_JS, null)
        }
    }

    private inner class Bridge {
        @JavascriptInterface
        fun found(url: String) = addMedia(url)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (popups.back()) return
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    // Si inició sesión en una página (Ok.ru, Instagram…), yt-dlp usa esa sesión para descargar.
    override fun onPause() {
        super.onPause()
        Cookies.export(this)
    }

    override fun onDestroy() {
        popups.destroy()
        analyzer.shutdownNow()
        openSheet?.dialog?.dismiss()
        web.destroy()
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_URL = "url"
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"

        private val MEDIA = Regex(
            """\.(mp4|m4v|mov|webm|m3u8|mpd)(\?|#|$)|mime=video|/videoplayback\?""", RegexOption.IGNORE_CASE
        )

        // CDN de Ok.ru/VK: los videos no llevan extensión, solo parámetros (…okcdn.ru/?expires=…&type=3…).
        private val CDN_VIDEO = Regex("""^https://[^/]+\.(okcdn\.ru|mycdn\.me|vkuser\.net|vkuservideo\.net)/.*expires=""")

        fun isMedia(url: String): Boolean =
            url.startsWith("http") && !url.contains(".m4s", true) &&
                (MEDIA.containsMatchIn(url) || CDN_VIDEO.containsMatchIn(url))

        // Revisa cada 2 segundos las etiquetas <video> de la página por si el video no pasa por la red de forma visible.
        private const val SCAN_JS = """
            (function() {
              if (window.__descargador) return; window.__descargador = true;
              setInterval(function() {
                document.querySelectorAll('video, video source').forEach(function(v) {
                  var s = v.currentSrc || v.src;
                  if (s && s.indexOf('http') === 0) Descargador.found(s);
                });
              }, 2000);
            })();
        """

        fun intent(context: Context, url: String) =
            Intent(context, BrowserActivity::class.java).putExtra(EXTRA_URL, url)
    }
}
