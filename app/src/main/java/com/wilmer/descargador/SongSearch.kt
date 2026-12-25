package com.wilmer.descargador

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.text.Normalizer

/** Busca canciones en YouTube (sin cuenta ni clave) y elige la versión original, igual que en la PC. */
object SongSearch {
    private val BAD_WORDS = listOf(
        "karaoke", "cover", "en vivo", "live", "remix", "sped up", "slowed", "reverb", "8d", "nightcore",
        "instrumental", "tutorial", "reaccion", "reaction", "letra", "lyrics", "lyric", "1 hour", "1 hora",
        "acustico", "acoustic", "mix", "bass boosted", "parodia", "como tocar",
    )
    private val GOOD_WORDS = listOf(
        "official", "oficial", "audio", "video oficial", "official video", "official audio", "topic",
    )

    fun plain(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .lowercase()
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()

    /** Resultados de YouTube ordenados del más probable al menos probable. */
    fun search(context: Context, query: String, count: Int = 6): List<Candidate> =
        rank(query, youtube(context, query, count))

    fun youtube(context: Context, query: String, count: Int = 6): List<Candidate> {
        Engine.ensureReady(context)
        Engine.updateIfStale(context)
        val request = YoutubeDLRequest("ytsearch$count:$query").apply {
            addOption("--flat-playlist")
            addOption("--dump-single-json")
            addOption("--no-warnings")
            addOption("--extractor-args", "youtube:lang=es")
        }
        val out = YoutubeDL.getInstance().execute(request, null, null).out
        val json = out.substring(out.indexOf('{').coerceAtLeast(0))
        val entries = JSONObject(json).optJSONArray("entries") ?: return emptyList()
        return (0 until entries.length()).mapNotNull { i ->
            val e = entries.optJSONObject(i) ?: return@mapNotNull null
            val id = e.optString("id").ifBlank { return@mapNotNull null }
            val ie = e.optString("ie_key")
            if (ie.isNotEmpty() && ie != "Youtube") return@mapNotNull null
            Candidate(
                url = "https://www.youtube.com/watch?v=$id",
                title = e.optString("title"),
                channel = e.optString("channel").ifBlank { e.optString("uploader") },
                duration = e.optDouble("duration", 0.0).takeIf { it > 0 },
            )
        }
    }

    fun rank(query: String, candidates: List<Candidate>): List<Candidate> =
        candidates.withIndex().sortedByDescending { (i, c) -> score(query, c) - 0.3 * i }.map { it.value }

    /** Puntaje: título parecido, canal oficial y duración de canción normal. */
    fun score(query: String, c: Candidate): Double {
        val q = plain(query)
        val title = plain(c.title)
        val channel = plain(c.channel)
        val qwords = q.split(' ').filter { it.length > 1 }
        var s = 0.0
        if (qwords.isNotEmpty()) {
            val hay = (title.split(' ') + channel.split(' ')).toSet()
            s += 10.0 * qwords.count { it in hay } / qwords.size
        }
        for (w in BAD_WORDS) if (" $w " in " $title " && " $w " !in " $q ") s -= 4
        for (w in GOOD_WORDS) if (" $w " in " $title " || " $w " in " $channel ") s += 1.5
        if (channel.endsWith(" topic") || channel.endsWith("vevo")) s += 2
        c.duration?.let { d ->
            if (d in 90.0..600.0) s += 2 else if (d > 1200 || d < 45) s -= 5
        }
        return s
    }

    /** Busca una canción de la lista y deja elegido el mejor resultado. */
    fun find(context: Context, id: Long) {
        val query = SongList.get(id)?.query ?: return
        SongList.update(id) { it.state = SongState.SEARCHING; it.detail = "" }
        try {
            val found = search(context, query)
            SongList.update(id) { s ->
                s.candidates = found
                if (found.isEmpty()) {
                    s.state = SongState.NOT_FOUND
                } else {
                    s.choose(found.first())
                    s.state = SongState.FOUND
                }
            }
        } catch (e: Exception) {
            val msg = e.message.orEmpty().lines().lastOrNull { it.startsWith("ERROR") } ?: e.message.orEmpty()
            SongList.update(id) { it.state = SongState.NOT_FOUND; it.detail = msg.take(300) }
        }
    }

    fun duration(d: Double?): String {
        if (d == null || d <= 0) return ""
        val t = d.toInt()
        return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, t % 3600 / 60, t % 60)
        else "%d:%02d".format(t / 60, t % 60)
    }
}
