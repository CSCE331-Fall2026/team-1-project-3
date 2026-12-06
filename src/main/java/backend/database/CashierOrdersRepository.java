package backend.database;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/** Read-only recent order history for the cashier screen. */
public final class CashierOrdersRepository {
    /** One line of a past order; lineTotalCents is the complete line total (price_at_sale). */
    public record Line(int itemId, String name, int quantity, long lineTotalCents) {
    }

    /** A past order, its lines in the order they were rung up. */
    public record Order(int orderId, String timestamp, String status, long totalCents, List<Line> items) {
    }

    /**
     * The newest receipts with their lines, newest first.
     *
     * @param limit      how many receipts to return; the caller validates 1..100
     * @param locationId only this location's receipts, or null for all
     * @return one entry per receipt
     * @throws Exception if the database query fails
     */
    public List<Order> loadRecent(int limit, Integer locationId) throws Exception {
        String where = locationId == null ? "" : "WHERE location_id = ? ";
        final String sql = "SELECT r.receipt_id, r.receipt_timestamp, r.status::text AS status, ri.item_id, i.name, "
                + "ri.quantity, ROUND(ri.price_at_sale * 100)::bigint AS line_cents "
                + "FROM (SELECT receipt_id, receipt_timestamp, status FROM receipt " + where
                + "ORDER BY receipt_timestamp DESC, receipt_id DESC LIMIT ?) r "
                + "JOIN receipt_item ri ON ri.receipt_id = r.receipt_id JOIN item i ON i.item_id = ri.item_id "
                + "ORDER BY r.receipt_timestamp DESC, r.receipt_id DESC, ri.receipt_item_id";

        LinkedHashMap<Integer, Order> orders = new LinkedHashMap<>();
        try (Connection connection = DatabaseConnection.open();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            int next = 1;
            if (locationId != null) statement.setInt(next++, locationId);
            statement.setInt(next, limit);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    int id = rs.getInt("receipt_id");
                    Order order = orders.get(id);
                    if (order == null) {
                        order = new Order(id, rs.getString("receipt_timestamp"), rs.getString("status"), 0,
                                new ArrayList<>());
                        orders.put(id, order);
                    }
                    order.items().add(new Line(rs.getInt("item_id"), rs.getString("name"), rs.getInt("quantity"),
                            rs.getLong("line_cents")));
                }
            }
        }
        List<Order> result = new ArrayList<>();
        for (Order o : orders.values())
            result.add(new Order(o.orderId(), o.timestamp(), o.status(),
                    o.items().stream().mapToLong(Line::lineTotalCents).sum(), o.items()));
        return result;
    }
}
