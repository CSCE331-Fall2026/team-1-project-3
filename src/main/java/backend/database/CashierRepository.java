package backend.database;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import backend.models.KitchenOrderRecord;
import backend.models.MenuRecord;

/** Handles cashier menu reads and checkout transactions. */
public final class CashierRepository {
    public enum CheckoutOutcome {
        SUCCESS, FAILURE, UNCERTAIN,
        /** Totals break the pricing rules in {@link CheckoutPricing}; nothing was written. */
        REJECTED
    }

    /**
     * One cart line as the client sent it: a meal ({@code size} BOWL, PLATE or BIGGER_PLATE, {@code itemIds} its
     * mains and side) or a single item ({@code size} null, one item id). {@code totalCents} is the price the client
     * showed for the line; null skips the comparison.
     */
    public record CartLine(String size, int quantity, List<Integer> itemIds, Long totalCents) {
    }

    /**
     * SQL condition: the item's inclusive MM-DD window (active_from..active_to) contains {@code date}. A window with
     * active_from after active_to wraps past New Year (e.g. 11-15..01-15); the schema defaults are year-round.
     * Same rule as the seasonal check in src/sql-scripts/sql/validation.sql.
     */
    static String availableOn(String date) {
        String day = "TO_CHAR(" + date + ", 'MM-DD')";
        return "(CASE WHEN active_from <= active_to THEN " + day + " BETWEEN active_from AND active_to "
                + "ELSE " + day + " >= active_from OR " + day + " <= active_to END)";
    }

    // CURRENT_DATE is fixed per transaction, in the session time zone that also stamps receipt_timestamp.
    static final String AVAILABLE_TODAY = availableOn("CURRENT_DATE");

    public List<MenuRecord> loadMenu() throws Exception {
        final String SQL = "SELECT name, price, item_id, category_id, nutrition FROM item "
                                + "WHERE category_id BETWEEN 1 AND 3 AND active = TRUE AND " + AVAILABLE_TODAY + " "
                                + "ORDER BY category_id, item_id";

        List<MenuRecord> menu = new ArrayList<>();
        try (
                Connection connection = DatabaseConnection.open();
                PreparedStatement statement = connection.prepareStatement(SQL);
                ResultSet resultSet = statement.executeQuery();
            ) {
            while (resultSet.next()) {
                menu.add(new MenuRecord(resultSet.getInt("item_id"), resultSet.getBigDecimal("price"),
                        resultSet.getString("name"), resultSet.getInt("category_id"), resultSet.getString("nutrition")));
            }
        }
        catch (Exception e) {
            System.out.println(e);
            throw e;
        }
        return menu;
    }

    /** The best-selling item of one category. */
    public record TopSeller(int categoryId, int itemId, String name, long sold) {
    }

    /**
     * Best seller per category among items on today's menu (active and in season), by units sold on receipts up to
     * now (future-dated receipts are ignored); ties go to the lowest item_id. Categories with no sales are absent.
     * MATERIALIZED keeps the planner from re-running the sales sum once per menu item.
     */
    public List<TopSeller> loadTopSellers() throws Exception {
        final String SQL = "WITH sold AS MATERIALIZED (SELECT ri.item_id, SUM(ri.quantity) AS sold FROM receipt_item ri "
                + "JOIN receipt r ON r.receipt_id = ri.receipt_id WHERE r.receipt_timestamp <= CURRENT_TIMESTAMP "
                + "GROUP BY ri.item_id) "
                + "SELECT DISTINCT ON (i.category_id) i.category_id, i.item_id, i.name, s.sold FROM sold s "
                + "JOIN item i ON i.item_id = s.item_id "
                + "WHERE i.category_id BETWEEN 1 AND 3 AND i.active = TRUE AND " + AVAILABLE_TODAY + " AND s.sold > 0 "
                + "ORDER BY i.category_id, s.sold DESC, i.item_id";
        List<TopSeller> sellers = new ArrayList<>();
        try (Connection connection = DatabaseConnection.open();
                PreparedStatement statement = connection.prepareStatement(SQL);
                ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                sellers.add(new TopSeller(resultSet.getInt("category_id"), resultSet.getInt("item_id"),
                        resultSet.getString("name"), resultSet.getLong("sold")));
            }
        }
        return sellers;
    }

    /** Pending orders oldest first, with their items in the order they were rung up. */
    public List<KitchenOrderRecord> loadPendingOrders() throws Exception {
        final String SQL = "SELECT r.receipt_id, r.receipt_timestamp, r.status, ri.item_id, i.name, ri.quantity "
                + "FROM receipt r JOIN receipt_item ri ON ri.receipt_id = r.receipt_id "
                + "JOIN item i ON i.item_id = ri.item_id "
                + "WHERE r.status = 'PENDING' ORDER BY r.receipt_timestamp, r.receipt_id, ri.receipt_item_id";

        LinkedHashMap<Integer, KitchenOrderRecord> orders = new LinkedHashMap<>();
        try (
                Connection connection = DatabaseConnection.open();
                PreparedStatement statement = connection.prepareStatement(SQL);
                ResultSet resultSet = statement.executeQuery();
            ) {
            while (resultSet.next()) {
                int receiptId = resultSet.getInt("receipt_id");
                KitchenOrderRecord order = orders.get(receiptId);
                if (order == null) {
                    order = new KitchenOrderRecord(receiptId, resultSet.getString("receipt_timestamp"),
                            resultSet.getString("status"), new ArrayList<>());

                    orders.put(receiptId, order);
                }
                order.items().add(new KitchenOrderRecord.Line(resultSet.getInt("item_id"),
                        resultSet.getString("name"), resultSet.getInt("quantity")));
            }
        }
        return new ArrayList<>(orders.values());
    }

    /**
     * Marks a pending order completed. Touches only receipt.status: inventory was already deducted at checkout.
     * Returns true if this call completed it, false if it was already completed, null if no such order.
     */
    public Boolean completeOrder(int receiptId) throws Exception {
        try (
                Connection connection = DatabaseConnection.open();
                // The row lock makes concurrent calls serialize; only one sees status = 'PENDING'.
                PreparedStatement complete = connection.prepareStatement(
                        "UPDATE receipt SET status = 'COMPLETED' WHERE receipt_id = ? AND status = 'PENDING'");
                PreparedStatement exists = connection.prepareStatement(
                        "SELECT 1 FROM receipt WHERE receipt_id = ?");
            ) {
            complete.setInt(1, receiptId);
            if (complete.executeUpdate() == 1)
                return true;
            exists.setInt(1, receiptId);
            try (ResultSet resultSet = exists.executeQuery()) {
                return resultSet.next() ? false : null;
            }
        }
    }

    private static long toCents(BigDecimal dollars) {
        return dollars.movePointRight(2).longValueExact(); // throws on fractional cents, which fails the checkout
    }

    /**
     * Records one order atomically: prices it from the database (see {@link CheckoutPricing}), deducts inventory
     * once, and writes one receipt_item row per item_id. REJECTED (nothing written) when a line's composition or
     * client total is wrong; FAILURE when it was rolled back; UNCERTAIN when the commit or rollback itself failed.
     */
    public CheckoutOutcome checkout(int locationId, Integer userId, List<CartLine> lines) {
        Connection connection = null;
        try {
            connection = DatabaseConnection.open();
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement receipt = connection.prepareStatement(
                        "INSERT INTO receipt (location_id, user_id, receipt_timestamp) VALUES (?, ?, DATE_TRUNC('second', CURRENT_TIMESTAMP)) RETURNING receipt_id");
                        PreparedStatement itemValidation = connection.prepareStatement(
                                "SELECT i.active, i.price, i.category_id, COUNT(il.inventory_id) AS ingredient_count "
                                        + "FROM item i LEFT JOIN ingredient_list il ON il.item_id = i.item_id "
                                        + "WHERE i.item_id = ? AND " + AVAILABLE_TODAY + " GROUP BY i.active, i.price, i.category_id");
                        PreparedStatement ingredients = connection.prepareStatement(
                                "SELECT inventory_id FROM ingredient_list WHERE item_id = ? ORDER BY inventory_id FOR SHARE");
                        PreparedStatement update = connection.prepareStatement(
                                "UPDATE inventory SET stock = stock - ? WHERE inventory_id = ? AND stock >= ?");
                        PreparedStatement receiptItem = connection.prepareStatement(
                                "INSERT INTO receipt_item (receipt_id, item_id, quantity, price_at_sale) "
                                        + "SELECT ?, item_id, ?, ? FROM item "
                                        + "WHERE item_id = ? AND active = TRUE AND price = ? AND " + AVAILABLE_TODAY)) {
                    // #103: every price comes from the database, the client only sends the meal structure
                    TreeMap<Integer, CheckoutPricing.Item> items = new TreeMap<>();
                    for (CartLine line : lines) {
                        for (int itemId : line.itemIds()) {
                            if (items.containsKey(itemId))
                                continue;
                            itemValidation.setInt(1, itemId);
                            try (ResultSet results = itemValidation.executeQuery()) {
                                if (!results.next() || !results.getBoolean("active")
                                        || results.getInt("ingredient_count") == 0) {
                                    throw new SQLException("Item is unavailable or has no ingredient mapping: " + itemId);
                                }
                                items.put(itemId, new CheckoutPricing.Item(results.getInt("category_id"),
                                        toCents(results.getBigDecimal("price"))));
                            }
                        }
                    }
                    TreeMap<Integer, long[]> priced = CheckoutPricing.price(lines, items);
                    if (priced == null) {
                        connection.rollback();
                        return CheckoutOutcome.REJECTED;
                    }
                    TreeMap<Integer, Integer> checkoutCart = new TreeMap<>();
                    priced.forEach((itemId, row) -> checkoutCart.put(itemId, (int) row[0]));
                    receipt.setInt(1, locationId);
                    // AI generated, fixes from Pablo's review on PR #69, kiosk orders have no user
                    if (userId == null) {
                        receipt.setNull(2, java.sql.Types.INTEGER);
                    }
                    else {
                        receipt.setInt(2, userId);
                    }
                    int receiptId;
                    try (ResultSet results = receipt.executeQuery()) {
                        if (!results.next())
                            throw new SQLException("Unable to create receipt");
                        receiptId = results.getInt("receipt_id");
                    }
                    TreeMap<Integer, Integer> requiredInventory = new TreeMap<>();
                    for (Map.Entry<Integer, Integer> entry : checkoutCart.entrySet()) {
                        int itemId = entry.getKey();
                        int expectedIngredientCount;
                        itemValidation.setInt(1, itemId);
                        try (ResultSet results = itemValidation.executeQuery()) {
                            if (!results.next() || !results.getBoolean("active")
                                    || results.getInt("ingredient_count") == 0) {
                                throw new SQLException("Item is no longer available: " + itemId);
                            }
                            expectedIngredientCount = results.getInt("ingredient_count");
                        }
                        int mappedIngredientCount = 0;
                        ingredients.setInt(1, itemId);
                        try (ResultSet results = ingredients.executeQuery()) {
                            while (results.next()) {
                                requiredInventory.merge(results.getInt("inventory_id"), entry.getValue(), Math::addExact);
                                mappedIngredientCount++;
                            }
                        }
                        if (mappedIngredientCount != expectedIngredientCount)
                            throw new SQLException("Ingredient mapping changed for item " + itemId);
                    }
                    for (Map.Entry<Integer, Integer> entry : requiredInventory.entrySet()) {
                        update.setInt(1, entry.getValue());
                        update.setInt(2, entry.getKey());
                        update.setInt(3, entry.getValue());
                        if (update.executeUpdate() == 0)
                            throw new SQLException("Insufficient inventory for checkout");
                    }
                    for (Map.Entry<Integer, Integer> entry : checkoutCart.entrySet()) {
                        int itemId = entry.getKey();
                        BigDecimal lineTotal = BigDecimal.valueOf(priced.get(itemId)[1], 2);
                        receiptItem.setInt(1, receiptId);
                        receiptItem.setInt(2, entry.getValue());
                        receiptItem.setBigDecimal(3, lineTotal);
                        receiptItem.setInt(4, itemId);
                        receiptItem.setBigDecimal(5, BigDecimal.valueOf(items.get(itemId).priceCents(), 2));
                        if (receiptItem.executeUpdate() == 0)
                            throw new SQLException("Item price or availability changed: " + itemId);
                    }
                }
            } catch (Exception exception) {
                try {
                    connection.rollback();
                } catch (SQLException | RuntimeException rollbackException) {
                    return CheckoutOutcome.UNCERTAIN;
                }
                return CheckoutOutcome.FAILURE;
            }
            try {
                connection.commit();
                return CheckoutOutcome.SUCCESS;
            } catch (SQLException | RuntimeException commitException) {
                return CheckoutOutcome.UNCERTAIN;
            }
            // Only opening the connection reaches here, before anything is written, so it is a FAILURE
        } catch (SQLException | ClassNotFoundException | RuntimeException exception) {
            return CheckoutOutcome.FAILURE;
        } finally {
            if (connection != null) {
                try {
                    connection.close();
                } catch (SQLException ignored) {
                }
            }
        }
    }
}
