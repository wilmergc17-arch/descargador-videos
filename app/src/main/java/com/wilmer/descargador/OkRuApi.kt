package com.wilmer.descargador

import android.net.Uri
import java.io.File
import java.io.IOException

/**
 * Ok.ru sin yt-dlp: abre la página del reproductor (embed, móvil y normal), busca los enlaces
 * directos del CDN (okcdn.ru / mycdn.me) y baja el de mejor calidad. Si solo hay HLS (m3u8),
 * lo devuelve para que yt-dlp lo baje con ffmpeg.
 */
object OkRuApi {
    private val ID = Regex("""/(?:video|videoembed|live)/(\d+)""")
    private val CDN_URL = Regex("""https://[a-z0-9.-]+\.(?:okcdn\.ru|mycdn\.me)/[^"'\s<>\\]+""")

    fun handles(url: String): Boolean {
        val host = Uri.parse(url).host?.lowercase()?.removePrefix("www.")?.removePrefix("m.") ?: return false
        return (host == "ok.ru" || host == "odnoklassniki.ru") && ID.containsMatchIn(url)
    }

    /** Devuelve los archivos bajados, o lanza [HlsOnly] con el enlace m3u8 si no hay mp4 directo. */
    /** Calidades (alto en píxeles) disponibles sin bajar nada, de mayor a menor. Vacío si no se encontraron. */
    fun qualities(url: String): List<Int> {
        val id = ID.find(url)?.groupValues?.get(1) ?: return emptyList()
        val heights = sortedSetOf<Int>(compareByDescending { it })
        for ((page, ua) in listOf("https://ok.ru/videoembed/$id" to Http.DESKTOP_UA, "https://m.ok.ru/video/$id" to Http.UA)) {
            try {
                val headers = mutableMapOf("User-Agent" to ua, "Accept-Language" to "es,en;q=0.8")
                Cookies.header(page)?.let { headers["Cookie"] = it }
                val html = clean(Http.get(page, headers))
                // En el JSON del reproductor: {"name":"hd","url":"…type=4…"}; también sirven los type= de los enlaces.
                Regex(""""name"\s*:\s*"(mobile|lowest|low|sd|hd|full|quad|ultra)"""").findAll(html)
                    .forEach { m -> NAME_HEIGHT[m.groupValues[1]]?.let { heights += it } }
                CDN_URL.findAll(html).forEach { m -> heightOfType(quality(m.value))?.let { heights += it } }
                if (heights.isNotEmpty()) break
            } catch (e: InterruptedException) {
                throw e
            } catch (_: Exception) {
            }
        }
        return heights.toList()
    }

    /** [maxHeight] > 0: la mejor calidad que no pase de esa altura (si no hay ninguna, la más baja). */
    fun download(url: String, dir: File, onProgress: (Int) -> Unit, maxHeight: Int = 0): List<File> {
        val id = ID.find(url)?.groupValues?.get(1) ?: throw IOException("Ok.ru: enlace sin id de video")
        val pages = listOf(
            "https://ok.ru/videoembed/$id" to Http.DESKTOP_UA,
            "https://m.ok.ru/video/$id" to Http.UA,
            "https://ok.ru/video/$id" to Http.DESKTOP_UA,
        )
        val errors = mutableListOf<String>()
        var hls: String? = null
        for ((page, ua) in pages) {
            try {
                // Si el usuario inició sesión en Ok.ru dentro de la app, se usan sus cookies (videos privados o con edad).
                val headers = mutableMapOf("User-Agent" to ua, "Accept-Language" to "es,en;q=0.8")
                Cookies.header(page)?.let { headers["Cookie"] = it }
                val html = clean(Http.get(page, headers))
                val urls = CDN_URL.findAll(html).map { it.value.trimEnd(',', ';') }.distinct().toList()
                hls = hls ?: urls.firstOrNull { it.contains(".m3u8") }
                    ?: Regex(""""(?:hlsManifestUrl|ondemandHls|hlsMasterPlaylistUrl)"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1)
                // Videos: servidores vdNN.okcdn.ru / vdNN.mycdn.me (las imágenes vienen de otros servidores).
                val direct = urls.filter { u ->
                    !u.contains(".m3u8") && !u.contains(".mpd") &&
                        (u.contains("type=") || Regex("""^https://vd[0-9a-z-]*\.""").containsMatchIn(u))
                }.toMutableList()
                // Versión móvil: el video se sirve por un enlace de redirección de m.ok.ru.
                Regex("""https://m\.ok\.ru/dk\?st\.cmd=moviePlaybackRedirect[^"'\s<>]+""").findAll(html)
                    .forEach { direct += it.value }
                // Reproductor de escritorio: los datos pueden venir aparte, en metadataUrl.
                if (direct.isEmpty()) {
                    Regex(""""metadataUrl"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1)?.let { meta ->
                        val metaHtml = clean(Http.postForm(if (meta.startsWith("http")) meta else "https://ok.ru$meta", ""))
                        CDN_URL.findAll(metaHtml).map { it.value }.filter { it.contains("type=") || it.contains("vd") }
                            .forEach { direct += it }
                        hls = hls ?: Regex(""""(?:hlsManifestUrl|ondemandHls)"\s*:\s*"([^"]+)"""").find(metaHtml)?.groupValues?.get(1)
                    }
                }
                val fits = if (maxHeight > 0) direct.filter { (heightOfType(quality(it)) ?: 0) <= maxHeight } else direct
                val best = fits.maxByOrNull { quality(it) } ?: direct.minByOrNull { quality(it) }
                if (best != null) {
                    val title = Regex("""<title>([^<]*)</title>""").find(html)?.groupValues?.get(1)
                    val file = File(dir, "${Http.safeName(title ?: "", "Ok.ru")} [$id].mp4")
                    Http.save(best, file, onProgress, mapOf("Referer" to "https://ok.ru/", "User-Agent" to ua))
                    return listOf(file)
                }
                val hosts = urls.mapNotNull { Uri.parse(it).host }.distinct().take(3).joinToString()
                val hint = listOf("заблокирован", "недоступ", "blocked", "unavailable", "private", "Войдите", "login")
                    .firstOrNull { html.contains(it, true) }?.let { ", página dice: $it" } ?: ""
                errors += "${Uri.parse(page).host}: sin video (${urls.size} enlaces: $hosts$hint)"
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                errors += "${Uri.parse(page).host}: ${e.message?.take(80)}"
            }
        }
        hls?.let { throw HlsOnly(it) }
        throw IOException("Ok.ru: " + errors.joinToString(" | "))
    }

    class HlsOnly(val url: String) : IOException("solo HLS")

    /** Ok.ru guarda los datos del reproductor como JSON escapado dentro de atributos HTML. */
    private fun clean(html: String) = html
        .replace("&quot;", "\"").replace("&amp;", "&")
        .replace("\\\\u0026", "&").replace("\\u0026", "&")
        .replace("\\\\/", "/").replace("\\/", "/")
        .replace("\\\"", "\"").replace("\\\\", "\\")

    private val NAME_HEIGHT = mapOf(
        "mobile" to 144, "lowest" to 240, "low" to 360, "sd" to 480, "hd" to 720, "full" to 1080, "quad" to 1440, "ultra" to 2160,
    )

    /** type= del CDN de Ok.ru: 0 = 144p, 1 = 240p, 2 = 360p, 3 = 480p, 4 = 720p, 5 = 1080p, 6 = 1440p, 7 = 4K. */
    fun heightOfType(type: Int): Int? = listOf(144, 240, 360, 480, 720, 1080, 1440, 2160).getOrNull(type)

    /** En el CDN de Ok.ru, type=0 es la peor calidad y números mayores son mejores. */
    fun quality(url: String) =
        Regex("""[?&]type=(\d+)""").find(url)?.groupValues?.get(1)?.toIntOrNull() ?: -1
}
