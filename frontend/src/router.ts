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
    { path: '/models', component: () => import('./views/ModelsView.vue'), meta: { title: '模型价格', subtitle: '每百万 token 的价格，按对外模型名计费' } },
    { path: '/users', component: () => import('./views/UsersView.vue'), meta: { title: '用户与密钥', subtitle: '余额、倍率、API Key 和每分钟上限' } },
  ],
})

router.beforeEach((to) => {
  if (to.path !== '/login' && !adminToken.get()) return '/login'
})

export default router
