package com.shilapi.xcertplay.btprobe

import org.junit.Assert.*
import org.junit.Test

class SystemApRecoveryTest {
    private class Unknown : RuntimeException()
    private class Fixture {
        val events = mutableListOf<String>()
        var failure: Exception? = null
        var rescueFailure: Exception? = null
        var ready = true
        var cancelled = false
        var deferred = false
        fun controller() = SystemApRecovery(
            observe = { events.add("observe"); failure?.let { throw it }; "observed" },
            rescue = { events.add("rescue"); rescueFailure?.let { throw it }; SystemApRecovery.Result("rescued", ready) },
            saveFailure = { _, unknown -> events.add("saveFailure:$unknown") },
            saveSuccess = { events.add("savePass") },
            saveRescue = { events.add("saveRescue:$it") },
            cancelled = { cancelled }, uncertain = { it is Unknown }, log = {},
            deferred = { deferred },
        )
    }

    @Test fun successDoesNotInvokeLegacyRecovery() {
        val f = Fixture()
        assertTrue(f.controller().run(false).ready)
        assertEquals(listOf("observe", "savePass"), f.events)
    }

    @Test fun stationInUseDefersWithoutSavingFailureOrInvokingTakeoverRescue() {
        val f = Fixture(); f.deferred = true; f.failure = IllegalStateException("EARLY_AP_DEFERRED_STA_ACTIVE")
        assertThrows(IllegalStateException::class.java) { f.controller().run(false) }
        assertEquals(listOf("observe"), f.events)
        f.events.clear(); f.failure = null; f.deferred = false
        assertTrue(f.controller().run(false).ready)
        assertEquals(listOf("observe", "savePass"), f.events)
    }

    @Test fun deferredClassificationCannotHideUnknownMutation() {
        val f = Fixture(); f.deferred = true; f.failure = Unknown()
        assertThrows(Unknown::class.java) { f.controller().run(false) }
        assertEquals(listOf("observe", "saveFailure:true"), f.events)
    }

    @Test fun observationFailureIsSavedBeforeRescueAndNeverBecomesValidationPass() {
        val f = Fixture(); f.failure = IllegalStateException("timeout")
        assertTrue(f.controller().run(false).ready)
        assertEquals(listOf("observe", "saveFailure:false", "rescue", "saveRescue:true"), f.events)
    }

    @Test fun persistedFailureSkipsAnotherNinetySecondObservation() {
        val f = Fixture()
        assertTrue(f.controller().run(true).ready)
        assertEquals(listOf("rescue", "saveRescue:true"), f.events)
    }

    @Test fun exhaustedLegacyAttemptsRemainFailedForWatchdogRetry() {
        val f = Fixture(); f.failure = IllegalStateException(); f.ready = false
        assertFalse(f.controller().run(false).ready)
        assertEquals("saveRescue:false", f.events.last())
        f.events.clear(); f.ready = true
        assertTrue(f.controller().run(true).ready)
        assertEquals(listOf("rescue", "saveRescue:true"), f.events)
    }

    @Test fun legacyExceptionIsRecordedWithoutAHiddenSecondRescue() {
        val f = Fixture(); f.rescueFailure = IllegalStateException()
        assertThrows(IllegalStateException::class.java) { f.controller().run(true) }
        assertEquals(listOf("rescue", "saveRescue:false"), f.events)
    }

    @Test fun cancelledObservationNeverStartsRescue() {
        val f = Fixture(); f.failure = IllegalStateException(); f.cancelled = true
        assertThrows(IllegalStateException::class.java) { f.controller().run(false) }
        assertEquals(listOf("observe"), f.events)
    }

    @Test fun unknownAcceptedMutationIsNotReplayed() {
        val f = Fixture(); f.failure = Unknown()
        assertThrows(Unknown::class.java) { f.controller().run(false) }
        assertEquals(listOf("observe", "saveFailure:true"), f.events)
    }

    @Test fun readOnlyRequestFailureDoesNotPermanentlyBlockRecovery() {
        val f = Fixture(); f.failure = HotspotReadOnlyFailure("WIFI_POLICY(read)", Unknown())
        assertTrue(f.controller().run(false).ready)
        assertEquals(listOf("observe", "saveFailure:false", "rescue", "saveRescue:true"), f.events)
    }

    @Test fun cancellationDoesNotHideUnknownCompletion() {
        val f = Fixture(); f.failure = Unknown(); f.cancelled = true
        assertThrows(Unknown::class.java) { f.controller().run(false) }
        assertEquals(listOf("observe", "saveFailure:true"), f.events)
    }

    @Test fun rescueUnknownOutcomeIsPersisted() {
        val f = Fixture(); f.rescueFailure = Unknown()
        assertThrows(Unknown::class.java) { f.controller().run(true) }
        assertEquals(listOf("rescue", "saveFailure:true", "saveRescue:false"), f.events)
    }
}
