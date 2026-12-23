package com.shilapi.xcertplay.btprobe

import org.junit.Assert.*
import org.junit.Test

class ProbeApChannelAuditTest {
    private fun sample(index: Int = 7, type: Int = 3, frequency: String = "5805") =
        "family=22\nbcm1_ifindex=$index\niftype=$type (AP=3)\nfrequency_mhz=$frequency\ncenter_frequency1_mhz=5775\n"

    @Test fun usesPrimaryChannelRatherThanCenterFrequency() {
        assertEquals(ProbeApChannelAudit.Hint(5805,161), ProbeApChannelAudit.parse(sample(),7))
        assertEquals(ProbeApChannelAudit.Hint(5785,157), ProbeApChannelAudit.parse(sample(frequency="5785"),7))
    }
    @Test fun acceptsCarriageReturnOutput() {
        assertEquals(161, ProbeApChannelAudit.parse(sample().replace("\n","\r\n"),7)?.channel)
    }
    @Test fun differentInterfaceCannotSupplyHint() {
        assertNull(ProbeApChannelAudit.parse(sample(index=8),7))
        assertNull(ProbeApChannelAudit.parse(sample(),0))
    }
    @Test fun stationOrUnknownTypeCannotSupplyApHint() {
        assertNull(ProbeApChannelAudit.parse(sample(type=2),7))
        assertNull(ProbeApChannelAudit.parse("frequency_mhz=5805\n",7))
    }
    @Test fun incompleteFrequencyStaysUnknown() {
        assertNull(ProbeApChannelAudit.parse(sample(frequency=""),7))
        assertNull(ProbeApChannelAudit.parse(sample().replace("frequency_mhz=5805\n",""),7))
    }
    @Test fun invalidOrDifferentBandFrequencyStaysUnknown() {
        for (f in listOf("2437","5955","5806","99999999999999999999999"))
            assertNull(ProbeApChannelAudit.parse(sample(frequency=f),7))
    }
    @Test fun contradictoryDuplicateEvidenceStaysUnknown() {
        assertNull(ProbeApChannelAudit.parse(sample()+"frequency_mhz=5785\n",7))
        assertNull(ProbeApChannelAudit.parse(sample()+"bcm1_ifindex=8\n",7))
    }
}
