package com.shilapi.xcertplay.btprobe
import org.junit.Assert.*
import org.junit.Test
class FirstFiveGhzEvidenceTest {
    @Test fun nativeBarrierAndObservedFiveGhzAreBothRequired() {
        assertTrue(FirstFiveGhzEvidence.confirmed("localOnly=systemFirstSelectGate state=APPLIED tid=123",5805))
    }
    @Test fun warmReuseDoesNotPassEvenWhenRadioAlreadyIsFiveGhz() {
        assertFalse(FirstFiveGhzEvidence.confirmed("localOnly=DIRECT_5GHZ_GATE missed=already_enabled",5805))
    }
    @Test fun missingBarrierCannotBeHiddenByLaterBandSwitch() {
        assertFalse(FirstFiveGhzEvidence.confirmed("state=NO_MATCH",5765))
    }
    @Test fun nativeAcknowledgmentWithoutHardwareEvidenceDoesNotPass() {
        assertFalse(FirstFiveGhzEvidence.confirmed("state=APPLIED",null))
        assertFalse(FirstFiveGhzEvidence.confirmed("state=APPLIED",2437))
        assertFalse(FirstFiveGhzEvidence.confirmed("state=APPLIED",5806))
    }
    @Test fun statePrefixIsNotAnAppliedReceipt() {
        assertFalse(FirstFiveGhzEvidence.confirmed("state=APPLIED_EXTRA",5805))
        assertFalse(FirstFiveGhzEvidence.confirmed("otherstate=APPLIED",5805))
    }
}
