import { createRouter, createWebHistory } from 'vue-router'
import { adminToken } from './api'

const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/login', component: () => import('./views/LoginView.vue'), meta: { title: '登录' } },
    { path: '/', redirect: '/stats' },
    { path: '/stats', component: () => import('./views/StatsView.vue'), meta: { title: '监控统计' } },
    { path: '/logs', component: () => import('./views/LogsView.vue'), meta: { title: '请求 Trace' } },
    { path: '/channels', component: () => import('./views/ChannelsView.vue'), meta: { title: '渠道' } },
    { path: '/models', component: () => import('./views/ModelsView.vue'), meta: { title: '模型价格' } },
    { path: '/users', component: () => import('./views/UsersView.vue'), meta: { title: '用户与密钥' } },
  ],
})

router.beforeEach((to) => {
  if (to.path !== '/login' && !adminToken.get()) return '/login'
})

export default router
