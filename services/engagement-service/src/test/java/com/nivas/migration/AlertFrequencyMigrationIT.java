package com.nivas.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;

/**
 * Review B3-W2-1: V2 renamed alert_frequency NONE to OFF while V1's CHECK still forbade OFF, so V2 failed on every
 * database with a NONE row. V1_1 widens the CHECK first. Each case runs on its own database in one container.
 */
@RequiresDocker
class AlertFrequencyMigrationIT {

    static PostgreSQLContainer<?> postgres;

    @BeforeAll
    static void start() {
        postgres = new PostgreSQLContainer<>(DockerImageName.parse(Containers.POSTGRES_IMAGE));
        postgres.start();
    }

    @AfterAll
    static void stop() {
        postgres.stop();
    }

    /** A wave-1 database with NONE rows (every seeded demo and UAT stack) migrates, and NONE becomes OFF. */
    @Test
    void aDatabaseWithNoneRowsMigratesAndTheyBecomeOff() {
        JdbcTemplate jdbc = database("with_none_rows");
        Flyway flyway = flyway(jdbc, "classpath:db/migration");
        Flyway.configure().configuration(flyway.getConfiguration()).target("1").load().migrate();
        UUID quiet = savedSearch(jdbc, "NONE");
        UUID daily = savedSearch(jdbc, "DAILY");

        flyway.migrate();

        assertThat(frequency(jdbc, quiet)).isEqualTo("OFF");
        assertThat(frequency(jdbc, daily)).isEqualTo("DAILY");
        assertThat(jdbc.queryForList("SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL"
                + " ORDER BY installed_rank", String.class)).containsSubsequence("1", "1.1", "2", "3");
        // V2's final CHECK is in place: NONE is no longer stored.
        assertThatThrownBy(() -> savedSearch(jdbc, "NONE")).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(frequency(jdbc, savedSearch(jdbc, "OFF"))).isEqualTo("OFF");
    }

    /**
     * A database that applied V2 and V3 before V1_1 existed (a fresh wave-2 stack) gets V1_1 out of order, and it
     * changes nothing: V2's stricter CHECK stays.
     */
    @Test
    void aDatabaseAlreadyPastV2TakesV1_1OutOfOrderWithoutLosingTheCheck(@TempDir Path withoutFix)
            throws IOException {
        JdbcTemplate jdbc = database("already_past_v2");
        for (String name : List.of("V1__engagement.sql", "V2__alert_frequency_and_channels.sql",
                "V3__alert_sponsor_exposures.sql")) {
            try (InputStream in = new ClassPathResource("db/migration/" + name).getInputStream()) {
                Files.copy(in, withoutFix.resolve(name));
            }
        }
        flyway(jdbc, "filesystem:" + withoutFix).migrate();
        UUID off = savedSearch(jdbc, "OFF");

        Flyway.configure().configuration(flyway(jdbc, "classpath:db/migration").getConfiguration())
                .outOfOrder(true).load().migrate();

        assertThat(jdbc.queryForObject("SELECT success FROM flyway_schema_history WHERE version = '1.1'",
                Boolean.class)).isTrue();
        assertThat(frequency(jdbc, off)).isEqualTo("OFF");
        assertThatThrownBy(() -> savedSearch(jdbc, "NONE")).isInstanceOf(DataIntegrityViolationException.class);
    }

    /** The service itself must accept V1_1 on such a database, which Flyway allows only out of order. */
    @Test
    void theServiceRunsFlywayOutOfOrder() throws IOException {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader().load("application",
                new ClassPathResource("application.yml"));
        assertThat(sources).anySatisfy(s -> assertThat(String.valueOf(s.getProperty("spring.flyway.out-of-order")))
                .isEqualTo("true"));
    }

    private static JdbcTemplate database(String name) {
        new JdbcTemplate(dataSource(postgres.getDatabaseName())).execute("CREATE DATABASE " + name);
        return new JdbcTemplate(dataSource(name));
    }

    private static DriverManagerDataSource dataSource(String database) {
        String url = postgres.getJdbcUrl().replaceFirst("/" + postgres.getDatabaseName() + "(\\?|$)",
                "/" + database + "$1");
        return new DriverManagerDataSource(url, postgres.getUsername(), postgres.getPassword());
    }

    private static Flyway flyway(JdbcTemplate jdbc, String migrations) {
        return Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/messaging", migrations).load();
    }

    private static UUID savedSearch(JdbcTemplate jdbc, String frequency) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO saved_searches (id, user_id, name, criteria, alert_frequency)"
                + " VALUES (?, ?, ?, '{\"city\":\"Pune\"}'::jsonb, ?)", id, UUID.randomUUID(), "Search " + id,
                frequency);
        return id;
    }

    private static String frequency(JdbcTemplate jdbc, UUID id) {
        return jdbc.queryForObject("SELECT alert_frequency FROM saved_searches WHERE id = ?", String.class, id);
    }
}
