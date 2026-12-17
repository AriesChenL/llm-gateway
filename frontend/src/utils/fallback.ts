import type { FallbackErrorType, FallbackPolicy, FallbackTriggers, Model } from '../api'

export interface ErrorTypeOption {
  code: FallbackErrorType
  label: string
  hint: string
}

export const FALLBACK_ERROR_TYPE_OPTIONS: readonly ErrorTypeOption[] = [
  { code: 'timeout', label: '超时', hint: '连接超时、响应超时或流式空闲超时' },
  { code: 'network', label: '网络 / 断流', hint: '连接被拒、DNS 失败或流式连接意外中断' },
  { code: 'rate_limit', label: '429 限流', hint: '上游返回 HTTP 429 频控或额度受限' },
  { code: 'server_error', label: '5xx 服务端错误', hint: '上游 500/502/503/504 等服务端异常' },
  { code: 'auth_error', label: '401/403 鉴权错误', hint: '上游 Key 失效、权限不足或账号封禁' },
  { code: 'client_error', label: '400/404/422 客户端错误', hint: '上游参数不兼容、模型下线或策略拦截 4xx' },
  { code: 'breaker_rule', label: '自定义熔断规则', hint: '命中后台「熔断策略」中配置的关键词/状态码规则' },
]

export const PRESET_REFUSAL_KEYWORDS: readonly string[] = [
  'I cannot',
  "I can't",
  "I'm sorry, I can't",
  "I'm sorry, but I cannot",
  'As an AI',
  '无法满足',
  '不能提供',
  '无法协助',
  '抱歉，我无法',
]

export const MAX_FALLBACK_STEPS = 16

export function defaultFallbackTriggers(): FallbackTriggers {
  return {
    errorMode: 'default',
    errorTypes: [],
    onEmptyResponse: false,
    onRefusal: false,
    refusalKeywords: [],
  }
}

export function cloneTriggers(triggers?: FallbackTriggers | null): FallbackTriggers {
  if (!triggers) return defaultFallbackTriggers()
  return {
    errorMode: triggers.errorMode === 'custom' ? 'custom' : 'default',
    errorTypes: [...(triggers.errorTypes ?? [])],
    onEmptyResponse: Boolean(triggers.onEmptyResponse),
    onRefusal: Boolean(triggers.onRefusal),
    refusalKeywords: [...(triggers.refusalKeywords ?? [])],
  }
}

export function hasActiveFallbackPolicy(policy?: FallbackPolicy | null): boolean {
  return Boolean(policy?.enabled && policy.steps && policy.steps.length > 0)
}

export function hasCrossModelStep(policy: FallbackPolicy | null | undefined, primaryModel: string): boolean {
  if (!policy?.steps?.length) return false
  return policy.steps.some((s) => s.model !== primaryModel)
}

export function fallbackReasonLabel(reason?: string | null): string {
  switch (reason) {
    case 'budget_fallback':
      return '预算降级'
    case 'empty_response_fallback':
      return '空响应降级'
    case 'refusal_fallback':
      return '拒答降级'
    case 'custom_fallback':
      return '自定义降级'
    default:
      return '模型降级'
  }
}

export interface TriggerBadge {
  label: string
  kind: 'default' | 'accent' | 'warn'
}

export function summarizeTriggers(triggers?: FallbackTriggers | null): TriggerBadge[] {
  if (!triggers) return [{ label: '全局故障转移', kind: 'default' }]
  const badges: TriggerBadge[] = []
  if (triggers.errorMode === 'custom') {
    const count = triggers.errorTypes?.length ?? 0
    badges.push({ label: count > 0 ? `指定错误 (${count})` : '仅响应内容触发', kind: 'accent' })
  } else {
    badges.push({ label: '全局故障转移', kind: 'default' })
    if (triggers.errorTypes?.includes('client_error')) {
      badges.push({ label: '含 4xx 降级', kind: 'accent' })
    }
  }
  if (triggers.onEmptyResponse) {
    badges.push({ label: '空响应降级', kind: 'warn' })
  }
  if (triggers.onRefusal) {
    const kwCount = triggers.refusalKeywords?.length ?? 0
    badges.push({ label: kwCount > 0 ? `拒答降级 (+${kwCount}词)` : '拒答降级', kind: 'warn' })
  }
  return badges
}

/** 前端提交前校验，与后端 FallbackPolicyValidator 口径保持一致。 */
export function validateFallbackPolicyDraft(policy: FallbackPolicy, models: Model[]): string | null {
  if (policy.steps.length > MAX_FALLBACK_STEPS) {
    return `自定义降级路径最多支持 ${MAX_FALLBACK_STEPS} 个步骤`
  }
  if (policy.enabled && policy.steps.length === 0) {
    return '启用自定义降级路径时至少需要配置 1 个步骤'
  }
  const defaultErr = validateTriggers(policy.defaultTriggers, '默认触发条件')
  if (defaultErr) return defaultErr

  const modelMap = new Map(models.map((m) => [m.name, m]))
  const seen = new Set<string>()
  for (let i = 0; i < policy.steps.length; i++) {
    const step = policy.steps[i]
    const label = `第 ${i + 1} 步`
    if (!step.model?.trim()) return `${label}请选择目标模型`
    const targetModel = modelMap.get(step.model.trim())
    if (!targetModel) return `${label}引用的模型不在目录中：${step.model}`
    if (step.channelId != null) {
      const hasDeployment = targetModel.deployments.some((d) => d.channelId === step.channelId)
      if (!hasDeployment) return `${label}所选渠道未部署模型 ${step.model}`
    }
    const key = `${step.model.trim()}\n${step.channelId ?? '*'}`
    if (seen.has(key)) return `${label}与其他步骤重复（相同模型与渠道配置）`
    seen.add(key)

    if (step.triggers) {
      const stepErr = validateTriggers(step.triggers, `${label}触发条件`)
      if (stepErr) return stepErr
    }
  }
  return null
}

function validateTriggers(t: FallbackTriggers, label: string): string | null {
  if (t.errorMode === 'custom' && t.errorTypes.length === 0 && !t.onEmptyResponse && !t.onRefusal) {
    return `${label}在自定义错误模式下至少需要勾选一种错误或响应降级条件`
  }
  if (t.refusalKeywords.length > 32) {
    return `${label}的拒答关键词最多支持 32 条`
  }
  return null
}
