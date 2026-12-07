package backend.database;

import static org.assertj.core.api.Assertions.assertThat;

import backend.database.CashierRepository.CartLine;
import backend.database.CheckoutPricing.Item;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

// #103 / #41 regression tests for server-side checkout pricing
class CheckoutPricingTest {
    private static Item main(long price) {
        return new Item(CheckoutPricing.MAIN, price);
    }

    private static Item side(long price) {
        return new Item(CheckoutPricing.SIDE, price);
    }

    private static final Item DRINK = new Item(CheckoutPricing.DRINK, 210);

    @Test
    void mealUnitPricesMatchClientMealLine() {
        // HALF_UP(list x (1 - discount)), same numbers client/src/lib.js mealLine produces
        assertThat(CheckoutPricing.unitPrice("BOWL", List.of(main(830), side(440)))).isEqualTo(774);
        assertThat(CheckoutPricing.unitPrice("PLATE", List.of(main(830), main(950), side(440)))).isEqualTo(1003);
        assertThat(CheckoutPricing.unitPrice("BIGGER_PLATE", List.of(main(830), main(950), main(1100), side(440))))
                .isEqualTo(1275);
        assertThat(CheckoutPricing.unitPrice(null, List.of(DRINK))).isEqualTo(210);
        assertThat(CheckoutPricing.unitPrice(null, List.of(main(830)))).isEqualTo(830);
        assertThat(CheckoutPricing.unitPrice(null, List.of(side(440)))).isEqualTo(440);
    }

    @Test
    void wrongCompositionIsInvalid() {
        assertThat(CheckoutPricing.unitPrice("BOWL", List.of(main(830), main(830), side(440)))).isEqualTo(-1);
        assertThat(CheckoutPricing.unitPrice("BOWL", List.of(main(830)))).isEqualTo(-1);
        assertThat(CheckoutPricing.unitPrice("PLATE", List.of(main(830), side(440), side(440)))).isEqualTo(-1);
        assertThat(CheckoutPricing.unitPrice("BOWL", List.of(main(830), DRINK))).isEqualTo(-1);
        assertThat(CheckoutPricing.unitPrice("FAMILY", List.of(main(830), side(440)))).isEqualTo(-1);
        assertThat(CheckoutPricing.unitPrice(null, List.of(main(830), side(440)))).isEqualTo(-1);
        assertThat(CheckoutPricing.unitPrice(null, List.of(new Item(4, 100)))).isEqualTo(-1);
    }

    @Test
    void issue41ExamplesHaveNoNegativeLine() {
        // Bowl: $2.00 main + $4.65 side. The discount (2.60) is more than the main, so it must reach the side too.
        List<Item> bowl = List.of(main(200), side(465));
        long bowlUnit = CheckoutPricing.unitPrice("BOWL", bowl);
        assertThat(bowlUnit).isEqualTo(405);
        assertThat(CheckoutPricing.allocate(bowlUnit, bowl)).containsExactly(122, 283);
        List<Item> plate = List.of(main(200), main(1380), side(465));
        long plateUnit = CheckoutPricing.unitPrice("PLATE", plate);
        assertThat(plateUnit).isEqualTo(924);
        assertThat(CheckoutPricing.allocate(plateUnit, plate)).containsExactly(90, 624, 210);
    }

    @Test
    void allocationIsExactAndNeverNegative() {
        Random random = new Random(41);
        String[] sizes = { "BOWL", "PLATE", "BIGGER_PLATE" };
        for (int round = 0; round < 20_000; round++) {
            int mains = 1 + random.nextInt(3);
            List<Item> components = new ArrayList<>();
            for (int i = 0; i < mains; i++)
                components.add(main(random.nextInt(4) == 0 ? random.nextInt(3) : random.nextInt(5000)));
            components.add(side(random.nextInt(4) == 0 ? random.nextInt(3) : random.nextInt(5000)));
            long unit = CheckoutPricing.unitPrice(sizes[mains - 1], components);
            long[] parts = CheckoutPricing.allocate(unit, components);
            long sum = 0;
            for (int i = 0; i < parts.length; i++) {
                assertThat(parts[i]).isBetween(0L, components.get(i).priceCents());
                sum += parts[i];
            }
            assertThat(sum).isEqualTo(unit);
        }
    }

    @Test
    void priceAggregatesPerItemAndChecksClientTotals() {
        Map<Integer, Item> items = Map.of(10, main(830), 20, side(440), 30, DRINK);
        // 2x Plate(10, 10, 20) + drink: item 10 appears twice per meal
        TreeMap<Integer, long[]> rows = CheckoutPricing.price(List.of(
                new CartLine("PLATE", 2, List.of(10, 10, 20), 1896L),
                new CartLine(null, 1, List.of(30), null)), items);
        assertThat(rows.get(10)).containsExactly(4, 1500);
        assertThat(rows.get(20)).containsExactly(2, 396);
        assertThat(rows.get(30)).containsExactly(1, 210);
        assertThat(CheckoutPricing.price(List.of(new CartLine("PLATE", 2, List.of(10, 10, 20), 1895L)), items))
                .isNull();
        assertThat(CheckoutPricing.price(List.of(new CartLine(null, 1, List.of(30), 0L)), items)).isNull();
    }

    @Test
    void overflowAndOutOfRangeTotalsAreInvalid() {
        Map<Integer, Item> items = Map.of(1, main(9_999_999_999L), 2, side(9_999_999_999L), 30, DRINK);
        assertThat(CheckoutPricing.price(List.of(new CartLine(null, Integer.MAX_VALUE, List.of(30), null)), items))
                .isNull();
        assertThat(CheckoutPricing.price(List.of(new CartLine("BOWL", Integer.MAX_VALUE, List.of(1, 2), null)),
                items)).isNull();
        assertThat(CheckoutPricing.price(List.of(new CartLine(null, 0, List.of(30), null)), items)).isNull();
    }

    // Client formula equivalence and overflow edges

    @Test
    void unitPriceEqualsBigDecimalHalfUpForEverySize() {
        Random random = new Random(103);
        String[] sizes = { "BOWL", "PLATE", "BIGGER_PLATE" };
        String[] discounts = { "0.39068", "0.54839", "0.61598" };
        for (int round = 0; round < 20_000; round++) {
            int mains = 1 + random.nextInt(3);
            List<Item> components = new ArrayList<>();
            long list = 0;
            for (int i = 0; i <= mains; i++) {
                long price = random.nextInt(3) == 0 ? random.nextInt(10) : random.nextInt(100_000);
                components.add(i < mains ? main(price) : side(price));
                list += price;
            }
            long expected = BigDecimal.valueOf(list)
                    .multiply(BigDecimal.ONE.subtract(new BigDecimal(discounts[mains - 1])))
                    .setScale(0, RoundingMode.HALF_UP).longValueExact();
            assertThat(CheckoutPricing.unitPrice(sizes[mains - 1], components)).isEqualTo(expected);
        }
    }

    @Test
    void zeroPriceComponentsGetNothingAndAllZeroIsFine() {
        List<Item> meal = List.of(main(0), main(0), main(900), side(0));
        long unit = CheckoutPricing.unitPrice("BIGGER_PLATE", meal);
        assertThat(CheckoutPricing.allocate(unit, meal)).containsExactly(0, 0, unit, 0);
        List<Item> free = List.of(main(0), side(0));
        assertThat(CheckoutPricing.allocate(CheckoutPricing.unitPrice("BOWL", free), free)).containsExactly(0, 0);
    }

    @Test
    void quantityAcrossLinesPastIntIsInvalid() {
        Map<Integer, Item> items = Map.of(1, main(0));
        CartLine huge = new CartLine(null, Integer.MAX_VALUE, List.of(1), null);
        assertThat(CheckoutPricing.price(List.of(huge), items)).isNotNull();
        assertThat(CheckoutPricing.price(List.of(huge, new CartLine(null, 1, List.of(1), null)), items)).isNull();
    }

    @Test
    void hugePricesAreRejectedNotWrapped() {
        // discount x price overflows long in allocate; the cart is refused instead of storing wrapped numbers
        Map<Integer, Item> items = Map.of(1, main(9_999_999_999L), 2, side(9_999_999_999L));
        assertThat(CheckoutPricing.price(List.of(new CartLine("BOWL", 1, List.of(1, 2), null)), items)).isNull();
    }
}
