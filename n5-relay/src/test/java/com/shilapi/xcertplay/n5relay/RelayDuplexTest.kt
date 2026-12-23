package com.shilapi.xcertplay.n5relay

import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference

class RelayDuplexTest {
    private class Link: Closeable {
        private val host=InetAddress.getByName("127.0.0.1")
        private val front=ServerSocket(0,1,host)
        val client=Socket(host,front.localPort)
        val accepted=front.accept()
        private val back=ServerSocket(0,1,host)
        val upstream=Socket(host,back.localPort)
        val remote=back.accept()
        val failure=AtomicReference<Throwable?>()
        fun start()=Thread({ try { RelayDuplex.run(accepted,upstream) } catch(t: Throwable) { failure.set(t) } },"relay-test").apply { start() }
        fun finished(thread: Thread) {
            thread.join(2500)
            assertFalse("a closed peer must release both pump threads",thread.isAlive)
            assertNull(failure.get())
        }
        init { front.close();back.close();client.soTimeout=2000;remote.soTimeout=2000 }
        override fun close() { for(s in listOf(client,accepted,upstream,remote)) runCatching { s.close() } }
    }
    @Test fun forwardsBothDirectionsAndReleasesOnEof() {
        Link().use { f ->
            val t=f.start()
            f.client.getOutputStream().write(42);assertEquals(42,f.remote.getInputStream().read())
            f.remote.getOutputStream().write(31);assertEquals(31,f.client.getInputStream().read())
            f.client.close();f.finished(t)
        }
    }
    @Test fun immediateCloseWhileWorkersStartNeverEscapesAsUncaughtSocketException() {
        val uncaught=java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val prior=Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread,error ->
            if(thread.name.startsWith("n5-relay-")) uncaught.add(error)
            else prior?.uncaughtException(thread,error)
        }
        try { repeat(40) { Link().use { f -> val t=f.start();f.client.close();f.finished(t) } } }
        finally { Thread.setDefaultUncaughtExceptionHandler(prior) }
        assertTrue("pump thread exceptions must not escape: $uncaught",uncaught.isEmpty())
    }
    @Test fun alreadyClosedSetupFailsOnCallerAndClosesPair() {
        Link().use { f ->
            f.upstream.close()
            assertThrows(IOException::class.java) { RelayDuplex.run(f.accepted,f.upstream) }
            assertTrue(f.accepted.isClosed)
        }
    }
    @Test fun remoteEofWakesClientAndBothPumps() {
        Link().use { f -> val t=f.start();f.remote.close();assertEquals(-1,f.client.getInputStream().read());f.finished(t) }
    }
}
