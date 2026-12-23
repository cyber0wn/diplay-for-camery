package com.shilapi.xcertplay.btprobe

import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class ProbeReceiverGateTest {
    private fun deadline() = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)

    @Test fun authenticationCanFinishWhilePublicationWaitsForReceiver() {
        val receiver = CompletableFuture<Unit>()
        val authenticated = CountDownLatch(1)
        val published = AtomicBoolean(false)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val control = executor.submit {
                authenticated.countDown()
                awaitProbeReceiver(receiver, deadline()) { true }
                published.set(true)
            }
            assertTrue(authenticated.await(1, TimeUnit.SECONDS))
            assertFalse(control.isDone)
            assertFalse(published.get())
            receiver.complete(Unit)
            control.get(2, TimeUnit.SECONDS)
            assertTrue(published.get())
        } finally { executor.shutdownNow() }
    }

    @Test fun receiverFailureStopsPublicationAndPreservesCause() {
        val receiver = CompletableFuture<Unit>()
        val failure = IOException("receiver failed")
        receiver.completeExceptionally(failure)
        assertSame(failure, assertThrows(IOException::class.java) {
            awaitProbeReceiver(receiver, deadline()) { true }
            fail("must not publish")
        })
    }

    @Test fun cancelledOrClosedAttemptCannotPassEvenWithReadyReceiver() {
        val receiver = CompletableFuture.completedFuture(Unit)
        assertThrows(IllegalStateException::class.java) {
            awaitProbeReceiver(receiver, deadline()) { false }
        }
    }

    @Test fun cancellationDuringPreparationIsObservedWithoutCompletion() {
        val receiver = CompletableFuture<Unit>()
        var checks = 0
        assertThrows(IllegalStateException::class.java) {
            awaitProbeReceiver(receiver, deadline()) { ++checks < 2 }
        }
        assertFalse(receiver.isDone)
    }

    @Test fun expiredStartupCannotPublish() {
        assertThrows(IllegalStateException::class.java) {
            awaitProbeReceiver(CompletableFuture.completedFuture(Unit), System.nanoTime() - 1) { true }
        }
    }
}
