# LLM Gateway

一个自建的大模型 API 网关：把多个上游账号（渠道）汇总成一个统一入口，按用户发放 API Key、按 token 计费，并记录每个请求的完整链路。

## 功能

- **统一入口**：兼容 OpenAI `/v1/chat/completions` 和 Anthropic `/v1/messages`，支持流式和非流式，消息里可以带 base64 图片。
- **统一模型名**：后台维护一份对外模型目录，调用方只用目录里的统一名（或它的别名）。各渠道对同一个模型叫法不同没关系，在渠道里给每个对外模型填上该渠道的上游名即可；同一个统一名下的所有渠道一起做负载均衡和失败切换。参照 LiteLLM 的 model_name / model_group_alias。
- **渠道管理**：每个渠道是一个上游账号，配置它提供哪些对外模型（以及在上游叫什么，可以从上游拉取模型列表来选）、优先级、权重、启用状态。上游 Key 加密存储，后台不回显。
- **缓存友好的路由**：同一个会话总是落到同一个渠道，上游的 prompt cache 才能命中；不同会话按权重分散到各渠道。
- **自动切换与熔断**：上游连不上、超时、返回 401/403/429/5xx，或命中熔断规则时，自动换下一个渠道；其他 4xx 属于请求本身的问题，直接返回给调用方。出问题的渠道会被熔断一段时间，期间不再往它发请求，到期后放一个请求试探，成功就恢复。熔断参数和规则都在后台「熔断策略」页配置，保存后立即生效，见下文「熔断规则」。
- **限流**：在后台给每个 API Key 设置每分钟最多请求多少次（不设就是不限），超过返回 429 并带 `Retry-After`，修改后立即生效。
- **计费**：每个模型分别设置输入、输出、缓存读、缓存写四种价格，再乘以用户倍率。余额不足或模型没配价格时，请求不会发往上游。
- **Trace 监控**：每个请求记录用户、模型、实际渠道、每次尝试的结果、首字耗时、总耗时、各类 token 和费用。后台可以按渠道和模型看错误率、耗时和缓存命中率。
- **管理后台**：Vue 页面，交互参照 Langfuse、OpenRouter、Helicone 这类主流控制台：
  - 视觉稿由「画师」出（浅色 / 深色各一套），统一的状态徽章、空状态、加载骨架、右上角操作提示和删除二次确认。
  - 监控看板：请求数、错误率、缓存命中率、费用四个指标卡（请求数和上一个同长时段对比），请求量（按模型）、费用、耗时 p50/p95、缓存命中率的趋势图，Top Key / 模型 / 用户排行；点图表、排行或明细行直接跳到筛选好的 Trace。侧栏常驻熔断渠道数和近 24 小时成功率。
  - 请求 Trace：按时间段、模型、用户、Key、渠道、状态筛选（条件写在链接里，可以分享）；点一行从右侧滑出详情，有渠道尝试时间轴、一键复制、字段一键加为筛选，↑↓ 或 j/k 切换上下条；可开「实时」自动刷新。
  - API Key：所有 Key 一页看完，带所属用户、最近使用时间、近 24 小时用量和每分钟上限；停用的 Key 可以重新启用。
  - 用户：余额不足醒目标出；充值弹窗预览充值后余额，有快捷金额，填负数可冲正。
  - 渠道：熔断状态、手动恢复、一键测试连通性。
  - ⌘K / Ctrl+K 命令面板：跳转页面、快速新建、粘贴 Trace ID 直接打开。

## 目录

```
backend/    后端：Java 25 + Spring Boot 4（虚拟线程）+ Spring Data JPA + PostgreSQL + Flyway
frontend/   管理后台：Vue 3 + Vite + TypeScript + Element Plus，液态玻璃风格，浅色 / 深色跟随系统
```

后端分层（`backend/src/main/java/com/lynn/gateway`）：

| 包 | 作用 | 扩展方式 |
|---|---|---|
| `relay` | 转发入口和处理链：鉴权 → 解析请求 → 余额检查 → 转发，结束后统一结算 | 新增环节（限流、内容审核等）加一个 `RelayFilter` |
| `protocol` | 各协议的差异：鉴权头、用量解析、会话识别、错误格式 | 新协议加一个 `ProtocolAdapter` 实现 |
| `routing` | 决定渠道的尝试顺序 | 换路由策略实现 `ChannelSelector` |
| `breaker` | 渠道熔断：每个渠道一个熔断器，加可插拔的熔断规则 | 新规则实现 `BreakerRule` |
| `billing` | 余额检查、计费、结算 | 换计价方式实现 `PricingPolicy` |
| `catalog` | 转发链路要读的 API Key、渠道、价格，带本地缓存 | |
| `admin` | 管理接口：controller → service → repository | |
| `entity` / `repository` | JPA 实体和 Spring Data 仓库 | |

## 快速开始

### 1. 启动数据库

```bash
docker compose -f backend/compose.yaml up -d
```

### 2. 启动后端

```bash
cd backend
export GATEWAY_SECRET=$(openssl rand -base64 32)   # 加密渠道 Key 用，务必保存好，丢了已存的渠道 Key 就解不开了
export GATEWAY_ADMIN_TOKEN=换成一个至少16位的管理员口令
mvn spring-boot:run
```

后端默认监听 `8080`。数据库连接可以用 `DB_URL`、`DB_USER`、`DB_PASSWORD` 覆盖，默认连 compose 起的那个库。

### 3. 启动管理后台

```bash
cd frontend
npm install
npm run dev
```

打开终端里显示的地址，用 `GATEWAY_ADMIN_TOKEN` 登录。开发模式下 `/admin` 请求会转发到 `http://localhost:8080`，可用 `GATEWAY_URL` 改。

### 4. 配置并调用

在后台依次操作：

1. **模型**：添加对外模型（统一名），设价格（美元 / 百万 token），需要的话加别名。
2. **渠道**：填写上游地址（不带 `/v1`，比如 `https://api.openai.com`）和上游 Key，选它提供哪些对外模型；上游叫法不同时填上游模型名（可以点「从上游拉取模型列表」选）。
3. **用户与密钥**：新建用户、充值、生成 API Key。Key 只显示一次。

然后像调官方接口一样调用网关：

```bash
# OpenAI 格式
curl http://localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer sk-你的key" -H "Content-Type: application/json" \
  -d '{"model":"gpt-4o","messages":[{"role":"user","content":"你好"}],"stream":true}'

# Anthropic 格式
curl http://localhost:8080/v1/messages \
  -H "x-api-key: sk-你的key" -H "anthropic-version: 2023-06-01" -H "Content-Type: application/json" \
  -d '{"model":"claude-sonnet","max_tokens":1024,"messages":[{"role":"user","content":"你好"}]}'
```

每个响应都带 `x-trace-id` 头，可以拿它在后台查这次请求。

## 说明

- **不做格式转换**：OpenAI 格式的请求只会发给 OpenAI 协议的渠道，Anthropic 格式同理。这样请求原样到达上游，缓存标记之类的字段不会丢。
- **模型名解析**：请求里的 `model` 先按目录解析成统一名（是别名就换成统一名），目录和别名里都没有的直接返回 404 `model_not_found`。计费、限流、Trace、统计都按统一名；用了别名时 Trace 里会记下调用方实际发的名字。
- **计费公式**：费用 =（输入 × 输入价 + 输出 × 输出价 + 缓存读 × 缓存读价 + 缓存写 × 缓存写价）÷ 1,000,000 × 用户倍率。用量以上游返回的为准。
- **先用后扣**：请求结束后才扣费，并发请求可能把余额扣到略低于 0，之后的请求会被拒绝。
- **请求体上限** 30MB。
- **限流计数**：每分钟一个固定周期，计数存在本实例内存里，多实例部署时每个实例各算各的。
- **缓存**：API Key、渠道、模型价格缓存在本机内存里（Caffeine），后台修改后立即生效。用户余额不缓存。多实例部署时，其他实例最多 30 秒后才看到修改。
- **上游超时**（`gateway.upstream.*` 可配）：连接 10 秒；流式请求等响应头 60 秒，非流式 600 秒（上游要生成完才返回）；读响应体时等下一段数据最多 120 秒。等响应头超时会切到下一个渠道；读响应体中途超时则断开这次响应。两种超时都计入渠道熔断。

## 怎么看 Trace

后台「请求 Trace」页，每个请求一行，点行首的箭头展开详情。

**找某一个请求**：每个转发响应都带 `x-trace-id` 头，把它贴进页面上的 Trace ID 搜索框（或者直接打开 `/logs?traceId=<ID>`），会只显示这一条并自动展开，链接可以直接发给别人。也可以按用户 ID、渠道 ID、模型筛选。

**列表各列**

| 列 | 含义 |
|---|---|
| 时间、用户、模型 | 谁在什么时候请求了哪个模型（对外的模型名） |
| 渠道 | 最终返回结果的渠道；`-` 表示没有发往上游（余额不足、被限流、没有可用渠道等） |
| 状态 | 返回给调用方的状态码；带「换渠道」标签表示中途试过别的渠道 |
| 首字 / 总耗时 | 首字只对流式请求有意义：从收到请求到收到上游第一段数据的时间 |
| 输入 / 缓存读 / 缓存写 / 输出 | 四类 token 数；「缓存读」越大说明上游缓存命中越多 |
| 费用 | 本次扣费，已乘用户倍率 |

**展开后**：Trace ID、实际发给上游的模型名、上游返回的错误（前 2KB），以及「渠道尝试」——按顺序列出试过的每个渠道：

| 状态码 | 含义 |
|---|---|
| `200` 等 | 这个渠道的响应 |
| `连接失败` | 连不上上游，或等响应头超时 |
| `熔断跳过` | 渠道熔断中，没有发请求，后面附熔断原因 |
| `401` / `429` / `5xx` 等 | 上游报错，接着试下一个渠道 |

**常见排查**

- 用户反馈某次请求出错：按 Trace ID 或用户 ID 找到它，看「渠道尝试」是哪个渠道、什么错误。
- 看缓存有没有生效：同一会话后续请求的「缓存读」是否明显变大；按渠道和模型的命中率看「监控统计」页。
- 某个渠道一直没被用到：展开请求看是不是「熔断跳过」以及原因，或者去「渠道」页看熔断状态。

## 熔断规则

每个渠道有一个熔断器（基于 Resilience4j），熔断有两条路径：

- **错误率**（内置）：默认最近 20 次调用里，渠道故障占比达到 50% 就熔断 60 秒。
- **熔断规则**（可扩展）：每次调用上游后，把这次的结果和这个渠道最近的调用记录交给所有规则判断，任一规则命中就立即熔断，熔断时长由规则决定；多条同时命中时取最长的。

内置规则（后台可以逐条开关、改时长）：

| 规则 | 触发条件 | 默认熔断时长 |
|---|---|---|
| `upstream-auth` | 上游返回 401/403（渠道 Key 失效或没权限） | 10 分钟 |
| `quota-exhausted` | 上游提示额度用完（OpenAI `insufficient_quota`、Anthropic `credit balance is too low` 等） | 1 小时 |
| `retry-after` | 上游 429/503 带了 `Retry-After` | 按上游要求，最多 10 分钟 |

**后台自定义规则**：在「熔断策略」页添加「上游返回这些状态码，或错误内容包含某个关键词（不区分大小写）→ 熔断多久」，两者都填时要同时满足。比如上游返回 529、或错误里出现 `overloaded` 时熔断 5 分钟。命中后这次请求会换下一个渠道，即使是原本会原样返回给调用方的 400。

需要看调用历史这类复杂逻辑时，写一个 Spring 组件，其他代码都不用改：

```java
@Component
public class ConsecutiveTimeoutRule implements BreakerRule {
    public String name() { return "consecutive-timeouts"; }

    public Optional<Trip> evaluate(CallOutcome outcome, CallHistory history) {
        List<CallOutcome> recent = history.recent();   // 这个渠道最近的调用，从旧到新
        if (recent.size() < 3) return Optional.empty();
        boolean allTimeouts = recent.subList(recent.size() - 3, recent.size()).stream()
                .allMatch(c -> c.failure() == CallOutcome.Failure.TIMEOUT);
        return allTimeouts ? Optional.of(new Trip(Duration.ofMinutes(5), "连续 3 次超时")) : Optional.empty();
    }
}
```

配置保存在数据库（`breaker_settings`、`breaker_rules`）；后台还没保存过时，用 `gateway.breaker.*`（见 `BreakerProperties`）里的值当默认，页面上可以一键恢复默认。改了错误率相关参数后，错误率统计重新开始，正在熔断的渠道熔断到原定时间。多实例部署时其他实例最多 30 秒后读到新配置。熔断状态在后台「渠道」页可以看到，熔断中的渠道可以手动「恢复」；Trace 里会记录被熔断跳过的渠道。熔断状态存在实例内存里，多实例部署时各实例分别判断。

## 管理接口

后台页面用的就是这些接口，都需要 `Authorization: Bearer <GATEWAY_ADMIN_TOKEN>`。

| 接口 | 说明 |
|---|---|
| `GET/POST /admin/channels`，`PUT/DELETE /admin/channels/{id}` | 渠道 |
| `GET /admin/channels/health`，`POST /admin/channels/{id}/reset-breaker` | 渠道熔断状态、手动恢复 |
| `GET/PUT/DELETE /admin/breaker/settings` | 全局熔断配置（DELETE 恢复默认） |
| `GET/POST /admin/breaker/rules`，`PUT/DELETE /admin/breaker/rules/{id}` | 自定义熔断规则 |
| `POST /admin/channels/upstream-models` | 拉取上游可用的模型名（新建时传协议、地址、Key；编辑时传 `channelId` 可沿用已存的 Key） |
| `GET/PUT/DELETE /admin/models` | 模型目录：统一名、价格（可不填）、别名，以及由哪些渠道提供；还有渠道在提供的模型不能删 |
| `GET/POST /admin/users`，`PUT /admin/users/{id}` | 用户 |
| `POST /admin/users/{id}/topup` | 充值，负数为冲正 |
| `GET/POST /admin/users/{id}/keys`，`PUT/DELETE /admin/keys/{id}` | API Key：新建、改备注和每分钟上限（`rpmLimit`，为空表示不限）、停用 |
| `GET /admin/logs` | 请求 Trace（分页返回 `items` / `total`），可按 `traceId`、`userId`、`apiKeyId`、`channelId`、`model`、`status`（`ok` / `error` / 状态码）、`from` / `to`、`page` / `size` 筛选翻页 |
| `GET /admin/stats/series` | 趋势：`hours`、`bucket`（hour / day）、`zone`（时区）、`groupBy`（none / model / channel / apiKey / user） |
| `GET /admin/stats/breakdown` | 排行：`hours`、`groupBy`、`limit`，按费用排序 |
| `GET /admin/keys` | 全部 API Key，带最近使用时间和近 24 小时用量，可按 `userId`、`q` 筛选 |
| `GET /admin/lookups` | 用户、渠道、Key、模型的名称表 |
| `POST /admin/channels/{id}/test` | 用渠道配置发一个最小请求测试连通性，不计费、不记 Trace、不影响熔断 |
| `GET /admin/stats?hours=24` | 按渠道和模型汇总的监控数据 |

## 开发

```bash
# 后端测试（需要 Docker，会自动起临时 PostgreSQL）
cd backend && mvn test

# 前端类型检查 + 构建
cd frontend && npm run build
```

## 还没做

- 管理员多账号和操作日志
- 前端生产部署方式（后端托管静态文件或单独用 nginx）
