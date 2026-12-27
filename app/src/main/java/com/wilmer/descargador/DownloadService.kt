package com.wilmer.descargador

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Descarga los enlaces en cola, uno a la vez, mostrando el progreso en una notificación.
 * Para cada enlace prueba varios métodos en orden hasta que uno funcione:
 * API sin cuenta propia de la red (TikTok, X) → yt-dlp (más de 1.800 sitios, incluido Ok.ru)
 * → servidores públicos de cobalt → descarga directa (para enlaces sacados del navegador).
 */
class DownloadService : Service() {
    private val executor = Executors.newSingleThreadExecutor()
    private val pending = AtomicInteger(0)

    @Volatile
    private var currentId: String? = null

    @Volatile
    private var worker: Thread? = null

    @Volatile
    private var cancelled = false

    // Lista de canciones: "Detener" sube la generación y las canciones en cola de antes se saltan.
    private val listGen = AtomicInteger(0)
    private val listOk = AtomicInteger(0)
    private val listFailed = AtomicInteger(0)

    @Volatile
    private var currentSong = -1L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            cancelled = true
            currentId?.let { YoutubeDL.getInstance().destroyProcessById(it) }
            worker?.interrupt()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_CANCEL_LIST) {
            listGen.incrementAndGet()
            if (currentSong >= 0) {
                cancelled = true
                currentId?.let { YoutubeDL.getInstance().destroyProcessById(it) }
                worker?.interrupt()
            }
            if (pending.get() == 0) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        // Debe llamarse enseguida tras startForegroundService, aunque el intent venga vacío.
        ServiceCompat.startForeground(
            this, NOTIF_PROGRESS, progressNotification("Preparando…", -1),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        )
        val url = intent?.getStringExtra(EXTRA_URL)
        if (url == null) {
            if (pending.get() == 0) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        val audioOnly = intent.getBooleanExtra(EXTRA_AUDIO, false)
        val referer = intent.getStringExtra(EXTRA_REFERER)
        val songId = intent.getLongExtra(EXTRA_SONG, -1)
        val folder = intent.getStringExtra(EXTRA_FOLDER)
        val fmt = Formato(intent.getIntExtra(EXTRA_HEIGHT, 0), intent.getStringExtra(EXTRA_AUDIO_FORMAT) ?: "mp3")
        val gen = listGen.get()
        pending.incrementAndGet()
        executor.execute {
            worker = Thread.currentThread()
            cancelled = false
            try {
                if (songId < 0) {
                    download(url, audioOnly, referer, -1, null, fmt)
                } else if (gen != listGen.get()) {
                    SongList.update(songId) { it.state = SongState.FOUND; it.progress = -1 }
                } else {
                    currentSong = songId
                    download(url, audioOnly, null, songId, folder, fmt)
                    currentSong = -1
                    // Una pausa corta entre canciones para que YouTube no lo tome por un robot.
                    if (pending.get() > 1 && gen == listGen.get()) Thread.sleep(1500L + (Math.random() * 2000).toLong())
                }
            } catch (_: InterruptedException) {
            } finally {
                currentSong = -1
                worker = null
                Thread.interrupted()
                if (pending.decrementAndGet() == 0) {
                    notifyListSummary()
                    stopSelfResult(startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun download(
        sharedUrl: String, audioOnly: Boolean, referer: String?, songId: Long, folder: String?, fmt: Formato = Formato(),
    ) {
        val song = songId >= 0
        val label = if (song) SongList.get(songId)?.let { it.title.ifBlank { it.query } } else null
        if (song) SongList.update(songId) { it.state = SongState.DOWNLOADING; it.progress = -1; it.detail = "" }
        if (referer == null) showProgress("Abriendo enlace…", -1, label)
        val url = if (referer == null) Links.resolve(sharedUrl) else sharedUrl
        val jobId = UUID.randomUUID().toString()
        val dir = File(cacheDir, "descargas/$jobId").apply { mkdirs() }
        var lastUpdate = 0L
        val onProgress = { percent: Int ->
            val now = System.currentTimeMillis()
            if (now - lastUpdate > 700) {
                lastUpdate = now
                showProgress("Descargando…", percent.coerceIn(0, 100), label)
                if (song) SongList.update(songId) { it.progress = percent.coerceIn(0, 100) }
            }
        }

        var tikTokFromYtDlp: String? = null
        var ytDlpError: String? = null
        val methods = buildList<Pair<String, () -> Unit>> {
            if (referer == null && (TikTokApi.handles(url) || TikTokApi.handles(sharedUrl))) add("TikTok" to { TikTokApi.download(if (TikTokApi.handles(url)) url else sharedUrl, dir, onProgress); Unit })
            if (referer == null && !audioOnly && XApi.handles(url)) add("X" to { XApi.download(url, dir, onProgress); Unit })
            if (referer == null && !audioOnly && OkRuApi.handles(url)) add("Ok.ru" to {
                try {
                    OkRuApi.download(url, dir, onProgress, if (audioOnly) 0 else fmt.height)
                } catch (e: OkRuApi.HlsOnly) {
                    // Solo hay stream HLS: yt-dlp lo baja y une con ffmpeg.
                    runYtDlp(e.url, false, "https://ok.ru/", dir, jobId, onProgress, fmt = fmt)
                }
                Unit
            })
            add("yt-dlp" to {
                try {
                    runYtDlp(url, audioOnly, referer, dir, jobId, onProgress, fmt = fmt)
                } catch (e: Exception) {
                    tikTokFromYtDlp = TikTokApi.urlFromYtDlpError(e.message)
                    ytDlpError = e.message
                    throw e
                }
                Unit
            })
            // YouTube a veces pide "confirma que no eres un robot": se prueba con otros clientes de YouTube.
            if (isYouTube(url)) add("yt-dlp (otro cliente)" to {
                if (!isBotBlock(ytDlpError)) throw java.io.IOException("no aplica")
                runYtDlp(url, audioOnly, referer, dir, jobId, onProgress, ALT_CLIENTS, fmt)
                Unit
            })
            // Si yt-dlp reconoció un TikTok que no se detectó por el enlace, se prueba la API sin cuenta con su id.
            if (referer == null && !(TikTokApi.handles(url) || TikTokApi.handles(sharedUrl))) add("TikTok por id" to {
                val tiktokUrl = tikTokFromYtDlp ?: throw java.io.IOException("no aplica")
                TikTokApi.download(tiktokUrl, dir, onProgress)
                Unit
            })
            if (referer == null) {
                add("respaldo" to { CobaltApi.download(this@DownloadService, url, audioOnly, dir, onProgress, fmt.height, fmt.audio); Unit })
            } else {
                add("directa" to {
                    val name = Http.safeName(Uri.parse(url).lastPathSegment?.substringBeforeLast('.') ?: "", "video")
                    Http.save(url, File(dir, "$name.${Http.guessExtension(url, null)}"), onProgress, mapOf("Referer" to referer))
                    Unit
                })
            }
        }

        val log = StringBuilder()
        log.append("${getString(R.string.app_name)} ${BuildConfig.VERSION_NAME} · Android ${Build.VERSION.RELEASE}\n")
        log.append("Compartido: $sharedUrl\n")
        log.append("Enlace usado: $url\n")
        log.append("Formato: ${if (audioOnly) fmt.audio.uppercase() else if (fmt.height > 0) "${fmt.height}p" else "mejor calidad"}\n")
        log.append("Métodos: ${methods.joinToString { it.first }}\n\n")

        try {
            val errors = mutableListOf<Pair<String, Exception>>()
            for ((name, method) in methods) {
                if (cancelled) throw InterruptedException()
                try {
                    log.append("▶ $name\n")
                    showProgress(if (errors.isEmpty()) "Descargando…" else "Probando otro método…", -1, label)
                    method()
                    val got = downloadedFiles(dir)
                    // Una página de error o una miniatura guardada como .mp4 no cuenta: se prueba el siguiente método.
                    val bad = got.filterNot { Http.looksLikeMedia(it) }
                    if (got.isNotEmpty() && bad.isEmpty()) {
                        log.append("✓ $name\n")
                        break
                    }
                    if (bad.isNotEmpty()) {
                        throw java.io.IOException("lo bajado no es un video: " + bad.joinToString { "${it.name.takeLast(30)} (${it.length()} bytes)" })
                    }
                    throw java.io.IOException("terminó sin archivos")
                } catch (e: YoutubeDL.CanceledException) {
                    throw e
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    if (cancelled) throw InterruptedException()
                    log.append("✗ $name: ${e.javaClass.simpleName}: ${e.message?.take(1500)}\n\n")
                    errors += name to e
                    dir.listFiles()?.forEach { it.deleteRecursively() }
                }
            }

            val files = downloadedFiles(dir)
            if (files.isEmpty()) {
                // El error de yt-dlp es el más informativo para el resumen; el informe completo va aparte.
                val main = errors.firstOrNull { it.first == "yt-dlp" }?.second ?: errors.firstOrNull()?.second
                val message = main?.let { friendlyError(it) } ?: "No se encontró ningún archivo"
                ReportActivity.file(this).writeText(log.toString())
                if (song) songFailed(songId, message) else notifyFailure(url, referer, message)
                return
            }
            showProgress("Guardando en la galería…", -1, label)
            val saved = files.map { MediaSaver.save(this, it, folder) }
            val title = files.first().nameWithoutExtension.substringBeforeLast(" [")
            if (song) {
                listOk.incrementAndGet()
                SongList.update(songId) { it.state = SongState.DONE; it.progress = -1; it.detail = "" }
            } else {
                notifyDone(title, saved.first(), files.size)
            }
        } catch (_: YoutubeDL.CanceledException) {
            if (song) songCancelled(songId) else notifyResult("Descarga cancelada", url, null)
        } catch (_: InterruptedException) {
            if (song) songCancelled(songId) else notifyResult("Descarga cancelada", url, null)
        } catch (e: Exception) {
            log.append("✗ error general: ${e.javaClass.simpleName}: ${e.message?.take(1500)}\n")
            ReportActivity.file(this).writeText(log.toString())
            if (song) songFailed(songId, friendlyError(e)) else notifyFailure(url, referer, friendlyError(e))
        } finally {
            currentId = null
            dir.deleteRecursively()
        }
    }

    private fun downloadedFiles(dir: File) = dir.listFiles()
        ?.filter { it.isFile && it.length() > 0 && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
        ?.sortedBy { it.name }
        .orEmpty()

    private fun songFailed(id: Long, message: String) {
        listFailed.incrementAndGet()
        SongList.update(id) { it.state = SongState.FAILED; it.progress = -1; it.detail = message }
    }

    private fun songCancelled(id: Long) {
        SongList.update(id) { it.state = SongState.FOUND; it.progress = -1 }
    }

    /** Al terminar una lista, una sola notificación con el resumen (en vez de una por canción). */
    private fun notifyListSummary() {
        val ok = listOk.getAndSet(0)
        val failed = listFailed.getAndSet(0)
        if (ok + failed == 0) return
        val open = PendingIntent.getActivity(
            this, 7, MainActivity.listIntent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = buildString {
            append(if (ok == 1) "1 canción guardada" else "$ok canciones guardadas")
            if (failed > 0) append(" · $failed no se pudieron bajar")
            append(" en Música › Descargar Video")
        }
        notifyResult("Lista terminada", text, open)
    }

    private fun isYouTube(url: String): Boolean {
        val host = Uri.parse(url).host?.lowercase()?.removePrefix("www.")?.removePrefix("m.") ?: return false
        return host == "youtube.com" || host == "youtu.be" || host == "music.youtube.com" || host.endsWith(".youtube.com")
    }

    private fun isBotBlock(msg: String?): Boolean =
        msg != null && listOf("not a bot", "confirm you", "sign in to confirm", "429").any { msg.contains(it, true) }

    private fun runYtDlp(
        url: String, audioOnly: Boolean, referer: String?, dir: File, jobId: String, onProgress: (Int) -> Unit,
        extractorArgs: String? = null, fmt: Formato = Formato(),
    ) {
        Engine.ensureReady(this)
        Engine.updateIfStale(this)

        val request = YoutubeDLRequest(url).apply {
            addOption("-o", "${dir.absolutePath}/%(title).70B [%(id)s].%(ext)s")
            addOption("--no-playlist")
            addOption("--no-mtime")
            addOption("--windows-filenames")
            if (audioOnly) {
                addOption("-x")
                addOption("--audio-format", fmt.audio)
                addOption("--audio-quality", "0")
            } else {
                addOption("-f", videoFormat(fmt.height))
                addOption("--merge-output-format", "mp4")
            }
            if (referer != null) {
                addOption("--referer", referer)
                addOption("--add-header", "Origin:" + Uri.parse(referer).let { "${it.scheme}://${it.host}" })
            }
            Cookies.fileIfAny(this@DownloadService)?.let { addOption("--cookies", it.absolutePath) }
            if (extractorArgs != null) addOption("--extractor-args", extractorArgs)
        }

        currentId = jobId
        try {
            YoutubeDL.getInstance().execute(request, jobId) { progress, _, _ -> onProgress(progress.toInt()) }
        } finally {
            currentId = null
        }
    }

    private fun friendlyError(e: Exception): String {
        val msg = e.message.orEmpty()
        val line = msg.lines().lastOrNull { it.startsWith("ERROR:") }?.removePrefix("ERROR:")?.trim() ?: msg
        val hint = when {
            listOf("login", "cookies", "sign in", "private", "authentication").any { line.contains(it, true) } ->
                "La red bloqueó la descarga sin cuenta (en TikTok suele ser un video marcado para adultos)."
            line.contains("Unsupported URL", true) -> "Ese enlace no tiene un video que se pueda descargar."
            line.contains("Unable to resolve host", true) -> "Sin conexión a internet."
            else -> null
        }
        // El detalle original de yt-dlp ayuda a diagnosticar qué red falla y por qué.
        val detail = line.take(400).ifBlank { "Error desconocido" }
        return if (hint != null) "$hint\n\nDetalle: $detail" else detail
    }

    private fun progressNotification(text: String, percent: Int, label: String? = null) =
        NotificationCompat.Builder(this, App.CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(
                (label ?: getString(R.string.app_name)).take(60) +
                    pending.get().let { if (it > 1) " (${it - 1} en cola)" else "" }
            )
            .setContentText(if (percent >= 0) "$text $percent%" else text)
            .setProgress(100, percent.coerceAtLeast(0), percent < 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                0, "Cancelar",
                PendingIntent.getService(
                    this, 0, Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .build()

    @SuppressLint("MissingPermission")
    private fun showProgress(text: String, percent: Int, label: String? = null) {
        val nm = NotificationManagerCompat.from(this)
        if (nm.areNotificationsEnabled()) nm.notify(NOTIF_PROGRESS, progressNotification(text, percent, label))
    }

    private fun notifyDone(title: String, saved: MediaSaver.Saved, count: Int) {
        val open = saved.uri?.let { uri ->
            PendingIntent.getActivity(
                this, uri.hashCode(),
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, saved.mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE
            )
        }
        val text = if (count > 1) "$count archivos guardados en la galería" else "Guardado en la galería"
        notifyResult(text, title, open)
    }

    /** Si nada funcionó, ofrece abrir la página en el navegador de la app para buscar el video a mano. */
    /** Al tocar la notificación se abre el informe completo, con botones para copiarlo o buscar en el navegador. */
    private fun notifyFailure(url: String, referer: String?, message: String) {
        val open = PendingIntent.getActivity(
            this, url.hashCode(),
            ReportActivity.intent(this, if (referer == null) url else null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        notifyResult("No se pudo descargar", "${message.take(300)}\n\nToca para ver el informe completo.", open)
    }

    @SuppressLint("MissingPermission")
    private fun notifyResult(title: String, text: String, open: PendingIntent?) {
        val nm = NotificationManagerCompat.from(this)
        if (!nm.areNotificationsEnabled()) return
        nm.notify(
            (System.currentTimeMillis() % Int.MAX_VALUE).toInt(),
            NotificationCompat.Builder(this, App.CHANNEL_RESULT)
                .setSmallIcon(R.drawable.ic_stat_download)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
        )
    }

    companion object {
        private const val NOTIF_PROGRESS = 1
        private const val EXTRA_URL = "url"
        private const val EXTRA_AUDIO = "audio"
        private const val EXTRA_REFERER = "referer"
        private const val EXTRA_SONG = "cancion"
        private const val EXTRA_FOLDER = "carpeta"
        private const val EXTRA_HEIGHT = "altura"
        private const val EXTRA_AUDIO_FORMAT = "formato_audio"
        private const val ACTION_CANCEL = "cancelar"
        private const val ACTION_CANCEL_LIST = "cancelar_lista"
        private const val ALT_CLIENTS = "youtube:player_client=tv,web_safari,mweb"

        // H.264 + AAC primero para que cualquier galería lo reproduzca; si no existe, lo mejor disponible.
        private const val VIDEO_FORMAT =
            "bv*[vcodec^=avc]+ba[ext=m4a]/bv*[vcodec^=avc]+ba/b[ext=mp4]/bv*+ba/b"

        /** Con [height] > 0 limita la resolución (720 = hasta 720p); si no existe esa, la más cercana por debajo. */
        fun videoFormat(height: Int): String {
            if (height <= 0) return VIDEO_FORMAT
            val h = "[height<=$height]"
            return "bv*$h[vcodec^=avc]+ba[ext=m4a]/bv*$h[vcodec^=avc]+ba/b$h[ext=mp4]/bv*$h+ba/b$h/$VIDEO_FORMAT"
        }

        /** [referer] se usa para enlaces de video sacados de una página en el navegador de la app. */
        fun start(context: Context, url: String, audioOnly: Boolean, referer: String? = null, format: Formato = Formato()) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, DownloadService::class.java)
                    .putExtra(EXTRA_URL, url)
                    .putExtra(EXTRA_AUDIO, audioOnly)
                    .putExtra(EXTRA_REFERER, referer)
                    .putExtra(EXTRA_HEIGHT, format.height)
                    .putExtra(EXTRA_AUDIO_FORMAT, format.audio)
            )
        }

        /** Canción de la lista: se guarda en Música (o Películas) › Descargar Video › [folder]. */
        fun startSong(context: Context, songId: Long, url: String, audioOnly: Boolean, folder: String) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, DownloadService::class.java)
                    .putExtra(EXTRA_URL, url)
                    .putExtra(EXTRA_AUDIO, audioOnly)
                    .putExtra(EXTRA_SONG, songId)
                    .putExtra(EXTRA_FOLDER, folder)
            )
        }

        /** Detiene la lista: la canción en curso se cancela y las que esperaban en cola se saltan. */
        fun cancelList(context: Context) {
            runCatching {
                context.startService(Intent(context, DownloadService::class.java).setAction(ACTION_CANCEL_LIST))
            }
        }
    }
}

/** Formato elegido en el botón flotante del navegador: [height] 0 = mejor calidad; [audio] "mp3" o "m4a". */
data class Formato(val height: Int = 0, val audio: String = "mp3")
