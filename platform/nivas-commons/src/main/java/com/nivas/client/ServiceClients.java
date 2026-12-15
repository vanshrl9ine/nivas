package com.nivas.client;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/**
 * The one way a service calls another.
 *
 * <p>Every client built here has three properties that are easy to forget one
 * call site at a time and expensive when forgotten:
 * <ul>
 *   <li><b>Bounded time.</b> Connect and read timeouts, always.</li>
 *   <li><b>Identity.</b> A service token on every request, so the callee can
 *       authorise the call instead of trusting the network.</li>
 *   <li><b>A breaker.</b> After repeated failures calls fail immediately for a
 *       while, so a struggling dependency is given room to recover instead of
 *       being hammered by every caller's retries.</li>
 * </ul>
 *
 * <p>The builder comes from Spring, so trace context propagates: a request that
 * crosses three services is one trace.
 */
public class ServiceClients {

    private static final Logger log = LoggerFactory.getLogger(ServiceClients.class);

    private final RestClient.Builder builder;
    private final ServiceClientProperties properties;
    private final ServiceTokenProvider tokens;
    private final CircuitBreakerRegistry breakers;
    private final Map<String, RestClient> clients = new ConcurrentHashMap<>();

    public ServiceClients(RestClient.Builder builder, ServiceClientProperties properties,
            ServiceTokenProvider tokens) {
        this.builder = builder;
        this.properties = properties;
        this.tokens = tokens;
        this.breakers = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                .slidingWindowSize(20)
                .minimumNumberOfCalls(10)
                .failureRateThreshold(50)
                .slowCallDurationThreshold(Duration.ofSeconds(2))
                .slowCallRateThreshold(80)
                .waitDurationInOpenState(Duration.ofSeconds(10))
                .permittedNumberOfCallsInHalfOpenState(3)
                .build());
    }

    /** A client for {@code nivas.services.<name>}, authenticated as this service. */
    public RestClient forService(String name) {
        return clients.computeIfAbsent(name, this::build);
    }

    /**
     * Runs {@code call} through the named breaker, returning {@code fallback}'s
     * value when the call fails or the breaker is open.
     *
     * <p>For optional enrichment only — a feed without its promoted rail is still a
     * feed. Anything whose absence would make the response wrong must use
     * {@link #call} and let the failure surface.
     */
    public <T> T callOrFallback(String name, Supplier<T> call, Supplier<T> fallback) {
        try {
            return call(name, call);
        } catch (RuntimeException ex) {
            if (ex instanceof CallNotPermittedException) {
                log.debug("Breaker '{}' is open; using fallback", name);
            } else {
                log.warn("Call to '{}' failed; using fallback: {}", name, ex.toString());
            }
            return fallback.get();
        }
    }

    /** Runs {@code call} through the named breaker; failures propagate. */
    public <T> T call(String name, Supplier<T> call) {
        CircuitBreaker breaker = breakers.circuitBreaker(name);
        return breaker.executeSupplier(call);
    }

    private RestClient build(String name) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(properties.http().connectTimeout());
        factory.setReadTimeout(properties.http().readTimeout());

        return builder.clone()
                .baseUrl(properties.serviceUrl(name))
                .requestFactory(factory)
                .requestInterceptor((request, body, execution) -> {
                    request.getHeaders().set(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.token());
                    var response = execution.execute(request, body);
                    if (response.getStatusCode().value() == 401) {
                        // Most likely a rotated key; the next call fetches afresh.
                        tokens.invalidate();
                    }
                    return response;
                })
                .build();
    }
}
