package backend.api;

import java.math.BigDecimal;
import java.security.Principal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import backend.api.Dtos.CheckoutRequest;
import backend.api.Dtos.MenuItem;
import backend.auth.StaffToken;
import backend.database.CashierRepository;
import backend.database.CashierRepository.CheckoutOutcome;
import backend.database.ManagerRepository;
import backend.models.ManagerData;
import backend.models.MenuRecord;
import backend.models.SalesRecord;

/** Replaces the cashier half of CashierController's database work. */
@RestController
@RequestMapping("/api")
public class CashierApi {
    private final CashierRepository repository = new CashierRepository();
    private final ManagerRepository managerRepository = new ManagerRepository();

    @GetMapping("/menu")
    public List<MenuItem> menu() throws Exception {
        return repository.loadMenu().stream().map(MenuItem::of).toList();
    }

    @PostMapping("/checkout")
    public ResponseEntity<Map<String, String>> checkout(@RequestBody CheckoutRequest request, Principal principal) {
        if (request.locationId() == null || request.items() == null || request.items().isEmpty())
            return rejected();

        // Same inputs the JavaFX controller's flattenCart() produced.
        TreeMap<Integer, Integer> quantities = new TreeMap<>();
        TreeMap<Integer, BigDecimal> listPrices = new TreeMap<>();
        TreeMap<Integer, BigDecimal> totals = new TreeMap<>();
        for (CheckoutRequest.Line line : request.items()) {
            if (line == null || line.itemId() == null || line.quantity() == null || line.quantity() < 1
                    || !Money.valid(line.listPriceCents()) || !Money.valid(line.totalCents())
                    || quantities.put(line.itemId(), line.quantity()) != null) // null-check also rejects duplicates
                return rejected();
            listPrices.put(line.itemId(), Money.fromCents(line.listPriceCents()));
            totals.put(line.itemId(), Money.fromCents(line.totalCents()));
        }

        // AI generated, fixes from Pablo's review on PR #69 (checkout trusted the userId the browser sent)
        // who rang it up comes from the login token, not the request, no token = customer kiosk (null user)
        Integer userId = StaffToken.userId(principal);
        CheckoutOutcome outcome = repository.checkout(request.locationId(), userId,
                quantities, listPrices, totals);
        if (outcome == CheckoutOutcome.REJECTED) return rejected();
        return ResponseEntity.ok(Map.of("outcome", outcome.name())); // SUCCESS | FAILURE | UNCERTAIN
    }

    @GetMapping("/top-sellers")
    public List<Map<String, Object>> topSellers() throws Exception {
        ManagerData data = managerRepository.loadDashboard();
        Map<Integer, Integer> categoryOf = new HashMap<>();
        for (MenuRecord m : data.getMenu()) categoryOf.put(m.getItemID(), m.getCategoryID());
        
        Map<Integer, SalesRecord> best = new TreeMap<>();
        for (SalesRecord s : data.getSales()) {
            Integer category = categoryOf.get(s.getID());
            if (category == null) continue; 
            SalesRecord current = best.get(category);
            if (current == null || s.getQuantity() > current.getQuantity()) best.put(category, s);
        }
        
        return best.entrySet().stream()
            .<Map<String, Object>>map(e -> Map.of(
                    "categoryId", e.getKey(),
                    "id", e.getValue().getID(),
                    "name", e.getValue().getName(),
                    "value", e.getValue().getQuantity()))
            .toList();
    }

    private static ResponseEntity<Map<String, String>> rejected() {
        return ResponseEntity.badRequest().body(Map.of("outcome", "FAILURE"));
    }
}
