package com.traceguard.datasource;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

class BoundedDnsResolverTest {
    @Test
    void boundsCallerWaitEvenWhenJvmLookupIgnoresInterruptionAndKeepsWorkersFinite() throws Exception {
        CountDownLatch releaseLookup = new CountDownLatch(1);
        BoundedDnsResolver resolver = new BoundedDnsResolver(30, host -> {
            boolean released = false;
            while (!released) {
                try { released = releaseLookup.await(1, TimeUnit.SECONDS); }
                catch (InterruptedException ignored) { /* Simulate a native resolver that cannot be interrupted. */ }
            }
            return new InetAddress[]{InetAddress.getLoopbackAddress()};
        });
        long start = System.nanoTime();
        try {
            assertThrows(TimeoutException.class, () -> resolver.resolve("slow.invalid", 1000));
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 500);
            assertEquals(2, resolver.workerCount());
        } finally {
            releaseLookup.countDown();
            resolver.stopWorkers();
        }
    }
}
