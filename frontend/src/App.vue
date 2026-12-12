<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  PhChartLineUp, PhListMagnifyingGlass, PhFlask, PhTreeStructure, PhStack, PhKey, PhUsers, PhBookOpenText, PhSignOut, PhMagnifyingGlass, PhHexagon, PhShieldWarning,
  PhSun, PhMoon,
} from '@phosphor-icons/vue'
import { adminToken } from './api'
import { gateway, refreshHealth } from './health'
import { isDark, setTheme } from './theme'
import CommandPalette from './components/CommandPalette.vue'

const route = useRoute()
const router = useRouter()
const paletteOpen = ref(false)
const isMac = navigator.platform.toLowerCase().includes('mac')

/** 导航按职责分组：观测（看）、路由（配上游）、访问（发给谁用）。 */
const groups = [
  { label: '观测', items: [
    { path: '/stats', label: '监控统计', icon: PhChartLineUp },
    { path: '/logs', label: '请求 Trace', icon: PhListMagnifyingGlass },
    { path: '/playground', label: '模型调试', icon: PhFlask },
  ] },
  { label: '路由', items: [
    { path: '/channels', label: '渠道', icon: PhTreeStructure, badge: true },
    { path: '/models', label: '模型', icon: PhStack },
    { path: '/breaker', label: '熔断策略', icon: PhShieldWarning },
  ] },
  { label: '访问', items: [
    { path: '/keys', label: 'API Key', icon: PhKey },
    { path: '/users', label: '用户', icon: PhUsers },
    { path: '/guide', label: '接入指南', icon: PhBookOpenText },
  ] },
]

const HEALTH_EVERY_MS = 30_000
let timer: ReturnType<typeof setInterval> | undefined

/** 登录后开始定时刷新侧边栏的熔断数和成功率。 */
watch(() => route.path, (path) => {
  if (path === '/login' || timer || !adminToken.get()) return
  const tick = () => {
    // token 失效后 api() 会跳回登录页，这里停止轮询，免得反复弹「token 无效」
    if (!adminToken.get()) return stopHealth()
    refreshHealth().catch(() => {})
  }
  tick()
  timer = setInterval(tick, HEALTH_EVERY_MS)
}, { immediate: true })
function stopHealth() {
  clearInterval(timer)
  timer = undefined
}
onBeforeUnmount(stopHealth)

function logout() {
  stopHealth()
  adminToken.clear()
  router.push('/login')
}

const rate = (v: number | null) => (v == null ? '暂无请求' : (v * 100).toFixed(2) + '%')
</script>

<template>
  <Transition name="shell-fade" mode="out-in">
    <RouterView v-if="route.path === '/login'" key="login" />
    <div v-else key="shell" class="shell">
      <a class="skip-link" href="#main">跳到主要内容</a>
      <aside class="sidebar glass-l1">
        <div class="brand">
          <span class="mark" aria-hidden="true"><PhHexagon :size="18" weight="bold" /></span>
          <div>
            <div class="brand-name">LLM Gateway</div>
            <div class="brand-sub">控制台</div>
          </div>
        </div>
        <button type="button" class="search" @click="paletteOpen = true">
          <PhMagnifyingGlass :size="14" /><span>搜索或跳转…</span><kbd>{{ isMac ? '⌘' : 'Ctrl' }} K</kbd>
        </button>
        <nav class="nav" aria-label="主导航">
          <template v-for="g in groups" :key="g.label">
            <div class="group">{{ g.label }}</div>
            <router-link v-for="m in g.items" :key="m.path" :to="m.path" class="nav-item"
              :class="{ active: route.path === m.path }">
              <component :is="m.icon" :size="16" :weight="route.path === m.path ? 'fill' : 'regular'" />
              <span>{{ m.label }}</span>
              <span v-if="m.badge && gateway.brokenChannels" class="nav-badge" :title="`${gateway.brokenChannels} 个渠道熔断中`">
                {{ gateway.brokenChannels }}
              </span>
            </router-link>
          </template>
        </nav>
        <div class="foot">
          <div class="status" title="近 24 小时请求成功率">
            <span class="dot" :class="{ warn: gateway.successRate != null && gateway.successRate < 0.95 }" />
            <span>近 24 小时成功率</span>
            <span class="num">{{ rate(gateway.successRate) }}</span>
          </div>
          <div class="theme-switch" :class="{ 'is-dark': isDark }" role="radiogroup" aria-label="外观主题">
            <span class="theme-switch__thumb" aria-hidden="true" />
            <button type="button" role="radio" :aria-checked="!isDark" :class="{ active: !isDark }" @click="setTheme('light')">
              <PhSun :size="14" :weight="!isDark ? 'fill' : 'regular'" class="sun" /><span>浅色</span>
            </button>
            <button type="button" role="radio" :aria-checked="isDark" :class="{ active: isDark }" @click="setTheme('dark')">
              <PhMoon :size="14" :weight="isDark ? 'fill' : 'regular'" class="moon" /><span>深色</span>
            </button>
          </div>
          <button class="nav-item logout" type="button" @click="logout"><PhSignOut :size="16" /><span>退出登录</span></button>
        </div>
      </aside>

      <main id="main" class="content">
        <header class="page-head">
          <Transition name="head-switch" mode="out-in">
            <div :key="route.path" class="page-title">
              <h1>{{ route.meta.title }}</h1>
              <p v-if="route.meta.subtitle">{{ route.meta.subtitle }}</p>
            </div>
          </Transition>
          <!-- 各页面用 <Teleport to="#page-actions" defer> 把主操作放到这里 -->
          <div id="page-actions" class="page-actions" />
        </header>
        <RouterView v-slot="{ Component, route: currentRoute }">
          <Transition name="page-switch" mode="out-in">
            <component :is="Component" v-if="Component" :key="currentRoute.path" />
          </Transition>
        </RouterView>
      </main>
      <CommandPalette v-model="paletteOpen" />
    </div>
  </Transition>
</template>

<style>
.shell {
  display: grid;
  grid-template-columns: 216px minmax(0, 1fr);
  gap: 16px;
  min-height: 100dvh;
  padding: 12px 16px 12px 12px;
  box-sizing: border-box;
}

.sidebar {
  position: sticky;
  top: 12px;
  height: calc(100dvh - 24px);
  padding: 14px 10px 10px;
  display: flex;
  flex-direction: column;
  box-sizing: border-box;
}

.brand { display: flex; align-items: center; gap: 10px; padding: 2px 6px 14px; }
.brand .mark {
  width: 32px; height: 32px; border-radius: 9px; display: grid; place-items: center; color: #fff;
  background: linear-gradient(160deg, color-mix(in srgb, var(--accent) 78%, white), var(--accent));
  box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.4), 0 4px 12px -4px color-mix(in srgb, var(--accent) 70%, transparent);
}
.brand-name { font-weight: 650; letter-spacing: -0.02em; font-size: 13.5px; }
.brand-sub { font-size: 11px; color: var(--text-tertiary); margin-top: 1px; }

.search {
  display: flex; align-items: center; gap: 8px; margin: 0 2px 6px; padding: 7px 9px; border-radius: var(--r-md);
  border: 1px solid var(--border-default); background: var(--surface-input); color: var(--text-tertiary);
  font: inherit; font-size: 12.5px; cursor: pointer; transition: border-color 120ms var(--ease-quick);
}
.search span { flex: 1; text-align: left; }
.search:hover { border-color: var(--border-strong); }

.nav { display: flex; flex-direction: column; gap: 2px; flex: 1; overflow: auto; }
.group { font-size: 10.5px; font-weight: 500; letter-spacing: 0.03em; color: var(--text-tertiary); padding: 12px 10px 4px; }

.nav-item {
  position: relative; display: flex; align-items: center; gap: 9px; padding: 8px 10px; border-radius: var(--r-md);
  color: var(--text-secondary); text-decoration: none; font-size: 13px; font-weight: 450;
  border: 1px solid transparent; background: none; cursor: pointer; font-family: inherit;
  transition: background-color 120ms var(--ease-quick), color 120ms var(--ease-quick);
}
.nav-item svg { color: var(--text-tertiary); }
.nav-item:hover { background: var(--surface-row-hover); color: var(--text-primary); }
.nav-item.active {
  color: var(--text-primary); font-weight: 550; background: var(--glass-l2-bg); border-color: var(--border-default);
  box-shadow: var(--glass-l2-rim), var(--glass-l2-shadow);
}
.nav-item.active::before {
  content: ''; position: absolute; left: -1px; top: 8px; bottom: 8px; width: 2.5px; border-radius: 2px; background: var(--accent);
}
.nav-item.active svg { color: var(--accent); }
.nav-badge {
  margin-left: auto; min-width: 18px; height: 18px; padding: 0 5px; box-sizing: border-box; border-radius: 9999px;
  font-size: 10.5px; font-weight: 600; display: grid; place-items: center;
  color: var(--err-text); background: var(--err-bg); border: 1px solid var(--err-border);
}

.foot { border-top: 1px solid var(--border-subtle); padding-top: 8px; }
.status { display: flex; align-items: center; gap: 7px; padding: 6px 10px; font-size: 11.5px; color: var(--text-tertiary); }
.status .num { margin-left: auto; }
.dot { width: 7px; height: 7px; border-radius: 50%; background: var(--ok-solid); box-shadow: 0 0 0 3px var(--ok-bg); }
.dot.warn { background: var(--warn-solid); box-shadow: 0 0 0 3px var(--warn-bg); }
.theme-switch {
  position: relative; display: grid; grid-template-columns: 1fr 1fr; gap: 2px; margin: 6px 2px; height: 32px; padding: 3px;
  box-sizing: border-box; border-radius: var(--r-md); border: 1px solid var(--border-subtle);
  background: var(--surface-recessed-strong); box-shadow: inset 0 1px 2px rgba(15, 23, 42, 0.045);
}
html.dark .theme-switch {
  background: var(--surface-recessed); box-shadow: inset 0 1px 2px rgba(0, 0, 0, 0.28);
}
.theme-switch__thumb {
  position: absolute; top: 3px; bottom: 3px; left: 3px; width: calc(50% - 4px); z-index: 0; pointer-events: none;
  border-radius: calc(var(--r-md) - 3px); background: var(--glass-l2-bg);
  box-shadow: var(--glass-l2-rim), 0 0 0 0.5px var(--border-default), var(--glass-l2-shadow);
  transform: translateX(0); will-change: transform;
  transition: transform 260ms cubic-bezier(0.22, 1, 0.36, 1), background-color 180ms ease, box-shadow 180ms ease;
}
.theme-switch.is-dark .theme-switch__thumb {
  transform: translateX(calc(100% + 2px));
}
.theme-switch button {
  position: relative; z-index: 1; height: 100%; padding: 0 8px; border: 0; border-radius: calc(var(--r-md) - 3px);
  background: transparent; color: var(--text-tertiary); font: inherit; font-size: 12px; font-weight: 500; cursor: pointer;
  display: inline-flex; align-items: center; justify-content: center; gap: 5px;
  transition: background-color 120ms var(--ease-quick), color 160ms var(--ease-quick);
}
.theme-switch button:not(.active):hover { background: var(--surface-row-hover); color: var(--text-primary); }
.theme-switch button.active { color: var(--text-primary); font-weight: 600; }
.theme-switch button.active .sun { color: var(--warn-solid); }
.theme-switch button.active .moon { color: var(--pager-active-text); }
.theme-switch button:focus-visible { outline: none; box-shadow: var(--accent-ring); z-index: 2; }
.logout { width: 100%; }

.content { width: 100%; max-width: 2400px; margin-inline: auto; min-width: 0; padding: 4px 8px 28px; box-sizing: border-box; }

@media (min-width: 1680px) {
  .shell { grid-template-columns: 224px minmax(0, 1fr); gap: 20px; padding: 14px 20px 14px 14px; }
  .sidebar { top: 14px; height: calc(100dvh - 28px); }
}
.page-head { min-height: 56px; display: flex; align-items: center; justify-content: space-between; gap: 16px; padding: 0 0 12px; }
.page-head h1 { margin: 0; font-size: 19px; font-weight: 650; letter-spacing: -0.025em; line-height: 1.25; }
.page-head p { margin: 3px 0 0; color: var(--text-secondary); font-size: 12.5px; }
.page-actions { display: flex; align-items: center; gap: 8px; }

.skip-link { position: absolute; left: 16px; top: -40px; z-index: 10; padding: 8px 12px; border-radius: 8px;
  background: var(--accent); color: #fff; text-decoration: none; }
.skip-link:focus { top: 12px; }

/* 页面路由切换过渡：out-in 确保旧页 Teleport 按钮完全卸载后再挂载新页，避免重影 */
.page-switch-enter-active {
  transition: opacity 200ms cubic-bezier(0.22, 1, 0.36, 1), transform 200ms cubic-bezier(0.22, 1, 0.36, 1);
  will-change: opacity, transform;
}
.page-switch-leave-active {
  transition: opacity 110ms cubic-bezier(0.4, 0, 1, 1), transform 110ms cubic-bezier(0.4, 0, 1, 1);
  will-change: opacity, transform;
}
.page-switch-enter-from { opacity: 0; transform: translateY(8px); }
.page-switch-leave-to { opacity: 0; transform: translateY(-4px); }

/* 页头标题同节奏轻过渡 */
.page-title { min-width: 0; }
.head-switch-enter-active {
  transition: opacity 200ms cubic-bezier(0.22, 1, 0.36, 1), transform 200ms cubic-bezier(0.22, 1, 0.36, 1);
}
.head-switch-leave-active {
  transition: opacity 110ms cubic-bezier(0.4, 0, 1, 1), transform 110ms cubic-bezier(0.4, 0, 1, 1);
}
.head-switch-enter-from { opacity: 0; transform: translateY(4px); }
.head-switch-leave-to { opacity: 0; transform: translateY(-2px); }

/* 登录页 ↔ 控制台壳层轻量淡入淡出 */
.shell-fade-enter-active,
.shell-fade-leave-active { transition: opacity 180ms cubic-bezier(0.22, 1, 0.36, 1); }
.shell-fade-enter-from,
.shell-fade-leave-to { opacity: 0; }

@media (prefers-reduced-motion: reduce) {
  .page-switch-enter-from,
  .page-switch-leave-to,
  .head-switch-enter-from,
  .head-switch-leave-to { transform: none; }
}
</style>
