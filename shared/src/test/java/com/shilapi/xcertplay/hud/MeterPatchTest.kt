package com.shilapi.xcertplay.hud

import java.io.File
import java.security.MessageDigest
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeterPatchTest {
    @Test fun iconAliasesNormalizeToSupportedValues() {
        assertEquals(MeterPatch.ICON_IQT, MeterPatch.normalizeIcon(null))
        assertEquals(MeterPatch.ICON_IQT, MeterPatch.normalizeIcon("0x10"))
        assertEquals(MeterPatch.ICON_IQT, MeterPatch.normalizeIcon("unexpected"))
        assertEquals(MeterPatch.ICON_IPOD, MeterPatch.normalizeIcon("0x09"))
        assertEquals(MeterPatch.ICON_IPOD, MeterPatch.normalizeIcon("9"))
        assertEquals(MeterPatch.ICON_MUSIC, MeterPatch.normalizeIcon("music"))
        assertEquals(MeterPatch.ICON_MUSIC, MeterPatch.normalizeIcon("0x0d"))
        assertEquals(MeterPatch.ICON_MUSIC, MeterPatch.normalizeIcon("13"))
        assertEquals(MeterPatch.ICON_NONE, MeterPatch.normalizeIcon("none"))
        assertEquals(MeterPatch.ICON_NONE, MeterPatch.normalizeIcon("0x00"))
        assertEquals(MeterPatch.ICON_NONE, MeterPatch.normalizeIcon("0"))
    }

    @Test fun iconTokensMatchV35Patcher() {
        assertEquals("0x00", MeterPatch.binaryToken(MeterPatch.ICON_NONE))
        assertEquals("0x10", MeterPatch.binaryToken(MeterPatch.ICON_IQT))
        assertEquals("0x09", MeterPatch.binaryToken(MeterPatch.ICON_IPOD))
        assertEquals("M", MeterPatch.binaryToken(MeterPatch.ICON_MUSIC))
        assertEquals("0x00", MeterPatch.expectedIconHex(MeterPatch.ICON_NONE))
        assertEquals("0x10", MeterPatch.expectedIconHex(MeterPatch.ICON_IQT))
        assertEquals("0x09", MeterPatch.expectedIconHex(MeterPatch.ICON_IPOD))
        assertEquals("0x0d", MeterPatch.expectedIconHex(MeterPatch.ICON_MUSIC))
    }

    @Test fun patcherStatusParsingHandlesOkAndErrors() {
        assertEquals("APPLIED", MeterPatch.extractStatus("OK status=APPLIED pid=123 icon=0x09"))
        assertEquals("ALREADY_ORIGINAL", MeterPatch.extractStatus("OK status=ALREADY_ORIGINAL pid=1"))
        assertEquals("UNSUPPORTED_FIRMWARE", MeterPatch.extractStatus("ERR reason=UNSUPPORTED_FIRMWARE sha256=1234"))
        assertEquals("EMPTY", MeterPatch.extractStatus(null))
        assertEquals("UNKNOWN", MeterPatch.extractStatus("unexpected"))
        assertTrue(MeterPatch.isOk("OK status=APPLIED"))
        assertFalse(MeterPatch.isOk("ERR reason=TIMEOUT"))
        assertFalse(MeterPatch.isOk(null))
    }

    @Test fun oneLineBoundsDiagnostics() {
        assertEquals("a  b", MeterPatch.oneLine("a\r\nb"))
        assertEquals("null", MeterPatch.oneLine(null))
        val line = MeterPatch.oneLine("x".repeat(300))
        assertEquals(223, line.length)
        assertTrue(line.endsWith("..."))
    }

    @Test fun bundledPatcherMatchesTheVerifiedAsset() {
        val candidates = listOf(
            File("src/main/assets/pioneer_meter_patch/pioneer-meter-patch"),
            File("shared/src/main/assets/pioneer_meter_patch/pioneer-meter-patch"),
        )
        val file = candidates.firstOrNull { it.isFile }
        assertTrue("Bundled meter patcher asset is missing", file != null)
        val digest = MessageDigest.getInstance("SHA-256").digest(file!!.readBytes())
        val hex = digest.joinToString("") { String.format(Locale.ROOT, "%02x", it) }
        assertEquals("47a6dfbca72a42622da7d4e40677d5af8f0f5980e3a2ef3efa9717705d6dd4f2", hex)
    }
}
