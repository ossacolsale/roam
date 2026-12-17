package it.ossacolsale.roam

internal data class Profile(val id: Int, val name: String, val security: Security, val pin: Long? = null)
internal enum class Security { PSK, SAE, ENTERPRISE, OPEN, OWE, UNSUPPORTED }
internal data class Link(val id: Int, val name: String?, val ap: Long, val dbm: Int, val complete: Boolean, val ipv4: Boolean)
internal data class Sample(val id: Int, val ap: Long, val dbm: Int, val micros: Long)
internal data class Frame(val now: Long, val link: Link, val scans: List<Sample>)

internal fun uniqueProfiles(all: List<Profile>): List<Profile> {
    val distinct = all.distinct()
    val byId = distinct.groupingBy { it.id }.eachCount()
    val byName = distinct.groupingBy { it.name to it.security }.eachCount()
    return distinct.filter {
        it.id >= 0 && it.name.isNotEmpty() && it.security != Security.UNSUPPORTED &&
            byId[it.id] == 1 && byName[it.name to it.security] == 1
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
internal data class Status(val message: String, val link: Link, val candidate: Sample?, val prompt: Prompt?)

// Every entry, including decisions from notification actions, runs on one worker.
internal class Monitor(
    private val radio: Radio,
    private val profiles: Map<Int, Profile>,
    confirm: Boolean,
    level: Int,
    private val nextToken: () -> Long
) {
    private var source: Int? = null
    private var previous = 0L
    private var missingSince: Long? = null
    private var lastScan = -30_000L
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

    fun tick(token: Long? = null, accept: Boolean = false): Status {
        val frame = radio.frame()
        val now = frame.now
        val link = frame.link
        val active = activation
        if (active != null) {
            if (!active.observe(now, link)) return Status(State.SWITCH.message, link, null, null)
            checkSourceAfterSwitch(link)
            Policy.success(now)
            source = link.id
            activation = null
            previous = now
            return Status("Associazione confermata · ${(now - active.start) / 1000} s", link, null, null)
        }

        checkSource(frame)
        if (previous != 0L && now - previous > 60_000)
            throw Blocked("Monitoraggio sospeso dal sistema. Controlla il risparmio energetico e riavvia.")
        previous = now
        if (link.dbm !in -126..-1) {
            if (missingSince == null) missingSince = now
            if (now - checkNotNull(missingSince) > 30_000)
                throw Blocked("Segnale assente. Controlla Wi-Fi e permessi, poi riavvia.")
            pending = null
            return Status("Segnale non disponibile, nessun cambio", link, null, null)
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
                return Status("Proposta scaduta o rifiutata", link, null, null)
            } else if (token == old.token && accept) {
                return activate(frame, decision)
            } else pending = old
        }
        if (decision.state == State.SWITCH) return activate(frame, decision)
        if ((decision.state == State.SEEKING || decision.state == State.DEGRADING) &&
            now - lastScan >= 30_000 && scans.none { now - it.micros / 1000 < 10_000 }) {
            lastScan = now
            if (!radio.scan()) return Status("Scansione limitata, attendo dati passivi", link, candidate, pending)
        }
        return Status(decision.state.message, link, candidate, pending)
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
            return Status("Condizioni cambiate, nessun cambio", link, null, null)
        if (target.state == State.ASK)
            check(Policy.confirm(fresh.now, true) == target.copy(state = State.SWITCH))
        activation = Activation(target, link.id, fresh.now)
        if (!radio.enable(target.id)) throw Blocked("Richiesta rifiutata da Android. Verifica la rete.")
        return Status(State.SWITCH.message, link, sample, null)
    }
}
