package com.shilapi.xcertplay.btprobe

import org.junit.Assert.*
import org.junit.Test

class HotspotSwitchSequenceTest {
    private class Unknown : RuntimeException()
    private class Fixture {
        val events=mutableListOf<String>()
        var quiesceFailure: Exception?=null
        var policyFailure: Exception?=null
        var operationFailure: Exception?=null
        fun sequence()=HotspotSwitchSequence(
            { events.add("persist:$it") },
            { events.add("quiesce"); quiesceFailure?.let { throw it } },
            { events.add("policy:$it"); policyFailure?.let { throw it } },
            { events.add("start"); operationFailure?.let { throw it } },
            { events.add("stop"); operationFailure?.let { throw it } },
            { it is Unknown },{ events.add("uncertain") })
    }
    @Test fun manualOffDoesNotAbandonTheAcceptedMutationBeforeQueuedStop() {
        assertFalse(HotspotSwitchSequence.cancelAcceptedOperation(false,true))
        assertFalse(HotspotSwitchSequence.cancelAcceptedOperation(false,false))
    }
    @Test fun ordinaryTestCancelWhileEnabledKeepsOriginalCancellationContract() {
        assertTrue(HotspotSwitchSequence.cancelAcceptedOperation(true,true))
        assertFalse(HotspotSwitchSequence.cancelAcceptedOperation(true,false))
    }
    @Test fun offIntentPrecedesQuiescenceAndOemAndStop() {
        val f=Fixture();f.sequence().run(false)
        assertEquals(listOf("persist:false","quiesce","policy:false","stop"),f.events)
    }
    @Test fun explicitOnUsesSameOemThenStartSequence() {
        val f=Fixture();f.sequence().run(true)
        assertEquals(listOf("persist:true","quiesce","policy:true","start"),f.events)
    }
    @Test fun unconfirmedPriorOperationCannotBeFollowedByStop() {
        val f=Fixture();f.quiesceFailure=Unknown()
        assertThrows(Unknown::class.java) { f.sequence().run(false) }
        assertEquals(listOf("persist:false","quiesce","uncertain"),f.events)
    }
    @Test fun policyUnknownCannotBeFollowedByRadioOperation() {
        val f=Fixture();f.policyFailure=Unknown()
        assertThrows(Unknown::class.java) { f.sequence().run(true) }
        assertEquals(listOf("persist:true","quiesce","policy:true","uncertain"),f.events)
    }
    @Test fun stopUnknownIsRememberedAndNeverRetried() {
        val f=Fixture();f.operationFailure=Unknown()
        assertThrows(Unknown::class.java) { f.sequence().run(false) }
        assertEquals(listOf("persist:false","quiesce","policy:false","stop","uncertain"),f.events)
    }
    @Test fun boundedQuiesceFailureKeepsOffWithoutChangingRadio() {
        val f=Fixture();f.quiesceFailure=IllegalStateException()
        assertThrows(IllegalStateException::class.java) { f.sequence().run(false) }
        assertEquals(listOf("persist:false","quiesce"),f.events)
    }
    @Test fun knownPolicyFailureDoesNotClaimTheRadioWasStopped() {
        val f=Fixture();f.policyFailure=IllegalStateException()
        assertThrows(IllegalStateException::class.java) { f.sequence().run(false) }
        assertEquals(listOf("persist:false","quiesce","policy:false"),f.events)
    }
}
