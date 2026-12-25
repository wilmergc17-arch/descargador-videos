package com.wilmer.descargador

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

enum class SongState { PENDING, SEARCHING, FOUND, NOT_FOUND, QUEUED, DOWNLOADING, DONE, FAILED }

data class Candidate(val url: String, val title: String, val channel: String, val duration: Double?)

/** Una fila de la lista: lo que se busca y lo que se encontró. */
class Song(val id: Long, var query: String) {
    var url: String? = null
    var title = ""
    var channel = ""
    var duration: Double? = null
    var candidates: List<Candidate> = emptyList()
    var state = SongState.PENDING
    var detail = ""
    var progress = -1

    /** La fila del Excel ya traía un enlace: no hace falta buscarla. */
    var direct = false

    fun choose(c: Candidate) {
        url = c.url
        title = c.title
        channel = c.channel
        duration = c.duration
    }
}

/**
 * La lista de canciones vive aquí (y en un archivo) para que siga igual aunque se cierre la app
 * y para que el servicio de descargas pueda ir marcando cada canción.
 */
object SongList {
    private val main = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<() -> Unit>()
    private val items = mutableListOf<Song>()
    private var nextId = 1L
    private var file: File? = null
    private var notifyPosted = false
    private val saveTask = Runnable { save() }

    @Volatile
    var name = "Lista"
        private set

    @Synchronized
    fun init(context: Context) {
        if (file != null) return
        file = File(context.applicationContext.filesDir, "lista.json")
        load()
    }

    @Synchronized
    fun snapshot(): List<Song> = items.toList()

    @Synchronized
    fun get(id: Long): Song? = items.firstOrNull { it.id == id }

    /** Agrega canciones sin repetir; devuelve cuántas eran nuevas. */
    fun add(entries: List<SheetReader.Entry>, listName: String?): Int {
        val added = synchronized(this) {
            if (items.isEmpty() && !listName.isNullOrBlank()) name = listName
            val known = items.map { it.url ?: SongSearch.plain(it.query) }.toMutableSet()
            var count = 0
            for (e in entries) {
                val key = e.link ?: SongSearch.plain(e.query)
                if (key.isBlank() || !known.add(key)) continue
                items += Song(nextId++, e.query.ifBlank { e.link!! }).apply {
                    if (e.link != null) {
                        url = e.link
                        title = e.query.ifBlank { e.link }
                        direct = true
                        state = SongState.FOUND
                    }
                }
                count++
            }
            count
        }
        changed()
        return added
    }

    fun rename(newName: String) {
        name = newName.ifBlank { "Lista" }
        changed()
    }

    fun remove(id: Long) {
        synchronized(this) { items.removeAll { it.id == id } }
        changed()
    }

    fun clear() {
        synchronized(this) {
            items.clear()
            name = "Lista"
        }
        changed()
    }

    /** Cambia una canción desde cualquier hilo y avisa a la pantalla. */
    fun update(id: Long, block: (Song) -> Unit) {
        val found = synchronized(this) { items.firstOrNull { it.id == id }?.also(block) }
        if (found != null) changed()
    }

    fun addListener(l: () -> Unit) {
        listeners += l
    }

    fun removeListener(l: () -> Unit) {
        listeners -= l
    }

    /** Junta varios cambios seguidos en un solo refresco de pantalla y guarda al poco rato. */
    private fun changed() {
        synchronized(this) {
            if (notifyPosted) return
            notifyPosted = true
        }
        main.postDelayed({
            synchronized(this) { notifyPosted = false }
            listeners.toList().forEach { it() }
            main.removeCallbacks(saveTask)
            main.postDelayed(saveTask, 1500)
        }, 120)
    }

    @Synchronized
    private fun save() {
        val f = file ?: return
        val arr = JSONArray()
        for (s in items) {
            arr.put(JSONObject().apply {
                put("id", s.id)
                put("query", s.query)
                put("url", s.url ?: "")
                put("title", s.title)
                put("channel", s.channel)
                put("duration", s.duration ?: 0.0)
                put("state", s.state.name)
                put("detail", s.detail)
                put("direct", s.direct)
                put("candidates", JSONArray().apply {
                    s.candidates.forEach { c ->
                        put(JSONObject().put("url", c.url).put("title", c.title).put("channel", c.channel)
                            .put("duration", c.duration ?: 0.0))
                    }
                })
            })
        }
        runCatching { f.writeText(JSONObject().put("name", name).put("items", arr).toString()) }
    }

    private fun load() {
        val f = file ?: return
        val root = runCatching { JSONObject(f.readText()) }.getOrNull() ?: return
        name = root.optString("name", "Lista")
        val arr = root.optJSONArray("items") ?: return
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val s = Song(o.optLong("id", nextId), o.optString("query"))
            s.url = o.optString("url").ifBlank { null }
            s.title = o.optString("title")
            s.channel = o.optString("channel")
            s.duration = o.optDouble("duration", 0.0).takeIf { it > 0 }
            s.detail = o.optString("detail")
            s.direct = o.optBoolean("direct")
            s.candidates = o.optJSONArray("candidates")?.let { ca ->
                (0 until ca.length()).map { j ->
                    val c = ca.getJSONObject(j)
                    Candidate(c.optString("url"), c.optString("title"), c.optString("channel"),
                        c.optDouble("duration", 0.0).takeIf { it > 0 })
                }
            }.orEmpty()
            // Lo que quedó a medias al cerrar la app vuelve a su estado anterior.
            s.state = when (val st = runCatching { SongState.valueOf(o.optString("state")) }.getOrNull()) {
                null, SongState.SEARCHING -> if (s.url != null) SongState.FOUND else SongState.PENDING
                SongState.QUEUED, SongState.DOWNLOADING -> SongState.FOUND
                else -> st
            }
            items += s
            nextId = maxOf(nextId, s.id + 1)
        }
    }
}
