package com.nivas.testsupport;

import java.time.Duration;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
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

    /**
     * One Elasticsearch per test JVM, shared by every application context that imports this.
     *
     * <p>Unlike the other containers it is not a bean. Each distinct context in the cache used to start its own
     * Elasticsearch (1 GB heap) and keep it until the JVM ended, so a module with several context shapes held
     * several at once; on a loaded host the kernel OOM-killed the idle one and the cached context that came back
     * to it failed with "Connection refused". A JVM-wide container is started on first use, never stopped by a
     * context closing, and removed by Testcontainers' reaper when the JVM exits. Tests already isolate their
     * data (each uses its own made-up city), so sharing the index across contexts is safe.
     *
     * <p><b>Rule for every IT that uses it:</b> one Elasticsearch serves every application context in the test
     * JVM. An IT must not delete or recreate the index, swap the alias ({@code SearchIndexInitializer}, a
     * rebuild) or assert global counts; each IT uses its own city slug (or another value no other class uses)
     * and asserts only on its own documents. A test that breaks this breaks every other cached context in the
     * module.
     */
    @TestConfiguration(proxyBeanMethods = false)
    public static class Elasticsearch {
        @Bean
        DynamicPropertyRegistrar sharedElasticsearchProperties() {
            ElasticsearchContainer container = SharedElasticsearch.started();
            return registry -> registry.add("spring.elasticsearch.uris",
                    () -> "http://" + container.getHttpHostAddress());
        }
    }

    /** Holder for the JVM-wide Elasticsearch (initialisation-on-demand, so it starts once, thread-safely). */
    public static final class SharedElasticsearch {
        private SharedElasticsearch() {
        }

        public static ElasticsearchContainer started() {
            return Holder.CONTAINER;
        }

        private static final class Holder {
            static final ElasticsearchContainer CONTAINER = start();

            private static ElasticsearchContainer start() {
                ElasticsearchContainer container = new ElasticsearchContainer(
                        DockerImageName.parse(ELASTICSEARCH_IMAGE))
                        .withEnv("xpack.security.enabled", "false")
                        .withEnv("discovery.type", "single-node")
                        // 512 MB is plenty for test indices; at 1 GB the container was the
                        // largest process on a shared build host and the kernel's first OOM pick.
                        .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m")
                        // Otherwise a nearly-full CI disk flips indices read-only and
                        // every write fails with cluster_block_exception.
                        .withEnv("cluster.routing.allocation.disk.threshold_enabled", "false")
                        // The default two minutes is not enough on a loaded build host; since every search IT
                        // depends on this one start, give it room rather than fail the whole module.
                        .withStartupTimeout(Duration.ofMinutes(5));
                container.start();
                return container;
            }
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
