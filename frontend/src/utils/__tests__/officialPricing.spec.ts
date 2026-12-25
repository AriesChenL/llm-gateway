import { describe, expect, it } from 'vitest'
import type { Model, OfficialModelPrice } from '../../api'
import { getOfficialModelStatus, matchOfficialModel } from '../officialPricing'

const SAMPLE_CATALOG: OfficialModelPrice[] = [
  {
    provider: 'openai',
    providerLabel: 'OpenAI',
    name: 'gpt-4o',
    openrouterId: 'openai/gpt-4o',
    contextLength: 128_000,
    aliases: [],
    inputPrice: 2.5,
    outputPrice: 10,
    cacheReadPrice: 1.25,
    cacheWritePrice: 0,
    pricingRules: null,
    popular: true,
    note: '',
  },
  {
    provider: 'anthropic',
    providerLabel: 'Anthropic',
    name: 'claude-sonnet-4-5',
    aliases: ['claude-sonnet-4.5'],
    inputPrice: 3,
    outputPrice: 15,
    cacheReadPrice: 0.3,
    cacheWritePrice: 3.75,
    pricingRules: null,
    popular: true,
    note: '',
  },
  {
    provider: 'google',
    providerLabel: 'Google',
    name: 'gemini-2.5-pro',
    aliases: [],
    inputPrice: 1.25,
    outputPrice: 10,
    cacheReadPrice: 0.125,
    cacheWritePrice: 0,
    pricingRules: {
      lengthTierMode: 'whole',
      lengthTiers: [
        { maxPromptTokens: 200_000, inputPrice: 1.25, outputPrice: 10, cacheReadPrice: 0.125, cacheWritePrice: 0 },
        { maxPromptTokens: null, inputPrice: 2.5, outputPrice: 15, cacheReadPrice: 0.25, cacheWritePrice: 0 },
      ],
    },
    popular: true,
    note: '',
  },
]

function makeModel(overrides: Partial<Model> & { name: string }): Model {
  return {
    inputPrice: null,
    outputPrice: null,
    cacheReadPrice: null,
    cacheWritePrice: null,
    pricingRules: null,
    aliases: [],
    deployments: [],
    ...overrides,
  }
}

describe('officialPricing utilities', () => {
  it('matches official models across exact names, aliases, vendor prefixes, and date snapshots', () => {
    expect(matchOfficialModel('gpt-4o', SAMPLE_CATALOG)?.name).toBe('gpt-4o')
    expect(matchOfficialModel('openai/gpt-4o-2024-11-20', SAMPLE_CATALOG)?.name).toBe('gpt-4o')
    expect(matchOfficialModel('claude-sonnet-4.5', SAMPLE_CATALOG)?.name).toBe('claude-sonnet-4-5')
    expect(matchOfficialModel('anthropic/claude-sonnet-4-5-20250929', SAMPLE_CATALOG)?.name).toBe('claude-sonnet-4-5')
    expect(matchOfficialModel('custom-internal-model', SAMPLE_CATALOG)).toBeNull()
    expect(matchOfficialModel('', SAMPLE_CATALOG)).toBeNull()
  })

  it('classifies catalog sync status accurately including advanced pricing rules', () => {
    const existing = new Map<string, Model>([
      ['gpt-4o', makeModel({ name: 'gpt-4o', inputPrice: 2.5, outputPrice: 10, cacheReadPrice: 1.25, cacheWritePrice: 0 })],
      ['claude-sonnet-4-5', makeModel({ name: 'claude-sonnet-4-5' })],
      ['gemini-2.5-pro', makeModel({ name: 'gemini-2.5-pro', inputPrice: 1.25, outputPrice: 10, cacheReadPrice: 0.125, cacheWritePrice: 0 })],
    ])

    expect(getOfficialModelStatus(SAMPLE_CATALOG[0], existing)).toBe('synced')
    expect(getOfficialModelStatus(SAMPLE_CATALOG[1], existing)).toBe('unpriced')
    // 基础 4 价一致但缺少官方长度阶梯，判定为 different
    expect(getOfficialModelStatus(SAMPLE_CATALOG[2], existing)).toBe('different')
    expect(getOfficialModelStatus(SAMPLE_CATALOG[0], new Map())).toBe('missing')
  })

  it('ignores a trailing .0 patch number', () => {
    const jev = { ...SAMPLE_CATALOG[0], name: 'jev-1.16', openrouterId: 'typesafe/jev-1.16' }
    expect(matchOfficialModel('jev-1.16.0', [jev])?.name).toBe('jev-1.16')
  })
})
