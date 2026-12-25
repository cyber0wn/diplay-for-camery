package com.shilapi.xcertplay.vehicle.adapters.pioneer.wireless

import com.shilapi.xcertplay.network.WirelessStartupException
import com.shilapi.xcertplay.network.WirelessStartupFailure
import org.junit.Assert.*
import org.junit.Test

class PioneerBluetoothReadinessTest {
    @Test fun onlyTheVendorConnectedStateCanStartTheHandshake() {
        PioneerBluetoothReadiness.requireConnected(3,3)
        for(state in listOf(-1,0,1,2,4)) {
            val failure=assertThrows(WirelessStartupException::class.java) {
                PioneerBluetoothReadiness.requireConnected(state,3)
            }
            assertEquals(WirelessStartupFailure.BLUETOOTH_NOT_CONNECTED,failure.reason)
            assertFalse(failure.reason.retryable)
        }
    }
    @Test fun eitherOemPhoneProfileIsSufficient() {
        for (profiles in listOf(1, 2, 3, 129, 130, 131)) {
            assertTrue(PioneerBluetoothSnapshot.ready(true, profiles))
        }
    }

    @Test fun aclOrSerialAloneCannotTriggerVendorInitialization() {
        for (profiles in listOf(0, 16, 64, 128)) {
            assertFalse(PioneerBluetoothSnapshot.ready(true, profiles))
        }
        for (profiles in listOf(1, 2, 3, 131)) {
            assertFalse(PioneerBluetoothSnapshot.ready(false, profiles))
        }
    }

    @Test fun recentSettlementReuseHonorsAddressProfilesWindowAndInvalidation() {
        PioneerBluetoothReadiness.invalidateSettlement()
        assertFalse(PioneerBluetoothReadiness.canReuseSettlement("AA:BB:CC:DD:EE:FF", 2, 10_000L))
        PioneerBluetoothReadiness.recordSettlement("aa:bb:cc:dd:ee:ff", 2, 10_000L)
        assertTrue(PioneerBluetoothReadiness.canReuseSettlement("AA:BB:CC:DD:EE:FF", 2, 20_000L))
        assertTrue(PioneerBluetoothReadiness.canReuseSettlement("AA:BB:CC:DD:EE:FF", 2, 25_000L))
        assertFalse(PioneerBluetoothReadiness.canReuseSettlement("AA:BB:CC:DD:EE:FF", 2, 25_001L))
        assertFalse(PioneerBluetoothReadiness.canReuseSettlement("AA:BB:CC:DD:EE:FF", 3, 12_000L))
        assertFalse(PioneerBluetoothReadiness.canReuseSettlement("11:22:33:44:55:66", 2, 12_000L))
        assertFalse(PioneerBluetoothReadiness.canReuseSettlement("AA:BB:CC:DD:EE:FF", 2, 9_999L))
        PioneerBluetoothReadiness.invalidateSettlement()
        assertFalse(PioneerBluetoothReadiness.canReuseSettlement("AA:BB:CC:DD:EE:FF", 2, 12_000L))
    }

    @Test fun stabilityTargetShortensOnlyWhenAlreadyConnected() {
        assertEquals(1_000L, PioneerBluetoothReadiness.stabilityTargetMillis(preConnected = true, profiles = 2))
        assertEquals(1_000L, PioneerBluetoothReadiness.stabilityTargetMillis(preConnected = true, profiles = 3))
        assertEquals(3_000L, PioneerBluetoothReadiness.stabilityTargetMillis(preConnected = false, profiles = 2))
        assertEquals(1_500L, PioneerBluetoothReadiness.stabilityTargetMillis(preConnected = false, profiles = 3))
    }
}
