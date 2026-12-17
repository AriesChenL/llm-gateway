import { describe, expect, it } from 'vitest'
import type { FallbackPolicy, Model } from '../../api'
import {
  defaultFallbackTriggers,
  fallbackReasonLabel,
  hasActiveFallbackPolicy,
  hasCrossModelStep,
  summarizeTriggers,
  validateFallbackPolicyDraft,
} from '../fallback'

const sampleModels: Model[] = [
  {
    name: 'claude-opus',
    inputPrice: 15,
    outputPrice: 75,
    cacheReadPrice: 1.5,
    cacheWritePrice: 18.75,
    aliases: [],
    deployments: [{ channelId: 1, channelName: 'ch-a', upstreamModel: 'opus', enabled: true }],
  },
  {
    name: 'gpt-5',
    inputPrice: 5,
    outputPrice: 15,
    cacheReadPrice: 0.5,
    cacheWritePrice: 0,
    aliases: [],
    deployments: [{ channelId: 2, channelName: 'ch-b', upstreamModel: 'gpt-5', enabled: true }],
  },
]

describe('fallback helpers', () => {
  it('maps fallback reasons to Chinese labels', () => {
    expect(fallbackReasonLabel('budget_fallback')).toBe('预算降级')
    expect(fallbackReasonLabel('empty_response_fallback')).toBe('空响应降级')
    expect(fallbackReasonLabel('refusal_fallback')).toBe('拒答降级')
    expect(fallbackReasonLabel('custom_fallback')).toBe('自定义降级')
    expect(fallbackReasonLabel('model_fallback')).toBe('模型降级')
    expect(fallbackReasonLabel(null)).toBe('模型降级')
  })

  it('summarizes triggers accurately', () => {
    expect(summarizeTriggers(defaultFallbackTriggers()).map((b) => b.label)).toEqual(['全局故障转移'])
    expect(
      summarizeTriggers({
        errorMode: 'default',
        errorTypes: ['client_error'],
        onEmptyResponse: true,
        onRefusal: true,
        refusalKeywords: ['I cannot', '无法满足'],
      }).map((b) => b.label),
    ).toEqual(['全局故障转移', '含 4xx 降级', '空响应降级', '拒答降级 (+2词)'])

    expect(
      summarizeTriggers({
        errorMode: 'custom',
        errorTypes: ['rate_limit', 'timeout'],
        onEmptyResponse: false,
        onRefusal: false,
        refusalKeywords: [],
      }).map((b) => b.label),
    ).toEqual(['指定错误 (2)'])
  })

  it('validates mixed fallback policy drafts', () => {
    const validPolicy: FallbackPolicy = {
      enabled: true,
      defaultTriggers: {
        errorMode: 'default',
        errorTypes: [],
        onEmptyResponse: true,
        onRefusal: true,
        refusalKeywords: ['无法满足'],
      },
      steps: [
        { model: 'claude-opus', channelId: 1, ignoreBreaker: false, triggers: null },
        { model: 'gpt-5', channelId: null, ignoreBreaker: true, triggers: null },
      ],
    }

    expect(hasActiveFallbackPolicy(validPolicy)).toBe(true)
    expect(hasCrossModelStep(validPolicy, 'claude-opus')).toBe(true)
    expect(validateFallbackPolicyDraft(validPolicy, sampleModels)).toBeNull()

    // 渠道未部署该模型
    expect(
      validateFallbackPolicyDraft(
        { ...validPolicy, steps: [{ model: 'gpt-5', channelId: 1, ignoreBreaker: false, triggers: null }] },
        sampleModels,
      ),
    ).toContain('未部署模型')

    // 重复步骤
    expect(
      validateFallbackPolicyDraft(
        {
          ...validPolicy,
          steps: [
            { model: 'claude-opus', channelId: 1, ignoreBreaker: false, triggers: null },
            { model: 'claude-opus', channelId: 1, ignoreBreaker: true, triggers: null },
          ],
        },
        sampleModels,
      ),
    ).toContain('重复')

    // 启用但无步骤
    expect(validateFallbackPolicyDraft({ ...validPolicy, steps: [] }, sampleModels)).toContain('至少需要配置 1 个步骤')

    // 自定义错误模式无任何条件
    expect(
      validateFallbackPolicyDraft(
        {
          ...validPolicy,
          defaultTriggers: {
            errorMode: 'custom',
            errorTypes: [],
            onEmptyResponse: false,
            onRefusal: false,
            refusalKeywords: [],
          },
        },
        sampleModels,
      ),
    ).toContain('至少需要勾选')
  })
})
