package com.nivas.testsupport;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The backing services, as containers, one configuration class each.
 *
 * <p>A service imports only what it actually uses: otp-service starts Redis and
 * nothing else, search-service never starts Postgres. That is the test-suite
 * mirror of the architecture — if a service's tests needed another service's
 * database, the boundary would be wrong.
 *
 * <p>Images are pinned to the production major versions. Every container is a
 * bean in a cached context, so Spring starts it once per test JVM, and
 * {@code @ServiceConnection} derives the connection properties from the running
 * container rather than hand-written plumbing that could drift.
 */
public final class Containers {

    public static final String POSTGRES_IMAGE = "postgres:17-alpine";
    public static final String REDIS_IMAGE = "redis:7.4-alpine";
    public static final String ELASTICSEARCH_IMAGE = "docker.elastic.co/elasticsearch/elasticsearch:9.1.0";
    /**
     * 3.9.1, not 3.9.0: the 3.9.0 entrypoint derives advertised.listeners from
     * KAFKA_LISTENERS when unset, and Testcontainers leaves it unset until the
     * mapped port is known, so the broker dies with "cannot use the nonroutable
     * meta-address 0.0.0.0".
     */
    public static final String KAFKA_IMAGE = "apache/kafka:3.9.1";

    private Containers() {
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class Postgres {
        @Bean
        @ServiceConnection
        PostgreSQLContainer<?> postgres() {
            // Flyway runs against this exactly as in production, so the
            // migrations are under test too.
            return new PostgreSQLContainer<>(DockerImageName.parse(POSTGRES_IMAGE))
                    .withDatabaseName("nivas")
                    .withUsername("nivas")
                    .withPassword("nivas");
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class Redis {
        @Bean
        @ServiceConnection(name = "redis")
        GenericContainer<?> redis() {
            return new GenericContainer<>(DockerImageName.parse(REDIS_IMAGE)).withExposedPorts(6379);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class Elasticsearch {
        @Bean
        @ServiceConnection
        ElasticsearchContainer elasticsearch() {
            return new ElasticsearchContainer(DockerImageName.parse(ELASTICSEARCH_IMAGE))
                    .withEnv("xpack.security.enabled", "false")
                    .withEnv("discovery.type", "single-node")
                    .withEnv("ES_JAVA_OPTS", "-Xms1g -Xmx1g")
                    // Otherwise a nearly-full CI disk flips indices read-only and
                    // every write fails with cluster_block_exception.
                    .withEnv("cluster.routing.allocation.disk.threshold_enabled", "false");
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class Kafka {
        @Bean
        @ServiceConnection
        KafkaContainer kafka() {
            return new KafkaContainer(DockerImageName.parse(KAFKA_IMAGE));
        }
    }
}
