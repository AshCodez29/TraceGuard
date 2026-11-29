package com.traceguard.datasource;

import jakarta.annotation.PreDestroy;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Bounds DNS waiters and worker count. JVM resolver calls may ignore interruption; see class notes. */
@Component
public class BoundedDnsResolver implements TargetAddressResolver {
    private final Duration timeout;
    private final ThreadPoolExecutor workers;
    private final Lookup lookup;

    @Autowired
    public BoundedDnsResolver(@Value("${traceguard.target-dns-timeout-ms:2000}") long timeoutMs) {
        this(timeoutMs, InetAddress::getAllByName);
    }

    BoundedDnsResolver(long timeoutMs, Lookup lookup) {
        if (timeoutMs < 1) throw new IllegalArgumentException("DNS timeout must be positive");
        this.timeout = Duration.ofMillis(timeoutMs);
        this.lookup = lookup;
        AtomicInteger ids = new AtomicInteger();
        ThreadFactory threads = task -> {
            Thread thread = new Thread(task, "traceguard-target-dns-" + ids.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        this.workers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(8), threads, new ThreadPoolExecutor.AbortPolicy());
    }

    @Override
    public InetAddress[] resolve(String host, long remainingTimeoutMs) throws UnknownHostException, TimeoutException {
        long waitMs = Math.min(timeout.toMillis(), remainingTimeoutMs);
        if (waitMs <= 0) throw new TimeoutException("Validation deadline expired");
        final Future<InetAddress[]> future;
        try {
            future = workers.submit(() -> lookup.resolve(host));
        } catch (java.util.concurrent.RejectedExecutionException full) {
            throw new TimeoutException("DNS resolver capacity is exhausted");
        }
        try {
            return future.get(waitMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeoutException) {
            future.cancel(true);
            throw timeoutException;
        } catch (InterruptedException interrupted) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new TimeoutException("DNS resolution was interrupted");
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof UnknownHostException unknown) throw unknown;
            throw new UnknownHostException("Target hostname could not be resolved");
        }
    }

    @PreDestroy
    void stopWorkers() { workers.shutdownNow(); }
    int workerCount() { return workers.getMaximumPoolSize(); }

    @FunctionalInterface
    interface Lookup { InetAddress[] resolve(String host) throws UnknownHostException; }
}
