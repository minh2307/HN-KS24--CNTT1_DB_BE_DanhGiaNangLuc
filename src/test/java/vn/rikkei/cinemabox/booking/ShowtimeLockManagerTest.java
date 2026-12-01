package vn.rikkei.cinemabox.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ShowtimeLockManagerTest {

    @Test
    void sameShowtimeExecutesMutuallyExclusiveAndCleansUpLockEntries() throws Exception {
        ShowtimeLockManager lockManager = new ShowtimeLockManager();
        AtomicInteger concurrentInCriticalSection = new AtomicInteger(0);
        AtomicInteger maxObservedConcurrency = new AtomicInteger(0);

        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Void>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < threads; i++) {
                final boolean shouldFail = (i % 4 == 0);
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    try {
                        lockManager.executeWithLock(42L, () -> {
                            int current = concurrentInCriticalSection.incrementAndGet();
                            maxObservedConcurrency.accumulateAndGet(current, Math::max);
                            try {
                                Thread.sleep(10);
                                if (shouldFail) {
                                    throw new IllegalStateException("simulated failure");
                                }
                                return null;
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new RuntimeException(e);
                            } finally {
                                concurrentInCriticalSection.decrementAndGet();
                            }
                        });
                    } catch (IllegalStateException ignored) {
                    }
                    return null;
                }));
            }
            ready.await();
            start.countDown();
            for (Future<Void> future : futures) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, maxObservedConcurrency.get());
        assertEquals(0, lockManager.activeLockCount());
    }

    @Test
    void differentShowtimesExecuteInParallel() throws Exception {
        ShowtimeLockManager lockManager = new ShowtimeLockManager();
        CountDownLatch bothInside = new CountDownLatch(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> f1 = pool.submit(() -> lockManager.executeWithLock(1L, () -> {
                bothInside.countDown();
                try {
                    return bothInside.await(2, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }));
            Future<Boolean> f2 = pool.submit(() -> lockManager.executeWithLock(2L, () -> {
                bothInside.countDown();
                try {
                    return bothInside.await(2, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }));

            assertTrue(f1.get());
            assertTrue(f2.get());
        } finally {
            pool.shutdownNow();
        }
        assertEquals(0, lockManager.activeLockCount());
    }

    @Test
    void exceptionInsideActionPropagatesAndCleansUpLock() {
        ShowtimeLockManager lockManager = new ShowtimeLockManager();
        assertThrows(RuntimeException.class, () -> lockManager.executeWithLock(99L, () -> {
            throw new RuntimeException("boom");
        }));
        assertEquals(0, lockManager.activeLockCount());
    }
}
