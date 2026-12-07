package backend.database;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import backend.database.CashierRepository.CartLine;

/**
 * Server-authoritative checkout pricing (#103, #41). The client sends the cart's meal structure; every price here
 * comes from the database. A meal costs HALF_UP(list x (1 - discount)) with the discounts of MEAL_SIZES in
 * client/src/lib.js, a single item costs its list price. Receipt rows stay one per item_id, so each meal's discount
 * is spread over its components (see {@link #allocate}).
 */
final class CheckoutPricing {
    static final int MAIN = 1;
    static final int SIDE = 2;
    static final int DRINK = 3;
    /** Database price limit, $99,999,999.99. */
    static final long MAX_CENTS = 9_999_999_999L;
    private static final long SCALE = 100_000;

    /** Mains per meal and discount scaled by 1e5, same as MEAL_SIZES in client/src/lib.js. */
    private static final Map<String, long[]> MEAL_SIZES = Map.of(
            "BOWL", new long[] { 1, 39_068 },
            "PLATE", new long[] { 2, 54_839 },
            "BIGGER_PLATE", new long[] { 3, 61_598 });

    /** An item as the database prices it. */
    record Item(int categoryId, long priceCents) {
    }

    private CheckoutPricing() {
    }

    /**
     * Unit price of one meal or single item, or -1 if the composition is invalid: a single is exactly one main,
     * side or drink; a meal is exactly its size's number of mains plus one side.
     */
    static long unitPrice(String size, List<Item> components) {
        long list = 0;
        for (Item item : components)
            list = Math.addExact(list, item.priceCents());
        if (size == null) {
            int category = components.size() == 1 ? components.get(0).categoryId() : 0;
            return category >= MAIN && category <= DRINK ? list : -1;
        }
        long[] meal = MEAL_SIZES.get(size);
        if (meal == null)
            return -1;
        long mains = components.stream().filter(i -> i.categoryId() == MAIN).count();
        long sides = components.stream().filter(i -> i.categoryId() == SIDE).count();
        if (mains != meal[0] || sides != 1 || components.size() != mains + 1)
            return -1;
        return Math.addExact(Math.multiplyExact(list, SCALE - meal[1]), SCALE / 2) / SCALE; // HALF_UP, list >= 0
    }

    // #41: the discount is split over every component, side included, in proportion to list price
    // (largest remainder, ties to the earlier component). A share is at most ceil(discount x price / list) <= price
    // since discount < list, and a zero-price component never gets a cent, so no line goes negative.
    /**
     * Splits {@code unit} over the components so the parts sum to it exactly and none is negative (#41).
     */
    static long[] allocate(long unit, List<Item> components) {
        int n = components.size();
        long list = 0;
        for (Item item : components)
            list = Math.addExact(list, item.priceCents());
        long discount = list - unit;
        long[] parts = new long[n];
        if (discount == 0 || list == 0) {
            for (int i = 0; i < n; i++)
                parts[i] = components.get(i).priceCents();
            return parts;
        }
        long[] remainders = new long[n];
        long left = discount;
        for (int i = 0; i < n; i++) {
            long weighted = Math.multiplyExact(discount, components.get(i).priceCents());
            long share = weighted / list;
            remainders[i] = weighted % list;
            parts[i] = components.get(i).priceCents() - share;
            left -= share;
        }
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++)
            order[i] = i;
        Arrays.sort(order, (a, b) -> Long.compare(remainders[b], remainders[a])); // stable, so ties keep index order
        for (int k = 0; k < left; k++)
            parts[order[k]]--;
        return parts;
    }

    /**
     * Prices the whole cart: item_id -> {quantity, line total cents} for the receipt_item rows, or null if a line
     * has an invalid composition, its client total differs from the server price, or a total is out of range.
     */
    static TreeMap<Integer, long[]> price(List<CartLine> lines, Map<Integer, Item> items) {
        TreeMap<Integer, long[]> receipt = new TreeMap<>();
        try {
            for (CartLine line : lines) {
                List<Item> components = line.itemIds().stream().map(items::get).toList();
                long unit = unitPrice(line.size(), components);
                if (unit < 0 || line.quantity() < 1)
                    return null;
                long total = Math.multiplyExact(unit, (long) line.quantity());
                if (total > MAX_CENTS || (line.totalCents() != null && line.totalCents() != total))
                    return null;
                long[] parts = allocate(unit, components);
                for (int i = 0; i < parts.length; i++) {
                    long[] row = receipt.computeIfAbsent(line.itemIds().get(i), id -> new long[2]);
                    row[0] = Math.toIntExact(Math.addExact(row[0], line.quantity()));
                    row[1] = Math.addExact(row[1], Math.multiplyExact(parts[i], (long) line.quantity()));
                    if (row[1] > MAX_CENTS)
                        return null;
                }
            }
        } catch (ArithmeticException overflow) {
            return null;
        }
        return receipt;
    }
}
