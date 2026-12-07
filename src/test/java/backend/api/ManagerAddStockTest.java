package backend.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mockStatic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import backend.database.DatabaseConnection;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * POST /api/manager/stock (add ingredient) against a throwaway PostgreSQL built from DesignSql.sql. Bad input must be
 * a 400 with nothing written, a taken ID a 409, never a 500. The shared team database is never contacted.
 */
class ManagerAddStockTest {
    private static EmbeddedPostgres pg;
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new ManagerApi())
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
            s.execute("INSERT INTO inventory (inventory_id, name, stock) VALUES (1, 'Chicken', 10)");
        }
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private ResultActions add(String json) throws Exception {
        return mvc.perform(post("/api/manager/stock").contentType(MediaType.APPLICATION_JSON).content(json));
    }

    /** A valid body with one field replaced; pass the field's raw JSON value (or null to drop the field). */
    private static String body(String field, String value) {
        String[][] fields = { { "inventoryId", "5" }, { "name", "\"Tofu\"" }, { "nutrition", "\"Protein\"" },
                { "stock", "20" }, { "minStock", "4" }, { "unitSize", "1.5" }, { "nextShipment", "\"2026-12-31\"" },
                { "shelfLife", "\"2027-01-15 08:30:00\"" } };
        StringBuilder json = new StringBuilder("{");
        for (String[] f : fields) {
            String v = f[0].equals(field) ? value : f[1];
            if (v == null) continue;
            if (json.length() > 1) json.append(',');
            json.append('"').append(f[0]).append("\":").append(v);
        }
        return json.append('}').toString();
    }

    private String one(String sql) throws Exception {
        try (Connection c = pg.getPostgresDatabase().getConnection(); Statement s = c.createStatement();
                ResultSet r = s.executeQuery(sql)) {
            return r.next() ? r.getString(1) : null;
        }
    }

    @Test
    void addsIngredientWith201AndAcceptsDateOrDateTime() throws Exception {
        add(body(null, null)).andExpect(status().isCreated()).andExpect(jsonPath("$.added").value(true));
        assertThat(one("SELECT name || '|' || stock || '|' || min_stock || '|' || next_shipment || '|' || shelf_life "
                + "FROM inventory WHERE inventory_id = 5"))
                .isEqualTo("Tofu|20|4|2026-12-31 00:00:00|2027-01-15 08:30:00");
    }

    @Test
    void optionalFieldsMayBeOmitted() throws Exception {
        add("{\"inventoryId\":6,\"name\":\"Salt\",\"stock\":0,\"minStock\":0}").andExpect(status().isCreated());
        assertThat(one("SELECT COALESCE(next_shipment::text, 'none') FROM inventory WHERE inventory_id = 6"))
                .isEqualTo("none");
    }

    @Test
    void badInputIs400AndWritesNothing() throws Exception {
        String[][] bad = {
                { "stock", null }, { "minStock", null }, { "stock", "-1" }, { "minStock", "-1" },
                { "stock", "100000000" }, { "minStock", "100000000" }, { "inventoryId", null }, { "inventoryId", "0" },
                { "inventoryId", "-3" }, { "name", null }, { "name", "\"   \"" }, { "name", "\"" + "x".repeat(65) + "\"" },
                { "nutrition", "\"" + "x".repeat(129) + "\"" }, { "unitSize", "-1" },
                { "nextShipment", "\"tomorrow\"" }, { "nextShipment", "\"2026-02-30\"" },
                { "shelfLife", "\"2026-12-31T00:00:00\"" }, { "shelfLife", "\"12/31/2026\"" } };
        for (String[] b : bad)
            add(body(b[0], b[1])).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").isNotEmpty());
        assertThat(one("SELECT COUNT(*) FROM inventory")).isEqualTo("1");
    }

    @Test
    void takenIdIs409() throws Exception {
        add(body("inventoryId", "1")).andExpect(status().isConflict()).andExpect(jsonPath("$.error").isNotEmpty());
        assertThat(one("SELECT name FROM inventory WHERE inventory_id = 1")).isEqualTo("Chicken");
    }
}
