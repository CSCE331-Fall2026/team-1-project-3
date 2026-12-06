package backend.api; 

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import backend.api.Dtos.ManagerMenuItem;
import backend.api.Dtos.NewInventoryItem;
import backend.api.Dtos.NewMenuItem;
import backend.api.Dtos.Point;
import backend.api.Dtos.PriceChange;
import backend.api.Dtos.Receipt;
import backend.api.Dtos.Stock;
import backend.api.Dtos.StockChange;
import backend.api.Dtos.StockResult;
import backend.api.Dtos.XPoint;
import backend.database.ManagerRepository;
import backend.database.ManagerRepository.GraphPoint;
import backend.models.InventoryRecord;
import backend.models.StockUpdateResult;

/** Replaces the database work done by ManagerController and the two list cells. */
@RestController
@RequestMapping("/api/manager")
public class ManagerApi {
    private static final int MAX_STOCK = 99_999_999;
    private static final Pattern REPORT_DATE = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})(?: (\\d{2}:\\d{2}:\\d{2}))?");
    private final ManagerRepository repository = new ManagerRepository();

    /* ---- Menu items ---- */

    @GetMapping("/menu")
    public List<ManagerMenuItem> menu() throws Exception {
        return repository.loadMenu().stream().map(ManagerMenuItem::of).toList();
    }

    @PostMapping("/menu")
    public ResponseEntity<?> addMenuItem(@RequestBody NewMenuItem body) throws Exception {
        if (!validMenuItem(body)) return invalid("Invalid menu item");
        boolean added = repository.addMenuItem(body.itemId(), body.categoryId(), orEmpty(body.nutrition()),
                Money.fromCents(body.priceCents()), orEmpty(body.unitSize()), body.name(), distinct(body.ingredientIds()));
        if (!added) return invalid("The menu item was not added");

        return ResponseEntity.status(201).body(Map.of("added", true));
    }

    @GetMapping("/inventory")
    public ResponseEntity<?> getInventory() throws Exception {
        List<InventoryRecord> inventory = repository.loadInventory();
        return ResponseEntity.ok(Map.of("inventory", inventory));
    }

    @GetMapping("/menu/{itemId}/ingredients")
    public ResponseEntity<?> getItemIngredients(@PathVariable int itemId) throws Exception {
        List<Integer> ingredientIds = repository.getItemIngredients(itemId);
        return ResponseEntity.ok(Map.of("ingredientIds", ingredientIds));
    }

    @PutMapping("/menu/{itemId}")
    public ResponseEntity<?> updateMenuItem(@PathVariable int itemId, @RequestBody NewMenuItem body) throws Exception {
        if (!validMenuItem(body)) return invalid("Invalid menu item");

        boolean updated = repository.updateMenuItem(
            itemId,
            body.itemId(),
            body.categoryId(),
            orEmpty(body.nutrition()),
            Money.fromCents(body.priceCents()),
            orEmpty(body.unitSize()),
            body.name(),
            distinct(body.ingredientIds())
        );
        if (!updated) return notFound("Menu item not found");

        return ResponseEntity.ok(Map.of("updated", true));
    }

    @PatchMapping("/menu/{id}/price")
    public ResponseEntity<?> changePrice(@PathVariable int id, @RequestBody PriceChange body) throws Exception {
        if (!Money.valid(body.priceCents())) return invalid("Invalid price");
        Double price = repository.updatePrice(id, Money.fromCents(body.priceCents()));
        if (price == null) return notFound("Menu item not found");
        return ResponseEntity.ok(Map.of("priceCents", Math.round(price * 100)));
    }

    @DeleteMapping("/menu/{id}")
    public ResponseEntity<?> removeMenuItem(@PathVariable int id) throws Exception {
        if (!repository.removeMenuItem(id)) return notFound("Menu item not found or already removed");
        return ResponseEntity.ok(Map.of("removed", true));
    }

    /* ---- Ingredient stock ---- */

    @GetMapping("/stock")
    public List<Stock> stock() throws Exception {
        return repository.loadStock().stream().map(Stock::of).toList();
    }

    @PostMapping("/stock")
    public ResponseEntity<?> addInventoryItem(@RequestBody NewInventoryItem body) throws Exception {
        if (body.inventoryId() == null || body.name() == null || body.name().isBlank())
            return invalid("Invalid inventory item");
        boolean added = repository.addInventoryItem(
            body.inventoryId(),
            body.name(),
            orEmpty(body.nutrition()),
            body.stock(),
            body.minStock(),
            body.unitSize() == null ? 0.0f : body.unitSize().floatValue(),
            body.nextShipment(),
            body.shelfLife()
        );

        return ResponseEntity.status(201).body(Map.of("added", added));
    }

    @PatchMapping("/stock/{id}")
    public ResponseEntity<?> changeStock(@PathVariable int id, @RequestBody StockChange body) throws Exception {
        if (body.delta() == null || Math.abs((long) body.delta()) > MAX_STOCK) return invalid("Invalid stock change");
        StockUpdateResult result = repository.updateStock(id, body.delta());
        if (result.isMissing()) return notFound("Inventory item not found");
        if (!result.isUpdated()) return invalid("Stock cannot go below zero (current stock: " + result.getStock() + ")");
        return ResponseEntity.ok(new StockResult(result.getStock(), result.isUpdated(), result.isMissing()));
    }

    /* ---- Charts. Omit start and end for the whole period. ---- */

    @GetMapping("/sales")
    public ResponseEntity<?> sales(@RequestParam(required = false) String start,
            @RequestParam(required = false) String end) throws Exception {
        if (!omitted(start) || !omitted(end)) return dateRangeReport(start, end, repository::loadSalesGraph);
        List<Point> whole = repository.loadSales().stream()
                .map(s -> new Point("#" + s.getID() + "-" + s.getName(), s.getQuantity()))
                .toList();
        return ResponseEntity.ok(whole);
    }

    @GetMapping("/stock-usage")
    public ResponseEntity<?> stockUsage(@RequestParam(required = false) String start,
            @RequestParam(required = false) String end) throws Exception {
        if (!omitted(start) || !omitted(end)) return dateRangeReport(start, end, repository::loadStockGraph);
        List<Point> whole = repository.loadProductsUsed().stream()
                .map(s -> new Point("#" + s.getID() + "-" + s.getName(), s.getQuantity()))
                .toList();
        return ResponseEntity.ok(whole);
    }

    /* ---- Order history and X report ---- */

    @GetMapping("/receipts")
    public List<Receipt> receipts() throws Exception {
        return repository.loadRecentReceipts().stream().map(Receipt::of).toList();
    }

    @GetMapping("/x-report")
    public List<XPoint> xReport() throws Exception {
        return repository.loadXReport().stream().map(XPoint::of).toList();
    }

    /* ---- helpers ---- */

    /** A chart query over [start, endExclusive). */
    private interface DateRangeQuery {
        List<GraphPoint> load(LocalDateTime start, LocalDateTime endExclusive) throws Exception;
    }

    /** Validates the range before any database work, then runs the query. */
    private static ResponseEntity<?> dateRangeReport(String start, String end, DateRangeQuery query)
            throws Exception {
        if (omitted(start) || omitted(end)) return invalid("Provide both start and end");
        LocalDateTime from = reportTime(start.trim(), false);
        LocalDateTime until = reportTime(end.trim(), true);
        if (from == null || until == null) return invalid("Invalid date");
        if (!from.isBefore(until)) return invalid("Start must not be after end");
        return ResponseEntity.ok(points(query.load(from, until)));
    }

    /**
     * Parses yyyy-MM-dd or yyyy-MM-dd HH:mm:ss (the client sends 00:00:00 and 23:59:59). An end covers the whole
     * day or second it names, so 23:59:59 still includes receipts stored at 23:59:59.5.
     *
     * @param end true to return the exclusive bound just past the named day or second
     * @return the bound, or null if the text is not a real date and time in that format
     */
    private static LocalDateTime reportTime(String text, boolean end) {
        Matcher m = REPORT_DATE.matcher(text);
        if (!m.matches()) return null;
        try {
            LocalDate day = LocalDate.parse(m.group(1)); // ISO parsing is strict: rejects 2023-02-29, 2024-04-31
            if (m.group(2) == null) return end ? day.plusDays(1).atStartOfDay() : day.atStartOfDay();
            LocalDateTime time = day.atTime(LocalTime.parse(m.group(2)));
            return end ? time.plusSeconds(1) : time;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static boolean omitted(String s) {
        return s == null || s.isBlank();
    }

    private static List<Point> points(List<GraphPoint> graph) {
        return graph.stream().map(p -> new Point(p.label, p.value)).toList();
    }

    /** True when every required field is present and the ids are positive; ingredient IDs may not contain nulls. */
    private static boolean validMenuItem(NewMenuItem body) {
        return body.itemId() != null && body.itemId() > 0 && body.categoryId() != null && body.categoryId() > 0
                && Money.valid(body.priceCents()) && body.name() != null && !body.name().isBlank()
                && (body.ingredientIds() == null || !body.ingredientIds().contains(null));
    }

    /** Drops repeated ingredient IDs so a double-click in the picker is not reported as a duplicate key. */
    private static List<Integer> distinct(List<Integer> ids) {
        return ids == null ? null : ids.stream().distinct().toList();
    }

    private static ResponseEntity<Map<String, String>> notFound(String message) {
        return ResponseEntity.status(404).body(Map.of("error", message));
    }

    private static String orEmpty(String s) {
        return s == null ? "" : s;
    }

    private static ResponseEntity<Map<String, String>> invalid(String message) {
        return ResponseEntity.badRequest().body(Map.of("error", message));
    }
}
