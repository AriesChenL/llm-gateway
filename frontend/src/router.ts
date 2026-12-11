import { createRouter, createWebHistory } from 'vue-router'
import { adminToken } from './api'

declare module 'vue-router' {
  interface RouteMeta {
    title?: string
    subtitle?: string
  }
}

const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/login', component: () => import('./views/LoginView.vue'), meta: { title: '登录' } },
    { path: '/', redirect: '/stats' },
    { path: '/stats', component: () => import('./views/StatsView.vue'), meta: { title: '监控统计', subtitle: '按渠道和模型看请求量、错误、耗时和缓存命中' } },
    { path: '/logs', component: () => import('./views/LogsView.vue'), meta: { title: '请求 Trace', subtitle: '每个请求的渠道尝试、耗时、用量和费用' } },
    { path: '/channels', component: () => import('./views/ChannelsView.vue'), meta: { title: '渠道', subtitle: '上游账号、模型映射、路由优先级和熔断状态' } },
    { path: '/models', component: () => import('./views/ModelsView.vue'), meta: { title: '模型', subtitle: '对外统一的模型名、别名、价格，以及各渠道上游的叫法' } },
    { path: '/breaker', component: () => import('./views/BreakerView.vue'), meta: { title: '熔断策略', subtitle: '渠道出错时什么情况下暂停使用、暂停多久，保存后立即生效' } },
    { path: '/keys', component: () => import('./views/KeysView.vue'), meta: { title: 'API Key', subtitle: '所有密钥的用户、上限、最近使用和近 24 小时用量' } },
    { path: '/users', component: () => import('./views/UsersView.vue'), meta: { title: '用户', subtitle: '余额、倍率和充值' } },
  ],
})

router.beforeEach((to) => {
  if (to.path !== '/login' && !adminToken.get()) return '/login'
})

export default router
