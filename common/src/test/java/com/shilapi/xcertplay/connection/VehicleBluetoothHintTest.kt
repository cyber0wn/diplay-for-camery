package com.shilapi.xcertplay.connection

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.CarPlayStatus
import com.shilapi.xcertplay.orchestration.progress.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[25],manifest=Config.NONE)
class VehicleBluetoothHintTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private fun progress()=ConnectionProgress("test",true,channel=ConnectionChannel.PIONEER_WIRELESS)
    private fun texts(view: View): List<String> = when(view) {
        is TextView -> listOf(view.text.toString())
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }
    @Test fun waitingHintClearsWhenBluetoothConnects() {
        val p=progress()
        p.status(CarPlayStatus.WaitingVehicleBluetooth)
        val panel=ConnectionProgressPanel(app).apply { bind(p) }
        val hint=app.getString(R.string.vehicle_bluetooth_connect_hint)
        assertTrue(texts(panel).any { it.contains(hint) })
        p.status(CarPlayStatus.ConnectingBluetooth)
        panel.bind(p)
        assertFalse(texts(panel).any { it.contains(hint) })
    }
    @Test fun missingBluetoothHasAnInlineFailureHint() {
        val p=progress()
        p.failWirelessStep(ConnectionStep.DEVICE,"vehicle_bluetooth_not_connected")
        val panel=ConnectionProgressPanel(app).apply { bind(p) }
        assertTrue(texts(panel).any { it.contains(app.getString(R.string.vehicle_bluetooth_missing_hint)) })
    }
    @Test fun anotherFailureIsNotMisreportedAsBluetoothDisconnected() {
        val p=progress()
        p.failWirelessStep(ConnectionStep.DEVICE)
        val panel=ConnectionProgressPanel(app).apply { bind(p) }
        assertFalse(texts(panel).any { it.contains(app.getString(R.string.vehicle_bluetooth_missing_hint)) })
    }
    @Test fun wifiReadinessHintTracksTheNetworkPreparationTask() {
        val p=progress()
        p.task(ConnectionTask.WIRELESS_NETWORK,ConnectionTaskState.RUNNING,"vehicle_wifi_enabling")
        val panel=ConnectionProgressPanel(app).apply { bind(p) }
        val enabling=app.getString(R.string.connect_progress_wifi_enabling)
        val waiting=app.getString(R.string.connect_progress_wifi_wait)
        assertTrue(texts(panel).any { it.contains(enabling) })

        p.task(ConnectionTask.WIRELESS_NETWORK,ConnectionTaskState.RUNNING,"vehicle_wifi_wait")
        panel.bind(p)
        assertTrue(texts(panel).any { it.contains(waiting) })

        p.task(ConnectionTask.WIRELESS_NETWORK,ConnectionTaskState.COMPLETE)
        panel.bind(p)
        assertFalse(texts(panel).any { it.contains(enabling) || it.contains(waiting) })
    }

    @Test fun hotspotAndBluetoothTimersRefreshConcurrently() {
        var now = 1_000L
        val p = ConnectionProgress("test", true, clock = { now }, channel = ConnectionChannel.PIONEER_WIRELESS)
        p.completeWirelessStep(ConnectionStep.PREPARATION)
        p.task(ConnectionTask.WIRELESS_NETWORK, ConnectionTaskState.RUNNING)
        p.task(ConnectionTask.WIRELESS_LINK, ConnectionTaskState.RUNNING)
        now = 3_500L
        val panel = ConnectionProgressPanel(app).apply { bind(p) }
        val hotspotTitle = app.getString(R.string.connect_progress_vehicle_hotspot)
        val btTitle = app.getString(R.string.connect_progress_vehicle_bluetooth)
        val initialTexts = texts(panel)
        assertTrue(initialTexts.any { it == "● $hotspotTitle" })
        assertTrue(initialTexts.any { it == "● $btTitle" })
        assertEquals(2, initialTexts.count { it == app.getString(R.string.connect_progress_seconds, "2.5") })

        now = 4_000L
        p.task(ConnectionTask.WIRELESS_LINK, ConnectionTaskState.COMPLETE)
        now = 6_500L
        panel.bind(p)
        val updatedTexts = texts(panel)
        assertTrue(updatedTexts.any { it == "● $hotspotTitle" })
        assertTrue(updatedTexts.any { it == "✓ $btTitle" })
        assertTrue(updatedTexts.contains(app.getString(R.string.connect_progress_seconds, "3.0")))
        assertTrue(updatedTexts.contains(app.getString(R.string.connect_progress_seconds, "5.5")))

        p.task(ConnectionTask.WIRELESS_NETWORK, ConnectionTaskState.COMPLETE)
        now = 9_000L
        p.task(ConnectionTask.WIRELESS_NETWORK, ConnectionTaskState.COMPLETE)
        panel.bind(p)
        val frozenTexts = texts(panel)
        assertTrue(frozenTexts.any { it == "✓ $hotspotTitle" })
        assertTrue(frozenTexts.any { it == "✓ $btTitle" })
        assertTrue(frozenTexts.contains(app.getString(R.string.connect_progress_seconds, "5.5")))
        assertTrue(frozenTexts.contains(app.getString(R.string.connect_progress_seconds, "3.0")))
    }
}
