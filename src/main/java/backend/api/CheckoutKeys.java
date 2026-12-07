package backend.api;

import backend.database.CashierRepository.CartLine;
import backend.database.CashierRepository.CheckoutOutcome;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Remembers the most recent checkout keys so a retried checkout replays its first outcome instead of recording the
 * order again (#97). Thread-safe: every method locks this object.
 * <ul>
 * <li>Capacity is a hard limit. When it is reached, the oldest finished entry is evicted, preferring SUCCESS and
 * FAILURE entries over UNCERTAIN ones (an UNCERTAIN order is the one most likely to be retried). An in-flight entry
 * is never evicted, so the order it guards can't be recorded twice.</li>
 * <li>If every entry is in flight, {@link #claim} returns {@link #FULL} and the caller refuses the checkout before
 * writing anything.</li>
 * <li>shortcut: memory only. A restart, an evicted key or a second server instance forgets the key, and a retry then
 * records the order again. Upgrade to a UNIQUE receipt.checkout_key column if that becomes a real risk.</li>
 * </ul>
 */
final class CheckoutKeys {
    /** Who sent an order and what it was; a key only replays the same order for the same login. */
    record Order(Integer userId, int locationId, List<CartLine> lines) {
    }

    /** The first request seen for a key; its outcome is completed when that request finishes. */
    record Attempt(Order order, CompletableFuture<CheckoutOutcome> outcome) {
    }

    /** Returned by {@link #claim} when every slot holds an in-flight order. */
    static final Attempt FULL = new Attempt(null, new CompletableFuture<>());

    private final int capacity;
    private final Map<String, Attempt> attempts = new LinkedHashMap<>();

    /**
     * Creates an empty registry.
     *
     * @param capacity the most keys held at once, at least 1
     */
    CheckoutKeys(int capacity) {
        if (capacity < 1)
            throw new IllegalArgumentException("capacity must be at least 1");
        this.capacity = capacity;
    }

    /**
     * Registers {@code mine} as the first attempt for {@code key}.
     *
     * @return null if {@code mine} is now the first attempt, the earlier attempt if the key is already known, or
     *         {@link #FULL} if the key is new and no finished entry can be evicted
     */
    synchronized Attempt claim(String key, Attempt mine) {
        Attempt first = attempts.get(key);
        if (first != null)
            return first;
        if (attempts.size() >= capacity && !evictOne())
            return FULL;
        attempts.put(key, mine);
        return null;
    }

    /**
     * Forgets {@code key} if it still belongs to {@code mine}, so a retry after a confirmed failure is a new attempt.
     */
    synchronized void release(String key, Attempt mine) {
        attempts.remove(key, mine);
    }

    /**
     * Number of keys held.
     */
    synchronized int size() {
        return attempts.size();
    }

    /**
     * Evicts the oldest finished non-UNCERTAIN entry, or failing that the oldest UNCERTAIN one; false if every
     * entry is still in flight.
     */
    private boolean evictOne() {
        String oldestUncertain = null;
        for (Iterator<Map.Entry<String, Attempt>> it = attempts.entrySet().iterator(); it.hasNext();) {
            Map.Entry<String, Attempt> entry = it.next();
            CompletableFuture<CheckoutOutcome> outcome = entry.getValue().outcome();
            if (!outcome.isDone())
                continue;
            if (outcome.join() != CheckoutOutcome.UNCERTAIN) {
                it.remove();
                return true;
            }
            if (oldestUncertain == null)
                oldestUncertain = entry.getKey();
        }
        return oldestUncertain != null && attempts.remove(oldestUncertain) != null;
    }
}
