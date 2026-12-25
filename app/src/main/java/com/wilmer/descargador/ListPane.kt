package com.wilmer.descargador

import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Pestaña "Lista": importar un Excel con nombres de canciones, buscar cada una en YouTube
 * (eligiendo la versión original) y bajarlas todas en MP3 o video.
 */
class ListPane(private val activity: AppCompatActivity, private val root: View) {
    private val title = root.findViewById<TextView>(R.id.listTitle)
    private val info = root.findViewById<TextView>(R.id.listInfo)
    private val recycler = root.findViewById<RecyclerView>(R.id.songs)
    private val empty = root.findViewById<View>(R.id.empty)
    private val status = root.findViewById<TextView>(R.id.listStatus)
    private val progress = root.findViewById<LinearProgressIndicator>(R.id.listProgress)
    private val format = root.findViewById<MaterialButtonToggleGroup>(R.id.listFormat)
    private val searchBtn = root.findViewById<View>(R.id.searchAll)
    private val downloadBtn = root.findViewById<View>(R.id.downloadAll)
    private val cancelBtn = root.findViewById<View>(R.id.cancelList)
    private val toolButtons = listOf(R.id.importFile, R.id.pasteList, R.id.addSong, R.id.clearList)
        .map { root.findViewById<View>(it) }

    private val main = Handler(Looper.getMainLooper())
    private val adapter = SongAdapter()
    private val listener: () -> Unit = { refresh() }

    @Volatile
    private var searchToken = 0

    @Volatile
    private var searching = false
    private var batchTotal = 0

    private val picker = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importUri(uri)
    }

    private val audio get() = format.checkedButtonId == R.id.listAudio

    init {
        recycler.layoutManager = LinearLayoutManager(activity)
        recycler.adapter = adapter
        recycler.itemAnimator = null

        root.findViewById<View>(R.id.importFile).setOnClickListener {
            picker.launch(arrayOf(
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                "application/vnd.ms-excel", "text/csv", "text/comma-separated-values",
                "text/tab-separated-values", "text/plain", "application/octet-stream",
            ))
        }
        root.findViewById<View>(R.id.pasteList).setOnClickListener { pasteList() }
        root.findViewById<View>(R.id.addSong).setOnClickListener {
            ask("Agregar canción", "Nombre de la canción y artista", "", false) { text ->
                addEntries(SheetReader.fromText(text), null)
            }
        }
        root.findViewById<View>(R.id.clearList).setOnClickListener { confirmClear() }
        title.setOnClickListener {
            if (SongList.snapshot().isNotEmpty()) ask("Nombre de la lista", "También es el nombre de la carpeta", SongList.name, false) {
                SongList.rename(it.trim())
            }
        }
        searchBtn.setOnClickListener { search(retryAll = true) }
        downloadBtn.setOnClickListener { downloadAll() }
        cancelBtn.setOnClickListener { stop() }

        SongList.addListener(listener)
        refresh()
    }

    fun dispose() = SongList.removeListener(listener)

    // ------------------------------------------------------------ agregar canciones

    fun importUri(uri: Uri) {
        status.text = "Leyendo el archivo…"
        val app = activity.applicationContext
        thread {
            val name = SheetReader.displayName(app, uri).substringBeforeLast('.')
            val result = runCatching { SheetReader.read(app, uri) }
            main.post {
                result.onSuccess { entries ->
                    if (entries.isEmpty()) {
                        snack("No encontré canciones en ese archivo")
                        refresh()
                    } else {
                        addEntries(entries, name)
                    }
                }.onFailure { e ->
                    refresh()
                    MaterialAlertDialogBuilder(activity)
                        .setTitle("No se pudo leer el archivo")
                        .setMessage(e.message ?: "Error desconocido")
                        .setPositiveButton("Entendido", null)
                        .show()
                }
            }
        }
    }

    private fun addEntries(entries: List<SheetReader.Entry>, name: String?) {
        val added = SongList.add(entries, name)
        snack(
            when (added) {
                0 -> "Esas canciones ya estaban en la lista"
                1 -> "1 canción agregada"
                else -> "$added canciones agregadas"
            }
        )
        if (added > 0) search(retryAll = false)
    }

    private fun pasteList() {
        val clip = activity.getSystemService(ClipboardManager::class.java).primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(activity)?.toString().orEmpty()
        ask("Pegar lista", "Una canción por línea", text, true) { addEntries(SheetReader.fromText(it), null) }
    }

    private fun confirmClear() {
        val n = SongList.snapshot().size
        if (n == 0) return
        if (busy()) return snack("Espera a que termine o toca Detener")
        MaterialAlertDialogBuilder(activity)
            .setTitle("¿Vaciar la lista?")
            .setMessage("Se quitan las $n canciones de la lista. Lo que ya bajaste sigue en tu teléfono.")
            .setPositiveButton("Vaciar") { _, _ -> SongList.clear() }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ------------------------------------------------------------ buscar y descargar

    /** Busca en YouTube las canciones que aún no tienen video (de 3 en 3). */
    private fun search(retryAll: Boolean, then: (() -> Unit)? = null) {
        if (searching) return
        val todo = SongList.snapshot().filter {
            !it.direct && (it.state == SongState.PENDING || (retryAll && it.state == SongState.NOT_FOUND))
        }
        if (todo.isEmpty()) {
            if (then != null) then() else if (retryAll) snack("Ya están todas buscadas. Toca una canción para cambiar el video.")
            return
        }
        searching = true
        val token = ++searchToken
        val pool = Executors.newFixedThreadPool(SEARCH_THREADS)
        val left = AtomicInteger(todo.size)
        val app = activity.applicationContext
        refresh()
        for (s in todo) pool.execute {
            if (token == searchToken) SongSearch.find(app, s.id)
            if (left.decrementAndGet() == 0) {
                pool.shutdown()
                main.post {
                    if (token == searchToken) {
                        searching = false
                        refresh()
                        then?.invoke()
                    }
                }
            }
        }
    }

    private fun downloadAll() {
        if (SongList.snapshot().isEmpty()) return snack("Primero importa un Excel o agrega canciones")
        // Las que aún no se buscaron se buscan primero y luego se baja todo.
        search(retryAll = false) { startDownloads() }
    }

    private fun startDownloads() {
        val todo = SongList.snapshot().filter {
            it.url != null && (it.state == SongState.FOUND || it.state == SongState.FAILED)
        }
        if (todo.isEmpty()) {
            val all = SongList.snapshot()
            snack(if (all.isNotEmpty() && all.all { it.state == SongState.DONE }) "Ya están todas descargadas"
                  else "No hay canciones encontradas para descargar")
            return
        }
        batchTotal = todo.size
        for (s in todo) enqueue(s)
    }

    private fun enqueue(s: Song) {
        val url = s.url ?: return
        SongList.update(s.id) { it.state = SongState.QUEUED; it.progress = -1; it.detail = "" }
        DownloadService.startSong(activity, s.id, url, audio, SongList.name)
    }

    private fun stop() {
        searchToken++
        if (searching) {
            searching = false
            SongList.snapshot().filter { it.state == SongState.SEARCHING }.forEach { s ->
                SongList.update(s.id) { it.state = SongState.PENDING }
            }
        }
        DownloadService.cancelList(activity)
        snack("Detenido")
        refresh()
    }

    private fun busy(): Boolean = searching ||
        SongList.snapshot().any { it.state == SongState.QUEUED || it.state == SongState.DOWNLOADING }

    // ------------------------------------------------------------ pantalla

    private fun refresh() {
        val items = SongList.snapshot()
        adapter.submit(items)
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        recycler.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE

        val n = items.size
        val found = items.count { it.url != null }
        val done = items.count { it.state == SongState.DONE }
        val failed = items.count { it.state == SongState.FAILED }
        val notFound = items.count { it.state == SongState.NOT_FOUND }
        val pendingSearch = items.count { it.state == SongState.PENDING || it.state == SongState.SEARCHING }
        val active = items.filter { it.state == SongState.QUEUED || it.state == SongState.DOWNLOADING }
        val current = items.firstOrNull { it.state == SongState.DOWNLOADING }
        val folder = "Música › Descargar Video › ${SongList.name}"

        title.text = if (n == 0) "Lista de canciones" else SongList.name
        info.text = if (n == 0) "Importa un Excel y baja todas las canciones de una vez."
        else buildString {
            append(if (n == 1) "1 canción" else "$n canciones")
            append(" · $found encontradas · $done descargadas")
            if (failed > 0) append(" · $failed fallaron")
        }

        if (active.isNotEmpty() && batchTotal < active.size) batchTotal = active.size
        when {
            searching -> {
                val searched = n - pendingSearch
                status.text = "Buscando en YouTube… ($searched de $n)"
                setProgress(if (n > 0) searched * 100 / n else 0)
            }
            active.isNotEmpty() -> {
                val finished = (batchTotal - active.size).coerceAtLeast(0)
                val label = current?.let { it.title.ifBlank { it.query } }
                status.text = "Descargando ${finished + 1} de $batchTotal" + (label?.let { ": $it" } ?: "…")
                val part = current?.progress?.takeIf { it >= 0 } ?: 0
                setProgress(((finished * 100 + part) / batchTotal.coerceAtLeast(1)))
            }
            else -> {
                batchTotal = 0
                progress.visibility = View.GONE
                status.text = when {
                    n == 0 -> "Importa un Excel para empezar."
                    pendingSearch > 0 -> "Toca Buscar para encontrar las canciones en YouTube."
                    failed > 0 -> "$failed no se pudieron bajar. Toca Descargar todo para reintentarlas."
                    done == n -> "¡Listo! Todas están en $folder."
                    done > 0 && found == done -> "Listo. Revisa las que no se encontraron (toca para editar la búsqueda)."
                    notFound > 0 && found == 0 -> "No se encontró ninguna. Toca una canción para editar la búsqueda."
                    else -> "Toca una canción para cambiar el video elegido. Se guardarán en $folder."
                }
            }
        }
        val isBusy = searching || active.isNotEmpty()
        searchBtn.visibility = if (isBusy) View.GONE else View.VISIBLE
        downloadBtn.visibility = if (isBusy) View.GONE else View.VISIBLE
        cancelBtn.visibility = if (isBusy) View.VISIBLE else View.GONE
        toolButtons.forEach { it.isEnabled = !isBusy }
    }

    private fun setProgress(value: Int) {
        progress.visibility = View.VISIBLE
        progress.setProgressCompat(value.coerceIn(0, 100), true)
    }

    // ------------------------------------------------------------ diálogos de cada canción

    private fun songDialog(s: Song) {
        if (s.state == SongState.SEARCHING || s.state == SongState.QUEUED || s.state == SongState.DOWNLOADING) {
            return snack("Espera a que termine esta canción")
        }
        if (s.candidates.isEmpty()) return moreDialog(s)
        val labels = s.candidates.map { c ->
            val mark = if (c.url == s.url) "✓  " else ""
            val sub = listOf(c.channel, SongSearch.duration(c.duration)).filter { it.isNotBlank() }.joinToString(" · ")
            "$mark${c.title}\n$sub"
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(s.query)
            .setItems(labels.toTypedArray()) { _, which ->
                val c = s.candidates[which]
                SongList.update(s.id) {
                    if (it.url != c.url) it.state = SongState.FOUND
                    it.choose(c)
                    it.detail = ""
                }
            }
            .setNeutralButton("Más opciones") { _, _ -> moreDialog(s) }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    private fun moreDialog(s: Song) {
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions += "Editar búsqueda" to {
            ask("Editar búsqueda", "Nombre de la canción y artista", s.query, false) { q ->
                SongList.update(s.id) {
                    it.query = q.trim()
                    it.direct = false
                    it.url = null
                    it.title = ""
                    it.channel = ""
                    it.candidates = emptyList()
                    it.state = SongState.PENDING
                }
                search(retryAll = false)
            }
        }
        if (!s.direct) actions += "Buscar de nuevo" to {
            SongList.update(s.id) { it.state = SongState.PENDING; it.url = null; it.candidates = emptyList(); it.title = "" }
            search(retryAll = false)
        }
        if (s.url != null) {
            actions += "Descargar solo esta" to {
                batchTotal = if (busy()) batchTotal + 1 else 1
                enqueue(s)
            }
            actions += "Abrir en el navegador" to {
                runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(s.url))) }
            }
        }
        if (s.detail.isNotBlank()) actions += "Ver el error" to {
            MaterialAlertDialogBuilder(activity).setTitle(s.query).setMessage(s.detail)
                .setPositiveButton("Cerrar", null).show()
        }
        actions += "Quitar de la lista" to { SongList.remove(s.id) }
        MaterialAlertDialogBuilder(activity)
            .setTitle(s.query)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    private fun ask(titleText: String, hint: String, prefill: String, multiline: Boolean, onOk: (String) -> Unit) {
        val input = TextInputEditText(activity).apply {
            setText(prefill)
            if (multiline) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                minLines = 5
                maxLines = 10
            } else {
                inputType = InputType.TYPE_CLASS_TEXT
                setSingleLine()
            }
        }
        val layout = TextInputLayout(activity).apply {
            this.hint = hint
            addView(input)
        }
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val box = FrameLayout(activity).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(layout)
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(titleText)
            .setView(box)
            .setPositiveButton("Aceptar") { _, _ ->
                val text = input.text?.toString().orEmpty()
                if (text.isNotBlank()) onOk(text)
            }
            .setNegativeButton("Cancelar", null)
            .show()
        input.requestFocus()
    }

    private fun snack(text: String) = Snackbar.make(root, text, Snackbar.LENGTH_SHORT).show()

    // ------------------------------------------------------------ filas

    private inner class SongAdapter : RecyclerView.Adapter<SongHolder>() {
        private var items: List<Song> = emptyList()

        init {
            setHasStableIds(true)
        }

        fun submit(list: List<Song>) {
            items = list
            notifyDataSetChanged()
        }

        override fun getItemCount() = items.size
        override fun getItemId(position: Int) = items[position].id
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            SongHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_song, parent, false))

        override fun onBindViewHolder(holder: SongHolder, position: Int) = holder.bind(items[position], position)
    }

    private inner class SongHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val number = view.findViewById<TextView>(R.id.number)
        private val query = view.findViewById<TextView>(R.id.query)
        private val found = view.findViewById<TextView>(R.id.found)
        private val state = view.findViewById<TextView>(R.id.status)
        private val bar = view.findViewById<LinearProgressIndicator>(R.id.progress)

        fun bind(s: Song, position: Int) {
            number.text = (position + 1).toString()
            query.text = s.query
            val sub = when {
                s.direct -> "Enlace directo"
                s.title.isNotBlank() ->
                    listOf(s.title, s.channel, SongSearch.duration(s.duration)).filter { it.isNotBlank() }.joinToString(" · ")
                s.state == SongState.FAILED || s.state == SongState.NOT_FOUND -> s.detail
                else -> ""
            }
            found.text = sub
            found.visibility = if (sub.isBlank()) View.GONE else View.VISIBLE

            val ctx = itemView.context
            val (label, fg, bg) = when (s.state) {
                SongState.PENDING -> Triple("Pendiente", R.color.text_secondary, R.color.field)
                SongState.SEARCHING -> Triple("Buscando…", R.color.on_accent_soft, R.color.accent_soft)
                SongState.FOUND -> Triple("Encontrada", R.color.success, R.color.success_soft)
                SongState.NOT_FOUND -> Triple("Sin resultados", R.color.error, R.color.error_soft)
                SongState.QUEUED -> Triple("En cola", R.color.on_accent_soft, R.color.accent_soft)
                SongState.DOWNLOADING -> Triple(
                    if (s.progress >= 0) "${s.progress}%" else "Bajando…", R.color.on_accent_soft, R.color.accent_soft
                )
                SongState.DONE -> Triple("✓ Descargada", R.color.success, R.color.success_soft)
                SongState.FAILED -> Triple("Falló", R.color.error, R.color.error_soft)
            }
            state.text = label
            state.setTextColor(ContextCompat.getColor(ctx, fg))
            state.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, bg))

            if (s.state == SongState.DOWNLOADING) {
                val indeterminate = s.progress < 0
                if (bar.isIndeterminate != indeterminate) {
                    bar.visibility = View.INVISIBLE
                    bar.isIndeterminate = indeterminate
                }
                if (!indeterminate) bar.setProgressCompat(s.progress, true)
                bar.visibility = View.VISIBLE
            } else {
                bar.visibility = View.GONE
            }
            itemView.setOnClickListener { songDialog(s) }
        }
    }

    companion object {
        private const val SEARCH_THREADS = 3
    }
}
