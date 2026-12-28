package com.shilapi.xcertplay.hud

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToyotaMeterSongTest {
    @Test fun meterStringUsesLittleEndianWordAlignedUtf8() {
        assertArrayEquals(intArrayOf(0x00004241), ToyotaMeterSong.encodeMeterString("AB"))
        assertArrayEquals(intArrayOf(0x44434241, 0), ToyotaMeterSong.encodeMeterString("ABCD"))
        assertArrayEquals(intArrayOf(0), ToyotaMeterSong.encodeMeterString(""))
        assertArrayEquals(intArrayOf(0), ToyotaMeterSong.encodeMeterString(null))
    }

    @Test fun elapsedJumpDetectsOnlyBackwardRestartPastThreshold() {
        assertTrue(ToyotaMeterSong.isElapsedJumpNewTrack(5_000, 0))
        assertTrue(ToyotaMeterSong.isElapsedJumpNewTrack(5_000, 3_499))
        assertFalse(ToyotaMeterSong.isElapsedJumpNewTrack(5_000, 3_500))
        assertFalse(ToyotaMeterSong.isElapsedJumpNewTrack(5_000, 6_000))
        assertFalse(ToyotaMeterSong.isElapsedJumpNewTrack(1_999, 0))
        assertFalse(ToyotaMeterSong.isElapsedJumpNewTrack(5_000, -1))
    }

    @Test fun meterStringStopsAt1024Bytes() {
        val encoded = ToyotaMeterSong.encodeMeterString("A".repeat(1025))
        // 1024 bytes plus the protocol's trailing zero word.
        assertArrayEquals(IntArray(257) { index -> if (index < 256) 0x41414141 else 0 }, encoded)
    }
}
