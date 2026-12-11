# llm-gateway

LLM API gateway: channels, model mapping, channel affinity for upstream prompt cache, per-request trace.

- `backend/`: Java 25, Spring Boot 4.1 (MVC + virtual threads), Postgres, Flyway. No Lombok (breaks on JDK 25).
- `frontend/`: admin UI, Vue 3 + Vite + TypeScript + Element Plus + vue-router.

## backend

- Test: `cd backend && mvn -q test -Dtest=RelayIntegrationTest`; read `target/surefire-reports/TEST-*.xml`. Needs Docker; tests use local images `postgres:16` and `testcontainers/ryuk:0.12.0` (Docker Hub may be unreachable).
- Run: `docker compose -f backend/compose.yaml up -d`, then `GATEWAY_SECRET=... GATEWAY_ADMIN_TOKEN=... mvn spring-boot:run`. `GATEWAY_SECRET` is base64 of 32 bytes (`openssl rand -base64 32`); keep it, it decrypts stored channel keys. Admin API is `/admin/**` with `Authorization: Bearer <GATEWAY_ADMIN_TOKEN>`.
- Billing: prices in `models` are USD per 1M tokens by client-facing model name; cost = usage x price x user group_ratio, charged after the response. Unpriced models are refused.
- Requests are passed through, never converted: OpenAI clients only reach `openai` channels, Anthropic clients only `anthropic` channels. Channel `base_url` has no `/v1` suffix.

## frontend

- Dev: `cd frontend && npm install && npm run dev`; Vite proxies `/admin` to `GATEWAY_URL` (default `http://localhost:8080`). Log in with `GATEWAY_ADMIN_TOKEN`; it is kept in localStorage.
- Check: `npm run build` (vue-tsc type check + build).
- Element Plus multi-select (channel models): browser automation must click `.el-select__wrapper`, then type and press Enter; filling the combobox does not create a tag.
