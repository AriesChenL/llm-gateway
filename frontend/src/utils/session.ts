import type { TraceHeaderSettings } from '../api'

export interface ParsedToolCall {
  id?: string
  name: string
  arguments?: string
}

export interface ParsedResponsePreview {
  structured: boolean
  text?: string
  reasoning?: string
  toolCalls: ParsedToolCall[]
  stopReason?: string
  raw: string
}

/** 解析后端保存的 responsePreview（统一结构化 JSON 或退化原始文本）。 */
export function parseResponsePreview(raw?: string | null): ParsedResponsePreview | null {
  if (!raw || !raw.trim()) return null
  try {
    const obj = JSON.parse(raw)
    if (obj && typeof obj === 'object' && !Array.isArray(obj)) {
      const hasKnown = 'text' in obj || 'reasoning' in obj || 'toolCalls' in obj || 'stopReason' in obj
      if (hasKnown) {
        const toolCalls: ParsedToolCall[] = Array.isArray(obj.toolCalls)
          ? obj.toolCalls.map((tc: Record<string, unknown>) => ({
              id: typeof tc?.id === 'string' ? tc.id : undefined,
              name: typeof tc?.name === 'string' ? tc.name : 'unknown_tool',
              arguments: typeof tc?.arguments === 'string' ? tc.arguments : undefined,
            }))
          : []
        return {
          structured: true,
          text: typeof obj.text === 'string' ? obj.text : undefined,
          reasoning: typeof obj.reasoning === 'string' ? obj.reasoning : undefined,
          toolCalls,
          stopReason: typeof obj.stopReason === 'string' ? obj.stopReason : undefined,
          raw,
        }
      }
    }
  } catch {
    // 截断或非 JSON 原文直接按纯文本展示
  }
  return { structured: false, text: raw, toolCalls: [], raw }
}

export interface InputTurnCue {
  role: string
  summary: string
}

/**
 * 从 requestPreview 快照中提取本轮最新一条触发消息（用户提问或 Tool Observation 结果），
 * 方便在 ReAct Agent 时间轴里一眼看出每一步的输入上下文。
 */
export function extractLastInputCue(requestPreview?: string | null): InputTurnCue | null {
  if (!requestPreview || !requestPreview.trim()) return null
  let root: Record<string, unknown>
  try {
    const parsed = JSON.parse(requestPreview)
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return null
    root = parsed as Record<string, unknown>
  } catch {
    return null
  }

  // OpenAI Chat / Anthropic Messages
  const messages = root.messages
  if (Array.isArray(messages) && messages.length > 0) {
    for (let i = messages.length - 1; i >= 0; i--) {
      const m = messages[i] as Record<string, unknown>
      if (!m || typeof m !== 'object') continue
      const role = typeof m.role === 'string' ? m.role : ''
      if (role === 'system') continue
      const content = extractContentText(m.content)
      if (role === 'tool') {
        const toolName = typeof m.name === 'string' && m.name ? ` (${m.name})` : ''
        return { role: `Tool 结果${toolName}`, summary: clip(content || '[工具返回]') }
      }
      if (role === 'user') {
        // Anthropic tool_result 块放在 user 消息中
        if (Array.isArray(m.content) && m.content.some((b: Record<string, unknown>) => b?.type === 'tool_result')) {
          return { role: 'Tool 结果', summary: clip(content || '[工具返回]') }
        }
        return { role: 'User', summary: clip(content || '[空消息]') }
      }
    }
  }

  // OpenAI Responses API
  const input = root.input
  if (typeof input === 'string' && input.trim()) {
    return { role: 'User', summary: clip(input) }
  }
  if (Array.isArray(input) && input.length > 0) {
    for (let i = input.length - 1; i >= 0; i--) {
      const item = input[i] as Record<string, unknown>
      if (!item || typeof item !== 'object') continue
      if (item.type === 'function_call_output') {
        const out = typeof item.output === 'string' ? item.output : JSON.stringify(item.output ?? '')
        return { role: 'Tool 结果', summary: clip(out || '[工具返回]') }
      }
      if (item.role === 'user') {
        return { role: 'User', summary: clip(extractContentText(item.content) || '[空消息]') }
      }
    }
  }
  return null
}

function extractContentText(content: unknown): string {
  if (typeof content === 'string') return content.trim()
  if (!Array.isArray(content)) return ''
  const parts: string[] = []
  for (const block of content) {
    if (!block || typeof block !== 'object') continue
    const b = block as Record<string, unknown>
    if (typeof b.text === 'string' && b.text.trim()) {
      parts.push(b.text.trim())
    } else if (b.type === 'tool_result') {
      const inner = extractContentText(b.content)
      if (inner) parts.push(inner)
    }
  }
  return parts.join(' ').trim()
}

function clip(text: string, max = 140): string {
  const singleLine = text.replace(/\s+/g, ' ').trim()
  return singleLine.length <= max ? singleLine : `${singleLine.slice(0, max)}…`
}

/** 构造带自定义 Session Header 与标签的 ReAct Agent 调用示例。 */
export function buildSessionSnippet(settings: TraceHeaderSettings, kind: 'curl' | 'python' | 'node'): string {
  const sessionHeader = settings.sessionHeaders[0] || 'X-Session-Id'
  const prefix = settings.tagPrefix?.trim() || ''
  const sampleTagHeader = prefix ? `${prefix}Agent` : (settings.extraHeaders[0] || '')
  const sampleStepHeader = prefix ? `${prefix}Step` : (settings.extraHeaders[1] || '')

  if (kind === 'python') {
    const extraLines: string[] = [`        "${sessionHeader}": "react-sess-20261217-001",`]
    if (sampleTagHeader) extraLines.push(`        "${sampleTagHeader}": "researcher",`)
    if (sampleStepHeader) extraLines.push(`        "${sampleStepHeader}": "1",`)
    return `from openai import OpenAI

client = OpenAI(base_url="http://localhost:8080/v1", api_key="sk-your-key")

resp = client.chat.completions.create(
    model="claude-sonnet-4.5",
    messages=[{"role": "user", "content": "帮我排查线上超时问题"}],
    extra_headers={
${extraLines.join('\n')}
    },
)`
  }

  if (kind === 'node') {
    const extraLines: string[] = [`      "${sessionHeader}": "react-sess-20261217-001",`]
    if (sampleTagHeader) extraLines.push(`      "${sampleTagHeader}": "researcher",`)
    if (sampleStepHeader) extraLines.push(`      "${sampleStepHeader}": "1",`)
    return `import OpenAI from "openai";

const client = new OpenAI({ baseURL: "http://localhost:8080/v1", apiKey: "sk-your-key" });

const resp = await client.chat.completions.create(
  {
    model: "claude-sonnet-4.5",
    messages: [{ role: "user", content: "帮我排查线上超时问题" }],
  },
  {
    headers: {
${extraLines.join('\n')}
    },
  },
);`
  }

  const headerFlags: string[] = [`  -H "${sessionHeader}: react-sess-20261217-001" \\`]
  if (sampleTagHeader) headerFlags.push(`  -H "${sampleTagHeader}: researcher" \\`)
  if (sampleStepHeader) headerFlags.push(`  -H "${sampleStepHeader}: 1" \\`)
  return `curl -X POST http://localhost:8080/v1/chat/completions \\
  -H "Authorization: Bearer sk-your-key" \\
  -H "Content-Type: application/json" \\
${headerFlags.join('\n')}
  -d '{"model":"claude-sonnet-4.5","messages":[{"role":"user","content":"帮我排查线上超时问题"}]}'`
}

/** 格式化标签筛选项（支持 "key=value" 或 "key"）。 */
export function parseTagFilter(raw: string): { tagKey?: string; tagValue?: string } {
  const trimmed = raw.trim()
  if (!trimmed) return {}
  const eq = trimmed.indexOf('=')
  if (eq < 0) return { tagKey: trimmed.toLowerCase() }
  const key = trimmed.slice(0, eq).trim().toLowerCase()
  const val = trimmed.slice(eq + 1).trim()
  if (!key) return {}
  return val ? { tagKey: key, tagValue: val } : { tagKey: key }
}

/** 回复没有正常结束时的说明：被截断、被安全策略拦下；正常结束返回 null。 */
export function finishNotice(reason?: string | null): { label: string; text: string } | null {
  const r = (reason ?? '').toLowerCase()
  if (['length', 'max_tokens', 'max_output_tokens', 'incomplete', 'model_context_window_exceeded'].includes(r)) {
    return { label: '已截断', text: '回复到达长度上限后被截断，可以调大最大输出长度后重试' }
  }
  if (['content_filter', 'refusal', 'safety', 'prohibited_content', 'blocklist', 'recitation', 'spii'].includes(r)) {
    return { label: '被过滤', text: '上游的安全策略拦下了这次回复，可以换个说法或换渠道再试' }
  }
  return null
}
