# llm-gateway

LLM API gateway: channels, model mapping, channel affinity for upstream prompt cache, per-request trace.

- `backend/`: Java 25, Spring Boot 4.1 (MVC + virtual threads), Spring Data JPA (Hibernate 7) on Postgres, Flyway owns the schema (`ddl-auto: none`). No Lombok (breaks on JDK 25). No JdbcClient/JdbcTemplate: data access goes through Spring Data repositories.
- `frontend/`: admin UI, Vue 3 + Vite + TypeScript + Element Plus + vue-router, liquid-glass theme (light/dark follows the OS).

## backend

Layout (`com.lynn.gateway`):
- `relay/`: client endpoints. `RelayService` runs a chain of `RelayFilter` beans ordered by `FilterOrder` (auth -> parse -> quota -> forward) and always settles traceable requests. New request steps = new filter bean.
- `protocol/`: `ProtocolAdapter` strategy, one class per wire protocol (OpenAI chat, Anthropic messages). New protocol = new adapter bean + endpoint.
- `routing/`: `ChannelSelector` (default `AffinityChannelSelector`, weighted rendezvous hashing).
- `breaker/`: `ChannelHealth` keeps one Resilience4j breaker per channel (built-in error-rate rule) and runs every `BreakerRule` bean after each upstream call; a hit opens the channel for the rule's duration. New rule = new bean. Settings come from `BreakerSettingsSource` (`StoredBreakerSettings`: DB row + custom rules, falling back to `BreakerProperties` defaults; reloaded on admin save and every 30s); rules read it on every call, and `ChannelHealth` rebuilds its breakers when the error-rate part changes, re-opening channels whose trip has not expired. Admin API under `/admin/breaker`. `ForwardFilter` must `record` or `release` once on every exit after `tryAcquire`, or half-open permits leak. Skipped channels appear in traces as attempt status -1.
- `billing/`: `PricingPolicy` (default `PerTokenPricing`), `BillingService` (authorize before, settle after; settle = charge + trace in one transaction).
- `ratelimit/`: `KeyRateLimiter` (Resilience4j RateLimiter per api key, 1-minute fixed window). A changed `rpmLimit` replaces the limiter so it applies at once (`changeLimitForPeriod` waits for the next period). `RateLimitFilter` runs after PARSE so 429s are traced.
- Model catalog (V5): `models` = unified public names (prices nullable = unpriced = refused), `model_aliases` (alias PK, unique), `channel_models` (channel -> public model -> upstream name; FK to models, so channels can only serve catalog models). `ModelResolveFilter` (after PARSE) turns aliases into the unified name; everything after it (rate limit, billing, routing, traces, stats) uses the unified name; `request_logs.requested_model` keeps what the client sent. JPA maps aliases and deployments as `@ElementCollection`.
- `catalog/`: `RelayCatalog` serves hot-path reads (api keys, channels, prices, model names) from Caffeine caches. Admin services publish `CatalogChangedEvent`; caches are cleared AFTER_COMMIT (not `@CacheEvict`, which would clear before commit and let stale rows back in). Tests that seed through repositories must clear caches first.
- `repository/AnalyticsRepository`: native SQL via `EntityManager` for stats series / breakdown and the keys overview (date_trunc, percentile_cont, dynamic group column from the `StatsGroup` whitelist).
- `admin/`: controllers -> services -> repositories, DTOs with Bean Validation, `AdminExceptionHandler`.
- `entity/` JPA entities, `repository/` Spring Data interfaces, `domain/` records passed between layers, `security/` admin auth + key encryption (`EncryptedStringConverter`).
- Entities with gateway-assigned ids (`RequestLogEntity`) must track `isNew` via `@PostLoad/@PostPersist`, otherwise Spring Data silently skips deletes.
- `upstream/`: `UpstreamClient` applies connect / response-header timeouts and wraps every body in `IdleTimeoutInputStream` (a watchdog closes the stream when one read waits longer than `idle-timeout`; closing unblocks JDK HttpClient reads, verified on JDK 25). Don't test it with `PipedInputStream`: its close does not wake a blocked read.
- All code comments are written in Chinese.

- Test: `cd backend && mvn -q test -Dtest='RelayIntegrationTest,*AdapterTest,AffinityChannelSelectorTest,PerTokenPricingTest,RetryAfterTest,BreakerRulesTest,ChannelHealthTest,IdleTimeoutInputStreamTest,KeyRateLimiterTest'`; read `target/surefire-reports/TEST-*.xml`. Needs Docker; tests use local images `postgres:16` and `testcontainers/ryuk:0.12.0` (Docker Hub may be unreachable).
- Run: `docker compose -f backend/compose.yaml up -d`, then `GATEWAY_SECRET=... GATEWAY_ADMIN_TOKEN=... mvn spring-boot:run`. `GATEWAY_SECRET` is base64 of 32 bytes (`openssl rand -base64 32`); keep it, it decrypts stored channel keys. Admin API is `/admin/**` with `Authorization: Bearer <GATEWAY_ADMIN_TOKEN>`.
- Billing: prices in `models` are USD per 1M tokens by client-facing model name; cost = usage x price x user group_ratio, charged after the response. Unpriced models are refused.
- Requests are passed through, never converted: OpenAI clients only reach `openai` channels, Anthropic clients only `anthropic` channels. Channel `base_url` has no `/v1` suffix.

## frontend

- Dev: `cd frontend && npm install && npm run dev`; Vite proxies `/admin` to `GATEWAY_URL` (default `http://localhost:8080`). Log in with `GATEWAY_ADMIN_TOKEN`; it is kept in localStorage.
- Check: `npm run build` (vue-tsc type check + build).
- Look: follows the design delivered by the 画师 bot (`spec.md` tokens: accent #0A66FF / dark #3B8BFF, glass layers L1 nav / L2 panels / L3 dialogs, radii `--r-xs..--r-modal`). All styling lives in `src/styles/theme.css` (tokens `--text-*`, `--surface-*`, `--border-*`, `--ok/warn/err/neutral-*`, `--glass-l1/2/3-*`, Element Plus variable overrides); `src/theme.ts` toggles `html.dark` from `prefers-color-scheme`. Fonts: Geist / Geist Mono + PingFang SC; icons: Phosphor.
- Page header actions go through `<Teleport to="#page-actions" defer>` (the slot lives in `App.vue`'s header).
- Feedback: `notify.ts` (`toast.success/error/warning`, top-right; `confirmDanger()` for deletes). Don't call `ElMessage` / `ElMessageBox` directly.
- Building blocks: `StatusBadge` (icon + text, never color alone; `status.ts` maps HTTP codes), `Money` (6 decimals, dim tail), `EmptyState`, `TableSkeleton`. `health.ts` holds the sidebar's breaker count and 24h success rate (polled only while a token exists).
- Every `el-dialog` / `el-drawer` needs `append-to-body`: `.panel` uses `backdrop-filter`, which makes it the containing block for fixed children, so in-place overlays get clipped inside the panel.
- Element table colors are variables declared on `.el-table` itself; override them on `.el-table`, not `:root`.
- Each routed view must have a single root element (page transition uses `mode="out-in"`).
- Shared pieces: `lookups.ts` (id -> name tables for users / channels / keys / models; call `refresh()` after creating or renaming), `components/ChartPanel.vue` (ECharts; the designer's palette with two swaps that failed the dataviz validator: the gray 其他 slot became green, and too-light dark hues were re-stepped), `components/TraceDrawer.vue` (peek panel), `components/CommandPalette.vue` (⌘K). Views open their create dialog when the URL has `?action=new` (used by the palette).
- Trace page filters live in the URL query; the stats page drills down by pushing `/logs?from=&to=&model=...`. Stats buckets are cut in the browser time zone (`zone` param) on both sides.
- Global class names in `App.vue` (`.nav`, `.brand`, `.nav-badge`, ...) are unscoped; don't reuse them inside components.
- Element Plus in browser automation: multi-select needs a click on `.el-select__wrapper` then type + Enter (filling the combobox creates no tag); switches need a click on `.el-switch` (the role=switch input is hidden); the keys drawer is itself a dialog titled "...的密钥", so match the key dialog by its exact title.
