package com.traceguard.datasource;

import java.net.InetAddress;
import java.net.Socket;
import java.io.IOException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Carries one request's already-authorized address into Connector/J's synchronous socket factory. */
final class PinnedAddressContext implements AutoCloseable {
    private static final ThreadLocal<PinnedAddressContext> CURRENT = new ThreadLocal<>();
    private static final ScheduledThreadPoolExecutor DEADLINE = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "traceguard-connection-deadline");
        thread.setDaemon(true);
        return thread;
    });
    static { DEADLINE.setRemoveOnCancelPolicy(true); }
    final String host;
    final int port;
    final InetAddress address;
    private final AtomicReference<Socket> socket = new AtomicReference<>();
    private final AtomicBoolean timedOut = new AtomicBoolean();
    private final ScheduledFuture<?> timeoutTask;

    private PinnedAddressContext(String host, int port, InetAddress address, long timeoutMs) {
        this.host = host; this.port = port; this.address = address;
        this.timeoutTask = DEADLINE.schedule(this::abort, timeoutMs, TimeUnit.MILLISECONDS);
    }

    static PinnedAddressContext install(String host, int port, InetAddress address, long timeoutMs) {
        if (CURRENT.get() != null) throw new IllegalStateException("Nested target connection is not supported");
        PinnedAddressContext context = new PinnedAddressContext(host, port, address, timeoutMs);
        CURRENT.set(context);
        return context;
    }

    static PinnedAddressContext current(String host, int port) {
        PinnedAddressContext context = CURRENT.get();
        if (context == null || !context.host.equals(host) || context.port != port)
            throw new IllegalStateException("Pinned target address is unavailable");
        return context;
    }

    void register(Socket activeSocket) throws IOException {
        socket.set(activeSocket);
        if (timedOut.get()) activeSocket.close();
    }

    boolean timedOut() { return timedOut.get(); }

    private void abort() {
        timedOut.set(true);
        Socket active = socket.get();
        if (active != null) {
            try { active.close(); } catch (IOException ignored) { }
        }
    }

    @Override public void close() {
        timeoutTask.cancel(false);
        CURRENT.remove();
    }
}
