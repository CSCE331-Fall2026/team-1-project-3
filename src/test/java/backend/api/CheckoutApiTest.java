package backend.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.hamcrest.Matchers.contains;
import static org.mockito.Mockito.mockStatic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import backend.database.DatabaseConnection;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Principal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * POST /api/checkout against a throwaway local PostgreSQL built from src/sql-scripts/sql/DesignSql.sql. The shared
 * team database is never contacted: DatabaseConnection.open() is redirected to the embedded server.
 */
class CheckoutApiTest {
    private static EmbeddedPostgres pg;
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new CashierApi())
            .setControllerAdvice(new ApiErrors()).build();
    private MockedStatic<DatabaseConnection> db;

    @BeforeAll
    static void startPostgres() throws Exception {
        pg = EmbeddedPostgres.builder().start();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        pg.close();
    }

    @BeforeEach
    void setUp() throws Exception {
        db = mockStatic(DatabaseConnection.class);
        db.when(DatabaseConnection::open).thenAnswer(i -> pg.getPostgresDatabase().getConnection());
        try (Connection c = pg.getPostgresDatabase().getConnection(); Statement s = c.createStatement()) {
            s.execute(Files.readString(Path.of("src/sql-scripts/sql/DesignSql.sql")));
            s.execute("INSERT INTO location VALUES (1, 'Test', 'College Station', 'TX')");
            s.execute("INSERT INTO app_user VALUES (3, 'cashier', 'Cashier', 'x', 'Cashier')");
            s.execute("INSERT INTO category (category_id, name) VALUES (1, 'Main'), (2, 'Side'), (3, 'Drink')");
            s.execute("INSERT INTO inventory (inventory_id, name, stock) VALUES "
                    + "(1, 'Chicken', 100), (2, 'Beef', 100), (3, 'Shrimp', 100), (4, 'Rice', 100), (5, 'Cup', 100)");
            s.execute("INSERT INTO item (item_id, category_id, price, name) VALUES (10, 1, 8.30, 'Orange Chicken'), "
                    + "(11, 1, 9.50, 'Beef'), (12, 1, 11.00, 'Shrimp'), (20, 2, 4.40, 'Rice'), (30, 3, 2.10, 'Drink'), "
                    + "(13, 1, 2.00, 'Cheap Main'), (14, 1, 13.80, 'Pricey Main'), (21, 2, 4.65, 'Pricey Side')");
            s.execute("INSERT INTO ingredient_list VALUES (10, 1), (11, 2), (12, 3), (20, 4), (30, 5), "
                    + "(13, 1), (14, 2), (21, 4)");
        }
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private static final Principal CASHIER = staff(3, "CASHIER");
    private static final Principal MANAGER = staff(4, "MANAGER");
    private static final Principal KITCHEN = staff(5, "KITCHEN");

    /** A verified login as the resource server builds it: the user_id claim plus ROLE_ from the roles claim. */
    private static Principal staff(int userId, String role) {
        return new JwtAuthenticationToken(Jwt.withTokenValue("t").header("alg", "none").claim("user_id", userId)
                .build(), java.util.List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    private static MockHttpServletRequestBuilder request(String body) {
        return post("/api/checkout").contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static String body(String extra, String... lines) {
        return "{\"locationId\":1," + extra + "\"lines\":[" + String.join(",", lines) + "]}";
    }

    private ResultActions checkout(String... lines) throws Exception {
        return mvc.perform(request(body("", lines)));
    }

    private ResultActions checkoutWithKey(String key, String... lines) throws Exception {
        return mvc.perform(request(body("\"checkoutKey\":\"" + key + "\",", lines)));
    }

    private static String single(int itemId, int qty, Long total) {
        return "{\"size\":null,\"quantity\":" + qty + ",\"itemIds\":[" + itemId + "],\"totalCents\":" + total + "}";
    }

    private static String meal(String size, int qty, Long total, int... itemIds) {
        StringBuilder ids = new StringBuilder();
        for (int id : itemIds)
            ids.append(ids.isEmpty() ? "" : ",").append(id);
        return "{\"size\":\"" + size + "\",\"quantity\":" + qty + ",\"itemIds\":[" + ids + "],\"totalCents\":"
                + total + "}";
    }

    /** A connection whose commit first waits for {@code release} (null: fails after rolling back). */
    private static Connection commitHook(CountDownLatch committing, CountDownLatch release) throws SQLException {
        Connection real = pg.getPostgresDatabase().getConnection();
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    if (method.getName().equals("commit")) {
                        if (release == null) {
                            real.rollback();
                            throw new SQLException("connection lost during commit");
                        }
                        committing.countDown();
                        release.await(10, TimeUnit.SECONDS);
                    }
                    try {
                        return method.invoke(real, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private long count(String sql) throws Exception {
        try (Connection c = pg.getPostgresDatabase().getConnection(); Statement s = c.createStatement();
                ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getLong(1);
        }
    }

    private void sql(String statement) throws Exception {
        try (Connection c = pg.getPostgresDatabase().getConnection(); Statement s = c.createStatement()) {
            s.execute(statement);
        }
    }

    private long receipts() throws Exception {
        return count("SELECT COUNT(*) FROM receipt");
    }

    private void assertRejected(String body) throws Exception {
        mvc.perform(request(body)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.outcome").value("FAILURE"));
        assertThat(receipts()).isZero();
        assertThat(count("SELECT SUM(stock) FROM inventory")).isEqualTo(500);
    }

    private void assertRejectedLines(String... lines) throws Exception {
        assertRejected(body("", lines));
    }

    private long rowTotal(int itemId) throws Exception {
        return count("SELECT SUM(price_at_sale * 100) FROM receipt_item WHERE item_id = " + itemId);
    }

    private long rowQuantity(int itemId) throws Exception {
        return count("SELECT SUM(quantity) FROM receipt_item WHERE item_id = " + itemId);
    }

    // #103 #41 #58 #96 #97 regression tests

    /* ---- server-side pricing (#103, #41) ---- */

    @Test
    void singlesArePricedFromTheDatabase() throws Exception {
        checkout(single(20, 2, 880L), single(30, 1, 210L))
                .andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("SUCCESS"));
        assertThat(receipts()).isEqualTo(1);
        assertThat(count("SELECT SUM(price_at_sale * 100) FROM receipt_item")).isEqualTo(1090);
        assertThat(count("SELECT stock FROM inventory WHERE inventory_id = 4")).isEqualTo(98);
    }

    @Test
    void allMealSizesArePricedExactly() throws Exception {
        // Bowl 774 + Plate 1003 + Bigger Plate 1275 + drink 210; split per CheckoutPricingTest
        checkout(meal("BOWL", 1, 774L, 10, 20), meal("PLATE", 1, 1003L, 10, 11, 20),
                meal("BIGGER_PLATE", 1, 1275L, 10, 11, 12, 20), single(30, 1, 210L))
                .andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("SUCCESS"));
        assertThat(count("SELECT SUM(price_at_sale * 100) FROM receipt_item")).isEqualTo(3262);
        assertThat(count("SELECT COUNT(*) FROM receipt_item")).isEqualTo(5); // one row per item_id
        assertThat(rowQuantity(10)).isEqualTo(3);
        assertThat(rowTotal(10)).isEqualTo(506 + 375 + 319);
        assertThat(rowTotal(11)).isEqualTo(429 + 365);
        assertThat(rowTotal(12)).isEqualTo(422);
        assertThat(rowTotal(20)).isEqualTo(268 + 199 + 169);
        assertThat(count("SELECT stock FROM inventory WHERE inventory_id = 1")).isEqualTo(97);
    }

    @Test
    void mealQuantityAndRepeatedItemsAddUp() throws Exception {
        // 2x Plate(10, 10, 20) and the same drink on two lines
        checkout(meal("PLATE", 2, 1896L, 10, 10, 20), single(30, 1, 210L), single(30, 1, 210L))
                .andExpect(jsonPath("$.outcome").value("SUCCESS"));
        assertThat(rowQuantity(10)).isEqualTo(4);
        assertThat(rowTotal(10)).isEqualTo(1500);
        assertThat(rowTotal(20)).isEqualTo(396);
        assertThat(rowQuantity(30)).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM receipt_item")).isEqualTo(3);
    }

    @Test
    void issue41MealsHaveNoNegativeLineAndAnExactTotal() throws Exception {
        // Bowl($2.00 main, $4.65 side) = 4.05; Plate($2.00, $13.80, $4.65 side) = 9.24
        checkout(meal("BOWL", 1, 405L, 13, 21), meal("PLATE", 1, 924L, 13, 14, 21))
                .andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("SUCCESS"));
        assertThat(count("SELECT COUNT(*) FROM receipt_item WHERE price_at_sale < 0")).isZero();
        assertThat(count("SELECT SUM(price_at_sale * 100) FROM receipt_item")).isEqualTo(405 + 924);
        assertThat(rowTotal(13)).isEqualTo(122 + 90);
        assertThat(rowTotal(14)).isEqualTo(624);
        assertThat(rowTotal(21)).isEqualTo(283 + 210);
    }

    @Test
    void omittedClientTotalIsPricedByTheServer() throws Exception {
        checkout(meal("BOWL", 1, null, 10, 20)).andExpect(jsonPath("$.outcome").value("SUCCESS"));
        assertThat(count("SELECT SUM(price_at_sale * 100) FROM receipt_item")).isEqualTo(774);
    }

    @Test
    void wrongMealCompositionIsRejected() throws Exception {
        assertRejectedLines(meal("BOWL", 1, null, 10, 11, 20)); // two mains in a bowl
        assertRejectedLines(meal("PLATE", 1, null, 10, 20)); // one main in a plate
        assertRejectedLines(meal("BOWL", 1, null, 10)); // no side
        assertRejectedLines(meal("BOWL", 1, null, 20, 20)); // side as the main
        assertRejectedLines(meal("BOWL", 1, null, 10, 30)); // drink as the side
        assertRejectedLines(meal("FAMILY", 1, null, 10, 20)); // unknown size
        assertRejectedLines("{\"size\":null,\"quantity\":1,\"itemIds\":[10,20]}"); // single with two items
    }

    @Test
    void tamperedTotalsAreRejected() throws Exception {
        assertRejectedLines(single(30, 1, 1L));
        assertRejectedLines(single(30, 1, 0L));
        assertRejectedLines(single(30, 1, 211L));
        assertRejectedLines(meal("BOWL", 1, 773L, 10, 20));
        assertRejectedLines(meal("BIGGER_PLATE", 1, 0L, 10, 11, 12, 20));
        // claims a bigger-plate discount on what is a bowl's worth of food
        assertRejectedLines(meal("BOWL", 1, 488L, 10, 20));
        assertRejectedLines(single(30, 1, -210L));
        assertRejectedLines(single(30, 1, 10_000_000_000L));
    }

    @Test
    void invalidRequestsAreRejected() throws Exception {
        assertRejectedLines(single(30, 0, 0L));
        assertRejectedLines(single(30, -1, 210L));
        assertRejectedLines("{\"itemIds\":[30],\"totalCents\":210}");
        assertRejectedLines(single(30, Integer.MAX_VALUE, null));
        assertRejectedLines("{\"quantity\":1}");
        assertRejectedLines("{\"quantity\":1,\"itemIds\":[]}");
        assertRejectedLines("{\"quantity\":1,\"itemIds\":[null]}");
        assertRejectedLines();
        assertRejected("{\"lines\":[" + single(30, 1, 210L) + "]}");
        assertRejected(body("\"checkoutKey\":\"" + "k".repeat(65) + "\",", single(30, 1, 210L)));
    }

    /* ---- status codes (#58) and transactions ---- */

    @Test
    void confirmedFailureIs409AndRollsBackReceiptAndStock() throws Exception {
        sql("UPDATE inventory SET stock = 0 WHERE inventory_id = 5");
        checkout(single(20, 1, 440L), single(30, 1, 210L))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.outcome").value("FAILURE"));
        assertThat(receipts()).isZero();
        assertThat(count("SELECT COUNT(*) FROM receipt_item")).isZero();
        assertThat(count("SELECT stock FROM inventory WHERE inventory_id = 4")).isEqualTo(100);
    }

    @Test
    void failedCommitIsUncertain503() throws Exception {
        db.when(DatabaseConnection::open).thenAnswer(i -> commitHook(null, null));
        checkout(single(30, 1, 210L))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.outcome").value("UNCERTAIN"));
    }

    /* ---- checkout key (#97) ---- */

    @Test
    void sameKeyIsRecordedOnceAndInventoryDeductedOnce() throws Exception {
        checkoutWithKey("k1", single(30, 1, 210L)).andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("SUCCESS"));
        checkoutWithKey("k1", single(30, 1, 210L)).andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("SUCCESS"));
        assertThat(receipts()).isEqualTo(1);
        assertThat(count("SELECT stock FROM inventory WHERE inventory_id = 5")).isEqualTo(99);
    }

    @Test
    void differentKeysOrNoKeyAreSeparateOrders() throws Exception {
        checkoutWithKey("a", single(30, 1, 210L)).andExpect(jsonPath("$.outcome").value("SUCCESS"));
        checkoutWithKey("b", single(30, 1, 210L)).andExpect(jsonPath("$.outcome").value("SUCCESS"));
        checkout(single(30, 1, 210L)).andExpect(jsonPath("$.outcome").value("SUCCESS"));
        checkout(single(30, 1, 210L)).andExpect(jsonPath("$.outcome").value("SUCCESS"));
        assertThat(receipts()).isEqualTo(4);
        assertThat(count("SELECT stock FROM inventory WHERE inventory_id = 5")).isEqualTo(96);
    }

    @Test
    void failedAttemptCanBeRetriedWithTheSameKey() throws Exception {
        sql("UPDATE inventory SET stock = 0 WHERE inventory_id = 5");
        checkoutWithKey("k2", single(30, 1, 210L)).andExpect(status().isConflict());
        sql("UPDATE inventory SET stock = 100 WHERE inventory_id = 5");
        checkoutWithKey("k2", single(30, 1, 210L)).andExpect(jsonPath("$.outcome").value("SUCCESS"));
        assertThat(receipts()).isEqualTo(1);
    }

    @Test
    void concurrentDuplicateWaitsForTheFirstAndGetsItsOutcome() throws Exception {
        CountDownLatch committing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        String order = body("\"checkoutKey\":\"same\",", single(30, 1, 210L));
        // Mockito static mocks are per thread, so each request thread redirects DatabaseConnection itself.
        FutureTask<MvcResult> first = new FutureTask<>(() -> {
            try (var m = mockStatic(DatabaseConnection.class)) {
                m.when(DatabaseConnection::open).thenAnswer(i -> commitHook(committing, release));
                return mvc.perform(request(order)).andReturn();
            }
        });
        FutureTask<MvcResult> second = new FutureTask<>(() -> {
            try (var m = mockStatic(DatabaseConnection.class)) {
                m.when(DatabaseConnection::open).thenAnswer(i -> commitHook(committing, release));
                return mvc.perform(request(order)).andReturn();
            }
        });
        new Thread(first).start();
        assertThat(committing.await(10, TimeUnit.SECONDS)).isTrue(); // first is inside its transaction
        Thread secondThread = new Thread(second);
        secondThread.start();
        for (int i = 0; i < 200 && secondThread.getState() != Thread.State.WAITING; i++)
            Thread.sleep(10);
        release.countDown();
        for (FutureTask<MvcResult> task : java.util.List.of(first, second)) {
            MvcResult result = task.get(10, TimeUnit.SECONDS);
            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            assertThat(result.getResponse().getContentAsString()).contains("SUCCESS");
        }
        assertThat(receipts()).isEqualTo(1);
        assertThat(count("SELECT stock FROM inventory WHERE inventory_id = 5")).isEqualTo(99);
    }

    // Key bound to order and login, waiters never stuck, failure classification

    @Test
    void keyReusedForADifferentOrderIs422AndNotReplayed() throws Exception {
        checkoutWithKey("k3", single(30, 1, 210L)).andExpect(jsonPath("$.outcome").value("SUCCESS"));
        checkoutWithKey("k3", single(20, 1, 440L))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.outcome").value("FAILURE"));
        assertThat(receipts()).isEqualTo(1);
        assertThat(count("SELECT stock FROM inventory WHERE inventory_id = 4")).isEqualTo(100);
    }

    @Test
    void keyReusedByAnotherLoginIs422() throws Exception {
        String order = body("\"checkoutKey\":\"k4\",", single(30, 1, 210L));
        mvc.perform(request(order)).andExpect(jsonPath("$.outcome").value("SUCCESS"));
        mvc.perform(request(order).principal(CASHIER))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.outcome").value("FAILURE"));
        assertThat(receipts()).isEqualTo(1);
    }

    @Test
    void errorInFirstAttemptLeavesRetriesUncertainNotStuck() throws Exception {
        db.when(DatabaseConnection::open).thenThrow(new OutOfMemoryError("simulated"));
        String order = body("\"checkoutKey\":\"k5\",", single(30, 1, 210L));
        try {
            mvc.perform(request(order));
        } catch (Exception | Error expected) {
            // the Error reaches the servlet container
        }
        // Before the fix this retry blocked forever on the never-completed first attempt.
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> mvc.perform(request(order))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.outcome").value("UNCERTAIN")));
    }

    @Test
    void connectionOpenFailureIsConfirmed409() throws Exception {
        db.when(DatabaseConnection::open).thenThrow(new SQLException("pool down"));
        checkout(single(30, 1, 210L)).andExpect(status().isConflict()).andExpect(jsonPath("$.outcome").value("FAILURE"));
        db.when(DatabaseConnection::open).thenThrow(new IllegalStateException("pool misconfigured"));
        checkout(single(30, 1, 210L)).andExpect(status().isConflict()).andExpect(jsonPath("$.outcome").value("FAILURE"));
    }

    @Test
    void failedRollbackIsUncertain503() throws Exception {
        sql("UPDATE inventory SET stock = 0 WHERE inventory_id = 5");
        db.when(DatabaseConnection::open).thenAnswer(i -> {
            Connection real = pg.getPostgresDatabase().getConnection();
            return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
                    (proxy, method, args) -> {
                        if (method.getName().equals("rollback"))
                            throw new SQLException("connection lost during rollback");
                        try {
                            return method.invoke(real, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        });
        checkout(single(30, 1, 210L))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.outcome").value("UNCERTAIN"));
        assertThat(receipts()).isZero(); // close() without commit discarded it, but the server could not know
    }

    @Test
    void fullKeyCacheRefusesNewKeysWith429UntilAnOrderFinishes() throws Exception {
        MockMvc oneKey = MockMvcBuilders.standaloneSetup(new CashierApi(1)).setControllerAdvice(new ApiErrors()).build();
        CountDownLatch committing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FutureTask<MvcResult> first = new FutureTask<>(() -> {
            try (var m = mockStatic(DatabaseConnection.class)) {
                m.when(DatabaseConnection::open).thenAnswer(i -> commitHook(committing, release));
                return oneKey.perform(request(body("\"checkoutKey\":\"a\",", single(30, 1, 210L)))).andReturn();
            }
        });
        new Thread(first).start();
        assertThat(committing.await(10, TimeUnit.SECONDS)).isTrue(); // "a" is in flight and fills the cache
        oneKey.perform(request(body("\"checkoutKey\":\"b\",", single(30, 1, 210L))))
                .andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.outcome").value("FAILURE"));
        assertThat(receipts()).isZero(); // refused before anything was written
        release.countDown();
        assertThat(first.get(10, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(200);
        // "a" finished, so it can be evicted and "b" gets its slot
        oneKey.perform(request(body("\"checkoutKey\":\"b\",", single(30, 1, 210L))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("SUCCESS"));
        assertThat(receipts()).isEqualTo(2);
    }

    /* ---- staff checkout needs a login (#96) ---- */

    @Test
    void staffCheckoutWithoutLoginIs401AndWritesNothing() throws Exception {
        mvc.perform(request(body("\"staff\":true,", single(30, 1, 210L))))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.outcome").value("FAILURE"));
        assertThat(receipts()).isZero();
        assertThat(count("SELECT SUM(stock) FROM inventory")).isEqualTo(500);
    }

    @Test
    void staffCheckoutRecordsTheLoggedInUser() throws Exception {
        mvc.perform(request(body("\"staff\":true,", single(30, 1, 210L))).principal(CASHIER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("SUCCESS"));
        assertThat(count("SELECT COUNT(*) FROM receipt WHERE user_id = 3")).isEqualTo(1);
    }

    @Test
    void validLoginWithoutStaffFlagStillRecordsTheUser() throws Exception {
        mvc.perform(request(body("", single(30, 1, 210L))).principal(CASHIER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("SUCCESS"));
        assertThat(count("SELECT COUNT(*) FROM receipt WHERE user_id = 3")).isEqualTo(1);
    }

    // Staff checkout needs a server-verified CASHIER or MANAGER role, not just the client's flag
    @Test
    void staffCheckoutByAManagerRecordsTheManager() throws Exception {
        sql("INSERT INTO app_user VALUES (4, 'manager', 'Manager', 'x', 'Manager')");
        mvc.perform(request(body("\"staff\":true,", single(30, 1, 210L))).principal(MANAGER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("SUCCESS"));
        assertThat(count("SELECT COUNT(*) FROM receipt WHERE user_id = 4")).isEqualTo(1);
    }

    @Test
    void staffCheckoutByKitchenIs403AndWritesNothing() throws Exception {
        mvc.perform(request(body("\"staff\":true,", single(30, 1, 210L))).principal(KITCHEN))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.outcome").value("FAILURE"));
        assertThat(receipts()).isZero();
        assertThat(count("SELECT SUM(stock) FROM inventory")).isEqualTo(500);
    }

    @Test
    void staffCheckoutWithALoginWithoutRolesIs403() throws Exception {
        Principal noRoles = new JwtAuthenticationToken(
                Jwt.withTokenValue("t").header("alg", "none").claim("user_id", 6).build());
        mvc.perform(request(body("\"staff\":true,", single(30, 1, 210L))).principal(noRoles))
                .andExpect(status().isForbidden());
        assertThat(receipts()).isZero();
    }

    @Test
    void kitchenLoginWithoutStaffFlagOrdersAsTheKioskAndIsNotAttributed() throws Exception {
        mvc.perform(request(body("", single(30, 1, 210L))).principal(KITCHEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("SUCCESS"));
        assertThat(count("SELECT COUNT(*) FROM receipt WHERE user_id IS NULL")).isEqualTo(1);
    }

    @Test
    void anonymousKioskCheckoutHasNoUser() throws Exception {
        checkout(single(30, 1, 210L)).andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("SUCCESS"));
        assertThat(count("SELECT COUNT(*) FROM receipt WHERE user_id IS NULL")).isEqualTo(1);
    }

    /*
     * ---- seasonal availability (#59) ----
     * Windows are set from the database's CURRENT_DATE (D) and stay correct if midnight passes before the request
     * (D or D + 1). Exact boundaries are checked on fixed dates in SeasonalAvailabilityTest.
     */

    // D + 2 .. D - 2 excludes D - 1 .. D + 1, wrapping past New Year or not.
    private static final String OUT_OF_SEASON = "active_from = TO_CHAR(CURRENT_DATE + 2, 'MM-DD'), "
            + "active_to = TO_CHAR(CURRENT_DATE - 2, 'MM-DD')";
    // D - 1 .. D + 1; wraps past New Year on 12-31 and 01-01.
    private static final String IN_SEASON = "active_from = TO_CHAR(CURRENT_DATE - 1, 'MM-DD'), "
            + "active_to = TO_CHAR(CURRENT_DATE + 1, 'MM-DD')";

    @Test
    void menuHidesOutOfSeasonItemsAndKeepsYearRoundOnes() throws Exception {
        sql("UPDATE item SET " + OUT_OF_SEASON + " WHERE item_id = 12");
        sql("UPDATE item SET " + IN_SEASON + " WHERE item_id = 11");
        mvc.perform(get("/api/menu")).andExpect(status().isOk())
                .andExpect(jsonPath("$[*].itemId").value(contains(10, 11, 13, 14, 20, 21, 30)));
    }

    @Test
    void menuStillHidesInactiveItemsInSeason() throws Exception {
        sql("UPDATE item SET active = FALSE, " + IN_SEASON + " WHERE item_id = 11");
        mvc.perform(get("/api/menu"))
                .andExpect(jsonPath("$[*].itemId").value(contains(10, 12, 13, 14, 20, 21, 30)));
    }

    @Test
    void checkoutRejectsOutOfSeasonItemSentDirectly() throws Exception {
        sql("UPDATE item SET " + OUT_OF_SEASON + " WHERE item_id = 30");
        // Item unavailable is a confirmed business failure (#58): 409, nothing written.
        checkout(single(30, 1, 210L)).andExpect(status().isConflict()).andExpect(jsonPath("$.outcome").value("FAILURE"));
        // One out-of-season line fails the whole order, including the in-season item.
        checkout(single(20, 1, 440L), single(30, 1, 210L))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.outcome").value("FAILURE"));
        assertThat(receipts()).isZero();
        assertThat(count("SELECT COUNT(*) FROM receipt_item")).isZero();
        assertThat(count("SELECT SUM(stock) FROM inventory")).isEqualTo(500);
    }

    @Test
    void checkoutAcceptsInSeasonAndWrappingWindows() throws Exception {
        sql("UPDATE item SET " + IN_SEASON + " WHERE item_id = 30");
        // Always takes the wrap branch, on any date.
        sql("UPDATE item SET active_from = '12-31', active_to = '12-30' WHERE item_id = 20");
        checkout(single(20, 1, 440L), single(30, 1, 210L)).andExpect(jsonPath("$.outcome").value("SUCCESS"));
        assertThat(receipts()).isEqualTo(1);
        assertThat(count("SELECT SUM(stock) FROM inventory")).isEqualTo(498);
    }
}
