# LLM Gateway

一个自建的大模型 API 网关：把多个厂商的上游账号（渠道）汇总成统一入口，支持跨协议透明转译、按用户发放 API Key、灵活定价计费、多实例协同，并记录每个请求的完整链路。

## 功能

- **多协议统一入口与透明转译**：
  - 对外暴露 OpenAI `POST /v1/chat/completions`、OpenAI Responses `POST /v1/responses`、Anthropic `POST /v1/messages`、**OpenAI Embeddings `POST /v1/embeddings`** 以及 `GET /v1/models`，支持流式与非流式、工具调用、多模态图片输入与 RAG 文本向量化。
  - 上游支持 6 种原生厂商协议：`openai`、`openai_responses`、`anthropic`、`gemini`、`deepseek`、`glm`（Embeddings 支持 OpenAI / 兼容中转 / GLM 直通及 Gemini `:batchEmbedContents` 跨协议转译）。
  - **同协议零损耗直通，跨协议统一 IR 双向适配**：入口与渠道协议一致时原样透传（保留缓存标记与扩展字段）；跨协议时通过统一 IR + 各厂商官方 Java SDK（OpenAI / Anthropic / Google GenAI / ZAI）自动转换。
- **统一模型目录与跨模型降级链**：后台维护对外模型目录、别名与有序降级链（`fallbackModels`），并支持一键同步 OpenRouter 官方标价。当主模型的所有可用渠道均失败或熔断时，自动按序尝试备选模型，按实际执行模型计费并在响应头返回 `x-fallback-model`。
- **渠道管理与独立代理**：每个渠道可配置提供哪些对外模型（支持从上游拉取模型列表）、优先级、权重、启用状态以及渠道级 HTTP / HTTPS / SOCKS5 代理。上游 Key 与代理凭据均经 AES-GCM 加密落库，后台不回显。
- **缓存友好的路由与软降级感知**：基于加权 Rendezvous Hashing，同一个会话尽量命中同一个渠道提高 Prompt Cache 命中率；内置 **TTFT 慢渠道自动降权（软降级感知路由）**，实时统计各渠道 P90 首字耗时，响应偏慢时自动排在健康快渠道之后（无备选时仍可兜底），回落至阈值 80% 以下提前恢复。
- **自动切换与可视化熔断**：上游连不上、超时、返回 `401/403/429/5xx` 或命中熔断规则时自动切换下一个渠道；其他 `4xx` 原样返回给调用方。熔断参数、软降级参数、内置规则和自定义规则均可在后台「熔断策略」页热修改，保存后立即生效。
- **API Key 细粒度治理**：按 API Key 支持 RPM 与 TPM 双维度滑动窗口限流、周期预算（日/周/月/总计）与超限自动降级模型（`budgetFallbackModel`）、模型白名单、自动过期时间，以及客户端来源自动识别（Claude Code / Cursor / Codex CLI / Cherry Studio 等）。
- **灵活定价与计费**：支持基础四类 token 单价（输入、输出、缓存读、缓存写），全零单价的免费模型自动豁免余额与预算拦截；可选配置**上下文长度阶梯价**（整段 / 超额累进）与**分时峰谷规则**（倍率折扣 / 覆盖单价，支持时区与跨午夜时段），最终乘以用户倍率。
- **内置 Webhook 告警通知**：原生支持飞书交互卡片（含官方 HMAC 签名）、企业微信 Markdown、Slack、Discord 与自定义签名 JSON Webhook；覆盖渠道熔断/恢复、慢渠道降权、Key 预算 80%/100% 预警与用户低余额告警，通过虚拟线程 + 并发背压异步投递，内置防刷屏冷却去重。
- **Trace 前缀诊断与两级自动留存**：记录 Prompt Cache 前缀指纹（`systemHash`/`prefixHash`）与脱敏上游请求快照，支持按前缀哈希筛选排查缓存失效；内置两级留存自动清理（先清快照大文本、再分批删除历史行，PostgreSQL Advisory Lock 保障多实例互斥）。
- **多实例扩展（可选 Redis）**：配置 `REDIS_URL`（或 `gateway.redis.enabled=true`）后自动启用分布式模式——多副本共享 API Key RPM/TPM 限流、共享渠道熔断与半开试探名额、共享软降级 TTFT 窗口与降权状态、共享告警防刷屏冷却，并通过 Redis Pub/Sub 实时广播目录缓存、告警通道与熔断配置失效。未配置 Redis 时自动回退单机内存实现，零侵入本地开发。
- **生产可运维性**：内置 Spring Boot Actuator（`/actuator/health`、`liveness`、`readiness`）与 Prometheus 指标（`/actuator/prometheus`，含请求数、耗时、token 用量），支持优雅停机，并提供完整的 Docker / Nginx / Compose 生产编排与 GitHub Actions CI。
- **管理审计日志、配置快照与容灾矩阵**：全量记录渠道、模型定价、用户充值、API Key、熔断策略、告警通道与配置导入的脱敏前后快照；支持脱敏 JSON 快照导出、Dry-Run 预检与原子导入（绝不导出明文密钥）；内置「模型 × 渠道容灾矩阵」，一眼定位单点风险模型、慢响应降权与熔断缺口。
- **管理后台（Vue 3）**：扁平白卡风格，支持浅色 / 深色主题切换与跟随系统，提供 12 个业务页面与 `⌘K` / `Ctrl+K` 命令面板：
  - **监控统计**：请求数、错误率、缓存命中率、费用指标卡，趋势图与 2×2 Top 排行（模型 / 渠道 / 用户 / 客户端工具），点击即可下钻筛选好的 Trace。
  - **请求 Trace**：多维筛选（含 `prefixHash` 与客户端筛选，条件写入 URL 可分享）、侧滑详情抽屉、缓存前缀诊断与脱敏请求快照、两级留存清理弹窗、渠道尝试时间轴、键盘 `↑↓` / `j/k` 切换。
  - **模型调试（Playground）**：多轮对话测试各入口协议与指定渠道，实时观测 SSE 原始帧、路由链路、TTFT/总耗时与 Prompt Caching 命中。
  - **告警通知**：管理飞书/企微/Slack/Discord/自定义 Webhook 通道、签名密钥、订阅事件、冷却时长与一键测试推送。
  - **审计与备份**：按资源类型/关键词检索操作审计日志并对比变更前后快照；一键导出脱敏配置 JSON、预检 Dry-Run 差异并原子导入。
  - **容灾矩阵**：可视化展示全部模型 × 渠道实时覆盖度、P90 首字耗时、单点风险评级并支持矩阵内一键恢复。
  - **渠道 / 模型 / 熔断策略 / API Key / 用户**：含渠道一键连通性测试、实时 P90 TTFT 与软降级恢复、OpenRouter 官方标价一键同步、定价规则试算器、Key 预算与模型白名单配置。
  - **接入指南**：自动生成 curl / Python / Node.js 与 Claude Code / Codex CLI / Cursor / Cherry Studio 配置片段（含 Chat / Responses / Anthropic / Embeddings 四套入口）。

## 目录结构

```text
backend/            后端：Java 25 + Spring Boot 4.1（虚拟线程）+ JPA + PostgreSQL + Flyway + 可选 Redis + Actuator
frontend/           管理后台：Vue 3 + Vite + TypeScript + Element Plus + ECharts + Vitest + Nginx 生产镜像
compose.yaml        完整生产栈编排：PostgreSQL + Redis + Backend + Frontend (Nginx)
.env.example        生产编排环境变量模板
.github/workflows/  GitHub Actions CI（后端测试 + 前端测试与构建）
```

后端分层（`backend/src/main/java/com/lynn/gateway`）：

| 包 | 作用 | 扩展方式 |
|---|---|---|
| `relay` | 转发入口与责任链：鉴权 → 解析 → 模型解析 → 限流 → 额度检查 → 转发，结束后统一结算 | 新增步骤加一个 `RelayFilter` |
| `protocol` | 协议适配器与统一 IR（`protocol/ir`）：OpenAI Chat、OpenAI Responses、Anthropic、Gemini、DeepSeek、GLM | 新协议加 `ProtocolAdapter` 实现 |
| `upstream` | OkHttp 4.12 直连/代理客户端、流空闲超时守卫，以及 `upstream/sdk` 厂商官方 SDK 执行器 | 新厂商 SDK 加 `VendorSdkExecutor` |
| `routing` | 渠道尝试顺序（默认 `AffinityChannelSelector`） | 换路由策略实现 `ChannelSelector` |
| `breaker` | 渠道熔断（`ChannelHealthBackend`）、TTFT 软降级感知（`ChannelLatencyStore`）与可插拔 `BreakerRule` | 新规则加 `BreakerRule` Bean；自定义存储实现对应 Store |
| `alert` | Webhook 告警派发、策略化消息格式化、防刷屏冷却（`AlertCooldownStore`） | 新渠道加 `AlertChannelFormatter` Bean |
| `ratelimit` | API Key RPM / TPM 双维限流（单机 / 多实例 Redis Lua） | 自定义后端实现 `RateLimitStore` |
| `cluster` | 可选 Redis 连接、Pub/Sub 集群失效广播与 Redis 健康检查 | |
| `billing` | 余额与周期预算检查、标准/阶梯/分时计价引擎（`PricingCalculator`）、事务结算 | 换计价方式实现 `PricingPolicy` |
| `catalog` | 转发热路径数据（Key、渠道、价格、模型别名、降级链）Caffeine 缓存 + 提交后失效与广播 | |
| `observability` | Prometheus / Micrometer 指标（`GatewayMetrics`）、缓存前缀诊断与客户端来源识别 | |
| `admin` | 管理接口、Playground 调试与统计查询 | |
| `entity` / `repository` / `domain` / `security` | JPA 实体、Spring Data 仓库、领域模型、管理员鉴权与字段加密 | |

## 快速开始

### 方式一：Docker Compose 一键生产部署（推荐）

包含 PostgreSQL、Redis（自动开启多实例协同）、后端网关与 Nginx 前端容器（对外暴露统一端口，同时提供管理后台 UI 与 `/v1/*` API）：

```bash
cp .env.example .env
# 编辑 .env，填入 GATEWAY_SECRET（openssl rand -base64 32）和 GATEWAY_ADMIN_TOKEN
docker compose up -d --build
```

启动后访问 `http://localhost:8080`（端口可通过 `.env` 的 `GATEWAY_PORT` 修改）：
- 管理后台：`http://localhost:8080/`
- 网关 API：`http://localhost:8080/v1/chat/completions`、`/v1/responses`、`/v1/messages`、`/v1/models`
- Nginx 探针：`GET /healthz`；后端 Actuator 探针与 Prometheus 指标（`/actuator/health/*`、`/actuator/prometheus`）默认仅在容器内网暴露，不经 Nginx 对外透出。

### 方式二：本地开发运行

#### 1. 启动数据库（及可选 Redis）

```bash
# 在仓库根目录执行（仅起 Postgres；如需本地验证多实例模式可追加 redis）
docker compose up -d postgres
```

#### 2. 启动后端（需要 Java 25）

```bash
cd backend
export GATEWAY_SECRET=$(openssl rand -base64 32)   # 加密渠道 Key 和代理密码，务必保存好
export GATEWAY_ADMIN_TOKEN=换成一个至少16位的管理员口令
# 可选：启用 Redis 多实例协同（不设则走单机内存）
# export REDIS_URL=redis://localhost:6379
mvn spring-boot:run
```

后端默认监听 `8080`。可用 `DB_URL`、`DB_USER`、`DB_PASSWORD`、`REDIS_URL`、`SERVER_PORT` 覆盖默认配置。

#### 3. 启动管理后台

```bash
cd frontend
npm install
npm run dev
```

打开终端显示的地址，用 `GATEWAY_ADMIN_TOKEN` 登录。开发模式下 `/admin` 请求默认代理到 `http://localhost:8080`，可用 `GATEWAY_URL` 修改。

### 调用示例

在后台依次添加**模型**（含价格）、**渠道**（填上游地址、Key 与模型映射）、**用户与 API Key** 后，即可用标准协议调用：

```bash
# OpenAI Chat Completions
curl http://localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer sk-你的key" -H "Content-Type: application/json" \
  -d '{"model":"gpt-4o","messages":[{"role":"user","content":"你好"}],"stream":true}'

# OpenAI Responses API
curl http://localhost:8080/v1/responses \
  -H "Authorization: Bearer sk-你的key" -H "Content-Type: application/json" \
  -d '{"model":"gpt-4o","input":"你好"}'

# Anthropic Messages
curl http://localhost:8080/v1/messages \
  -H "x-api-key: sk-你的key" -H "anthropic-version: 2023-06-01" -H "Content-Type: application/json" \
  -d '{"model":"claude-sonnet","max_tokens":1024,"messages":[{"role":"user","content":"你好"}]}'
```

每个响应都带 `x-trace-id` 头，可在后台「请求 Trace」页直接检索。

## 多实例部署说明

通过配置 `REDIS_URL`（例如 `redis://redis:6379` 或 `rediss://:password@host:6379/0`）即可水平扩展多个 `backend` 实例：

- **分布式限流**：`RedisRateLimitStore` 通过 Lua 原子脚本在 Redis 中维护每分钟 RPM 与 TPM 固定窗口计数，修改上限后全集群立即生效。
- **共享渠道熔断与软降级**：`RedisChannelHealthBackend` 与 `RedisChannelLatencyStore` 将熔断状态（`CLOSED` / `OPEN` / `HALF_OPEN`）、错误率滑动窗口、调用历史、半开试探名额以及 P90 TTFT 慢渠道降权窗口存储在 Redis 中（统一使用 Redis 服务端时钟，避免节点时钟漂移）；任一实例触发熔断、慢降权或管理员手动恢复后，所有副本立即同步。
- **跨实例告警防刷屏与清理互斥**：`RedisAlertCooldownStore` 通过 `SET NX EX` 在集群内原子去重告警，避免多副本重复推送；`TraceRetentionService` 使用 PostgreSQL Advisory Lock 保证定时留存清理在多实例下互斥执行。
- **跨实例缓存失效广播**：管理员修改 API Key、渠道、模型目录、熔断策略或告警通道后，通过 Redis Pub/Sub（`<prefix>:events`）即时通知其他副本失效本地缓存或重载配置（同时保留 30 秒 TTL 作为兜底）。
- **容错降级**：默认开启 `gateway.redis.fail-open=true`，当 Redis 短暂抖动时自动降级到本机内存限流/熔断/软降级/冷却，避免阻塞线上流量；`/actuator/health/readiness` 会自动纳入 `gatewayRedis` 健康检查。

## 关键行为说明

- **模型名解析**：请求中的 `model` 先按目录解析成统一名（别名自动映射），不存在返回 `404 model_not_found`。计费、限流、Trace、统计统一按标准名记账，Trace 同时保留 `requested_model`。
- **计费与先用后扣**：请求结束后根据上游返回的真实用量扣费，并与 Trace 写入放在同一数据库事务中；并发请求可能将余额扣至略低于 0，后续请求会被 `402` 拒绝。
- **请求体上限**：后端 30MB（Nginx 生产配置预留 32MB）。
- **上游超时**（`gateway.upstream.*` 可配）：连接 10 秒；流式首包 60 秒，非流式 600 秒；流式帧间空闲超时 120 秒（超时会主动取消底层 OkHttp Call 并断开连接）。

## 熔断规则

每个渠道支持两条熔断路径：

1. **滑动窗口错误率**（内置）：默认最近 20 次调用中故障占比达到 50% 即熔断 60 秒。
2. **可扩展熔断规则**（`BreakerRule`）：每次调用后按调用结果与近期历史判断，多条命中取最长熔断时长：
   - `upstream-auth`：上游返回 `401/403`（默认熔断 10 分钟）
   - `quota-exhausted`：上游提示额度耗尽（默认熔断 1 小时）
   - `retry-after`：上游 `429/503` 携带 `Retry-After`（按上游要求，上限 10 分钟）
   - **后台自定义规则**：在「熔断策略」页配置状态码与错误关键词组合，即时生效。

如需编写复杂状态规则，只需新增一个实现 `BreakerRule` 的 Spring `@Component` Bean。

## 管理接口

所有 `/admin/**` 接口需携带 `Authorization: Bearer <GATEWAY_ADMIN_TOKEN>`：

| 接口 | 说明 |
|---|---|
| `GET/POST /admin/channels`，`PUT/DELETE /admin/channels/{id}` | 渠道（含代理配置与上游模型映射） |
| `GET /admin/channels/health`，`POST /admin/channels/{id}/reset-breaker` | 渠道熔断状态、手动恢复 |
| `POST /admin/channels/upstream-models` | 拉取上游可用模型名 |
| `POST /admin/channels/{id}/test` | 最小请求测试渠道连通性（不计费、不记 Trace、不影响熔断） |
| `GET/PUT/DELETE /admin/breaker/settings` | 全局熔断配置（`DELETE` 恢复默认） |
| `GET/POST /admin/breaker/rules`，`PUT/DELETE /admin/breaker/rules/{id}` | 自定义熔断规则 |
| `GET/PUT/DELETE /admin/models` | 模型目录、别名与基础/阶梯/分时定价规则 |
| `GET/POST /admin/users`，`PUT /admin/users/{id}`，`POST /admin/users/{id}/topup` | 用户管理与充值/冲正 |
| `GET /admin/keys`，`GET/POST /admin/users/{id}/keys`，`PUT/DELETE /admin/keys/{id}` | API Key 管理、用量概览与 RPM 限流 |
| `GET /admin/logs` | 请求 Trace 分页与多维筛选 |
| `GET /admin/stats`，`GET /admin/stats/series`，`GET /admin/stats/breakdown` | 监控汇总、趋势图与 Top 排行 |
| `GET /admin/lookups` | 用户、渠道、Key、模型名称映射表 |
| `GET /admin/ops/audit-logs` | 分页检索管理员操作审计日志与变更前后脱敏快照 |
| `GET /admin/ops/config/export`，`POST /admin/ops/config/import` | 导出脱敏配置快照，支持 Dry-Run 预检与安全合并导入 |
| `GET /admin/ops/matrix` | 获取模型 × 渠道实时容灾覆盖矩阵与单点风险评级 |
| `POST /admin/playground/chat` | 管理后台模型调试台（支持流式 SSE 与非流式） |

## 开发与测试

```bash
# 后端全量测试（需要 Docker，自动拉起临时 PostgreSQL 与 Redis 容器）
cd backend && mvn test

# 前端单元测试与组件测试（Vitest + Vue Test Utils）
cd frontend && npm run test:run

# 前端类型检查与生产构建
cd frontend && npm run build
```

## 还没做

- 管理员多账号、RBAC 权限与操作审计日志
- 终端用户自助控制台
- 非对话类接口（如 `/v1/embeddings`、图片、语音、Batch/Files）
- 更细粒度配额（TPM 限流、Key 有效期/模型白名单、日/月预算告警）
