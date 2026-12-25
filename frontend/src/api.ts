import { toast } from './notify'
import type { IngressProtocolId, Protocol } from './constants/protocols'

export type { Protocol }
export { copyText, copyToClipboard } from './utils/clipboard'
export { fmtAgo, fmtClock, fmtDurationHuman, fmtInt, fmtMs, fmtPercent, fmtShortTime, fmtTime, fmtUsd } from './utils/format'

export interface ChannelDeployment {
  model: string
  upstreamModel?: string | null
}

export interface Channel {
  id: number
  name: string
  protocol: Protocol
  baseUrl: string
  proxyUrl?: string | null
  deployments: Record<string, string>
  priority: number
  weight: number
  priceMultiplier: number
  enabled: boolean
}

export interface ChannelCreate {
  name: string
  protocol: Protocol
  baseUrl: string
  apiKey: string
  proxyUrl?: string | null
  deployments: ChannelDeployment[]
  priority?: number
  weight?: number
  priceMultiplier?: number
  enabled?: boolean
}

export interface ChannelUpdate {
  name: string
  protocol: Protocol
  baseUrl: string
  apiKey?: string | null
  proxyUrl?: string | null
  deployments: ChannelDeployment[]
  priority?: number
  weight?: number
  priceMultiplier?: number
  enabled?: boolean
}

export interface UpstreamModelsRequest {
  protocol: Protocol
  baseUrl: string
  apiKey?: string | null
  proxyUrl?: string | null
  channelId?: number | null
}

/* ---------- 模型目录与进阶定价规则类型 ---------- */

export type LengthTierMode = 'whole' | 'progressive'
export type TimeWindowMode = 'multiplier' | 'override'

export interface LengthTier {
  maxPromptTokens: number | null
  inputPrice: number
  outputPrice: number
  cacheReadPrice: number
  cacheWritePrice: number
}

export interface TimeWindowRule {
  name: string
  startTime: string
  endTime: string
  daysOfWeek: number[]
  mode: TimeWindowMode
  multiplier?: number | null
  inputPrice?: number | null
  outputPrice?: number | null
  cacheReadPrice?: number | null
  cacheWritePrice?: number | null
}

export interface PricingRules {
  lengthTierMode?: LengthTierMode | null
  lengthTiers?: LengthTier[] | null
  timeZone?: string | null
  timeWindows?: TimeWindowRule[] | null
}

export interface ModelDeployment {
  channelId: number
  channelName: string
  upstreamModel: string
  enabled: boolean
}

export type FallbackErrorMode = 'default' | 'custom'

export type FallbackErrorType =
  | 'timeout'
  | 'network'
  | 'rate_limit'
  | 'server_error'
  | 'auth_error'
  | 'client_error'
  | 'breaker_rule'

export interface FallbackTriggers {
  errorMode: FallbackErrorMode
  errorTypes: FallbackErrorType[]
  onEmptyResponse: boolean
  onRefusal: boolean
  refusalKeywords: string[]
}

export interface FallbackStep {
  model: string
  channelId: number | null
  ignoreBreaker: boolean
  triggers: FallbackTriggers | null
}

export interface FallbackPolicy {
  enabled: boolean
  defaultTriggers: FallbackTriggers
  steps: FallbackStep[]
  sanitizeOnFallback?: boolean | null
}

export interface ModelFallbackPolicyUpsert {
  model: string
  fallbackPolicy: FallbackPolicy | null
}

export interface Model {
  name: string
  inputPrice: number | null
  outputPrice: number | null
  cacheReadPrice: number | null
  cacheWritePrice: number | null
  pricingRules?: PricingRules | null
  aliases: string[]
  fallbackModels?: string[]
  fallbackPolicy?: FallbackPolicy | null
  deployments: ModelDeployment[]
}

export interface ModelUpsert {
  name: string
  inputPrice?: number | null
  outputPrice?: number | null
  cacheReadPrice?: number | null
  cacheWritePrice?: number | null
  pricingRules?: PricingRules | null
  aliases: string[]
  fallbackModels?: string[]
  fallbackPolicy?: FallbackPolicy | null
}

export type BudgetPeriod = 'daily' | 'weekly' | 'monthly' | 'total'

export interface TraceRetentionView {
  previewRetentionDays: number | null
  logRetentionDays: number | null
  autoCleanupEnabled: boolean
  lastCleanupAt: string | null
  lastPreviewsCleared: number
  lastLogsDeleted: number
  totalLogs: number
  logsWithPreview: number
  oldestLogAt: string | null
}

export interface TraceRetentionRequest {
  previewRetentionDays: number | null
  logRetentionDays: number | null
  autoCleanupEnabled: boolean
}

export type AlertProvider = 'generic' | 'feishu' | 'wecom' | 'slack' | 'discord'

export type AlertEventCode =
  | 'channel_tripped'
  | 'channel_recovered'
  | 'channel_degraded'
  | 'key_budget_warning'
  | 'key_budget_exceeded'
  | 'user_low_balance'

export interface AlertWebhook {
  id: number
  name: string
  provider: AlertProvider
  url: string
  hasSecret: boolean
  events: AlertEventCode[]
  lowBalanceThreshold: number
  cooldownSeconds: number
  enabled: boolean
  lastTriggeredAt: string | null
  lastStatus: number | null
  lastError: string | null
  createdAt: string
}

export interface AlertWebhookUpsert {
  name: string
  provider: AlertProvider
  url: string
  secret?: string | null
  clearSecret?: boolean
  events: AlertEventCode[]
  lowBalanceThreshold: number
  cooldownSeconds: number
  enabled: boolean
}

export interface AlertTestResult {
  ok: boolean
  statusCode: number
  latencyMs: number
  message: string
}

export interface OfficialModelPrice {
  provider: string
  providerLabel: string
  name: string
  openrouterId?: string | null
  contextLength?: number | null
  aliases: string[]
  inputPrice: number
  outputPrice: number
  cacheReadPrice: number
  cacheWritePrice: number
  pricingRules?: PricingRules | null
  popular: boolean
  note: string
}

export interface OfficialPricingCatalog {
  source: 'openrouter' | 'unavailable' | string
  updatedAt: string
  notice?: string | null
  models: OfficialModelPrice[]
}

export interface ApplyOfficialPricingRequest {
  models: string[]
  overwriteExisting: boolean
  includeAliases: boolean
  syncExistingCatalog: boolean
}

export interface ApplyOfficialPricingResult {
  created: number
  updated: number
  skipped: number
  appliedModels: string[]
  skippedModels: string[]
}

const TOKEN_KEY = 'gateway-admin-token'

let unauthorizedHandler: (() => void) | null = null

/** 由 router.ts 注册 401 跳转回调，避免 api.ts 与 router.ts 之间形成循环依赖触发 Vite HMR 异常。 */
export function setUnauthorizedHandler(handler: () => void) {
  unauthorizedHandler = handler
}

export const adminToken = {
  get: () => localStorage.getItem(TOKEN_KEY) ?? '',
  set: (t: string) => localStorage.setItem(TOKEN_KEY, t),
  clear: () => localStorage.removeItem(TOKEN_KEY),
}

/** 接口调用失败；message 可以直接给用户看。 */
export class ApiError extends Error {
  reported = false
}

/** 弹出接口错误，同一个错误只弹一次。 */
export function reportError(e: unknown) {
  if (!(e instanceof ApiError) || e.reported) return
  e.reported = true
  toast.error(e.message)
}

/**
 * 调用 /admin{path}，失败时抛出 {@link ApiError}。
 * 保存类操作失败立即弹提示；读取失败交给调用方决定怎么显示，没人处理时由 main.ts 兜底弹出。
 */
export async function api<T = any>(method: string, path: string, body?: unknown): Promise<T> {
  try {
    return await request<T>(method, path, body)
  } catch (e) {
    if (method !== 'GET') reportError(e)
    throw e
  }
}

async function request<T>(method: string, path: string, body?: unknown): Promise<T> {
  let res: Response
  try {
    res = await fetch('/admin' + path, {
      method,
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${adminToken.get()}` },
      body: body === undefined ? undefined : JSON.stringify(body),
    })
  } catch {
    throw new ApiError('连不上网关，请检查网络后重试')
  }
  if (res.status === 401) {
    handleAdminUnauthorized()
  }
  const text = await res.text()
  let data: any = null
  try {
    data = text ? JSON.parse(text) : null
  } catch {
    // 反向代理在后端不可用时返回的是网页，不是 JSON
    throw new ApiError(`网关暂时不可用（${res.status}），请稍后重试`)
  }
  if (res.status === 403 && data?.error === 'insufficient_scope') {
    const scope = String(data.message ?? '').match(/keys|routing|admin/)?.[0] as AdminScope | undefined
    throw new ApiError(`当前令牌没有这项权限${scope ? `，需要「${ADMIN_SCOPE_LABEL[scope]}」` : ''}`)
  }
  if (!res.ok) throw new ApiError(data?.error ?? `请求失败（${res.status}）`)
  return data as T
}

/* ---------- Playground（模型调试台）类型与流式/非流式调用 ---------- */

export type PlaygroundIngressProtocol = IngressProtocolId

export interface PlaygroundMessage {
  role: 'user' | 'assistant'
  content: string
}

export interface PlaygroundChatRequest {
  model: string
  ingressProtocol: PlaygroundIngressProtocol
  channelId?: number | null
  stream: boolean
  systemPrompt?: string | null
  messages: PlaygroundMessage[]
  temperature?: number | null
  maxTokens?: number | null
  enablePromptCaching?: boolean
}

export interface PlaygroundRequestSnapshot {
  method: string
  path: string
  headers: Record<string, string>
  body: unknown
}

export interface PlaygroundSseEvent {
  index: number
  elapsedMs: number
  event: string | null
  data: string
}

export interface PlaygroundResponseSnapshot {
  status: number
  headers: Record<string, string>
  body: unknown
  rawSseEvents: PlaygroundSseEvent[]
}

export interface PlaygroundAttempt {
  channelId: number
  channelName: string
  protocol: string
  upstreamModel: string | null
  status: number
  latencyMs: number
  error: string | null
}

export interface PlaygroundRouting {
  channelId: number | null
  channelName: string | null
  upstreamProtocol: string | null
  upstreamModel: string | null
  proxyUsed: boolean
  failoverCount: number
  attempts: PlaygroundAttempt[]
}

export interface PlaygroundTiming {
  ttftMs: number | null
  totalMs: number
}

export interface PlaygroundUsage {
  inputTokens: number
  outputTokens: number
  cacheReadTokens: number
  cacheCreationTokens: number
  reasoningTokens: number
  uncachedInputTokens: number
  totalInputTokens: number
  cacheHitRate: number
  costUsd: number | string
}

export interface PlaygroundAssistant {
  content: string
  reasoningContent: string | null
  finishReason: string | null
}

export interface PlaygroundMetaEvent {
  traceId: string
  request: PlaygroundRequestSnapshot
}

export interface PlaygroundChunkEvent {
  textDelta: string
  reasoningDelta: string
  sseEvent: PlaygroundSseEvent
}

export interface PlaygroundChatResult {
  traceId: string
  traceStored: boolean
  request: PlaygroundRequestSnapshot
  response: PlaygroundResponseSnapshot
  routing: PlaygroundRouting
  timing: PlaygroundTiming
  usage: PlaygroundUsage
  assistant: PlaygroundAssistant
}

export interface PlaygroundErrorPayload {
  error: true
  status: number
  errorType: string
  message: string
  rawError: string
  traceId: string | null
  traceStored: boolean
  request: PlaygroundRequestSnapshot | null
  response?: PlaygroundResponseSnapshot | null
  routing: PlaygroundRouting | null
  timing: PlaygroundTiming | null
}

export interface PlaygroundStreamCallbacks {
  onMeta?: (meta: PlaygroundMetaEvent) => void
  onChunk?: (chunk: PlaygroundChunkEvent) => void
  /** 可选批量分片回调：同一轮网络读包内的多条 SSE chunk 合并为单次交付，降低响应式调度与微任务开销。 */
  onChunks?: (chunks: PlaygroundChunkEvent[]) => void
  onDone?: (done: PlaygroundChatResult) => void
  onError?: (err: PlaygroundErrorPayload) => void
}

function handleAdminUnauthorized(): never {
  adminToken.clear()
  // 登录页自己在输入框下提示
  if (location.pathname !== '/login') toast.error('登录已失效，请重新登录')
  if (unauthorizedHandler) {
    unauthorizedHandler()
  } else if (location.pathname !== '/login') {
    location.assign('/login')
  }
  const err = new ApiError('登录已失效，请重新登录')
  err.reported = true
  throw err
}

function fallbackErrorPayload(status: number, message: string, rawError?: string): PlaygroundErrorPayload {
  return {
    error: true,
    status,
    errorType: 'playground_error',
    message,
    rawError: rawError ?? message,
    traceId: null,
    traceStored: false,
    request: null,
    response: null,
    routing: null,
    timing: null,
  }
}

/** 非流式调用 POST /admin/playground/chat；失败时返回结构化错误而非吞掉明细。 */
export async function playgroundChat(
  req: PlaygroundChatRequest,
  signal?: AbortSignal,
): Promise<{ ok: true; data: PlaygroundChatResult } | { ok: false; error: PlaygroundErrorPayload }> {
  const res = await fetch('/admin/playground/chat', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'application/json',
      Authorization: `Bearer ${adminToken.get()}`,
    },
    body: JSON.stringify({ ...req, stream: false }),
    signal,
  })
  // 只有没有 x-trace-id 的 401 才表示管理员 Token 失效（上游 401 会走结构化错误体）
  if (res.status === 401 && !res.headers.get('x-trace-id')) {
    handleAdminUnauthorized()
  }
  const text = await res.text()
  let parsed: any = null
  try {
    parsed = text ? JSON.parse(text) : null
  } catch {
    parsed = null
  }
  if (!res.ok || parsed?.error === true) {
    if (parsed && typeof parsed === 'object' && 'status' in parsed && 'message' in parsed) {
      return { ok: false, error: parsed as PlaygroundErrorPayload }
    }
    const msg = parsed?.error ?? parsed?.message ?? `请求失败（HTTP ${res.status}）`
    return { ok: false, error: fallbackErrorPayload(res.status, String(msg), text || String(msg)) }
  }
  return { ok: true, data: parsed as PlaygroundChatResult }
}

/** 流式调用 POST /admin/playground/chat，解析标准 SSE（meta / chunk / done / error）并支持 AbortSignal 中断。 */
export async function playgroundChatStream(
  req: PlaygroundChatRequest,
  callbacks: PlaygroundStreamCallbacks,
  signal?: AbortSignal,
): Promise<void> {
  const res = await fetch('/admin/playground/chat', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'text/event-stream',
      Authorization: `Bearer ${adminToken.get()}`,
    },
    body: JSON.stringify({ ...req, stream: true }),
    signal,
  })
  if (res.status === 401 && !res.headers.get('x-trace-id')) {
    handleAdminUnauthorized()
  }

  const contentType = res.headers.get('content-type') ?? ''
  if (!res.ok || !contentType.includes('text/event-stream')) {
    const text = await res.text()
    try {
      const parsed = JSON.parse(text)
      if (parsed && typeof parsed === 'object' && 'status' in parsed && 'message' in parsed) {
        callbacks.onError?.(parsed as PlaygroundErrorPayload)
        return
      }
      callbacks.onError?.(fallbackErrorPayload(res.status, String(parsed?.error ?? `HTTP ${res.status}`), text))
    } catch {
      callbacks.onError?.(fallbackErrorPayload(res.status, `请求失败（HTTP ${res.status}）`, text))
    }
    return
  }

  const reader = res.body?.getReader()
  if (!reader) {
    callbacks.onError?.(fallbackErrorPayload(502, '没有收到回复，请重试'))
    return
  }

  const decoder = new TextDecoder()
  let buffer = ''
  let scanPos = 0
  let eventName = ''
  let dataLines: string[] = []
  let terminalReceived = false
  let pendingChunks: PlaygroundChunkEvent[] = []

  const flushPendingChunks = () => {
    if (!pendingChunks.length) return
    const batch = pendingChunks
    pendingChunks = []
    if (callbacks.onChunks) {
      callbacks.onChunks(batch)
    } else if (callbacks.onChunk) {
      for (let i = 0; i < batch.length; i++) {
        callbacks.onChunk(batch[i])
      }
    }
  }

  const dispatch = () => {
    if (!dataLines.length) {
      eventName = ''
      return
    }
    const rawData = dataLines.length === 1 ? dataLines[0] : dataLines.join('\n')
    const ev = eventName || 'message'
    eventName = ''
    dataLines = []
    let parsed: any
    try {
      parsed = JSON.parse(rawData)
    } catch {
      return
    }
    if (ev === 'chunk') {
      pendingChunks.push(parsed as PlaygroundChunkEvent)
      return
    }
    flushPendingChunks()
    if (ev === 'meta') {
      callbacks.onMeta?.(parsed as PlaygroundMetaEvent)
    } else if (ev === 'done') {
      terminalReceived = true
      callbacks.onDone?.(parsed as PlaygroundChatResult)
    } else if (ev === 'error') {
      terminalReceived = true
      callbacks.onError?.(parsed as PlaygroundErrorPayload)
    }
  }

  const processLine = (rawLine: string) => {
    const line = rawLine.endsWith('\r') ? rawLine.slice(0, -1) : rawLine
    if (line === '') {
      dispatch()
    } else if (line.startsWith('event:')) {
      eventName = line.slice(6).trim()
    } else if (line.startsWith('data:')) {
      const v = line.slice(5)
      dataLines.push(v.startsWith(' ') ? v.slice(1) : v)
    }
  }

  try {
    while (true) {
      const { value, done } = await reader.read()
      if (done) break
      const decoded = decoder.decode(value, { stream: true })
      if (!decoded) continue
      buffer += decoded

      let lineStart = 0
      let nl = buffer.indexOf('\n', scanPos)
      let yieldedInRead = 0
      while (nl !== -1) {
        processLine(buffer.slice(lineStart, nl))
        lineStart = nl + 1
        nl = buffer.indexOf('\n', lineStart)
        if (pendingChunks.length >= 256) {
          flushPendingChunks()
          yieldedInRead += 256
          if (yieldedInRead >= 512) {
            yieldedInRead = 0
            // 极端突发大包时让出一次宏任务，防止长时间独占主线程造成页面交互掉帧
            await new Promise<void>((resolve) => setTimeout(resolve, 0))
            if (signal?.aborted) break
          }
        }
      }
      if (signal?.aborted) break
      if (lineStart > 0) {
        buffer = buffer.slice(lineStart)
        scanPos = 0
      } else {
        scanPos = buffer.length
      }
      flushPendingChunks()
    }
    buffer += decoder.decode()
    if (buffer && !signal?.aborted) {
      for (const line of buffer.split(/\r?\n/)) {
        processLine(line)
      }
    }
    dispatch()
    flushPendingChunks()
    if (!terminalReceived && !signal?.aborted) {
      callbacks.onError?.(fallbackErrorPayload(502, '连接中断，回复不完整，请重试'))
    }
  } finally {
    try {
      reader.releaseLock()
    } catch {
      // ignore
    }
  }
}

/* ---------- 运维中心：审计日志、配置快照与容灾矩阵 ---------- */

export interface AuditLogView {
  id: number
  createdAt: string
  action: string
  resourceType: string
  resourceId: string | null
  summary: string
  beforeState: unknown
  afterState: unknown
  actorIp: string | null
  actorName?: string | null
}

export interface AuditLogPage {
  items: AuditLogView[]
  total: number
  page: number
  size: number
}

export interface ConfigSnapshot {
  schemaVersion: number
  exportedAt: string
  models: unknown[]
  breakerSettings: unknown
  breakerRules: unknown[]
  channels: unknown[]
  alertWebhooks: unknown[]
  traceRetention: unknown
}

export interface ConfigImportResult {
  dryRun: boolean
  mode: string
  modelsCreated: number
  modelsUpdated: number
  modelsSkipped: number
  breakerSettingsUpdated: boolean
  breakerRulesCreated: number
  breakerRulesUpdated: number
  breakerRulesSkipped: number
  channelsUpdated: number
  channelsSkipped: number
  alertWebhooksCreated: number
  alertWebhooksUpdated: number
  alertWebhooksSkipped: number
  traceRetentionUpdated: boolean
  warnings: string[]
}

export interface MatrixSummary {
  totalModels: number
  healthyModels: number
  singlePointModels: number
  degradedModels: number
  unavailableModels: number
  totalChannels: number
  enabledChannels: number
  openBreakerChannels: number
  slowDegradedChannels: number
}

export interface MatrixChannelColumn {
  id: number
  name: string
  protocol: Protocol
  priority: number
  weight: number
  enabled: boolean
  state: 'CLOSED' | 'OPEN' | 'HALF_OPEN'
  degraded: boolean
  p90TtftMs: number | null
  openUntil: string | null
  degradedUntil: string | null
  reason: string | null
  modelCount: number
}

export interface MatrixCell {
  upstreamModel: string
  status: 'healthy' | 'degraded' | 'open' | 'half_open' | 'disabled'
  p90TtftMs: number | null
  reason: string | null
}

export interface MatrixModelRow {
  model: string
  aliases: string[]
  fallbackModels: string[]
  fallbackPolicy?: FallbackPolicy | null
  priced: boolean
  riskLevel: 'healthy' | 'single_point' | 'degraded' | 'unavailable'
  healthyChannelCount: number
  degradedChannelCount: number
  totalChannelCount: number
  cells: Record<string, MatrixCell>
}

export interface ResilienceMatrixView {
  summary: MatrixSummary
  channels: MatrixChannelColumn[]
  rows: MatrixModelRow[]
}

/* ---------- 自定义 Header 与 ReAct Agent 会话回溯 ---------- */

export interface TraceHeaderSettings {
  sessionHeaders: string[]
  tagPrefix: string
  extraHeaders: string[]
  sessionAffinityEnabled: boolean
}

export interface SessionSummary {
  sessionId: string
  turns: number
  errors: number
  fallbackCount: number
  userId: number
  apiKeyId: number
  clientApp: string | null
  models: string[]
  customHeaders: Record<string, string>
  firstAt: string
  lastAt: string
  totalDurationMs: number
  inputTokens: number
  outputTokens: number
  cacheReadTokens: number
  cacheWriteTokens: number
  cacheHitRate: number | null
  totalCost: number
}

export interface SessionPage {
  items: SessionSummary[]
  total: number
  page: number
  size: number
}

/* ---------- Agent / CLI 管理访问令牌 ---------- */

export type AdminScope = 'read' | 'keys' | 'routing' | 'admin'

export const ADMIN_SCOPE_LABEL: Record<AdminScope, string> = {
  read: '只读',
  keys: 'API Key 管理',
  routing: '路由运维',
  admin: '全权限',
}

/** 当前登录身份 */
export interface AdminWhoAmI { master: boolean; name: string; scopes: AdminScope[]; expiresAt: string | null }

export interface AdminTokenView {
  id: number
  name: string
  tokenPrefix: string
  scopes: AdminScope[]
  enabled: boolean
  expiresAt: string | null
  lastUsedAt: string | null
  createdAt: string
}

export interface AdminTokenUpsert {
  name: string
  scopes: AdminScope[]
  enabled?: boolean
  expiresAt?: string | null
}

export interface CreatedAdminToken {
  id: number
  token: string
  tokenPrefix: string
  name: string
  scopes: AdminScope[]
  expiresAt: string | null
}

