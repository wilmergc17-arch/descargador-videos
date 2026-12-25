package com.wilmer.descargador

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.google.android.material.bottomnavigation.BottomNavigationView
import kotlin.concurrent.thread

/** Pantalla principal con tres pestañas: Descargar, Lista (canciones desde Excel) y Ajustes. */
class MainActivity : AppCompatActivity() {
    private lateinit var nav: BottomNavigationView
    private lateinit var panes: Map<Int, View>
    private lateinit var listPane: ListPane
    private lateinit var settingsPane: SettingsPane

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        SongList.init(this)
        askPermissions()

        nav = findViewById(R.id.nav)
        panes = mapOf(
            R.id.tab_download to findViewById(R.id.paneDownload),
            R.id.tab_list to findViewById(R.id.paneList),
            R.id.tab_settings to findViewById(R.id.paneSettings),
        )
        DownloadPane(this, panes.getValue(R.id.tab_download)) { nav.selectedItemId = R.id.tab_list }
        listPane = ListPane(this, panes.getValue(R.id.tab_list))
        settingsPane = SettingsPane(this, panes.getValue(R.id.tab_settings))

        nav.setOnItemSelectedListener { item ->
            panes.forEach { (id, view) -> view.visibility = if (id == item.itemId) View.VISIBLE else View.GONE }
            true
        }
        nav.selectedItemId = savedInstanceState?.getInt(KEY_TAB) ?: R.id.tab_download
        if (savedInstanceState == null) handleIntent(intent)

        thread {
            try {
                Engine.ensureReady(this)
                runOnUiThread { settingsPane.showVersion(null) }
            } catch (e: Exception) {
                runOnUiThread { settingsPane.showError("Error al preparar el motor: ${e.message?.take(120)}") }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** Abre la pestaña Lista desde la notificación, o importa un Excel compartido desde otra app. */
    private fun handleIntent(intent: Intent?) {
        intent ?: return
        if (intent.getStringExtra(EXTRA_TAB) == "lista") nav.selectedItemId = R.id.tab_list
        val uri: Uri? = when (intent.action) {
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            Intent.ACTION_VIEW -> intent.data
            else -> null
        }
        if (uri != null) {
            nav.selectedItemId = R.id.tab_list
            listPane.importUri(uri)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_TAB, nav.selectedItemId)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (nav.selectedItemId != R.id.tab_download) nav.selectedItemId = R.id.tab_download
        else @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun onDestroy() {
        listPane.dispose()
        super.onDestroy()
    }

    private fun askPermissions() {
        val needed = buildList {
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            if (Build.VERSION.SDK_INT <= 28) add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isNotEmpty()) ActivityCompat.requestPermissions(this, needed.toTypedArray(), 1)
    }

    companion object {
        private const val KEY_TAB = "pestana"
        private const val EXTRA_TAB = "pestana"

        fun listIntent(context: Context): Intent =
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_TAB, "lista")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }
}
