package backend.api;

import backend.database.CashierOrdersRepository;
import backend.database.CashierOrdersRepository.Order;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Recent order history for cashiers (and managers); SecurityConfig restricts /api/cashier/** to those roles. */
@RestController
@RequestMapping("/api/cashier")
public class CashierOrdersApi {
    private static final int MAX_LIMIT = 100;
    private final CashierOrdersRepository repository = new CashierOrdersRepository();

    /**
     * Newest receipts first, grouped per receipt.
     *
     * @param limit      1..100, default 20
     * @param locationId optional, only this location's receipts
     * @return 200 with a list of orders, or 400 for a limit outside 1..100 or a non-positive location
     */
    @GetMapping("/orders")
    public ResponseEntity<?> orders(@RequestParam(defaultValue = "20") int limit,
            @RequestParam(required = false) Integer locationId) throws Exception {
        if (limit < 1 || limit > MAX_LIMIT)
            return ResponseEntity.badRequest().body(Map.of("error", "limit must be 1 to " + MAX_LIMIT));
        if (locationId != null && locationId < 1)
            return ResponseEntity.badRequest().body(Map.of("error", "Invalid location"));
        List<Order> orders = repository.loadRecent(limit, locationId);
        return ResponseEntity.ok(orders);
    }
}
