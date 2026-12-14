import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import BrandLogo from '../BrandLogo.vue'
import Money from '../Money.vue'
import SegmentedControl from '../SegmentedControl.vue'
import StatusBadge from '../StatusBadge.vue'
import { attemptStatusBadge, statusKind } from '../status'

describe('status helpers', () => {
  it('maps HTTP and special attempt statuses to semantic badges', () => {
    expect(statusKind(200)).toBe('ok')
    expect(statusKind(429)).toBe('warn')
    expect(statusKind(402)).toBe('warn')
    expect(statusKind(502)).toBe('err')
    expect(statusKind(null)).toBe('err')

    expect(attemptStatusBadge(-1)).toEqual({ kind: 'skip', label: '熔断跳过' })
    expect(attemptStatusBadge(0)).toEqual({ kind: 'err', label: '连接失败' })
    expect(attemptStatusBadge(200, true)).toEqual({ kind: 'ok', label: '200 成功' })
    expect(attemptStatusBadge(429, true)).toEqual({ kind: 'warn', label: '429 限流' })
    expect(attemptStatusBadge(500, false)).toEqual({ kind: 'err', label: '500' })
  })
})

describe('Money.vue', () => {
  it('renders 6 decimal places split into head and dim tail with sign handling', () => {
    const pos = mount(Money, { props: { value: 12.345678, strong: true } })
    expect(pos.text()).toBe('$12.345678')
    expect(pos.find('.tail').text()).toBe('678')
    expect(pos.find('.money').classes()).toContain('strong')

    const neg = mount(Money, { props: { value: -0.5 } })
    expect(neg.text()).toBe('-$0.500000')
    expect(neg.find('.tail').text()).toBe('000')
  })
})

describe('StatusBadge.vue', () => {
  it('renders dot indicator for regular kinds and skip icon for skip kind', () => {
    const ok = mount(StatusBadge, { props: { kind: 'ok', label: '正常' } })
    expect(ok.classes()).toContain('ok')
    expect(ok.find('.dot').exists()).toBe(true)
    expect(ok.text()).toBe('正常')

    const skip = mount(StatusBadge, { props: { kind: 'skip', label: '熔断跳过', size: 'md' } })
    expect(skip.classes()).toContain('skip')
    expect(skip.classes()).toContain('md')
    expect(skip.find('.dot').exists()).toBe(false)
    expect(skip.find('svg').exists()).toBe(true)
  })
})

describe('SegmentedControl.vue', () => {
  const options = [
    { value: 'openai', label: 'OpenAI Chat' },
    { value: 'openai_responses', label: 'Responses', disabled: true },
    { value: 'anthropic', label: 'Anthropic' },
  ] as const

  it('emits selection on click, skips disabled options, and supports keyboard navigation', async () => {
    const wrapper = mount(SegmentedControl, {
      props: {
        modelValue: 'openai',
        options,
        ariaLabel: '入口协议',
      },
    })

    const radios = wrapper.findAll('button[role="radio"]')
    expect(radios).toHaveLength(3)
    expect(radios[0].attributes('aria-checked')).toBe('true')
    expect(radios[1].attributes('disabled')).toBeDefined()

    // 点击禁用项不触发变更
    await radios[1].trigger('click')
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()

    // 点击可用项触发 update:modelValue 和 change
    await radios[2].trigger('click')
    expect(wrapper.emitted('update:modelValue')).toEqual([['anthropic']])
    expect(wrapper.emitted('change')).toEqual([['anthropic']])

    // 键盘右键自动跳过禁用项，直接切到 anthropic
    await radios[0].trigger('keydown', { key: 'ArrowRight' })
    expect(wrapper.emitted('update:modelValue')).toEqual([['anthropic'], ['anthropic']])
  })
})

describe('BrandLogo.vue', () => {
  it('renders convergent gateway SVG with proportional default and custom radii', () => {
    const def = mount(BrandLogo)
    expect(def.attributes('aria-hidden')).toBe('true')
    expect(def.attributes('style')).toContain('width: 32px')
    expect(def.attributes('style')).toContain('height: 32px')
    expect(def.attributes('style')).toContain('border-radius: 8px')
    expect(def.find('svg').attributes('viewBox')).toBe('0 0 32 32')
    expect(def.find('circle[fill="var(--brand-accent)"]').exists()).toBe(true)

    const lg = mount(BrandLogo, { props: { size: 44 } })
    expect(lg.attributes('style')).toContain('width: 44px')
    expect(lg.attributes('style')).toContain('border-radius: 12px')

    const custom = mount(BrandLogo, { props: { size: 24, radius: 4 } })
    expect(custom.attributes('style')).toContain('width: 24px')
    expect(custom.attributes('style')).toContain('border-radius: 4px')
  })
})
