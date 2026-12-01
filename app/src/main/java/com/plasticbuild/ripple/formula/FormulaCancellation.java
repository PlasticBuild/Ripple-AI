package com.plasticbuild.ripple.formula;

import java.io.Closeable;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Persistent cancellation, including the gap before native RunOptions is published. */
public final class FormulaCancellation implements AutoCloseable {
    private final List<Runnable> callbacks = new ArrayList<>();
    private final ScheduledThreadPoolExecutor timer;
    private FormulaFailure.Code reason;
    private boolean closed;
    private volatile Thread timerThread;
    public FormulaCancellation(long timeoutMillis) {
        if (timeoutMillis < 1 || timeoutMillis > 1_200_000) throw new IllegalArgumentException("Finite formula deadline required");
        timer = new ScheduledThreadPoolExecutor(1, run -> {
            Thread thread = new Thread(run, "Ripple-formula-deadline");
            thread.setDaemon(true); timerThread = thread; return thread;
        });
        timer.setRemoveOnCancelPolicy(true);
        timer.schedule(() -> stop(FormulaFailure.Code.TIMEOUT), timeoutMillis, TimeUnit.MILLISECONDS);
    }
    public void cancel() { stop(FormulaFailure.Code.CANCELLED); }
    private void stop(FormulaFailure.Code value) {
        List<Runnable> ready;
        synchronized (this) {
            if (closed || reason != null) return;
            reason = value; ready = new ArrayList<>(callbacks); callbacks.clear();
        }
        for (Runnable callback : ready) callback.run();
    }
    public synchronized boolean isCancelled() { return reason != null; }
    public synchronized void check() throws FormulaFailure {
        if (reason != null) throw new FormulaFailure(reason);
        if (closed) throw new FormulaFailure(FormulaFailure.Code.CANCELLED);
    }
    public Closeable onCancel(Runnable callback) {
        boolean now;
        synchronized (this) {
            now = reason != null || closed;
            if (!now) callbacks.add(callback);
        }
        if (now) callback.run();
        return () -> { synchronized (FormulaCancellation.this) { callbacks.remove(callback); } };
    }
    /** Call only after owned work has returned; this does not pretend to join native work. */
    @Override public void close() throws FormulaFailure {
        synchronized (this) { closed = true; callbacks.clear(); }
        timer.shutdownNow();
        if (Thread.currentThread() != timerThread) try {
            if (!timer.awaitTermination(5, TimeUnit.SECONDS)) throw new FormulaFailure(FormulaFailure.Code.RUNTIME);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); throw new FormulaFailure(FormulaFailure.Code.CANCELLED, interrupted);
        }
    }
}
