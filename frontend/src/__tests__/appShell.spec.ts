import { defineComponent, h } from 'vue'
import { createMemoryHistory, createRouter } from 'vue-router'
import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { formatPageTitle } from '../constants/brand'

vi.mock('../health', () => ({
  gateway: { brokenChannels: 0, successRate: 0.998 },
  refreshHealth: vi.fn().mockResolvedValue(undefined),
  identity: { value: null },
  loadIdentity: vi.fn().mockResolvedValue(undefined),
}))

import { adminToken } from '../api'
import App from '../App.vue'
import LoginView from '../views/LoginView.vue'

function stubView(name: string) {
  return defineComponent({
    name,
    render() {
      return h('div', { class: 'stub-view', 'data-view': name }, name)
    },
  })
}

function createTestRouter() {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/login', component: LoginView, meta: { title: '登录' } },
      { path: '/', redirect: '/stats' },
      { path: '/stats', component: stubView('StatsView'), meta: { title: '监控统计', subtitle: '监控副标题' } },
      { path: '/matrix', component: stubView('MatrixView'), meta: { title: '容灾矩阵', subtitle: '矩阵副标题' } },
      { path: '/channels', component: stubView('ChannelsView'), meta: { title: '渠道', subtitle: '渠道副标题' } },
    ],
  })
  router.afterEach((to) => {
    document.title = formatPageTitle(to.meta.title)
  })
  return router
}

describe('App.vue shell layout & route transitions', () => {
  beforeEach(() => {
    localStorage.clear()
    adminToken.set('test-admin-token')
  })

  it('renders breadcrumb, heading, and standalone /login across rapid route switches without VUE_ROUTER_R0060 or stuck transitions', async () => {
    const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {})
    const router = createTestRouter()

    await router.push('/stats')
    await router.isReady()

    const wrapper = mount(App, {
      global: {
        plugins: [router],
        stubs: {
          'el-tooltip': { template: '<span><slot /></span>' },
          CosmosBackdrop: true, // jsdom 没有 canvas
          'el-form': { template: '<form><slot /></form>' },
          'el-input': { template: '<input />' },
          'el-button': { template: '<button><slot /></button>' },
          CommandPalette: true,
        },
      },
    })
    await flushPromises()

    // 首屏 /stats：面包屑、主标题、副标题、页面内容完整，无卡死 leave-active
    expect(wrapper.find('.bc-group').text()).toBe('观测')
    expect(wrapper.find('.bc-current').text()).toBe('监控统计')
    expect(wrapper.find('.page-title h1').text()).toBe('监控统计')
    expect(wrapper.find('.page-title p').text()).toBe('监控副标题')
    expect(wrapper.find('[data-view="StatsView"]').exists()).toBe(true)
    expect(wrapper.find('[class*="leave-active"]').exists()).toBe(false)
    expect(document.title).toBe('监控统计 · LLM Gateway')

    // 快速连续切换 /stats -> /matrix -> /channels
    await router.push('/matrix')
    await flushPromises()
    expect(wrapper.find('.bc-group').text()).toBe('路由')
    expect(wrapper.find('.bc-current').text()).toBe('容灾矩阵')
    expect(wrapper.find('.page-title h1').text()).toBe('容灾矩阵')
    expect(wrapper.find('.page-title p').text()).toBe('矩阵副标题')
    expect(wrapper.find('[data-view="MatrixView"]').exists()).toBe(true)
    expect(document.title).toBe('容灾矩阵 · LLM Gateway')

    await router.push('/channels')
    await flushPromises()
    expect(wrapper.find('.bc-current').text()).toBe('渠道')
    expect(wrapper.find('.page-title h1').text()).toBe('渠道')
    expect(wrapper.find('[data-view="ChannelsView"]').exists()).toBe(true)

    // 切到 /login：独立登录页（BrandLogo 44px + 登录控制台），无主侧栏壳层
    await router.push('/login')
    await flushPromises()
    expect(wrapper.find('.shell').exists()).toBe(false)
    expect(wrapper.find('.sidebar').exists()).toBe(false)
    expect(wrapper.find('.login-shell .brand-logo').attributes('style')).toContain('width: 44px')
    expect(wrapper.find('.login-shell').text()).toContain('登录控制台')
    expect(document.title).toBe('登录 · LLM Gateway')

    // 从 /login 切回 /stats：壳层、面包屑与标题完整恢复
    await router.push('/stats')
    await flushPromises()
    expect(wrapper.find('.shell').exists()).toBe(true)
    expect(wrapper.find('.bc-group').text()).toBe('观测')
    expect(wrapper.find('.bc-current').text()).toBe('监控统计')
    expect(wrapper.find('.page-title h1').text()).toBe('监控统计')
    expect(wrapper.find('.page-title p').text()).toBe('监控副标题')
    expect(wrapper.find('[data-view="StatsView"]').exists()).toBe(true)

    const routerWarnings = warnSpy.mock.calls
      .map((args) => args.map(String).join(' '))
      .filter((msg) => msg.includes('VUE_ROUTER_R0060') || msg.includes('can no longer be used directly inside'))
    expect(routerWarnings).toEqual([])

    wrapper.unmount()
  })

  it('does not stall on empty heading even when mounted before initial route resolution completes', async () => {
    const router = createTestRouter()
    const wrapper = mount(App, {
      global: {
        plugins: [router],
        stubs: {
          'el-tooltip': { template: '<span><slot /></span>' },
          CommandPalette: true,
        },
      },
    })

    await router.push('/stats')
    await router.isReady()
    await flushPromises()

    expect(wrapper.find('.bc-current').text()).toBe('监控统计')
    expect(wrapper.find('.page-title h1').text()).toBe('监控统计')
    expect(wrapper.find('.page-title p').text()).toBe('监控副标题')
    expect(wrapper.find('[class*="leave-active"]').exists()).toBe(false)

    wrapper.unmount()
  })
})
