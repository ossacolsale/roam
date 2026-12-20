package it.ossacolsale.roam

internal enum class State(val message: String) {
    STABLE("Connessione stabile"),
    DEGRADING("Segnale in calo, attendo altri campioni"),
    SEEKING("Cerco un’alternativa stabile e migliore"),
    READY("Alternativa pronta, verifico il degrado"),
    COOLDOWN("Pausa dopo il cambio"),
    ASK("Alternativa migliore. Cambiare rete?"),
    SWITCH("Cambio in corso, attendo l’associazione")
}

internal data class Decision(val state: State, val id: Int, val ap: Long)

// Called exclusively on the service worker. Keep layouts in sync with native/src/lib.rs.
internal object Policy {
    init { System.loadLibrary("roam_android") }

    private external fun exchange(data: LongArray): LongArray?
    private fun send(vararg data: Long): Decision {
        val result = checkNotNull(exchange(data))
        return Decision(State.entries[result[0].toInt()], result[1].toInt(), result[2])
    }

    fun open(confirm: Boolean, level: Int, ids: Set<Int>) {
        send(1, if (confirm) 1 else 0, level.toLong(), *ids.map(Int::toLong).toLongArray())
    }

    fun evaluate(now: Long, link: Link?, scans: List<Sample>): Decision {
        val rows = LongArray(4 * scans.size)
        scans.forEachIndexed { index, sample ->
            val start = index * 4
            rows[start] = sample.id.toLong()
            rows[start + 1] = sample.ap
            rows[start + 2] = sample.dbm.toLong()
            rows[start + 3] = sample.micros / 1_000_000
        }
        return send(2, now / 1000, link?.id?.toLong() ?: -1, link?.ap ?: 0, link?.dbm?.toLong() ?: -127, *rows)
    }

    fun confirm(now: Long, yes: Boolean) = send(3, now / 1000, if (yes) 1 else 0)
    fun success(now: Long) = send(4, now / 1000)
    fun failure(now: Long, target: Decision) = send(5, now / 1000, target.id.toLong(), target.ap)
    fun close() = send(0)
}
