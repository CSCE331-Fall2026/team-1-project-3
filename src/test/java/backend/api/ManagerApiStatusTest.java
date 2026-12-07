package backend.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mockStatic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Status codes and rollback of the manager write endpoints, against a throwaway PostgreSQL built from DesignSql.sql
 * (real foreign keys). The shared team database is never contacted.
 */
class ManagerApiStatusTest {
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
            s.execute("INSERT INTO category (category_id, name) VALUES (1, 'Main'), (2, 'Side')");
            s.execute("INSERT INTO inventory (inventory_id, name, stock) VALUES (1, 'Chicken', 10), (2, 'Rice', 5)");
            s.execute("INSERT INTO item (item_id, category_id, price, name) VALUES (10, 1, 8.30, 'Orange Chicken')");
            s.execute("INSERT INTO ingredient_list VALUES (10, 1)");
        }
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private ResultActions send(MockHttpServletRequestBuilder request, String json) throws Exception {
        return mvc.perform(request.contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private static String item(int id, int category, String ingredients) {
        return "{\"itemId\":" + id + ",\"categoryId\":" + category + ",\"priceCents\":500,\"name\":\"New\","
                + "\"ingredientIds\":" + ingredients + "}";
    }

    private int count(String sql) throws Exception {
        try (Connection c = pg.getPostgresDatabase().getConnection(); Statement s = c.createStatement();
                ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getInt(1);
        }
    }

    @Test
    void addMenuItemSucceedsWith201() throws Exception {
        send(post("/api/manager/menu"), item(11, 2, "[1,2,2]")).andExpect(status().isCreated());
        assertThat(count("SELECT COUNT(*) FROM ingredient_list WHERE item_id = 11")).isEqualTo(2);
    }

    @Test
    void addMenuItemRejectsBadInputWith400AndWritesNothing() throws Exception {
        send(post("/api/manager/menu"), item(11, 99, "[1]")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").isNotEmpty());
        send(post("/api/manager/menu"), item(11, 2, "[1,999]")).andExpect(status().isBadRequest());
        send(post("/api/manager/menu"), item(11, 2, "[1,null]")).andExpect(status().isBadRequest());
        send(post("/api/manager/menu"), "{\"itemId\":11,\"categoryId\":2,\"priceCents\":500}")
                .andExpect(status().isBadRequest());
        assertThat(count("SELECT COUNT(*) FROM item")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM ingredient_list")).isEqualTo(1);
    }

    @Test
    void addMenuItemWithTakenIdIs409() throws Exception {
        send(post("/api/manager/menu"), item(10, 2, "[1]")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").isNotEmpty());
    }

    @Test
    void updateMenuItemStatuses() throws Exception {
        send(put("/api/manager/menu/10"), item(10, 2, "[2]")).andExpect(status().isOk());
        send(put("/api/manager/menu/99"), item(99, 2, "[2]")).andExpect(status().isNotFound());
        send(put("/api/manager/menu/10"), item(10, 99, "[2]")).andExpect(status().isBadRequest());
        send(put("/api/manager/menu/10"), item(10, 2, "[999]")).andExpect(status().isBadRequest());
        // the failed updates rolled back: category and recipe are those of the one successful update
        assertThat(count("SELECT category_id FROM item WHERE item_id = 10")).isEqualTo(2);
        assertThat(count("SELECT inventory_id FROM ingredient_list WHERE item_id = 10")).isEqualTo(2);
    }

    @Test
    void failedUpdateKeepsOriginalRecipe() throws Exception {
        send(put("/api/manager/menu/10"), item(10, 2, "[999]")).andExpect(status().isBadRequest());
        assertThat(count("SELECT inventory_id FROM ingredient_list WHERE item_id = 10")).isEqualTo(1);
        assertThat(count("SELECT category_id FROM item WHERE item_id = 10")).isEqualTo(1);
    }

    @Test
    void removeMenuItemStatuses() throws Exception {
        mvc.perform(delete("/api/manager/menu/10")).andExpect(status().isOk());
        mvc.perform(delete("/api/manager/menu/10")).andExpect(status().isNotFound());
        mvc.perform(delete("/api/manager/menu/99")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").isNotEmpty());
    }

    @Test
    void priceChangeStatuses() throws Exception {
        send(patch("/api/manager/menu/10/price"), "{\"priceCents\":900}").andExpect(status().isOk())
                .andExpect(jsonPath("$.priceCents").value(900));
        send(patch("/api/manager/menu/99/price"), "{\"priceCents\":900}").andExpect(status().isNotFound());
        send(patch("/api/manager/menu/10/price"), "{\"priceCents\":-1}").andExpect(status().isBadRequest());
        send(patch("/api/manager/menu/10/price"), "{}").andExpect(status().isBadRequest());
    }

    @Test
    void stockChangeStatuses() throws Exception {
        send(patch("/api/manager/stock/1"), "{\"delta\":5}").andExpect(status().isOk())
                .andExpect(jsonPath("$.stock").value(15));
        send(patch("/api/manager/stock/99"), "{\"delta\":5}").andExpect(status().isNotFound());
        send(patch("/api/manager/stock/1"), "{\"delta\":-16}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").isNotEmpty());
        send(patch("/api/manager/stock/1"), "{\"delta\":100000000}").andExpect(status().isBadRequest());
        send(patch("/api/manager/stock/1"), "{}").andExpect(status().isBadRequest());
        send(patch("/api/manager/stock/1"), "{\"delta\":\"abc\"}").andExpect(status().isBadRequest());
        assertThat(count("SELECT stock FROM inventory WHERE inventory_id = 1")).isEqualTo(15);
    }
}
