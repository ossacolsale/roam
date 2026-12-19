package it.ossacolsale.roam

import android.Manifest.permission.*
import android.app.Activity
import android.content.*
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.*
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private companion object {
        const val WIFI_PANEL = 2
        const val PANEL_DURATION_MS = 35_000L
        var lastPanelAt = -120_000L
    }

    private val main = Handler(Looper.getMainLooper())
    private val panelTimeout = Runnable { closePanel() }
    private val listener: (Screen) -> Unit = ::render
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var status: TextView
    private lateinit var options: LinearLayout
    private lateinit var profiles: LinearLayout
    private lateinit var start: Button
    private lateinit var stop: Button
    private lateinit var yes: Button
    private lateinit var no: Button
    private val prefs by lazy { settings() }
    private var ready = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        createChannel()
        fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val root = column()
        val pad = (18 * resources.displayMetrics.density).toInt()
        root.setPadding(pad, pad, pad, pad)
        setContentView(ScrollView(this).apply { addView(root) })
        fun label(parent: LinearLayout, title: String, size: Float) = TextView(this).apply {
            textSize = size
            text = title
            setTextColor(0xff103e42.toInt())
            setPadding(0, pad / 2, 0, pad / 2)
            parent.addView(this)
        }
        fun button(parent: LinearLayout, title: String, action: () -> Unit) = Button(this).apply {
            text = title
            isAllCaps = false
            setOnClickListener { action() }
            parent.addView(this, -1, -2)
        }
        label(root, "${getString(R.string.app_name)} · ${packageManager.getPackageInfo(packageName, 0).versionName}", 23f)
        status = label(root, "", 17f)
        yes = button(root, "Cambia rete") { respond("yes") }
        no = button(root, "Ignora") { respond("no") }
        stop = button(root, "Stop") { startService(command("stop")) }
        start = button(root, "Avvia monitoraggio") {
            try {
                start.isEnabled = false
                startForegroundService(command("start"))
            } catch (e: Exception) {
                status.text = e.explanation()
                start.isEnabled = true
            }
        }
        button(root, "Copia report anonimo") {
            val report = Display.report.joinToString("\n")
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Roam", report))
            if (android.os.Build.VERSION.SDK_INT < 33)
                Toast.makeText(this, "Report copiato", Toast.LENGTH_SHORT).show()
        }
        options = column()
        root.addView(options)
        val confirm = Switch(this).apply {
            setText(R.string.mode)
            isChecked = prefs.getBoolean("confirm", false)
            setOnCheckedChangeListener { _, value -> prefs.edit().putBoolean("confirm", value).apply() }
        }
        options.addView(confirm)
        if (Build.VERSION.SDK_INT >= 29 && Intent(Settings.Panel.ACTION_WIFI).resolveActivity(packageManager) != null) {
            options.addView(Switch(this).apply {
                setText(R.string.wifi_panel)
                isChecked = prefs.getBoolean("wifiPanel", false)
                setOnCheckedChangeListener { _, value -> prefs.edit().putBoolean("wifiPanel", value).apply() }
            })
        }
        label(options, "Reattività", 16f)
        options.addView(Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Bassa", "Media", "Alta"))
            setSelection(prefs.getInt("level", 1))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>, item: View?, index: Int, id: Long) {
                    prefs.edit().putInt("level", index).apply()
                }
                override fun onNothingSelected(parent: AdapterView<*>) = Unit
            }
        })
        label(options, "Seleziona la rete attiva e almeno un’altra rete con nome diverso. Un cambio può interrompere la connessione. Stop non revoca richieste già inviate.", 15f)
        button(options, "Aggiorna reti e permessi") {
            if (checkSelfPermission(ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(ACCESS_COARSE_LOCATION, ACCESS_FINE_LOCATION), 1)
            else refresh()
        }
        profiles = column()
        options.addView(profiles)
    }

    private fun respond(action: String) {
        Display.screen.token?.let { startService(command(action, it)) }
    }

    private fun render(screen: Screen) {
        status.text = screen.text
        yes.visibility = if (screen.token != null) View.VISIBLE else View.GONE
        no.visibility = yes.visibility
        stop.visibility = if (screen.running) View.VISIBLE else View.GONE
        start.visibility = if (screen.running) View.GONE else View.VISIBLE
        options.visibility = start.visibility
        start.isEnabled = ready
        if (!screen.running || screen.switching || screen.token != null) closePanel()
        else if (screen.needsPanel && hasWindowFocus()) openPanel()
    }

    private fun openPanel() {
        if (Build.VERSION.SDK_INT < 29 || Display.panelOpen || !prefs.getBoolean("wifiPanel", false)) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastPanelAt < 120_000) return
        lastPanelAt = now
        try {
            startActivityForResult(Intent(Settings.Panel.ACTION_WIFI), WIFI_PANEL)
            Display.panelOpen = true
            schedulePanelTimeout()
        } catch (_: ActivityNotFoundException) {
            status.text = getString(R.string.panel_unavailable)
        } catch (_: SecurityException) {
            status.text = getString(R.string.panel_unavailable)
        }
    }

    private fun schedulePanelTimeout() {
        main.removeCallbacks(panelTimeout)
        main.postDelayed(panelTimeout, lastPanelAt + PANEL_DURATION_MS - SystemClock.elapsedRealtime())
    }

    private fun closePanel() {
        if (!Display.panelOpen) return
        Display.panelOpen = false
        main.removeCallbacks(panelTimeout)
        finishActivity(WIFI_PANEL)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == WIFI_PANEL) {
            Display.panelOpen = false
            main.removeCallbacks(panelTimeout)
        }
    }

    override fun onStart() {
        super.onStart()
        Display.listener = listener
        if (Display.panelOpen) schedulePanelTimeout()
        render(Display.screen)
        if (!Display.screen.running) refresh()
    }

    override fun onStop() {
        // Some devices show a full-screen panel. Keep receiving the switch outcome.
        if (!Display.panelOpen && Display.listener === listener) Display.listener = null
        super.onStop()
    }

    override fun onDestroy() {
        main.removeCallbacks(panelTimeout)
        if (Display.listener === listener) {
            // Android transfers the pending activity result to the replacement instance.
            if (!isChangingConfigurations) closePanel()
            Display.listener = null
        }
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 1) refresh()
    }

    private fun refresh() {
        ready = false
        start.isEnabled = false
        profiles.removeAllViews()
        worker.execute {
            try {
                val radio = WifiRadio(applicationContext)
                val options = radio.choices()
                val link = radio.connection()
                runOnUiThread {
                    if (isDestroyed || Display.screen.running) return@runOnUiThread
                    profiles.removeAllViews()
                    val chosen = prefs.getStringSet("selected", emptySet()).orEmpty().toMutableSet()
                    val current = options.values.find { it.id == link.id && it.name == link.name }
                    val connected = current != null && link.complete && link.ap > 0
                    fun readyToStart() {
                        val selected = options.filterKeys { it in chosen }.values
                        ready = connected && selected.size >= 2 && selected.any { it == current } &&
                            selected.map { it.name }.distinct().size == selected.size
                        start.isEnabled = ready
                    }
                    status.text = when {
                        options.isEmpty() -> "Nessun profilo univoco disponibile. Reti ambigue o non supportate escluse."
                        !connected -> "Connettiti a un profilo univoco e aggiorna. Reti ambigue o non supportate escluse."
                        else -> "Attuale  ${current?.name} · ${link.dbm} dBm\n${options.size} profili univoci"
                    }
                    options.entries.sortedBy { it.value.id != link.id }.forEach { (key, p) ->
                        profiles.addView(CheckBox(this).apply {
                            val security = when (p.security) {
                                Security.PSK_SAE -> "WPA2/WPA3"
                                Security.OPEN_OWE -> "Open/OWE"
                                else -> p.security.name
                            }
                            text = getString(R.string.profile, p.name, security)
                            isChecked = key in chosen
                            isSaveEnabled = false
                            setOnCheckedChangeListener { _, checked ->
                                if (checked) chosen.add(key) else chosen.remove(key)
                                prefs.edit().putStringSet("selected", chosen.toSet()).apply()
                                readyToStart()
                            }
                        })
                    }
                    readyToStart()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isDestroyed && !Display.screen.running)
                        Display.update(Screen(false, e.explanation()), e.explanation())
                }
            }
        }
    }
}
