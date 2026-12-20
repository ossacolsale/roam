@file:Suppress("DEPRECATION") // Public legacy Wi-Fi compatibility path for target 28 only.
package it.ossacolsale.roam

import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.SupplicantState
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiConfiguration.KeyMgmt
import android.net.wifi.WifiManager
import android.net.wifi.WifiInfo
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

internal const val CHANNEL = "monitor"
internal fun Context.settings() = getSharedPreferences("roam", Context.MODE_PRIVATE)

private fun identityMac(): Mac {
    val alias = "profile-v1"
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val key = store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance(
        KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore"
    ).apply {
        init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN).build())
    }.generateKey()
    return Mac.getInstance("HmacSHA256").apply { init(key) }
}

private fun String?.name(): String? {
    if (this == null || !startsWith('"') || !endsWith('"') || length <= 2) return null
    return substring(1, length - 1).takeUnless { it == "<unknown ssid>" || it.any(Char::isISOControl) }
}

private fun String?.ap(): Long {
    if (this == null || !matches(Regex("([a-fA-F0-9]{2}:){5}[a-fA-F0-9]{2}"))) return 0
    return replace(":", "").toLong(16).takeUnless { it == 0x020000000000L || it == 0xffffffffffffL } ?: 0
}

private fun WifiConfiguration.security(): Security = when {
    allowedKeyManagement[KeyMgmt.WPA_PSK] && allowedKeyManagement[KeyMgmt.SAE] -> Security.PSK_SAE
    allowedKeyManagement[KeyMgmt.NONE] && allowedKeyManagement[KeyMgmt.OWE] -> Security.OPEN_OWE
    allowedKeyManagement[KeyMgmt.WPA_PSK] -> Security.PSK
    allowedKeyManagement[KeyMgmt.SAE] -> Security.SAE
    allowedKeyManagement[KeyMgmt.WPA_EAP] || allowedKeyManagement[KeyMgmt.IEEE8021X] -> Security.ENTERPRISE
    allowedKeyManagement[KeyMgmt.OWE] -> Security.OWE
    allowedKeyManagement[KeyMgmt.NONE] -> Security.OPEN
    else -> Security.UNSUPPORTED
}

internal fun Security.compatible(flags: String): Boolean {
    if (flags.isEmpty() || "WEP" in flags || "WAPI" in flags) return false
    return when (this) {
        Security.PSK -> "PSK" in flags
        Security.SAE -> "SAE" in flags
        Security.ENTERPRISE -> "EAP" in flags
        Security.OWE -> "OWE" in flags
        Security.OPEN -> flags == "[ESS]"
        Security.PSK_SAE -> Security.PSK.compatible(flags) || Security.SAE.compatible(flags)
        Security.OPEN_OWE -> Security.OPEN.compatible(flags) || Security.OWE.compatible(flags)
        Security.UNSUPPORTED -> false
    }
}

internal fun Profile.matches(ssid: String?, ap: Long, flags: String, disabled: Set<Int>) =
    id !in disabled && name == ssid && (pin == null || pin == ap) && security.compatible(flags)

internal class WifiRadio(private val context: Context, private val stopped: () -> Boolean = { false }) : Radio {
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    private var selected = emptyMap<Int, Profile>()
    // Android may temporarily disable other profiles during association.
    // Exclude them from ranking without changing their saved identity.
    private var disabled = emptySet<Int>()

    fun permissions(requireWifi: Boolean = true) {
        if (context.checkSelfPermission(ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
            throw Blocked("Consenti la posizione precisa nelle impostazioni dell’app e aggiorna.")
        val location = if (Build.VERSION.SDK_INT >= 28)
            context.getSystemService(LocationManager::class.java).isLocationEnabled
        else Settings.Secure.getInt(context.contentResolver, "location_mode", 0) != 0
        if (requireWifi && !wifi.isWifiEnabled) throw Blocked("Attiva il Wi-Fi, poi aggiorna.")
        if (!location) throw Blocked("Attiva la localizzazione del dispositivo, poi aggiorna.")
        val notifications = context.getSystemService(NotificationManager::class.java)
        if (!notifications.areNotificationsEnabled() ||
            notifications.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE)
            throw Blocked("Abilita le notifiche di Roam nelle impostazioni, poi aggiorna.")
    }

    private fun saved(): List<Profile> {
        permissions(requireWifi = false)
        val saved = try {
            wifi.configuredNetworks.orEmpty()
        } catch (_: SecurityException) {
            throw Blocked("Profili non accessibili. Verifica la posizione precisa e i permessi Wi-Fi.")
        }
        disabled = saved.filter { it.status == WifiConfiguration.Status.DISABLED }
            .mapTo(mutableSetOf()) { it.networkId }
        val all = saved.map { cfg ->
            val pin = cfg.BSSID?.takeUnless { it.isEmpty() || it == "any" }?.ap()
            Profile(cfg.networkId, cfg.SSID.name().orEmpty(), cfg.security(), pin)
        }
        if (all.isEmpty()) throw Blocked("Elenco vuoto. Controlla reti salvate e permessi del dispositivo.")
        return uniqueProfiles(all).filter { it.pin != 0L }
    }

    // Only opaque keys are written to preferences. Never match a recycled ID on its own.
    fun choices(): Map<String, Profile> {
        permissions()
        val mac = identityMac()
        val options = saved().associateBy {
            val data = "${it.security}\u0000${it.name}".toByteArray()
            Base64.encodeToString(mac.doFinal(data), Base64.NO_WRAP)
        }
        val prefs = context.settings()
        val keys = prefs.getStringSet("selected", emptySet()).orEmpty()
        if (!options.keys.containsAll(keys)) {
            check(prefs.edit().putStringSet("selected", keys.intersect(options.keys)).commit())
            throw Blocked("Profilo assente o ambiguo. Aggiorna e seleziona di nuovo le reti univoche.")
        }
        return options
    }

    fun begin(): Map<Int, Profile> {
        val options = choices()
        val keys = context.settings().getStringSet("selected", emptySet()).orEmpty()
        selected = options.filterKeys { it in keys }.values.associateBy { it.id }
        if (selected.size < 2 || selected.values.map { it.name }.distinct().size != selected.size)
            throw Blocked("Seleziona almeno due reti con nomi diversi.")
        return selected
    }

    fun connection(): Link {
        val info = wifi.connectionInfo ?: throw Blocked("Connessione oscurata. Verifica Wi-Fi e posizione precisa.")
        return link(info)
    }

    private fun link(info: WifiInfo) = Link(info.networkId, info.ssid.name(), info.bssid.ap(), info.rssi,
        info.supplicantState == SupplicantState.COMPLETED, info.ipAddress != 0)

    fun enabled() = wifi.isWifiEnabled

    private fun wifiOff() = Frame(SystemClock.elapsedRealtime(), Link(-1, null, 0, -127, false, false),
        emptyList(), wifiEnabled = false)

    override fun frame(): Frame {
        permissions(requireWifi = false)
        if (!enabled()) return wifiOff()
        val profiles = try {
            saved().associateBy { it.id }
        } catch (e: Blocked) {
            if (!enabled()) return wifiOff()
            throw e
        }
        if (!enabled()) return wifiOff()
        if (selected.any { (id, p) -> profiles[id] != p }) {
            // Do not restore an ambiguous selection if duplicates later disappear.
            check(context.settings().edit().remove("selected").commit())
            throw Blocked("Profili cambiati. Aggiorna e seleziona di nuovo le reti.")
        }
        val results = try {
            wifi.scanResults.orEmpty()
        } catch (_: SecurityException) {
            throw Blocked("Scansioni non accessibili. Controlla la posizione precisa e la localizzazione.")
        }
        val scans = results.mapNotNull { scan ->
            val ap = scan.BSSID.ap()
            val profile = selected.values.singleOrNull {
                it.matches(scan.SSID, ap, scan.capabilities.orEmpty(), disabled)
            } ?: return@mapNotNull null
            Sample(profile.id, ap, scan.level, scan.timestamp)
        }
        val info = wifi.connectionInfo ?: throw Blocked("Connessione oscurata. Verifica Wi-Fi e posizione precisa.")
        val link = link(info)
        val associating = info.supplicantState in setOf(SupplicantState.ASSOCIATING,
            SupplicantState.ASSOCIATED, SupplicantState.AUTHENTICATING,
            SupplicantState.FOUR_WAY_HANDSHAKE, SupplicantState.GROUP_HANDSHAKE)
        val now = SystemClock.elapsedRealtime()
        val latest = results.map { it.timestamp }.filter { it in 1..now * 1000 }.maxOrNull()
        return Frame(now, link, scans, latest, selected.keys.count { it in disabled }, enabled(), associating)
    }

    override fun scan() = try {
        !stopped() && enabled() && wifi.startScan()
    } catch (e: SecurityException) {
        throw e
    } catch (_: RuntimeException) {
        false // The platform may temporarily refuse an active scan.
    }
    override fun enable(id: Int) = !stopped() && enabled() && id in selected && id !in disabled && wifi.enableNetwork(id, true)
}
