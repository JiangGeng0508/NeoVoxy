package me.cortex.voxy.common.thread;

import me.cortex.voxy.common.util.Pair;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.ref.Reference;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class ThreadFailureCleanupTest {
    @Test void factoryFailureReleasesCounterAndLockAndCanRetry() throws Exception {
        var attempts = new AtomicInteger();
        var errors = new AtomicInteger();
        var ran = new AtomicInteger();
        var executor = new PerThreadContextExecutor(() -> {
            if (attempts.getAndIncrement() == 0) throw new IllegalStateException("factory");
            return new Pair<>(ran::incrementAndGet, () -> {});
        }, e -> errors.incrementAndGet());
        assertTrue(executor.run());
        assertTrue(executor.run());
        assertEquals(1, errors.get());
        assertEquals(1, ran.get());
        onOtherThread(executor::shutdown);
        assertTrue(executor.isFreed());
    }

    @Test void factoryErrorTaskErrorAndThrowingHandlerStillAllowShutdown() throws Exception {
        for (int failureSite = 0; failureSite < 3; failureSite++) {
            int site = failureSite;
            var failure = new AssertionError("site " + site);
            var executor = new PerThreadContextExecutor(() -> {
                if (site == 0) throw failure;
                return new Pair<>(() -> {
                    if (site == 1) throw failure;
                    throw new IllegalArgumentException("task");
                }, () -> {});
            }, e -> { throw failure; });
            assertSame(failure, assertThrows(AssertionError.class, executor::run));
            onOtherThread(executor::shutdown);
            assertTrue(executor.isFreed());
        }
    }

    @Test void everyContextIsCleanedAndFailuresAreSuppressed() throws Exception {
        var cleaned = new AtomicInteger();
        var executor = new PerThreadContextExecutor(() -> new Pair<>(() -> {}, () -> {
            cleaned.incrementAndGet();
            throw new AssertionError("cleanup");
        }));
        var threads = new ArrayList<Thread>();
        var hold = new CountDownLatch(1);
        var ready = new CountDownLatch(3);
        for (int i = 0; i < 3; i++) {
            var thread = new Thread(() -> { executor.run(); ready.countDown(); await(hold); });
            thread.setDaemon(true);
            threads.add(thread);
            thread.start();
        }
        try {
            assertTrue(ready.await(3, TimeUnit.SECONDS));
            var failure = assertThrows(AssertionError.class, executor::shutdown);
            assertEquals(3, cleaned.get());
            assertEquals(2, failure.getSuppressed().length);
            assertTrue(executor.isFreed());
        } finally {
            hold.countDown();
            for (var thread : threads) thread.join(1000);
        }
    }

    @Test void failedJobsAndCleanupSettleConsumedAndQueuedPermits() throws Exception {
        var manager = new ServiceManager(n -> {});
        var failure = new AssertionError("work");
        var service = manager.createService(() -> new Pair<>(() -> { throw failure; },
                () -> { throw new IllegalStateException("cleanup"); }), 4);
        service.execute();
        assertSame(failure, assertThrows(AssertionError.class, manager::tryRunAJob));
        assertEquals(1, manager.tryRunAJob(), "failed invocation has consumed its global permit");
        service.execute(); service.execute();
        assertThrows(IllegalStateException.class, service::shutdown);
        assertEquals(0, service.numJobs());
        assertFalse(service.isLive());
        onOtherThread(manager::shutdown);
    }

    @Test void interruptedShutdownWaitsForWorkThenDrainsAndPreservesInterrupt() throws Exception {
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var cleaned = new AtomicInteger();
        var manager = new ServiceManager(n -> {});
        var service = manager.createService(() -> new Pair<>(() -> {
            entered.countDown(); await(finish);
            assertEquals(0, cleaned.get());
        }, cleaned::incrementAndGet), 1);
        service.execute(); service.execute(); service.execute();
        var work = new FutureTask<>(manager::tryRunAJob);
        var worker = daemon(work);
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        var stopped = new FutureTask<>(() -> {
            Thread.currentThread().interrupt();
            assertEquals(2, service.shutdown());
            assertTrue(Thread.currentThread().isInterrupted());
            return null;
        });
        daemon(stopped);
        try {
            while (service.isLive()) Thread.onSpinWait();
            assertFalse(stopped.isDone());
        } finally { finish.countDown(); }
        work.get(3, TimeUnit.SECONDS);
        stopped.get(3, TimeUnit.SECONDS);
        worker.join(1000);
        assertEquals(1, cleaned.get());
        manager.shutdown();
    }

    @Test void weakCleanupFailureDoesNotOrphanOtherQueuedValues() throws Exception {
        var cleaned = new AtomicInteger();
        var map = new WeakConcurrentCleanableHashMap<LongSupplier, Integer>(v -> {
            cleaned.incrementAndGet();
            throw new IllegalStateException("value " + v);
        });
        LongSupplier first = () -> 1, second = () -> 2;
        map.computeIfAbsent(first, () -> 1);
        map.computeIfAbsent(second, () -> 2);
        var field = WeakConcurrentCleanableHashMap.class.getDeclaredField("k2i");
        field.setAccessible(true);
        for (var key : ((Map<?, ?>) field.get(map)).keySet()) ((Reference<?>) key).enqueue();
        var failure = assertThrows(IllegalStateException.class, map::cleanup);
        assertEquals(1, failure.getSuppressed().length);
        assertEquals(2, cleaned.get());
        assertEquals(0, map.size());
        assertTrue(map.clear().isEmpty());
        Reference.reachabilityFence(first);
        Reference.reachabilityFence(second);
    }

    @Test void failedDedicatedWorkerDoesNotBlockPoolShutdown() throws Exception {
        var pool = new UnifiedServiceThreadPool();
        var service = pool.serviceManager.createServiceNoCleanup(() -> () -> {
            throw new AssertionError("dedicated worker failure");
        }, 1);
        var failed = new CountDownLatch(1);
        var field = UnifiedServiceThreadPool.class.getDeclaredField("threads");
        field.setAccessible(true);
        pool.setNumThreads(1);
        var threads = (java.util.List<?>) field.get(pool);
        synchronized (threads) {
            ((Thread) threads.getFirst()).setUncaughtExceptionHandler((thread, error) -> failed.countDown());
        }
        service.execute();
        assertTrue(failed.await(3, TimeUnit.SECONDS));
        service.shutdown();
        onOtherThread(pool::shutdown);
    }

    private static void onOtherThread(Runnable action) throws Exception {
        var result = new FutureTask<>(action, null);
        daemon(result);
        result.get(3, TimeUnit.SECONDS);
    }

    private static Thread daemon(Runnable action) {
        var thread = new Thread(action);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException e) { throw new AssertionError(e); }
    }
}
