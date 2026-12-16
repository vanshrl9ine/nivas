package com.nivas.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.time.LocalDate;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;

/**
 * B2-W1-6: V6 stops with a clear message, before touching anything, when two
 * ACTIVE placements on the same slot and dates would end up with the same
 * slug; without such a pair it migrates as before.
 */
@RequiresDocker
class ScopeKeyCollisionCheckIT {

    @Test
    void twoSpellingsOfOneCityOnTheSameSlotStopV6WithAClearMessage() {
        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
                DockerImageName.parse(Containers.POSTGRES_IMAGE))) {
            postgres.start();
            Flyway flyway = flyway(postgres);
            Flyway.configure().configuration(flyway.getConfiguration()).target("5").load().migrate();
            JdbcTemplate jdbc = new JdbcTemplate(flyway.getConfiguration().getDataSource());
            LocalDate today = LocalDate.now();
            UUID first = placement(jdbc, "new delhi", today.minusDays(1), today.plusDays(20));
            UUID second = placement(jdbc, "New-Delhi", today, today.plusDays(10));

            Throwable thrown = catchThrowable(flyway::migrate);

            assertThat(thrown).isInstanceOf(FlywayException.class)
                    .hasMessageContaining("become the same slug")
                    .hasMessageContaining(first.toString())
                    .hasMessageContaining(second.toString())
                    .hasMessageContaining("'new-delhi'");
            assertThat(jdbc.queryForObject("SELECT max(version) FROM flyway_schema_history WHERE success",
                    String.class)).isEqualTo("5");

            // One of the pair cancelled: V6 and the rest apply.
            jdbc.update("UPDATE placements SET status = 'CANCELLED' WHERE id = ?", second);
            flyway.migrate();
            assertThat(jdbc.queryForObject("SELECT scope_key FROM placements WHERE id = ?", String.class, first))
                    .isEqualTo("new-delhi");
        }
    }

    @Test
    void differentSlotsOrDatesAreNoCollision() {
        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
                DockerImageName.parse(Containers.POSTGRES_IMAGE))) {
            postgres.start();
            Flyway flyway = flyway(postgres);
            Flyway.configure().configuration(flyway.getConfiguration()).target("5").load().migrate();
            JdbcTemplate jdbc = new JdbcTemplate(flyway.getConfiguration().getDataSource());
            LocalDate today = LocalDate.now();
            placement(jdbc, "new delhi", today.minusDays(10), today);
            placement(jdbc, "new-delhi", today, today.plusDays(10));

            flyway.migrate();
            assertThat(jdbc.queryForObject("SELECT count(DISTINCT scope_key) FROM placements", Long.class))
                    .isEqualTo(1);
        }
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres) {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(),
                postgres.getUsername(), postgres.getPassword());
        return Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .callbacks(new ScopeKeyCollisionCheck())
                .load();
    }

    private static UUID placement(JdbcTemplate jdbc, String scopeKey, LocalDate startsOn, LocalDate endsOn) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO placements (id, property_id, package_id, surface, scope_key, slot_index, starts_on, ends_on)
                SELECT ?, ?, id, 'CITY_HOME_FEATURED', ?, 0, ?, ? FROM packages WHERE code = 'BOOST_CITY_HOME'
                """, id, UUID.randomUUID(), scopeKey, startsOn, endsOn);
        return id;
    }
}
