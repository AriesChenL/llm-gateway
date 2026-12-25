import { readFileSync, writeFileSync } from 'node:fs'
import {
  AuthError,
  UsageError,
  boolFlag,
  intFlag,
  numFlag,
  strFlag,
  type ParsedArgs,
} from './args.js'
import { GatewayClient } from './client.js'
import {
  clearStoredConfig,
  configPath,
  normalizeBaseUrl,
  resolveAuth,
  saveStoredConfig,
} from './config.js'
import {
  formatKeyValues,
  formatTable,
  formatTime,
  formatUsd,
  printOutput,
  truncate,
  type CliIo,
} from './format.js'

const ROOT_HELP = `llmgw — LLM Gateway Agent & Ops CLI

用法:
  llmgw <command> [subcommand] [options]

核心命令:
  auth       管理网关地址与访问令牌 (login | whoami | logout)
  users      用户与余额管理 (list | create | rename | topup)
  keys       业务 API Key 签发与治理 (list | create | update | disable)
  tokens     Agent 管理令牌签发与吊销 (list | create | update | revoke)
  models     模型目录、价格与自定义降级路径 (list | set | set-fallback | clear-fallback | delete)
  channels   上游渠道与熔断诊断 (list | create | health | test | reset-breaker)
  matrix     模型 × 渠道容灾矩阵
  logs       请求 Trace 检索与详情 (list | show)
  sessions   ReAct Agent 会话归类与回溯 (list | replay | settings | set-settings)
  stats      用量汇总与多维排行 (summary | breakdown)
  config     脱敏配置快照导出/导入 (export | import)
  audit      管理操作审计日志 (list)

全局选项:
  --url <url>        临时覆盖网关地址（也可用环境变量 LLMGW_URL）
  --token <token>    临时覆盖管理令牌（也可用环境变量 LLMGW_TOKEN）
  --timeout <ms>     HTTP 请求超时毫秒数，默认 30000
  --json             强制输出原始 JSON（非 TTY 管道下默认自动开启）
  --pretty           即使在非 TTY 下也输出易读表格
  -h, --help         查看帮助
  -v, --version      查看版本号

退出码:
  0 成功 | 1 请求或运行失败 | 2 参数错误 | 3 未认证(401)或权限不足(403)
`

const GROUP_HELP: Record<string, string> = {
  auth: `llmgw auth — 认证与登录状态

子命令:
  llmgw auth login --url <url> --token <token>   校验令牌并保存到 ~/.llmgw/config.json
  llmgw auth whoami                              查看当前生效令牌的身份、权限范围与过期时间
  llmgw auth logout                              清除本地保存的令牌配置
`,
  users: `llmgw users — 用户与余额

子命令:
  llmgw users list                                        列出全部用户与余额
  llmgw users create --name <name>                        创建用户
  llmgw users rename <userId> --name <name>               重命名用户
  llmgw users topup <userId> --amount <usd>               给用户充值（美元）
`,
  keys: `llmgw keys — 业务 API Key 签发与治理

子命令:
  llmgw keys list [--user <userId>] [--q <keyword>]       查看 API Key 列表
  llmgw keys create --user <userId> [--name <label>] [--rpm <n>] [--tpm <n>]
                    [--budget <usd>] [--period daily|weekly|monthly|total]
                    [--fallback-model <model>] [--models m1,m2] [--expires <ISO-8601>]
                                                          为指定用户签发新的业务 API Key（明文仅展示一次）
  llmgw keys update <keyId> [--name <label>] [--rpm <n>] [--tpm <n>]
                    [--budget <usd>] [--period <p>] [--fallback-model <model>]
                    [--models m1,m2] [--expires <ISO-8601>] [--enable|--disable]
                                                          更新 Key 配额/白名单/启停状态
  llmgw keys disable <keyId>                              停用指定 API Key（历史 Trace 保留）
`,
  tokens: `llmgw tokens — Agent 管理访问令牌（需 admin 权限）

子命令:
  llmgw tokens list                                       列出全部 Agent 管理令牌
  llmgw tokens create --name <name> --scopes <read,keys,routing,admin> [--expires <ISO-8601>]
                                                          签发新的 Agent 管理令牌（明文仅展示一次）
  llmgw tokens update <tokenId> --name <name> --scopes <s1,s2> [--enable|--disable] [--expires <ISO-8601>]
                                                          修改名称、权限范围、启停状态或过期时间
  llmgw tokens revoke <tokenId>                           永久吊销并删除管理令牌
`,
  models: `llmgw models — 模型目录与自定义降级路径

子命令:
  llmgw models list                                       列出目录内所有对外模型及降级策略摘要
  llmgw models set-fallback <model> --steps <spec> [--disable] [--no-sanitize]
                    [--error-mode default|custom] [--error-types t1,t2]
                    [--on-empty] [--on-refusal] [--refusal-keywords k1,k2]
                    [--file <policy.json>]
                                                          配置模型的自定义降级路径。
                                                          --steps 简写格式：逗号分隔步骤，支持 "model" 或 "channelId:model"
                                                          （末尾加 "!" 表示忽略熔断），例如：
                                                          --steps "1:claude-sonnet-4-6,gpt-5.2,2:deepseek-chat!"
                                                          也可直接用 --file <path> 传入完整 FallbackPolicy JSON。
  llmgw models clear-fallback <model>                     清空模型的自定义降级路径，恢复默认同模型故障转移
  llmgw models set <model> --input <usd> --output <usd> [--cache-read <usd>] [--cache-write <usd>] [--aliases a,b]
                                                          新增模型或修改价格（美元 / 百万 Token；缓存价缺省时按输入价）
  llmgw models delete <model>                             从模型目录删除指定对外模型
`,
  channels: `llmgw channels — 上游渠道与熔断管理

子命令:
  llmgw channels list                                     列出全部上游渠道及映射模型
  llmgw channels create --name <name> --protocol <openai|openai_responses|anthropic|gemini|deepseek|glm|kimi|qwen|openrouter|typesafe>
                    --base-url <url> --models m1,m2=upstream-name [--api-key-env <变量名>] [--priority <n>]
                                                          新增上游渠道。上游 Key 从环境变量读取（默认 UPSTREAM_API_KEY），
                                                          不接受命令行明文，避免留在 shell 历史里
  llmgw channels health                                   查看所有渠道熔断状态、降速状态与 P90 TTFT
  llmgw channels test <channelId> [--model <name>]        发最小请求探测渠道连通性（不计费、不写 Trace）
  llmgw channels reset-breaker <channelId>                手动重置渠道熔断器为 CLOSED
`,
  matrix: `llmgw matrix — 模型 × 渠道容灾矩阵

用法:
  llmgw matrix                                            输出全局容灾概览与各模型风险等级（healthy/single_point/degraded/unavailable）
`,
  logs: `llmgw logs — 请求 Trace 检索

子命令:
  llmgw logs list [--trace <uuid>] [--session <id>] [--model <name>] [--status ok|error|4xx|5xx|fallback]
                  [--user <id>] [--key <id>] [--channel <id>] [--client <app>] [--from <ISO>] [--to <ISO>]
                  [--page <n>] [--size <n>]
  llmgw logs show <traceId>                               查看单条请求的完整 Trace 详情（含 attempts 链路）
`,
  sessions: `llmgw sessions — ReAct Agent 会话归类与时间轴回溯

子命令:
  llmgw sessions list [--search <q>] [--model <name>] [--user <id>] [--key <id>]
                      [--tag-key <k>] [--tag-value <v>] [--from <ISO>] [--to <ISO>]
                      [--page <n>] [--size <n>]
  llmgw sessions replay <sessionId>                       按时间顺序回放该 Session 的每一轮调用、降级与耗时
  llmgw sessions settings                                 查看当前自定义 Session / Tag Header 提取配置
  llmgw sessions set-settings [--session-headers h1,h2] [--tag-prefix <prefix>]
                              [--extra-headers h1,h2] [--affinity on|off]
                                                          更新自定义 Header 提取与 Session 亲和路由配置
`,
  stats: `llmgw stats — 用量统计与多维排行

子命令:
  llmgw stats summary [--hours <n>]                       汇总请求数、费用、Token、缓存命中率与环比
  llmgw stats breakdown --by <model|channel|user|api_key|client_app> [--hours <n>] [--limit <n>]
                                                          按维度输出花费与请求排行
`,
  config: `llmgw config — 脱敏配置快照导出与导入

子命令:
  llmgw config export [--out <file>]                      导出脱敏配置快照 JSON（默认打印到 stdout）
  llmgw config import --file <file> [--mode merge|overwrite] [--dry-run]
                                                          导入配置快照（建议先带 --dry-run 预演）
`,
  audit: `llmgw audit — 管理操作审计日志

子命令:
  llmgw audit list [--resource <type>] [--action <name>] [--search <q>] [--from <ISO>] [--to <ISO>]
                   [--page <n>] [--size <n>]
`,
}

function splitCsv(raw: string | undefined): string[] {
  if (!raw) return []
  return raw
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean)
}

function buildQuery(params: Record<string, string | number | undefined>): string {
  const qs = new URLSearchParams()
  for (const [k, v] of Object.entries(params)) {
    if (v !== undefined && v !== '') qs.set(k, String(v))
  }
  const s = qs.toString()
  return s ? `?${s}` : ''
}

function requirePositional(positionals: string[], index: number, label: string): string {
  const v = positionals[index]?.trim()
  if (!v) throw new UsageError(`缺少必填参数：<${label}>`)
  return v
}

function requireId(positionals: string[], index: number, label: string): number {
  const raw = requirePositional(positionals, index, label)
  const n = Number(raw)
  if (!Number.isInteger(n) || n <= 0) {
    throw new UsageError(`参数 <${label}> 必须是正整数，收到：${raw}`)
  }
  return n
}

function requireFlag(flags: Record<string, string | boolean>, name: string): string {
  const v = strFlag(flags, name)
  if (!v) throw new UsageError(`缺少必填选项：--${name}`)
  return v
}

function createClient(flags: Record<string, string | boolean>, io: CliIo): GatewayClient {
  const cfg = resolveAuth(strFlag(flags, 'url'), strFlag(flags, 'token'), io.env)
  if (!cfg) {
    throw new AuthError(
      '没有可用于该地址的管理令牌。请先运行 `llmgw auth login --url <url> --token <token>`，或设置环境变量 LLMGW_URL 与 LLMGW_TOKEN。',
      401,
      'not_authenticated',
    )
  }
  const timeoutMs = intFlag(flags, 'timeout') ?? 30_000
  return new GatewayClient(cfg, timeoutMs, io.fetchImpl ?? fetch)
}

function parseFallbackStepSpec(spec: string): {
  model: string
  channelId: number | null
  ignoreBreaker: boolean
  triggers: null
} {
  let token = spec.trim()
  let ignoreBreaker = false
  if (token.endsWith('!')) {
    ignoreBreaker = true
    token = token.slice(0, -1).trim()
  }
  const colonIdx = token.indexOf(':')
  if (colonIdx > 0) {
    const chRaw = token.slice(0, colonIdx).trim()
    const model = token.slice(colonIdx + 1).trim()
    const channelId = Number(chRaw)
    if (!Number.isInteger(channelId) || channelId <= 0 || !model) {
      throw new UsageError(`无效的降级步骤格式 "${spec}"，期望 "model" 或 "channelId:model"（末尾可加 ! 表示忽略熔断）`)
    }
    return { model, channelId, ignoreBreaker, triggers: null }
  }
  if (!token) {
    throw new UsageError(`无效的降级步骤格式 "${spec}"`)
  }
  return { model: token, channelId: null, ignoreBreaker, triggers: null }
}

export async function dispatchCommand(parsed: ParsedArgs, io: CliIo): Promise<void> {
  const { positionals, flags } = parsed
  const group = positionals[0]

  if (boolFlag(flags, 'version') || boolFlag(flags, 'v')) {
    io.stdout(`llmgw ${io.version ?? '0.1.0'}\n`)
    return
  }

  if (!group || ((boolFlag(flags, 'help') || boolFlag(flags, 'h')) && !GROUP_HELP[group])) {
    io.stdout(ROOT_HELP)
    return
  }

  if (boolFlag(flags, 'help') || boolFlag(flags, 'h')) {
    io.stdout(GROUP_HELP[group] ?? ROOT_HELP)
    return
  }

  switch (group) {
    case 'auth':
      await handleAuth(positionals.slice(1), flags, io)
      return
    case 'users':
      await handleUsers(positionals.slice(1), flags, io)
      return
    case 'keys':
      await handleKeys(positionals.slice(1), flags, io)
      return
    case 'tokens':
      await handleTokens(positionals.slice(1), flags, io)
      return
    case 'models':
      await handleModels(positionals.slice(1), flags, io)
      return
    case 'channels':
      await handleChannels(positionals.slice(1), flags, io)
      return
    case 'matrix':
      await handleMatrix(flags, io)
      return
    case 'logs':
      await handleLogs(positionals.slice(1), flags, io)
      return
    case 'sessions':
      await handleSessions(positionals.slice(1), flags, io)
      return
    case 'stats':
      await handleStats(positionals.slice(1), flags, io)
      return
    case 'config':
      await handleConfig(positionals.slice(1), flags, io)
      return
    case 'audit':
      await handleAudit(positionals.slice(1), flags, io)
      return
    default:
      throw new UsageError(`未知命令：${group}。运行 \`llmgw --help\` 查看全部可用命令。`)
  }
}

async function handleAuth(args: string[], flags: Record<string, string | boolean>, io: CliIo): Promise<void> {
  const sub = args[0]
  if (!sub) {
    io.stdout(GROUP_HELP.auth)
    return
  }
  if (sub === 'login') {
    const rawUrl = strFlag(flags, 'url') || io.env.LLMGW_URL
    const token = strFlag(flags, 'token') || io.env.LLMGW_TOKEN
    if (!rawUrl || !token) {
      throw new UsageError('登录需要提供 --url <网关地址> 与 --token <管理令牌>')
    }
    const url = normalizeBaseUrl(rawUrl)
    const timeoutMs = intFlag(flags, 'timeout') ?? 30_000
    const client = new GatewayClient({ url, token }, timeoutMs, io.fetchImpl ?? fetch)
    const whoami = await client.request<Record<string, unknown>>('GET', '/auth/whoami')
    const savedTo = saveStoredConfig({ url, token }, io.env)
    printOutput(io, flags, { ok: true, url, configFile: savedTo, principal: whoami }, () =>
      formatKeyValues([
        ['状态', '登录成功'],
        ['网关地址', url],
        ['当前主体', String(whoami.name ?? '-')],
        ['权限范围', Array.isArray(whoami.scopes) ? whoami.scopes.join(', ') : '-'],
        ['过期时间', formatTime(whoami.expiresAt)],
        ['配置文件', savedTo],
      ]),
    )
    return
  }

  if (sub === 'whoami') {
    const client = createClient(flags, io)
    const data = await client.request<Record<string, unknown>>('GET', '/auth/whoami')
    printOutput(io, flags, data, () =>
      formatKeyValues([
        ['类型', data.master ? '主管理员令牌 (master)' : 'Agent 访问令牌'],
        ['名称', String(data.name ?? '-')],
        ['令牌 ID', data.tokenId == null ? '-' : String(data.tokenId)],
        ['权限范围', Array.isArray(data.scopes) ? data.scopes.join(', ') : '-'],
        ['过期时间', data.expiresAt ? formatTime(data.expiresAt) : '永不过期'],
      ]),
    )
    return
  }

  if (sub === 'logout') {
    const removed = clearStoredConfig(io.env)
    const file = configPath(io.env)
    printOutput(io, flags, { ok: true, removed, configFile: file }, () =>
      removed ? `已清除本地凭证：${file}` : `本地无已保存凭证（${file}）`,
    )
    return
  }

  throw new UsageError(`未知子命令：auth ${sub}`)
}

async function handleUsers(args: string[], flags: Record<string, string | boolean>, io: CliIo): Promise<void> {
  const sub = args[0] ?? 'list'
  const client = createClient(flags, io)

  if (sub === 'list') {
    const data = await client.request<Array<Record<string, unknown>>>('GET', '/users')
    printOutput(io, flags, data, (rows) =>
      formatTable(rows, [
        { header: 'ID', value: (r) => r.id as number, align: 'right' },
        { header: '名称', value: (r) => String(r.name ?? '') },
        { header: '余额(USD)', value: (r) => formatUsd(r.balance), align: 'right' },
        { header: 'Key数', value: (r) => (r.keyCount as number) ?? '-', align: 'right' },
        { header: '创建时间', value: (r) => formatTime(r.createdAt) },
      ]),
    )
    return
  }

  if (sub === 'create') {
    const name = requireFlag(flags, 'name')
    const data = await client.request<Record<string, unknown>>('POST', '/users', { name })
    printOutput(io, flags, data, () => `已创建用户 "${name}"，ID = ${data.id}`)
    return
  }

  if (sub === 'rename') {
    const id = requireId(args, 1, 'userId')
    const name = requireFlag(flags, 'name')
    await client.request('PUT', `/users/${id}`, { name })
    printOutput(io, flags, { ok: true, id, name }, () => `已将用户 #${id} 重命名为 "${name}"`)
    return
  }

  if (sub === 'topup') {
    const id = requireId(args, 1, 'userId')
    const amount = numFlag(flags, 'amount')
    if (amount == null || amount <= 0) {
      throw new UsageError('充值金额 --amount 必须是正数')
    }
    const data = await client.request<Record<string, unknown>>('POST', `/users/${id}/topup`, { amount })
    printOutput(io, flags, data, () => `用户 #${id} 充值成功，当前余额：${formatUsd(data.balance)}`)
    return
  }

  throw new UsageError(`未知子命令：users ${sub}`)
}

async function handleKeys(args: string[], flags: Record<string, string | boolean>, io: CliIo): Promise<void> {
  const sub = args[0] ?? 'list'
  const client = createClient(flags, io)

  if (sub === 'list') {
    const qs = buildQuery({
      userId: intFlag(flags, 'user'),
      q: strFlag(flags, 'q') ?? strFlag(flags, 'search'),
    })
    const data = await client.request<Array<Record<string, unknown>>>('GET', `/keys${qs}`)
    printOutput(io, flags, data, (rows) =>
      formatTable(rows, [
        { header: 'ID', value: (r) => r.id as number, align: 'right' },
        { header: '用户', value: (r) => `${r.userName ?? r.userId ?? '-'}` },
        { header: '备注', value: (r) => truncate(r.name, 24) },
        { header: '前缀', value: (r) => String(r.keyPrefix ?? '-') },
        { header: '状态', value: (r) => (r.enabled ? '启用' : '停用') },
        { header: 'RPM', value: (r) => (r.rpmLimit as number) ?? '不限', align: 'right' },
        { header: '预算', value: (r) => (r.budgetUsd != null ? `${formatUsd(r.budgetUsd)}/${r.budgetPeriod ?? 'monthly'}` : '不限') },
        { header: '到期', value: (r) => formatTime(r.expiresAt) },
      ]),
    )
    return
  }

  if (sub === 'create') {
    const userId = intFlag(flags, 'user')
    if (!userId || userId <= 0) throw new UsageError('签发 API Key 必须提供 --user <userId>')
    const body = buildApiKeyBody(flags, false)
    const data = await client.request<Record<string, unknown>>('POST', `/users/${userId}/keys`, body)
    printOutput(io, flags, data, () =>
      formatKeyValues([
        ['状态', '签发成功（明文仅展示一次，请立即保存）'],
        ['Key ID', String(data.id ?? '-')],
        ['API Key', String(data.key ?? '-')],
        ['前缀', String(data.keyPrefix ?? '-')],
      ]),
    )
    return
  }

  if (sub === 'update') {
    const id = requireId(args, 1, 'keyId')
    const body = buildApiKeyBody(flags, true)
    await client.request('PUT', `/keys/${id}`, body)
    printOutput(io, flags, { ok: true, id, ...body }, () => `已更新 API Key #${id}`)
    return
  }

  if (sub === 'disable') {
    const id = requireId(args, 1, 'keyId')
    await client.request('DELETE', `/keys/${id}`)
    printOutput(io, flags, { ok: true, id, enabled: false }, () => `已停用 API Key #${id}`)
    return
  }

  throw new UsageError(`未知子命令：keys ${sub}`)
}

function buildApiKeyBody(flags: Record<string, string | boolean>, allowToggle: boolean): Record<string, unknown> {
  const body: Record<string, unknown> = {}
  const name = strFlag(flags, 'name')
  if (name !== undefined) body.name = name
  const rpm = intFlag(flags, 'rpm')
  if (rpm !== undefined) body.rpmLimit = rpm
  const tpm = intFlag(flags, 'tpm')
  if (tpm !== undefined) body.tpmLimit = tpm
  const budget = numFlag(flags, 'budget')
  if (budget !== undefined) body.budgetUsd = budget
  const period = strFlag(flags, 'period')
  if (period !== undefined) body.budgetPeriod = period
  const fallbackModel = strFlag(flags, 'fallback-model')
  if (fallbackModel !== undefined) body.budgetFallbackModel = fallbackModel
  const models = strFlag(flags, 'models')
  if (models !== undefined) body.allowedModels = splitCsv(models)
  const expires = strFlag(flags, 'expires')
  if (expires !== undefined) body.expiresAt = expires
  if (allowToggle) {
    if (boolFlag(flags, 'enable') || boolFlag(flags, 'enabled')) body.enabled = true
    if (boolFlag(flags, 'disable') || boolFlag(flags, 'disabled')) body.enabled = false
  }
  return body
}

async function handleTokens(args: string[], flags: Record<string, string | boolean>, io: CliIo): Promise<void> {
  const sub = args[0] ?? 'list'
  const client = createClient(flags, io)

  if (sub === 'list') {
    const data = await client.request<Array<Record<string, unknown>>>('GET', '/tokens')
    printOutput(io, flags, data, (rows) =>
      formatTable(rows, [
        { header: 'ID', value: (r) => r.id as number, align: 'right' },
        { header: '名称', value: (r) => String(r.name ?? '') },
        { header: '前缀', value: (r) => String(r.tokenPrefix ?? '') },
        { header: '权限', value: (r) => (Array.isArray(r.scopes) ? r.scopes.join(',') : '-') },
        { header: '状态', value: (r) => (r.enabled ? '启用' : '停用') },
        { header: '最近使用', value: (r) => formatTime(r.lastUsedAt) },
        { header: '过期时间', value: (r) => formatTime(r.expiresAt) },
      ]),
    )
    return
  }

  if (sub === 'create') {
    const name = requireFlag(flags, 'name')
    const scopes = splitCsv(requireFlag(flags, 'scopes'))
    const expiresAt = strFlag(flags, 'expires') ?? null
    const data = await client.request<Record<string, unknown>>('POST', '/tokens', {
      name,
      scopes,
      enabled: true,
      expiresAt,
    })
    printOutput(io, flags, data, () =>
      formatKeyValues([
        ['状态', '签发成功（明文仅展示一次，请立即交给目标 Agent）'],
        ['令牌 ID', String(data.id ?? '-')],
        ['名称', String(data.name ?? '-')],
        ['权限范围', Array.isArray(data.scopes) ? data.scopes.join(', ') : '-'],
        ['访问令牌', String(data.token ?? '-')],
        ['过期时间', data.expiresAt ? formatTime(data.expiresAt) : '永不过期'],
      ]),
    )
    return
  }

  if (sub === 'update') {
    const id = requireId(args, 1, 'tokenId')
    const name = requireFlag(flags, 'name')
    const scopes = splitCsv(requireFlag(flags, 'scopes'))
    const body: Record<string, unknown> = {
      name,
      scopes,
      expiresAt: strFlag(flags, 'expires') ?? null,
    }
    if (boolFlag(flags, 'enable') || boolFlag(flags, 'enabled')) body.enabled = true
    if (boolFlag(flags, 'disable') || boolFlag(flags, 'disabled')) body.enabled = false
    const data = await client.request<Record<string, unknown>>('PUT', `/tokens/${id}`, body)
    printOutput(io, flags, data, () => `已更新管理令牌 #${id} (${data.name})`)
    return
  }

  if (sub === 'revoke') {
    const id = requireId(args, 1, 'tokenId')
    await client.request('DELETE', `/tokens/${id}`)
    printOutput(io, flags, { ok: true, id, revoked: true }, () => `已吊销管理令牌 #${id}`)
    return
  }

  throw new UsageError(`未知子命令：tokens ${sub}`)
}

async function handleModels(args: string[], flags: Record<string, string | boolean>, io: CliIo): Promise<void> {
  const sub = args[0] ?? 'list'
  const client = createClient(flags, io)

  if (sub === 'list') {
    const data = await client.request<Array<Record<string, unknown>>>('GET', '/models')
    printOutput(io, flags, data, (rows) =>
      formatTable(rows, [
        { header: '模型名', value: (r) => String(r.name ?? '') },
        { header: '别名', value: (r) => (Array.isArray(r.aliases) && r.aliases.length ? r.aliases.join(',') : '-') },
        { header: '输入价/1M', value: (r) => formatUsd(r.inputPrice), align: 'right' },
        { header: '输出价/1M', value: (r) => formatUsd(r.outputPrice), align: 'right' },
        {
          header: '自定义降级',
          value: (r) => {
            const p = r.fallbackPolicy as Record<string, unknown> | null | undefined
            if (p && p.enabled && Array.isArray(p.steps) && p.steps.length) {
              return `启用(${p.steps.length}步)`
            }
            const legacy = r.fallbackModels as string[] | undefined
            return legacy && legacy.length ? `旧链(${legacy.length})` : '-'
          },
        },
      ]),
    )
    return
  }

  if (sub === 'set-fallback') {
    const model = requirePositional(args, 1, 'model')
    const file = strFlag(flags, 'file')
    let fallbackPolicy: Record<string, unknown>
    if (file) {
      const raw = readFileSync(file, 'utf8')
      try {
        fallbackPolicy = JSON.parse(raw)
      } catch (err) {
        throw new UsageError(`无法解析策略 JSON 文件 ${file}：${err instanceof Error ? err.message : String(err)}`)
      }
    } else {
      const stepsRaw = requireFlag(flags, 'steps')
      const steps = splitCsv(stepsRaw).map(parseFallbackStepSpec)
      if (!steps.length) throw new UsageError('--steps 不能为空')
      const errorMode = strFlag(flags, 'error-mode') ?? 'default'
      const errorTypes = splitCsv(strFlag(flags, 'error-types'))
      const refusalKeywords = splitCsv(strFlag(flags, 'refusal-keywords'))
      fallbackPolicy = {
        enabled: !boolFlag(flags, 'disable'),
        sanitizeOnFallback: !boolFlag(flags, 'no-sanitize'),
        defaultTriggers: {
          errorMode,
          errorTypes,
          onEmptyResponse: boolFlag(flags, 'on-empty'),
          onRefusal: boolFlag(flags, 'on-refusal') || refusalKeywords.length > 0,
          refusalKeywords,
        },
        steps,
      }
    }
    await client.request('PUT', '/models/fallback-policy', { model, fallbackPolicy })
    printOutput(io, flags, { ok: true, model, fallbackPolicy }, () => `已更新模型 "${model}" 的自定义降级策略`)
    return
  }

  if (sub === 'clear-fallback') {
    const model = requirePositional(args, 1, 'model')
    await client.request('PUT', '/models/fallback-policy', { model, fallbackPolicy: null })
    printOutput(io, flags, { ok: true, model, fallbackPolicy: null }, () => `已清空模型 "${model}" 的自定义降级策略`)
    return
  }

  if (sub === 'set') {
    const name = requirePositional(args, 1, 'model')
    const inputPrice = numFlag(flags, 'input')
    const outputPrice = numFlag(flags, 'output')
    if (inputPrice == null || outputPrice == null) throw new UsageError('需要提供 --input 与 --output 单价（免费模型填 0）')
    // 接口是整体覆盖，先取回现有别名，避免改价时把别名清掉
    const existing = (await client.request<Array<Record<string, unknown>>>('GET', '/models')).find((m) => m.name === name)
    const aliases = strFlag(flags, 'aliases')?.split(',').map((a) => a.trim()).filter(Boolean)
    await client.request('PUT', '/models', {
      name,
      inputPrice,
      outputPrice,
      cacheReadPrice: numFlag(flags, 'cache-read') ?? inputPrice,
      cacheWritePrice: numFlag(flags, 'cache-write') ?? inputPrice,
      aliases: aliases ?? existing?.aliases ?? [],
    })
    printOutput(io, flags, { ok: true, model: name }, () => `模型 ${name} 已保存`)
    return
  }

  if (sub === 'delete') {
    const model = requirePositional(args, 1, 'model')
    await client.request('DELETE', `/models${buildQuery({ name: model })}`)
    printOutput(io, flags, { ok: true, deleted: model }, () => `已删除模型 "${model}"`)
    return
  }

  throw new UsageError(`未知子命令：models ${sub}`)
}

async function handleChannels(args: string[], flags: Record<string, string | boolean>, io: CliIo): Promise<void> {
  const sub = args[0] ?? 'list'
  const client = createClient(flags, io)

  if (sub === 'list') {
    const data = await client.request<Array<Record<string, unknown>>>('GET', '/channels')
    printOutput(io, flags, data, (rows) =>
      formatTable(rows, [
        { header: 'ID', value: (r) => r.id as number, align: 'right' },
        { header: '名称', value: (r) => String(r.name ?? '') },
        { header: '协议', value: (r) => String(r.protocol ?? '') },
        { header: '状态', value: (r) => (r.enabled ? '启用' : '停用') },
        { header: '优先级', value: (r) => r.priority as number, align: 'right' },
        { header: '权重', value: (r) => r.weight as number, align: 'right' },
        { header: '模型数', value: (r) => Object.keys((r.deployments as object) ?? {}).length, align: 'right' },
      ]),
    )
    return
  }

  if (sub === 'create') {
    const envName = strFlag(flags, 'api-key-env') ?? 'UPSTREAM_API_KEY'
    const apiKey = io.env[envName]?.trim()
    if (!apiKey) throw new UsageError(`请先把上游 Key 放进环境变量 ${envName}`)
    const deployments = requireFlag(flags, 'models').split(',').map((item) => {
      const [model, upstreamModel] = item.split('=').map((x) => x.trim())
      return { model, upstreamModel: upstreamModel || null }
    })
    const data = await client.request<unknown>('POST', '/channels', {
      name: requireFlag(flags, 'name'),
      protocol: requireFlag(flags, 'protocol'),
      baseUrl: requireFlag(flags, 'base-url'),
      apiKey,
      deployments,
      priority: intFlag(flags, 'priority') ?? 0,
      weight: 1,
      enabled: true,
    })
    printOutput(io, flags, data, () => `渠道 ${flags.name} 已创建`)
    return
  }

  if (sub === 'health') {
    const data = await client.request<Array<Record<string, unknown>>>('GET', '/channels/health')
    printOutput(io, flags, data, (rows) =>
      formatTable(rows, [
        { header: '渠道ID', value: (r) => r.channelId as number, align: 'right' },
        { header: '状态', value: (r) => String(r.state ?? '') },
        { header: '降速', value: (r) => (r.degraded ? '是' : '否') },
        { header: 'P90 TTFT(ms)', value: (r) => (r.p90TtftMs as number) ?? '-', align: 'right' },
        { header: '恢复时间', value: (r) => formatTime(r.openUntil ?? r.degradedUntil) },
        { header: '原因', value: (r) => truncate(r.reason, 40) },
      ]),
    )
    return
  }

  if (sub === 'test') {
    const id = requireId(args, 1, 'channelId')
    const model = strFlag(flags, 'model')
    const body = model ? { model } : {}
    const data = await client.request<Record<string, unknown>>('POST', `/channels/${id}/test`, body)
    printOutput(io, flags, data, () =>
      formatKeyValues([
        ['渠道 ID', id],
        ['测试结果', data.ok ? '通过' : '失败'],
        ['测试模型', String(data.model ?? model ?? '-')],
        ['耗时(ms)', String(data.latencyMs ?? '-')],
        ['状态码', String(data.status ?? '-')],
        ['详情', String(data.message ?? data.error ?? '-')],
      ]),
    )
    return
  }

  if (sub === 'reset-breaker') {
    const id = requireId(args, 1, 'channelId')
    await client.request('POST', `/channels/${id}/reset-breaker`)
    printOutput(io, flags, { ok: true, channelId: id }, () => `已重置渠道 #${id} 熔断器`)
    return
  }

  throw new UsageError(`未知子命令：channels ${sub}`)
}

async function handleMatrix(flags: Record<string, string | boolean>, io: CliIo): Promise<void> {
  const client = createClient(flags, io)
  const data = await client.request<Record<string, unknown>>('GET', '/ops/matrix')
  printOutput(io, flags, data, () => {
    const summary = (data.summary ?? {}) as Record<string, unknown>
    const rows = (Array.isArray(data.rows) ? data.rows : []) as Array<Record<string, unknown>>
    const head = `模型总数 ${summary.totalModels ?? 0}（健康 ${summary.healthyModels ?? 0} / 单点 ${summary.singlePointModels ?? 0} / 降速 ${summary.degradedModels ?? 0} / 不可用 ${summary.unavailableModels ?? 0}）`
    const table = formatTable(rows, [
      { header: '模型', value: (r) => String(r.model ?? '') },
      { header: '风险等级', value: (r) => String(r.riskLevel ?? '') },
      { header: '健康/总渠道', value: (r) => `${r.healthyChannelCount ?? 0}/${r.totalChannelCount ?? 0}`, align: 'right' },
      { header: '降速渠道', value: (r) => r.degradedChannelCount as number, align: 'right' },
      { header: '定价', value: (r) => (r.priced ? '已配置' : '缺失') },
    ])
    return `${head}\n\n${table}`
  })
}

async function handleLogs(args: string[], flags: Record<string, string | boolean>, io: CliIo): Promise<void> {
  const sub = args[0] ?? 'list'
  const client = createClient(flags, io)

  if (sub === 'show') {
    const traceId = requirePositional(args, 1, 'traceId')
    const page = await client.request<Record<string, unknown>>('GET', `/logs${buildQuery({ traceId, size: 1 })}`)
    const items = Array.isArray(page.items) ? (page.items as Array<Record<string, unknown>>) : []
    const item = items[0] ?? null
    printOutput(io, flags, item, () => {
      if (!item) return `未找到 Trace：${traceId}`
      const lines = [
        formatKeyValues([
          ['Trace ID', String(item.traceId ?? traceId)],
          ['时间', formatTime(item.createdAt)],
          ['模型', `${item.requestedModel ?? '-'} -> ${item.actualModel ?? '-'}`],
          ['状态', String(item.status ?? '-')],
          ['耗时(ms)', String(item.durationMs ?? '-')],
          ['TTFT(ms)', String(item.ttftMs ?? '-')],
          ['Token', `in=${item.inputTokens ?? 0}, out=${item.outputTokens ?? 0}, cacheRead=${item.cacheReadTokens ?? 0}`],
          ['费用', formatUsd(item.cost)],
          ['Session ID', String(item.sessionId ?? '-')],
          ['错误', String(item.errorMessage ?? '-')],
        ]),
      ]
      if (Array.isArray(item.attempts) && item.attempts.length) {
        lines.push('')
        lines.push('尝试链路:')
        lines.push(
          formatTable(item.attempts as Array<Record<string, unknown>>, [
            { header: '#', value: (a) => a.index as number, align: 'right' },
            { header: '渠道', value: (a) => String(a.channelName ?? a.channelId ?? '-') },
            { header: '模型', value: (a) => String(a.model ?? a.upstreamModel ?? '-') },
            { header: '状态', value: (a) => String(a.status ?? '-') },
            { header: '耗时(ms)', value: (a) => (a.durationMs as number) ?? '-', align: 'right' },
            { header: '错误/说明', value: (a) => truncate(a.error ?? a.reason, 48) },
          ]),
        )
      }
      return lines.join('\n')
    })
    return
  }

  if (sub === 'list') {
    const qs = buildQuery({
      traceId: strFlag(flags, 'trace'),
      userId: intFlag(flags, 'user'),
      apiKeyId: intFlag(flags, 'key'),
      channelId: intFlag(flags, 'channel'),
      model: strFlag(flags, 'model'),
      status: strFlag(flags, 'status'),
      clientApp: strFlag(flags, 'client'),
      sessionId: strFlag(flags, 'session'),
      from: strFlag(flags, 'from'),
      to: strFlag(flags, 'to'),
      page: intFlag(flags, 'page') ?? 1,
      size: intFlag(flags, 'size') ?? 20,
    })
    const data = await client.request<Record<string, unknown>>('GET', `/logs${qs}`)
    printOutput(io, flags, data, () => {
      const items = (Array.isArray(data.items) ? data.items : []) as Array<Record<string, unknown>>
      const table = formatTable(items, [
        { header: '时间', value: (r) => formatTime(r.createdAt) },
        { header: 'Trace ID', value: (r) => truncate(r.traceId, 16) },
        { header: '模型', value: (r) => String(r.actualModel ?? r.requestedModel ?? '-') },
        { header: '状态', value: (r) => String(r.status ?? '-') },
        { header: '耗时(ms)', value: (r) => (r.durationMs as number) ?? '-', align: 'right' },
        { header: '费用', value: (r) => formatUsd(r.cost), align: 'right' },
        { header: 'Session', value: (r) => truncate(r.sessionId, 20) },
      ])
      return `第 ${data.page ?? 1} 页 / 共 ${data.total ?? items.length} 条\n\n${table}`
    })
    return
  }

  throw new UsageError(`未知子命令：logs ${sub}`)
}

async function handleSessions(args: string[], flags: Record<string, string | boolean>, io: CliIo): Promise<void> {
  const sub = args[0] ?? 'list'
  const client = createClient(flags, io)

  if (sub === 'list') {
    const qs = buildQuery({
      search: strFlag(flags, 'search') ?? strFlag(flags, 'q'),
      userId: intFlag(flags, 'user'),
      apiKeyId: intFlag(flags, 'key'),
      model: strFlag(flags, 'model'),
      tagKey: strFlag(flags, 'tag-key'),
      tagValue: strFlag(flags, 'tag-value'),
      from: strFlag(flags, 'from'),
      to: strFlag(flags, 'to'),
      page: intFlag(flags, 'page') ?? 1,
      size: intFlag(flags, 'size') ?? 20,
    })
    const data = await client.request<Record<string, unknown>>('GET', `/sessions${qs}`)
    printOutput(io, flags, data, () => {
      const items = (Array.isArray(data.items) ? data.items : []) as Array<Record<string, unknown>>
      const table = formatTable(items, [
        { header: 'Session ID', value: (r) => truncate(r.sessionId, 28) },
        { header: '轮次', value: (r) => r.turns as number, align: 'right' },
        { header: '错误', value: (r) => r.errors as number, align: 'right' },
        { header: '降级', value: (r) => r.fallbackCount as number, align: 'right' },
        { header: '模型', value: (r) => (Array.isArray(r.models) ? r.models.join(',') : '-') },
        { header: '总费用', value: (r) => formatUsd(r.totalCost), align: 'right' },
        { header: '最近活跃', value: (r) => formatTime(r.lastAt) },
      ])
      return `第 ${data.page ?? 1} 页 / 共 ${data.total ?? items.length} 个会话\n\n${table}`
    })
    return
  }

  if (sub === 'replay') {
    const sessionId = requirePositional(args, 1, 'sessionId')
    const data = await client.request<Record<string, unknown>>(
      'GET',
      `/sessions/detail${buildQuery({ sessionId })}`,
    )
    printOutput(io, flags, data, () => {
      const summary = (data.summary ?? {}) as Record<string, unknown>
      const turns = (Array.isArray(data.turns) ? data.turns : []) as Array<Record<string, unknown>>
      const head = formatKeyValues([
        ['Session ID', String(summary.sessionId ?? sessionId)],
        ['总轮次 / 错误 / 降级', `${summary.turns ?? turns.length} / ${summary.errors ?? 0} / ${summary.fallbackCount ?? 0}`],
        ['总费用', formatUsd(summary.totalCost)],
        ['总耗时(ms)', String(summary.totalDurationMs ?? '-')],
        ['自定义头', summary.customHeaders ? JSON.stringify(summary.customHeaders) : '-'],
      ])
      const numberedTurns: Array<Record<string, unknown>> = turns.map((t, i) => ({ ...t, _turnNo: i + 1 }))
      const numberedTable = formatTable(numberedTurns, [
        { header: '#', value: (r) => r._turnNo as number, align: 'right' },
        { header: '时间', value: (r) => formatTime(r.createdAt) },
        { header: 'Trace', value: (r) => truncate(r.traceId, 14) },
        { header: '模型', value: (r) => String(r.actualModel ?? r.requestedModel ?? '-') },
        { header: '状态', value: (r) => String(r.status ?? '-') },
        { header: '耗时(ms)', value: (r) => (r.durationMs as number) ?? '-', align: 'right' },
        { header: '费用', value: (r) => formatUsd(r.cost), align: 'right' },
      ])
      return `${head}\n\n${numberedTable}`
    })
    return
  }

  if (sub === 'settings') {
    const data = await client.request<Record<string, unknown>>('GET', '/sessions/settings')
    printOutput(io, flags, data, () =>
      formatKeyValues([
        ['Session Headers', Array.isArray(data.sessionHeaders) ? data.sessionHeaders.join(', ') : '-'],
        ['Tag 前缀', String(data.tagPrefix ?? '-')],
        ['额外采集头', Array.isArray(data.extraHeaders) ? data.extraHeaders.join(', ') : '-'],
        ['Session 亲和路由', data.sessionAffinityEnabled ? '启用' : '关闭'],
      ]),
    )
    return
  }

  if (sub === 'set-settings') {
    const current = await client.request<Record<string, unknown>>('GET', '/sessions/settings')
    const sessionHeaders = strFlag(flags, 'session-headers')
    const tagPrefix = strFlag(flags, 'tag-prefix')
    const extraHeaders = strFlag(flags, 'extra-headers')
    const affinity = strFlag(flags, 'affinity')
    const body = {
      sessionHeaders: sessionHeaders !== undefined ? splitCsv(sessionHeaders) : current.sessionHeaders,
      tagPrefix: tagPrefix !== undefined ? tagPrefix : current.tagPrefix,
      extraHeaders: extraHeaders !== undefined ? splitCsv(extraHeaders) : current.extraHeaders,
      sessionAffinityEnabled:
        affinity !== undefined ? affinity.toLowerCase() === 'on' || affinity.toLowerCase() === 'true' : current.sessionAffinityEnabled,
    }
    const updated = await client.request<Record<string, unknown>>('PUT', '/sessions/settings', body)
    printOutput(io, flags, updated, () => '已更新自定义 Session Header 与亲和路由配置')
    return
  }

  throw new UsageError(`未知子命令：sessions ${sub}`)
}

async function handleStats(args: string[], flags: Record<string, string | boolean>, io: CliIo): Promise<void> {
  const sub = args[0] ?? 'summary'
  const client = createClient(flags, io)
  const hours = intFlag(flags, 'hours') ?? 24

  if (sub === 'summary') {
    const data = await client.request<Record<string, unknown>>('GET', `/stats/summary${buildQuery({ hours })}`)
    printOutput(io, flags, data, () =>
      formatKeyValues([
        ['时间窗口', `最近 ${hours} 小时`],
        ['总请求数', String(data.requests ?? 0)],
        ['错误数', String(data.errors ?? 0)],
        ['总费用', formatUsd(data.cost)],
        ['输入 Token', String(data.inputTokens ?? 0)],
        ['输出 Token', String(data.outputTokens ?? 0)],
        ['缓存读取 Token', String(data.cacheReadTokens ?? 0)],
        ['平均耗时(ms)', String(data.avgDurationMs ?? '-')],
      ]),
    )
    return
  }

  if (sub === 'breakdown') {
    const groupBy = strFlag(flags, 'by') ?? strFlag(flags, 'group-by') ?? 'model'
    const limit = intFlag(flags, 'limit') ?? 10
    const data = await client.request<Array<Record<string, unknown>>>(
      'GET',
      `/stats/breakdown${buildQuery({ hours, groupBy, limit })}`,
    )
    printOutput(io, flags, data, (rows) =>
      formatTable(rows, [
        { header: groupBy, value: (r) => String(r.label ?? r.key ?? '-') },
        { header: '请求数', value: (r) => r.requests as number, align: 'right' },
        { header: '错误数', value: (r) => r.errors as number, align: 'right' },
        { header: '输入Token', value: (r) => r.inputTokens as number, align: 'right' },
        { header: '输出Token', value: (r) => r.outputTokens as number, align: 'right' },
        { header: '费用', value: (r) => formatUsd(r.cost), align: 'right' },
      ]),
    )
    return
  }

  throw new UsageError(`未知子命令：stats ${sub}`)
}

async function handleConfig(args: string[], flags: Record<string, string | boolean>, io: CliIo): Promise<void> {
  const sub = args[0]
  if (!sub) {
    io.stdout(GROUP_HELP.config)
    return
  }
  const client = createClient(flags, io)

  if (sub === 'export') {
    const data = await client.request<Record<string, unknown>>('GET', '/ops/config/export')
    const outFile = strFlag(flags, 'out')
    if (outFile) {
      writeFileSync(outFile, JSON.stringify(data, null, 2) + '\n', 'utf8')
      printOutput(io, flags, { ok: true, outFile, exportedAt: data.exportedAt }, () => `已导出配置快照到 ${outFile}`)
    } else {
      io.stdout(JSON.stringify(data, null, 2) + '\n')
    }
    return
  }

  if (sub === 'import') {
    const file = requireFlag(flags, 'file')
    const mode = strFlag(flags, 'mode') ?? 'merge'
    const dryRun = boolFlag(flags, 'dry-run')
    let snapshot: unknown
    try {
      snapshot = JSON.parse(readFileSync(file, 'utf8'))
    } catch (err) {
      throw new UsageError(`无法读取或解析快照文件 ${file}：${err instanceof Error ? err.message : String(err)}`)
    }
    const data = await client.request<Record<string, unknown>>('POST', '/ops/config/import', {
      mode,
      dryRun,
      snapshot,
    })
    printOutput(io, flags, data, () =>
      formatKeyValues([
        ['模式', `${mode}${dryRun ? ' (dry-run 预演)' : ''}`],
        ['模型变更', `新增 ${data.modelsCreated ?? 0} / 更新 ${data.modelsUpdated ?? 0} / 跳过 ${data.modelsSkipped ?? 0}`],
        ['渠道更新', `${data.channelsUpdated ?? 0}（跳过 ${data.channelsSkipped ?? 0}）`],
        ['告警 Webhook', `新增 ${data.alertWebhooksCreated ?? 0} / 更新 ${data.alertWebhooksUpdated ?? 0}`],
        ['警告数', String(Array.isArray(data.warnings) ? data.warnings.length : 0)],
      ]),
    )
    return
  }

  throw new UsageError(`未知子命令：config ${sub}`)
}

async function handleAudit(args: string[], flags: Record<string, string | boolean>, io: CliIo): Promise<void> {
  const sub = args[0] ?? 'list'
  if (sub !== 'list') throw new UsageError(`未知子命令：audit ${sub}`)
  const client = createClient(flags, io)
  const qs = buildQuery({
    resourceType: strFlag(flags, 'resource'),
    action: strFlag(flags, 'action'),
    search: strFlag(flags, 'search') ?? strFlag(flags, 'q'),
    from: strFlag(flags, 'from'),
    to: strFlag(flags, 'to'),
    page: intFlag(flags, 'page') ?? 1,
    size: intFlag(flags, 'size') ?? 20,
  })
  const data = await client.request<Record<string, unknown>>('GET', `/ops/audit-logs${qs}`)
  printOutput(io, flags, data, () => {
    const items = (Array.isArray(data.items) ? data.items : []) as Array<Record<string, unknown>>
    const table = formatTable(items, [
      { header: '时间', value: (r) => formatTime(r.createdAt) },
      { header: '操作者', value: (r) => String(r.actorName ?? 'master') },
      { header: '动作', value: (r) => String(r.action ?? '') },
      { header: '资源', value: (r) => `${r.resourceType ?? '-'}${r.resourceId ? `#${r.resourceId}` : ''}` },
      { header: '摘要', value: (r) => truncate(r.summary, 44) },
    ])
    return `第 ${data.page ?? 1} 页 / 共 ${data.total ?? items.length} 条审计记录\n\n${table}`
  })
}
