package com.jaewon.foldersync.sync;

import com.jaewon.foldersync.R;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * v2.2.14: a hard time bound for ContentResolver calls into a
 * documents provider.
 *
 * ContentResolver.query/openInputStream are Binder calls into the
 * provider's process (for Drive trees, the Google Drive app). The
 * platform gives them NO timeout: a provider that is alive but
 * wedged — deadlocked, stuck in its own cache sync — blocks the
 * calling thread indefinitely. That is the 2026-12-24 failure: a
 * receive pass blocked inside a listing query before it could log
 * anything, held PassGate for the rest of the process lifetime,
 * and every later pass (auto and manual) silently went nowhere.
 *
 * {@link #withTimeout} runs the call on a throwaway daemon thread
 * and gives up after the budget: the pass then fails LOUDLY (the
 * timeout is logged like any other pass failure, the gate is
 * released, the next pass retries) instead of hanging silently.
 * The abandoned thread is a daemon and is interrupted on timeout;
 * a Binder call may not honour the interrupt, but it can no longer
 * hold the pass, the gate, or the process hostage — at worst it
 * lingers until the provider answers or its process dies.
 */
public final class ProviderIo {

    /** One provider call may take at most this long. Healthy Drive
     *  provider queries answer in milliseconds to a few seconds;
     *  a minute is generous headroom, not a target. */
    public static final long QUERY_TIMEOUT_MS = 60_000L;

    public interface Call<T> {
        T run() throws Exception;
    }

    private ProviderIo() {}

    /**
     * Runs {@code call} on a daemon worker thread and waits at most
     * {@code timeoutMs} for it. The call's own exception propagates
     * unchanged; a timeout raises IllegalStateException naming the
     * operation, so the pass log shows exactly which call wedged.
     */
    public static <T> T withTimeout(String what, long timeoutMs, Call<T> call)
            throws Exception {
        ExecutorService es = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "provider-io");
            t.setDaemon(true);
            return t;
        });
        Future<T> future = es.submit(call::run);
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new IllegalStateException(Lang.get(
                    R.string.err_provider_timeout, timeoutMs / 1000, what));
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new IllegalStateException(String.valueOf(cause));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            throw e;
        } finally {
            es.shutdownNow();
        }
    }
}
