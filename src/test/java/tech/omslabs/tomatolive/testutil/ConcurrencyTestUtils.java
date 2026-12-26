package tech.omslabs.tomatolive.testutil;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Reusable synchronization harness ensuring concurrent integration test tasks genuinely overlap
 * and terminate within bounded timeouts.
 */
public final class ConcurrencyTestUtils {

    private ConcurrencyTestUtils() {
    }

    public static <T> List<T> runConcurrently(int participants, long timeoutSeconds, Callable<T> task)
            throws InterruptedException, ExecutionException, TimeoutException {
        if (participants <= 0) {
            throw new IllegalArgumentException("participants must be positive");
        }
        List<Callable<T>> tasks = new ArrayList<>(participants);
        for (int i = 0; i < participants; i++) {
            tasks.add(task);
        }
        return runConcurrently(tasks, timeoutSeconds);
    }

    public static <T> List<T> runConcurrently(List<Callable<T>> tasks, long timeoutSeconds)
            throws InterruptedException, ExecutionException, TimeoutException {
        int count = tasks.size();
        CountDownLatch ready = new CountDownLatch(count);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<T>> futures = new ArrayList<>(count);
        try (ExecutorService pool = Executors.newFixedThreadPool(Math.min(count, 32))) {
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(timeoutSeconds, TimeUnit.SECONDS)) {
                        throw new TimeoutException("Timed out waiting for concurrent start gate");
                    }
                    return task.call();
                }));
            }
            if (!ready.await(timeoutSeconds, TimeUnit.SECONDS)) {
                throw new TimeoutException("Timed out waiting for concurrent participants to become ready");
            }
            start.countDown();

            List<T> results = new ArrayList<>(count);
            long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
            for (Future<T> future : futures) {
                long remainingNanos = Math.max(1L, deadlineNanos - System.nanoTime());
                results.add(future.get(remainingNanos, TimeUnit.NANOSECONDS));
            }
            return results;
        }
    }

    public static <T> List<T> runWithBarrier(int participants, long timeoutSeconds, Callable<T> task)
            throws InterruptedException, ExecutionException, TimeoutException {
        CyclicBarrier barrier = new CyclicBarrier(participants);
        List<Future<T>> futures = new ArrayList<>(participants);
        try (ExecutorService pool = Executors.newFixedThreadPool(Math.min(participants, 32))) {
            for (int i = 0; i < participants; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(timeoutSeconds, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
            List<T> results = new ArrayList<>(participants);
            long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
            for (Future<T> future : futures) {
                long remainingNanos = Math.max(1L, deadlineNanos - System.nanoTime());
                results.add(future.get(remainingNanos, TimeUnit.NANOSECONDS));
            }
            return results;
        }
    }
}
