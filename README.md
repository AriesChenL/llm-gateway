<div align="center">

<img src="frontend/public/favicon.svg" width="72" height="72" alt="LLM Gateway Logo" />

# LLM Gateway

**高性能、生产级自托管大模型 API 网关**

统一接入 OpenAI · Anthropic · Gemini · DeepSeek · Kimi · 通义千问 · GLM · OpenRouter · Jev 决策模型 · 兼容中转，提供跨协议透明转译、Prompt Cache 粘性路由与诊断、TTFT 慢渠道软降级、精准计费、多实例协同与全套可视化管理后台。

<p>
  <a href="https://github.com/AriesChenL/llm-gateway/actions/workflows/ci.yml"><img src="https://github.com/AriesChenL/llm-gateway/actions/workflows/ci.yml/badge.svg" alt="CI" /></a>
  <img src="https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white" alt="Java 25" />
  <img src="https://img.shields.io/badge/Spring_Boot-4.2-6DB33F?logo=springboot&logoColor=white" alt="Spring Boot 4.2" />
  <img src="https://img.shields.io/badge/Vue-3.5-4FC08D?logo=vuedotjs&logoColor=white" alt="Vue 3" />
  <img src="https://img.shields.io/badge/PostgreSQL-16-4169E1?logo=postgresql&logoColor=white" alt="PostgreSQL 16" />
  <img src="https://img.shields.io/badge/Redis-7_(Optional)-DC382D?logo=redis&logoColor=white" alt="Redis 7" />
  <img src="https://img.shields.io/badge/Docker-Compose-2496ED?logo=docker&logoColor=white" alt="Docker Compose" />
</p>

[快速开始](#-快速开始) ·
[核心特性](#-核心特性) ·
[协议矩阵](#-协议支持矩阵) ·
[性能基准](#-性能基准) ·
[系统架构](#-系统架构) ·
[Agent CLI](#-agent-cli-llmgw) ·
[配置与接口](#-生产配置与管理接口) ·
[路线图](#-路线图)

</div>

---

## ✨ 核心特性

| 领域 | 能力说明 |
| :--- | :--- |
| **多协议透明转译** | 对外暴露 OpenAI Chat、OpenAI Responses、Anthropic Messages、OpenAI Embeddings、Decisions（决策模型）与 Models 六大入口；**同协议原样直通**，**跨协议经统一 IR 双向转换**，工具调用、思考内容、结构化输出、图片与 PDF 都会带过去，目标上游放不下的内容明确返回 400。Claude Code、Codex 可直接接 DeepSeek、Kimi、通义千问、Gemini、GLM 跑多轮工具调用。 |
| **Prompt Cache 优化与诊断** | 基于**加权 Rendezvous Hashing** 实现会话粘性路由，减少多渠道漂移导致的缓存失效；每条 Trace 记录 `systemHash` / `prefixHash` 前缀指纹与脱敏请求快照，便于对比两次请求的前缀差异；OpenAI 客户端接 Claude 时自动标记缓存断点。 |
| **高可用与自定义降级路径** | 实时统计各渠道 **P90 TTFT**，响应变慢时自动降权；支持热改熔断规则、**自定义降级路径**（混排指定渠道与自动路由节点，支持按错误类型 / 空响应 / 拒答触发，并在跨渠道/跨模型切换时自动清洗思考签名与专有推理参数）与 **模型 × 渠道容灾矩阵**。 |
| **Agent 会话归类与回溯** | 自动认出 **Claude Code** 与 **Codex** 的会话，其他客户端可用自定义 **Session Header**；聚合同一会话的每轮调用、耗时、降级与费用，提供**时间轴正序回溯**与可选 **Session 亲和路由**。 |
| **Agent CLI 与受控管理令牌** | 内置零运行时依赖 CLI（`llmgw`，管道/非交互终端自动输出 JSON）及 [`cli/SKILL.md`](cli/SKILL.md)；支持签发可吊销、按 **`read` / `keys` / `routing` / `admin`** 隔离的 `agw_adm_...` 管理令牌，无需暴露 `GATEWAY_ADMIN_TOKEN`，审计日志自动标记操作者（`master` / `cli:<name>`）。 |
| **精准计费与灵活定价** | 美元/百万 Token 四维明码标价（输入 / 输出 / 缓存读 / 缓存写），支持 **OpenRouter 官方标价一键同步**、**上下文阶梯价（整段/超额累进）**、**分时峰谷折扣（支持时区与跨午夜）**、**渠道级计费倍率（支持 0 倍免费渠道）** 与实时试算器；免费模型自动豁免余额拦截。 |
| **API Key 细粒度治理** | 支持 **RPM + TPM** 双维滑动窗口限流、日/周/月/总计周期预算、**预算用尽自动降级至低价模型**不断流、模型白名单、自动过期时间，以及客户端来源自动识别（Claude Code / Cursor / Codex CLI / Cherry Studio）。 |
| **高性能异步热路径** | 基于 Java 25 虚拟线程 + Caffeine 本地缓存 + **异步批量结算**；数据库故障时结算先存本地文件、恢复后自动补录，同一请求只扣一次。 |
| **运维与多实例闭环** | 原生内置**飞书 / 企微 / Slack / Discord / 自定义 HMAC Webhook** 告警、全量操作审计日志、脱敏配置快照导出与 Dry-Run 原子导入、Prometheus 指标与探针；配置 `REDIS_URL` 即平滑切换多实例分布式协同。 |

---

## 🔌 协议支持矩阵

### 入口端点

| 入口端点 | 用途 | 同协议直通 | 跨协议 IR 转译 | 流式 SSE | 工具调用 / 多模态 |
| :--- | :--- | :---: | :---: | :---: | :---: |
| `POST /v1/chat/completions` | OpenAI Chat 对话 | ✅ | ✅ | ✅ | ✅ |
| `POST /v1/responses` | OpenAI Responses API | ✅ | ✅ | ✅ | ✅ |
| `POST /v1/messages` | Anthropic Messages | ✅ | ✅ | ✅ | ✅ |
| `POST /v1/embeddings` | RAG 文本向量化 | ✅ | ✅ *(Gemini `:batchEmbedContents`)* | — | — |
| `POST /v1/decisions` | 决策模型：分类、路由、审核、打分（`/v1/systemone` 同义，供 TypeSafe SDK 使用） | ✅ | ✅ *(Gemini Decision)* | — | — |
| `GET /v1/models` | 对外统一模型目录 | ✅ | — | — | — |

### 上游渠道协议

全部支持独立代理与拉取上游模型列表；后台选厂商会自动填好地址。

| 协议标识 | 适用厂商 / 渠道 | 官方地址 | 备注 |
| :--- | :--- | :--- | :--- |
| `openai` | OpenAI 及任意 OpenAI 兼容中转 | `https://api.openai.com` | 支持 Chat / Embeddings / Decisions，流式自动补全 `include_usage` |
| `openai_responses` | OpenAI Responses 原生上游 | `https://api.openai.com` | 原生透传 `previous_response_id`、Reasoning 与内置工具 |
| `anthropic` | Anthropic Claude 官方及兼容中转 | `https://api.anthropic.com` | 原生保留 `anthropic-beta`、`cache_control`、`thinking` |
| `gemini` | Google Gemini (AI Studio) | `https://generativelanguage.googleapis.com` | 思考签名自动往返，Agent 多轮工具调用可用；Embeddings 与 Gemini Decision 自动转译 |
| `deepseek` | DeepSeek 官方 API | `https://api.deepseek.com` | 完整解析缓存命中与推理字段，按要求回传历史思考内容 |
| `kimi` | Kimi（月之暗面） | `https://api.moonshot.cn/v1`，国际站 `https://api.moonshot.ai/v1` | 两站的 Key 不通用；自动回传思考内容、去掉不可改的采样参数，缓存读写分开计费 |
| `qwen` | 通义千问（阿里云百炼） | `https://dashscope.aliyuncs.com/compatible-mode/v1` | 自动处理思考模式与强制工具、结构化输出的冲突；区分限流与欠费；支持 Embeddings |
| `glm` | 智谱 BigModel (GLM) | `https://open.bigmodel.cn/api/paas/v4` | 对话与 Embeddings 均支持，兼容官方 v4 流式用量 |
| `openrouter` | OpenRouter | `https://openrouter.ai/api/v1` | Chat / Responses / Messages / Embeddings / Decisions 全部原样直通，缓存标记与思考签名不丢失 |
| `typesafe` | TypeSafe Jev | `https://api.typesafe.ai` | 只有决策接口，对话请求会自动跳过这类渠道 |

> [!IMPORTANT]
> Kimi、通义千问、OpenRouter 与两家决策模型按官方文档适配并有自动化测试，但还没有用真实账号完整跑过，上线前请先用「测试」按钮和一次真实请求确认。包月的编程套餐（如百炼 Coding Plan）通常禁止接到自建后端，请使用按量付费的 Key。

### 决策模型

决策模型（TypeSafe Jev、Gemini Decision 等）不生成文本：给它一段内容和几个带类型的问题，它返回选项、分数与概率，适合分类、路由、审核和打分。

- 各家用同一种写法调用 `POST /v1/decisions`，换模型不用改代码；Gemini 的字段差异由网关转换，它不支持的问题类型返回 400。
- TypeSafe 官方 SDK 只要把 `base_url` 指到网关（不带 `/v1`）就能用。
- 不能接到 Claude Code 等聊天客户端，后台的「模型调试」也暂不支持。

---

## ⚡ 性能基准

在确定性本地 Mock 上游下剥离真实模型推理耗时，以 **`额外延迟 = 经网关延迟 − 直连 Mock 延迟`** 衡量网关自身开销。

> [!NOTE]
> 数据测于 2026-12-14 的版本，环境为 Apple M5 Pro（15 核 / 48 GB）+ 本地 Docker PostgreSQL 16，全功能开启。只反映这台机器上的量级，不能与其他网关在别的硬件、别的 Mock 上测得的数字直接比较。

<details>
<summary><strong>展开查看分维度完整实测数据（固定速率 / 持续极限 / 大上下文）</strong></summary>

#### 1. Open-Loop 固定速率扫频（付费非流式，每档 6 秒）

| 目标速率 | 实际 RPS | 网关 p50 | 额外 p50 | 额外 p95 | 额外 p99 | 平均 CPU 核数 | 峰值 RSS | 错误数 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 10 RPS | 10.2 | 1.77 ms | +1.30 ms | +3.01 ms | +7.10 ms | 0.191 | 612.8 MB | 0 |
| 50 RPS | 50.1 | 1.09 ms | +0.67 ms | +1.63 ms | +7.33 ms | 0.429 | 413.8 MB | 0 |
| 100 RPS | 100.1 | 0.87 ms | +0.54 ms | +1.67 ms | +7.83 ms | 0.265 | 351.6 MB | 0 |
| 500 RPS | 500.1 | 0.30 ms | +0.12 ms | +0.39 ms | +1.76 ms | 0.187 | 417.5 MB | 0 |
| 1,000 RPS | 1,000.1 | 0.28 ms | +0.16 ms | +0.40 ms | +4.47 ms | 0.295 | 425.2 MB | 0 |

#### 2. 持续极限吞吐（10 秒稳态，`c=64`）

| 模式 | 持续 RPS | 额外 p50 | 额外 p95 | 额外 p99 | 平均 CPU 核数 | 峰值 RSS | 错误数 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 付费非流式 (`c=64`) | 19,917.6 | +1.21 ms | +2.51 ms | +4.27 ms | 3.475 | 869.0 MB | 0 |
| 付费 SSE 流式 (`c=64`) | 18,106.4 | +1.09 ms | +2.08 ms | +2.21 ms | 3.620 | 838.5 MB | 0 |

#### 3. 大上下文载荷 + SSE 流式（1 KB → 4 MB / ~1M tokens）

| 请求体大小（估算 Token） | 吞吐 RPS | 网关 TTFT p50 | 额外 TTFT p50 | 额外 TTFT p99 | 额外总延迟 p50 | 额外总延迟 p99 | 峰值 RSS | 错误数 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 KB (~250 tok) | 12,827.2 | 0.46 ms | +0.16 ms | +2.64 ms | +0.20 ms | +2.61 ms | 842.2 MB | 0 |
| 100 KB (~25K tok) | 4,091.7 | 1.02 ms | +0.63 ms | +15.45 ms | +0.65 ms | +15.58 ms | 849.3 MB | 0 |
| 1 MB (~250K tok) | 827.8 | 4.24 ms | +3.21 ms | +11.31 ms | +3.24 ms | +11.35 ms | 896.2 MB | 0 |
| 4 MB (~1M tok) | 214.1 | 17.24 ms | +13.46 ms | +13.78 ms | +13.52 ms | +13.85 ms | 1,205.3 MB | 0 |

</details>

---

## 🚀 快速开始

### 方式一：Docker Compose 一键部署（推荐）

内置 PostgreSQL 16、Redis 7（自动开启多实例协同）、Java 25 后端与 Nginx 前端容器，单端口统一提供管理后台与 `/v1/*` 网关 API：

```bash
cp .env.example .env
# 编辑 .env，填入 GATEWAY_SECRET（openssl rand -base64 32）与 GATEWAY_ADMIN_TOKEN
docker compose up -d --build
```

启动后打开 `http://localhost:8080/`，用 `GATEWAY_ADMIN_TOKEN` 登录。第一次使用会进入「快速开始」：选厂商、填上游 Key、勾选模型，就能拿到可以直接用的 API Key。

- **网关 API**：`http://localhost:8080/v1/...`；**健康检查**：`GET /healthz`（`/actuator/*` 与 Prometheus 指标只在容器内网可见）
- **端口**：由 `.env` 的 `GATEWAY_PORT` 控制，**默认只监听本机**。对外提供服务请看下面的[公网部署](#公网部署)。
- **后端的 `GATEWAY_*` 选项**都可以直接写进 `.env`，见[环境变量清单](#%EF%B8%8F-生产配置与管理接口)。

### 方式二：本地开发运行

需要 **Java 25**、**Node.js 22.12+** 与 **Docker**（用于启动 PostgreSQL）：

```bash
# 1. 启动 PostgreSQL（账号、密码、库名都是 gateway，与后端默认值一致）
docker run -d --name llm-gateway-dev-db -p 127.0.0.1:5432:5432 \
  -e POSTGRES_USER=gateway -e POSTGRES_PASSWORD=gateway -e POSTGRES_DB=gateway postgres:16

# 2. 启动后端（默认监听 8080）
cd backend
export GATEWAY_SECRET=$(openssl rand -base64 32)   # 请保存下来：换了它，已保存的上游 Key 就解不开了
export GATEWAY_ADMIN_TOKEN=change-me-to-a-strong-token
# export REDIS_URL=redis://localhost:6379   # 可选：开启 Redis 多实例模式
mvn spring-boot:run

# 3. 另开终端启动前端管理台（默认代理 /admin 到 http://localhost:8080）
cd frontend
npm install
npm run dev
```

### 调用示例

用「快速开始」拿到 API Key 后即可接入。手动配置的顺序是：**模型**（要定价，没定价的模型返回 503）→ **渠道** → **用户**（要充值，余额为 0 时付费模型返回 402）→ **API Key**。

```bash
# OpenAI Chat Completions
curl http://localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer sk-your-key" \
  -H "Content-Type: application/json" \
  -d '{"model":"gpt-4o","messages":[{"role":"user","content":"Hello"}],"stream":true}'

# OpenAI Responses API
curl http://localhost:8080/v1/responses \
  -H "Authorization: Bearer sk-your-key" \
  -H "Content-Type: application/json" \
  -d '{"model":"gpt-4o","input":"Hello"}'

# Anthropic Messages（Claude Code 可直接配置 ANTHROPIC_BASE_URL=http://localhost:8080）
curl http://localhost:8080/v1/messages \
  -H "x-api-key: sk-your-key" \
  -H "anthropic-version: 2023-06-01" \
  -H "Content-Type: application/json" \
  -d '{"model":"claude-sonnet-4-5","max_tokens":1024,"messages":[{"role":"user","content":"Hello"}]}'

# OpenAI Embeddings
curl http://localhost:8080/v1/embeddings \
  -H "Authorization: Bearer sk-your-key" \
  -H "Content-Type: application/json" \
  -d '{"model":"text-embedding-3-small","input":"Hello vector world"}'

# 决策模型（Jev、Gemini Decision、OpenRouter 上的决策模型写法相同）
curl http://localhost:8080/v1/decisions \
  -H "Authorization: Bearer sk-your-key" \
  -H "Content-Type: application/json" \
  -d '{"model":"jev-latest","state":"我的卡被扣了两次款","questions":{"urgent":{"type":"noul","instructions":"用户是否着急？"}}}'
```

> 每个响应自动携带 `x-trace-id` 响应头（触发跨模型降级时附加 `x-fallback-model`，命中自定义 Session Header 时附加 `x-session-id`），可直接在后台「请求 Trace」或「会话回溯」页检索完整调用链路。

---

## 🏗️ 系统架构

```mermaid
flowchart LR
    Client["Client (Claude Code / Cursor / Codex / SDK)"] --> Filter["Relay Filter Chain (Auth · Parse · RateLimit · Model · Billing)"]
    Filter --> Router["Affinity Router (Rendezvous Hash + TTFT Soft-Degrade + Breaker)"]
    Router -->|"Same Protocol"| Pass["Zero-Loss Passthrough (OkHttp Pool 256)"]
    Router -->|"Cross Protocol"| IR["Unified IR (Protocol Adapters)"]
    Pass --> Up["Upstream Providers (OpenAI · Anthropic · Gemini · DeepSeek · Kimi · Qwen · GLM · OpenRouter · Jev)"]
    IR --> Up
    Filter -.->|"Async Batch (256 / 100ms)"| PG[("PostgreSQL 16 (Users · Logs · Audit)")]
    Router -.->|"Optional Multi-Instance"| Redis[("Redis 7 (Lua Limit · Breaker · TTFT · Pub/Sub)")]
    Router -.->|"Async Webhook"| Alert["Alerts (Feishu · WeCom · Slack · Discord)"]
```

### 仓库结构与扩展点

```text
├── backend/            Java 25 + Spring Boot 4.2（虚拟线程）+ JPA + Flyway + Caffeine + 可选 Redis + Actuator
├── frontend/           Vue 3.5 + Vite 8 + TypeScript + Element Plus + ECharts + Vitest + Nginx 镜像
├── cli/                零运行时依赖 TypeScript CLI（llmgw）与外部 Agent Skill（SKILL.md）
├── compose.yaml        完整生产栈编排（PostgreSQL + Redis + Backend + Frontend）
├── .env.example        生产环境变量模板
└── .github/workflows/  GitHub Actions CI（后端 Testcontainers 全量测试 + 前端与 CLI 单测及构建）
```

<details>
<summary><strong>展开查看后端分层与核心扩展点（<code>backend/src/main/java/com/lynn/gateway</code>）</strong></summary>

| 包名 | 职责 | 扩展方式 |
| :--- | :--- | :--- |
| `relay` | 转发入口与责任链：鉴权 → 解析 → 限流 → 模型解析 → 额度检查 → 转发 → 异步结算 | 新增步骤实现 `RelayFilter` |
| `protocol` | 多协议适配器与统一 IR（`protocol/ir`），以及向量、决策等非对话接口（`protocol/endpoint`） | 新协议实现 `ProtocolAdapter`，新的非对话接口实现 `EndpointAdapter` |
| `upstream` | OkHttp 5 直连 / 代理客户端与流空闲超时守卫；所有协议共用 | — |
| `routing` | 渠道选择策略（默认加权 Rendezvous Hashing `AffinityChannelSelector`） | 替换策略实现 `ChannelSelector` |
| `breaker` | 渠道熔断（`ChannelHealthBackend`）、TTFT 软降级（`ChannelLatencyStore`）与熔断规则 | 新规则新增 `BreakerRule` Bean |
| `billing` | 短 TTL 账户缓存（`AccountCache`）、周期预算校验、标准/阶梯/分时计价引擎与异步批量结算队列 | 自定义计价实现 `PricingPolicy` |
| `ratelimit` | API Key RPM / TPM 双维限流（单机内存 / Redis Lua 原子脚本） | 自定义存储实现 `RateLimitStore` |
| `alert` | Webhook 告警异步派发、策略化模板与多实例冷却去重（`AlertCooldownStore`） | 新告警渠道新增 `AlertChannelFormatter` Bean |
| `cluster` | 可选 Redis 连接、Pub/Sub 跨实例缓存失效广播与 Readiness 健康检查 | — |
| `catalog` | 热路径目录数据（Key、渠道、定价、别名、降级链）Caffeine 缓存与事务提交后广播失效 | — |
| `observability` | Prometheus / Micrometer 指标、Prompt Cache 前缀诊断与客户端来源识别 | — |
| `admin` | 管理接口、Playground 调试台、容灾矩阵、审计日志、配置快照导入导出与 OpenRouter 价格同步 | — |

</details>

---

## 🖥️ 管理后台一览

按 **观测 / 路由 / 访问** 三大分组组织，支持浅色 / 深色 / 跟随系统主题、手机浏览器与 `⌘K` / `Ctrl+K` 全局命令面板：

| 分组 | 页面 | 核心用途 |
| :--- | :--- | :--- |
| **观测** | **监控统计** · **请求 Trace** · **会话回溯** · **模型调试** · **告警通知** · **审计与备份** | 趋势看板与 2×2 Top 排行下钻；Trace 前缀缓存诊断、快照与两级留存清理；ReAct Agent 会话聚合、时间轴回溯与自定义 Header 配置；Playground 实时 SSE 原始帧调试；多通道 Webhook 告警配置；全量操作审计（含 `master` / `cli:<name>` 归属）与脱敏配置 Dry-Run 导入导出 |
| **路由** | **渠道** · **模型** · **降级路径** · **容灾矩阵** · **熔断策略** | 渠道代理/连通性测试/拉取模型；OpenRouter 标价一键同步与阶梯/分时定价试算；可视化编排跨渠道/跨模型自定义降级路径、触发条件与兼容清洗开关；模型 × 渠道容灾覆盖与单点风险矩阵；热改熔断阈值、TTFT 软降级参数与自定义规则 |
| **访问** | **API Key** · **Agent 令牌** · **用户** · **快速开始** · **接入指南** | 首次配置向导；Key 限流（RPM/TPM）、周期预算与超限降级模型、模型白名单与有效期；签发/吊销按 Scope 隔离的 Agent 管理令牌并一键复制 CLI 登录命令；用户管理与余额充值；自动生成 curl / Python / Node.js / Claude Code / Codex CLI / Cursor 接入代码（含决策接口） |

---

## 🤖 Agent CLI (`llmgw`)

项目内置零运行时依赖 CLI（Node.js 20+ 原生 `fetch`），供运维或外部 AI Agent 在最小权限下操作网关（详见 [`cli/README.md`](cli/README.md) 与 [`cli/SKILL.md`](cli/SKILL.md)）：

```bash
# 安装
cd cli && npm install && npm run build && npm link

# 在后台「Agent 令牌」页签发 agw_adm_... 令牌后登录（或通过环境变量 LLMGW_URL / LLMGW_TOKEN 注入）
llmgw auth login --url http://localhost:8080 --token agw_adm_xxxxxxxx
llmgw auth whoami

# 常用操作（在管道或 Agent Shell 非 TTY 环境下自动输出纯 JSON，退出码 0/1/2/3）
llmgw keys create --user 1 --name "react-agent" --rpm 60 --budget 20 --period monthly
UPSTREAM_API_KEY=... llmgw channels create --name kimi --protocol kimi --base-url https://api.moonshot.cn/v1 --models kimi-k3.1-pro
llmgw sessions list --tag-key agent --tag-value researcher --size 10
llmgw sessions replay "react-sess-001"
llmgw models set-fallback claude-sonnet-4-6 --steps "1:claude-sonnet-4-6,gpt-5.2,3:deepseek-chat!" --on-empty --on-refusal
llmgw matrix
```

---

## ⚙️ 生产配置与管理接口

### 多实例协同（可选 Redis）

只需配置 `REDIS_URL`（如 `redis://redis:6379`），多副本自动开启分布式协同；未配置时自动回退单机内存实现：
- **分布式限流**：Redis Lua 脚本原子维护 RPM / TPM 滑动窗口计数。
- **共享熔断与 TTFT 软降级**：熔断状态、半开试探名额与 P90 TTFT 窗口全集群共享（统一使用 Redis 服务端时钟）。
- **告警防刷屏与清理互斥**：Redis `SET NX EX` 跨实例冷却去重；Trace 两级留存清理通过 PostgreSQL Advisory Lock 互斥执行。
- **缓存失效广播与 Fail-Open**：管理端变更后经 Redis Pub/Sub 即时广播失效（含用户余额缓存）；默认 `gateway.redis.fail-open=true`，Redis 抖动时不阻塞线上请求。

### 公网部署

网关自身只提供 HTTP，请在前面放一层 HTTPS 反向代理，并限制后台只能从可信网络访问。以 Caddy 为例：

```caddyfile
gateway.example.com {
  @blocked {
    path /admin/*
    not remote_ip 203.0.113.0/24   # 换成你自己的办公网或 VPN 网段
  }
  respond @blocked 403
  reverse_proxy 127.0.0.1:8080 {
    flush_interval -1              # 流式输出不缓冲
  }
}
```

`GATEWAY_ADMIN_TOKEN` 请用 `openssl rand -hex 24` 生成。请求与回答的内容默认保存 7 天，不需要时在 `.env` 里设 `GATEWAY_TRACE_STORE_REQUEST_PREVIEW=false`。

### 备份与恢复

后台「审计与备份」导出的是配置，**不含用户、余额、API Key 和上游 Key**，不能代替数据库备份。

```bash
# 备份（建议每天执行，并把 .env 里的 GATEWAY_SECRET 单独保管：丢了它，数据库里的上游 Key 都解不开）
docker compose exec -T postgres pg_dump -U gateway -Fc gateway > gateway-$(date +%F).dump

# 恢复到一套新环境（使用原来的 GATEWAY_SECRET）
docker compose up -d postgres
docker compose exec -T postgres pg_restore -U gateway -d gateway --clean --if-exists < gateway-2026-01-01.dump
docker compose up -d
```

### 关键行为约束

- **异步批量结算**：请求结束后先扣减本地余额缓存，再按批（默认 256 条 / 100ms）在一个事务里扣费、累加 Key 花费账本并写入 `request_logs`。
  - 数据库不可用时整批存到 `GATEWAY_BILLING_JOURNAL_DIR`，恢复后自动补录，按 trace 去重不会重复扣费；个别写不进去的记录存到同目录的 `rejected.jsonl`，需要人工处理。
  - 优雅停机会排空全部在途记录。进程被强杀时，内存里还没落库的部分（通常不到一秒）和进行中的请求会丢失。
- **额度占用**：请求发出前按预估花费占用余额与预算，避免并发冲过头；占满时返回 429，稍后可重试。上游没给用量或中途断开时按内容长度估算计费，并在 Trace 里标明。
- **断流处理**：还没向客户端发出内容时自动换渠道；已经发出一部分则补一帧错误，不会把半截回答伪装成正常结束。
- **请求体与超时**：后端请求体上限 30 MB（Nginx 预留 32 MB）；默认连接超时 10s、流式首包 60s、非流式 600s、流式帧间空闲超时 120s（超时立即 cancel 底层 OkHttp Call）。
- **安全加密**：上游渠道 Key、代理密码、Webhook 地址与签名密钥均经 AES-GCM 加密落库，管理接口与配置导出不回显明文；渠道换主机时必须重新填写上游 Key。

<details>
<summary><strong>展开查看环境变量清单</strong></summary>

| 变量名 | 必填 | 默认值 | 说明 |
| :--- | :---: | :--- | :--- |
| `GATEWAY_SECRET` | ✅ | — | 32 字节 Base64 密钥（`openssl rand -base64 32`），用于加密上游 Key 与代理凭据 |
| `GATEWAY_ADMIN_TOKEN` | ✅ | — | 管理后台登录及 `/admin/**` Bearer Token |
| `SERVER_PORT` | — | `8080` | 后端监听端口 |
| `DB_URL` | — | `jdbc:postgresql://localhost:5432/gateway?reWriteBatchedInserts=true` | PostgreSQL JDBC 连接串 |
| `DB_USER` / `DB_PASSWORD` | — | `gateway` / `gateway` | 数据库凭据 |
| `DB_POOL_SIZE` | — | `32` | HikariCP 最大连接数 |
| `REDIS_URL` | — | *(空)* | Redis 地址，配置后自动启用多实例分布式模式 |
| `GATEWAY_REDIS_FAIL_OPEN` | — | `true` | Redis 异常时是否自动降级到本机内存放行 |
| `GATEWAY_BILLING_ASYNC_SETTLE` | — | `true` | 是否开启异步批量聚合结算 |
| `GATEWAY_BILLING_BATCH_SIZE` | — | `256` | 单批最大结算记录数 |
| `GATEWAY_BILLING_FLUSH_INTERVAL` | — | `100ms` | 异步批处理最大刷盘间隔 |
| `GATEWAY_BILLING_ACCOUNT_CACHE_TTL` | — | `1s` | 账户余额本地缓存 TTL |
| `GATEWAY_TRACE_STORE_REQUEST_PREVIEW` | — | `true` | 是否记录脱敏上游请求预览（用于缓存前缀诊断） |
| `GATEWAY_BILLING_JOURNAL_DIR` | — | `data/billing-journal` | 数据库故障时暂存结算记录的目录（compose 已挂载持久卷） |
| `GATEWAY_SHUTDOWN_TIMEOUT` | — | `120s` | 停机时等待进行中请求的最长时间；compose 的 `stop_grace_period` 要比它大 |
| `GATEWAY_PORT` / `GATEWAY_BIND` | — | `8080` / `127.0.0.1` | compose 对外端口与监听地址 |
| `ACTUATOR_HEALTH_DETAILS` | — | `never` | Actuator 健康检查详情策略（`never` / `when-authorized` / `always`） |

</details>

<details>
<summary><strong>展开查看管理接口列表（需携带 <code>Authorization: Bearer &lt;GATEWAY_ADMIN_TOKEN 或 agw_adm_...&gt;</code>）</strong></summary>

| 接口 | 说明 |
| :--- | :--- |
| `GET /admin/auth/whoami`，`GET/POST /admin/tokens`，`PUT/DELETE /admin/tokens/{id}` | 当前管理令牌自检与 Agent 访问令牌签发/吊销（`admin` scope） |
| `GET/POST /admin/channels`，`PUT/DELETE /admin/channels/{id}` | 渠道 CRUD（含独立代理与模型映射） |
| `GET /admin/channels/health`，`POST /admin/channels/{id}/reset-breaker` | 渠道熔断/软降级健康态与手动恢复 |
| `POST /admin/channels/upstream-models`，`POST /admin/channels/{id}/test` | 拉取上游模型列表 / 最小请求测试连通性 |
| `GET/PUT/DELETE /admin/breaker/settings`，`/admin/breaker/rules` | 全局熔断与 TTFT 软降级策略、自定义熔断规则 |
| `GET/PUT/DELETE /admin/models`，`PUT /admin/models/fallback-policy`，`GET /admin/models/official-pricing` | 模型目录、别名、自定义降级路径、定价规则与 OpenRouter 官方标价同步 |
| `GET/POST /admin/users`，`PUT /admin/users/{id}`，`POST /admin/users/{id}/topup` | 用户管理与余额充值/冲正 |
| `GET /admin/keys`，`GET/POST /admin/users/{id}/keys`，`PUT/DELETE /admin/keys/{id}` | API Key 管理、RPM/TPM 限流、周期预算与白名单 |
| `GET /admin/logs`，`GET/PUT /admin/logs/retention` | 请求 Trace 多维检索与两级自动留存清理 |
| `GET /admin/sessions`，`GET /admin/sessions/detail`，`GET/PUT /admin/sessions/settings` | ReAct Agent 会话聚合列表、时间轴回溯与自定义 Header 配置 |
| `GET /admin/stats`，`/admin/stats/series`，`/admin/stats/breakdown` | 监控汇总、趋势图与 2×2 Top 排行 |
| `GET/POST /admin/alerts/channels`，`POST /admin/alerts/channels/{id}/test` | Webhook 告警通道管理与一键测试推送 |
| `GET /admin/ops/audit-logs`，`GET /admin/ops/matrix` | 管理员操作审计日志、模型 × 渠道容灾矩阵 |
| `GET /admin/ops/config/export`，`POST /admin/ops/config/import` | 脱敏配置 JSON 导出、Dry-Run 预检与原子导入 |
| `POST /admin/playground/chat` | 管理后台模型调试台（支持流式 SSE 与非流式） |

</details>

---

## 🧪 开发与测试

```bash
# 后端全量测试（需 Docker 自动拉起 PostgreSQL / Redis Testcontainers）
cd backend && mvn test

# 前端单元测试与组件测试（Vitest + Vue Test Utils）
cd frontend && npm run test:run

# 前端类型检查与生产构建
cd frontend && npm run build

# CLI 类型检查、单元测试与构建
cd cli && npm run typecheck && npm run test:run && npm run build
```

---

## 🗺️ 路线图

按优先级排列：

- [ ] **渠道并发与 RPM 保护**：给每个上游渠道设上限，在触发上游 429 之前就分流
- [ ] **自动说明缓存为什么没命中**：对比同一会话的上一次请求，直接指出是 System 变了、换了渠道还是间隔过长
- [ ] **渠道分组**：按用户或 API Key 限定可用渠道（如官方直连组与低价中转组）
- [ ] **Azure OpenAI / AWS Bedrock 渠道模板**：两家都提供兼容接口，用真实账号验证后补上模板与说明

暂不做：网关侧响应缓存（Agent 场景很难命中）、单渠道多 Key 轮询（会打散 Prompt Cache，可以建多个同优先级渠道代替）、支付与兑换码。

---

## 📄 许可证

Copyright 2026 AriesChenL。基于 [Apache License 2.0](LICENSE) 开源，可以自由使用、修改和商用。
