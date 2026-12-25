/**
 * 前端协议与厂商元数据单一事实来源（Single Source of Truth）。
 *
 * 与后端 Protocol / ProtocolAdapter / RelayController 严格对齐：
 * 新增上游协议时仅需在此注册 1 条元数据，渠道表格徽章、表单协议选项、端点预览、
 * 接入指南、Playground 与熔断说明均自动联动，不再散落硬编码映射与 switch。
 */

export type Protocol = 'openai' | 'openai_responses' | 'anthropic' | 'gemini' | 'deepseek' | 'glm'
  | 'kimi' | 'qwen' | 'openrouter' | 'typesafe'

export type IngressProtocolId = 'openai' | 'openai_responses' | 'anthropic'

export interface ProtocolBadgeTone {
  color: string
  bg: string
  border: string
  darkColor: string
  darkBg: string
  darkBorder: string
}

export interface IngressProtocolMeta {
  method: 'POST'
  authHeader: string
  authNote: string
  useCase: string
}

export interface ProtocolMeta {
  id: Protocol
  /** 协议选择按钮与表单展示名 */
  label: string
  /** 下拉标签等紧凑位置的短名 */
  shortLabel: string
  /** 渠道表协议徽章文本（与既有 UI 保持一致） */
  badgeLabel: string
  /** 观测面板与文案中的中文友好展示名 */
  displayName: string
  /** 作为对外入口协议时的正式名称 */
  ingressLabel?: string
  /** 协议默认上游/入口路径 */
  endpointPath: string
  /** 是否对外暴露标准入口（/v1/* 与 Playground 入口协议） */
  supportsIngress: boolean
  /** 入口协议接入指南元数据 */
  ingress?: IngressProtocolMeta
  /** 渠道列表徽章明暗两套主题配色 */
  badgeTone: ProtocolBadgeTone
}

export const PROTOCOL_LIST: readonly ProtocolMeta[] = [
  {
    id: 'openai',
    label: 'OpenAI Chat',
    shortLabel: 'OpenAI',
    badgeLabel: 'openai',
    displayName: 'OpenAI Chat',
    ingressLabel: 'OpenAI Chat',
    endpointPath: '/v1/chat/completions',
    supportsIngress: true,
    ingress: {
      method: 'POST',
      authHeader: 'Authorization: Bearer <KEY>',
      authNote: '仅支持 Bearer 鉴权',
      useCase: '通用 SDK、Cursor / Cherry Studio 等主流客户端',
    },
    badgeTone: {
      color: '#0B7461',
      bg: 'rgba(16, 163, 127, 0.1)',
      border: 'rgba(16, 163, 127, 0.28)',
      darkColor: '#34d399',
      darkBg: 'rgba(16, 185, 129, 0.15)',
      darkBorder: 'rgba(52, 211, 153, 0.32)',
    },
  },
  {
    id: 'openai_responses',
    label: 'OpenAI Responses',
    shortLabel: 'Responses',
    badgeLabel: 'openai-responses',
    displayName: 'OpenAI Responses',
    ingressLabel: 'OpenAI Responses',
    endpointPath: '/v1/responses',
    supportsIngress: true,
    ingress: {
      method: 'POST',
      authHeader: 'Authorization: Bearer <KEY>',
      authNote: '仅支持 Bearer 鉴权',
      useCase: 'Codex CLI、新版 OpenAI Agent 与工具调用',
    },
    badgeTone: {
      color: '#0f766e',
      bg: 'rgba(13, 148, 136, 0.11)',
      border: 'rgba(13, 148, 136, 0.3)',
      darkColor: '#2dd4bf',
      darkBg: 'rgba(20, 184, 166, 0.16)',
      darkBorder: 'rgba(45, 212, 191, 0.34)',
    },
  },
  {
    id: 'anthropic',
    label: 'Anthropic',
    shortLabel: 'Anthropic',
    badgeLabel: 'anthropic',
    displayName: 'Anthropic',
    ingressLabel: 'Anthropic Messages',
    endpointPath: '/v1/messages',
    supportsIngress: true,
    ingress: {
      method: 'POST',
      authHeader: 'x-api-key: <KEY>',
      authNote: '兼容 Authorization: Bearer；anthropic-version 可选（默认 2023-06-01）',
      useCase: 'Claude Code、Anthropic 官方 SDK 与原生缓存透传',
    },
    badgeTone: {
      color: '#A8441F',
      bg: 'rgba(217, 119, 87, 0.11)',
      border: 'rgba(217, 119, 87, 0.3)',
      darkColor: '#f59e7a',
      darkBg: 'rgba(217, 119, 87, 0.17)',
      darkBorder: 'rgba(245, 158, 122, 0.34)',
    },
  },
  {
    id: 'gemini',
    label: 'Gemini',
    shortLabel: 'Gemini',
    badgeLabel: 'gemini',
    displayName: 'Gemini',
    endpointPath: '/v1beta/models/{model}:generateContent',
    supportsIngress: false,
    badgeTone: {
      color: '#1a65d6',
      bg: 'rgba(66, 133, 244, 0.1)',
      border: 'rgba(66, 133, 244, 0.28)',
      darkColor: '#6aa6ff',
      darkBg: 'rgba(66, 133, 244, 0.16)',
      darkBorder: 'rgba(106, 166, 255, 0.34)',
    },
  },
  {
    id: 'deepseek',
    label: 'DeepSeek',
    shortLabel: 'DeepSeek',
    badgeLabel: 'deepseek',
    displayName: 'DeepSeek',
    endpointPath: '/chat/completions',
    supportsIngress: false,
    badgeTone: {
      color: '#4355e8',
      bg: 'rgba(77, 107, 254, 0.1)',
      border: 'rgba(77, 107, 254, 0.28)',
      darkColor: '#8fa2ff',
      darkBg: 'rgba(77, 107, 254, 0.16)',
      darkBorder: 'rgba(143, 162, 255, 0.34)',
    },
  },
  {
    id: 'glm',
    label: 'GLM',
    shortLabel: 'GLM',
    badgeLabel: 'glm',
    displayName: '智谱 GLM',
    endpointPath: '/chat/completions',
    supportsIngress: false,
    badgeTone: {
      color: '#0369a1',
      bg: 'rgba(2, 132, 199, 0.1)',
      border: 'rgba(2, 132, 199, 0.28)',
      darkColor: '#38bdf8',
      darkBg: 'rgba(14, 165, 233, 0.15)',
      darkBorder: 'rgba(56, 189, 248, 0.32)',
    },
  },
  {
    id: 'kimi',
    label: 'Kimi',
    shortLabel: 'Kimi',
    badgeLabel: 'kimi',
    displayName: 'Kimi',
    endpointPath: '/v1/chat/completions',
    supportsIngress: false,
    badgeTone: {
      color: '#374151',
      bg: 'rgba(55, 65, 81, 0.1)',
      border: 'rgba(55, 65, 81, 0.28)',
      darkColor: '#cbd5e1',
      darkBg: 'rgba(203, 213, 225, 0.15)',
      darkBorder: 'rgba(203, 213, 225, 0.32)',
    },
  },
  {
    id: 'qwen',
    label: '通义千问',
    shortLabel: '通义千问',
    badgeLabel: 'qwen',
    displayName: '通义千问',
    endpointPath: '/v1/chat/completions',
    supportsIngress: false,
    badgeTone: {
      color: '#5b4fe0',
      bg: 'rgba(97, 92, 237, 0.1)',
      border: 'rgba(97, 92, 237, 0.28)',
      darkColor: '#a5a0ff',
      darkBg: 'rgba(165, 160, 255, 0.15)',
      darkBorder: 'rgba(165, 160, 255, 0.32)',
    },
  },
  {
    id: 'openrouter',
    label: 'OpenRouter',
    shortLabel: 'OpenRouter',
    badgeLabel: 'openrouter',
    displayName: 'OpenRouter',
    endpointPath: '/v1/chat/completions',
    supportsIngress: false,
    badgeTone: {
      color: '#4f46e5',
      bg: 'rgba(100, 103, 242, 0.1)',
      border: 'rgba(100, 103, 242, 0.28)',
      darkColor: '#a5b4fc',
      darkBg: 'rgba(165, 180, 252, 0.15)',
      darkBorder: 'rgba(165, 180, 252, 0.32)',
    },
  },
  {
    id: 'typesafe',
    label: 'TypeSafe Jev',
    shortLabel: 'TypeSafe Jev',
    badgeLabel: 'typesafe',
    displayName: 'TypeSafe Jev',
    endpointPath: '/v1/systemone',
    supportsIngress: false,
    badgeTone: {
      color: '#b45309',
      bg: 'rgba(180, 83, 9, 0.1)',
      border: 'rgba(180, 83, 9, 0.28)',
      darkColor: '#fbbf24',
      darkBg: 'rgba(251, 191, 36, 0.15)',
      darkBorder: 'rgba(251, 191, 36, 0.32)',
    },
  },
] as const

export const ALL_PROTOCOLS: readonly Protocol[] = PROTOCOL_LIST.map((p) => p.id)

export const PROTOCOL_REGISTRY: Readonly<Record<Protocol, ProtocolMeta>> = Object.freeze(
  Object.fromEntries(PROTOCOL_LIST.map((p) => [p.id, p])) as Record<Protocol, ProtocolMeta>,
)

export interface ProtocolOption {
  value: Protocol
  label: string
  endpointPath: string
}

export const PROTOCOL_OPTIONS: readonly ProtocolOption[] = PROTOCOL_LIST.map((p) => ({
  value: p.id,
  label: p.label,
  endpointPath: p.endpointPath,
}))

export interface IngressProtocolOption {
  id: IngressProtocolId
  value: IngressProtocolId
  label: string
  method: 'POST'
  path: string
  endpoint: string
  authHeader: string
  authNote: string
  useCase: string
}

export const INGRESS_PROTOCOL_OPTIONS: readonly IngressProtocolOption[] = PROTOCOL_LIST
  .filter((p): p is ProtocolMeta & { id: IngressProtocolId; ingress: IngressProtocolMeta } =>
    p.supportsIngress && p.ingress != null,
  )
  .map((p) => ({
    id: p.id,
    value: p.id,
    label: p.ingressLabel ?? p.label,
    method: p.ingress.method,
    path: p.endpointPath,
    endpoint: p.endpointPath,
    authHeader: p.ingress.authHeader,
    authNote: p.ingress.authNote,
    useCase: p.ingress.useCase,
  }))

export const SUPPORTED_UPSTREAM_SUMMARY = PROTOCOL_LIST.map((p) => p.label).join(' / ')
export const QUOTA_RULE_VENDOR_SUMMARY = 'OpenAI、Anthropic、Gemini、DeepSeek、GLM、Kimi、通义千问、OpenRouter'

/** 非渠道级协议、但会在 Trace / 接入指南中出现的独立入口操作元数据（如 /v1/embeddings）。 */
const EXTRA_PROTOCOL_META: Readonly<Record<string, Omit<ProtocolMeta, 'id'> & { id: string }>> = Object.freeze({
  openai_embeddings: {
    id: 'openai_embeddings',
    label: 'OpenAI Embeddings',
    shortLabel: 'Embeddings',
    badgeLabel: 'embeddings',
    displayName: 'OpenAI Embeddings',
    ingressLabel: 'OpenAI Embeddings',
    endpointPath: '/v1/embeddings',
    supportsIngress: true,
    ingress: {
      method: 'POST',
      authHeader: 'Authorization: Bearer <KEY>',
      authNote: 'Bearer 鉴权；透明适配 OpenAI / 兼容中转 / GLM 与 Gemini 原生向量端点',
      useCase: 'RAG 知识库检索、语义搜索、LangChain / LlamaIndex / Dify',
    },
    badgeTone: {
      color: '#6d28d9',
      bg: 'rgba(124, 58, 237, 0.1)',
      border: 'rgba(124, 58, 237, 0.28)',
      darkColor: '#a78bfa',
      darkBg: 'rgba(139, 92, 246, 0.16)',
      darkBorder: 'rgba(167, 139, 250, 0.34)',
    },
  },
  decisions: {
    id: 'decisions',
    label: '决策模型',
    shortLabel: '决策',
    badgeLabel: 'decisions',
    displayName: '决策模型',
    ingressLabel: '决策模型',
    endpointPath: '/v1/decisions',
    supportsIngress: true,
    ingress: {
      method: 'POST',
      authHeader: 'Authorization: Bearer <KEY>',
      authNote: 'Bearer 鉴权；TypeSafe SDK 使用的 /v1/systemone 同样可用',
      useCase: '分类、路由、审核、打分：直接拿到选项与概率，不用解析文本',
    },
    badgeTone: {
      color: '#b45309',
      bg: 'rgba(180, 83, 9, 0.1)',
      border: 'rgba(180, 83, 9, 0.28)',
      darkColor: '#fbbf24',
      darkBg: 'rgba(251, 191, 36, 0.15)',
      darkBorder: 'rgba(251, 191, 36, 0.32)',
    },
  },
})

export function getProtocolMeta(protocol: string | null | undefined): (Omit<ProtocolMeta, 'id'> & { id: string }) | null {
  if (!protocol) return null
  return (PROTOCOL_REGISTRY as Record<string, ProtocolMeta | undefined>)[protocol]
    ?? EXTRA_PROTOCOL_META[protocol]
    ?? null
}

export function getProtocolLabel(protocol: string | null | undefined): string {
  return getProtocolMeta(protocol)?.label ?? (protocol ?? '-')
}

export function getProtocolShortLabel(protocol: string | null | undefined): string {
  return getProtocolMeta(protocol)?.shortLabel ?? (protocol ?? '-')
}

export function getProtocolBadgeLabel(protocol: string | null | undefined): string {
  return getProtocolMeta(protocol)?.badgeLabel ?? (protocol ?? '-')
}

export function getProtocolDisplayName(protocol: string | null | undefined): string {
  return getProtocolMeta(protocol)?.displayName ?? (protocol ?? '-')
}

export function getIngressProtocolLabel(protocol: IngressProtocolId | string | null | undefined): string {
  const meta = getProtocolMeta(protocol)
  return meta?.ingressLabel ?? meta?.label ?? (protocol ?? '-')
}

export function protocolBadgeStyle(protocol: string | null | undefined): Record<string, string> {
  const tone = getProtocolMeta(protocol)?.badgeTone
  if (!tone) return {}
  return {
    '--proto-color': tone.color,
    '--proto-bg': tone.bg,
    '--proto-border': tone.border,
    '--proto-dark-color': tone.darkColor,
    '--proto-dark-bg': tone.darkBg,
    '--proto-dark-border': tone.darkBorder,
  }
}

/** 与后端 UpstreamUrls.resolveUri 保持一致，用于在表单中实时预览最终上游请求地址（零 switch）。 */
const VERSIONED_OR_COMPAT_SUFFIX = /\/(v\d+[a-z0-9-]*|openai)$/i
const GEMINI_VERSION_SUFFIX = /\/(v1beta|v1)$/i

export function resolveEndpointPreview(baseUrl: string, protocol: Protocol): string {
  const normalizedBase = baseUrl.trim().replace(/\/+$/, '')
  if (!/^https?:\/\/[^/\s]+/.test(normalizedBase)) return ''
  let path = getProtocolMeta(protocol)?.endpointPath ?? '/v1/chat/completions'
  try {
    const pathname = new URL(normalizedBase).pathname.replace(/\/+$/, '')
    if (path.startsWith('/v1/') && pathname && VERSIONED_OR_COMPAT_SUFFIX.test(pathname)) {
      path = path.slice(3)
    } else if (path.startsWith('/v1beta/') && pathname && GEMINI_VERSION_SUFFIX.test(pathname)) {
      path = path.slice(7)
    }
  } catch {
    return ''
  }
  return normalizedBase + path
}
