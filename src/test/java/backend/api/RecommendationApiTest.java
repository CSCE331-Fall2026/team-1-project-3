package backend.api;

import static org.mockito.Mockito.mockStatic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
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

/** Stock recommendations and top sellers against a throwaway PostgreSQL built from DesignSql.sql. */
class RecommendationApiTest {
    private static EmbeddedPostgres pg;
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new RecommendationApi())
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
        run(Files.readString(Path.of("src/sql-scripts/sql/DesignSql.sql")));
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    /** Runs SQL on the embedded database. */
    private void run(String sql) throws Exception {
        try (Connection c = pg.getPostgresDatabase().getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    /** Inventory 1..6 (6 has no recipe); items 11..15 use inventory 1..5; one receipt yesterday sells 1,14,14,14,0. */
    private void seedStock() throws Exception {
        run("INSERT INTO category (category_id, name) VALUES (1, 'Main'), (2, 'Side'), (3, 'Entree');"
                + "INSERT INTO inventory (inventory_id, name, stock, min_stock) VALUES (1, 'Low', 2, 5),"
                + "(2, 'RunsOut', 5, 0), (3, 'Fine', 30, 0), (4, 'Over', 500, 10), (5, 'Idle', 20, 5),"
                + "(6, 'Orphan', 9, 0);"
                + "INSERT INTO item (item_id, category_id, price, name) VALUES (11, 1, 5, 'A'), (12, 1, 5, 'B'),"
                + "(13, 1, 5, 'C'), (14, 1, 5, 'D'), (15, 1, 5, 'E');"
                + "INSERT INTO ingredient_list VALUES (11, 1), (12, 2), (13, 3), (14, 4), (15, 5);"
                + "INSERT INTO receipt (receipt_id, receipt_timestamp) VALUES (1, CURRENT_TIMESTAMP - INTERVAL '1 day');"
                + "INSERT INTO receipt_item (receipt_id, item_id, quantity, price_at_sale) VALUES (1, 11, 1, 5),"
                + "(1, 12, 14, 5), (1, 13, 14, 5), (1, 14, 14, 5);");
    }

    @Test
    void eachCategoryHasMeasurableJustification() throws Exception {
        seedStock();
        mvc.perform(get("/api/manager/stock-recommendations")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].recommendation").value("STOCK_MORE")) // below minimum
                .andExpect(jsonPath("$[0].suggestedOrder").value(3)) // up to min 5
                .andExpect(jsonPath("$[0].unitsUsed").value(1))
                .andExpect(jsonPath("$[1].recommendation").value("STOCK_MORE")) // 5 days left
                .andExpect(jsonPath("$[1].daysOfStockLeft").value(5.0))
                .andExpect(jsonPath("$[1].avgDailyUsage").value(1.0))
                .andExpect(jsonPath("$[1].suggestedOrder").value(9)) // 14 days = 14, minus stock 5
                .andExpect(jsonPath("$[1].reason").isNotEmpty())
                .andExpect(jsonPath("$[2].recommendation").value("MAINTAIN"))
                .andExpect(jsonPath("$[2].daysOfStockLeft").value(30.0))
                .andExpect(jsonPath("$[2].suggestedOrder").value(0))
                .andExpect(jsonPath("$[3].recommendation").value("STOCK_LESS")) // 500 days, 50x min
                .andExpect(jsonPath("$[4].recommendation").value("STOCK_LESS")) // no use, above min
                .andExpect(jsonPath("$[4].daysOfStockLeft").doesNotExist())
                .andExpect(jsonPath("$[5].recommendation").value("INSUFFICIENT_DATA")); // no recipe
    }

    @Test
    void noReceiptsInWindowIsInsufficientData() throws Exception {
        seedStock();
        run("UPDATE receipt SET receipt_timestamp = CURRENT_TIMESTAMP - INTERVAL '30 days'");
        mvc.perform(get("/api/manager/stock-recommendations?days=14")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].recommendation").value("INSUFFICIENT_DATA"))
                .andExpect(jsonPath("$[2].recommendation").value("INSUFFICIENT_DATA"));
        mvc.perform(get("/api/manager/stock-recommendations?days=60")).andExpect(status().isOk())
                .andExpect(jsonPath("$[1].recommendation").value("MAINTAIN")); // 14/60 per day, 21 days left
    }

    @Test
    void badDaysIs400() throws Exception {
        for (String days : new String[] {"0", "-1", "366", "abc"}) {
            mvc.perform(get("/api/manager/stock-recommendations?days=" + days)).andExpect(status().isBadRequest());
        }
        mvc.perform(get("/api/manager/stock-recommendations?days=0")).andExpect(jsonPath("$.error").isNotEmpty());
    }

    @Test
    void readingNeverChangesStock() throws Exception {
        seedStock();
        mvc.perform(get("/api/manager/stock-recommendations")).andExpect(status().isOk());
        mvc.perform(get("/api/manager/stock-recommendations")).andExpect(jsonPath("$[0].stock").value(2));
    }

    @Test
    void topSellersEmptyWithoutSales() throws Exception {
        seedStock();
        run("DELETE FROM receipt");
        mvc.perform(get("/api/top-sellers")).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
    }

    @Test
    void topSellersBreakTiesByItemIdAndSkipInactiveSeasonalAndOld() throws Exception {
        seedStock();
        run("INSERT INTO item (item_id, category_id, price, name, active) VALUES (16, 1, 5, 'Inactive', FALSE);"
                + "INSERT INTO item (item_id, category_id, price, name, active_from, active_to) "
                + "VALUES (17, 2, 5, 'OffSeason', TO_CHAR(CURRENT_DATE + 10, 'MM-DD'), TO_CHAR(CURRENT_DATE + 10, 'MM-DD')), (18, 2, 5, 'Side', '01-01', '12-31');"
                + "INSERT INTO receipt (receipt_id, receipt_timestamp) VALUES (2, CURRENT_TIMESTAMP - INTERVAL '40 days');"
                + "INSERT INTO receipt_item (receipt_id, item_id, quantity, price_at_sale) VALUES "
                + "(1, 16, 100, 5), (1, 17, 100, 5), (1, 18, 3, 5), (2, 18, 500, 5), (2, 13, 500, 5), (1, 15, 14, 5)");
        // category 1: items 12, 13, 14, 15 all sold 14 (item 11 sold 1): tie goes to item 12
        mvc.perform(get("/api/top-sellers")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].categoryId").value(1)).andExpect(jsonPath("$[0].id").value(12))
                .andExpect(jsonPath("$[0].name").value("B")).andExpect(jsonPath("$[0].value").value(14))
                .andExpect(jsonPath("$[1].categoryId").value(2)).andExpect(jsonPath("$[1].id").value(18))
                .andExpect(jsonPath("$[1].value").value(3));
    }
}
