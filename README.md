<div align="center">

<img src="frontend/public/favicon.svg" width="72" height="72" alt="LLM Gateway Logo" />

# LLM Gateway

**高性能、生产级自托管大模型 API 网关**

统一接入 OpenAI · Anthropic · Gemini · DeepSeek · GLM · 兼容中转，提供跨协议透明转译、Prompt Cache 粘性路由与诊断、TTFT 慢渠道软降级、精准计费、多实例协同与全套可视化管理后台。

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
| **多协议透明转译** | 对外暴露 OpenAI Chat、OpenAI Responses、Anthropic Messages、OpenAI Embeddings 与 Models 五大入口；**同协议零损耗直通**（保留 `cache_control`、`thinking` 等最新扩展字段），**跨协议经统一 IR + 官方 SDK 双向转译**。 |
| **Prompt Cache 优化与诊断** | 基于**加权 Rendezvous Hashing** 实现会话粘性路由，减少多渠道漂移导致的缓存击穿；每条 Trace 自动记录 `systemHash` / `prefixHash` 前缀指纹与脱敏请求快照，一键定位缓存未命中原因。 |
| **高可用与自定义降级路径** | 实时统计各渠道 **P90 TTFT**，响应变慢时自动降权；支持热改熔断规则、**自定义降级路径**（混排指定渠道与自动路由节点，支持按错误类型 / 空响应 / 拒答触发，并在跨渠道/跨模型切换时自动清洗思考签名与专有推理参数）与 **模型 × 渠道容灾矩阵**。 |
| **Agent 会话归类与回溯** | 面向 ReAct Agent 等多轮编排场景，支持自定义 **Session Header**、Tag 前缀与额外采集头；自动聚合同一会话的每轮调用、耗时、降级与费用，提供**时间轴正序回溯**与可选 **Session 亲和路由**。 |
| **Agent CLI 与受控管理令牌** | 内置零运行时依赖 CLI（`llmgw`，管道/非交互终端自动输出 JSON）及 [`cli/SKILL.md`](cli/SKILL.md)；支持签发可吊销、按 **`read` / `keys` / `routing` / `admin`** 隔离的 `agw_adm_...` 管理令牌，无需暴露 `GATEWAY_ADMIN_TOKEN`，审计日志自动标记操作者（`master` / `cli:<name>`）。 |
| **精准计费与灵活定价** | 美元/百万 Token 四维明码标价（输入 / 输出 / 缓存读 / 缓存写），支持 **OpenRouter 官方标价一键同步**、**上下文阶梯价（整段/超额累进）**、**分时峰谷折扣（支持时区与跨午夜）**、**渠道级计费倍率（支持 0 倍免费渠道）** 与实时试算器；免费模型自动豁免余额拦截。 |
| **API Key 细粒度治理** | 支持 **RPM + TPM** 双维滑动窗口限流、日/周/月/总计周期预算、**预算用尽自动降级至低价模型**不断流、模型白名单、自动过期时间，以及客户端来源自动识别（Claude Code / Cursor / Codex CLI / Cherry Studio）。 |
| **高性能异步热路径** | 基于 Java 25 虚拟线程 + Caffeine 本地缓存 + **异步批量聚合结算**（按用户聚合扣费 + PostgreSQL 批量写入 `request_logs`，停机自动排空零丢账），本地 Mock 实测近 **20,000 RPS**、稳态额外延迟 **1–4 ms**。 |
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
| `GET /v1/models` | 对外统一模型目录 | ✅ | — | — | — |

### 上游渠道协议

| 协议标识 | 适用厂商 / 渠道 | 渠道独立代理 | 上游模型拉取 | 备注 |
| :--- | :--- | :---: | :---: | :--- |
| `openai` | OpenAI 及任意 OpenAI 兼容中转 | ✅ | ✅ | 支持 Chat / Embeddings，流式自动补全 `include_usage` |
| `openai_responses` | OpenAI Responses 原生上游 | ✅ | ✅ | 原生透传 `previous_response_id`、Reasoning 与内置工具 |
| `anthropic` | Anthropic Claude 官方及兼容中转 | ✅ | ✅ | 原生保留 `anthropic-beta`、`cache_control`、`thinking` |
| `gemini` | Google Gemini (AI Studio) | ✅ | ✅ | 对话经官方 GenAI SDK 适配；Embeddings 自动转译 `:batchEmbedContents` |
| `deepseek` | DeepSeek 官方 API | ✅ | ✅ | 完整解析缓存命中与推理字段 |
| `glm` | 智谱 BigModel (GLM) | ✅ | ✅ | 对话与 Embeddings 均支持，兼容官方 v4 流式用量 |

---

## ⚡ 性能基准

参考 [`BerriAI/ai-gateway-bench`](https://github.com/BerriAI/ai-gateway-bench) 评测方法，在确定性本地 Mock 上游下剥离真实模型推理耗时，以 **`额外延迟 = 经网关延迟 − 直连 Mock 延迟`** 衡量网关自身转发与完整治理开销。

> [!NOTE]
> **环境与口径说明**：
> - **`llm-gateway` 实测环境**：Apple M5 Pro（15 核 / 48 GB）+ 本地 Docker PostgreSQL 16，全功能开启（虚拟 Key 鉴权 + 账户缓存 + 异步批量扣费与全量 `request_logs` 落库 + Prometheus 指标）。
> - **竞品参考数据**：引自 `BerriAI/ai-gateway-bench` 公开结果（4 vCPU / 16 GiB 云主机，`RPS / ($/hr)` 按 AWS `t3.xlarge` `$0.1664/hr` ≈ `$0.0416 / vCPU·hr` 折算）。由于本机 Apple Silicon 单核 IPC 高于云主机 x86 vCPU，跨硬件绝对值仅供参考量级。

### 横向对比总览

| 网关（运行时） | 额外 p99 延迟（Added） | 持续吞吐（RPS） | CPU 占用（核） | 峰值内存 RSS | 效率 `RPS / ($/hr)` |
| :--- | :--- | ---: | ---: | ---: | ---: |
| LiteLLM Rust (Beta) *(Rust)* | ~0.66 – 0.7 ms（全功能 ~1.8 ms） | ~2,814 | ~0.15 – 0.24 | ~21.8 – 35 MiB | ~283,833 |
| Portkey OSS *(Node/TS)* | ~2.3 ms | — | — | ~90.4 MB | — |
| Bifrost *(Go)* | ~4.5 ms | ~2,744 | ~1.04 | ~199.1 MB | ~63,246 |
| LiteLLM Python (v1) *(Python)* | ~257.7 ms | — | ~2.9 | ~329.5 MB+ | — |
| **`llm-gateway` *(Java 25)*** | **1.76 ms**（500 RPS 稳态）<br>**2.21 ms**（SSE 18k RPS）<br>**4.27 ms**（非流式 19.9k RPS） | **19,917.6**（非流式）<br>**18,106.4**（SSE 流式） | **0.187**（500 RPS）<br>**0.295**（1,000 RPS）<br>**3.48**（19.9k RPS） | **44.2 MB**（空闲）<br>**352 – 425 MB**（常规）<br>**869 MB**（20k RPS） | **137,796**（非流式）<br>**120,223**（SSE 流式） |

> 完整 4 个维度累计压测 **407,031** 次请求，**0 错误**、异步队列 **0 溢出**；结束后核对 PostgreSQL，407,031 条 Trace 与累计扣费 `$68.3812080000` **100% 精确落库**。

<details>
<summary><strong>展开查看分维度完整实测数据（Open-Loop 扫频 / 持续极限 / 4 MB 1M-Token 大上下文 / Key 预算校验）</strong></summary>

#### 1. Open-Loop 固定速率扫频（付费非流式，每档 6 秒）

| 目标速率 | 实际 RPS | 网关 p50 | 额外 p50 | 额外 p95 | 额外 p99 | 平均 CPU 核数 | 峰值 RSS | 错误数 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 10 RPS | 10.2 | 1.77 ms | +1.30 ms | +3.01 ms | +7.10 ms | 0.191 | 612.8 MB | 0 |
| 50 RPS | 50.1 | 1.09 ms | +0.67 ms | +1.63 ms | +7.33 ms | 0.429 | 413.8 MB | 0 |
| 100 RPS | 100.1 | 0.87 ms | +0.54 ms | +1.67 ms | +7.83 ms | 0.265 | 351.6 MB | 0 |
| 500 RPS | 500.1 | 0.30 ms | +0.12 ms | +0.39 ms | +1.76 ms | 0.187 | 417.5 MB | 0 |
| 1,000 RPS | 1,000.1 | 0.28 ms | +0.16 ms | +0.40 ms | +4.47 ms | 0.295 | 425.2 MB | 0 |

#### 2. 持续极限吞吐（10 秒稳态，`c=64`）

| 模式 | 持续 RPS | 额外 p50 | 额外 p95 | 额外 p99 | 平均 CPU 核数 | 峰值 RSS | 效率 `RPS / ($/hr)` | 错误数 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 付费非流式 (`c=64`) | 19,917.6 | +1.21 ms | +2.51 ms | +4.27 ms | 3.475 | 869.0 MB | 137,796 | 0 |
| 付费 SSE 流式 (`c=64`) | 18,106.4 | +1.09 ms | +2.08 ms | +2.21 ms | 3.620 | 838.5 MB | 120,223 | 0 |

#### 3. 大上下文载荷 + SSE 流式（1 KB → 4 MB / ~1M tokens）

| 请求体大小（估算 Token） | 吞吐 RPS | 网关 TTFT p50 | 额外 TTFT p50 | 额外 TTFT p99 | 额外总延迟 p50 | 额外总延迟 p99 | 峰值 RSS | 错误数 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 KB (~250 tok) | 12,827.2 | 0.46 ms | +0.16 ms | +2.64 ms | +0.20 ms | +2.61 ms | 842.2 MB | 0 |
| 100 KB (~25K tok) | 4,091.7 | 1.02 ms | +0.63 ms | +15.45 ms | +0.65 ms | +15.58 ms | 849.3 MB | 0 |
| 1 MB (~250K tok) | 827.8 | 4.24 ms | +3.21 ms | +11.31 ms | +3.24 ms | +11.35 ms | 896.2 MB | 0 |
| 4 MB (~1M tok) | 214.1 | 17.24 ms | +13.46 ms | +13.78 ms | +13.52 ms | +13.85 ms | 1,205.3 MB | 0 |

#### 4. 开启 API Key 周期预算强制校验（~40 万行 `request_logs` 下实时聚合）

| 目标速率 | 实际 RPS | 网关 p50 | 额外 p50 | 额外 p95 | 额外 p99 | 稳态 RSS | 错误数 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 50 RPS（开启月预算） | 50.1 | 2.40 ms | +2.09 ms | +3.50 ms | +14.54 ms | — | 0 |
| 100 RPS（开启月预算） | 100.1 | 2.44 ms | +2.05 ms | +10.41 ms | +28.49 ms | 211.8 MB | 0 |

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

启动后访问（端口由 `.env` 的 `GATEWAY_PORT` 控制，默认 `8080`；默认只监听本机，对外提供服务请放在 HTTPS 反向代理之后，或设置 `GATEWAY_BIND=0.0.0.0`）：
- **管理后台**：`http://localhost:8080/`（使用 `GATEWAY_ADMIN_TOKEN` 登录）
- **网关 API**：`http://localhost:8080/v1/chat/completions`、`/v1/responses`、`/v1/messages`、`/v1/embeddings`、`/v1/models`
- **健康检查**：`GET http://localhost:8080/healthz`（Actuator `/actuator/*` 与 Prometheus 指标默认仅在容器内网暴露）

### 方式二：本地开发运行

需要 **Java 25**、**Node.js 20+** 与 **Docker**（用于启动 PostgreSQL）：

```bash
# 1. 启动 PostgreSQL（如需本地测试多实例模式，追加 redis）
docker compose up -d postgres

# 2. 启动后端（默认监听 8080）
cd backend
export GATEWAY_SECRET=$(openssl rand -base64 32)
export GATEWAY_ADMIN_TOKEN=change-me-to-a-strong-token
# export REDIS_URL=redis://localhost:6379   # 可选：开启 Redis 多实例模式
mvn spring-boot:run

# 3. 另开终端启动前端管理台（默认代理 /admin 到 http://localhost:8080）
cd frontend
npm install
npm run dev
```

### 调用示例

在后台依次配置 **模型目录**（支持一键同步 OpenRouter 标价）→ **上游渠道** → **用户与 API Key** 后即可接入：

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
```

> 每个响应自动携带 `x-trace-id` 响应头（触发跨模型降级时附加 `x-fallback-model`，命中自定义 Session Header 时附加 `x-session-id`），可直接在后台「请求 Trace」或「会话回溯」页检索完整调用链路。

---

## 🏗️ 系统架构

```mermaid
flowchart LR
    Client["Client (Claude Code / Cursor / Codex / SDK)"] --> Filter["Relay Filter Chain (Auth · Parse · Model · RateLimit · Billing)"]
    Filter --> Router["Affinity Router (Rendezvous Hash + TTFT Soft-Degrade + Breaker)"]
    Router -->|"Same Protocol"| Pass["Zero-Loss Passthrough (OkHttp Pool 256)"]
    Router -->|"Cross Protocol"| IR["Unified IR + Official Vendor SDKs"]
    Pass --> Up["Upstream Providers (OpenAI · Anthropic · Gemini · DeepSeek · GLM)"]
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
| `relay` | 转发入口与责任链：鉴权 → 解析 → 模型解析 → 限流 → 额度检查 → 转发 → 异步结算 | 新增步骤实现 `RelayFilter` |
| `protocol` | 多协议适配器与统一 IR（`protocol/ir`、`protocol/embedding`） | 新协议实现 `ProtocolAdapter` / `EmbeddingAdapter` |
| `upstream` | OkHttp 4.12 高并发直连/代理客户端、流空闲超时守卫及 `upstream/sdk` 厂商官方 SDK 执行器 | 新厂商 SDK 实现 `VendorSdkExecutor` |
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

按 **观测 / 路由 / 访问** 三大分组组织，支持浅色 / 深色 / 跟随系统主题切换与 `⌘K` / `Ctrl+K` 全局命令面板：

| 分组 | 页面 | 核心用途 |
| :--- | :--- | :--- |
| **观测** | **监控统计** · **请求 Trace** · **会话回溯** · **模型调试** · **告警通知** · **审计与备份** | 趋势看板与 2×2 Top 排行下钻；Trace 前缀缓存诊断、快照与两级留存清理；ReAct Agent 会话聚合、时间轴回溯与自定义 Header 配置；Playground 实时 SSE 原始帧调试；多通道 Webhook 告警配置；全量操作审计（含 `master` / `cli:<name>` 归属）与脱敏配置 Dry-Run 导入导出 |
| **路由** | **渠道** · **模型** · **降级路径** · **容灾矩阵** · **熔断策略** | 渠道代理/连通性测试/拉取模型；OpenRouter 标价一键同步与阶梯/分时定价试算；可视化编排跨渠道/跨模型自定义降级路径、触发条件与兼容清洗开关；模型 × 渠道容灾覆盖与单点风险矩阵；热改熔断阈值、TTFT 软降级参数与自定义规则 |
| **访问** | **API Key** · **Agent 令牌** · **用户** · **接入指南** | Key 限流（RPM/TPM）、周期预算与超限降级模型、模型白名单与有效期；签发/吊销按 Scope 隔离的 Agent 管理令牌并一键复制 CLI 登录命令；用户管理与余额充值；自动生成 curl / Python / Node.js / Claude Code / Codex CLI / Cursor 接入代码 |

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

### 关键行为约束

- **异步批量结算**：请求结束后先扣减本地账户缓存，再经有界队列（默认 256 条 / 100ms）单事务按 `userId` 升序聚合扣费并批量写入 `request_logs`；队列满载自动回退同步落库，优雅停机排空全部在途记录。
- **请求体与超时**：后端请求体上限 30 MB（Nginx 预留 32 MB）；默认连接超时 10s、流式首包 60s、非流式 600s、流式帧间空闲超时 120s（超时立即 cancel 底层 OkHttp Call）。
- **安全加密**：上游渠道 Key、代理密码与 Webhook 签名密钥均经 AES-GCM 加密落库，管理接口与配置导出永不回显明文。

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

以下为下一阶段聚焦网关核心能力的演进方向：

- [ ] **渠道分组 / 标签路由（Group 隔离）**：支持按用户或 API Key 绑定渠道分组（如生产直连组 vs 测试/低价中转组）
- [ ] **上游渠道保护与多 Key 轮询池**：渠道级并发/RPM 上限保护，支持单渠道挂载多个上游 Key 自动轮询与独立冷却
- [ ] **云原生托管上游协议**：接入 Azure OpenAI、AWS Bedrock 与 Google Vertex AI
- [ ] **网关侧精确响应缓存**：高频确定性请求与 Embeddings 结果经 Redis 秒回零费用
- [ ] **更多协议细节与非对话端点**：Anthropic `POST /v1/messages/count_tokens`、`/v1/rerank` 及多模态扩展
