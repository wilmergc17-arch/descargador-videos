package com.wilmer.descargador

import android.content.ClipboardManager
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import kotlin.concurrent.thread

/** Pestaña "Descargar": pegar un enlace, o escribir el nombre de una canción y elegir entre los resultados. */
class DownloadPane(private val activity: AppCompatActivity, private val root: View, openList: () -> Unit) {
    private val field = root.findViewById<TextInputEditText>(R.id.url)
    private val format = root.findViewById<MaterialButtonToggleGroup>(R.id.format)
    private val resultsCard = root.findViewById<View>(R.id.resultsCard)
    private val resultsTitle = root.findViewById<TextView>(R.id.resultsTitle)
    private val resultsHint = root.findViewById<TextView>(R.id.resultsHint)
    private val resultsProgress = root.findViewById<View>(R.id.resultsProgress)
    private val results = root.findViewById<LinearLayout>(R.id.results)
    private var searchToken = 0

    private val audio get() = format.checkedButtonId == R.id.fmtAudio

    init {
        root.findViewById<View>(R.id.paste).setOnClickListener {
            val clip = activity.getSystemService(ClipboardManager::class.java).primaryClip
            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(activity)?.toString()
            if (text.isNullOrBlank()) {
                snack("No hay nada copiado")
            } else {
                field.setText(Links.extract(text) ?: text.trim())
                field.setSelection(field.text?.length ?: 0)
            }
        }
        root.findViewById<View>(R.id.download).setOnClickListener { go() }
        field.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                go()
                true
            } else false
        }
        root.findViewById<View>(R.id.browser).setOnClickListener {
            val text = field.text?.toString()?.trim().orEmpty()
            activity.startActivity(
                BrowserActivity.intent(activity, Links.extract(text) ?: text.ifBlank { "https://www.google.com" })
            )
        }
        root.findViewById<View>(R.id.goList).setOnClickListener { openList() }
        root.findViewById<View>(R.id.resultsClose).setOnClickListener {
            searchToken++
            resultsCard.visibility = View.GONE
        }
    }

    private fun go() {
        val text = field.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            snack("Pega un enlace o escribe el nombre de una canción")
            return
        }
        hideKeyboard()
        val url = Links.extract(text)
        if (url != null) {
            DownloadService.start(activity, url, audio)
            snack("Descargando… mira la notificación")
            field.text?.clear()
            return
        }
        search(text)
    }

    /** Sin enlace: se busca en YouTube y se muestran los resultados, el más probable primero. */
    private fun search(text: String) {
        val token = ++searchToken
        resultsCard.visibility = View.VISIBLE
        resultsTitle.text = "Buscando «$text»…"
        resultsHint.visibility = View.GONE
        resultsProgress.visibility = View.VISIBLE
        results.removeAllViews()
        val app = activity.applicationContext
        thread {
            val result = runCatching { SongSearch.search(app, text) }
            activity.runOnUiThread {
                if (token != searchToken || activity.isDestroyed) return@runOnUiThread
                resultsProgress.visibility = View.GONE
                result.onSuccess { list ->
                    if (list.isEmpty()) {
                        resultsTitle.text = "Sin resultados para «$text»"
                    } else {
                        resultsTitle.text = "Resultados para «$text»"
                        resultsHint.text = "Toca el que quieras bajar en ${if (audio) "MP3" else "video"}. " +
                            "El primero es la versión original más probable."
                        resultsHint.visibility = View.VISIBLE
                        list.forEachIndexed { i, c -> addRow(c, i == 0) }
                    }
                }.onFailure { e ->
                    resultsTitle.text = "No se pudo buscar"
                    val msg = e.message.orEmpty()
                    resultsHint.text = when {
                        msg.contains("resolve host", true) || msg.contains("network", true) -> "Sin conexión a internet."
                        else -> msg.lines().lastOrNull { it.startsWith("ERROR") }?.removePrefix("ERROR:")?.trim()
                            ?: msg.take(200).ifBlank { "Error desconocido" }
                    }
                    resultsHint.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun addRow(c: Candidate, best: Boolean) {
        val row = LayoutInflater.from(activity).inflate(R.layout.item_result, results, false)
        row.findViewById<TextView>(R.id.title).text = c.title
        row.findViewById<TextView>(R.id.subtitle).text =
            listOf(c.channel, SongSearch.duration(c.duration)).filter { it.isNotBlank() }.joinToString(" · ")
        row.findViewById<View>(R.id.badge).visibility = if (best) View.VISIBLE else View.GONE
        row.findViewById<ImageView>(R.id.icon).setImageResource(if (audio) R.drawable.ic_music else R.drawable.ic_play)
        row.setOnClickListener {
            DownloadService.start(activity, c.url, audio)
            snack("Descargando «${c.title.take(40)}»… mira la notificación")
        }
        results.addView(row)
    }

    private fun hideKeyboard() {
        activity.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(field.windowToken, 0)
        field.clearFocus()
    }

    private fun snack(text: String) = Snackbar.make(root, text, Snackbar.LENGTH_SHORT).show()
}
