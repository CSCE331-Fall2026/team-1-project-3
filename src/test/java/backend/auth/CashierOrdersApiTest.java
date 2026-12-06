package backend.auth;

import static org.mockito.Mockito.mockStatic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import backend.api.ApiApplication;
import backend.database.DatabaseConnection;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.token.JwtEncodingContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** GET /api/cashier/orders through the real security chain against a throwaway PostgreSQL. */
@SpringBootTest(classes = ApiApplication.class)
@AutoConfigureMockMvc
class CashierOrdersApiTest {
    private static EmbeddedPostgres pg;

    @Autowired
    private MockMvc mvc;
    @Autowired
    private JWKSource<SecurityContext> signingKey;
    @Autowired
    private StaffClaims staffClaims;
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
            s.execute("INSERT INTO location VALUES (1, 'A', 'B', 'TX'), (2, 'C', 'D', 'TX')");
            s.execute("INSERT INTO category (category_id, name) VALUES (1, 'Main')");
            s.execute("INSERT INTO item (item_id, category_id, price, name) VALUES (10, 1, 8.30, 'Orange Chicken'), "
                    + "(11, 1, 2.00, 'Rice')");
            s.execute("INSERT INTO receipt (receipt_id, location_id, receipt_timestamp, status) VALUES "
                    + "(1, 1, '2026-12-01 10:00:00', 'COMPLETED'), (2, 1, '2026-12-01 11:00:00', 'PENDING'), "
                    + "(3, 2, '2026-12-01 12:00:00', 'PENDING')");
            s.execute("INSERT INTO receipt_item (receipt_id, item_id, quantity, price_at_sale) VALUES "
                    + "(1, 10, 1, 8.30), (2, 10, 2, 16.60), (2, 11, 1, 2.00), (3, 11, 1, 2.00)");
        }
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private String tokenFor(String perms) {
        Instant now = Instant.now();
        JwsHeader.Builder header = JwsHeader.with(SignatureAlgorithm.RS256);
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder().subject("t").issuedAt(now).expiresAt(now.plusSeconds(600));
        StaffPrincipal staff = new StaffPrincipal(7, "tester", "x", perms);
        UsernamePasswordAuthenticationToken login =
                new UsernamePasswordAuthenticationToken(staff, null, staff.getAuthorities());
        staffClaims.customize(JwtEncodingContext.with(header, claims).principal(login)
                .tokenType(OAuth2TokenType.ACCESS_TOKEN).build());
        return new NimbusJwtEncoder(signingKey)
                .encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(), claims.build()))
                .getTokenValue();
    }

    private MockHttpServletRequestBuilder as(String perms, String url) {
        return get(url).header("Authorization", "Bearer " + tokenFor(perms));
    }

    @Test
    void noTokenIs401AndKitchenIs403() throws Exception {
        mvc.perform(get("/api/cashier/orders")).andExpect(status().isUnauthorized());
        mvc.perform(as("Kitchen", "/api/cashier/orders")).andExpect(status().isForbidden());
    }

    @Test
    void cashierAndManagerGetNewestFirstWithLines() throws Exception {
        for (String role : new String[] { "Cashier", "Manager" }) {
            mvc.perform(as(role, "/api/cashier/orders")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.length()").value(3))
                    .andExpect(jsonPath("$[0].orderId").value(3))
                    .andExpect(jsonPath("$[1].orderId").value(2))
                    .andExpect(jsonPath("$[1].status").value("PENDING"))
                    .andExpect(jsonPath("$[1].totalCents").value(1860))
                    .andExpect(jsonPath("$[1].items.length()").value(2))
                    .andExpect(jsonPath("$[1].items[0].name").value("Orange Chicken"))
                    .andExpect(jsonPath("$[1].items[0].quantity").value(2))
                    .andExpect(jsonPath("$[1].items[0].lineTotalCents").value(1660))
                    .andExpect(jsonPath("$[2].status").value("COMPLETED"));
        }
    }

    @Test
    void limitAndLocationFilter() throws Exception {
        mvc.perform(as("Cashier", "/api/cashier/orders?limit=1")).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].orderId").value(3));
        mvc.perform(as("Cashier", "/api/cashier/orders?locationId=1")).andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].orderId").value(2));
    }

    @Test
    void badLimitIs400() throws Exception {
        for (String limit : new String[] { "0", "101", "-1", "abc" })
            mvc.perform(as("Cashier", "/api/cashier/orders?limit=" + limit)).andExpect(status().isBadRequest());
    }

    /** application.properties turns accept-float-as-int off: a fractional or "2.0" count is a 400, not truncated. */
    @Test
    void floatsForIntegerFieldsAreRejected() throws Exception {
        for (String delta : new String[] { "1.5", "2.0" })
            mvc.perform(as("Manager", "/api/manager/stock/1").with(r -> {
                r.setMethod("PATCH");
                return r;
            }).contentType("application/json").content("{\"delta\":" + delta + "}"))
                    .andExpect(status().isBadRequest());
    }
}
