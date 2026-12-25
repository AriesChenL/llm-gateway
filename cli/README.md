# llmgw — LLM Gateway CLI

面向运维工程师与外部 AI Agent 的零运行时依赖 CLI 工具（Node.js 20+）。

## 安装

```bash
cd cli
npm install
npm run build

# 全局安装 llmgw 命令
npm link

# 验证
llmgw --help
```

## 快速开始

1. 在网关后台打开「**Agent 令牌** (`/tokens`)」，按最小权限原则创建访问令牌（如 `read`、`keys`、`routing` 或 `admin`）。
2. 登录或通过环境变量注入凭证：

```bash
# 持久化登录（保存到 ~/.llmgw/config.json，权限 0600）
llmgw auth login --url http://localhost:8080 --token agw_adm_xxxxxxxx

# 或无状态环境变量（推荐给外部 Agent / CI）
export LLMGW_URL=http://localhost:8080
export LLMGW_TOKEN=agw_adm_xxxxxxxx

llmgw auth whoami
```

## 输出格式

- 在交互式终端（TTY）下默认输出对齐表格与键值摘要。
- 在管道或 Agent Shell（非 TTY）下默认自动输出原始 JSON，便于 `jq` 或大模型直接解析。
- 可随时用 `--json` 强制 JSON 输出，或用 `--pretty` 强制表格输出。

## 命令分组

| 命令 | 说明 | 所需权限 |
| --- | --- | --- |
| `llmgw auth login/whoami/logout` | 凭证管理与身份自检 | 任意有效令牌 |
| `llmgw users list/create/rename/topup` | 用户管理与余额充值 | `read` / `keys` |
| `llmgw keys list/create/update/disable` | 业务 API Key 签发与治理 | `read` / `keys` |
| `llmgw tokens list/create/update/revoke` | Agent 管理令牌生命周期 | `admin` |
| `llmgw models list/set/set-fallback/clear-fallback/delete` | 模型目录、价格与自定义降级路径 | `read` / `routing` |
| `llmgw channels list/create/health/test/reset-breaker` | 新增渠道、诊断与熔断重置 | `read` / `routing` |
| `llmgw matrix` | 模型 × 渠道容灾矩阵 | `read` |
| `llmgw logs list/show` | 请求 Trace 检索与详情 | `read` |
| `llmgw sessions list/replay/settings/set-settings` | ReAct 会话归类、回溯与 Header 配置 | `read` / `routing` |
| `llmgw stats summary/breakdown` | 用量统计与多维排行 | `read` |
| `llmgw config export/import` | 脱敏配置快照导出/导入 | `read` / `admin` |
| `llmgw audit list` | 管理操作审计日志（含 `cli:<name>` 操作者） | `read` |

各厂商的 `--protocol` 取值与地址见 [SKILL.md](./SKILL.md#新增模型与上游渠道需要-routing)。

## 供 AI Agent 使用

可将 [SKILL.md](./SKILL.md) 直接复制到外部 Agent 的 Skills 目录，Agent 即可按文档自动调用 `llmgw`。
