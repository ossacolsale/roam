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
        var wifiEnabled = true
        var associating = false
        var outside = false
        var calls = 0
        val scanRequests = mutableListOf<Long>()
        var reads = 0
        var beforeRead: (Int) -> Unit = {}
        override fun frame(): Frame {
            beforeRead(++reads)
            val scans = if (outside) emptyList() else listOf(sample, sample, Sample(3, 30, -30, time * 1000)) +
                if (link.complete) listOf(Sample(1, 11, -25, time * 1000)) else emptyList()
            return Frame(time, link, scans, wifiEnabled = wifiEnabled, associating = associating)
        }
        override fun scan(): Boolean {
            scanRequests += time
            return true
        }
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

    private fun withEngine(confirm: Boolean = false, level: Int = 1, test: (Fake, Monitor) -> Unit) {
        val wifi = Fake()
        val monitor = Monitor(wifi, selected, confirm, level) { 123 }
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

    @Test fun mergeTransitionRowsOfTheSameSavedProfile() {
        val protected = one.copy(security = Security.PSK_SAE)
        val open = two.copy(security = Security.OPEN_OWE)
        val rows = listOf(one, one.copy(security = Security.SAE),
            two.copy(security = Security.OPEN), two.copy(security = Security.OWE))
        assertEquals(listOf(protected, open), uniqueProfiles(rows))
        assertEquals(listOf(protected, open), uniqueProfiles(rows + protected))
        assertTrue(protected.matches("one", 10, "[WPA2-PSK-CCMP][ESS]", emptySet()))
        assertTrue(protected.matches("one", 10, "[RSN-SAE-CCMP][ESS]", emptySet()))
        assertFalse(protected.matches("one", 10, "[ESS]", emptySet()))
        assertTrue(open.matches("two", 20, "[ESS]", emptySet()))
        assertTrue(open.matches("two", 20, "[RSN-OWE-CCMP][ESS]", emptySet()))
        assertFalse(open.matches("two", 20, "[WEP][ESS]", emptySet()))
    }

    @Test fun transitionRowsDoNotHideConflictingProfiles() {
        assertTrue(uniqueProfiles(listOf(one, one.copy(security = Security.OPEN))).isEmpty())
        assertTrue(uniqueProfiles(listOf(one, one.copy(security = Security.SAE, name = "other"))).isEmpty())
        assertTrue(uniqueProfiles(listOf(one, one.copy(security = Security.SAE, pin = 10))).isEmpty())
        assertTrue(uniqueProfiles(listOf(one, one.copy(security = Security.UNSUPPORTED))).isEmpty())
        assertTrue(uniqueProfiles(listOf(one, one.copy(security = Security.SAE),
            one.copy(id = 3, security = Security.SAE))).isEmpty())
        assertTrue(uniqueProfiles(listOf(one, one.copy(id = 3),
            one.copy(id = 3, security = Security.OPEN))).isEmpty())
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

    @Test fun approachingNetworkNeedsTwoFreshStrongScansAfterWeakReading() = withEngine(true, 2) { wifi, monitor ->
        wifi.link = connected(1).copy(dbm = -79)
        wifi.sample = wifi.sample.copy(dbm = -92)
        monitor.tick()
        wifi.advance(15)
        wifi.sample = wifi.sample.copy(dbm = -52)
        assertNull(monitor.tick().prompt)
        wifi.time += 9000
        assertNull(monitor.tick().prompt)
        wifi.advance(1)
        wifi.sample = wifi.sample.copy(dbm = -50)
        val prompt = checkNotNull(monitor.tick().prompt)
        assertEquals(2, prompt.target.id)
        assertEquals(0, wifi.calls)
        monitor.tick(prompt.token, true)
        assertEquals(1, wifi.calls)
    }

    @Test fun scanBurstsRespectAndroidQuota() = withEngine { wifi, monitor ->
        wifi.sample = wifi.sample.copy(micros = 1)
        repeat(27) {
            monitor.tick()
            wifi.time += 5000
        }
        assertEquals(listOf(100_000L, 115_000L, 130_000L, 145_000L, 220_000L), wifi.scanRequests)
        assertEquals(0, wifi.calls)
    }

    @Test fun earlyFluctuationsLeaveTwoScansForTheWeakLink() = withEngine(level = 2) { wifi, monitor ->
        wifi.sample = wifi.sample.copy(micros = 1)
        for (dbm in listOf(-59, -44, -58, -54, -67, -65, -71)) {
            wifi.link = connected(1).copy(dbm = dbm)
            assertFalse(monitor.tick().needsPanel)
            wifi.time += 5000
        }
        assertEquals(2, wifi.scanRequests.size)
        wifi.link = connected(1).copy(dbm = -83)
        assertTrue(monitor.tick().needsPanel)
        wifi.time += 10_000
        monitor.tick()
        assertEquals(listOf(135_000L, 145_000L), wifi.scanRequests.takeLast(2))
    }

    @Test fun wifiPanelUsesPassiveScansAndSwitchesWithoutAPrompt() = withEngine(level = 2) { wifi, monitor ->
        wifi.link = connected(1).copy(dbm = -79)
        wifi.sample = wifi.sample.copy(micros = 1)
        assertTrue(monitor.tick().needsPanel)
        wifi.advance(5)
        wifi.sample = wifi.sample.copy(dbm = -51)
        monitor.tick(panelOpen = true)
        wifi.time += 9000
        assertNull(monitor.tick(panelOpen = true).candidate)
        assertEquals(0, wifi.calls)
        wifi.advance(1)
        val result = monitor.tick(panelOpen = true)
        assertFalse(result.needsPanel)
        assertNull(result.prompt)
        assertEquals(1, wifi.calls)
        assertEquals(listOf(100_000L), wifi.scanRequests)
    }

    @Test fun readyCandidateGetsRefreshedBeforeCachedScanExpires() = withEngine { wifi, monitor ->
        wifi.link = connected(1).copy(dbm = -73)
        wifi.sample = wifi.sample.copy(dbm = -52)
        monitor.tick()
        wifi.advance(15)
        assertEquals(State.READY.message, monitor.tick().message)
        wifi.time += 15_000
        assertEquals(State.READY.message, monitor.tick().message)
        assertEquals(listOf(wifi.time), wifi.scanRequests)
        assertEquals(0, wifi.calls)
    }

    @Test fun highResponsivenessScansEarlierWithoutExceedingQuota() = withEngine(level = 2) { wifi, monitor ->
        wifi.link = connected(1).copy(dbm = -74)
        wifi.sample = wifi.sample.copy(micros = 1)
        repeat(27) {
            monitor.tick()
            wifi.time += 5000
        }
        assertEquals(listOf(100_000L, 110_000L, 120_000L, 130_000L, 220_000L, 230_000L), wifi.scanRequests)
        assertEquals(0, wifi.calls)
    }

    @Test fun disconnectedWifiActivelyFindsSelectedNetwork() = withEngine(level = 2) { wifi, monitor ->
        wifi.outside = true
        wifi.link = connected(1).copy(dbm = -50)
        monitor.tick()
        wifi.advance(5)
        wifi.link = Link(-1, null, 0, -127, false, false)
        monitor.tick()
        assertEquals(listOf(wifi.time), wifi.scanRequests)
        wifi.outside = false
        wifi.advance(5)
        monitor.tick()
        wifi.advance(10)
        monitor.tick()
        assertEquals(1, wifi.calls)
        wifi.link = connected(2).copy(dbm = -55)
        repeat(3) { wifi.advance(1); monitor.tick() }
        assertNull(monitor.activation)
    }

    @Test fun staysIdleOutsideAndResumesAfterLongSystemPause() = withEngine { wifi, monitor ->
        wifi.outside = true
        wifi.link = Link(-1, null, 0, -127, false, false)
        monitor.tick(moving = false)
        wifi.advance(30)
        assertTrue(monitor.tick(moving = false).idle)
        wifi.advance(600)
        assertTrue(monitor.tick(moving = false).idle)
        wifi.wifiEnabled = false
        assertTrue(monitor.tick().idle)
        wifi.wifiEnabled = true
        wifi.link = connected(3)
        assertTrue(monitor.tick().idle)
        wifi.link = connected(2).copy(dbm = -55)
        monitor.tick()
        wifi.advance(30)
        assertTrue(monitor.tick(moving = false).idle)
        assertEquals(0, wifi.calls)
        wifi.link = wifi.link.copy(dbm = -85)
        wifi.advance(1)
        assertFalse(monitor.tick(moving = false).idle)
    }

    @Test fun recoveryRespectsConfirmationAndAnAssociationAlreadyInProgress() = withEngine(true, 2) { wifi, monitor ->
        wifi.link = Link(-1, null, 0, -127, false, false)
        wifi.associating = true
        repeat(3) { monitor.tick(); wifi.advance(10) }
        assertEquals(0, wifi.calls)
        wifi.associating = false
        monitor.tick()
        wifi.advance(10)
        val prompt = checkNotNull(monitor.tick().prompt)
        wifi.beforeRead = { read -> if (read == 7) wifi.associating = true }
        monitor.tick(prompt.token, true)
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
        assertEquals("Condizioni cambiate, nessun cambio", monitor.tick().message)
        assertEquals(0, wifi.calls)
    }

    @Test fun refusalBacksOffAndReleasesEngine() {
        withEngine { wifi, monitor ->
            monitor.tick()
            wifi.advance(20)
            wifi.result = false
            assertTrue(monitor.tick().message.contains("rifiutata"))
            assertEquals(1, wifi.calls)
            wifi.advance(30)
            assertTrue(monitor.tick().message.contains("Pausa"))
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
