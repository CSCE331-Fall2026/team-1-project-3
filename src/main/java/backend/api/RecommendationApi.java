package backend.api;

import backend.database.RecommendationRepository;
import backend.database.RecommendationRepository.TopSeller;
import backend.database.RecommendationRepository.UsageRow;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Manager stocking recommendations and the public top-seller list. See RECOMMENDATIONS-API.md. */
@RestController
@RequestMapping("/api")
public class RecommendationApi {
    static final int DEFAULT_DAYS = 14;
    static final int MAX_DAYS = 365;
    /** Run-out inside this many days means order more. */
    static final int LEAD_DAYS = 7;
    /** An order tops stock up to this many days of average usage (or min_stock, whichever is larger). */
    static final int TARGET_DAYS = 14;
    /** More than this many days of stock, and above OVERSTOCK_MIN_FACTOR x min_stock, means stock less. */
    static final int OVERSTOCK_DAYS = 60;
    static final int OVERSTOCK_MIN_FACTOR = 2;
    static final int TOP_SELLER_DAYS = 30;

    /** One recommendation with the numbers that justify it; daysOfStockLeft is null when nothing was used. */
    public record StockRecommendation(int inventoryId, String name, String recommendation, int stock, int minStock,
            long unitsUsed, int days, double avgDailyUsage, Double daysOfStockLeft, int suggestedOrder,
            String reason) {
    }

    /** Same JSON fields PR #109's Customer.jsx reads (id), plus categoryId, name, value (units sold). */
    public record TopSellerView(int categoryId, int id, String name, long value) {
    }

    private final RecommendationRepository repository = new RecommendationRepository();

    /**
     * Stocking advice per inventory item over the last {@code days} days (1..365, default 14); 400 otherwise.
     */
    @GetMapping("/manager/stock-recommendations")
    public ResponseEntity<?> stockRecommendations(@RequestParam(defaultValue = "" + DEFAULT_DAYS) int days)
            throws Exception {
        if (days < 1 || days > MAX_DAYS) {
            return ResponseEntity.badRequest().body(Map.of("error", "days must be between 1 and " + MAX_DAYS));
        }
        return ResponseEntity.ok(repository.loadUsage(days).stream().map(r -> recommend(r, days)).toList());
    }

    /** Top seller of each category over the last 30 days among items on today's menu; empty list without sales. */
    @GetMapping("/top-sellers")
    public List<TopSellerView> topSellers() throws Exception {
        return repository.loadTopSellers(TOP_SELLER_DAYS).stream()
                .map((TopSeller t) -> new TopSellerView(t.categoryId(), t.itemId(), t.name(), t.quantity())).toList();
    }

    /** Applies the rules in RECOMMENDATIONS-API.md to one row; package-private so tests can call it directly. */
    static StockRecommendation recommend(UsageRow r, int days) {
        // Rule order matters: data check, then below-minimum, then run-out, then overstock.
        double avg = (double) r.unitsUsed() / days;
        Double left = r.unitsUsed() > 0 ? Math.round(r.stock() / avg * 10) / 10.0 : null;
        String kind;
        String reason;
        if (r.receipts() == 0 || !r.mapped()) {
            kind = "INSUFFICIENT_DATA";
            reason = r.mapped() ? "No receipts in the last " + days + " days" : "Not used by any menu item";
        } else if (r.stock() < r.minStock()) {
            kind = "STOCK_MORE";
            reason = "Stock " + r.stock() + " is below the minimum " + r.minStock();
        } else if (left != null && left < LEAD_DAYS) {
            kind = "STOCK_MORE";
            reason = "At " + round1(avg) + " per day, stock " + r.stock() + " runs out in " + left + " days (under "
                    + LEAD_DAYS + ")";
        } else if (r.unitsUsed() == 0 && r.stock() > r.minStock()) {
            kind = "STOCK_LESS";
            reason = "Nothing used in " + days + " days and stock " + r.stock() + " is above the minimum "
                    + r.minStock();
        } else if (left != null && left > OVERSTOCK_DAYS && r.stock() > OVERSTOCK_MIN_FACTOR * r.minStock()) {
            kind = "STOCK_LESS";
            reason = "Stock " + r.stock() + " lasts " + left + " days (over " + OVERSTOCK_DAYS + ") and exceeds "
                    + OVERSTOCK_MIN_FACTOR + "x the minimum " + r.minStock();
        } else {
            kind = "MAINTAIN";
            reason = left == null ? "Stock is at the minimum with no use in " + days + " days"
                    : "Stock lasts " + left + " days at " + round1(avg) + " per day";
        }
        int order = 0;
        if (kind.equals("STOCK_MORE")) {
            order = (int) Math.max(1, Math.max(Math.ceil(avg * TARGET_DAYS), r.minStock()) - r.stock());
            reason += "; order " + order + " to cover " + TARGET_DAYS + " days";
        }
        return new StockRecommendation(r.inventoryId(), r.name(), kind, r.stock(), r.minStock(), r.unitsUsed(), days,
                Math.round(avg * 100) / 100.0, left, order, reason);
    }

    /** One decimal place, for the reason text. */
    private static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }
}
