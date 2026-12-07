package backend.api;

import static org.mockito.Mockito.mockStatic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import backend.database.DatabaseConnection;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * GET /api/top-sellers against a throwaway PostgreSQL built from DesignSql.sql: one best seller per category among
 * items on today's menu, future-dated receipts ignored, ties to the lowest item ID, and the JSON fields the customer
 * screen reads. The shared team database is never contacted.
 */
class TopSellersTest {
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
            s.execute("INSERT INTO category (category_id, name) VALUES (1, 'Main'), (2, 'Side'), (3, 'Drink')");
        }
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private static void sql(String... statements) throws Exception {
        try (Connection c = pg.getPostgresDatabase().getConnection(); Statement s = c.createStatement()) {
            for (String q : statements)
                s.execute(q);
        }
    }

    /** A receipt dated {@code when} (SQL expression) selling {@code quantity} of {@code itemId}. */
    private static String sale(String when, int itemId, int quantity) {
        return "WITH r AS (INSERT INTO receipt (receipt_timestamp, status) VALUES (" + when + ", 'COMPLETED') "
                + "RETURNING receipt_id) INSERT INTO receipt_item (receipt_id, item_id, quantity, price_at_sale) "
                + "SELECT receipt_id, " + itemId + ", " + quantity + ", 1 FROM r";
    }

    @Test
    void bestSellerPerCategoryOnTodaysMenu() throws Exception {
        String yesterday = "LOCALTIMESTAMP - INTERVAL '1 day'";
        String nextMonth = "LOCALTIMESTAMP + INTERVAL '30 days'";
        sql("INSERT INTO item (item_id, category_id, price, name) VALUES (1, 1, 5, 'A'), (2, 1, 5, 'B'), "
                + "(6, 2, 5, 'F'), (8, 3, 2, 'H')",
                "INSERT INTO item (item_id, category_id, price, name, active) VALUES (3, 1, 5, 'Retired', FALSE)",
                // D is out of season today; E is a seasonal item whose window includes today
                "INSERT INTO item (item_id, category_id, price, name, active_from, active_to) VALUES "
                        + "(4, 1, 5, 'D', TO_CHAR(CURRENT_DATE + 2, 'MM-DD'), TO_CHAR(CURRENT_DATE + 2, 'MM-DD')), "
                        + "(5, 2, 5, 'E', TO_CHAR(CURRENT_DATE - 1, 'MM-DD'), TO_CHAR(CURRENT_DATE + 1, 'MM-DD'))",
                sale(yesterday, 1, 3), sale(yesterday, 2, 3), // tie: the lower ID wins
                sale(yesterday, 3, 10), sale(yesterday, 4, 10), // not on today's menu
                sale(yesterday, 5, 2), sale(yesterday, 6, 1),
                sale(nextMonth, 2, 50), sale(nextMonth, 6, 50), sale(nextMonth, 8, 5)); // future-dated, ignored

        mvc.perform(get("/api/top-sellers")).andExpect(status().isOk()).andExpect(content().json(
                "[{\"categoryId\":1,\"id\":1,\"name\":\"A\",\"value\":3},"
                        + "{\"categoryId\":2,\"id\":5,\"name\":\"E\",\"value\":2}]",
                true));
    }

    @Test
    void noSalesIsAnEmptyList() throws Exception {
        sql("INSERT INTO item (item_id, category_id, price, name) VALUES (1, 1, 5, 'A')");
        mvc.perform(get("/api/top-sellers")).andExpect(status().isOk()).andExpect(content().json("[]", true));
    }
}
