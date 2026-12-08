package com.aegis.gateway.filter;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

/**
 * Enforces per-tenant requests-per-minute (RPM) rate limits backed by Redis.
 */
@Component
public class RateLimitFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    private final ReactiveStringRedisTemplate redisTemplate;
    private final Counter rejectedCounter;

    public RateLimitFilter(ReactiveStringRedisTemplate redisTemplate, MeterRegistry meterRegistry) {
        this.redisTemplate = redisTemplate;
        this.rejectedCounter = Counter.builder("aegis.ratelimit.rejected")
                .description("Number of requests rejected by per-tenant rate limiting")
                .register(meterRegistry);
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String tenantId = exchange.getRequest().getHeaders().getFirst("X-Tenant-ID");
        Integer rpmLimit = exchange.getAttribute(AuthFilter.ATTR_RATE_LIMIT_RPM);

        if (tenantId == null || rpmLimit == null || rpmLimit <= 0) {
            return chain.filter(exchange);
        }

        long currentMinute = Instant.now().getEpochSecond() / 60;
        String key = "ratelimit:" + tenantId + ":" + currentMinute;

        return redisTemplate.opsForValue().increment(key)
                .flatMap(count -> {
                    Mono<Boolean> expireMono = (count == 1L)
                            ? redisTemplate.expire(key, Duration.ofSeconds(65)).onErrorReturn(false)
                            : Mono.just(true);

                    return expireMono.then(Mono.defer(() -> {
                        if (count > rpmLimit) {
                            rejectedCounter.increment();
                            log.warn("Rate limit exceeded for tenant {} ({}/{} RPM)", tenantId, count, rpmLimit);
                            return writeRateLimitResponse(exchange, rpmLimit);
                        }
                        return chain.filter(exchange);
                    }));
                })
                .onErrorResume(e -> {
                    log.warn("Redis rate limit check failed, failing open: {}", e.getMessage());
                    return chain.filter(exchange);
                });
    }

    private Mono<Void> writeRateLimitResponse(ServerWebExchange exchange, int rpmLimit) {
        exchange.getResponse().setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
        exchange.getResponse().getHeaders().add("Retry-After", "60");
        String body = String.format("{\"error\": \"Rate limit exceeded (%d RPM). Please retry later.\"}", rpmLimit);
        DataBuffer buffer = exchange.getResponse().bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
        return exchange.getResponse().writeWith(Mono.just(buffer));
    }

    @Override
    public int getOrder() {
        return -1; // Run after AuthFilter (-2) and before SemanticCacheFilter (0)
    }
}
