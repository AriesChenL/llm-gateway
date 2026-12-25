# llm-gateway

LLM API gateway: multi-protocol ingress & cross-protocol translation, unified model catalog, flexible tiered/time-window pricing, channel proxy, prompt-cache affinity routing, circuit breaker, optional Redis multi-instance coordination, and per-request trace.

- `backend/`: Java 25, Spring Boot 4.2 (MVC + virtual threads + Actuator/Prometheus), Spring Data JPA (Hibernate 7) on Postgres, Flyway owns schema (`ddl-auto: none`, see `db/migration` for the latest version), optional Redis via `spring-data-redis` + Lettuce. No Lombok (breaks on JDK 25). No JdbcClient/JdbcTemplate: data access goes through Spring Data repositories (plus `EntityManager` native SQL in `AnalyticsRepository`).
- `frontend/`: admin UI, Vue 3 + Vite 8 + TypeScript + Element Plus + ECharts + vue-router + Vitest, flat white card design (light/dark toggle + OS preference).
- Root production deploy: `compose.yaml` (Postgres + Redis + Backend + Nginx Frontend), `backend/Dockerfile`, `frontend/Dockerfile`, `frontend/nginx.conf.template`, `.env.example`, `.github/workflows/ci.yml`.

## backend

Layout (`com.lynn.gateway`):
- `relay/`: client endpoints (`RelayController`: `/v1/chat/completions`, `/v1/responses`, `/v1/messages`, `GET /v1/models`). `RelayService` runs ordered `RelayFilter` beans (`Auth -> RequestBody -> RateLimit -> ModelResolve -> Quota -> Forward`), records Prometheus metrics via `GatewayMetrics`, and settles traceable requests.
- `protocol/` & `protocol/ir/`: `Protocol` enum (`openai`, `openai_responses`, `anthropic`, `gemini`, `deepseek`, `glm`) and `ProtocolAdapter` implementations. Same-protocol requests pass through zero-loss; cross-protocol requests go `ingress.decodeRequest -> CanonicalRequest -> upstream.encodeRequest`, and responses go back through `decodeResponse` / `newStreamDecoder` -> `encodeResponse` / `newStreamEncoder`. This is the only translation code; do not add vendor SDKs. Content the target cannot carry must throw `MediaParts.unsupported` (400), never be dropped silently. Gemini thought signatures travel inside tool call ids (`ToolCallIds`), always call `ToolCallIds.forUpstream` when writing an id to an upstream. Test new mappings in `CrossProtocolIntegrationTest` with real client payloads and assert the bytes the mock upstream received.
- `upstream/`: `UpstreamClient` uses OkHttp 4.12 (direct + per-channel HTTP/HTTPS/SOCKS5 proxy via `ProxyConfig` / `ProxySupport`, encrypted by `EncryptedProxyUrlConverter`), applies connect/response-header timeouts, and wraps streaming bodies in `IdleTimeoutInputStream` (passing `call::cancel` as `onTimeout` callback so blocked OkHttp reads unblock immediately).
- `routing/`: `ChannelSelector` (default `AffinityChannelSelector`, weighted rendezvous hashing).
- `breaker/`: `ChannelHealth` delegates to `ChannelHealthBackend` (`LocalChannelHealthBackend` using Resilience4j when Redis is disabled; `RedisChannelHealthBackend` using Redis Lua scripts + shared call history when Redis is enabled, with `failOpen` fallback). Settings come from `StoredBreakerSettings` (DB + 30s scheduled reload + immediate Redis Pub/Sub reload when Redis is enabled). `ForwardFilter` holds a `ChannelPermit` in try-with-resources, so every exit returns the permit; half-open probes expire after `PROBE_LEASE`. Whether a failed upstream response can fail over depends only on whether anything was already sent to the client. Skipped channels appear in traces as attempt status `-1`.
- `ratelimit/`: `KeyRateLimiter` delegates to `RateLimitStore` (`LocalRateLimitStore` using Resilience4j when Redis is disabled; `RedisRateLimitStore` using atomic Redis Lua fixed-window script when Redis is enabled). Changing `rpmLimit` resets the window immediately on both backends. `RateLimitFilter` runs before `ModelResolveFilter` so unknown model names also consume quota; it resolves the model itself when rejecting, so 429 traces keep the model. All Redis-backed stores go through `RedisFailover`, which skips Redis for a few seconds after a failure.
- `cluster/`: optional multi-instance Redis coordination (`RedisProperties`, `RedisEnabledCondition` / `RedisEnabledCondition.Disabled`, `GatewayRedisConfiguration`, `ClusterBroadcaster` / `RedisClusterBroadcaster` / `NoopClusterBroadcaster`). Activated when `gateway.redis.enabled=true` or `REDIS_URL` (`gateway.redis.url`) is non-blank (unless `enabled=false`). Do NOT add `spring-boot-starter-data-redis` unconditional auto-configuration: keeping explicit `GatewayRedisConfiguration` ensures zero `localhost:6379` probes when Redis is disabled and registers `gatewayRedisHealthIndicator` only when enabled.
- `billing/`: `PricingPolicy` (`PricingCalculator` + `PricingRulesValidator`) supporting flat pricing, whole/progressive prompt-length tiers, and timezone-aware time-window multiplier/override rules (V10 `pricing_rules` JSONB). `BillingService.authorize` checks balance/budget and holds the estimated cost (`SpendReservations`), settlement charges, updates `api_key_daily_costs` and writes the trace in one transaction. Budgets read only `api_key_daily_costs`, never `request_logs` (which is purged). `BillingSettlementQueue` spills to `SettlementJournal` when the database is down and replays idempotently by `trace_id`.
- `catalog/`: `RelayCatalog` caches hot-path reads (`apiKeys`, `channels`, `prices`, `modelNames`, `modelResolution`) in Caffeine (30s TTL fallback). `CatalogChangedEvent` evicts locally `AFTER_COMMIT` and broadcasts `ClusterEvent` via `ClusterBroadcaster` so peer replicas call `evictLocal(...)` immediately. Tests that seed directly through repositories must clear caches first.
- `observability/`: `GatewayMetrics` exposes `gateway_relay_requests_total`, `gateway_relay_duration_seconds`, and `gateway_relay_tokens_total` on `/actuator/prometheus`. Probes at `/actuator/health`, `/actuator/health/liveness`, `/actuator/health/readiness` (`server.shutdown=graceful`).
- `admin/`: controllers -> services -> repositories, including `AdminPlaygroundController` / `PlaygroundService` for multi-turn streaming/non-streaming debugging.
- `entity/`, `repository/`, `domain/`, `security/`: JPA entities (entities with gateway-assigned IDs like `RequestLogEntity` track `isNew` via `@PostLoad/@PostPersist`), Spring Data repos + `AnalyticsRepository` (`EntityManager` native SQL), AES-GCM `SecretBox` / converters, constant-time `AdminAuthInterceptor` on `/admin/**`.
- All code comments are written in Chinese.

- Build & test:
  - Must use Java 25 (`java -version` = 25).
  - Full test suite: `cd backend && mvn test` (uses Testcontainers with local `postgres:16`, `redis:7`, and `testcontainers/ryuk:0.12.0`).
  - Run locally: `docker compose up -d postgres` (or `postgres redis`), then `GATEWAY_SECRET=... GATEWAY_ADMIN_TOKEN=... mvn spring-boot:run` (optionally set `REDIS_URL=redis://localhost:6379`).
  - Run full production stack: `cp .env.example .env`, set secrets, then `docker compose up -d --build`.

## frontend

- Dev: `cd frontend && npm install && npm run dev`; Vite proxies `/admin` to `GATEWAY_URL` (default `http://localhost:8080`). Log in with `GATEWAY_ADMIN_TOKEN` (stored in `localStorage`).
- Test: `cd frontend && npm run test:run` (Vitest + `@vue/test-utils` + `jsdom`, configured in `vite.config.ts`).
- Check & build: `cd frontend && npm run build` (`vue-tsc -b && vite build`).
- Production serving: `frontend/Dockerfile` builds `dist/` and serves it via `nginx:1.27-alpine` with `frontend/nginx.conf.template` (SPA fallback, `/assets/` immutable caching, `/v1/` and `/admin/` proxied to `BACKEND_UPSTREAM` with `proxy_buffering off` and `660s` read timeout for SSE, `/healthz` healthcheck, `/actuator/` kept internal).
- Views (`src/router.ts`): `/stats`, `/logs`, `/playground`, `/channels`, `/models`, `/breaker`, `/keys`, `/users`, `/guide`, `/setup` (first-run wizard), `/login`.
- Styling & conventions:
  - Flat white card design tokens live in `src/styles/theme.css`; `src/theme.ts` manages `html.dark` (user toggle + `prefers-color-scheme`). Fonts: Geist / Geist Mono + PingFang SC; icons: Phosphor (tree-shaken by custom plugin in `vite.config.ts`).
  - Page header actions use `<Teleport to="#page-actions" defer>`.
  - Feedback goes through `notify.ts` (`toast.success/error/warning`, `confirmDanger()`); don't call `ElMessage` / `ElMessageBox` directly.
  - Every `el-dialog` / `el-drawer` should use `append-to-body`; each routed view must have a single root element (`mode="out-in"`).
  - Shared helpers: `utils/pricing.ts` (mirrors backend `PricingCalculator.java`), `utils/format.ts`, `utils/playgroundSse.ts`, `utils/markdown.ts`, `utils/guideSnippets.ts`, `lookups.ts`, `health.ts`.
  - Element Plus in browser automation: multi-select needs a click on `.el-select__wrapper` then type + Enter; switches need a click on `.el-switch`.
