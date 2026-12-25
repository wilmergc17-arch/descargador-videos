package com.wilmer.descargador

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.charset.Charset
import java.util.zip.ZipInputStream

/**
 * Lee la lista de canciones de un Excel (.xlsx), CSV o texto.
 * - Si hay encabezados (Canción / Título / Nombre, Artista / Cantante, Enlace) se usan esas columnas.
 * - Si no, se unen las celdas de texto de cada fila (los números sueltos, como el puesto 1, 2, 3, se ignoran).
 * - Si una celda trae un enlace, se descarga ese enlace directamente.
 */
object SheetReader {
    class Entry(val query: String, val link: String?)

    private val SONG_WORDS = setOf(
        "cancion", "canciones", "tema", "temas", "titulo", "nombre", "song", "songs", "title", "track", "pista",
        "busqueda", "busquedas", "buscar", "consulta", "query", "search",
    )
    private val ARTIST_WORDS = setOf(
        "artista", "artistas", "interprete", "cantante", "grupo", "banda", "autor", "artist", "band", "singer",
    )
    private val LINK_WORDS = setOf("enlace", "link", "url", "video", "youtube")
    private val ONLY_NUMBER = Regex("""[\d.,#°º)\-\s]+""")

    fun displayName(context: Context, uri: Uri): String {
        val name = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment ?: "Lista"
        return name.substringAfterLast('/')
    }

    fun read(context: Context, uri: Uri): List<Entry> {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IOException("No se pudo abrir el archivo")
        val name = displayName(context, uri).lowercase()
        return when {
            bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() -> fromRows(xlsxRows(bytes))
            bytes.size > 4 && bytes[0] == 0xD0.toByte() && bytes[1] == 0xCF.toByte() -> throw IOException(
                "Ese Excel es del formato antiguo (.xls). Ábrelo en Excel y usa «Guardar como» → " +
                    "«Libro de Excel (.xlsx)», o guárdalo como CSV."
            )
            else -> {
                val text = decode(bytes)
                if (name.endsWith(".csv") || name.endsWith(".tsv")) fromRows(csvRows(text)) else fromText(text)
            }
        }
    }

    /** Una canción por línea (lo que se pega a mano). Acepta columnas separadas por tabulador (copiado de Excel). */
    fun fromText(text: String): List<Entry> = fromRows(text.lines().map { it.split('\t') })

    private fun cell(v: String?): String =
        (v ?: "").replace('"', ' ').replace(Regex("\\s+"), " ").trim()
            .let { if (Regex("""-?\d+\.0+""").matches(it)) it.substringBefore('.') else it }

    private fun headerKind(cell: String): String? {
        val words = SongSearch.plain(cell).split(' ').toSet()
        return when {
            words.any { it in LINK_WORDS } && words.none { it in SONG_WORDS } -> "link"
            words.any { it in ARTIST_WORDS } -> "artist"
            words.any { it in SONG_WORDS } -> "song"
            else -> null
        }
    }

    fun fromRows(raw: List<List<String?>>): List<Entry> {
        val rows = raw.map { r -> r.map { cell(it) } }.filter { r -> r.any { it.isNotEmpty() } }
        if (rows.isEmpty()) return emptyList()
        val cols = mutableMapOf<String, Int>()
        rows[0].forEachIndexed { i, c ->
            val kind = if (c.isNotEmpty() && Links.extract(c) == null) headerKind(c) else null
            if (kind != null && kind !in cols) cols[kind] = i
        }
        val hasHeader = "song" in cols || "artist" in cols
        val body = if (hasHeader) rows.drop(1) else rows
        val out = mutableListOf<Entry>()
        val seen = mutableSetOf<String>()
        for (r in body) {
            val link = r.firstNotNullOfOrNull { Links.extract(it) }
            val query = if (hasHeader) {
                fun get(k: String) = cols[k]?.let { r.getOrNull(it) }.orEmpty()
                listOf(get("artist"), get("song")).filter { it.isNotEmpty() }.joinToString(" - ")
            } else {
                r.filter { it.isNotEmpty() && Links.extract(it) == null && !ONLY_NUMBER.matches(it) }
                    .take(3).joinToString(" - ")
            }.trim(' ', '-')
            if (query.isEmpty() && link == null) continue
            val key = link ?: SongSearch.plain(query)
            if (!seen.add(key)) continue
            out += Entry(query, link)
        }
        return out
    }

    // ------------------------------------------------------------------ Excel (.xlsx)

    private fun xlsxRows(bytes: ByteArray): List<List<String?>> {
        val files = mutableMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                val n = e.name.removePrefix("/")
                if (n == "xl/sharedStrings.xml" || n == "xl/workbook.xml" || n == "xl/_rels/workbook.xml.rels" ||
                    (n.startsWith("xl/worksheets/") && n.endsWith(".xml"))
                ) files[n] = zip.readBytes()
            }
        }
        val shared = files["xl/sharedStrings.xml"]?.let { sharedStrings(it) }.orEmpty()
        val sheets = sheetOrder(files).ifEmpty {
            files.keys.filter { it.startsWith("xl/worksheets/sheet") }
                .sortedBy { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        }
        if (sheets.isEmpty()) throw IOException("El Excel no tiene hojas")
        // Normalmente la lista está en la primera hoja con datos.
        for (s in sheets) {
            val rows = files[s]?.let { sheetRows(it, shared) }.orEmpty()
            if (rows.any { r -> r.any { !it.isNullOrBlank() } }) return rows
        }
        return emptyList()
    }

    private fun parser(bytes: ByteArray): XmlPullParser = Xml.newPullParser().apply {
        setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        setInput(ByteArrayInputStream(bytes), "UTF-8")
    }

    private fun sharedStrings(bytes: ByteArray): List<String> {
        val out = mutableListOf<String>()
        val p = parser(bytes)
        var current: StringBuilder? = null
        var inText = false
        var skip = 0 // texto fonético (<rPh>) no forma parte del valor
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> when (p.name) {
                    "si" -> current = StringBuilder()
                    "t" -> inText = true
                    "rPh" -> skip++
                }
                XmlPullParser.END_TAG -> when (p.name) {
                    "si" -> { out += current.toString(); current = null }
                    "t" -> inText = false
                    "rPh" -> skip--
                }
                XmlPullParser.TEXT -> if (inText && skip == 0) current?.append(p.text)
            }
        }
        return out
    }

    /** Hojas en el orden del libro (workbook.xml + sus relaciones). */
    private fun sheetOrder(files: Map<String, ByteArray>): List<String> {
        val wb = files["xl/workbook.xml"] ?: return emptyList()
        val rels = files["xl/_rels/workbook.xml.rels"] ?: return emptyList()
        val targets = mutableMapOf<String, String>()
        parser(rels).let { p ->
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG && p.name == "Relationship") {
                    val id = p.getAttributeValue(null, "Id") ?: continue
                    val t = p.getAttributeValue(null, "Target") ?: continue
                    targets[id] = if (t.startsWith("/")) t.removePrefix("/") else "xl/" + t.removePrefix("./")
                }
            }
        }
        val out = mutableListOf<String>()
        parser(wb).let { p ->
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG && p.name == "sheet") {
                    val id = p.getAttributeValue(null, "r:id") ?: continue
                    targets[id]?.let { if (it in files) out += it }
                }
            }
        }
        return out
    }

    private fun column(ref: String?): Int {
        if (ref == null) return -1
        var n = 0
        for (ch in ref) {
            if (ch !in 'A'..'Z') break
            n = n * 26 + (ch - 'A' + 1)
        }
        return n - 1
    }

    private fun sheetRows(bytes: ByteArray, shared: List<String>): List<List<String?>> {
        val rows = mutableListOf<List<String?>>()
        val p = parser(bytes)
        var row: MutableList<String?>? = null
        var col = -1
        var type: String? = null
        var value: StringBuilder? = null
        var inValue = false
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> when (p.name) {
                    "row" -> row = mutableListOf()
                    "c" -> {
                        col = column(p.getAttributeValue(null, "r")).let { if (it < 0) row?.size ?: 0 else it }
                        type = p.getAttributeValue(null, "t")
                        value = StringBuilder()
                    }
                    "v", "t" -> inValue = true
                }
                XmlPullParser.END_TAG -> when (p.name) {
                    "v", "t" -> inValue = false
                    "c" -> {
                        val raw = value?.toString().orEmpty()
                        val text = when (type) {
                            "s" -> raw.trim().toIntOrNull()?.let { shared.getOrNull(it) }.orEmpty()
                            "b" -> if (raw == "1") "VERDADERO" else "FALSO"
                            else -> raw
                        }
                        row?.let { r ->
                            while (r.size < col) r += null
                            if (r.size == col) r += text else r[col] = text
                        }
                        value = null
                    }
                    "row" -> { row?.let { rows += it }; row = null }
                }
                XmlPullParser.TEXT -> if (inValue) value?.append(p.text)
            }
        }
        return rows
    }

    // ------------------------------------------------------------------ CSV y texto

    private fun decode(bytes: ByteArray): String {
        val utf8 = Charsets.UTF_8.newDecoder()
        return try {
            utf8.decode(java.nio.ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
        } catch (_: Exception) {
            String(bytes, Charset.forName("windows-1252"))
        }
    }

    private fun csvRows(text: String): List<List<String?>> {
        val first = text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
        val delim = listOf(';', ',', '\t', '|').maxByOrNull { d -> first.count { it == d } } ?: ','
        val rows = mutableListOf<List<String?>>()
        var row = mutableListOf<String?>()
        val cur = StringBuilder()
        var quoted = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                quoted && ch == '"' && i + 1 < text.length && text[i + 1] == '"' -> { cur.append('"'); i++ }
                ch == '"' -> quoted = !quoted
                !quoted && ch == delim -> { row += cur.toString(); cur.clear() }
                !quoted && (ch == '\n' || ch == '\r') -> {
                    if (ch == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                    row += cur.toString(); cur.clear()
                    rows += row; row = mutableListOf()
                }
                else -> cur.append(ch)
            }
            i++
        }
        if (cur.isNotEmpty() || row.isNotEmpty()) { row += cur.toString(); rows += row }
        return rows
    }
}
