import type {
  PlaygroundErrorPayload,
  PlaygroundIngressProtocol,
  PlaygroundRequestSnapshot,
  PlaygroundResponseSnapshot,
  PlaygroundRouting,
  PlaygroundSseEvent,
  PlaygroundTiming,
  PlaygroundUsage,
} from '../api'

export interface PlaygroundTurn {
  id: string
  index: number
  createdAt: string
  userContent: string
  model: string
  ingressProtocol: PlaygroundIngressProtocol
  stream: boolean
  status: 'streaming' | 'done' | 'error' | 'aborted'
  assistantContent: string
  reasoningContent: string
  finishReason: string | null
  traceId: string | null
  traceStored: boolean
  request: PlaygroundRequestSnapshot | null
  response: PlaygroundResponseSnapshot | null
  routing: PlaygroundRouting | null
  timing: PlaygroundTiming | null
  usage: PlaygroundUsage | null
  error: PlaygroundErrorPayload | null
  /** 非深层响应式的原始 SSE 帧列表（markRaw）；超长流自动保留首尾与关键帧。 */
  rawSseEvents: PlaygroundSseEvent[]
  /** 实际接收到的总 SSE 帧数（可能高于 rawSseEvents.length）。 */
  sseTotalCount: number
  /** 当发生巨量帧安全压缩时被省略的中间增量帧数。 */
  sseOmittedCount: number
  /** SSE 帧集合版本号：仅在合帧刷出或终态落盘时递增，避免深层数组追踪。 */
  sseVersion: number
  reasoningExpanded: boolean
}

/** 单轮最多保留的原始 SSE 帧数：超过时安全保留首尾与关键帧，杜绝极端巨量流下的内存与 DOM 失控。 */
export const MAX_STORED_SSE_EVENTS = 2000
const SSE_HEAD_KEEP = 100
const SSE_TAIL_KEEP = 1500
const SSE_MIDDLE_KEY_CAP = MAX_STORED_SSE_EVENTS - SSE_HEAD_KEEP - SSE_TAIL_KEEP
export const SSE_COMPACT_TRIGGER = 2400

const KEY_EVENT_NAMES = new Set([
  'message_start',
  'message_delta',
  'message_stop',
  'response.created',
  'response.completed',
  'response.incomplete',
  'response.failed',
])

/** 判定单条 SSE 帧是否为首尾帧、生命周期事件或包含 usage / Prompt Caching 指标的关键帧。 */
export function isKeySseEvent(ev: PlaygroundSseEvent, idx: number, total: number): boolean {
  if (idx < 3 || idx >= total - 3) return true
  const evName = (ev.event ?? '').toLowerCase()
  if (KEY_EVENT_NAMES.has(evName)) return true
  const d = ev.data ?? ''
  return (
    d === '[DONE]'
    || d.includes('"usage"')
    || d.includes('cache_read')
    || d.includes('cache_creation')
    || d.includes('cached_tokens')
    || d.includes('prompt_cache_hit')
  )
}

/**
 * 原地安全压缩超长 SSE 帧列表至 `<= MAX_STORED_SSE_EVENTS` 条：
 * 保留前 100 帧 + 中间关键帧（最多 400 帧）+ 末尾 1,500 帧。
 */
export function compactSseEventsInPlace(events: PlaygroundSseEvent[], force = false): PlaygroundSseEvent[] {
  const trigger = force ? MAX_STORED_SSE_EVENTS : SSE_COMPACT_TRIGGER
  if (events.length <= trigger) return events

  const total = events.length
  const tailStart = Math.max(SSE_HEAD_KEEP, total - SSE_TAIL_KEEP)
  const kept: PlaygroundSseEvent[] = []

  for (let i = 0; i < SSE_HEAD_KEEP && i < total; i++) {
    kept.push(events[i])
  }

  let midKeys = 0
  for (let i = SSE_HEAD_KEEP; i < tailStart && midKeys < SSE_MIDDLE_KEY_CAP; i++) {
    const ev = events[i]
    if (isKeySseEvent(ev, i, total)) {
      kept.push(ev)
      midKeys++
    }
  }

  for (let i = tailStart; i < total; i++) {
    kept.push(events[i])
  }

  events.length = 0
  for (let i = 0; i < kept.length; i++) {
    events.push(kept[i])
  }
  return events
}

/** 将给定窗口内的 SSE 帧格式化为可读日志文本。 */
export function formatSseEvents(events: readonly PlaygroundSseEvent[]): string {
  if (!events.length) return ''
  const parts = new Array<string>(events.length)
  for (let i = 0; i < events.length; i++) {
    const ev = events[i]
    const idx = String(ev.index).padStart(3, '0')
    const head = `# #${idx} · +${ev.elapsedMs}ms${ev.event ? ` · event: ${ev.event}` : ''}`
    parts[i] = `${head}\n${ev.data}`
  }
  return parts.join('\n\n')
}
