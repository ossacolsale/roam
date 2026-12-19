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
    val disabledProfiles: Int = 0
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
    val scanInfo: String, val needsPanel: Boolean = false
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
    private var missingSince: Long? = null
    private var disconnectedSince: Long? = null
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

    private fun checkSource(frame: Frame) {
        val link = frame.link
        if (!link.complete || link.ap <= 0 || link.name == null || profiles[link.id]?.name != link.name)
            throw Blocked("Connettiti a una rete selezionata e verifica la posizione precisa.")
        if (source != null && link.id != source)
            throw Blocked("Rete cambiata fuori da Roam. Riavvia per continuare.")
        source = link.id
    }

    private fun samples(frame: Frame) = frame.scans.filter {
        it.id in profiles && profiles[it.id]?.name != frame.link.name && it.ap > 0 &&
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

    fun tick(token: Long? = null, accept: Boolean = false, panelOpen: Boolean = false): Status {
        val frame = radio.frame()
        val now = frame.now
        val link = frame.link
        val active = activation
        if (active != null) {
            if (!active.observe(now, link)) return status(State.SWITCH.message, frame)
            checkSourceAfterSwitch(link)
            Policy.success(now)
            source = link.id
            activation = null
            previous = now
            return status("Associazione confermata · ${(now - active.start) / 1000} s", frame)
        }

        if (previous != 0L && now - previous > 60_000)
            throw Blocked("Monitoraggio sospeso dal sistema. Controlla il risparmio energetico e riavvia.")
        previous = now
        if (!link.complete && source != null) {
            val since = disconnectedSince ?: now.also { disconnectedSince = it }
            pending = null
            if (now - since >= 25_000) throw Blocked("Wi-Fi disconnesso. Connettiti a una rete selezionata e riavvia.")
            return status("Connessione interrotta, attendo Android", frame)
        }
        if (disconnectedSince != null) {
            if (now - checkNotNull(disconnectedSince) >= 25_000)
                throw Blocked("Wi-Fi disconnesso. Connettiti a una rete selezionata e riavvia.")
            source = null
            checkSource(frame)
            Policy.open(confirm, level, profiles.keys)
            Policy.success(now)
            disconnectedSince = null
            missingSince = null
            return status("Connessione ristabilita, monitoraggio ripreso", frame)
        }
        checkSource(frame)
        if (link.dbm !in -126..-1) {
            if (missingSince == null) missingSince = now
            if (now - checkNotNull(missingSince) > 30_000)
                throw Blocked("Segnale assente. Controlla Wi-Fi e permessi, poi riavvia.")
            pending = null
            return status("Segnale non disponibile, nessun cambio", frame)
        }
        missingSince = null
        val scans = samples(frame)
        val decision = Policy.evaluate(now, link, scans)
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
        val weak = link.dbm <= -72
        var message = decision.state.message
        // A short app scan can replace the system panel's results before the next observation.
        if (!panelOpen && (searching || validating) && canRequestScan(now, scans, weak)) {
            scanRequests.addLast(now)
            if (!radio.scan()) message += "\nScansione limitata, attendo dati passivi"
        }
        return status(message, frame, candidate, pending).copy(needsPanel = searching && weak)
    }

    private fun checkSourceAfterSwitch(link: Link) {
        if (link.name == null || profiles[link.id]?.name != link.name)
            throw Blocked("Profilo inatteso o oscurato. Verifica la connessione.")
    }

    private fun activate(first: Frame, target: Decision): Status {
        val fresh = radio.frame()
        checkSource(fresh)
        val link = fresh.link
        val scans = samples(fresh)
        val sample = scans.find { it.id == target.id && it.ap == target.ap }
        if (link.ap != first.link.ap || link.dbm !in -126..-1 || sample == null ||
            fresh.now - first.now > 2000 || Policy.evaluate(fresh.now, link, scans) != target)
            return status("Condizioni cambiate, nessun cambio", fresh)
        if (target.state == State.ASK)
            check(Policy.confirm(fresh.now, true) == target.copy(state = State.SWITCH))
        activation = Activation(target, link.id, fresh.now)
        if (!radio.enable(target.id)) throw Blocked("Richiesta rifiutata da Android. Verifica la rete.")
        return status(State.SWITCH.message, fresh, sample)
    }
}
