package com.plasticbuild.ripple;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Deadlines run on a dedicated executor that never performs Binder, native or memory queries. */
final class LocusWorkerLifetime {
    private final ScheduledExecutorService deadlines;
    private final Runnable kill;
    private final long retirementMillis;
    private final long acknowledgementMillis;
    private final AtomicBoolean retiring = new AtomicBoolean();
    private final AtomicBoolean resourcesClosed = new AtomicBoolean();
    private final AtomicBoolean killed = new AtomicBoolean();
    private boolean bound;
    private boolean started;
    private ScheduledFuture<?> idleDeadline;
    private ScheduledFuture<?> workDeadline;
    private ScheduledFuture<?> teardownDeadline;

    LocusWorkerLifetime(ScheduledExecutorService deadlines, Runnable kill,
                        long retirementMillis, long acknowledgementMillis) {
        if (deadlines == null || kill == null || retirementMillis <= 0 || acknowledgementMillis <= 0)
            throw new IllegalArgumentException("Finite worker deadlines are required");
        this.deadlines = deadlines;
        this.kill = kill;
        this.retirementMillis = retirementMillis;
        this.acknowledgementMillis = acknowledgementMillis;
    }

    synchronized void onBound(long idleMillis) {
        if (bound || idleMillis <= 0) throw new IllegalStateException("Worker binds once");
        bound = true;
        idleDeadline = scheduleKill(idleMillis);
    }

    synchronized boolean onWorkStarted(long timeoutMillis) {
        if (!bound || started || timeoutMillis <= 0 || timeoutMillis > Long.MAX_VALUE - retirementMillis)
            throw new IllegalStateException("One bounded request per worker");
        if (retiring.get() || killed.get()) return false;
        started = true;
        // Arm before cancelling the idle bound. A blocked worker/monitor cannot postpone this task.
        workDeadline = scheduleKill(timeoutMillis + retirementMillis);
        idleDeadline.cancel(false);
        return true;
    }

    synchronized void teardownStarted() {
        if (teardownDeadline == null && !resourcesClosed.get())
            teardownDeadline = scheduleKill(retirementMillis);
    }

    void requestRetirement() {
        if (retiring.compareAndSet(false, true)) {
            // Schedule before the caller attempts cancellation, sends a message or waits on native code.
            scheduleKill(retirementMillis);
        }
        if (resourcesClosed.get()) killNow();
    }

    synchronized void resourcesClosed() {
        if (!resourcesClosed.compareAndSet(false, true))
            throw new IllegalStateException("Worker resources closed twice");
        if (idleDeadline != null) idleDeadline.cancel(false);
        if (workDeadline != null) workDeadline.cancel(false);
        if (teardownDeadline != null) teardownDeadline.cancel(false);
        if (retiring.get()) killNow();
        else scheduleKill(acknowledgementMillis);
    }

    void killNow() {
        if (killed.compareAndSet(false, true)) kill.run();
    }

    private ScheduledFuture<?> scheduleKill(long delayMillis) {
        // This callback deliberately takes no monitor and invokes no application/native work.
        return deadlines.schedule(this::killNow, delayMillis, TimeUnit.MILLISECONDS);
    }
}
