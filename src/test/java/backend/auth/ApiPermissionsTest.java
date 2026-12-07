package backend.auth;

import static org.mockito.Mockito.mockStatic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import backend.api.ApiApplication;
import backend.database.DatabaseConnection;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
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

/**
 * Runs the real SecurityConfig filter chains with tokens signed by the app's own key and given claims by the real
 * StaffClaims, so they look like tokens from /oauth2/token. Allowed requests hit a throwaway embedded PostgreSQL;
 * the shared team database is never contacted.
 */
@SpringBootTest(classes = ApiApplication.class)
@AutoConfigureMockMvc
class ApiPermissionsTest {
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
        try (Connection c = pg.getPostgresDatabase().getConnection(); Statement s = c.createStatement()) {
            s.execute(Files.readString(Path.of("src/sql-scripts/sql/DesignSql.sql")));
        }
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        pg.close();
    }

    @BeforeEach
    void redirectDatabase() {
        db = mockStatic(DatabaseConnection.class);
        db.when(DatabaseConnection::open).thenAnswer(i -> pg.getPostgresDatabase().getConnection());
    }

    @AfterEach
    void restoreDatabase() {
        db.close();
    }

    /* ---- endpoint lists, the same ones the React app calls ---- */

    private static List<MockHttpServletRequestBuilder> managerReads() {
        return List.of(get("/api/manager/menu"), get("/api/manager/inventory"), get("/api/manager/menu/1/ingredients"),
                get("/api/manager/stock"), get("/api/manager/sales"), get("/api/manager/stock-usage"),
                get("/api/manager/receipts"), get("/api/manager/x-report"));
    }

    // only sent to roles that must be refused, so nothing is ever written
    private static List<MockHttpServletRequestBuilder> managerWrites() {
        return List.of(json(post("/api/manager/menu"), "{}"), json(put("/api/manager/menu/1"), "{}"),
                json(patch("/api/manager/menu/1/price"), "{\"priceCents\":100}"), delete("/api/manager/menu/1"),
                json(patch("/api/manager/stock/1"), "{\"delta\":1}"));
    }

    private static List<MockHttpServletRequestBuilder> kitchenReads() {
        return List.of(get("/api/kitchen/stock"), get("/api/kitchen/orders"));
    }

    private static List<MockHttpServletRequestBuilder> kitchenWrites() {
        return List.of(post("/api/kitchen/orders/1/complete"));
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String body) {
        return request.contentType(MediaType.APPLICATION_JSON).content(body);
    }

    /* ---- tokens ---- */

    private String tokenFor(String perms) {
        return sign(signingKey, staffClaims(perms, Instant.now(), Instant.now().plusSeconds(600)));
    }

    // claims exactly as StaffClaims adds them at login
    private JwtClaimsSet.Builder staffClaims(String perms, Instant issued, Instant expires) {
        JwsHeader.Builder header = JwsHeader.with(SignatureAlgorithm.RS256);
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder().subject("tester").issuedAt(issued).expiresAt(expires);
        StaffPrincipal staff = new StaffPrincipal(7, "tester", "x", perms);
        UsernamePasswordAuthenticationToken login =
                new UsernamePasswordAuthenticationToken(staff, null, staff.getAuthorities());
        staffClaims.customize(JwtEncodingContext.with(header, claims).principal(login)
                .tokenType(OAuth2TokenType.ACCESS_TOKEN).build());
        return claims;
    }

    private static String sign(JWKSource<SecurityContext> key, JwtClaimsSet.Builder claims) {
        JwsHeader header = JwsHeader.with(SignatureAlgorithm.RS256).build();
        return new NimbusJwtEncoder(key).encode(JwtEncoderParameters.from(header, claims.build())).getTokenValue();
    }

    private static MockHttpServletRequestBuilder bearer(MockHttpServletRequestBuilder request, String token) {
        return request.header("Authorization", "Bearer " + token);
    }

    /* ---- assertions ---- */

    private void expectStatus(List<MockHttpServletRequestBuilder> requests, String token, int expected)
            throws Exception {
        for (MockHttpServletRequestBuilder request : requests) {
            mvc.perform(token == null ? request : bearer(request, token)).andExpect(status().is(expected));
        }
    }

    private void expectAllowed(List<MockHttpServletRequestBuilder> reads, String token) throws Exception {
        expectStatus(reads, token, 200);
    }

    private void expectAllRejected(String token, int expected) throws Exception {
        expectStatus(managerReads(), token, expected);
        expectStatus(managerWrites(), token, expected);
        expectStatus(kitchenReads(), token, expected);
        expectStatus(kitchenWrites(), token, expected);
    }

    /* ---- no token ---- */

    @Test
    void unauthenticatedCannotReachManagerOrKitchen() throws Exception {
        expectAllRejected(null, 401);
        mvc.perform(get("/api/me")).andExpect(status().isUnauthorized());
    }

    /* ---- roles ---- */

    @Test
    void cashierCannotReachManagerOrKitchen() throws Exception {
        expectAllRejected(tokenFor("Cashier"), 403);
    }

    @Test
    void kitchenReachesKitchenButNotManager() throws Exception {
        String token = tokenFor("Kitchen");
        expectAllowed(kitchenReads(), token);
        // order 1 doesn't exist, so a 404 shows the request got past security without changing anything
        mvc.perform(bearer(post("/api/kitchen/orders/1/complete"), token)).andExpect(status().isNotFound());
        expectStatus(managerReads(), token, 403);
        expectStatus(managerWrites(), token, 403);
    }

    @Test
    void managerReachesManagerAndKitchen() throws Exception {
        String token = tokenFor("Manager");
        expectAllowed(managerReads(), token);
        expectAllowed(kitchenReads(), token);
        mvc.perform(bearer(post("/api/kitchen/orders/1/complete"), token)).andExpect(status().isNotFound());
        // writes reach ManagerApi, but the embedded database is empty, so each is refused there or changes nothing
        List<MockHttpServletRequestBuilder> writes = managerWrites();
        int[] expected = {400, 400, 404, 404, 404}; // add, update: bad body; price, delete, stock: no such row
        for (int i = 0; i < writes.size(); i++) {
            mvc.perform(bearer(writes.get(i), token)).andExpect(status().is(expected[i]));
        }
    }

    @Test
    void meReturnsTheSignedInStaffMember() throws Exception {
        mvc.perform(bearer(get("/api/me"), tokenFor("Kitchen"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(7)).andExpect(jsonPath("$.name").value("tester"))
                .andExpect(jsonPath("$.perms").value("Kitchen"));
    }

    @Test
    void tokenWithoutRolesIsForbidden() throws Exception {
        String token = sign(signingKey, JwtClaimsSet.builder().subject("tester").issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(600)));
        expectAllRejected(token, 403);
    }

    /* ---- bad tokens: every one is a 401, even on public endpoints, so the app knows to log in again ---- */

    private void expectBadToken(String token) throws Exception {
        expectAllRejected(token, 401);
        mvc.perform(bearer(get("/api/me"), token)).andExpect(status().isUnauthorized());
        mvc.perform(bearer(get("/api/menu"), token)).andExpect(status().isUnauthorized());
    }

    @Test
    void expiredTokenIsRejected() throws Exception {
        // past the decoder's 60 second clock skew allowance
        Instant expired = Instant.now().minusSeconds(300);
        expectBadToken(sign(signingKey, staffClaims("Manager", expired.minusSeconds(600), expired)));
    }

    @Test
    void tokenSignedByAnotherKeyIsRejected() throws Exception {
        // what an old token looks like after a restart makes a new signing key
        RSAKey otherKey = new RSAKeyGenerator(2048).keyID("other").generate();
        JWKSource<SecurityContext> other = new ImmutableJWKSet<>(new JWKSet(otherKey));
        expectBadToken(sign(other, staffClaims("Manager", Instant.now(), Instant.now().plusSeconds(600))));
    }

    @Test
    void tamperedTokenIsRejected() throws Exception {
        // cashier token with its payload swapped for a manager one, the signature no longer matches
        String[] cashier = tokenFor("Cashier").split("\\.");
        String[] manager = tokenFor("Manager").split("\\.");
        expectBadToken(cashier[0] + "." + manager[1] + "." + cashier[2]);
    }

    @Test
    void unsignedTokenIsRejected() throws Exception {
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        String header = b64.encodeToString("{\"alg\":\"none\"}".getBytes());
        String payload = tokenFor("Manager").split("\\.")[1];
        expectBadToken(header + "." + payload + ".");
    }

    @Test
    void malformedTokenIsRejected() throws Exception {
        expectBadToken("not-a-jwt");
    }

    /* ---- public customer endpoints ---- */

    @Test
    void customerEndpointsArePublic() throws Exception {
        mvc.perform(get("/api/menu")).andExpect(status().isOk());
        mvc.perform(get("/api/top-sellers")).andExpect(status().isOk());
        // empty cart is refused by CashierApi itself (400 FAILURE), not by security, and nothing is written
        mvc.perform(json(post("/api/checkout"), "{\"locationId\":1,\"items\":[]}")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.outcome").value("FAILURE"));
    }

    // Staff checkout roles through the real security chain; an empty cart is 400 once authorized,
    // so an authorized request is told apart from a refused one without writing anything
    @Test
    void staffCheckoutNeedsACashierOrManagerToken() throws Exception {
        String staffOrder = "{\"locationId\":1,\"staff\":true,\"lines\":[]}";
        mvc.perform(json(post("/api/checkout"), staffOrder)).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.outcome").value("FAILURE"));
        mvc.perform(bearer(json(post("/api/checkout"), staffOrder), tokenFor("Kitchen")))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.outcome").value("FAILURE"));
        mvc.perform(bearer(json(post("/api/checkout"), staffOrder), tokenFor("Cashier")))
                .andExpect(status().isBadRequest());
        mvc.perform(bearer(json(post("/api/checkout"), staffOrder), tokenFor("Manager")))
                .andExpect(status().isBadRequest());
        // anonymous kiosk ordering is still public (refused only for the empty cart)
        mvc.perform(json(post("/api/checkout"), "{\"locationId\":1,\"lines\":[]}")).andExpect(status().isBadRequest());
    }

    @Test
    void cashierCanStillUseTheCustomerEndpoints() throws Exception {
        mvc.perform(bearer(get("/api/menu"), tokenFor("Cashier"))).andExpect(status().isOk());
    }
}
