package com.aegis.gateway.filter;

import com.aegis.gateway.model.Tenant;
import com.aegis.gateway.repository.TenantRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthFilterTest {

    @Mock
    private TenantRepository tenantRepository;

    @Mock
    private ReactiveStringRedisTemplate redisTemplate;

    @Mock
    private ReactiveValueOperations<String, String> valueOps;

    private AuthFilter authFilter;

    @BeforeEach
    void setUp() {
        authFilter = new AuthFilter(tenantRepository, redisTemplate);
    }

    @Test
    void missingAuthorizationHeaderReturns401() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v1/chat/completions").build()
        );
        GatewayFilterChain chain = ex -> Mono.empty();

        authFilter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void validTokenQueriesSha256HashStripsSpoofedHeaderAndSetsTenantId() throws Exception {
        String rawToken = "my_secret_token";
        String expectedHash = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(rawToken.getBytes(StandardCharsets.UTF_8))
        );
        UUID tenantId = UUID.randomUUID();
        Tenant tenant = new Tenant();
        tenant.setId(tenantId);
        tenant.setName("Acme");
        tenant.setApiKeyHash(expectedHash);
        tenant.setRateLimitRpm(60);

        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get("auth:tenant:" + expectedHash)).thenReturn(Mono.empty());
        when(valueOps.set(anyString(), anyString(), any(Duration.class))).thenReturn(Mono.just(true));
        when(tenantRepository.findByApiKeyHash(expectedHash)).thenReturn(Optional.of(tenant));

        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v1/chat/completions")
                        .header("Authorization", "Bearer " + rawToken)
                        .header("X-Tenant-ID", "spoofed-id")
                        .build()
        );

        AtomicReference<ServerWebExchange> forwardedExchange = new AtomicReference<>();
        GatewayFilterChain chain = ex -> {
            forwardedExchange.set(ex);
            return Mono.empty();
        };

        authFilter.filter(exchange, chain).block();

        assertThat(forwardedExchange.get()).isNotNull();
        assertThat(forwardedExchange.get().getRequest().getHeaders().get("X-Tenant-ID"))
                .containsExactly(tenantId.toString());
        assertThat(forwardedExchange.get().<Integer>getAttribute(AuthFilter.ATTR_RATE_LIMIT_RPM))
                .isEqualTo(60);
    }

    @Test
    void invalidTokenReturns401AndDoesNotInvokeChain() {
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(anyString())).thenReturn(Mono.empty());
        when(tenantRepository.findByApiKeyHash(anyString())).thenReturn(Optional.empty());

        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v1/chat/completions")
                        .header("Authorization", "Bearer wrong_token")
                        .build()
        );
        GatewayFilterChain chain = org.mockito.Mockito.mock(GatewayFilterChain.class);

        authFilter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        verify(chain, never()).filter(any());
    }
}
