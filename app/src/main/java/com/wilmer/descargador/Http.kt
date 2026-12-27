package com.wilmer.descargador

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Peticiones HTTP simples para las APIs de respaldo y la descarga directa de archivos. */
object Http {
    const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"
    const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"

    private fun open(url: String, headers: Map<String, String>): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }

    fun get(url: String, headers: Map<String, String> = emptyMap()): String {
        val conn = open(url, headers)
        try {
            if (conn.responseCode !in 200..299) throw IOException("HTTP ${conn.responseCode} en ${host(url)}")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /** POST con cuerpo JSON. Devuelve el cuerpo aunque el código sea de error, porque algunas APIs explican el fallo ahí. */
    fun postJson(url: String, body: String, headers: Map<String, String> = emptyMap()): String {
        val conn = open(url, headers + mapOf("Content-Type" to "application/json", "Accept" to "application/json"))
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toByteArray()) }
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
                ?: throw IOException("HTTP ${conn.responseCode} en ${host(url)}")
            return stream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    fun postForm(url: String, body: String): String {
        val conn = open(url, mapOf("Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8"))
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toByteArray()) }
            if (conn.responseCode !in 200..299) throw IOException("HTTP ${conn.responseCode} en ${host(url)}")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * true si el archivo parece de verdad un video, audio o imagen (por sus primeros bytes), y no una página
     * de error o una miniatura guardada con nombre .mp4. Así nunca llega a la galería un archivo que no abre.
     */
    fun looksLikeMedia(file: File): Boolean {
        if (!file.isFile || file.length() < 1024) return false
        val head = ByteArray(16)
        val n = file.inputStream().use { it.read(head) }
        if (n < 12) return false
        fun at(i: Int, s: String) = s.indices.all { head[i + it] == s[it].code.toByte() }
        val b0 = head[0].toInt() and 0xFF
        val b1 = head[1].toInt() and 0xFF
        val image = file.extension.lowercase() in setOf("jpg", "jpeg", "png", "webp", "gif")
        return when {
            at(4, "ftyp") || at(4, "moov") || at(4, "mdat") || at(4, "free") || at(4, "wide") -> true // MP4, MOV, M4A
            b0 == 0x1A && b1 == 0x45 -> true // WebM / MKV
            b0 == 0x47 -> true // MPEG-TS
            at(0, "ID3") || (b0 == 0xFF && (b1 and 0xE0) == 0xE0) -> true // MP3 / AAC
            at(0, "OggS") || at(0, "fLaC") || at(0, "FLV") -> true
            at(0, "RIFF") -> image || at(8, "AVI ") || at(8, "WAVE")
            (b0 == 0xFF && b1 == 0xD8) || at(1, "PNG") || at(0, "GIF8") -> image
            b0 == '<'.code || b0 == '{'.code || b0 == '['.code -> false // HTML o JSON de error
            else -> file.length() > 512 * 1024
        }
    }

    fun save(url: String, dest: File, onProgress: (Int) -> Unit, headers: Map<String, String> = emptyMap()) {
        val conn = open(url, headers)
        try {
            if (conn.responseCode !in 200..299) throw IOException("HTTP ${conn.responseCode} al bajar de ${host(url)}")
            val total = conn.contentLengthLong
            var done = 0L
            var lastPercent = -1
            conn.inputStream.use { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (Thread.currentThread().isInterrupted) throw InterruptedException()
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val p = (done * 100 / total).toInt()
                            if (p != lastPercent) {
                                lastPercent = p
                                onProgress(p)
                            }
                        }
                    }
                }
            }
            if (dest.length() == 0L) throw IOException("Archivo vacío de ${host(url)}")
        } finally {
            conn.disconnect()
        }
    }

    /** Extensión a partir del tipo de contenido o de la URL, para nombrar archivos de APIs que no la dan. */
    fun guessExtension(url: String, type: String?): String = when {
        type == "photo" || type == "image" -> "jpg"
        type == "gif" -> "mp4"
        else -> Regex("""\.(mp4|webm|mov|m4a|mp3|jpg|jpeg|png|webp)(\?|$)""", RegexOption.IGNORE_CASE)
            .find(url)?.groupValues?.get(1)?.lowercase() ?: "mp4"
    }

    fun safeName(text: String, fallback: String): String =
        text.replace(Regex("""[\\/:*?"<>|\r\n\t]"""), " ").replace(Regex("""\s+"""), " ").trim()
            .take(70).ifBlank { fallback }

    private fun host(url: String) = runCatching { URL(url).host }.getOrDefault(url)
}
