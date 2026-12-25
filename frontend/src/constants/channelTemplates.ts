import {
  ALL_PROTOCOLS,
  PROTOCOL_OPTIONS,
  SUPPORTED_UPSTREAM_SUMMARY,
  resolveEndpointPreview,
  type Protocol,
  type ProtocolOption,
} from './protocols'

export type ChannelProtocol = Protocol
export { ALL_PROTOCOLS, PROTOCOL_OPTIONS, resolveEndpointPreview, type ProtocolOption }

export type ChannelTemplateId = 'openai' | 'gemini' | 'claude' | 'deepseek' | 'glm' | 'kimi' | 'qwen' | 'openrouter' | 'typesafe' | 'custom'

export interface ChannelTemplate {
  id: ChannelTemplateId
  /** 模板主标题 */
  label: string
  /** 简短副标题 */
  subtitle: string
  /** 模板短标识 */
  monogram: string
  /** 厂商视觉强调色 */
  brandColor: string
  /** 建议的默认渠道名称前缀（自定义为空） */
  defaultName: string
  /** 名称输入框占位提示 */
  namePlaceholder: string
  /** 默认协议 */
  protocol: ChannelProtocol
  /** 该模板允许选择的协议集合（单协议厂商仅 1 项，OpenAI 为 Chat + Responses，自定义含全部协议） */
  allowedProtocols: readonly ChannelProtocol[]
  /** 模板卡片右上角短协议标签 */
  protocolBadge: string
  /** 默认 Base URL（自定义为空） */
  baseUrl: string
  /** Base URL 输入框占位提示 */
  baseUrlPlaceholder: string
  /** API Key 输入框占位提示 */
  apiKeyPlaceholder: string
  /** 默认优先级 */
  defaultPriority: number
  /** 默认权重 */
  defaultWeight: number
  /** 默认启用状态 */
  defaultEnabled: boolean
  /** 路径拼接提示 */
  endpointHint: string
  /** 编辑态自动匹配模板用的主机名片段 */
  matchHosts: string[]
}

export const CHANNEL_TEMPLATES: readonly ChannelTemplate[] = [
  {
    id: 'openai',
    label: 'OpenAI',
    subtitle: 'GPT / o 系列 · Chat & Responses',
    monogram: 'OA',
    brandColor: '#10a37f',
    defaultName: 'openai',
    namePlaceholder: '例如 openai-primary',
    protocol: 'openai',
    allowedProtocols: ['openai', 'openai_responses'],
    protocolBadge: 'Chat / Responses',
    baseUrl: 'https://api.openai.com',
    baseUrlPlaceholder: 'https://api.openai.com',
    apiKeyPlaceholder: 'sk-proj-... 或 sk-...',
    defaultPriority: 10,
    defaultWeight: 1,
    defaultEnabled: true,
    endpointHint: 'OpenAI 官方协议，支持 /v1/chat/completions 与 /v1/responses',
    matchHosts: ['api.openai.com'],
  },
  {
    id: 'gemini',
    label: 'Gemini',
    subtitle: 'Google Gemini 原生 GenerateContent 接口',
    monogram: 'GM',
    brandColor: '#4285f4',
    defaultName: 'gemini',
    namePlaceholder: '例如 gemini-studio',
    protocol: 'gemini',
    allowedProtocols: ['gemini'],
    protocolBadge: 'gemini',
    baseUrl: 'https://generativelanguage.googleapis.com',
    baseUrlPlaceholder: 'https://generativelanguage.googleapis.com',
    apiKeyPlaceholder: 'AIzaSy...',
    defaultPriority: 10,
    defaultWeight: 1,
    defaultEnabled: true,
    endpointHint: 'Google Gemini 原生协议（x-goog-api-key），自动转发 /v1beta/models/{model}:generateContent',
    matchHosts: ['generativelanguage.googleapis.com'],
  },
  {
    id: 'claude',
    label: 'Claude',
    subtitle: 'Anthropic Messages 原生',
    monogram: 'CL',
    brandColor: '#d97757',
    defaultName: 'claude',
    namePlaceholder: '例如 anthropic-official',
    protocol: 'anthropic',
    allowedProtocols: ['anthropic'],
    protocolBadge: 'anthropic',
    baseUrl: 'https://api.anthropic.com',
    baseUrlPlaceholder: 'https://api.anthropic.com',
    apiKeyPlaceholder: 'sk-ant-api03-...',
    defaultPriority: 10,
    defaultWeight: 1,
    defaultEnabled: true,
    endpointHint: 'Anthropic 原生协议，转发 /v1/messages 并透传 Prompt Cache',
    matchHosts: ['api.anthropic.com'],
  },
  {
    id: 'deepseek',
    label: 'DeepSeek',
    subtitle: 'DeepSeek 标准协议 · 缓存与推理适配',
    monogram: 'DS',
    brandColor: '#4d6bfe',
    defaultName: 'deepseek',
    namePlaceholder: '例如 deepseek-direct',
    protocol: 'deepseek',
    allowedProtocols: ['deepseek'],
    protocolBadge: 'deepseek',
    baseUrl: 'https://api.deepseek.com',
    baseUrlPlaceholder: 'https://api.deepseek.com',
    apiKeyPlaceholder: 'sk-...',
    defaultPriority: 10,
    defaultWeight: 1,
    defaultEnabled: true,
    endpointHint: 'DeepSeek 标准协议，转发 /chat/completions 并精准解析缓存命中与 reasoning_content',
    matchHosts: ['api.deepseek.com'],
  },
  {
    id: 'glm',
    label: 'GLM 智谱',
    subtitle: '智谱 BigModel v4 原生协议',
    monogram: 'GL',
    brandColor: '#0284c7',
    defaultName: 'glm',
    namePlaceholder: '例如 zhipu-glm',
    protocol: 'glm',
    allowedProtocols: ['glm'],
    protocolBadge: 'glm',
    baseUrl: 'https://open.bigmodel.cn/api/paas/v4',
    baseUrlPlaceholder: 'https://open.bigmodel.cn/api/paas/v4',
    apiKeyPlaceholder: '智谱 API Key（id.secret）',
    defaultPriority: 10,
    defaultWeight: 1,
    defaultEnabled: true,
    endpointHint: '智谱 BigModel v4 原生协议，直接转发 /chat/completions（不会多拼 /v1）',
    matchHosts: ['open.bigmodel.cn', 'api.z.ai'],
  },
  {
    id: 'kimi',
    label: 'Kimi',
    subtitle: '月之暗面 · 思考内容与缓存适配',
    monogram: 'KM',
    brandColor: '#0d9488',
    defaultName: 'kimi',
    namePlaceholder: '例如 kimi-primary',
    protocol: 'kimi',
    allowedProtocols: ['kimi'],
    protocolBadge: 'kimi',
    baseUrl: 'https://api.moonshot.cn/v1',
    baseUrlPlaceholder: 'https://api.moonshot.cn/v1',
    apiKeyPlaceholder: 'sk-...（国内站与国际站的 Key 不通用）',
    defaultPriority: 10,
    defaultWeight: 1,
    defaultEnabled: true,
    endpointHint: '国际站请把地址改为 https://api.moonshot.ai/v1',
    matchHosts: ['api.moonshot.cn', 'api.moonshot.ai'],
  },
  {
    id: 'qwen',
    label: '通义千问',
    subtitle: '阿里云百炼 · OpenAI 兼容接口',
    monogram: 'QW',
    brandColor: '#615ced',
    defaultName: 'qwen',
    namePlaceholder: '例如 qwen-primary',
    protocol: 'qwen',
    allowedProtocols: ['qwen'],
    protocolBadge: 'qwen',
    baseUrl: 'https://dashscope.aliyuncs.com/compatible-mode/v1',
    baseUrlPlaceholder: 'https://dashscope.aliyuncs.com/compatible-mode/v1',
    apiKeyPlaceholder: 'sk-...',
    defaultPriority: 10,
    defaultWeight: 1,
    defaultEnabled: true,
    endpointHint: '新加坡站请把域名改为 dashscope-intl.aliyuncs.com，也可填业务空间专属域名',
    matchHosts: ['dashscope.aliyuncs.com', 'dashscope-intl.aliyuncs.com', 'maas.aliyuncs.com'],
  },
  {
    id: 'openrouter',
    label: 'OpenRouter',
    subtitle: '一个 Key 用各家模型 · 三种协议原样直通',
    monogram: 'OR',
    brandColor: '#6467f2',
    defaultName: 'openrouter',
    namePlaceholder: '例如 openrouter-primary',
    protocol: 'openrouter',
    allowedProtocols: ['openrouter'],
    protocolBadge: 'openrouter',
    baseUrl: 'https://openrouter.ai/api/v1',
    baseUrlPlaceholder: 'https://openrouter.ai/api/v1',
    apiKeyPlaceholder: 'sk-or-v1-...',
    defaultPriority: 10,
    defaultWeight: 1,
    defaultEnabled: true,
    endpointHint: 'Chat、Responses、Messages 与决策接口都原样转发，缓存标记与思考签名不丢失',
    matchHosts: ['openrouter.ai'],
  },
  {
    id: 'typesafe',
    label: 'Jev',
    subtitle: 'TypeSafe 决策模型 · 只返回判断与概率',
    monogram: 'JV',
    brandColor: '#b45309',
    defaultName: 'typesafe',
    namePlaceholder: '例如 typesafe-primary',
    protocol: 'typesafe',
    allowedProtocols: ['typesafe'],
    protocolBadge: 'typesafe',
    baseUrl: 'https://api.typesafe.ai',
    baseUrlPlaceholder: 'https://api.typesafe.ai',
    apiKeyPlaceholder: 'TypeSafe API Key',
    defaultPriority: 10,
    defaultWeight: 1,
    defaultEnabled: true,
    endpointHint: '只提供决策接口，客户端请调用 /v1/decisions；模型列表只含别名，固定版本请手动填 jev-1.16.0',
    matchHosts: ['typesafe.ai'],
  },
  {
    id: 'custom',
    label: '自定义',
    subtitle: '中转站 / vLLM / Ollama / Bedrock',
    monogram: '++',
    brandColor: '#64748b',
    defaultName: '',
    namePlaceholder: '例如 my-relay 或 local-vllm',
    protocol: 'openai',
    allowedProtocols: ALL_PROTOCOLS,
    protocolBadge: '通用',
    baseUrl: '',
    baseUrlPlaceholder: 'https://api.example.com（按所选协议自动补全路径）',
    apiKeyPlaceholder: '上游账号的 API Key',
    defaultPriority: 10,
    defaultWeight: 1,
    defaultEnabled: true,
    endpointHint: `可自由任选 ${SUPPORTED_UPSTREAM_SUMMARY} 协议，并自动避免版本路径重复`,
    matchHosts: [],
  },
] as const

export function getChannelTemplate(id: ChannelTemplateId): ChannelTemplate {
  return CHANNEL_TEMPLATES.find((t) => t.id === id) ?? CHANNEL_TEMPLATES[CHANNEL_TEMPLATES.length - 1]
}

/** 是否为具名厂商模板（非「自定义」）；具名厂商模板仅允许选择该厂商所属协议。 */
export function isNamedChannelTemplate(id: ChannelTemplateId): boolean {
  return id !== 'custom'
}

/** 指定协议是否在当前模板允许范围内。 */
export function isProtocolAllowedInTemplate(protocol: ChannelProtocol, tpl: ChannelTemplate): boolean {
  return tpl.allowedProtocols.includes(protocol)
}

/** 单协议严格锁定模板（除 OpenAI 与自定义以外的厂商）。 */
export function isSingleProtocolTemplate(tpl: ChannelTemplate): boolean {
  return tpl.id !== 'custom' && tpl.allowedProtocols.length === 1
}

/** 同厂商多协议模板（如 OpenAI：仅解锁 Chat Completions 与 Responses API，其余厂商协议锁定）。 */
export function isMultiProtocolTemplate(tpl: ChannelTemplate): boolean {
  return tpl.id !== 'custom' && tpl.allowedProtocols.length > 1
}

function normalizeBaseUrlForMatch(url: string): string {
  return url.trim().replace(/\/+$/, '').toLowerCase()
}

/** 判断地址是否为空或等于任一具名厂商模板的默认 Base URL。 */
export function isTemplateDefaultBaseUrl(baseUrl: string): boolean {
  const normalized = normalizeBaseUrlForMatch(baseUrl)
  if (!normalized) return true
  return CHANNEL_TEMPLATES.some(
    (tpl) => tpl.id !== 'custom' && normalizeBaseUrlForMatch(tpl.baseUrl) === normalized,
  )
}

/** 解析代理 URL 提取安全摘要（仅含协议与 host:port，绝不暴露用户名/密码）。 */
export function parseProxySummary(
  proxyUrl: string | null | undefined,
): { scheme: string; hostPort: string } | null {
  const raw = (proxyUrl ?? '').trim()
  if (!raw) return null
  const match = raw.match(/^(https?|socks5h?):\/\/(?:[^/@\s]+@)?(\[[^\]]+]|[^/:\s]+):(\d{1,5})\/?$/i)
  if (!match) return null
  const port = Number(match[3])
  if (!Number.isInteger(port) || port < 1 || port > 65535) return null
  return { scheme: match[1].toLowerCase(), hostPort: `${match[2]}:${port}` }
}

/** 返回仅含 host:port 的安全短标签文本（用于表格与策略摘要）；非标准格式时去除凭据段兜底展示。 */
export function formatProxyHostPort(proxyUrl: string | null | undefined): string {
  const parsed = parseProxySummary(proxyUrl)
  if (parsed) return parsed.hostPort
  const raw = (proxyUrl ?? '').trim()
  if (!raw) return ''
  return raw.replace(/^[a-z0-9+.-]+:\/\/(?:[^/@\s]+@)?/i, '').replace(/\/+$/, '')
}

/** 校验代理 URL 格式（空值合法表示直连），非法时返回清晰中文提示。 */
export function validateProxyUrl(proxyUrl: string | null | undefined): string | null {
  const raw = (proxyUrl ?? '').trim()
  if (!raw) return null
  if (/[\s\x00-\x1f\x7f]/.test(raw)) {
    return '代理地址不能包含空格或控制字符'
  }
  const schemeMatch = raw.match(/^([a-z0-9+.-]+):\/\//i)
  if (!schemeMatch) {
    return '请以 http://、https://、socks5:// 或 socks5h:// 开头（如 http://127.0.0.1:7890）'
  }
  const scheme = schemeMatch[1].toLowerCase()
  if (!['http', 'https', 'socks5', 'socks5h'].includes(scheme)) {
    return `不支持的代理协议 "${schemeMatch[1]}"，仅支持 http://、https://、socks5://、socks5h://`
  }
  const rest = raw.slice(schemeMatch[0].length)
  if (/[?#]/.test(rest) || rest.replace(/\/$/, '').includes('/')) {
    return '代理地址不应包含路径、查询参数或锚点'
  }
  const authority = rest.replace(/\/$/, '')
  const atIdx = authority.lastIndexOf('@')
  let hostPort = authority
  if (atIdx >= 0) {
    const userInfo = authority.slice(0, atIdx)
    hostPort = authority.slice(atIdx + 1)
    if (!userInfo) return '代理认证信息不能为空，无认证请去掉 @ 符号'
    const colonIdx = userInfo.indexOf(':')
    if (colonIdx === 0) return '代理认证缺少用户名'
    if (colonIdx > 0 && colonIdx === userInfo.length - 1) return '代理认证密码不能为空，无密码请省略冒号'
  }
  const hpMatch = hostPort.match(/^(\[[^\]]+]|[^:\s]+)(?::(\d+))?$/)
  if (!hpMatch || !hpMatch[1]) {
    return '代理地址缺少有效主机名（host）'
  }
  if (!hpMatch[2]) {
    return '代理地址缺少端口号，请填写 1-65535 范围内的端口'
  }
  const port = Number(hpMatch[2])
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    return '代理端口必须在 1-65535 之间'
  }
  return null
}

/** 根据已有渠道的 baseUrl 与协议同时匹配最合适的具名厂商模板；任一不匹配则归为「自定义」。 */
export function detectTemplateForChannel(baseUrl: string, protocol: ChannelProtocol): ChannelTemplateId {
  const trimmed = baseUrl.trim()
  if (!trimmed) return 'custom'
  try {
    const parsed = new URL(trimmed)
    if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return 'custom'
    const host = parsed.hostname.toLowerCase()
    for (const tpl of CHANNEL_TEMPLATES) {
      if (tpl.id === 'custom') continue
      if (!tpl.allowedProtocols.includes(protocol)) continue
      if (tpl.matchHosts.some((h) => host === h || host.endsWith('.' + h))) {
        return tpl.id
      }
    }
  } catch {
    // baseUrl 非标准 URL 时归入自定义
  }
  return 'custom'
}

/** 生成不与现有渠道重名的推荐名称：openai → openai-2 → openai-3。 */
export function suggestUniqueChannelName(baseName: string, existingNames: readonly string[]): string {
  const clean = baseName.trim()
  if (!clean) return ''
  const taken = new Set(existingNames.map((n) => n.trim().toLowerCase()))
  if (!taken.has(clean.toLowerCase())) return clean
  for (let i = 2; i < 1000; i++) {
    const candidate = `${clean}-${i}`
    if (!taken.has(candidate.toLowerCase())) return candidate
  }
  return `${clean}-${Date.now()}`
}
