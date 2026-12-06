package backend.auth;

import static org.mockito.Mockito.mockStatic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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

/** Roles on the recommendation endpoints through the real SecurityConfig and the real app context. */
@SpringBootTest(classes = ApiApplication.class)
@AutoConfigureMockMvc
class RecommendationPermissionsTest {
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

    /** Bearer header for a token carrying the given permissions, built as the login would. */
    private String bearer(String perms) {
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder().subject("tester").issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(600));
        StaffPrincipal staff = new StaffPrincipal(7, "tester", "x", perms);
        staffClaims.customize(JwtEncodingContext.with(JwsHeader.with(SignatureAlgorithm.RS256), claims)
                .principal(new UsernamePasswordAuthenticationToken(staff, null, staff.getAuthorities()))
                .tokenType(OAuth2TokenType.ACCESS_TOKEN).build());
        JwsHeader header = JwsHeader.with(SignatureAlgorithm.RS256).build();
        return "Bearer " + new NimbusJwtEncoder(signingKey).encode(JwtEncoderParameters.from(header, claims.build()))
                .getTokenValue();
    }

    @Test
    void stockRecommendationsNeedManager() throws Exception {
        mvc.perform(get("/api/manager/stock-recommendations")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/manager/stock-recommendations").header("Authorization", bearer("Cashier")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/manager/stock-recommendations").header("Authorization", bearer("Kitchen")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/manager/stock-recommendations").header("Authorization", bearer("Manager")))
                .andExpect(status().isOk());
    }

    @Test
    void topSellersArePublicAndMappedOnce() throws Exception {
        mvc.perform(get("/api/top-sellers")).andExpect(status().isOk());
    }
}
