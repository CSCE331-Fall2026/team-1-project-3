package backend.api;

import backend.models.KitchenOrderRecord;
import backend.models.MenuRecord;
import backend.models.ReceiptRecord;
import backend.models.StockRecord;
import backend.models.XRecord;

/** JSON shapes shared by the controllers. Field names are the contract with the React client. */
public final class Dtos {
    private Dtos() {
    }

    // ---- responses ----
    /** The cashier's view of a menu item: the fields the client needs to display and ring up. 
     * @param itemId the unique identifier for the menu item
     * @param name the name of the menu item
     * @param priceCents the price of the menu item in cents
     * @param categoryId the unique identifier for the category of the menu item
     * @param nutrition the nutritional information of the menu item
    */
    public record MenuItem(int itemId, String name, long priceCents, int categoryId, String nutrition) {
        public static MenuItem of(MenuRecord r) {
            return new MenuItem(r.getItemID(), r.getName(), Money.toCents(r.getPrice()), r.getCategoryID(), r.getNutrition());
        }
    }

    /** Manager view of a menu item: the cashier fields plus what the edit dialog needs to round-trip.
     * @param itemId the unique identifier for the menu item
     * @param name the name of the menu item
     * @param priceCents the price of the menu item in cents
     * @param categoryId the unique identifier for the category of the menu item
     * @param nutrition the nutritional information of the menu item 
    */
    public record ManagerMenuItem(int itemId, String name, long priceCents, int categoryId, String nutrition,
            String unitSize) {
        public static ManagerMenuItem of(MenuRecord r) {
            return new ManagerMenuItem(r.getItemID(), r.getName(), Money.toCents(r.getPrice()), r.getCategoryID(),
                    r.getNutrition(), r.getUnitSize());
        }
    }

    /** Manager view of a stock item: the fields the edit dialog needs to round-trip. 
     * @param inventoryId the unique identifier for the stock item
     * @param name the name of the stock item
     * @param stock the current stock level of the item
     * @param minStock the minimum stock level for the item
     * @param nextShipment the expected date of the next shipment for the item
     * @param shelfLife the shelf life of the item
    */
    public record Stock(int inventoryId, String name, int stock, int minStock, String nextShipment, String shelfLife) {
        public static Stock of(StockRecord r) {
            return new Stock(r.getInventoryID(), r.getName(), r.getStock(), r.getMinStock(),
                    r.getNextShipment(), r.getShelfLife());
        }
    }

    public record StockResult(Integer stock, boolean updated, boolean missing) {
    }

    /** One bar in the Items Sold / Product Usage charts. */
    public record Point(String label, Number value) {
    }

    /** The manager's view of a receipt line: the fields needed for display and reporting. 
     * @param receiptId the unique identifier for the receipt
     * @param itemId the unique identifier for the menu item
     * @param itemName the name of the menu item
     * @param quantity the quantity of the item purchased
     * @param lineTotalCents the total price for the line item in cents
     * @param timestamp the timestamp of the receipt
    */
    public record Receipt(int receiptId, int itemId, String itemName, int quantity, long lineTotalCents,
            String timestamp) {
        public static Receipt of(ReceiptRecord r) {
            // price_at_sale holds the complete line total
            return new Receipt(r.getReceiptID(), r.getItemID(), r.getItemName(), r.getQuantity(),
                    Money.toCents(r.getLineTotal()), r.getTimestamp());
        }
    }

    /** status is "PENDING" or "COMPLETED"; orderId is the receipt ID. 
     * @param orderId the unique identifier for the order
     * @param timestamp the timestamp of the order
     * @param status the status of the order
     * @param items the list of items in the order
    */
    public record KitchenOrder(int orderId, String timestamp, String status, java.util.List<Line> items) {
        public record Line(int itemId, String name, int quantity) {
        }

        public static KitchenOrder of(KitchenOrderRecord r) {
            return new KitchenOrder(r.receiptId(), r.timestamp(), r.status(),
                    r.items().stream().map(l -> new Line(l.itemId(), l.name(), l.quantity())).toList());
        }
    }

    /** One bar in the Orders / Revenue charts. 
     * @param hour the hour of the day
     * @param orders the number of orders in that hour
     * @param revenueCents the total revenue in cents for that hour
    */
    public record XPoint(String hour, long orders, long revenueCents) {
        public static XPoint of(XRecord r) {
            return new XPoint(r.getHour(), r.getQuantity(), Math.round(r.getRevenue() * 100));
        }
    }

    // ---- requests (boxed types so a missing field arrives as null and can be rejected) ----
    // AI generated, fixes from Pablo's review on PR #69, removed userId since the server takes it from the token
    // #103/#97/#96: meal structure instead of priced lines, an idempotency key, and a staff flag
    public record CheckoutRequest(Integer locationId, String checkoutKey, Boolean staff, java.util.List<Line> lines) {
        /** size: BOWL | PLATE | BIGGER_PLATE (itemIds = its mains and one side) or null (one single item). */
        public record Line(String size, Integer quantity, java.util.List<Integer> itemIds, Long totalCents) {
        }
    }

    public record NewMenuItem(Integer itemId, Integer categoryId, String nutrition, Long priceCents,
            String unitSize, String name, java.util.List<Integer> ingredientIds) {
    }

    public record PriceChange(Long priceCents) {
    }

    public record StockChange(Integer delta) {
    }

    public record NewInventoryItem(Integer inventoryId, String name, String nutrition, Integer stock, Integer minStock,
            Float unitSize, String nextShipment, String shelfLife) {
    }
}
