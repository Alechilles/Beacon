package com.alechilles.beacon.runtime.host;

import javax.annotation.Nonnull;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Beacon's own timer for periodic flushes and stats heartbeats.
 *
 * <p>The engine's shared scheduler is not part of the stable server API (Hytale 0.8 removed it), so the runtime
 * keeps one daemon thread of its own; flushes still run on their own threads. The thread stops when no work is
 * queued, so an unloaded plugin does not leave it running.</p>
 */
final class TelemetryRuntimeScheduler {
    private static final ScheduledExecutorService EXECUTOR = create();

    private TelemetryRuntimeScheduler() {
    }

    @Nonnull
    static ScheduledExecutorService shared() {
        return EXECUTOR;
    }

    @Nonnull
    private static ScheduledExecutorService create() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "Beacon-Telemetry-Scheduler");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        executor.setKeepAliveTime(30, TimeUnit.SECONDS);
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }
}
