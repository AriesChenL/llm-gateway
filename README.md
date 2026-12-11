# LLM Gateway

一个自建的大模型 API 网关：把多个上游账号（渠道）汇总成一个统一入口，按用户发放 API Key、按 token 计费，并记录每个请求的完整链路。

## 功能

- **统一入口**：兼容 OpenAI `/v1/chat/completions` 和 Anthropic `/v1/messages`，支持流式和非流式，消息里可以带 base64 图片。
- **渠道管理**：每个渠道是一个上游账号，可配置支持的模型、模型名映射、优先级、权重、启用状态。上游 Key 加密存储，后台不回显。
- **缓存友好的路由**：同一个会话总是落到同一个渠道，上游的 prompt cache 才能命中；不同会话按权重分散到各渠道。
- **自动切换**：上游返回 429 或 5xx、或连不上时，自动换下一个渠道；4xx 属于请求本身的问题，直接返回给调用方。
- **计费**：每个模型分别设置输入、输出、缓存读、缓存写四种价格，再乘以用户倍率。余额不足或模型没配价格时，请求不会发往上游。
- **Trace 监控**：每个请求记录用户、模型、实际渠道、每次尝试的结果、首字耗时、总耗时、各类 token 和费用。后台可以按渠道和模型看错误率、耗时和缓存命中率。
- **管理后台**：Vue 页面，管理渠道、价格、用户、充值和 API Key，并查看监控和 Trace。

## 目录

```
backend/    后端：Java 25 + Spring Boot 4（虚拟线程）+ Spring Data JPA + PostgreSQL + Flyway
frontend/   管理后台：Vue 3 + Vite + TypeScript + Element Plus
```

后端分层（`backend/src/main/java/com/lynn/gateway`）：

| 包 | 作用 | 扩展方式 |
|---|---|---|
| `relay` | 转发入口和处理链：鉴权 → 解析请求 → 余额检查 → 转发，结束后统一结算 | 新增环节（限流、内容审核等）加一个 `RelayFilter` |
| `protocol` | 各协议的差异：鉴权头、用量解析、会话识别、错误格式 | 新协议加一个 `ProtocolAdapter` 实现 |
| `routing` | 决定渠道的尝试顺序 | 换路由策略实现 `ChannelSelector` |
| `billing` | 余额检查、计费、结算 | 换计价方式实现 `PricingPolicy` |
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

1. **模型价格**：给要开放的模型设价格（美元 / 百万 token）。
2. **渠道**：填写上游地址（不带 `/v1`，比如 `https://api.openai.com`）、上游 Key 和支持的模型。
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
- **计费公式**：费用 =（输入 × 输入价 + 输出 × 输出价 + 缓存读 × 缓存读价 + 缓存写 × 缓存写价）÷ 1,000,000 × 用户倍率。用量以上游返回的为准。
- **先用后扣**：请求结束后才扣费，并发请求可能把余额扣到略低于 0，之后的请求会被拒绝。
- **请求体上限** 30MB。

## 管理接口

后台页面用的就是这些接口，都需要 `Authorization: Bearer <GATEWAY_ADMIN_TOKEN>`。

| 接口 | 说明 |
|---|---|
| `GET/POST /admin/channels`，`PUT/DELETE /admin/channels/{id}` | 渠道 |
| `GET/PUT/DELETE /admin/models` | 模型价格 |
| `GET/POST /admin/users`，`PUT /admin/users/{id}` | 用户 |
| `POST /admin/users/{id}/topup` | 充值，负数为冲正 |
| `GET/POST /admin/users/{id}/keys`，`DELETE /admin/keys/{id}` | API Key（删除即停用） |
| `GET /admin/logs` | 请求 Trace，可按 `userId`、`channelId`、`model`、`before` 筛选 |
| `GET /admin/stats?hours=24` | 按渠道和模型汇总的监控数据 |

## 开发

```bash
# 后端测试（需要 Docker，会自动起临时 PostgreSQL）
cd backend && mvn test

# 前端类型检查 + 构建
cd frontend && npm run build
```

## 还没做

- 渠道自动熔断（目前靠手动停用）
- 管理员多账号和操作日志
- 前端生产部署方式（后端托管静态文件或单独用 nginx）
- 请求超时控制：上游连上后迟迟不返回时，请求会一直等待
