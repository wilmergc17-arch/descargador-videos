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
import com.google.android.material.progressindicator.LinearProgressIndicator
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewCompat
import android.widget.PopupMenu
import android.widget.ImageButton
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
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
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
    private lateinit var progress: LinearProgressIndicator
    private lateinit var backBtn: ImageButton
    private lateinit var fwdBtn: ImageButton
    private lateinit var reloadBtn: ImageButton
    private lateinit var lockIcon: ImageView
    private var loading = false
    private var desktop = false

    private val analyzer = Executors.newCachedThreadPool()
    private val analyses = ConcurrentHashMap<String, Analysis>()

    /** Partes de la hoja abierta que se rellenan cuando termina el análisis de [SheetParts.url]. */
    private class SheetParts(val dialog: BottomSheetDialog, val video: LinearLayout, val audio: LinearLayout, val url: String)
    private var openSheet: SheetParts? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()

        address = EditText(this).apply {
            hint = "Buscar o escribir dirección"
            setSingleLine()
            background = null
            textSize = 15f
            setPadding(dp(6), dp(8), dp(12), dp(8))
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setSelectAllOnFocus(true)
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_GO || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                    load(text.toString())
                    hideKeyboard()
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
        // El botón «Descargar» encima de cada video corre en la página y en sus iframes (videos incrustados).
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching { WebViewCompat.addDocumentStartJavaScript(web, SCAN_JS, setOf("*")) }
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
        popups.attach(web) { p ->
            progress.visibility = if (p in 1..99) View.VISIBLE else View.INVISIBLE
            progress.setProgressCompat(p, true)
        }

        progress = LinearProgressIndicator(this).apply {
            isIndeterminate = false
            max = 100
            trackThickness = dp(3)
            setIndicatorColor(accent)
            trackColor = Color.TRANSPARENT
            visibility = View.INVISIBLE
        }

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bg))
            addView(toolbar(), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(progress, LinearLayout.LayoutParams(MATCH_PARENT, dp(3)))
            addView(page, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        })

        load(intent.getStringExtra(EXTRA_URL) ?: "https://www.google.com")
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Barra de navegador: atrás, adelante, dirección con candado, recargar/detener y menú. */
    private fun toolbar(): View {
        fun iconButton(icon: Int, desc: String, onClick: (View) -> Unit) = ImageButton(this).apply {
            setImageResource(icon)
            contentDescription = desc
            imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.text))
            val ripple = TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
            setBackgroundResource(ripple.resourceId)
            setOnClickListener(onClick)
        }
        backBtn = iconButton(R.drawable.ic_arrow_back, "Atrás") { if (web.canGoBack()) web.goBack() }
        fwdBtn = iconButton(R.drawable.ic_arrow_forward, "Adelante") { if (web.canGoForward()) web.goForward() }
        reloadBtn = iconButton(R.drawable.ic_refresh, "Recargar") { if (loading) web.stopLoading() else web.reload() }
        val more = iconButton(R.drawable.ic_more_vert, "Más opciones") { showMenu(it) }
        lockIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_lock)
            imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.text_secondary))
        }
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(4), 0)
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(ContextCompat.getColor(context, R.color.field))
                setStroke(dp(1), ContextCompat.getColor(context, R.color.border))
            }
            addView(lockIcon, LinearLayout.LayoutParams(dp(16), dp(16)))
            addView(address, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(4), dp(6))
            val size = LinearLayout.LayoutParams(dp(40), dp(44))
            addView(backBtn, size)
            addView(fwdBtn, LinearLayout.LayoutParams(size))
            addView(pill, LinearLayout.LayoutParams(0, dp(44), 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
            addView(reloadBtn, LinearLayout.LayoutParams(size))
            addView(more, LinearLayout.LayoutParams(size))
        }.also { updateNav() }
    }

    private fun updateNav() {
        if (!::backBtn.isInitialized) return
        backBtn.alpha = if (web.canGoBack()) 1f else 0.35f
        fwdBtn.alpha = if (web.canGoForward()) 1f else 0.35f
        reloadBtn.setImageResource(if (loading) R.drawable.ic_close else R.drawable.ic_refresh)
        reloadBtn.contentDescription = if (loading) "Detener" else "Recargar"
        lockIcon.visibility = if (web.url?.startsWith("https://") == true) View.VISIBLE else View.GONE
    }

    private fun showMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        menu.menu.add(0, 1, 0, "Inicio")
        menu.menu.add(0, 2, 1, "Descargar de esta página")
        menu.menu.add(0, 3, 2, "Copiar enlace")
        menu.menu.add(0, 4, 3, "Compartir enlace")
        menu.menu.add(0, 5, 4, "Abrir en otro navegador")
        menu.menu.add(0, 6, 5, "Versión de escritorio").apply { isCheckable = true; isChecked = desktop }
        menu.setOnMenuItemClickListener { item ->
            val url = web.url.orEmpty()
            when (item.itemId) {
                1 -> load("https://www.google.com")
                2 -> showSheet()
                3 -> {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("enlace", url))
                    Toast.makeText(this, "Enlace copiado", Toast.LENGTH_SHORT).show()
                }
                4 -> startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url), null))
                5 -> runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                6 -> {
                    desktop = !desktop
                    web.settings.userAgentString = if (desktop) DESKTOP_UA else null
                    web.settings.useWideViewPort = desktop
                    web.settings.loadWithOverviewMode = desktop
                    web.reload()
                }
            }
            true
        }
        menu.show()
    }

    private fun hideKeyboard() {
        address.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(address.windowToken, 0)
        web.requestFocus()
    }

    private fun load(input: String) {
        val text = input.trim()
        val url = when {
            text.startsWith("http://") || text.startsWith("https://") -> text
            text.contains('.') && !text.contains(' ') -> "https://$text"
            else -> "https://www.google.com/search?q=" + Uri.encode(text)
        }
        address.setText(url)
        // TikTok manda a la Play Store a los navegadores de móvil; como escritorio muestra el video.
        web.settings.userAgentString = if (desktop || Uri.parse(url).host?.contains("tiktok") == true) DESKTOP_UA else null
        web.loadUrl(url)
    }

    private fun addMedia(raw: String) {
        if (!isMedia(raw)) return
        // Los reproductores piden el mismo video por trozos (&bytes=0-…): se guarda una sola vez, completo.
        val url = withoutRange(raw)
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

    /** [frameUrl]: página del video cuando el botón se tocó dentro de un video incrustado (iframe). */
    private fun showSheet(frameUrl: String? = null, videoSrc: String? = null) {
        openSheet?.dialog?.dismiss()
        val pageUrl = frameUrl?.takeIf { it.startsWith("http") } ?: web.url ?: address.text.toString()
        videoSrc?.let { addMedia(it) }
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
                // Ok.ru: leer la página directamente es mucho más rápido que yt-dlp.
                val okHeights = if (OkRuApi.handles(pageUrl)) OkRuApi.qualities(pageUrl) else emptyList()
                if (okHeights.isNotEmpty()) {
                    Analysis(true, null, okHeights.map { Quality(it, 0, "mp4", 0) })
                } else {
                    val job = analyzer.submit<Analysis> { ytDlpAnalysis(pageUrl) }
                    try {
                        job.get(ANALYSIS_TIMEOUT_S, TimeUnit.SECONDS)
                    } catch (e: TimeoutException) {
                        job.cancel(true)
                        Analysis(true, error = TIMEOUT)
                    } catch (e: ExecutionException) {
                        throw (e.cause as? Exception) ?: e
                    }
                }
            } catch (e: Exception) {
                Analysis(true, error = e.message?.lines()?.lastOrNull { it.startsWith("ERROR:") } ?: e.message ?: "error")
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

    private fun ytDlpAnalysis(pageUrl: String): Analysis {
        Engine.ensureReady(this)
        val request = YoutubeDLRequest(pageUrl).apply {
            addOption("--no-playlist")
            addOption("--socket-timeout", "15")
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
        return Analysis(true, info.title, qualities, bestAudio)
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
                    text = "Buscando las calidades de este video…"
                    setTextAppearance(R.style.Text_Body)
                    setPadding(dp(16), 0, 0, 0)
                })
            })
            // Mientras busca, ya se puede bajar en la mejor calidad sin esperar.
            videoBox.addView(row(R.drawable.ic_video, "Mejor calidad", "MP4 · sin esperar la lista") { pick("el video", Formato(), false) })
        } else if (a.error != null) {
            videoBox.addView(note(
                if (a.error == TIMEOUT) "La lista de calidades tardó demasiado. Igual puedes elegir una calidad:"
                else "No pude leer las calidades de esta página. Puedes intentar con una de estas, o con los archivos detectados abajo:"
            ))
            videoBox.addView(row(R.drawable.ic_video, "Mejor calidad", "MP4 · la más alta disponible") { pick("el video", Formato(), false) })
            for (h in listOf(1080, 720, 480, 360)) {
                videoBox.addView(row(R.drawable.ic_video, qualityName(h), "MP4 · o la más cercana por debajo") {
                    pick(qualityName(h), Formato(height = h), false)
                })
            }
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
        // Ok.ru/VK: una fila por calidad (type=), la mejor primero; el resto, el más reciente primero.
        val items = media.toList().asReversed()
            .distinctBy { u -> if (CDN_VIDEO.containsMatchIn(u)) "${Uri.parse(u).host}#${OkRuApi.quality(u)}" else u }
            .sortedByDescending { u -> if (CDN_VIDEO.containsMatchIn(u)) OkRuApi.quality(u) else -1 }
        items.forEachIndexed { i, u ->
            val uri = Uri.parse(u)
            val height = if (CDN_VIDEO.containsMatchIn(u)) OkRuApi.heightOfType(OkRuApi.quality(u)) else null
            val kind = when {
                u.contains(".m3u8", true) -> "Stream HLS"
                u.contains(".mpd", true) -> "Stream DASH"
                height != null -> "MP4 · ${qualityName(height)}"
                else -> Http.guessExtension(u, null).uppercase(Locale.ROOT)
            }
            val name = uri.lastPathSegment?.take(40)?.let { " · $it" }.orEmpty()
            val sub = "${uri.host}$name" + if (i == 0 && height == null) " · el más reciente" else ""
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

        override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
            loading = true
            if (!address.hasFocus()) address.setText(url)
            updateNav()
        }

        override fun onPageFinished(view: WebView, url: String) {
            loading = false
            if (!address.hasFocus()) address.setText(url)
            updateNav()
            view.evaluateJavascript(SCAN_JS, null)
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            if (!address.hasFocus()) address.setText(url)
            updateNav()
        }
    }

    private inner class Bridge {
        @JavascriptInterface
        fun found(url: String) = addMedia(url)

        /** Tocó el botón «Descargar» encima de un video. [pageUrl] es la página (o el iframe) donde está. */
        @JavascriptInterface
        fun openFor(videoSrc: String, pageUrl: String) = runOnUiThread {
            if (isFinishing) return@runOnUiThread
            // Dentro de un iframe la dirección del iframe es la página real del video (p. ej. ok.ru/videoembed/…).
            val frame = pageUrl.takeIf { it != web.url && it.startsWith("http") }
            showSheet(frame, videoSrc.takeIf { it.startsWith("http") })
        }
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

        private val RANGE_PARAMS = setOf("bytes", "range", "rn", "rbuf")

        fun withoutRange(url: String): String {
            val uri = Uri.parse(url)
            val names = runCatching { uri.queryParameterNames }.getOrNull() ?: return url
            if (names.none { it in RANGE_PARAMS }) return url
            val b = uri.buildUpon().clearQuery()
            for (n in names) if (n !in RANGE_PARAMS) uri.getQueryParameters(n).forEach { b.appendQueryParameter(n, it) }
            return b.build().toString()
        }

        private const val TIMEOUT = "timeout"
        private const val ANALYSIS_TIMEOUT_S = 45L

        fun isMedia(url: String): Boolean =
            url.startsWith("http") && !url.contains(".m4s", true) &&
                (MEDIA.containsMatchIn(url) || CDN_VIDEO.containsMatchIn(url))

        // Pone un botón «Descargar» flotando sobre la esquina de cada video visible (como IDM) y avisa
        // a la app de los videos que encuentre. Corre en la página y en cada iframe.
        private const val SCAN_JS = """
            (function() {
              if (window.__bajalo) return; window.__bajalo = true;
              var btns = new Map();
              function src(v) { var s = (v.tagName === 'VIDEO' && (v.currentSrc || v.src)) || ''; return s.indexOf('http') === 0 ? s : ''; }
              function make(v) {
                var b = document.createElement('div');
                b.innerHTML = '<svg width="16" height="16" viewBox="0 0 24 24" style="vertical-align:-3px;margin-right:6px"><path fill="#fff" d="M5,20h14v-2H5V20zM19,9h-4V3H9v6H5l7,7L19,9z"/></svg>Descargar';
                b.style.cssText = 'position:fixed;z-index:2147483647;display:none;background:#E53935;color:#fff;' +
                  'font:600 14px/1 Roboto,Arial,sans-serif;padding:9px 14px;border-radius:20px;letter-spacing:0;' +
                  'box-shadow:0 2px 10px rgba(0,0,0,.4);border:2px solid rgba(255,255,255,.9);cursor:pointer;' +
                  '-webkit-tap-highlight-color:transparent;user-select:none;-webkit-user-select:none;';
                var stop = function(e) { e.stopPropagation(); e.stopImmediatePropagation(); };
                b.addEventListener('touchstart', stop, true);
                b.addEventListener('mousedown', stop, true);
                b.addEventListener('click', function(e) {
                  e.preventDefault(); stop(e);
                  try { Descargador.openFor(src(v), location.href); } catch (x) {}
                }, true);
                return b;
              }
              // Videos de la página, también los que están dentro de componentes con shadow DOM.
              function videos(root, out) {
                root.querySelectorAll('video').forEach(function(v) { out.push(v); });
                root.querySelectorAll('*').forEach(function(e) { if (e.shadowRoot) videos(e.shadowRoot, out); });
                return out;
              }
              function fits(r) {
                return r.width >= 120 && r.height >= 68 && r.bottom > 40 && r.top < innerHeight - 40 && r.right > 0 && r.left < innerWidth;
              }
              // Algunos reproductores (Ok.ru) dejan el <video> de 0×0 o tapado: se usa el recuadro del reproductor.
              function box(v) {
                var e = v;
                for (var i = 0; e && i < 6; i++) {
                  var r = e.getBoundingClientRect();
                  if (fits(r)) return r;
                  e = e.parentElement || (e.getRootNode && e.getRootNode().host);
                }
                return null;
              }
              function playsVideo() {
                try {
                  return performance.getEntriesByType('resource').some(function(e) {
                    return /\.(mp4|m3u8|mpd|webm)|okcdn\.ru|mycdn\.me|vkuser|videoplayback/i.test(e.name);
                  });
                } catch (x) { return false; }
              }
              // Si no hay <video> visible pero la página sí está bajando video, el recuadro más grande con forma de reproductor.
              function guessPlayer() {
                if (innerWidth < 300 || !playsVideo()) return null;
                var best = null, area = 0;
                document.querySelectorAll('[class*="player" i],[id*="player" i],[data-module*="videoplayer" i]').forEach(function(e) {
                  var r = e.getBoundingClientRect();
                  var ratio = r.width / Math.max(r.height, 1);
                  if (fits(r) && r.width >= innerWidth * 0.8 && ratio > 1.1 && ratio < 2.6 && r.width * r.height > area) {
                    area = r.width * r.height; best = e;
                  }
                });
                return best;
              }
              var targets = [];
              // Cada 0,8 s se buscan los videos; al desplazar solo se reacomodan los botones.
              function scan() {
                var list = videos(document, []);
                targets = list.filter(function(v) { return box(v); });
                // Solo si la página no tiene ningún <video> (ni fuera de la pantalla) se adivina el reproductor.
                if (!list.length) { var g = guessPlayer(); if (g) targets.push(g); }
                btns.forEach(function(b, v) { if (targets.indexOf(v) < 0) b.style.display = 'none'; });
                list.forEach(function(v) { var s = src(v); if (s) { try { Descargador.found(s); } catch (x) {} } });
                place();
              }
              function place() {
                var root = document.fullscreenElement || document.webkitFullscreenElement || document.body || document.documentElement;
                if (!root) return;
                targets.forEach(function(v) {
                  var b = btns.get(v);
                  if (!b) { b = make(v); btns.set(v, b); }
                  if (b.parentNode !== root) root.appendChild(b);
                  var r = v.tagName === 'VIDEO' ? box(v) : v.getBoundingClientRect();
                  if (!r) { b.style.display = 'none'; return; }
                  b.style.display = 'block';
                  b.style.top = Math.max(r.top + 10, 10) + 'px';
                  b.style.left = Math.max(Math.min(r.right, innerWidth) - b.offsetWidth - 10, 10) + 'px';
                });
                btns.forEach(function(b, v) { if (!v.isConnected) { b.remove(); btns.delete(v); } });
              }
              setInterval(scan, 800);
              addEventListener('scroll', place, { passive: true, capture: true });
              addEventListener('resize', place);
            })();
        """

        fun intent(context: Context, url: String) =
            Intent(context, BrowserActivity::class.java).putExtra(EXTRA_URL, url)
    }
}
