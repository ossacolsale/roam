package it.ossacolsale.roam

import android.app.*
import android.content.*
import android.net.wifi.WifiManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.os.*
import java.util.concurrent.atomic.AtomicLong

internal fun Context.createChannel() {
    getSystemService(NotificationManager::class.java).createNotificationChannel(
        NotificationChannel(CHANNEL, "Monitoraggio Wi-Fi", NotificationManager.IMPORTANCE_DEFAULT)
    )
}

internal fun Context.command(action: String, token: Long = 0) =
    Intent(this, MonitorService::class.java).setAction(action).putExtra("token", token)

internal fun Throwable.explanation() = when (this) {
    is Blocked -> reason
    is SecurityException -> "Accesso negato. Verifica Wi-Fi e autorizzazioni nelle impostazioni."
    is LinkageError -> "Motore non disponibile. Installa la versione arm64 completa."
    else -> "Servizio non disponibile. Verifica permessi e compatibilità, poi riprova."
}

internal data class Screen(
    val running: Boolean, val text: String, val token: Long? = null,
    val needsPanel: Boolean = false, val switching: Boolean = false
)

// Only the panel visibility flag is also read by the service worker.
internal object Display {
    @Volatile var panelOpen = false
    var listener: ((Screen) -> Unit)? = null
    var screen = Screen(false, "Seleziona le reti e avvia il monitoraggio.")
    val report = ArrayDeque<String>()

    fun update(next: Screen, diagnostic: String) {
        screen = next
        if (report.lastOrNull() != diagnostic) {
            if (report.size == 50) report.removeFirst()
            report.addLast(diagnostic)
        }
        listener?.invoke(screen)
    }
}

class MonitorService : Service() {
    private val thread = HandlerThread("roam")
    private lateinit var worker: Handler
    private val main = Handler(Looper.getMainLooper())
    private var monitor: Monitor? = null
    private val wifi by lazy { WifiRadio(this) { stopped } }
    private val sensors by lazy { getSystemService(SensorManager::class.java) }
    private val motionSensor by lazy { sensors.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) }
    private var lastMotion = 0L // Worker only.
    private val motionListener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent) {
            if (stopped) return
            worker.post {
                lastMotion = SystemClock.elapsedRealtime()
                if (monitor?.activation == null) tick()
            }
            watchMotion()
        }
    }

    private fun watchMotion() {
        motionSensor?.let { runCatching { sensors.requestTriggerSensor(motionListener, it) } }
    }
    private var profiles = emptyMap<Int, Profile>()
    private var running = false
    private var failed = false // Worker-only guard against queued broadcasts after failure.
    @Volatile private var stopped = false
    private val timer = Runnable { tick() }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!stopped) worker.post {
                if (monitor?.activation == null) tick()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        thread.start()
        worker = Handler(thread.looper)
        createChannel()
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            when {
                stopped -> stopSelf()
                !running && (intent?.action == "start" || intent == null) -> {
                    startForeground(1, notification("Avvio", null))
                    running = true
                    Display.report.clear()
                    val reason = if (intent == null) "Servizio ripristinato da Android" else "Avvio"
                    Display.update(Screen(true, reason), "$reason · API ${Build.VERSION.SDK_INT} · target 28")
                    val filter = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION).apply {
                        addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
                        addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
                        addAction(WifiManager.RSSI_CHANGED_ACTION)
                        addAction(Intent.ACTION_SCREEN_ON)
                    }
                    if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
                    else registerReceiver(receiver, filter)
                    watchMotion()
                    worker.post {
                        lastMotion = SystemClock.elapsedRealtime()
                        tick()
                    }
                }
                !running -> stopSelf()
                intent?.action == "stop" -> finish("Arresto manuale. Verifica la rete.")
                intent?.action == "yes" || intent?.action == "no" ->
                    worker.post { tick(intent.getLongExtra("token", 0), intent.action == "yes") }
            }
        } catch (e: Exception) { finish(e.explanation()) }
        return if (running && !stopped) START_STICKY else START_NOT_STICKY
    }

    private fun startMonitor(): Monitor {
        profiles = wifi.begin()
        val prefs = settings()
        val sequence = AtomicLong(SystemClock.elapsedRealtimeNanos())
        return Monitor(wifi, profiles, prefs.getBoolean("confirm", false), prefs.getInt("level", 1)) {
            sequence.incrementAndGet()
        }
    }

    private fun tick(token: Long? = null, accept: Boolean = false) {
        if (stopped || failed) return
        worker.removeCallbacks(timer)
        try {
            val moving = SystemClock.elapsedRealtime() - lastMotion < 60_000
            val engine = monitor ?: if (wifi.enabled()) {
                try {
                    startMonitor().also { monitor = it }
                } catch (e: Blocked) {
                    if (wifi.enabled()) throw e
                    null
                }
            } else null
            val status = engine?.tick(token, accept, Display.panelOpen, moving) ?: run {
                wifi.permissions(requireWifi = false)
                Status("Wi-Fi spento, monitoraggio in attesa", Link(-1, null, 0, -127, false, false),
                    null, null, "Scansioni sospese", idle = true)
            }
            val delay = when {
                engine?.activation != null -> 1000L
                status.idle && !moving -> 30_000L
                else -> 5000L
            }
            val link = status.link
            val signal = if (link.dbm in -126..-1) "${link.dbm} dBm" else "—"
            val ip = if (link.ipv4) "IPv4 presente" else "IPv4 non rilevato"
            val power = getSystemService(PowerManager::class.java)
            val mode = if (power.isPowerSaveMode) " · risparmio energetico" else ""
            val candidate = status.candidate?.let { "${profiles[it.id]?.name} · ${it.dbm} dBm" } ?: "—"
            val text = "${status.message}\nAttuale  ${link.name ?: "—"} · $signal\nCandidata  $candidate\n${status.scanInfo}\n$ip · Internet non verificato$mode"
            val exempt = power.isIgnoringBatteryOptimizations(packageName)
            val diagnostic = "${status.message} · $signal → ${status.candidate?.dbm ?: "—"} · ${status.scanInfo} · $ip · schermo=${power.isInteractive}$mode · intervallo=${delay / 1000}s · esente batteria=$exempt"
            val next = Screen(true, text, status.prompt?.token, status.needsPanel, engine?.activation != null)
            main.post {
                if (!stopped) {
                    Display.update(next, diagnostic)
                    try {
                        getSystemService(NotificationManager::class.java).notify(1, notification(status.message, status.prompt))
                    } catch (e: Exception) { finish(e.explanation()) }
                }
            }
            worker.postDelayed(timer, delay)
        } catch (e: Exception) {
            failed = true
            main.post { finish(e.explanation()) }
        } catch (e: LinkageError) {
            failed = true
            main.post { finish(e.explanation()) }
        }
    }

    private fun notification(message: String, prompt: Prompt?): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.icon).setContentTitle("Roam").setContentText(message)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .setVisibility(Notification.VISIBILITY_SECRET)
        fun action(label: String, key: String, token: Long = 0) {
            val intent = command(key, token).setData(android.net.Uri.parse("roam://action/$token"))
            val pi = PendingIntent.getService(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(Notification.Action.Builder(null, label, pi).build())
        }
        if (prompt != null) {
            action("Cambia", "yes", prompt.token)
            action("Ignora", "no", prompt.token)
        }
        action("Stop", "stop")
        return builder.build()
    }

    private fun finish(reason: String) {
        if (stopped) return
        stopped = true
        Display.update(Screen(false, reason), reason)
        stopSelf()
    }

    override fun onDestroy() {
        if (running) {
            if (!stopped) Display.update(Screen(false, "Servizio arrestato"), "Stop")
            stopped = true
            runCatching { unregisterReceiver(receiver) }
            motionSensor?.let { runCatching { sensors.cancelTriggerSensor(motionListener, it) } }
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        worker.removeCallbacksAndMessages(null)
        worker.post {
            runCatching { monitor?.close(SystemClock.elapsedRealtime()) }
            thread.quitSafely()
        }
        super.onDestroy()
    }
}
