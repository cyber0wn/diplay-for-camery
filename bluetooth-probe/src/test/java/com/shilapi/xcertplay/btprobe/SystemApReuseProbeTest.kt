package com.shilapi.xcertplay.btprobe

import org.junit.Assert.*
import org.junit.Test

class SystemApReuseProbeTest {
    private class Fixture {
        var time = 0L
        var cancelled = false
        var state = SystemApReuseProbe.Sample(11, false)
        var mode = 2
        var samples: MutableList<SystemApReuseProbe.Sample> = mutableListOf()
        var afterFirewall: (() -> Unit)? = null
        val actions = mutableListOf<String>()
        val logs = mutableListOf<String>()
        fun probe(systemOwned: Boolean = true) = SystemApReuseProbe(
            sample = { if (samples.isNotEmpty()) state = samples.removeAt(0); state },
            readMode = { actions.add("readMode"); mode },
            firewall = { actions.add("firewall"); afterFirewall?.invoke(); "firewall-ok" },
            fiveGhz = { actions.add("fiveGhz"); "radio-ok" },
            cancelled = { cancelled }, log = logs::add, now = { time },
            pause = { time += it * 1_000_000 },
            systemOwned = systemOwned,
        )
    }

    @Test fun existingSystemApIsReusedImmediately() {
        val f = Fixture(); f.state = SystemApReuseProbe.Sample(13, true)
        assertEquals("firewall-ok\nradio-ok", f.probe().run())
        assertEquals(listOf("readMode", "firewall", "fiveGhz"), f.actions)
        assertEquals(0L, f.time)
        assertTrue(f.logs.any { it.startsWith("SYSTEM_AP_SELF_READY") })
    }

    @Test fun earlyRequestCompletionIsNeverReportedAsUnassistedSystemStartup() {
        val f = Fixture(); f.state = SystemApReuseProbe.Sample(13, true)
        f.probe(systemOwned = false).run()
        assertEquals(listOf("readMode", "firewall", "fiveGhz"), f.actions)
        assertTrue(f.logs.any { it.contains("origin=early_request_or_reuse") })
        assertFalse(f.logs.any { it.contains("frameworkStartCalls=0") })
        assertTrue(f.logs.any { it.startsWith("SYSTEM_AP_REUSE_READY") })
    }

    @Test fun waitsThroughSystemFailureAndRecoveryWithoutPostconfigUntilIpExists() {
        val f = Fixture()
        f.samples = mutableListOf(
            SystemApReuseProbe.Sample(11, false), SystemApReuseProbe.Sample(12, false),
            SystemApReuseProbe.Sample(14, false), SystemApReuseProbe.Sample(12, false),
            SystemApReuseProbe.Sample(13, false), SystemApReuseProbe.Sample(13, true),
        )
        f.probe().run()
        assertEquals(1_000_000_000L, f.time)
        assertEquals(listOf("readMode", "firewall", "fiveGhz"), f.actions)
        assertTrue(f.logs.any { it.contains("ap=14") })
        assertTrue(f.logs.indexOfFirst { it.startsWith("SYSTEM_AP_SELF_READY") } <
            f.logs.indexOfFirst { it.startsWith("SYSTEM_AP_POSTCONFIG") })
    }

    @Test fun disabledApTimesOutWithoutAutomaticRecoveryOrPostconfig() {
        val f = Fixture()
        val error = assertThrows(IllegalStateException::class.java) { f.probe().run(500) }
        assertTrue(error.message!!.contains("SYSTEM_AP_OBSERVE_TIMEOUT"))
        assertTrue(f.actions.isEmpty())
    }

    @Test fun unreadableStateOrMissingAddressNeverPasses() {
        for (state in listOf(SystemApReuseProbe.Sample(null, false), SystemApReuseProbe.Sample(13, false))) {
            val f = Fixture(); f.state = state
            assertThrows(IllegalStateException::class.java) { f.probe().run(500) }
            assertTrue(f.actions.isEmpty())
        }
    }

    @Test fun wrongOemModeStopsBeforeAnyPostconfig() {
        val f = Fixture(); f.state = SystemApReuseProbe.Sample(13, true); f.mode = 1
        assertThrows(IllegalStateException::class.java) { f.probe().run() }
        assertEquals(listOf("readMode"), f.actions)
    }

    @Test fun cancelledAttemptDoesNotReadOrModifyMode() {
        val f = Fixture(); f.cancelled = true
        assertThrows(IllegalStateException::class.java) { f.probe().run() }
        assertTrue(f.actions.isEmpty())
    }

    @Test fun systemApDisappearingAfterFirewallStopsRadioStep() {
        val f = Fixture(); f.state = SystemApReuseProbe.Sample(13, true)
        f.afterFirewall = { f.state = SystemApReuseProbe.Sample(14, false) }
        assertThrows(IllegalStateException::class.java) { f.probe().run() }
        assertEquals(listOf("readMode", "firewall"), f.actions)
        assertFalse(f.logs.any { it.startsWith("SYSTEM_AP_REUSE_READY") })
    }

    @Test fun cancellationAfterFirstPostconfigStopsRemainingWork() {
        val f = Fixture(); f.state = SystemApReuseProbe.Sample(13, true)
        f.afterFirewall = { f.cancelled = true }
        assertThrows(IllegalStateException::class.java) { f.probe().run() }
        assertEquals(listOf("readMode", "firewall"), f.actions)
    }
}
