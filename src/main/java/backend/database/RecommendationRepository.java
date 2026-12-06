package backend.database;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

/** Read-only queries behind the stocking recommendations and the customer "top seller" badges. */
public class RecommendationRepository {
    /** One inventory row with its usage over the lookback window; receipts is the shop-wide receipt count there. */
    public record UsageRow(int inventoryId, String name, int stock, int minStock, long unitsUsed, boolean mapped,
            long receipts) {
    }

    /** The best seller of one category. */
    public record TopSeller(int categoryId, int itemId, String name, long quantity) {
    }

    /**
     * Every inventory item with units used in the last {@code days} days (DB clock), one set-based query. Usage is
     * defined as in ManagerRepository's stock-usage report: sum of receipt_item.quantity over the CURRENT
     * ingredient_list, any receipt status.
     */
    public List<UsageRow> loadUsage(int days) throws Exception {
        final String window = "r.receipt_timestamp >= CURRENT_TIMESTAMP - make_interval(days => ?)";
        final String sql = "SELECT i.inventory_id, i.name, i.stock, i.min_stock, COALESCE(u.used, 0) AS used, "
                + "EXISTS (SELECT 1 FROM ingredient_list x WHERE x.inventory_id = i.inventory_id) AS mapped, "
                + "(SELECT COUNT(*) FROM receipt r WHERE " + window + ") AS receipts "
                + "FROM inventory i LEFT JOIN (SELECT il.inventory_id, SUM(ri.quantity) AS used "
                + "FROM receipt r JOIN receipt_item ri ON ri.receipt_id = r.receipt_id "
                + "JOIN ingredient_list il ON il.item_id = ri.item_id WHERE " + window
                + " GROUP BY il.inventory_id) u ON u.inventory_id = i.inventory_id ORDER BY i.inventory_id";
        List<UsageRow> rows = new ArrayList<>();
        try (Connection connection = DatabaseConnection.open();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, days);
            statement.setInt(2, days);
            try (ResultSet r = statement.executeQuery()) {
                while (r.next()) {
                    rows.add(new UsageRow(r.getInt("inventory_id"), r.getString("name"), r.getInt("stock"),
                            r.getInt("min_stock"), r.getLong("used"), r.getBoolean("mapped"), r.getLong("receipts")));
                }
            }
        }
        return rows;
    }

    /**
     * Top seller per category 1..3 among items on today's menu (active and in season), by units sold in the last
     * {@code days} days; ties go to the lowest item_id. Categories with no sales are absent.
     */
    public List<TopSeller> loadTopSellers(int days) throws Exception {
        final String sql = "SELECT DISTINCT ON (i.category_id) i.category_id, i.item_id, i.name, "
                + "SUM(ri.quantity) AS sold FROM receipt_item ri JOIN receipt r ON r.receipt_id = ri.receipt_id "
                + "JOIN item i ON i.item_id = ri.item_id "
                + "WHERE i.category_id BETWEEN 1 AND 3 AND i.active = TRUE AND " + CashierRepository.AVAILABLE_TODAY
                + " AND r.receipt_timestamp >= CURRENT_TIMESTAMP - make_interval(days => ?) "
                + "GROUP BY i.category_id, i.item_id, i.name HAVING SUM(ri.quantity) > 0 "
                + "ORDER BY i.category_id, sold DESC, i.item_id";
        List<TopSeller> rows = new ArrayList<>();
        try (Connection connection = DatabaseConnection.open();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, days);
            try (ResultSet r = statement.executeQuery()) {
                while (r.next()) {
                    rows.add(new TopSeller(r.getInt("category_id"), r.getInt("item_id"), r.getString("name"),
                            r.getLong("sold")));
                }
            }
        }
        return rows;
    }
}
