package com.shilapi.xcertplay.pioneer;

import java.io.*;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.json.JSONObject;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 25, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class PioneerRootDiagnosticsTest {
    private static long now() { return System.nanoTime()/1_000_000; }
    private static class Child extends Process {
        boolean alive = true, terminate = true, force;
        int destroys, kills;
        InputStream input = new ByteArrayInputStream(new byte[0]);
        public InputStream getInputStream() { return input; }
        public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
        public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
        public int waitFor() { alive = false; return 0; }
        public int exitValue() { if (alive) throw new IllegalThreadStateException(); return 0; }
        public void destroy() { destroys++; if (terminate) alive = false; }
        public Process destroyForcibly() { kills++; if (force) alive = false; return this; }
    }
    private JSONObject run(PioneerRootDiagnostics.Lane lane, Child child) throws Exception {
        return lane.run("test", () -> child, () -> true, PioneerRootDiagnosticsTest::now, Thread::sleep, 0, 5);
    }
    @Test public void kernelUsbFilterKeepsResetDisconnectAndControllerErrorsOnly() {
        String text = "[1.0] usb 1-1: reset high-speed USB device\n" +
            "[2.0] ci_hdrc 2184000.usb: timeout\n" +
            "[3.0] usb 1-1: USB disconnect, device number 3\n" +
            "[4.0] wlan0: unrelated network event\n" +
            "[5.0] usb 1-1: SerialNumber: PRIVATE-SERIAL\n";
        String filtered = PioneerRootDiagnostics.kernelUsbLines(text);
        assertTrue(filtered.contains("reset high-speed"));
        assertTrue(filtered.contains("ci_hdrc"));
        assertTrue(filtered.contains("USB disconnect"));
        assertFalse(filtered.contains("wlan0"));
        assertFalse(filtered.contains("PRIVATE-SERIAL"));
    }

    @Test public void deniedKernelReadPreservesCommandFailureInsteadOfReportingEmptyHistory() throws Exception {
        Child child = new Child() { public int exitValue() { return 1; } };
        child.alive = false;
        child.input = new ByteArrayInputStream("dmesg: Permission denied\n".getBytes("UTF-8"));
        JSONObject result = new PioneerRootDiagnostics.Lane().run("kernel_usb", () -> child, () -> true,
            PioneerRootDiagnosticsTest::now, Thread::sleep, 100, 5);
        assertEquals("command_failed", result.getString("status"));
        assertTrue(result.getString("text").contains("Permission denied"));
    }

    @Test public void timeoutConfirmsTerminationBeforeReuse() throws Exception {
        PioneerRootDiagnostics.Lane lane = new PioneerRootDiagnostics.Lane();
        Child child = new Child();
        assertEquals("timeout", run(lane, child).getString("status"));
        assertFalse(child.alive); assertEquals(1, child.destroys);
        Child next = new Child(); next.alive = false;
        assertEquals("empty", run(lane, next).getString("status"));
    }
    @Test public void ignoredTerminationEscalatesAndUnconfirmedExitFencesLaunches() throws Exception {
        Child killed = new Child(); killed.terminate = false; killed.force = true;
        run(new PioneerRootDiagnostics.Lane(), killed);
        assertFalse(killed.alive); assertEquals(1, killed.kills);
        PioneerRootDiagnostics.Lane lane = new PioneerRootDiagnostics.Lane();
        Child stuck = new Child(); stuck.terminate = false;
        assertThrows(PioneerRootIpc.CompletionUnknown.class, () -> run(lane, stuck));
        AtomicInteger starts = new AtomicInteger();
        assertThrows(PioneerRootIpc.CompletionUnknown.class, () -> lane.run("test", () -> {
            starts.incrementAndGet(); return new Child();
        }, () -> true, PioneerRootDiagnosticsTest::now, Thread::sleep, 0, 5));
        assertEquals(0, starts.get());
    }
    @Test public void unfinishedReaderAlsoFencesTheLane() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        Child child = new Child(); child.alive = false;
        child.input = new InputStream() {
            public int read() {
                entered.countDown();
                try { release.await(); } catch (InterruptedException ignored) { }
                return -1;
            }
        };
        PioneerRootDiagnostics.Lane lane = new PioneerRootDiagnostics.Lane();
        try {
            assertThrows(PioneerRootIpc.CompletionUnknown.class, () -> run(lane, child));
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            assertThrows(PioneerRootIpc.CompletionUnknown.class, () -> run(lane, new Child()));
        } finally { release.countDown(); }
    }
    @Test public void cancellationNeverLaunchesAndInterruptionCannotSkipCleanup() throws Exception {
        PioneerRootDiagnostics.Lane lane = new PioneerRootDiagnostics.Lane();
        AtomicInteger starts = new AtomicInteger();
        assertThrows(IOException.class, () -> lane.run("test", () -> { starts.incrementAndGet(); return new Child(); },
            () -> false, PioneerRootDiagnosticsTest::now, Thread::sleep, 0, 5));
        assertEquals(0, starts.get());
        Child child = new Child();
        try {
            assertThrows(InterruptedException.class, () -> lane.run("test", () -> child, () -> true,
                PioneerRootDiagnosticsTest::now, ms -> { throw new InterruptedException(); }, 100, 5));
            assertFalse(child.alive); assertTrue(Thread.currentThread().isInterrupted());
        } finally { Thread.interrupted(); }
    }
    @Test public void outputIsBoundedEvenAfterJsonEscaping() throws Exception {
        Child child = new Child(); child.alive = false;
        child.input = new ByteArrayInputStream(new byte[600 * 1024]);
        JSONObject result = run(new PioneerRootDiagnostics.Lane(), child);
        assertEquals("truncated", result.getString("status"));
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        PioneerRootIpc.write(frame, result, PioneerRootIpc.MAX_RESPONSE_BYTES);
        assertTrue(frame.size() < PioneerRootIpc.MAX_RESPONSE_BYTES);
    }

    @Test public void namesIncludeBootPopupDiagnostics() {
        java.util.List<String> names = Arrays.asList(PioneerRootDiagnostics.names());
        assertTrue(names.contains("boot_events"));
        assertTrue(names.contains("boot_popup_log"));
        assertTrue(names.contains("activity_recents"));
    }

    @Test public void bootEventFilterKeepsActivityAndBootEventsOnly() {
        String text = "12-25 19:50:01.000  200  200 I boot_progress_system_run: 1234\n" +
            "12-25 19:50:05.000  500  500 I am_proc_start: [0,1196,1000,jp.pioneer.ceam.home]\n" +
            "12-25 19:50:06.000  500  500 I battery_level: [100,4200,250]\n" +
            "12-25 19:50:07.000  500  500 I am_create_activity: [0,1,2,jp.pioneer.ceam.home/.screens.screen.MM_07_02_09]\n" +
            "12-25 19:50:07.100  500  500 I dvm_lock_sample: [system_server,1,main,50]\n" +
            "12-25 19:50:07.200  500  500 I am_focused_activity: [0,jp.pioneer.ceam.home/.screens.screen.MM_07_02_09,startedActivity]\n";
        String filtered = PioneerRootDiagnostics.bootEventLines(text);
        assertTrue(filtered.contains("boot_progress_system_run"));
        assertTrue(filtered.contains("am_proc_start"));
        assertTrue(filtered.contains("am_create_activity"));
        assertTrue(filtered.contains("am_focused_activity"));
        assertFalse(filtered.contains("battery_level"));
        assertFalse(filtered.contains("dvm_lock_sample"));
    }

    @Test public void bootPopupRedactionMasksDeviceIdentifiersWhileKeepingActivityTrace() {
        String text = "12-25 19:50:07.000  500  510 I ActivityManager: START u0 {cmp=jp.pioneer.ceam.home/.screens.screen.MM_07_02_09} from uid 1000\n" +
            "12-25 19:50:08.000 1196 1250 E OnlineDataProvider: king card status = 2\n" +
            "12-25 19:50:08.100 1196 1250 D OnlineDataProvider: https://connect.ctms5g.com/step/1?deviceType=TOYOTA&iccid=89860123456789012345&imei=123456789012345\n" +
            "12-25 19:50:08.200 1196 1250 D OnlineDataProvider: {\"imei\":\"987654321098765\",\"imsi\":\"460011234567890\"}\n" +
            "12-25 19:50:08.300 1196 1250 D HomeModel: ICCID：89860000111122223333 vin: LVG12345678901234\n";
        String redacted = PioneerRootDiagnostics.redactBootPopupLines(text);
        assertTrue(redacted.contains("ActivityManager: START u0 {cmp=jp.pioneer.ceam.home/.screens.screen.MM_07_02_09} from uid 1000"));
        assertTrue(redacted.contains("OnlineDataProvider: king card status = 2"));
        assertTrue(redacted.contains("iccid=<redacted>&imei=<redacted>"));
        assertTrue(redacted.contains("\"imei\":\"<redacted>\""));
        assertTrue(redacted.contains("\"imsi\":\"<redacted>\""));
        assertTrue(redacted.contains("ICCID：<redacted>"));
        assertTrue(redacted.contains("vin: <redacted>"));
        assertFalse(redacted.contains("89860123456789012345"));
        assertFalse(redacted.contains("123456789012345"));
        assertFalse(redacted.contains("987654321098765"));
        assertFalse(redacted.contains("460011234567890"));
        assertFalse(redacted.contains("89860000111122223333"));
        assertFalse(redacted.contains("LVG12345678901234"));
    }
}
