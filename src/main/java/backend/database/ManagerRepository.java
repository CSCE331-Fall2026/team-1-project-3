package backend.database; 

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import backend.models.InventoryRecord;
import backend.models.ManagerData;
import backend.models.MenuRecord;
import backend.models.ReceiptRecord;
import backend.models.SalesRecord;
import backend.models.StockGraphRecord;
import backend.models.StockRecord;
import backend.models.StockUpdateResult;
import backend.models.XRecord;

/** Handles manager dashboard reads and updates in PostgreSQL. */
public final class ManagerRepository {
    public static final class GraphPoint {
        public final Number value;
        public final String label;

        public GraphPoint(Number value, String label) {
            this.value = value;
            this.label = label;
        }
    }

    /**
     * Loads the current stock records from the database.
     *
     * @return a list of StockRecord objects representing the current stock
     * @throws Exception if the database query fails
     * @author Pablo Almanza, Ashley Hoang, Sharaf Mehmood
     */
    public List<StockRecord> loadStock() throws Exception {
        try (Connection connection = DatabaseConnection.open(); Statement statement = connection.createStatement()) {
            return readStock(statement);
        }
    }

    /**
     * Reads the stock records from the database using the provided SQL statement.
     *
     * @param statement the SQL statement to execute
     * @return a list of StockRecord objects representing the current stock
     * @throws SQLException if a database access error occurs
     * @author Pablo Almanza, Ashley Hoang, Sharaf Mehmood
     */
    private static List<StockRecord> readStock(Statement statement) throws SQLException {
        List<StockRecord> stock = new ArrayList<>();
        try (ResultSet resultSet = statement.executeQuery(
                "SELECT inventory_id, name, stock, min_stock, next_shipment, shelf_life "
                        + "FROM inventory ORDER BY stock ASC, inventory_id ASC")) {
            while (resultSet.next())
                stock.add(new StockRecord(resultSet.getInt("inventory_id"), resultSet.getString("name"),
                        resultSet.getInt("stock"), resultSet.getInt("min_stock"),
                        resultSet.getString("next_shipment"), resultSet.getString("shelf_life")));
        }
        return stock;
    }

    /**
     * Adds a new inventory item to the database.
     *
     * @param inventoryId the ID of the new inventory item
     * @param name the name of the new inventory item
     * @param nutrition the nutrition information of the new inventory item
     * @param stock the initial stock level of the new inventory item
     * @param minStock the minimum stock level for the new inventory item
     * @param unitSize the unit size of the new inventory item
     * @param nextShipment the next shipment date for the new inventory item (can be null)
     * @param shelfLife the shelf life for the new inventory item (can be null)
     * @return true if the insertion was successful, false otherwise
     * @throws Exception if any database operation fails
     * @author Ashley Hoang
     */
    public boolean addInventoryItem(int inventoryId, String name, String nutrition, int stock, int minStock, float unitSize, LocalDateTime nextShipment, LocalDateTime shelfLife) throws Exception {

        try (Connection connection = DatabaseConnection.open()) {
            connection.setAutoCommit(false);
            try {
                //Insertion of new menu item
                try (PreparedStatement stmt = connection.prepareStatement(
                        "INSERT INTO inventory (inventory_id, name, nutrition, stock, min_stock, unit_size, next_shipment, shelf_life) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
                        stmt.setInt(1, inventoryId);
                        stmt.setString(2, name);
                        stmt.setString(3, nutrition);
                        stmt.setInt(4, stock);
                        stmt.setInt(5, minStock);
                        stmt.setFloat(6, unitSize);
                        stmt.setTimestamp(7,
                            nextShipment == null ? null :
                            java.sql.Timestamp.valueOf(nextShipment)
                        );
                        stmt.setTimestamp(8,
                            shelfLife == null ? null :
                            java.sql.Timestamp.valueOf(shelfLife)
                        );
                    if (stmt.executeUpdate() != 1) {
                        connection.rollback();
                        return false;
                    }
                }

                connection.commit();
                return true;
            } catch (Exception e) {
                connection.rollback();
                e.printStackTrace();
                throw e;
            }
        }
    }

    /**
     * Updates an inventory item with new details, including its ID, name, nutrition info, stock, minimum stock, unit size, next shipment date, and shelf life.
     * This method is transactional: if any part of the update fails, the entire operation is rolled back.
     *
     * @param inventoryId the current ID of the inventory item to update
     * @param newInventoryId the new ID for the inventory item
     * @param name the new name for the inventory item
     * @param nutrition the new nutrition information for the inventory item
     * @param stock the new stock level for the inventory item
     * @param minStock the new minimum stock level for the inventory item
     * @param unitSize the new unit size for the inventory item
     * @param nextShipment the new next shipment date for the inventory item (can be null)
     * @param shelfLife the new shelf life for the inventory item (can be null)
     * @return true if the update was successful, false otherwise
     * @throws Exception if any database operation fails
     * @author Ashley Hoang
     */
    private static List<Integer> loadIngredientIDs(Connection connection, int itemId) throws SQLException {
        List<Integer> ingredientIds = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT inventory_id FROM ingredient_list WHERE item_id = ? ORDER BY inventory_id")) {
            
            statement.setInt(1, itemId);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    ingredientIds.add(resultSet.getInt("inventory_id"));
                }
            }
        }

        return ingredientIds;
    }

    /**
     * Loads the current inventory records from the database.
     *
     * @return a list of InventoryRecord objects representing the current inventory
     * @throws Exception if the database query fails
     * @author Pablo Almanza, Ashley Hoang, Sharaf Mehmood
     */
    public List<InventoryRecord> loadInventory() throws Exception {
        List<InventoryRecord> inventory = new ArrayList<>();
        try (Connection connection = DatabaseConnection.open();
            PreparedStatement statement = connection.prepareStatement(
                "SELECT inventory_id, name, nutrition, stock, min_stock, next_shipment, shelf_life, unit_size "
                + "FROM inventory ORDER BY inventory_id")) {
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    inventory.add(new InventoryRecord(
                        resultSet.getInt("inventory_id"),
                        resultSet.getString("name"),
                        resultSet.getString("nutrition"),
                        resultSet.getInt("stock"),
                        resultSet.getInt("min_stock"),
                        resultSet.getString("next_shipment"),
                        resultSet.getString("shelf_life"),
                        resultSet.getFloat("unit_size")
                    ));
                }
            }
        }
        return inventory;
    }


    /**
     * Loads everything the manager dashboard shows: sales, stock, product usage, recent receipts, the active menu,
     * and today's X report up to the current time. The endpoints use the single-purpose loaders below instead.
     *
     * @return the dashboard data
     * @throws Exception if the database query fails
     * @author Pablo Almanza, Ashley Hoang, Sharaf Mehmood
     */
    public ManagerData loadDashboard() throws Exception {
        try (Connection connection = DatabaseConnection.open(); Statement statement = connection.createStatement()) {
            return new ManagerData(readSales(statement), readStock(statement), readProductsUsed(statement),
                    readRecentReceipts(statement), readMenu(statement), readXReport(statement));
        }
    }

    // #100: one query per manager endpoint instead of the six-query dashboard.

    /** Whole-period items sold, best seller first. */
    public List<SalesRecord> loadSales() throws Exception {
        try (Connection connection = DatabaseConnection.open(); Statement statement = connection.createStatement()) {
            return readSales(statement);
        }
    }

    /** Whole-period ingredient usage, most used first. See the limitation on {@link #readProductsUsed}. */
    public List<StockGraphRecord> loadProductsUsed() throws Exception {
        try (Connection connection = DatabaseConnection.open(); Statement statement = connection.createStatement()) {
            return readProductsUsed(statement);
        }
    }

    /** The 20 newest receipts' lines, newest receipt first. */
    public List<ReceiptRecord> loadRecentReceipts() throws Exception {
        try (Connection connection = DatabaseConnection.open(); Statement statement = connection.createStatement()) {
            return readRecentReceipts(statement);
        }
    }

    /** Active menu items with their ingredient IDs (two queries total, not one per item). */
    public List<MenuRecord> loadMenu() throws Exception {
        try (Connection connection = DatabaseConnection.open(); Statement statement = connection.createStatement()) {
            return readMenu(statement);
        }
    }

    private static List<SalesRecord> readSales(Statement statement) throws SQLException {
        List<SalesRecord> sales = new ArrayList<>();
        try (ResultSet resultSet = statement.executeQuery(
                "SELECT i.item_id, i.name AS itemNames, SUM(ri.quantity) AS numSold FROM receipt_item ri "
                        + "JOIN item i ON i.item_id = ri.item_id GROUP BY i.name, i.item_id ORDER BY numSold DESC")) {
            while (resultSet.next())
                sales.add(new SalesRecord(resultSet.getInt("item_id"), resultSet.getString("itemNames"),
                        resultSet.getLong("numSold")));
        }
        return sales;
    }

    // Known limitation (#104): usage is receipt_item.quantity joined to the CURRENT ingredient_list, so editing a
    // menu item's recipe rewrites what past receipts "used". The schema stores no per-sale recipe snapshot, and old
    // sales have no record of their recipe, so exact history needs a new table filled at checkout (not done here).
    // The same join is in loadStockGraph.
    private static List<StockGraphRecord> readProductsUsed(Statement statement) throws SQLException {
        List<StockGraphRecord> productsUsed = new ArrayList<>();
        try (ResultSet resultSet = statement.executeQuery(
                "SELECT i.inventory_id, i.name AS inventoryNames, SUM(ri.quantity) AS stockUsed "
                        + "FROM receipt_item ri JOIN item it ON ri.item_id = it.item_id "
                        + "JOIN ingredient_list il ON it.item_id = il.item_id "
                        + "JOIN inventory i ON il.inventory_id = i.inventory_id JOIN receipt r ON ri.receipt_id = r.receipt_id "
                        + "GROUP BY i.inventory_id, i.name ORDER BY stockUsed DESC")) {
            while (resultSet.next())
                productsUsed.add(new StockGraphRecord(resultSet.getInt("inventory_id"),
                        resultSet.getString("inventoryNames"), resultSet.getLong("stockUsed")));
        }
        return productsUsed;
    }

    private static List<ReceiptRecord> readRecentReceipts(Statement statement) throws SQLException {
        List<ReceiptRecord> receipts = new ArrayList<>();
        try (ResultSet resultSet = statement.executeQuery(
                "SELECT r.receipt_id, i.item_id, i.name AS item_name, ri.quantity, ri.price_at_sale, r.receipt_timestamp "
                        + "FROM receipt r JOIN receipt_item ri ON r.receipt_id = ri.receipt_id "
                        + "JOIN item i ON ri.item_id = i.item_id WHERE r.receipt_id IN "
                        + "(SELECT receipt_id FROM receipt ORDER BY receipt_id DESC LIMIT 20) "
                        + "ORDER BY r.receipt_id DESC, ri.receipt_item_id")) {
            while (resultSet.next())
                receipts.add(new ReceiptRecord(resultSet.getInt("receipt_id"), resultSet.getInt("item_id"),
                        resultSet.getString("item_name"), resultSet.getInt("quantity"),
                        resultSet.getBigDecimal("price_at_sale"), resultSet.getString("receipt_timestamp")));
        }
        return receipts;
    }

    private static List<MenuRecord> readMenu(Statement statement) throws SQLException {
        Map<Integer, List<Integer>> recipes = new HashMap<>();
        try (ResultSet resultSet = statement.executeQuery(
                "SELECT item_id, inventory_id FROM ingredient_list ORDER BY item_id, inventory_id")) {
            while (resultSet.next())
                recipes.computeIfAbsent(resultSet.getInt("item_id"), k -> new ArrayList<>())
                        .add(resultSet.getInt("inventory_id"));
        }
        List<MenuRecord> menu = new ArrayList<>();
        try (ResultSet resultSet = statement.executeQuery(
                "SELECT item_id, name, price, category_id, nutrition, unit_size FROM item WHERE active = TRUE ORDER BY item_id")) {
            while (resultSet.next())
                menu.add(new MenuRecord(resultSet.getInt("item_id"), resultSet.getBigDecimal("price"),
                        resultSet.getString("name"), resultSet.getInt("category_id"),
                        recipes.getOrDefault(resultSet.getInt("item_id"), List.of()),
                        resultSet.getString("nutrition"), resultSet.getString("unit_size")));
        }
        return menu;
    }

    private static List<XRecord> readXReport(Statement statement) throws SQLException {
        List<XRecord> x = new ArrayList<>();
        try (ResultSet resultSet = statement.executeQuery(
                "SELECT EXTRACT(HOUR FROM receipt_timestamp) AS hour, COUNT(*) as order_count, SUM(total_cost) AS total_sales "
                        + "FROM (SELECT r.receipt_id, r.receipt_timestamp, SUM(ri.price_at_sale) AS total_cost "
                        + "FROM receipt r JOIN receipt_item ri ON ri.receipt_id = r.receipt_id "
                        + "WHERE r.receipt_timestamp >= CURRENT_DATE AND r.receipt_timestamp <= current_timestamp "
                        + "GROUP BY r.receipt_id, r.receipt_timestamp) AS receipt "
                        + "GROUP BY EXTRACT(HOUR FROM receipt_timestamp) ORDER BY hour")) {
            while (resultSet.next())
                x.add(new XRecord(resultSet.getString("hour"), resultSet.getLong("order_count"),
                        resultSet.getDouble("total_sales")));
        }
        return x;
    }

    /**
     * Loads the sales graph data for a given date range.
     *
     * @param start the start date and time
     * @param endExclusive the end date and time (exclusive)
     * @return a list of graph points representing the sales
     * @throws Exception if the database query fails
     * @author Pablo Almanza, Ashley Hoang, Sharaf Mehmood
     */
    public List<GraphPoint> loadSalesGraph(LocalDateTime start, LocalDateTime endExclusive) throws Exception {
        List<GraphPoint> points = new ArrayList<>();
        try (Connection connection = DatabaseConnection.open();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT i.item_id, i.name AS itemNames, SUM(ri.quantity) AS numSold "
                                + "FROM receipt_item ri JOIN item i ON i.item_id = ri.item_id "
                                + "JOIN receipt r ON r.receipt_id = ri.receipt_id "
                                + "WHERE r.receipt_timestamp >= ? AND r.receipt_timestamp < ? "
                                + "GROUP BY i.name, i.item_id ORDER BY numSold DESC")) {
            statement.setObject(1, start);
            statement.setObject(2, endExclusive);
            try (ResultSet results = statement.executeQuery()) {
                while (results.next())
                    points.add(new GraphPoint(results.getInt("numSold"),
                            "#" + results.getInt("item_id") + "-" + results.getString("itemNames")));
            }
        }
        return points;
    }

    /**
     * Updates the stock of an inventory item by a specified delta.
     *
     * @param inventoryId the ID of the inventory item to update
     * @param stockDelta the amount to change the stock by (can be positive or negative)
     * @return a StockUpdateResult containing the new stock level and status flags
     * @throws Exception if the database query fails
     * @author Pablo Almanza, Ashley Hoang, Sharaf Mehmood
     */
    public StockUpdateResult updateStock(int inventoryId, int stockDelta) throws Exception {
        try (Connection connection = DatabaseConnection.open();
                PreparedStatement statement = connection.prepareStatement(
                        "UPDATE inventory SET stock = stock + ? WHERE inventory_id = ? AND stock + ? >= 0 RETURNING stock")) {
            statement.setInt(1, stockDelta);
            statement.setInt(2, inventoryId);
            statement.setInt(3, stockDelta);
            try (ResultSet results = statement.executeQuery()) {
                if (results.next())
                    return new StockUpdateResult(results.getInt("stock"), true, false);
            }
            try (PreparedStatement currentStock = connection.prepareStatement(
                    "SELECT stock FROM inventory WHERE inventory_id = ?")) {
                currentStock.setInt(1, inventoryId);
                try (ResultSet results = currentStock.executeQuery()) {
                    if (results.next())
                        return new StockUpdateResult(results.getInt("stock"), false, false);
                }
            }
            return new StockUpdateResult(null, false, true);
        }
    }

    /**
     * Loads the stock graph data for a given date range.
     *
     * @param start the start date and time
     * @param endExclusive the end date and time (exclusive)
     * @return a list of graph points representing the stock usage
     * @throws Exception if the database query fails
     * @author Pablo Almanza, Ashley Hoang, Sharaf Mehmood
     */
    public List<GraphPoint> loadStockGraph(LocalDateTime start, LocalDateTime endExclusive) throws Exception {
        List<GraphPoint> points = new ArrayList<>();
        try (Connection connection = DatabaseConnection.open();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT i.inventory_id, i.name AS inventoryNames, SUM(ri.quantity) AS stockUsed "
                                + "FROM receipt_item ri JOIN item it ON ri.item_id = it.item_id "
                                + "JOIN ingredient_list il ON it.item_id = il.item_id "
                                + "JOIN inventory i ON il.inventory_id = i.inventory_id JOIN receipt r ON ri.receipt_id = r.receipt_id "
                                + "WHERE r.receipt_timestamp >= ? AND r.receipt_timestamp < ? "
                                + "GROUP BY i.inventory_id, i.name ORDER BY stockUsed DESC")) {
            statement.setObject(1, start);
            statement.setObject(2, endExclusive);
            try (ResultSet results = statement.executeQuery()) {
                while (results.next())
                    points.add(new GraphPoint(results.getInt("stockUsed"),
                            "#" + results.getInt("inventory_id") + "-" + results.getString("inventoryNames")));
            }
        }
        return points;
    }

    /**
     * Updates the price of a menu item.
     *
     * @param itemId the ID of the menu item to update
     * @param newPrice the new price for the menu item
     * @return the updated price if successful, or null if the item was not found or the new price is invalid
     * @throws Exception if the database query fails
     * @author Pablo Almanza, Ashley Hoang, Sharaf Mehmood
     */
    public Double updatePrice(int itemId, BigDecimal newPrice) throws Exception {
        try (Connection connection = DatabaseConnection.open();
                PreparedStatement statement = connection.prepareStatement(
                        "UPDATE item SET price = ? WHERE item_id = ? AND ? >= 0 RETURNING price")) {
            statement.setBigDecimal(1, newPrice);
            statement.setInt(2, itemId);
            statement.setBigDecimal(3, newPrice);
            try (ResultSet results = statement.executeQuery()) {
                return results.next() ? results.getBigDecimal("price").doubleValue() : null;
            }
        }
    }

    /**
     * Loads today's X report: order count and sales per hour, from midnight up to the current time.
     *
     * @return one row per hour that had sales
     * @throws Exception if the database query fails
     * @author Pablo Almanza, Ashley Hoang, Sharaf Mehmood
     */
    public boolean addMenuItem(int itemId, int categoryId, String nutritionInfo,
        BigDecimal itemPrice, String size, String itemName, List<Integer> ingredientIds) throws Exception {

        try (Connection connection = DatabaseConnection.open()) {
            connection.setAutoCommit(false);
            try {
                //Insertion of new menu item
                try (PreparedStatement stmt = connection.prepareStatement(
                        "INSERT INTO item (item_id, category_id, nutrition, price, unit_size, name, active) "
                        + "VALUES (?, ?, ?, ?, ?, ?, TRUE)")) {
                    stmt.setInt(1, itemId);
                    stmt.setInt(2, categoryId);
                    stmt.setString(3, nutritionInfo);
                    stmt.setBigDecimal(4, itemPrice);
                    stmt.setString(5, size);
                    stmt.setString(6, itemName);
                    if (stmt.executeUpdate() != 1) {
                        connection.rollback();
                        return false;
                    }
                }

                //Insertion of ingredients
                if (ingredientIds != null && !ingredientIds.isEmpty()) {
                    try (PreparedStatement ingStmt = connection.prepareStatement(
                            "INSERT INTO ingredient_list (item_id, inventory_id) VALUES (?, ?)")) {
                        for (Integer invId : ingredientIds) {
                            if (invId != null) {
                                ingStmt.setInt(1, itemId);
                                ingStmt.setInt(2, invId);
                                ingStmt.addBatch();
                            }
                        }
                        ingStmt.executeBatch();
                    }
                }

                connection.commit();
                return true;
            } catch (Exception e) {
                connection.rollback();
                e.printStackTrace();
                throw e;
            }
        }
    }

    /**
     * Retrieves the list of ingredient IDs associated with a specific menu item.
     *
     * @param itemId the ID of the menu item
     * @return a list of inventory IDs representing the ingredients for the specified menu item
     * @throws Exception if the database query fails
     * @author Pablo Almanza, Ashley Hoang, Sharaf Mehmood
     */
    public List<Integer> getItemIngredients(int itemId) throws Exception {
        List<Integer> ingredientIds = new ArrayList<>();
        try (Connection conn = DatabaseConnection.open();
            PreparedStatement stmt = conn.prepareStatement(
                "SELECT inventory_id FROM ingredient_list WHERE item_id = ?")) {
            stmt.setInt(1, itemId);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    ingredientIds.add(rs.getInt("inventory_id"));
                }
            }
        }
        return ingredientIds;
    }

    /**
     * Updates a menu item with new details, including its ID, category, nutrition info, price, size, name, and ingredients.
     * This method is transactional: if any part of the update fails, the entire operation is rolled back.
     *
     * @param itemId the current ID of the menu item to update
     * @param newItemId the new ID for the menu item
     * @param categoryId the new category ID for the menu item
     * @param nutritionInfo the new nutrition information for the menu item
     * @param itemPrice the new price for the menu item
     * @param size the new size for the menu item
     * @param itemName the new name for the menu item
     * @param ingredientIds a list of inventory IDs representing the new ingredients for the menu item
     * @return true if the update was successful, false otherwise
     * @throws Exception if any database operation fails
     * @author Pablo Almanza, Ashley Hoang, Sharaf Mehmood
     */
    public boolean updateMenuItem(int itemId, int newItemId, int categoryId, String nutritionInfo,
            BigDecimal itemPrice, String size, String itemName, List<Integer> ingredientIds) throws Exception {
        
        try (Connection connection = DatabaseConnection.open()) {
            connection.setAutoCommit(false);
            try {
                // Clear the recipe before the ID changes: ingredient_list.item_id is ON UPDATE CASCADE,
                // so rows left in place would follow the item to newItemId and collide with the re-insert.
                try (PreparedStatement stmt = connection.prepareStatement(
                        "DELETE FROM ingredient_list WHERE item_id = ?")) {
                    stmt.setInt(1, itemId);
                    stmt.executeUpdate();
                }

                // Update item details
                try (PreparedStatement stmt = connection.prepareStatement(
                        "UPDATE item SET item_id = ?, category_id = ?, nutrition = ?, price = ?, unit_size = ?, name = ? "
                        + "WHERE item_id = ?")) {
                    stmt.setInt(1, newItemId);
                    stmt.setInt(2, categoryId);
                    stmt.setString(3, nutritionInfo);
                    stmt.setBigDecimal(4, itemPrice);
                    stmt.setString(5, size);
                    stmt.setString(6, itemName);
                    stmt.setInt(7, itemId);
                    if (stmt.executeUpdate() != 1) {
                        connection.rollback();
                        return false;
                    }
                }

                // Insert new ingredients
                if (ingredientIds != null && !ingredientIds.isEmpty()) {
                    try (PreparedStatement stmt = connection.prepareStatement(
                            "INSERT INTO ingredient_list (item_id, inventory_id) VALUES (?, ?)")) {
                        for (Integer invId : ingredientIds) {
                            if (invId != null) {
                                stmt.setInt(1, newItemId);
                                stmt.setInt(2, invId);
                                stmt.addBatch();
                            }
                        }
                        stmt.executeBatch();
                    }
                }

                connection.commit();
                return true;
            } catch (Exception e) {
                connection.rollback();
                e.printStackTrace();
                throw e;
            }
        }
    }

    /**
     * Marks a menu item as inactive (soft delete).
     *
     * @param itemId the ID of the menu item to remove
     * @return true if the item was successfully marked as inactive, false otherwise
     * @throws Exception if the database query fails
     * @author Pablo Almanza, Ashley Hoang, Sharaf Mehmood
     */
    public boolean removeMenuItem(int itemId) throws Exception {
        try (Connection connection = DatabaseConnection.open();
                PreparedStatement statement = connection.prepareStatement(
                        "UPDATE item SET active = FALSE WHERE item_id = ? AND active = TRUE")) {
            statement.setInt(1, itemId);
            return statement.executeUpdate() > 0;
        }
    }

    /**
     * Loads today's X report: order count and sales per hour, from midnight up to the current time.
     *
     * @return one row per hour that had sales
     * @throws Exception if the database query fails
     * @author Pablo Almanza, Ashley Hoang, Sharaf Mehmood
     */
    public List<XRecord> loadXReport() throws Exception {
        List<XRecord> records = new ArrayList<>();
        try (Connection connection = DatabaseConnection.open();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT EXTRACT(HOUR FROM receipt_timestamp) AS hour, COUNT(*) as order_count, SUM(total_cost) AS total_sales "
                                + "FROM (SELECT r.receipt_id, r.receipt_timestamp, SUM(ri.price_at_sale) AS total_cost "
                                + "FROM receipt r JOIN receipt_item ri ON ri.receipt_id = r.receipt_id "
                                + "WHERE r.receipt_timestamp >= CURRENT_DATE AND r.receipt_timestamp <= current_timestamp "
                                + "GROUP BY r.receipt_id, r.receipt_timestamp) AS receipt "
                                + "GROUP BY EXTRACT(HOUR FROM receipt_timestamp) ORDER BY hour")) {
            try (ResultSet results = statement.executeQuery()) {
                while (results.next())
                    records.add(new XRecord(results.getString("hour"), results.getLong("order_count"),
                            results.getDouble("total_sales")));
            }
        }
        return records;
    }
}
