package backend.api;

import static org.assertj.core.api.Assertions.assertThat;

import backend.api.CheckoutKeys.Attempt;
import backend.database.CashierRepository.CheckoutOutcome;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

// #97 regression: hard capacity, in-flight keys never evicted, UNCERTAIN kept longest, thread safety
class CheckoutKeysTest {
    private static Attempt running() {
        return new Attempt(null, new CompletableFuture<>());
    }

    private static Attempt finished(CheckoutOutcome outcome) {
        return new Attempt(null, CompletableFuture.completedFuture(outcome));
    }

    @Test
    void neverHoldsMoreThanItsCapacity() {
        CheckoutKeys keys = new CheckoutKeys(3);
        for (int i = 0; i < 50; i++) {
            assertThat(keys.claim("k" + i, finished(CheckoutOutcome.SUCCESS))).isNull();
            assertThat(keys.size()).isLessThanOrEqualTo(3);
        }
        assertThat(keys.size()).isEqualTo(3);
    }

    @Test
    void knownKeyReturnsTheFirstAttempt() {
        CheckoutKeys keys = new CheckoutKeys(2);
        Attempt first = running();
        assertThat(keys.claim("k", first)).isNull();
        assertThat(keys.claim("k", running())).isSameAs(first);
    }

    @Test
    void inFlightKeysAreNeverEvictedAndAFullCacheRefusesNewKeys() {
        CheckoutKeys keys = new CheckoutKeys(2);
        Attempt a = running();
        Attempt b = running();
        keys.claim("a", a);
        keys.claim("b", b);
        assertThat(keys.claim("c", running())).isSameAs(CheckoutKeys.FULL);
        assertThat(keys.claim("a", running())).isSameAs(a); // still remembered
        assertThat(keys.claim("b", running())).isSameAs(b);
        assertThat(keys.size()).isEqualTo(2);

        b.outcome().complete(CheckoutOutcome.SUCCESS);
        assertThat(keys.claim("c", running())).isNull(); // capacity recovered by evicting finished "b"
        assertThat(keys.claim("a", running())).isSameAs(a); // in-flight "a" survived
    }

    @Test
    void finishedSuccessIsEvictedBeforeAnOlderUncertainOrder() {
        CheckoutKeys keys = new CheckoutKeys(2);
        Attempt uncertain = finished(CheckoutOutcome.UNCERTAIN);
        keys.claim("uncertain", uncertain); // oldest
        keys.claim("success", finished(CheckoutOutcome.SUCCESS));
        assertThat(keys.claim("new", running())).isNull();
        assertThat(keys.claim("uncertain", running())).isSameAs(uncertain);

        // with only UNCERTAIN and in-flight entries left, the oldest UNCERTAIN goes rather than refusing
        assertThat(keys.claim("newer", running())).isNull();
        assertThat(keys.claim("uncertain", running())).isNotSameAs(uncertain);
    }

    @Test
    void releaseOnlyRemovesTheOwnersEntry() {
        CheckoutKeys keys = new CheckoutKeys(2);
        Attempt mine = running();
        keys.claim("k", mine);
        keys.release("k", running()); // someone else's attempt: ignored
        assertThat(keys.claim("k", running())).isSameAs(mine);
        keys.release("k", mine);
        assertThat(keys.size()).isZero();
    }

    @Test
    void concurrentClaimsOfOneKeyHaveExactlyOneWinnerAndCapacityHolds() throws Exception {
        CheckoutKeys keys = new CheckoutKeys(10);
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger winners = new AtomicInteger();
        try {
            List<Future<?>> tasks = new java.util.ArrayList<>();
            for (int t = 0; t < 16; t++) {
                int thread = t;
                tasks.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 200; i++) {
                        if (keys.claim("same", running()) == null)
                            winners.incrementAndGet();
                        keys.claim("t" + thread + "-" + i, finished(CheckoutOutcome.SUCCESS));
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> task : tasks)
                task.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(winners.get()).isEqualTo(1); // "same" stays in flight, so it is never evicted or reclaimed
        assertThat(keys.size()).isEqualTo(10);
    }
}
