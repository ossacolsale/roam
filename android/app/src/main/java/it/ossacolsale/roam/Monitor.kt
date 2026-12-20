package it.ossacolsale.roam

internal data class Profile(val id: Int, val name: String, val security: Security, val pin: Long? = null)
internal enum class Security {
    PSK, SAE, ENTERPRISE, OPEN, OWE, PSK_SAE, OPEN_OWE, UNSUPPORTED;

    val variants: Set<Security>
        get() = when (this) {
            PSK_SAE -> setOf(PSK, SAE)
            OPEN_OWE -> setOf(OPEN, OWE)
            else -> setOf(this)
        }
}
internal data class Link(val id: Int, val name: String?, val ap: Long, val dbm: Int, val complete: Boolean, val ipv4: Boolean)
internal data class Sample(val id: Int, val ap: Long, val dbm: Int, val micros: Long)
internal data class Frame(
    val now: Long,
    val link: Link,
    val scans: List<Sample>,
    val latestScanMicros: Long? = scans.maxOfOrNull { it.micros },
    val disabledProfiles: Int = 0,
    val wifiEnabled: Boolean = true,
    val associating: Boolean = false
)

internal fun uniqueProfiles(all: List<Profile>): List<Profile> {
    val merged = all.groupBy { it.id }.values.mapNotNull { rows ->
        val first = rows.first()
        if (first.id < 0 || first.name.isEmpty() || rows.any {
                it.name != first.name || it.pin != first.pin || it.security == Security.UNSUPPORTED
            }) return@mapNotNull null

        // Android can expose one saved network as separate transition-security rows.
        val variants = rows.flatMap { it.security.variants }.toSet()
        val security = Security.entries.singleOrNull { it.variants == variants } ?: return@mapNotNull null
        first.copy(security = security)
    }
    val byName = all.groupBy { it.name }
    return merged.filter { profile ->
        byName.getValue(profile.name).none { other ->
            other.id != profile.id && other.name == profile.name &&
                other.security.variants.any { it in profile.security.variants }
        }
    }
}

internal interface Radio {
    fun frame(): Frame
    fun scan(): Boolean
    fun enable(id: Int): Boolean
}

internal class Blocked(val reason: String) : Exception()

internal class Activation(val target: Decision, private val from: Int, val start: Long) {
    private var last = start
    private var stable = 0

    fun observe(now: Long, link: Link): Boolean {
        if (now - start > 25_000) throw Blocked("Tempo scaduto. Verifica la rete.")
        if (link.complete && link.id != from && link.id != target.id)
            throw Blocked("Rete inattesa. Verifica la connessione.")
        if (now - last > 2000) stable = 0
        if (now - last < 900) {
            if (!link.complete || link.id != target.id) stable = 0
            return false
        }
        last = now
        stable = if (link.complete && link.id == target.id) stable + 1 else 0
        if (stable == 3) return true
        if (now - start >= 25_000) throw Blocked("Tempo scaduto. Verifica la rete.")
        return false
    }
}

internal data class Prompt(val token: Long, val target: Decision, val since: Long)
internal data class Status(
    val message: String, val link: Link, val candidate: Sample?, val prompt: Prompt?,
    val scanInfo: String, val needsPanel: Boolean = false, val idle: Boolean = false
)

// Every entry, including decisions from notification actions, runs on one worker.
internal class Monitor(
    private val radio: Radio,
    private val profiles: Map<Int, Profile>,
    private val confirm: Boolean,
    private val level: Int,
    private val nextToken: () -> Long
) {
    private var source: Int? = null
    private var previous = 0L
    private var paused = true
    private var disconnectedSince: Long? = null
    private var stableSince: Long? = null
    private var retryAfter = 0L
    private val scanRequests = ArrayDeque<Long>()
    var activation: Activation? = null
        private set
    private var pending: Prompt? = null

    init { Policy.open(confirm, level, profiles.keys) }

    fun close(now: Long) {
        try {
            activation?.let { Policy.failure(now, it.target) }
        } finally {
            Policy.close()
        }
    }

    private fun selectedLink(link: Link) = link.complete && link.ap > 0 &&
        link.name != null && profiles[link.id]?.name == link.name

    private fun resetPolicy() {
        pending = null
        stableSince = null
        Policy.open(confirm, level, profiles.keys)
    }

    private fun pause(frame: Frame, message: String): Status {
        if (!paused) resetPolicy()
        paused = true
        source = null
        disconnectedSince = null
        return status(message, frame).copy(idle = true)
    }

    private fun samples(frame: Frame) = frame.scans.filter {
        it.id in profiles && (!frame.link.complete || profiles[it.id]?.name != frame.link.name) && it.ap > 0 &&
            it.dbm in -126..-1 && it.micros > 0 &&
            frame.now * 1000 - it.micros in 0..30_000_000
    }.groupBy { it.ap }.values.mapNotNull { group ->
        if (group.any { it.id != group.first().id }) null else group.maxBy { it.micros }
    }

    private fun status(message: String, frame: Frame, candidate: Sample? = null, prompt: Prompt? = null): Status {
        val age = frame.latestScanMicros?.let { frame.now * 1000 - it }
        val scan = if (age == null || age !in 0..30_000_000) "Scansioni recenti assenti"
        else "Scansione recente · alternative rilevate ${samples(frame).distinctBy { it.id }.size}"
        val disabled = if (frame.disabledProfiles > 0) " · profili disabilitati da Android ${frame.disabledProfiles}" else ""
        return Status(message, frame.link, candidate, prompt, scan + disabled)
    }

    private fun canRequestScan(now: Long, scans: List<Sample>, weak: Boolean): Boolean {
        while (scanRequests.isNotEmpty() && now - scanRequests.first() >= 120_000)
            scanRequests.removeFirst()
        // A fluctuating but strong link can enter SEEKING well before the walk reaches
        // the next AP. Reserve two requests to establish stability once the link is weak.
        val limit = if (weak) 4 else 2
        val interval = if (level == 2) 10_000 else 15_000
        val recent = if (level == 2) 8_000 else 10_000
        return scanRequests.size < limit && (scanRequests.isEmpty() || now - scanRequests.last() >= interval) &&
            scans.none { now - it.micros / 1000 < recent }
    }

    fun tick(token: Long? = null, accept: Boolean = false, panelOpen: Boolean = false,
             moving: Boolean = true): Status {
        val frame = radio.frame()
        val now = frame.now
        val link = frame.link
        val resumed = previous != 0L && now - previous > 60_000
        previous = now
        val active = activation
        if (active != null) {
            try {
                if (!frame.wifiEnabled) throw Blocked("Wi-Fi spento")
                if (!active.observe(now, link)) return status(State.SWITCH.message, frame)
                if (!selectedLink(link)) throw Blocked("Profilo inatteso o oscurato")
                Policy.success(now)
                source = link.id
                disconnectedSince = null
                paused = false
                activation = null
                return status("Associazione confermata · ${(now - active.start) / 1000} s", frame)
            } catch (e: Blocked) {
                activation = null
                Policy.failure(now, active.target)
                retryAfter = now + 60_000
                return status("${e.reason} · monitoraggio in attesa", frame)
            }
        }
        if (resumed) resetPolicy()
        if (!frame.wifiEnabled) return pause(frame, "Wi-Fi spento, monitoraggio in attesa")
        if (link.complete && !selectedLink(link))
            return pause(frame, "Rete non selezionata o non accessibile, monitoraggio in attesa")
        if (link.complete) {
            if (source != link.id) {
                resetPolicy()
                if (disconnectedSince != null || source != null) Policy.success(now)
                source = link.id
                disconnectedSince = null
            }
            paused = false
            if (link.dbm !in -126..-1) {
                resetPolicy()
                return status("Segnale non disponibile, nessun cambio", frame)
            }
        } else {
            if (source != null || paused || disconnectedSince == null) {
                resetPolicy()
                disconnectedSince = now
            }
            source = null
            paused = false
            if (frame.associating) {
                resetPolicy()
                return status("Associazione in corso, attendo Android", frame)
            }
        }
        if (now < retryAfter) return status("Pausa dopo un tentativo fallito", frame)
        val scans = samples(frame)
        val decision = Policy.evaluate(now, link.takeIf { it.complete }, scans)
        val candidate = scans.find { it.id == decision.id && it.ap == decision.ap }
        val old = pending
        pending = null
        if (decision.state == State.ASK) {
            if (old?.target != decision) {
                pending = Prompt(nextToken(), decision, now)
            } else if (now - old.since >= 30_000 || (token == old.token && !accept)) {
                Policy.confirm(now, false)
                return status("Proposta scaduta o rifiutata", frame)
            } else if (token == old.token && accept) {
                return activate(frame, decision)
            } else pending = old
        }
        if (decision.state == State.SWITCH) return activate(frame, decision)
        val searching = decision.state == State.SEEKING || decision.state == State.DEGRADING
        val validating = decision.state == State.READY || decision.state == State.ASK
        val weak = !link.complete || link.dbm <= -72
        val offlineIdle = !link.complete && scans.isEmpty() && now - checkNotNull(disconnectedSince) >= 30_000
        val stable = link.complete && decision.state == State.STABLE && link.dbm >= -65
        if (stable) stableSince = stableSince ?: now else stableSince = null
        val idle = offlineIdle || stableSince?.let { now - it >= 30_000 } == true
        var message = when {
            !link.complete && scans.isEmpty() -> "Nessuna rete selezionata rilevata, monitoraggio in attesa"
            !link.complete && searching -> "Connessione assente, cerco reti selezionate"
            else -> decision.state.message
        }
        if (resumed) message = "Monitoraggio ripreso · $message"
        // A short app scan can replace the system panel's results before the next observation.
        if (!panelOpen && (searching || validating) && canRequestScan(now, scans, weak) &&
            (!offlineIdle || moving || scanRequests.isEmpty() || now - scanRequests.last() >= 120_000)) {
            scanRequests.addLast(now)
            if (!radio.scan()) message += "\nScansione limitata, attendo dati passivi"
        }
        return status(message, frame, candidate, pending).copy(needsPanel = searching && weak && (link.complete || !offlineIdle), idle = idle)
    }

    private fun activate(first: Frame, target: Decision): Status {
        val fresh = radio.frame()
        val link = fresh.link
        val scans = samples(fresh)
        val sample = scans.find { it.id == target.id && it.ap == target.ap }
        val sameSource = if (first.link.complete) selectedLink(link) && link.id == first.link.id &&
            link.ap == first.link.ap && link.dbm in -126..-1
        else !link.complete && !fresh.associating
        if (!fresh.wifiEnabled || !sameSource || sample == null || fresh.now - first.now > 2000 ||
            Policy.evaluate(fresh.now, link.takeIf { it.complete }, scans) != target)
            return status("Condizioni cambiate, nessun cambio", fresh)
        if (target.state == State.ASK)
            check(Policy.confirm(fresh.now, true) == target.copy(state = State.SWITCH))
        if (!radio.enable(target.id)) {
            Policy.failure(fresh.now, target)
            retryAfter = fresh.now + 60_000
            return status("Richiesta rifiutata da Android, monitoraggio in attesa", fresh)
        }
        activation = Activation(target, link.id, fresh.now)
        return status(State.SWITCH.message, fresh, sample)
    }
}
