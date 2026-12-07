package backend.api;

import backend.api.CheckoutKeys.Attempt;
import backend.api.CheckoutKeys.Order;
import backend.api.Dtos.CheckoutRequest;
import backend.api.Dtos.MenuItem;
import backend.auth.StaffToken;
import backend.database.CashierRepository;
import backend.database.CashierRepository.CartLine;
import backend.database.CashierRepository.CheckoutOutcome;
import backend.database.ManagerRepository;
import backend.models.ManagerData;
import backend.models.MenuRecord;
import backend.models.SalesRecord;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Replaces the cashier half of CashierController's database work. */
@RestController
@RequestMapping("/api")
public class CashierApi {
    private static final int MAX_KEYS = 1000;
    private static final int MAX_KEY_LENGTH = 64;
    private static final int WAIT_SECONDS = 30;

    /** Authorities (from the server-verified token) that may ring up staff orders. */
    private static final Set<String> STAFF_ROLES = Set.of("ROLE_CASHIER", "ROLE_MANAGER");

    private final CashierRepository repository = new CashierRepository();
    private final ManagerRepository managerRepository = new ManagerRepository();
    private final CheckoutKeys keys;

    /** The controller Spring creates, remembering the last {@value #MAX_KEYS} checkout keys. */
    public CashierApi() {
        this(MAX_KEYS);
    }

    /** For tests: a smaller checkout-key capacity. */
    CashierApi(int maxKeys) {
        keys = new CheckoutKeys(maxKeys);
    }

    @GetMapping("/menu")
    public List<MenuItem> menu() throws Exception {
        return repository.loadMenu().stream().map(MenuItem::of).toList();
    }

    /**
     * Records an order. Body {"outcome": ...} with status 200 SUCCESS; 400 FAILURE (invalid request, composition
     * or price, nothing written); 401 FAILURE (staff checkout without a valid login); 409 FAILURE (confirmed rolled
     * back, e.g. out of stock, item unavailable or price changed, safe to retry); 503 UNCERTAIN (may or may not be
     * recorded, do not retry); 422 FAILURE (checkout key reused for a different order or login, nothing written);
     * 403 FAILURE (staff checkout with a login that is not a cashier or manager); 429 FAILURE (every remembered
     * checkout key is still in flight, nothing written, retry shortly). Checkout keys live in this server's memory
     * only (see {@link CheckoutKeys}): a restart, an eviction or a second instance forgets them.
     */
    @PostMapping("/checkout")
    public ResponseEntity<Map<String, String>> checkout(@RequestBody CheckoutRequest request, Principal principal) {
        // AI generated, fixes from Pablo's review on PR #69 (checkout trusted the userId the browser sent)
        // who rang it up comes from the login token, not the request, no token = customer kiosk (null user)
        // #96: staff orders need a server-verified CASHIER or MANAGER token; the client's staff flag only
        // says the order must not fall back to an anonymous kiosk order. Other logins (kitchen) order as the kiosk.
        boolean staffRole = principal instanceof Authentication login && login.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority).anyMatch(STAFF_ROLES::contains);
        Integer userId = staffRole ? StaffToken.userId(principal) : null;
        if (Boolean.TRUE.equals(request.staff())) {
            if (StaffToken.userId(principal) == null)
                return respond(HttpStatus.UNAUTHORIZED, CheckoutOutcome.FAILURE);
            if (userId == null)
                return respond(HttpStatus.FORBIDDEN, CheckoutOutcome.FAILURE);
        }
        List<CartLine> lines = cartLines(request);
        String key = request.checkoutKey();
        if (lines == null || (key != null && (key.isEmpty() || key.length() > MAX_KEY_LENGTH)))
            return respond(HttpStatus.BAD_REQUEST, CheckoutOutcome.FAILURE);

        // Key bound to the login and the order, so a reused key can't replay or drop a different order
        Attempt mine = new Attempt(new Order(userId, request.locationId(), lines), new CompletableFuture<>());
        Attempt first = key == null ? null : keys.claim(key, mine);
        if (first == CheckoutKeys.FULL)
            return respond(HttpStatus.TOO_MANY_REQUESTS, CheckoutOutcome.FAILURE);
        if (first != null && !first.order().equals(mine.order()))
            return respond(HttpStatus.UNPROCESSABLE_ENTITY, CheckoutOutcome.FAILURE);
        CheckoutOutcome outcome = first != null ? awaitFirst(first) : CheckoutOutcome.UNCERTAIN;
        if (first == null) {
            try {
                outcome = repository.checkout(request.locationId(), userId, lines);
            } catch (RuntimeException e) {
                outcome = CheckoutOutcome.UNCERTAIN; // unknown how far it got
            } finally {
                // Nothing was written on FAILURE or REJECTED, so the same key may try again.
                if (key != null && (outcome == CheckoutOutcome.FAILURE || outcome == CheckoutOutcome.REJECTED))
                    keys.release(key, mine);
                // Always completed (UNCERTAIN if an Error escaped) so a waiting duplicate is never stuck.
                mine.outcome().complete(outcome);
            }
        }
        return switch (outcome) {
            case SUCCESS -> respond(HttpStatus.OK, outcome);
            case REJECTED -> respond(HttpStatus.BAD_REQUEST, CheckoutOutcome.FAILURE);
            case FAILURE -> respond(HttpStatus.CONFLICT, outcome);
            case UNCERTAIN -> respond(HttpStatus.SERVICE_UNAVAILABLE, outcome);
        };
    }

    /** The first attempt's outcome, or UNCERTAIN if it is still running after {@value #WAIT_SECONDS} seconds. */
    private static CheckoutOutcome awaitFirst(Attempt first) {
        try {
            return first.outcome().get(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return CheckoutOutcome.UNCERTAIN;
        } catch (ExecutionException | TimeoutException e) {
            return CheckoutOutcome.UNCERTAIN;
        }
    }

    /** The request's cart as repository lines, or null if any field is missing or malformed. */
    private static List<CartLine> cartLines(CheckoutRequest request) {
        if (request.locationId() == null || request.lines() == null || request.lines().isEmpty())
            return null;
        List<CartLine> lines = new ArrayList<>();
        for (CheckoutRequest.Line line : request.lines()) {
            if (line == null || line.quantity() == null || line.quantity() < 1 || line.itemIds() == null
                    || line.itemIds().isEmpty() || line.itemIds().contains(null)
                    || (line.totalCents() != null && !Money.valid(line.totalCents())))
                return null;
            lines.add(new CartLine(line.size(), line.quantity(), List.copyOf(line.itemIds()), line.totalCents()));
        }
        return lines;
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

    /** Status plus the {"outcome": ...} body both clients read. */
    private static ResponseEntity<Map<String, String>> respond(HttpStatus status, CheckoutOutcome outcome) {
        return ResponseEntity.status(status).body(Map.of("outcome", outcome.name()));
    }
}
