package backend.database;

import static org.assertj.core.api.Assertions.assertThat;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Issue #59: CashierRepository.availableOn evaluated by PostgreSQL on fixed dates, with the item table's char(5)
 * column types. Runs against a throwaway embedded PostgreSQL; the shared database is never contacted.
 */
class SeasonalAvailabilityTest {
    private static EmbeddedPostgres pg;

    @BeforeAll
    static void startPostgres() throws Exception {
        pg = EmbeddedPostgres.builder().start();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        pg.close();
    }

    private static boolean available(String from, String to, String date) throws Exception {
        String sql = "SELECT " + CashierRepository.availableOn("DATE '" + date + "'")
                + " FROM (SELECT CAST(? AS char(5)) AS active_from, CAST(? AS char(5)) AS active_to) AS item";
        try (Connection c = pg.getPostgresDatabase().getConnection(); PreparedStatement s = c.prepareStatement(sql)) {
            s.setString(1, from);
            s.setString(2, to);
            try (ResultSet r = s.executeQuery()) {
                r.next();
                return r.getBoolean(1);
            }
        }
    }

    @Test
    void schemaDefaultWindowIsYearRound() throws Exception {
        for (String date : new String[] {"2026-01-01", "2026-06-15", "2026-12-31", "2028-02-29"})
            assertThat(available("01-01", "12-31", date)).as(date).isTrue();
    }

    @Test
    void sameYearWindowIncludesBothEnds() throws Exception {
        assertThat(available("06-01", "08-31", "2026-05-31")).isFalse();
        assertThat(available("06-01", "08-31", "2026-06-01")).isTrue();
        assertThat(available("06-01", "08-31", "2026-07-15")).isTrue();
        assertThat(available("06-01", "08-31", "2026-08-31")).isTrue();
        assertThat(available("06-01", "08-31", "2026-09-01")).isFalse();
    }

    @Test
    void windowCrossingNewYearWraps() throws Exception {
        assertThat(available("11-15", "01-15", "2026-11-14")).isFalse();
        assertThat(available("11-15", "01-15", "2026-11-15")).isTrue();
        assertThat(available("11-15", "01-15", "2026-12-31")).isTrue();
        assertThat(available("11-15", "01-15", "2027-01-01")).isTrue();
        assertThat(available("11-15", "01-15", "2027-01-15")).isTrue();
        assertThat(available("11-15", "01-15", "2027-01-16")).isFalse();
        assertThat(available("11-15", "01-15", "2026-07-04")).isFalse();
    }

    @Test
    void singleDayWindows() throws Exception {
        assertThat(available("10-31", "10-31", "2026-10-31")).isTrue();
        assertThat(available("10-31", "10-31", "2026-10-30")).isFalse();
        assertThat(available("10-31", "10-31", "2026-11-01")).isFalse();
        // Wrap from the last to the first day of the year.
        assertThat(available("12-31", "01-01", "2026-12-31")).isTrue();
        assertThat(available("12-31", "01-01", "2027-01-01")).isTrue();
        assertThat(available("12-31", "01-01", "2027-01-02")).isFalse();
    }

    @Test
    void leapDay() throws Exception {
        assertThat(available("02-01", "02-29", "2028-02-29")).isTrue();
        assertThat(available("02-01", "02-28", "2028-02-29")).isFalse();
        assertThat(available("02-29", "03-01", "2027-02-28")).isFalse();
        assertThat(available("02-29", "03-01", "2027-03-01")).isTrue();
    }
}
