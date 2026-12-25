import { flushPromises, mount } from '@vue/test-utils'
import { createMemoryHistory, createRouter } from 'vue-router'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { adminToken } from '../../api'
import LoginView from '../LoginView.vue'

async function loginAt(url: string, status: number, body: unknown) {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(JSON.stringify(body), { status })))
  const page = { template: '<i />' }
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/login', component: LoginView }, { path: '/:rest(.*)*', component: page }],
  })
  await router.push(url)
  const wrapper = mount(LoginView, {
    global: {
      plugins: [router],
      stubs: {
        CosmosBackdrop: true, // jsdom 没有 canvas
        'el-form': { template: '<form><slot /></form>' },
        'el-input': { props: ['modelValue'], emits: ['update:modelValue'], methods: { select() {} }, template: '<input :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />' },
        'el-button': { template: '<button><slot /></button>' },
      },
    },
  })
  await wrapper.find('input').setValue('some-token')
  await wrapper.find('form').trigger('submit')
  await flushPromises()
  return { wrapper, path: router.currentRoute.value.fullPath }
}

describe('LoginView', () => {
  beforeEach(() => localStorage.clear())

  it('returns to the page that asked for login', async () => {
    expect((await loginAt('/login?redirect=/logs?model=gpt', 200, [{}])).path).toBe('/logs?model=gpt')
  })

  it.each(['//evil.example', 'https://evil.example', '/\\evil.example', '/login'])('ignores unsafe redirect %s', async (to) => {
    expect((await loginAt(`/login?redirect=${encodeURIComponent(to)}`, 200, [{}])).path).toBe('/stats')
  })

  it('sends a fresh install to setup', async () => {
    expect((await loginAt('/login', 200, [])).path).toBe('/setup')
  })

  it('explains the failure and keeps no unverified token', async () => {
    const wrong = await loginAt('/login', 401, { message: 'x' })
    expect(wrong.wrapper.text()).toContain('Token 不正确')
    const down = await loginAt('/login', 502, { message: 'x' })
    expect(down.wrapper.text()).toContain('暂时连不上网关')
    expect(adminToken.get()).toBe('')
  })
})
