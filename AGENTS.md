# llm-gateway

LLM API gateway: channels, model mapping, channel affinity for upstream prompt cache, per-request trace.

- `backend/`: Java 25, Spring Boot 4.1 (MVC + virtual threads), Postgres, Flyway. No Lombok (breaks on JDK 25).
- `frontend/`: admin UI (not started).

## backend

- Test: `cd backend && mvn -q test -Dtest=RelayIntegrationTest`; read `target/surefire-reports/TEST-*.xml`. Needs Docker; tests use local images `postgres:16` and `testcontainers/ryuk:0.12.0` (Docker Hub may be unreachable).
- Run: `docker compose -f backend/compose.yaml up -d`, then `GATEWAY_SECRET=$(openssl rand -base64 32) mvn spring-boot:run`. Keep the secret: it decrypts stored channel keys.
- Requests are passed through, never converted: OpenAI clients only reach `openai` channels, Anthropic clients only `anthropic` channels. Channel `base_url` has no `/v1` suffix.
