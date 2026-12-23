package com.shilapi.xcertplay.btprobe

import org.junit.Assert.*
import org.junit.Test

class ProbeDesktopPolicyTest {
    @Test fun bothBootFlagsAreRequired() {
        assertTrue(ProbeDesktopPolicy.ready(true, true))
        assertFalse(ProbeDesktopPolicy.ready(false, true))
        assertFalse(ProbeDesktopPolicy.ready(true, false))
        assertFalse(ProbeDesktopPolicy.ready(false, false))
    }

    @Test fun previousBootOrUnreadableBootIdentityCannotBypassGate() {
        val old = "01234567-0123-0123-0123-0123456789ab"
        val current = "01234567-0123-0123-0123-0123456789ac"
        assertTrue(ProbeDesktopPolicy.sameBoot(current, current))
        assertFalse(ProbeDesktopPolicy.sameBoot(old, current))
        assertFalse(ProbeDesktopPolicy.sameBoot(null, current))
        assertFalse(ProbeDesktopPolicy.sameBoot(null, null))
        assertFalse(ProbeDesktopPolicy.sameBoot("", ""))
    }

}
