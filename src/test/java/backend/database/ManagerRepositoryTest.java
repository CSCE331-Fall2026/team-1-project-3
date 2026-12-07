package backend.database;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import backend.api.ApiErrors;
import backend.api.ManagerApi;
import backend.models.XRecord;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedStatic;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Runs ManagerRepository against an in-memory H2 database in PostgreSQL mode, so nothing reaches the shared team
 * database. The tables copy the relevant parts of src/sql-scripts/sql/DesignSql.sql, including ON UPDATE CASCADE.
 */
class ManagerRepositoryTest {
    private static final String URL = "jdbc:h2:mem:manager;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;NON_KEYWORDS=HOUR"; // loadDashboard aliases a column "hour"

    private final ManagerRepository repository = new ManagerRepository();
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new ManagerApi())
            .setControllerAdvice(new ApiErrors()).build();
    private MockedStatic<DatabaseConnection> db;

    @BeforeEach
    void setUp() throws Exception {
        db = mockStatic(DatabaseConnection.class);
        db.when(DatabaseConnection::open).thenAnswer(i -> DriverManager.getConnection(URL));
        try (Connection c = DriverManager.getConnection(URL); Statement s = c.createStatement()) {
            s.execute("DROP ALL OBJECTS");
            s.execute("CREATE TABLE item (item_id INTEGER PRIMARY KEY, category_id INTEGER NOT NULL, nutrition TEXT, "
                    + "price NUMERIC(10, 2) NOT NULL, unit_size VARCHAR(50), name VARCHAR(100) NOT NULL, "
                    + "active BOOLEAN NOT NULL DEFAULT TRUE)");
            s.execute("CREATE TABLE inventory (inventory_id INTEGER PRIMARY KEY, name VARCHAR(64) NOT NULL, "
                    + "nutrition VARCHAR(128), stock INT NOT NULL DEFAULT 0, min_stock INT NOT NULL DEFAULT 0, "
                    + "next_shipment TIMESTAMP, shelf_life TIMESTAMP, unit_size FLOAT)");
            s.execute("CREATE TABLE ingredient_list (item_id INTEGER NOT NULL, inventory_id INTEGER NOT NULL, "
                    + "PRIMARY KEY (item_id, inventory_id), "
                    + "FOREIGN KEY (item_id) REFERENCES item(item_id) ON DELETE RESTRICT ON UPDATE CASCADE, "
                    + "FOREIGN KEY (inventory_id) REFERENCES inventory(inventory_id) ON DELETE RESTRICT ON UPDATE CASCADE)");
            s.execute("CREATE TABLE receipt (receipt_id INTEGER PRIMARY KEY, receipt_timestamp TIMESTAMP NOT NULL)");
            s.execute("CREATE TABLE receipt_item (receipt_item_id INTEGER PRIMARY KEY, receipt_id INTEGER NOT NULL, "
                    + "item_id INTEGER NOT NULL REFERENCES item(item_id) ON UPDATE CASCADE, quantity INTEGER NOT NULL, "
                    + "price_at_sale NUMERIC(10, 2) NOT NULL)");
            s.execute("INSERT INTO inventory (inventory_id, name) VALUES (1, 'Chicken'), (2, 'Sauce'), (3, 'Rice')");
            s.execute("INSERT INTO item VALUES (10, 2, '490 cal', 8.30, '5.7 oz', 'Orange Chicken', TRUE), "
                    + "(20, 1, '', 4.40, '', 'Chow Mein', TRUE)");
            s.execute("INSERT INTO ingredient_list VALUES (10, 1), (10, 2), (20, 3)");
        }
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private boolean update(int oldId, int newId, List<Integer> ingredients) throws Exception {
        return repository.updateMenuItem(oldId, newId, 2, "520 cal", new BigDecimal("9.00"), "6 oz", "Orange Chicken",
                ingredients);
    }

    private String itemName(int id) throws SQLException {
        try (Connection c = DriverManager.getConnection(URL);
                PreparedStatement s = c.prepareStatement("SELECT name FROM item WHERE item_id = ?")) {
            s.setInt(1, id);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? r.getString(1) : null;
            }
        }
    }

    @Test
    void changingItemIdKeepsItsIngredients() throws Exception {
        assertThat(update(10, 11, List.of(1, 2))).isTrue();

        assertThat(repository.getItemIngredients(11)).containsExactlyInAnyOrder(1, 2);
        assertThat(repository.getItemIngredients(10)).isEmpty();
        assertThat(itemName(10)).isNull();
        assertThat(itemName(11)).isEqualTo("Orange Chicken");
    }

    @Test
    void updatingIngredientSelectionReplacesTheRecipe() throws Exception {
        assertThat(update(10, 10, List.of(2, 3))).isTrue();
        assertThat(repository.getItemIngredients(10)).containsExactlyInAnyOrder(2, 3);

        assertThat(update(10, 12, List.of(3))).isTrue();
        assertThat(repository.getItemIngredients(12)).containsExactly(3);
        assertThat(repository.getItemIngredients(20)).containsExactly(3); // other items untouched
    }

    @Test
    void failedIngredientInsertRollsBackEverything() {
        assertThatThrownBy(() -> update(10, 11, List.of(1, 999))).isInstanceOf(SQLException.class);

        assertRecipeUntouched();
    }

    @Test
    void idCollisionRollsBackAndKeepsRecipe() {
        assertThatThrownBy(() -> update(10, 20, List.of(1, 2)))
                .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("23505"));

        assertRecipeUntouched();
    }

    @Test
    void missingItemReturnsFalseAndChangesNothing() throws Exception {
        assertThat(update(99, 98, List.of(1))).isFalse();
        assertRecipeUntouched();
    }

    private void assertRecipeUntouched() {
        try {
            assertThat(itemName(10)).isEqualTo("Orange Chicken");
            assertThat(itemName(11)).isNull();
            assertThat(repository.getItemIngredients(10)).containsExactlyInAnyOrder(1, 2);
            assertThat(repository.getItemIngredients(20)).containsExactly(3);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void managerMenuResponseIncludesNutritionAndUnitSize() throws Exception {
        mvc.perform(get("/api/manager/menu"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].itemId").value(10))
                .andExpect(jsonPath("$[0].priceCents").value(830))
                .andExpect(jsonPath("$[0].nutrition").value("490 cal"))
                .andExpect(jsonPath("$[0].unitSize").value("5.7 oz"));
    }

    @Test
    void databaseFailuresReturn500InsteadOfEmptyLists() throws Exception {
        db.when(DatabaseConnection::open).thenThrow(new SQLException("connection refused", "08001"));

        mvc.perform(get("/api/manager/inventory"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("Database request failed"));
        mvc.perform(get("/api/manager/menu/10/ingredients"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("Database request failed"));
    }

    /**
     * Picks a session time zone that puts the database clock at 12:30:00 local time right now, so the X report
     * window (midnight to now) has a full earlier hour behind it and room for a future sale later today, whatever
     * the real time is.
     *
     * @return a fixed UTC offset such as "+05:17:23"
     */
    private static String zoneAtHalfPastNoon() {
        int utcSecond = LocalTime.now(ZoneOffset.UTC).toSecondOfDay();
        int offsetSeconds = Math.floorMod(12 * 3600 + 30 * 60 - utcSecond + 12 * 3600, 24 * 3600) - 12 * 3600;
        return offsetSeconds == 0 ? "UTC" : ZoneOffset.ofTotalSeconds(offsetSeconds).getId();
    }

    /**
     * Points the repository at a session whose clock reads about 12:30, then inserts one sale in the current hour
     * (12:30), one in an earlier hour (11:30), and one ten minutes in the future (12:40).
     *
     * @throws SQLException if the inserts fail
     */
    private void insertXReportSales() throws SQLException {
        String url = URL + ";TIME ZONE=" + zoneAtHalfPastNoon();
        db.when(DatabaseConnection::open).thenAnswer(i -> DriverManager.getConnection(url));
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            s.execute("INSERT INTO receipt VALUES (1, CURRENT_TIMESTAMP), (2, CURRENT_TIMESTAMP - INTERVAL '1' HOUR), "
                    + "(3, CURRENT_TIMESTAMP + INTERVAL '10' MINUTE)");
            s.execute("INSERT INTO receipt_item VALUES (1, 1, 10, 1, 8.30), (2, 2, 20, 1, 4.40), (3, 3, 10, 1, 100.00)");
        }
    }

    /**
     * Asserts the report has exactly the earlier-hour sale in hour 11 and the current-hour sale in hour 12, and
     * nothing from the future sale.
     *
     * @param report the X report rows to check
     */
    private static void assertCurrentAndEarlierSalesOnly(List<XRecord> report) {
        assertThat(report).extracting(XRecord::getHour, XRecord::getQuantity, XRecord::getRevenue)
                .containsExactly(tuple("11", 1L, 4.40), tuple("12", 1L, 8.30));
    }

    /**
     * Regression test: loadXReport includes sales from the current hour and earlier hours, and excludes future ones.
     *
     * @throws Exception if the database setup or query fails
     */
    @Test
    void xReportIncludesCurrentHourAndEarlierSalesButNotFutureOnes() throws Exception {
        insertXReportSales();
        assertCurrentAndEarlierSalesOnly(repository.loadXReport());
    }

    /**
     * Regression test: the X report inside loadDashboard applies the same time window as loadXReport.
     *
     * @throws Exception if the database setup or query fails
     */
    @Test
    void dashboardXReportIncludesCurrentHourAndEarlierSalesButNotFutureOnes() throws Exception {
        insertXReportSales();
        assertCurrentAndEarlierSalesOnly(repository.loadDashboard().getX());
    }

    @Test
    void endpointsStillWorkWhenDatabaseIsHealthy() throws Exception {
        mvc.perform(get("/api/manager/inventory"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.inventory.length()").value(3));
        mvc.perform(get("/api/manager/menu/10/ingredients"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ingredientIds.length()").value(2));
    }

    /* ---- Date ranges on /sales and /stock-usage ---- */

    /**
     * Item 10 (Chicken + Sauce) sold 1, 2, 4 and 8 times just before, at the start of, at the very end of, and just
     * after 2024-02-28..2024-02-29, so each sum shows exactly which receipts a range picked up.
     *
     * @throws SQLException if the inserts fail
     */
    private static void insertLeapDaySales() throws SQLException {
        try (Connection c = DriverManager.getConnection(URL); Statement s = c.createStatement()) {
            s.execute("INSERT INTO receipt VALUES (1, TIMESTAMP '2024-02-27 23:59:59.999999'), "
                    + "(2, TIMESTAMP '2024-02-28 00:00:00'), (3, TIMESTAMP '2024-02-29 23:59:59.999999'), "
                    + "(4, TIMESTAMP '2024-03-01 00:00:00')");
            s.execute("INSERT INTO receipt_item VALUES (1, 1, 10, 1, 8.30), (2, 2, 10, 2, 8.30), "
                    + "(3, 3, 10, 4, 8.30), (4, 4, 10, 8, 8.30)");
        }
    }

    private ResultActions report(String endpoint, String start, String end) throws Exception {
        MockHttpServletRequestBuilder request = get("/api/manager/" + endpoint);
        if (start != null) request.param("start", start);
        if (end != null) request.param("end", end);
        return mvc.perform(request);
    }

    /** Asserts both charts report item 10 / its two ingredients with the given quantity. */
    private void assertBothReports(String start, String end, int quantity) throws Exception {
        report("sales", start, end).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].label").value("#10-Orange Chicken"))
                .andExpect(jsonPath("$[0].value").value(quantity));
        report("stock-usage", start, end).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[?(@.label == '#1-Chicken')].value").value(quantity))
                .andExpect(jsonPath("$[?(@.label == '#2-Sauce')].value").value(quantity));
    }

    @Test
    void clientRangeIncludesEveryReceiptOnBothBoundaryDays() throws Exception {
        insertLeapDaySales();
        assertBothReports("2024-02-28 00:00:00", "2024-02-29 23:59:59", 2 + 4); // what Manager.jsx sends
    }

    @Test
    void dateOnlyRangeIncludesBothBoundaryDays() throws Exception {
        insertLeapDaySales();
        assertBothReports("2024-02-28", "2024-02-29", 2 + 4);
    }

    @Test
    void sameDayRangeCoversThatWholeDay() throws Exception {
        insertLeapDaySales();
        assertBothReports("2024-02-29", "2024-02-29", 4);
        assertBothReports("2024-02-28 00:00:00", "2024-02-28 23:59:59", 2);
    }

    @Test
    void partialDayTimestampsKeepTheirTimeWindow() throws Exception {
        insertLeapDaySales();
        assertBothReports("2024-02-29 12:00:00", "2024-02-29 23:59:59", 4);
        assertBothReports("2024-02-28 00:00:00", "2024-02-28 00:00:00", 2); // one-second range
        assertBothReports("2024-02-27 23:59:59", "2024-02-27 23:59:59", 1); // end second covers .999999
        assertBothReports("2024-02-29 12:00:00", "2024-03-01", 4 + 8); // mixed: date-only end is the whole day
        report("sales", "2024-02-28 00:00:01", "2024-02-29 23:59:58").andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void omittedOrBlankDatesStillReportTheWholePeriod() throws Exception {
        insertLeapDaySales();
        assertBothReports(null, null, 1 + 2 + 4 + 8);
        assertBothReports("", " ", 1 + 2 + 4 + 8);
    }

    @Test
    void rangeWithNoSalesReturnsEmptyList() throws Exception {
        insertLeapDaySales();
        report("sales", "2025-01-01", "2025-12-31").andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        report("stock-usage", "2025-01-01", "2025-12-31").andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    @ParameterizedTest(name = "{0}: start={1} end={2}")
    @CsvSource(nullValues = "NULL", value = {
            // one date missing
            "sales,       2024-02-28,          NULL,                Provide both start and end",
            "stock-usage, NULL,                2024-02-29,          Provide both start and end",
            "sales,       '  ',                2024-02-29,          Provide both start and end",
            "stock-usage, 2024-02-28,          '',                  Provide both start and end",
            // formats Postgres would have accepted or guessed at
            "sales,       now,                 2024-02-29,          Invalid date",
            "stock-usage, yesterday,           today,               Invalid date",
            "sales,       2024/02/28,          2024/02/29,          Invalid date",
            "stock-usage, 02-28-2024,          02-29-2024,          Invalid date",
            "sales,       2024-2-28,           2024-02-29,          Invalid date",
            "stock-usage, 2024-02-28T00:00:00, 2024-02-29T23:59:59, Invalid date",
            "sales,       2024-02-28 00:00,    2024-02-29 23:59,    Invalid date",
            "stock-usage, 2024-02-28,          2024-02-29 12,       Invalid date",
            "sales,       12024-02-28,         12024-02-29,         Invalid date",
            "stock-usage, abc,                 xyz,                 Invalid date",
            "sales,       2024-02-28;DROP,     2024-02-29,          Invalid date",
            // well-formed but not real dates or times
            "stock-usage, 2023-02-29,          2023-03-01,          Invalid date",
            "sales,       2024-02-28,          2024-02-30,          Invalid date",
            "stock-usage, 2024-04-31,          2024-05-01,          Invalid date",
            "sales,       2024-13-01,          2024-13-02,          Invalid date",
            "stock-usage, 2024-00-10,          2024-01-10,          Invalid date",
            "sales,       2024-02-28 24:00:00, 2024-02-29 23:59:59, Invalid date",
            "stock-usage, 2024-02-28 00:00:00, 2024-02-29 23:60:00, Invalid date",
            // reversed
            "sales,       2024-02-29,          2024-02-28,          Start must not be after end",
            "stock-usage, 2024-03-01 00:00:00, 2024-02-29 23:59:59, Start must not be after end",
            "sales,       2024-02-28 14:00:00, 2024-02-28 10:00:00, Start must not be after end",
            "stock-usage, 2024-02-28 00:00:01, 2024-02-28 00:00:00, Start must not be after end",
            "sales,       2024-02-29,          2024-02-28 23:59:59, Start must not be after end",
    })
    void invalidRangesReturn400WithoutQueryingTheDatabase(String endpoint, String start, String end, String error)
            throws Exception {
        report(endpoint, start, end).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(error));
        db.verify(DatabaseConnection::open, never());
    }

    // #100: the single-purpose loaders return what the dashboard sections did.

    @Test
    void singlePurposeLoadersMatchTheDashboard() throws Exception {
        try (Connection c = DriverManager.getConnection(URL); Statement s = c.createStatement()) {
            s.execute("INSERT INTO receipt VALUES (1, TIMESTAMP '2024-01-01 10:00:00')");
            s.execute("INSERT INTO receipt_item VALUES (1, 1, 10, 2, 16.60), (2, 1, 20, 1, 4.40)");
        }
        var dashboard = repository.loadDashboard();
        assertThat(repository.loadSales()).extracting("ID", "quantity").containsExactly(tuple(10, 2L), tuple(20, 1L));
        assertThat(repository.loadSales()).hasSameSizeAs(dashboard.getSales());
        assertThat(repository.loadProductsUsed()).hasSameSizeAs(dashboard.getStockGraphRecord()).hasSize(3);
        assertThat(repository.loadRecentReceipts()).hasSize(2);
        assertThat(repository.loadMenu()).hasSameSizeAs(dashboard.getMenu());
        assertThat(repository.loadMenu().get(0).getIngredientIDs()).containsExactly(1, 2);
        assertThat(repository.loadMenu().get(1).getIngredientIDs()).containsExactly(3);
    }

    /** Documents #104: usage follows the CURRENT recipe, so a recipe edit rewrites past usage. */
    @Test
    void productUsageUsesTheCurrentRecipeNotTheRecipeAtSale() throws Exception {
        try (Connection c = DriverManager.getConnection(URL); Statement s = c.createStatement()) {
            s.execute("INSERT INTO receipt VALUES (1, TIMESTAMP '2024-01-01 10:00:00')");
            s.execute("INSERT INTO receipt_item VALUES (1, 1, 10, 1, 8.30)");
        }
        assertThat(repository.loadProductsUsed()).extracting("ID").containsExactlyInAnyOrder(1, 2);
        update(10, 10, List.of(3));
        assertThat(repository.loadProductsUsed()).extracting("ID").containsExactly(3);
    }
}
