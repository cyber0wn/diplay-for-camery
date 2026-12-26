package com.shilapi.xcertplay.btprobe

import com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless.EarlyApStartup
import org.junit.Assert.*
import org.junit.Test

class EarlyApStartupTest {
    private class Fixture : EarlyApStartup.Journal {
        val events = mutableListOf<String>()
        var pending = false
        var ap = 11
        var sta = 1
        var time = 0L
        var armed = true
        var cancelled = false
        var cleanupUnknown = false
        var enabled = true
        var gateEffect: () -> Unit = {}
        var journalEffect: () -> Unit = {}
        var phaseEffect: (String) -> Unit = {}
        var oemMode = 2
        var afterStart: (() -> Unit)? = { ap = 13 }
        var tick: () -> Unit = {}
        var callback: ((Int) -> Unit)? = null
        var onStartInvokedCount = 0
        override fun hasPending() = pending
        override fun markPending() { pending = true; events += "pending"; journalEffect() }
        override fun clear() { pending = false; events += "clear" }
        fun run(direct: Boolean = false) = EarlyApStartup(
            journal = this, sample = { EarlyApStartup.Sample(ap, sta) }, mode = { oemMode },
            clock = { time }, pause = { time += it; tick() },
            checkCurrent = { check(!cancelled) { "cancelled" } },
            startAllowed = { enabled },
            gate = { object : EarlyApStartup.Gate {
                override fun arm(): Boolean { events += "arm"; gateEffect(); return armed }
                override fun close() { events += "cleanup"; check(!cleanupUnknown) }
            } },
            start = { cb -> events += "start"; assertTrue(pending); callback = cb; afterStart?.invoke() },
            phase = { events += it; phaseEffect(it) }, timeoutMs = 100,
            onStartInvoked = { onStartInvokedCount++; events += "on_start_invoked" },
        ).run(direct)
    }

    @Test fun gateIsArmedBeforeTheSingleStartAndPendingPrecedesBoth() {
        val f = Fixture(); f.run(true)
        assertTrue(f.events.indexOf("pending") < f.events.indexOf("arm"))
        assertTrue(f.events.indexOf("gate_armed") < f.events.indexOf("start"))
        assertTrue(f.events.indexOf("cleanup") < f.events.indexOf("clear"))
        assertEquals(1, f.events.count { it == "start" }); assertFalse(f.pending)
    }
    @Test fun warmApReusesWithoutArmingOrPretendingGateApplied() {
        val f = Fixture(); f.ap = 13; f.run(true)
        assertTrue("reuse_existing" in f.events)
        assertFalse("arm" in f.events); assertFalse("start" in f.events)
    }
    @Test fun enablingApFollowsWithoutAStart() {
        val f = Fixture(); f.ap = 12; f.tick = { f.ap = 13 }; f.run(true)
        assertTrue("follow_existing" in f.events); assertFalse("start" in f.events)
    }
    @Test fun disablingApSettlesBeforeStart() {
        val f = Fixture(); f.ap = 10; f.tick = { f.ap = 11 }; f.run()
        assertEquals(1, f.events.count { it == "start" })
    }
    @Test fun noArmedColdApIsFailureAndAllowsLegacyFallback() {
        val f = Fixture(); f.armed = false
        assertThrows(EarlyApStartup.Failed::class.java) { f.run(true) }
        assertFalse(f.pending); assertFalse("start" in f.events); assertTrue("cleanup" in f.events)
    }
    @Test fun noArmedCanFollowApThatSystemStartedDuringArming() {
        val f = Fixture(); f.armed = false
        f.gateEffect = { f.ap = 12 }; f.tick = { f.ap = 13 }; f.run(true)
        assertFalse("start" in f.events); assertFalse("gate_armed" in f.events)
        assertTrue("cleanup" in f.events)
    }
    @Test fun activeStaIsNeverTakenOver() {
        val f = Fixture(); f.sta = 3
        val failure = assertThrows(EarlyApStartup.Failed::class.java) { f.run() }
        assertTrue(failure.message!!.contains("EARLY_AP_DEFERRED_STA_ACTIVE"))
        assertFalse("start" in f.events); assertFalse(f.pending)
    }
    @Test fun acceptedButUnreadyRequestStaysUnknownAndCannotReplay() {
        val f = Fixture(); f.afterStart = { f.callback!!(0) }
        assertThrows(EarlyApStartup.Unknown::class.java) { f.run(true) }
        assertTrue(f.pending); assertTrue("cleanup" in f.events)
        assertThrows(EarlyApStartup.Unknown::class.java) { f.run() }
        assertEquals(1, f.events.count { it == "start" })
    }
    @Test fun rejectedCallbackWithoutTerminalApIsStillUnknown() {
        val f = Fixture(); f.afterStart = { f.callback!!(5); f.ap = 12 }
        assertThrows(EarlyApStartup.Unknown::class.java) { f.run() }; assertTrue(f.pending)
    }
    @Test fun terminalFailureCanFallBack() {
        val f = Fixture(); f.afterStart = { f.callback!!(5); f.ap = 14 }
        assertThrows(EarlyApStartup.Failed::class.java) { f.run() }; assertFalse(f.pending)
    }
    @Test fun invocationExceptionCannotReplay() {
        val f = Fixture(); f.afterStart = { error("binder invocation") }
        assertThrows(EarlyApStartup.Unknown::class.java) { f.run() }; assertTrue(f.pending)
    }
    @Test fun cancellationAfterStartCleansNativeAndKeepsUnknown() {
        val f = Fixture(); f.afterStart = { f.cancelled = true }
        assertThrows(EarlyApStartup.Unknown::class.java) { f.run(true) }
        assertTrue(f.pending); assertTrue("cleanup" in f.events)
    }
    @Test fun cancellationBeforeStartDoesNotMutate() {
        val f = Fixture(); f.cancelled = true
        assertThrows(IllegalStateException::class.java) { f.run(true) }
        assertFalse("start" in f.events); assertFalse(f.pending)
    }
    @Test fun cleanupUnknownPoisonsEvenAfterApEnabled() {
        val f = Fixture(); f.cleanupUnknown = true
        val failure = assertThrows(EarlyApStartup.Unknown::class.java) { f.run(true) }
        assertTrue(failure.message!!.contains("FIRST_SELECT_GATE_UNKNOWN")); assertTrue(f.pending)
    }
    @Test fun lateCallbackOnlyUpdatesOldAtomicNotificationAndCannotClearPending() {
        val f = Fixture(); f.afterStart = null
        assertThrows(EarlyApStartup.Unknown::class.java) { f.run() }
        val events = f.events.toList(); f.callback!!(0)
        assertTrue(f.pending); assertEquals(events, f.events)
    }
    @Test fun oemModeIsReadOnlyAndMustAlreadyBeTwo() {
        val f = Fixture(); f.oemMode = 1
        assertThrows(EarlyApStartup.Failed::class.java) { f.run(true) }
        assertFalse("arm" in f.events); assertFalse("start" in f.events)
    }
    @Test fun apRaceDuringJournalFsyncFollowsInsteadOfStartingAgain() {
        val f = Fixture(); f.journalEffect = { f.ap = 12 }; f.tick = { f.ap = 13 }; f.run()
        assertTrue("follow_existing" in f.events); assertFalse("start" in f.events); assertFalse(f.pending)
    }
    @Test fun staRaceDuringJournalFsyncCannotTakeOver() {
        val f = Fixture(); f.journalEffect = { f.sta = 3 }
        val failure = assertThrows(EarlyApStartup.Failed::class.java) { f.run() }
        assertTrue(failure.message!!.contains("EARLY_AP_DEFERRED_STA_ACTIVE"))
        assertFalse("start" in f.events); assertFalse(f.pending)
    }
    @Test fun cancellationDuringArmingStillCleansChildWithoutStarting() {
        val f = Fixture(); f.gateEffect = { f.cancelled = true }
        assertThrows(IllegalStateException::class.java) { f.run(true) }
        assertTrue("cleanup" in f.events); assertFalse("start" in f.events); assertFalse(f.pending)
    }
    @Test fun ambiguousNativeSpawnPersistsUnknownBeforeAnyStart() {
        val f = Fixture()
        f.gateEffect = { throw EarlyApStartup.Unknown("FIRST_SELECT_GATE_UNKNOWN spawn_unconfirmed") }
        assertThrows(EarlyApStartup.Unknown::class.java) { f.run(true) }
        assertTrue(f.pending); assertTrue("cleanup" in f.events); assertFalse("start" in f.events)
    }
    @Test fun coldEvidenceIncludesInitialStateAndTheStateAtInvocation() {
        val f = Fixture(); f.run()
        assertTrue("initial_state ap=11 sta=1 coldStart=true" in f.events)
        assertTrue("start_requested initialApState=11 coldStart=true" in f.events)
    }
    @Test fun offBeforeGateDoesNotLaunchChildOrWritePending() {
        val f = Fixture(); f.enabled = false
        val failure = assertThrows(EarlyApStartup.Failed::class.java) { f.run(true) }
        assertEquals("EARLY_AP_USER_DISABLED", failure.message)
        assertFalse("arm" in f.events); assertFalse("pending" in f.events); assertFalse("start" in f.events)
    }
    @Test fun offDuringArmCleansChildAndClearsPendingWithoutStarting() {
        val f = Fixture(); f.gateEffect = { f.enabled = false }
        val failure = assertThrows(EarlyApStartup.Failed::class.java) { f.run(true) }
        assertEquals("EARLY_AP_USER_DISABLED", failure.message)
        assertTrue("cleanup" in f.events); assertFalse(f.pending); assertFalse("start" in f.events)
    }
    @Test fun offDuringSecondFsyncCleansArmedChildWithoutStarting() {
        val f = Fixture()
        f.journalEffect = { if (f.events.count { it == "pending" } == 2) f.enabled = false }
        val failure = assertThrows(EarlyApStartup.Failed::class.java) { f.run(true) }
        assertEquals("EARLY_AP_USER_DISABLED", failure.message)
        assertTrue("gate_armed" in f.events); assertTrue("cleanup" in f.events)
        assertFalse(f.pending); assertFalse("start" in f.events)
    }
    @Test fun offDuringPlainStartFsyncClearsPendingWithoutStarting() {
        val f = Fixture(); f.journalEffect = { f.enabled = false }
        val failure = assertThrows(EarlyApStartup.Failed::class.java) { f.run() }
        assertEquals("EARLY_AP_USER_DISABLED", failure.message)
        assertFalse(f.pending); assertFalse("start" in f.events)
    }
    @Test fun offImmediatelyBeforeInvocationStillPreventsStart() {
        val f = Fixture()
        f.phaseEffect = { if (it.startsWith("start_requested")) f.enabled = false }
        val failure = assertThrows(EarlyApStartup.Failed::class.java) { f.run(true) }
        assertEquals("EARLY_AP_USER_DISABLED", failure.message)
        assertTrue("cleanup" in f.events); assertFalse(f.pending); assertFalse("start" in f.events)
    }
    @Test fun offAfterStartDrainsToKnownTerminalInsteadOfUnknown() {
        val f = Fixture()
        f.afterStart = { f.enabled = false; f.callback!!(0); f.ap = 12 }
        f.tick = { f.ap = 13 }
        f.run(true)
        assertTrue("ap_enabling" in f.events); assertTrue("ap_enabled" in f.events)
        assertTrue("cleanup" in f.events); assertTrue("complete" in f.events); assertFalse(f.pending)
    }
    @Test fun staChangingWhileArmingUsesTheDeferredMarkerAndCleansChild() {
        val f = Fixture(); f.gateEffect = { f.sta = 3 }
        val failure = assertThrows(EarlyApStartup.Failed::class.java) { f.run(true) }
        assertTrue(failure.message!!.contains("EARLY_AP_DEFERRED_STA_ACTIVE"))
        assertTrue("cleanup" in f.events); assertFalse(f.pending); assertFalse("start" in f.events)
    }
    @Test fun onStartInvokedRunsOnlyOnceAfterColdStartReturns() {
        val cold = Fixture(); cold.run(true)
        assertEquals(1, cold.onStartInvokedCount)
        assertTrue(cold.events.indexOf("start_returned") < cold.events.indexOf("on_start_invoked"))

        val warm = Fixture(); warm.ap = 13; warm.run(true)
        assertEquals(0, warm.onStartInvokedCount)

        val enabling = Fixture(); enabling.ap = 12; enabling.tick = { enabling.ap = 13 }; enabling.run(true)
        assertEquals(0, enabling.onStartInvokedCount)

        val disabled = Fixture(); disabled.enabled = false
        assertThrows(EarlyApStartup.Failed::class.java) { disabled.run(true) }
        assertEquals(0, disabled.onStartInvokedCount)
    }
}
