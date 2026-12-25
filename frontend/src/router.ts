import { createRouter, createWebHistory } from 'vue-router'
import { adminToken, setUnauthorizedHandler } from './api'
import { formatPageTitle } from './constants/brand'
import LoginView from './views/LoginView.vue'
import LogsView from './views/LogsView.vue'
import SessionsView from './views/SessionsView.vue'
import PlaygroundView from './views/PlaygroundView.vue'
import ChannelsView from './views/ChannelsView.vue'
import ModelsView from './views/ModelsView.vue'
import FallbacksView from './views/FallbacksView.vue'
import BreakerView from './views/BreakerView.vue'
import KeysView from './views/KeysView.vue'
import AdminTokensView from './views/AdminTokensView.vue'
import UsersView from './views/UsersView.vue'
import AlertsView from './views/AlertsView.vue'
import MatrixView from './views/MatrixView.vue'
import OpsView from './views/OpsView.vue'
import GuideView from './views/GuideView.vue'
import SetupView from './views/SetupView.vue'

declare module 'vue-router' {
  interface RouteMeta {
    title?: string
    subtitle?: string
  }
}

const loadStats = () => import('./views/StatsView.vue')

const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/login', component: LoginView, meta: { title: '登录' } },
    { path: '/', redirect: '/stats' },
    { path: '/stats', component: loadStats, meta: { title: '监控统计', subtitle: '按渠道和模型看请求量、错误、耗时和缓存命中' } },
    { path: '/logs', component: LogsView, meta: { title: '请求 Trace', subtitle: '每个请求的渠道尝试、耗时、用量和费用' } },
    { path: '/sessions', component: SessionsView, meta: { title: '会话回溯', subtitle: '按自定义 Header 归类 ReAct Agent 会话，逐步回溯每轮对话、Tool Call 与费用' } },
    { path: '/playground', component: PlaygroundView, meta: { title: '模型调试', subtitle: '多轮对话调试模型 · 实时观测请求响应、路由渠道与 Prompt Caching 命中' } },
    { path: '/alerts', component: AlertsView, meta: { title: '告警通知', subtitle: '配置飞书、企业微信、Slack、Discord 或自定义 Webhook，及时推送熔断、慢渠道与预算告警' } },
    { path: '/ops', component: OpsView, meta: { title: '审计与备份', subtitle: '追溯后台全部变更记录，支持脱敏配置快照导出、预检与安全导入' } },
    { path: '/channels', component: ChannelsView, meta: { title: '渠道', subtitle: '上游账号、模型映射、路由优先级和熔断状态' } },
    { path: '/models', component: ModelsView, meta: { title: '模型', subtitle: '对外统一的模型名、别名、价格，以及各渠道上游的叫法' } },
    { path: '/fallbacks', component: FallbacksView, meta: { title: '降级路径', subtitle: '为模型编排跨模型、跨渠道自定义降级路径，支持空响应与拒答兜底' } },
    { path: '/matrix', component: MatrixView, meta: { title: '容灾矩阵', subtitle: '一览所有模型 × 渠道的实时覆盖度、P90 延迟、熔断状态与单点风险' } },
    { path: '/breaker', component: BreakerView, meta: { title: '熔断策略', subtitle: '渠道出错时什么情况下暂停使用、暂停多久，保存后立即生效' } },
    { path: '/keys', component: KeysView, meta: { title: 'API Key', subtitle: '所有密钥的用户、上限、最近使用和近 24 小时用量' } },
    { path: '/tokens', component: AdminTokensView, meta: { title: 'Agent 令牌', subtitle: '给外部 Agent 与 llmgw CLI 签发按权限隔离、可随时吊销的管理访问令牌' } },
    { path: '/users', component: UsersView, meta: { title: '用户', subtitle: '余额与充值' } },
    { path: '/setup', component: SetupView, meta: { title: '快速开始', subtitle: '接好第一个上游，拿到可以直接用的 API Key' } },
    { path: '/guide', component: GuideView, meta: { title: '接入指南', subtitle: '使用任意标准协议接入网关，一份 Key 透明调用全部上游模型' } },
  ],
})

/** 带上原来的地址，登录后回到那里；默认首页不用带。 */
const loginRoute = (from: string) => ({ path: '/login', query: from === '/stats' ? {} : { redirect: from } })

router.beforeEach((to) => {
  if (to.path !== '/login' && !adminToken.get()) return loginRoute(to.fullPath)
})

setUnauthorizedHandler(() => {
  const { path, fullPath } = router.currentRoute.value
  if (path !== '/login') void router.push(loginRoute(fullPath))
})

// 同步浏览器标签页标题，并在登录后浏览器空闲时预加载监控统计页（含 ECharts），切回看板时秒开
router.afterEach((to) => {
  if (typeof document !== 'undefined') {
    document.title = formatPageTitle(to.meta.title)
  }
  if (to.path !== '/login' && to.path !== '/stats') {
    const idle = window.requestIdleCallback ?? ((cb: () => void) => window.setTimeout(cb, 200))
    idle(() => { loadStats().catch(() => {}) })
  }
})

export default router
