package com.nivas.flow;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;

import db.migration.V7_1__backfill_listing_refs;

/**
 * BE1-03 on a 60-listing fixture written at schema version 7, before refs
 * (UAT-018, UAT-132): afterwards every listing has a unique valid ref, every
 * listing in a known city has its canonical spelling, closed listings have a
 * closed time, unknown cities are reported and left, and a second run changes
 * nothing. Also BE1-09's V8: every verified badge is withdrawn.
 */
@RequiresDocker
class BackfillMigrationIT {

    private static final String[] LOCATIONS = { "classpath:db/messaging", "classpath:db/migration" };

    static PostgreSQLContainer<?> postgres;
    static JdbcTemplate jdbc;

    @BeforeAll
    static void migrateWithFixture() {
        postgres = new PostgreSQLContainer<>(DockerImageName.parse(Containers.POSTGRES_IMAGE));
        postgres.start();
        Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations(LOCATIONS).target("7").load().migrate();
        jdbc = new JdbcTemplate(new SingleConnectionDataSource(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword(), true));

        // 60 listings as round 1 left them: free-text cities in every casing and
        // alias, two test cities, every status, no refs.
        List<String> cities = List.of("Bengaluru", "bengaluru", "BENGALURU", "Bangalore", " Pune ", "pune",
                "Mumbai", "bombay", "Gurgaon", "new delhi", "qatown18588", "qacityf0143");
        List<String> statuses = List.of("ACTIVE", "ACTIVE", "DRAFT", "RENTED", "SOLD", "ARCHIVED", "EXPIRED",
                "PENDING_REVIEW", "ACTIVE", "ACTIVE");
        for (int i = 0; i < 60; i++) {
            String status = statuses.get(i % statuses.size());
            jdbc.update("""
                    INSERT INTO properties (owner_id, title, listing_type, property_type, status, price, city, state,
                                            published_at, updated_at, verified, verified_at)
                    VALUES (gen_random_uuid(), ?, 'RENT', 'APARTMENT', ?, 30000, ?, 'Somewhere',
                            CASE WHEN ? <> 'DRAFT' AND ? <> 'PENDING_REVIEW' THEN now() - interval '30 days' END,
                            now() - interval '1 day' * ?, ?, CASE WHEN ? THEN now() - interval '20 days' END)
                    """, "Fixture listing " + i, status, cities.get(i % cities.size()), status, status, i,
                    i % 4 == 0, i % 4 == 0);
        }

        // BE1-16's V12: two of the listings belong to an agent, one to an owner with a profile.
        jdbc.update("""
                INSERT INTO seller_profiles (user_id, full_name, role, source_version, seller_type)
                SELECT owner_id, 'Agent ' || title, 'AGENT', 1, 'AGENT' FROM properties
                WHERE title IN ('Fixture listing 1', 'Fixture listing 2')
                """);
        jdbc.update("""
                INSERT INTO seller_profiles (user_id, full_name, role, source_version, seller_type)
                SELECT owner_id, 'Owner ' || title, 'OWNER', 1, 'OWNER' FROM properties
                WHERE title = 'Fixture listing 3'
                """);

        // V16: a disabled seller, one who only typed the same reason, and a disabled one with nothing to show it.
        seller("Disabled", null, "Fixture listing 5");
        seller("Typed it", "+919800000009", "Fixture listing 15");
        seller("Not found", null, null);

        Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations(LOCATIONS).load().migrate();
    }

    private static void seller(String name, String phone, String archivedListing) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO seller_profiles (user_id, full_name, phone, role, source_version, seller_type) "
                + "VALUES (?, ?, ?, 'OWNER', 1, 'OWNER')", id, name, phone);
        if (archivedListing != null) {
            assertThat(jdbc.update("UPDATE properties SET owner_id = ?, closed_reason = 'SELLER_DISABLED' "
                    + "WHERE title = ? AND status = 'ARCHIVED'", id, archivedListing)).isEqualTo(1);
        }
    }

    /** V16 marks only the sellers it can prove disabled; the user republish sets the rest. */
    @Test
    void sellersArchivedAsDisabledAreMarkedDisabled() {
        assertThat(jdbc.queryForList("SELECT full_name FROM seller_profiles WHERE NOT enabled", String.class))
                .containsExactly("Disabled");
    }

    /** BE1-16: existing owners' addresses become private, agents' public; F-46 fields take today's behaviour. */
    @Test
    void existingAddressesArePrivateExceptAgents() {
        assertThat(jdbc.queryForList("""
                SELECT title FROM properties WHERE address_visibility = 'PUBLIC' ORDER BY title
                """, String.class)).containsExactly("Fixture listing 1", "Fixture listing 2");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM properties
                WHERE contact_preference <> 'PHONE_AND_ENQUIRY' OR conquest_opt_out
                """, Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT pincode_prefixes::text FROM cities WHERE slug = 'bengaluru'",
                String.class)).isEqualTo("{560,561,562}");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM cities WHERE cardinality(pincode_prefixes) = 0 "
                + "AND slug IN ('bengaluru','chennai','delhi','gurugram','hyderabad','mumbai','noida','pune')",
                Long.class)).isZero();
    }

    @AfterAll
    static void stop() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    @Test
    void everyBadgeIsWithdrawn() {
        // BE1-09 (V8, DEC-05): 15 of the 60 had a badge from a paid plan.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM properties WHERE verified OR verified_at IS NOT NULL",
                Long.class)).isZero();
        Map<Long, Long> byVersion = new HashMap<>();
        jdbc.query("SELECT version, count(*) AS n FROM properties GROUP BY version",
                rows -> {
                    byVersion.put(rows.getLong("version"), rows.getLong("n"));
                });
        assertThat(byVersion).containsExactlyInAnyOrderEntriesOf(Map.of(0L, 45L, 1L, 15L));
    }

    @Test
    void everyListingHasAUniqueValidRef() {
        List<String> refs = jdbc.queryForList("SELECT public_ref FROM properties", String.class);
        assertThat(refs).hasSize(60).doesNotContainNull().doesNotHaveDuplicates()
                .allMatch(ref -> ref.matches("^[0-9abcdefghjkmnpqrstvwxyz]{8}$"));
        assertThat(jdbc.queryForObject(
                "SELECT is_nullable FROM information_schema.columns "
                        + "WHERE table_name = 'properties' AND column_name = 'public_ref'", String.class))
                .isEqualTo("NO");
    }

    @Test
    void knownCitiesAreCanonicalAndUnknownOnesAreLeft() {
        Map<String, Long> byCity = new HashMap<>();
        jdbc.query("SELECT city, state, count(*) AS n FROM properties GROUP BY city, state", rows -> {
            byCity.put(rows.getString("city") + "/" + rows.getString("state"), rows.getLong("n"));
        });
        assertThat(byCity).containsOnlyKeys("Bengaluru/Karnataka", "Pune/Maharashtra", "Mumbai/Maharashtra",
                "Gurugram/Haryana", "Delhi/Delhi", "qatown18588/Somewhere", "qacityf0143/Somewhere");
        assertThat(byCity.get("Bengaluru/Karnataka")).isEqualTo(20L);
        // No ACTIVE listing in a known city keeps another spelling.
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM properties p
                WHERE status = 'ACTIVE' AND NOT EXISTS (SELECT 1 FROM cities c WHERE c.name = p.city)
                  AND p.city NOT IN ('qatown18588', 'qacityf0143')
                """, Long.class)).isZero();
    }

    @Test
    void closedListingsHaveAClosedTime() {
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM properties
                WHERE status IN ('SOLD', 'RENTED', 'ARCHIVED', 'EXPIRED') AND closed_at IS DISTINCT FROM updated_at
                """, Long.class)).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM properties
                WHERE status NOT IN ('SOLD', 'RENTED', 'ARCHIVED', 'EXPIRED') AND closed_at IS NOT NULL
                """, Long.class)).isZero();
    }

    @Test
    void aSecondRunChangesNothingAndReportsTheUnknownCities() throws SQLException {
        List<Map<String, Object>> before = jdbc.queryForList(
                "SELECT id, public_ref, city, state, closed_at, updated_at FROM properties ORDER BY id");

        V7_1__backfill_listing_refs.Result again;
        try (Connection connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword())) {
            again = V7_1__backfill_listing_refs.backfill(connection);
        }

        assertThat(again.canonicalised()).isZero();
        assertThat(again.closedAt()).isZero();
        assertThat(again.refs()).isZero();
        assertThat(again.unmatchedCities()).containsExactly(Map.entry("qacityf0143", 5), Map.entry("qatown18588", 5));
        assertThat(jdbc.queryForList(
                "SELECT id, public_ref, city, state, closed_at, updated_at FROM properties ORDER BY id"))
                .isEqualTo(before);
    }
}
