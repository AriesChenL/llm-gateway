import { mount } from '@vue/test-utils'
import { describe, expect, it, vi } from 'vitest'
import ChartPanel from '../ChartPanel.vue'

vi.mock('vue-echarts', () => ({ default: { name: 'VChart', props: ['option'], template: '<div />' } }))

describe('ChartPanel.vue', () => {
  it('escapes caller-controlled model names in the tooltip HTML', () => {
    const wrapper = mount(ChartPanel, {
      props: { title: 't', categories: ['a'], series: [{ name: 'x', type: 'bar', data: [1] }] },
    })
    const option = wrapper.findComponent({ name: 'VChart' }).props('option')
    const html: string = option.tooltip.formatter([
      { axisValue: '<b>10:00</b>', marker: '<span class="dot"></span>', seriesName: '<img src=x onerror=alert(1)>', value: 1 },
    ])
    const root = document.createElement('div')
    root.innerHTML = html
    expect(root.querySelector('img')).toBeNull()
    expect(root.querySelector('b')).toBeNull()
    expect(root.textContent).toContain('<img src=x onerror=alert(1)>')
    expect(root.querySelector('.dot')).not.toBeNull()
  })
})
