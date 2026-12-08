package com.aegis.gateway.filter;

import com.aegis.gateway.model.Tenant;
import com.aegis.gateway.repository.TenantRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;

// @Component tells Spring to automatically create and manage this Filter
@Component
public class AuthFilter implements GlobalFilter, Ordered {

    public static final String ATTR_RATE_LIMIT_RPM = "AEGIS_RATE_LIMIT_RPM";
    private static final Logger log = LoggerFactory.getLogger(AuthFilter.class);
    private static final Duration AUTH_CACHE_TTL = Duration.ofMinutes(5);

    private final TenantRepository tenantRepository;
    private final ReactiveStringRedisTemplate redisTemplate;

    public AuthFilter(TenantRepository tenantRepository, ReactiveStringRedisTemplate redisTemplate) {
        this.tenantRepository = tenantRepository;
        this.redisTemplate = redisTemplate;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {

        // 1. Look for the "Authorization" header in the HTTP request
        String authHeader = exchange.getRequest().getHeaders().getFirst("Authorization");

        // 2. If it's missing or doesn't start with "Bearer ", block the request
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
            return exchange.getResponse().setComplete();
        }

        // 3. Extract the actual API key string and hash it with SHA-256
        String apiKey = authHeader.substring(7);
        String apiKeyHash = sha256Hex(apiKey);
        String redisKey = "auth:tenant:" + apiKeyHash;

        // 4. Try Redis cache first; fall back to Postgres on miss or Redis error
        return redisTemplate.opsForValue().get(redisKey)
                .onErrorResume(e -> {
                    log.warn("Redis auth cache lookup failed, falling back to Postgres: {}", e.getMessage());
                    return Mono.empty();
                })
                .flatMap(cached -> {
                    String[] parts = cached.split(":", 2);
                    String tenantId = parts[0];
                    Integer rpm = parts.length > 1 && !parts[1].isEmpty() ? Integer.valueOf(parts[1]) : null;
                    return Mono.just(new CachedTenant(tenantId, rpm));
                })
                .switchIfEmpty(Mono.defer(() ->
                        Mono.fromCallable(() -> tenantRepository.findByApiKeyHash(apiKeyHash))
                                .subscribeOn(Schedulers.boundedElastic())
                                .flatMap(tenantOpt -> {
                                    if (tenantOpt.isEmpty()) {
                                        return Mono.empty();
                                    }
                                    Tenant tenant = tenantOpt.get();
                                    String tenantId = tenant.getId().toString();
                                    Integer rpm = tenant.getRateLimitRpm();
                                    String cacheValue = tenantId + ":" + (rpm != null ? rpm : "");
                                    redisTemplate.opsForValue()
                                            .set(redisKey, cacheValue, AUTH_CACHE_TTL)
                                            .onErrorComplete()
                                            .subscribe();
                                    return Mono.just(new CachedTenant(tenantId, rpm));
                                })
                ))
                .flatMap(cachedTenant -> {
                    var mutatedRequest = exchange.getRequest().mutate()
                            .headers(headers -> headers.remove("X-Tenant-ID"))
                            .header("X-Tenant-ID", cachedTenant.tenantId())
                            .build();

                    ServerWebExchange mutatedExchange = exchange.mutate().request(mutatedRequest).build();
                    if (cachedTenant.rateLimitRpm() != null) {
                        mutatedExchange.getAttributes().put(ATTR_RATE_LIMIT_RPM, cachedTenant.rateLimitRpm());
                    }
                    return chain.filter(mutatedExchange);
                })
                .switchIfEmpty(Mono.defer(() -> {
                    exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
                    return exchange.getResponse().setComplete();
                }));
    }

    @Override
    public int getOrder() {
        return -2; // Run first, before RateLimitFilter (-1) and SemanticCacheFilter (0)
    }

    private record CachedTenant(String tenantId, Integer rateLimitRpm) {}

    private static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }
}
