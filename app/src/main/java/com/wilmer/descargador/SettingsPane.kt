package com.wilmer.descargador

import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.snackbar.Snackbar
import com.yausername.youtubedl_android.YoutubeDL
import kotlin.concurrent.thread

/** Pestaña "Ajustes": sesiones opcionales, motor de descarga e informe de errores. */
class SettingsPane(private val activity: AppCompatActivity, private val root: View) {
    private val versionText = root.findViewById<TextView>(R.id.version)

    init {
        mapOf(
            R.id.loginTiktok to "tiktok", R.id.loginOkru to "okru", R.id.loginInstagram to "instagram",
            R.id.loginFacebook to "facebook", R.id.loginX to "x",
        ).forEach { (id, site) ->
            root.findViewById<View>(id).setOnClickListener { LoginActivity.open(activity, Cookies.SITES.getValue(site)) }
        }
        root.findViewById<View>(R.id.logout).setOnClickListener {
            Cookies.clear(activity)
            Snackbar.make(root, "Sesiones cerradas", Snackbar.LENGTH_SHORT).show()
        }
        root.findViewById<View>(R.id.report).setOnClickListener {
            activity.startActivity(ReportActivity.intent(activity, null))
        }
        root.findViewById<View>(R.id.update).setOnClickListener { button ->
            button.isEnabled = false
            versionText.text = "Actualizando…"
            thread {
                val result = try {
                    when (Engine.update(activity)) {
                        YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "Ya tienes la última versión"
                        else -> "Actualizado"
                    }
                } catch (e: Exception) {
                    "No se pudo actualizar: ${e.message?.take(120)}"
                }
                activity.runOnUiThread {
                    button.isEnabled = true
                    showVersion(result)
                }
            }
        }
        versionText.text = "App ${BuildConfig.VERSION_NAME} · preparando motor…"
    }

    fun showVersion(prefix: String?) {
        val v = "App ${BuildConfig.VERSION_NAME} · yt-dlp ${Engine.version(activity)}"
        versionText.text = if (prefix != null) "$prefix\n$v" else v
    }

    fun showError(text: String) {
        versionText.text = text
    }
}
