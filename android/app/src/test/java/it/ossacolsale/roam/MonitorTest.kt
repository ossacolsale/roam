package it.ossacolsale.roam

import org.junit.Assert.*
import org.junit.Test

class MonitorTest {
    private val one = Profile(1, "one", Security.PSK)
    private val two = Profile(2, "two", Security.PSK)
    private val selected = mapOf(1 to one, 2 to two)
    private fun connected(id: Int) = Link(id, selected[id]?.name, id * 10L, -82, true, true)

    private inner class Fake : Radio {
        var time = 100_000L
        var link = connected(1)
        var sample = Sample(2, 20, -66, time * 1000)
        var result = true
        var calls = 0
        var reads = 0
        var beforeRead: (Int) -> Unit = {}
        override fun frame(): Frame {
            beforeRead(++reads)
            return Frame(time, link, listOf(sample, sample, Sample(3, 30, -30, time * 1000),
                Sample(1, 11, -25, time * 1000)))
        }
        override fun scan() = true
        override fun enable(id: Int): Boolean {
            assertEquals(2, id)
            calls++
            return result
        }
        fun advance(seconds: Int) {
            time += seconds * 1000
            sample = sample.copy(micros = time * 1000)
        }
    }

    private fun withEngine(confirm: Boolean = false, test: (Fake, Monitor) -> Unit) {
        val wifi = Fake()
        val monitor = Monitor(wifi, selected, confirm, 1) { 123 }
        try { test(wifi, monitor) } finally { monitor.close(wifi.time) }
    }

    @Test fun profileAmbiguityAndSecurity() {
        assertEquals(listOf(one, two), uniqueProfiles(listOf(one, one, two)))
        assertTrue(uniqueProfiles(listOf(one, one.copy(id = 3))).isEmpty())
        assertTrue(uniqueProfiles(listOf(one, two.copy(id = 1))).isEmpty())
        assertTrue(Security.PSK.compatible("[WPA2-PSK-CCMP][ESS]"))
        assertFalse(Security.OPEN.compatible("[WPA2-PSK-CCMP][ESS]"))
        assertFalse(Security.SAE.compatible("[WPA2-PSK-CCMP][ESS]"))
    }

    @Test fun excludeDisabledPinnedAndIncompatibleRows() {
        val pinned = two.copy(pin = 20)
        val flags = "[WPA2-PSK-CCMP][ESS]"
        assertTrue(pinned.matches("two", 20, flags, emptySet()))
        assertFalse(pinned.matches("two", 20, flags, setOf(2)))
        assertFalse(pinned.matches("two", 21, flags, emptySet()))
        assertFalse(pinned.matches("two", 20, "[ESS]", emptySet()))
        assertFalse(pinned.matches("other", 20, flags, emptySet()))
    }

    @Test fun cachedStaleMissingAndFluctuatingData() = withEngine { wifi, monitor ->
        repeat(10) { monitor.tick(); wifi.time += 5000 }
        wifi.link = wifi.link.copy(dbm = -127)
        repeat(4) { wifi.advance(10); monitor.tick() }
        wifi.link = connected(1)
        repeat(10) {
            wifi.advance(5)
            wifi.sample = wifi.sample.copy(dbm = if (it % 2 == 0) -90 else -45)
            monitor.tick()
        }
        assertEquals(0, wifi.calls)
    }

    @Test fun revalidateAndRejectExpiredConfirmation() = withEngine(true) { wifi, monitor ->
        monitor.tick()
        wifi.advance(20)
        val token = monitor.tick().prompt!!.token
        wifi.advance(30)
        assertNull(monitor.tick(token, true).prompt)
        wifi.advance(15)
        assertNull(monitor.tick().prompt)
        assertEquals(0, wifi.calls)
    }

    @Test fun acceptOnlyCurrentPromptAndPreventConcurrentSwitch() = withEngine(true) { wifi, monitor ->
        monitor.tick()
        wifi.advance(20)
        val token = monitor.tick().prompt!!.token
        monitor.tick(token + 1, true)
        assertEquals(0, wifi.calls)
        monitor.tick(token, true)
        wifi.link = connected(2).copy(dbm = -66)
        repeat(3) { wifi.advance(1); monitor.tick() }
        assertNull(monitor.activation)
        wifi.sample = Sample(1, 10, -82, 0)
        repeat(10) { wifi.advance(10); monitor.tick() }
        assertEquals(1, wifi.calls)
    }

    @Test fun explicitRejectionSuppressesAndRecoveryCancels() {
        withEngine(true) { wifi, monitor ->
            monitor.tick()
            wifi.advance(20)
            val token = monitor.tick().prompt!!.token
            assertNull(monitor.tick(token, false).prompt)
            wifi.advance(15)
            assertNull(monitor.tick().prompt)
            assertEquals(0, wifi.calls)
        }
        withEngine(true) { wifi, monitor ->
            monitor.tick()
            wifi.advance(20)
            val token = monitor.tick().prompt!!.token
            wifi.link = connected(1).copy(dbm = -50)
            repeat(10) { wifi.advance(5); monitor.tick() }
            assertNull(monitor.tick(token, true).prompt)
            assertEquals(0, wifi.calls)
        }
    }

    @Test fun staleFinalReadCancels() = withEngine { wifi, monitor ->
        monitor.tick()
        wifi.advance(20)
        wifi.beforeRead = { if (it == 3) wifi.sample = wifi.sample.copy(micros = 1) }
        monitor.tick()
        assertEquals(0, wifi.calls)
    }

    @Test fun manualChangeAtFinalReadCancels() = withEngine { wifi, monitor ->
        monitor.tick()
        wifi.advance(20)
        wifi.beforeRead = { if (it == 3) wifi.link = connected(2) }
        assertThrows(Blocked::class.java) { monitor.tick() }
        assertEquals(0, wifi.calls)
    }

    @Test fun refusalEndsSessionAndReleasesEngine() {
        withEngine { wifi, monitor ->
            monitor.tick()
            wifi.advance(20)
            wifi.result = false
            assertThrows(Blocked::class.java) { monitor.tick() }
            assertEquals(1, wifi.calls)
        }
        withEngine { wifi, monitor ->
            monitor.tick()
            assertEquals(0, wifi.calls)
        }
    }

    @Test fun samsungActuatorTraceAndTimeout() {
        for ((from, goal, duration) in listOf(Triple(1,2,6), Triple(2,3,4), Triple(3,1,6))) {
            val a = Activation(Decision(State.SWITCH, goal, 10), from, 0)
            for (s in 1..duration) {
                val link = if (s < duration - 2) connected(from) else connected(goal)
                assertEquals(s == duration, a.observe(s * 1000L, link.copy(dbm = if (goal == 1) -82 else -66)))
            }
        }
        val a = Activation(Decision(State.SWITCH, 2, 20), 1, 0)
        assertFalse(a.observe(1000, connected(2)))
        assertFalse(a.observe(2000, connected(2).copy(complete = false)))
        assertFalse(a.observe(3000, connected(2)))
        assertThrows(Blocked::class.java) { a.observe(4000, connected(3)) }
        assertThrows(Blocked::class.java) { a.observe(25000, connected(1)) }
    }
}
