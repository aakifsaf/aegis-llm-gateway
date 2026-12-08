# Aegis LLM API Gateway

An enterprise-grade **Spring Cloud Gateway** proxy for OpenAI-compatible LLM APIs. Aegis sits in front of cloud LLM providers (configured for Groq) and provides **tenant-isolated semantic caching**, **SHA-256 API key authentication**, **Redis-backed rate limiting**, **Resilience4j circuit breaking with local Ollama fallback**, and **Prometheus observability**.

---

## Architecture Overview

```text
Client Request (/api/v1/chat/completions)
  │
  ▼
[1. AuthFilter] ──► SHA-256 Bearer token lookup (Redis cache → PostgreSQL)
  │                 Strips spoofed X-Tenant-ID, sets verified X-Tenant-ID
  ▼
[2. RateLimitFilter] ──► Per-tenant RPM counter in Redis (429 Too Many Requests)
  │
  ▼
[3. SemanticCacheFilter] ──► pgvector similarity search (Ollama mxbai-embed-large)
  │                            └─► Cohere Rerank API intent validation (score > 0.85)
  │                            ├─ HIT  ──► Synthesizes OpenAI JSON response (X-Cache-Status: HIT)
  │                            └─ MISS ──► Forwards to Upstream LLM
  ▼
[4. GatewayRoutingConfig + Resilience4j Circuit Breaker]
  ├─ 2xx Success ──► Async save to pgvector (scoped by tenant_id + created_at TTL)
  └─ 5xx / Timeout ──► Internal forward to /edge-fallback (local Ollama llama3)
```

---

## Tech Stack

- **Java 21** & **Spring Boot 3.2.4** / **Spring Cloud Gateway**
- **Spring AI (`1.0.0-M1`)** with **Ollama (`mxbai-embed-large`)** & **PostgreSQL (`pgvector`)**
- **Cohere Rerank API (`rerank-english-v3.0`)** for intent validation on vector matches
- **Redis 7** (reactive) for auth caching and per-tenant RPM rate limiting
- **Resilience4j** circuit breaker + **Ollama (`llama3`)** edge fallback
- **Micrometer + Prometheus** (exposed on internal management port `8081`)

---

## Quick Start (Docker Compose)

### 1. Configure Environment Variables
Copy `.env.example` to `.env` and fill in your API keys:

```bash
cp .env.example .env
```

```env
GROQ_API_KEY=your_groq_api_key_here
COHERE_API_KEY=your_cohere_api_key_here
POSTGRES_PASSWORD=password
```

### 2. Start the Stack
```bash
docker-compose up --build -d
```

### 3. Pull Local Ollama Models
```bash
docker-compose exec ollama ollama pull mxbai-embed-large
docker-compose exec ollama ollama pull llama3
```

### 4. Register a Tenant
Tenant API keys are stored as **SHA-256 hex digests** in the `tenant` table (`api_key_hash`). For example, to register a tenant with token `my_secret_token` (`60` RPM):

```sql
INSERT INTO tenant (id, name, api_key_hash, rate_limit_rpm)
VALUES (
  gen_random_uuid(),
  'Demo Tenant',
  encode(digest('my_secret_token', 'sha256'), 'hex'),
  60
);
```

*(Note: run `CREATE EXTENSION IF NOT EXISTS pgcrypto;` if `digest(...)` is not enabled yet, or insert any precomputed lowercase SHA-256 hex string.)*

### 5. Send a Request
```bash
curl -X POST http://localhost:8080/api/v1/chat/completions \
  -H "Authorization: Bearer my_secret_token" \
  -H "Content-Type: application/json" \
  -d '{
    "model": "openai/gpt-oss-20b",
    "messages": [
      {"role": "user", "content": "How do I fix OutOfMemoryError in Spring Boot?"}
    ]
  }'
```

A semantic cache hit returns `X-Cache-Status: HIT` and `"model": "semantic-cache"`.

---

## Configuration & Ports

| Service | Port | Notes |
|---|---|---|
| **Aegis Gateway API** | `8080` | Public API (`/api/v1/chat/completions`) |
| **Actuator / Prometheus** | `8081` | Internal management port (`/actuator/prometheus`, `/actuator/health`) |
| **PostgreSQL (`pgvector`)** | `5433` (host) / `5432` (container) | Stores `tenant` and `vector_store` tables |
| **Redis** | `6379` | Auth cache (`5m` TTL) & per-tenant RPM counters |
| **Prometheus** | `9090` | Scrapes `aegis-gateway:8081/actuator/prometheus` |
| **Ollama** | `11434` | Local embeddings (`mxbai-embed-large`) & fallback (`llama3`) |

### Custom Prometheus Metrics
- `aegis.cache.hit` — Semantic cache hits
- `aegis.cache.miss` — Semantic cache misses
- `aegis.cache.veto` — Vector matches rejected by Cohere Rerank
- `aegis.ratelimit.rejected` — Requests blocked with `429 Too Many Requests`
- `aegis.fallback.triggered` — Circuit breaker fallbacks to local Ollama

---

## Running Tests

```bash
mvn test
```

## Project Structure

```text
src/main/java/com/aegis/gateway/
├── AegisGatewayApplication.java       # App entry point & @EnableScheduling
├── cache/SemanticCacheService.java    # pgvector search, Cohere rerank, TTL cleanup
├── filter/AuthFilter.java             # SHA-256 auth + Redis tenant cache
├── filter/RateLimitFilter.java        # Redis per-tenant RPM rate limiter
├── filter/SemanticCacheFilter.java    # Pre-routing cache intercept & JSON builder
├── model/Tenant.java                  # JPA Tenant entity
├── repository/TenantRepository.java   # Spring Data JPA repository
├── resilience/FallbackController.java # Internal circuit-breaker Ollama fallback
└── routing/GatewayRoutingConfig.java  # Route locator, header rewrite & async cache save
```
