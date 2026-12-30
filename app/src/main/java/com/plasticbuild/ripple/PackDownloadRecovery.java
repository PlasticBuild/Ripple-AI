package com.plasticbuild.ripple;

import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.TaskCompletionSource;
import com.google.mlkit.common.MlKitException;
import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Retry completed, transient SDK download failures without overlapping downloads. */
final class PackDownloadRecovery {
    private static final ScheduledThreadPoolExecutor RETRIES = new ScheduledThreadPoolExecutor(1, r -> {
        Thread thread = new Thread(r, "ripple-pack-retry");
        thread.setDaemon(true);
        return thread;
    });
    static {
        // Keep no permanent worker after an isolated failed download.
        RETRIES.setKeepAliveTime(15, TimeUnit.SECONDS);
        RETRIES.allowCoreThreadTimeOut(true);
    }
    private static final int MAX_RETRIES = 2;
    private PackDownloadRecovery() {}

    static boolean retryable(Throwable error) {
        boolean transientFailure=false;
        for (int i=0; error!=null && i<8; i++, error=error.getCause()) {
            if (error instanceof CancellationException || error instanceof InterruptedException ||
                error instanceof SecurityException || error instanceof IllegalArgumentException) return false;
            if ("No existing model file".equalsIgnoreCase(error.getMessage()) || error instanceof IOException)
                transientFailure=true;
            if (error instanceof MlKitException) {
                int code=((MlKitException)error).getErrorCode();
                if (code==MlKitException.NETWORK_ISSUE || code==MlKitException.UNAVAILABLE || code==MlKitException.INTERNAL) transientFailure=true;
                else if (code==MlKitException.NOT_ENOUGH_SPACE || code==MlKitException.PERMISSION_DENIED ||
                        code==MlKitException.INVALID_ARGUMENT || code==MlKitException.CANCELLED ||
                        code==MlKitException.RESOURCE_EXHAUSTED || code==MlKitException.MODEL_HASH_MISMATCH) return false;
            }
        }
        return transientFailure;
    }

    static Task<Void> start(Supplier<Task<Void>> factory) {
        return start(factory, () -> true);
    }
    static Task<Void> start(Supplier<Task<Void>> factory, BooleanSupplier mayRetry) {
        TaskCompletionSource<Void> result=new TaskCompletionSource<>();
        attempt(factory,mayRetry,result,0);
        return result.getTask();
    }
    private static void attempt(Supplier<Task<Void>> factory, BooleanSupplier mayRetry,
                                TaskCompletionSource<Void> result, int retries) {
        try {
            Task<Void> task=factory.get();
            task.addOnCompleteListener(Runnable::run, completed -> {
                if (completed.isSuccessful()) result.trySetResult(null);
                else if (completed.isCanceled()) result.trySetException(new CancellationException("Language download cancelled"));
                else failed(factory,mayRetry,result,retries,completed.getException());
            });
        } catch (RuntimeException error) {
            failed(factory,mayRetry,result,retries,error);
        }
    }
    private static boolean permitted(BooleanSupplier mayRetry, TaskCompletionSource<Void> result) {
        try { return mayRetry.getAsBoolean(); }
        catch (RuntimeException checkFailure) {
            result.trySetException(checkFailure);
            return false;
        }
    }
    private static void failed(Supplier<Task<Void>> factory, BooleanSupplier mayRetry,
                               TaskCompletionSource<Void> result, int retries, Exception error) {
        if (error!=null && retries<MAX_RETRIES && retryable(error) && permitted(mayRetry,result)) {
            RETRIES.schedule(() -> {
                if (permitted(mayRetry,result)) attempt(factory,mayRetry,result,retries+1);
                else result.trySetException(error);
            }, retries==0 ? 1 : 3, TimeUnit.SECONDS);
        } else result.trySetException(error!=null ? error : new IllegalStateException("Language download failed"));
    }
}

