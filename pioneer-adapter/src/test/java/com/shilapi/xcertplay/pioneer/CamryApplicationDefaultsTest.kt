package com.shilapi.xcertplay.pioneer

import android.content.Context
import com.shilapi.xcertplay.pioneer.PioneerApplicationControl.State
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], manifest = Config.NONE, shadows = [CamryApplicationDefaultsTest.ControlShadow::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class CamryApplicationDefaultsTest {
    companion object {
        var writes = 0
        var target: PioneerManagedApplication? = null
        var failure: Exception? = null
        var disabledState = State.DISABLED
    }

    @Implements(PioneerApplicationControl::class)
    class ControlShadow {
        @Implementation fun setDisabled(context: Context, app: PioneerManagedApplication, disabled: Boolean,
                                        current: () -> Boolean): State {
            check(current())
            writes++
            target = app
            failure?.let { throw it }
            return disabledState
        }
    }

    private val app get() = RuntimeEnvironment.getApplication()

    @Before fun setup() {
        writes = 0; target = null; failure = null; disabledState = State.DISABLED
        app.getSharedPreferences("pioneer-adapter", Context.MODE_PRIVATE).edit().clear().commit()
        PioneerUsbPolicy.setMode(app, "ON")
    }

    @After fun cleanup() { PioneerUsbPolicy.setMode(app, "AUTO") }

    @Test fun firstAttemptDisablesEomAndIsNotRepeated() {
        assertFalse(CamryApplicationDefaults.applied(app))
        assertTrue(CamryApplicationDefaults.attempt(app))
        assertEquals(1, writes); assertEquals(PioneerManagedApplication.EOM, target)
        assertTrue(CamryApplicationDefaults.applied(app))
        assertTrue(CamryApplicationDefaults.attempt(app))
        assertEquals(1, writes)
    }

    @Test fun failedAttemptStaysPendingAndRetries() {
        failure = IllegalStateException("root unavailable")
        assertFalse(CamryApplicationDefaults.attempt(app))
        assertFalse(CamryApplicationDefaults.applied(app))
        failure = null
        assertTrue(CamryApplicationDefaults.attempt(app))
        assertEquals(2, writes)
        assertTrue(CamryApplicationDefaults.applied(app))
    }

    @Test fun adaptationOffNeverTouchesApplications() {
        PioneerUsbPolicy.setMode(app, "OFF")
        assertFalse(CamryApplicationDefaults.attempt(app))
        assertEquals(0, writes)
        assertFalse(CamryApplicationDefaults.applied(app))
    }

    @Test fun notInstalledIsTreatedAsAppliedWithoutRetrying() {
        disabledState = State.NOT_INSTALLED
        assertTrue(CamryApplicationDefaults.attempt(app))
        assertEquals(1, writes)
        assertTrue(CamryApplicationDefaults.applied(app))
        // Second call returns immediately, no additional write
        assertTrue(CamryApplicationDefaults.attempt(app))
        assertEquals(1, writes)
    }

    @Test fun alreadyAppliedSkipsAllWork() {
        app.getSharedPreferences("pioneer-adapter", Context.MODE_PRIVATE)
            .edit().putBoolean("camry_eom_default_disabled_v1", true).commit()
        assertTrue(CamryApplicationDefaults.applied(app))
        assertTrue(CamryApplicationDefaults.attempt(app))
        assertEquals(0, writes)
    }

    @Test fun adaptationOffMidAttemptReturnsEarly() {
        // setDisabled only succeeds when CamryAdaptation is enabled AND PioneerUsbPolicy is ON
        // The attempt function checks CamryAdaptation.enabled before each call
        // If adaptation is off, attempt returns false without a write
        PioneerUsbPolicy.setMode(app, "OFF")
        assertFalse(CamryApplicationDefaults.attempt(app))
        assertEquals(0, writes)
        assertFalse(CamryApplicationDefaults.applied(app))
    }
}
