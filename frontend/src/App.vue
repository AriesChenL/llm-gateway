<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  PhBookOpenText,
  PhList,
  PhMagnifyingGlass,
  PhMoon,
  PhShieldWarning,
  PhSidebarSimple,
  PhSignOut,
  PhSun,
} from '@phosphor-icons/vue'
import { ADMIN_SCOPE_LABEL, adminToken } from './api'
import { APP_NAME, APP_SUBTITLE } from './constants/brand'
import { NAV_GROUPS } from './constants/navigation'
import { gateway, identity, loadIdentity, refreshHealth } from './health'
import { isDark, toggleTheme } from './theme'
import { useSlidingIndicator } from './composables/useSlidingIndicator'
import BrandLogo from './components/BrandLogo.vue'
import CommandPalette from './components/CommandPalette.vue'

const SIDEBAR_STORAGE_KEY = 'llmgw-sidebar-collapsed'

const route = useRoute()
const router = useRouter()
const paletteOpen = ref(false)
const navRef = ref<HTMLElement | null>(null)
const isMac = typeof navigator !== 'undefined' && navigator.platform.toLowerCase().includes('mac')

/** 侧栏折叠状态：与 index.html 首帧脚本同步，避免刷新闪跳。 */
const collapsed = ref<boolean>(
  typeof document !== 'undefined' && document.documentElement.classList.contains('sidebar-collapsed'),
)

/** 手机上侧栏改成浮层，由顶栏按钮打开；折叠状态只对桌面生效。 */
const mobileQuery = window.matchMedia('(max-width: 767px)')
const isMobile = ref(mobileQuery.matches)
const mobileNavOpen = ref(false)
const compact = computed(() => collapsed.value && !isMobile.value)
const onMobileChange = (e: MediaQueryListEvent) => {
  isMobile.value = e.matches
  mobileNavOpen.value = false
}
mobileQuery.addEventListener('change', onMobileChange)
onBeforeUnmount(() => mobileQuery.removeEventListener('change', onMobileChange))

const {
  style: navPillStyle,
  ready: navPillReady,
  visible: navPillVisible,
  update: updateNavPill,
} = useSlidingIndicator({
  container: navRef,
  activeKey: computed(() => route.path),
  activeSelector: '.nav-item.active',
  axis: 'y',
})

watch(() => route.path, () => {
  mobileNavOpen.value = false
  // 菜单比屏幕高时，保证当前页的菜单项看得见
  nextTick(() => navRef.value?.querySelector('.nav-item.active')?.scrollIntoView?.({ block: 'nearest' }))
}, { immediate: true })

function toggleSidebar() {
  if (isMobile.value) {
    mobileNavOpen.value = false
    return
  }
  collapsed.value = !collapsed.value
  document.documentElement.classList.toggle('sidebar-collapsed', collapsed.value)
  try {
    localStorage.setItem(SIDEBAR_STORAGE_KEY, collapsed.value ? '1' : '0')
  } catch {
    // 隐私模式或禁用存储时忽略持久化异常
  }
  nextTick(updateNavPill)
}

const currentGroup = computed(() =>
  NAV_GROUPS.find((g) => g.items.some((m) => m.path === route.path))?.label ?? '',
)

const HEALTH_EVERY_MS = 30_000
let timer: ReturnType<typeof setInterval> | undefined

/** 登录后开始定时刷新侧边栏的熔断数和成功率。 */
watch(() => route.path, (path) => {
  if (path === '/login' || timer || !adminToken.get()) return
  const tick = () => {
    if (!adminToken.get()) return stopHealth()
    refreshHealth().catch(() => {})
  }
  tick()
  loadIdentity().catch(() => {})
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
  // 整页跳转，清掉内存里上一个人的对话和数据
  location.assign('/login')
}

const identityText = computed(() => {
  const me = identity.value
  if (!me) return ''
  return me.master ? '超级管理员' : `${me.name} · ${me.scopes.map((s) => ADMIN_SCOPE_LABEL[s] ?? s).join('、')}`
})

const rate = (v: number | null) => (v == null ? '暂无' : (v * 100).toFixed(2) + '%')
</script>

<template>
  <RouterView v-slot="{ Component, route: currentRoute }">
    <div v-if="currentRoute.path === '/login'" key="login" class="login-shell">
      <component :is="Component" v-if="Component" />
    </div>
    <div v-else key="shell" class="shell" :class="{ 'is-collapsed': compact, 'nav-open': mobileNavOpen }" @keydown.esc="mobileNavOpen = false">
      <a class="skip-link" href="#main">跳到主要内容</a>

      <!-- 纯白/深墨可折叠左侧栏 -->
      <div v-if="mobileNavOpen" class="nav-scrim" aria-hidden="true" @click="mobileNavOpen = false" />
      <aside class="sidebar" aria-label="侧边导航" :inert="isMobile && !mobileNavOpen">
        <div class="brand-slot">
          <div class="brand-card" :aria-hidden="compact || undefined" :inert="compact">
            <BrandLogo :size="32" />
            <div class="brand-text">
              <div class="brand-name">{{ APP_NAME }}</div>
              <div class="brand-sub">{{ APP_SUBTITLE }}</div>
            </div>
            <el-tooltip content="收起侧边栏" placement="right" :show-after="300">
              <button type="button" class="collapse-btn" aria-label="收起侧边栏" @click="toggleSidebar">
                <PhSidebarSimple :size="18" />
              </button>
            </el-tooltip>
          </div>

          <div class="brand-collapsed-wrap" :aria-hidden="!compact || undefined" :inert="!compact">
            <el-tooltip content="展开侧边栏" placement="right" :show-after="150">
              <button type="button" class="brand-collapsed-btn" aria-label="展开侧边栏" @click="toggleSidebar">
                <BrandLogo :size="32" class="collapsed-logo" />
                <span class="collapsed-expand" aria-hidden="true"><PhSidebarSimple :size="18" /></span>
              </button>
            </el-tooltip>
          </div>
        </div>

        <nav ref="navRef" class="nav" aria-label="主导航">
          <span
            v-show="navPillVisible"
            class="nav-active-pill"
            :class="{ 'is-ready': navPillReady }"
            :style="navPillStyle"
            aria-hidden="true"
          />
          <template v-for="(g, gIdx) in NAV_GROUPS" :key="g.label">
            <div class="sidebar-group" :class="{ 'has-divider': gIdx > 0 }">
              <span class="sidebar-group-text">{{ g.label }}</span>
            </div>
            <el-tooltip
              v-for="m in g.items"
              :key="m.path"
              :disabled="!compact"
              :content="m.badge && gateway.brokenChannels ? `${m.label}（${gateway.brokenChannels} 个熔断中）` : m.label"
              placement="right"
              :show-after="120"
            >
              <router-link
                :to="m.path"
                class="nav-item"
                :class="{ active: route.path === m.path }"
              >
                <component :is="m.icon" :size="18" :weight="route.path === m.path ? 'fill' : 'regular'" class="nav-ico" />
                <span class="nav-label">{{ m.label }}</span>
                <span
                  v-if="m.badge && gateway.brokenChannels"
                  class="nav-badge num"
                  :title="`${gateway.brokenChannels} 个渠道熔断中`"
                >
                  {{ gateway.brokenChannels }}
                </span>
                <span
                  v-if="m.badge && gateway.brokenChannels"
                  class="nav-badge-dot"
                  aria-hidden="true"
                />
              </router-link>
            </el-tooltip>
          </template>
        </nav>

        <div class="foot">
          <!-- 第 1 行：深色模式平滑滑动开关 -->
          <el-tooltip :disabled="!compact" :content="isDark ? '切换到浅色模式' : '切换到深色模式'" placement="right" :show-after="120">
            <button
              type="button"
              class="foot-row theme-row"
              role="switch"
              :aria-checked="isDark"
              aria-label="深色模式"
              @click="toggleTheme"
            >
              <span class="foot-ico-wrap" aria-hidden="true">
                <Transition name="icon-swap" mode="out-in">
                  <PhMoon v-if="isDark" key="moon" :size="16" class="foot-ico" />
                  <PhSun v-else key="sun" :size="16" class="foot-ico" />
                </Transition>
              </span>
              <span class="foot-label">深色模式</span>
              <span class="theme-toggle__track" :class="{ 'is-on': isDark }" aria-hidden="true">
                <span class="theme-toggle__thumb" />
              </span>
            </button>
          </el-tooltip>

          <!-- 第 2 行：近 24 小时成功率 -->
          <el-tooltip
            :disabled="!compact"
            :content="`近 24 小时成功率：${rate(gateway.successRate)}`"
            placement="right"
            :show-after="120"
          >
            <div class="sidebar-status-row" :title="compact ? undefined : '近 24 小时请求成功率'">
              <span class="status-dot-wrap" aria-hidden="true">
                <span class="status-dot" :class="{ unknown: gateway.successRate == null, warn: gateway.successRate != null && gateway.successRate < 0.95 }" />
              </span>
              <span class="status-label">24h 成功率</span>
              <span class="status-val num">{{ rate(gateway.successRate) }}</span>
            </div>
          </el-tooltip>

          <!-- 第 3 行：退出登录 -->
          <el-tooltip :disabled="!compact" :content="identityText ? `退出登录（${identityText}）` : '退出登录'" placement="right" :show-after="120">
            <button type="button" class="foot-row logout-row" @click="logout">
              <span class="foot-ico-wrap" aria-hidden="true">
                <PhSignOut :size="16" class="foot-ico" />
              </span>
              <span class="foot-label">退出登录</span>
              <span v-if="identityText" class="status-val identity" :title="identityText">{{ identityText }}</span>
            </button>
          </el-tooltip>
        </div>
      </aside>

      <!-- 右侧工作区：60px 全局顶栏 + 2400px 流式内容区 -->
      <div class="workspace">
        <header class="topbar">
          <button type="button" class="topbar-icon-btn mobile-menu-btn" aria-label="打开导航" :aria-expanded="mobileNavOpen" @click="mobileNavOpen = true">
            <PhList :size="20" />
          </button>
          <div class="breadcrumb" aria-label="当前位置">
            <span v-if="currentGroup" class="bc-group">{{ currentGroup }}</span>
            <span v-if="currentGroup" class="bc-sep" aria-hidden="true">/</span>
            <span :key="currentRoute.path" class="bc-current">{{ currentRoute.meta.title }}</span>
          </div>

          <div class="topbar-right">
            <button type="button" class="global-search" aria-label="搜索页面、操作或 Trace ID" @click="paletteOpen = true">
              <PhMagnifyingGlass :size="16" class="search-ico" />
              <span class="search-placeholder">搜索页面、操作或 Trace ID…</span>
              <kbd>{{ isMac ? '⌘K' : 'Ctrl K' }}</kbd>
            </button>

            <el-tooltip
              :content="gateway.brokenChannels ? `有 ${gateway.brokenChannels} 个渠道熔断中，点击查看` : '渠道健康状态正常'"
              placement="bottom"
              :show-after="200"
            >
              <button
                type="button"
                class="topbar-icon-btn"
                :class="{ active: route.path === '/channels', 'has-alert': gateway.brokenChannels > 0 }"
                aria-label="渠道熔断健康状态"
                @click="router.push('/channels')"
              >
                <PhShieldWarning :size="18" :weight="route.path === '/channels' || gateway.brokenChannels > 0 ? 'fill' : 'regular'" />
                <span v-if="gateway.brokenChannels > 0" class="alert-dot" aria-hidden="true" />
              </button>
            </el-tooltip>

            <el-tooltip content="接入指南" placement="bottom" :show-after="200">
              <button
                type="button"
                class="topbar-icon-btn"
                :class="{ active: route.path === '/guide' }"
                aria-label="接入指南"
                @click="router.push('/guide')"
              >
                <PhBookOpenText :size="18" :weight="route.path === '/guide' ? 'fill' : 'regular'" />
              </button>
            </el-tooltip>
          </div>
        </header>

        <main id="main" class="content">
          <header class="page-head">
            <div :key="currentRoute.path" class="page-title">
              <h1>{{ currentRoute.meta.title }}</h1>
              <p v-if="currentRoute.meta.subtitle">{{ currentRoute.meta.subtitle }}</p>
            </div>
            <!-- 各页面用 <Teleport to="#page-actions" defer> 把主操作放到这里 -->
            <div id="page-actions" class="page-actions" />
          </header>
          <div :key="currentRoute.path" class="page-stage">
            <component :is="Component" v-if="Component" />
          </div>
        </main>
      </div>

      <CommandPalette v-model="paletteOpen" />
    </div>
  </RouterView>
</template>

<style>
.shell {
  display: grid;
  grid-template-columns: var(--sidebar-w) minmax(0, 1fr);
  min-height: 100dvh;
  background: var(--bg-canvas);
  transition: grid-template-columns var(--dur-base) var(--ease-standard);
}

/* ---------- 左侧纯白/深墨可折叠侧边栏 ---------- */

.sidebar {
  position: sticky;
  top: 0;
  height: 100dvh;
  padding: 14px 12px;
  display: flex;
  flex-direction: column;
  box-sizing: border-box;
  background: var(--surface-sidebar);
  border-right: 1px solid var(--border-subtle);
  overflow: hidden;
  z-index: 40;
}

/* 顶部品牌卡跨淡容器（展开/收起固定同高 54px，杜绝垂直跳动） */
.brand-slot {
  position: relative;
  height: 54px;
  margin-bottom: 6px;
  flex: none;
}

.brand-card {
  position: absolute;
  inset: 0;
  min-width: 215px;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 10px 10px 12px;
  box-sizing: border-box;
  border-radius: var(--r-lg);
  border: 1px solid var(--border-default);
  background: var(--surface-card);
  opacity: 1;
  transform: scale(1);
  transform-origin: left center;
  transition: opacity var(--dur-fast) var(--ease-standard),
              transform var(--dur-fast) var(--ease-standard);
}

.shell.is-collapsed .brand-card {
  opacity: 0;
  transform: scale(0.92);
  pointer-events: none;
}

.brand-text {
  min-width: 0;
  flex: 1;
}

.brand-name {
  font-size: 14px;
  font-weight: 600;
  line-height: 18px;
  letter-spacing: -0.01em;
  color: var(--text-primary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.brand-sub {
  font-size: 12px;
  font-weight: 400;
  line-height: 16px;
  color: var(--text-tertiary);
  margin-top: 1px;
  white-space: nowrap;
}

.collapse-btn {
  width: 28px;
  height: 28px;
  flex: none;
  padding: 0;
  border: 0;
  border-radius: var(--r-sm);
  background: transparent;
  color: var(--text-tertiary);
  display: grid;
  place-items: center;
  cursor: pointer;
  transition: background-color 140ms var(--ease-standard),
              color 140ms var(--ease-standard),
              transform var(--dur-instant) var(--ease-standard);
}

.collapse-btn:hover {
  background: var(--surface-recessed);
  color: var(--text-primary);
}

.collapse-btn:active {
  transform: scale(0.94);
}

/* 收起态品牌展开按钮（与展开品牌卡跨淡切换） */
.brand-collapsed-wrap {
  position: absolute;
  inset: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  opacity: 0;
  transform: scale(0.92);
  pointer-events: none;
  transition: opacity var(--dur-fast) var(--ease-standard),
              transform var(--dur-fast) var(--ease-standard);
}

.shell.is-collapsed .brand-collapsed-wrap {
  opacity: 1;
  transform: scale(1);
  pointer-events: auto;
}

.brand-collapsed-btn {
  position: relative;
  width: 40px;
  height: 40px;
  padding: 0;
  border-radius: var(--r-md);
  border: 1px solid var(--border-default);
  background: var(--surface-card);
  cursor: pointer;
  display: grid;
  place-items: center;
  transition: border-color 140ms var(--ease-standard),
              background-color 140ms var(--ease-standard),
              transform var(--dur-instant) var(--ease-standard);
}

.brand-collapsed-btn:hover {
  border-color: var(--border-strong);
  background: var(--surface-recessed);
}

.brand-collapsed-btn:active {
  transform: scale(0.94);
}

.collapsed-logo {
  opacity: 1;
  transform: scale(1);
  transition: opacity var(--dur-fast) var(--ease-standard),
              transform var(--dur-fast) var(--ease-standard);
}

.collapsed-expand {
  position: absolute;
  inset: 0;
  display: grid;
  place-items: center;
  color: var(--text-primary);
  opacity: 0;
  transform: scale(0.92);
  transition: opacity var(--dur-fast) var(--ease-standard),
              transform var(--dur-fast) var(--ease-standard);
}

.brand-collapsed-btn:hover .collapsed-logo,
.brand-collapsed-btn:focus-visible .collapsed-logo {
  opacity: 0;
  transform: scale(0.92);
}

.brand-collapsed-btn:hover .collapsed-expand,
.brand-collapsed-btn:focus-visible .collapsed-expand {
  opacity: 1;
  transform: scale(1);
}

/* 导航分组、垂直滑动激活胶囊与常驻文字导航项 */
.sidebar .nav {
  position: relative;
  display: flex;
  flex-direction: column;
  gap: 2px;
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overflow-x: hidden;
}

.nav-active-pill {
  position: absolute;
  top: 0;
  left: 0;
  right: 0;
  width: auto !important;
  border-radius: var(--r-md);
  background: var(--surface-recessed);
  pointer-events: none;
  z-index: 0;
  will-change: transform, height;
}

.nav-active-pill.is-ready {
  transition: transform var(--dur-base) var(--ease-standard),
              height var(--dur-base) var(--ease-standard),
              opacity var(--dur-fast) var(--ease-standard);
}

.sidebar-group {
  position: relative;
  height: 30px;
  padding: 10px 10px 4px;
  box-sizing: border-box;
  display: flex;
  align-items: center;
  flex: none;
  z-index: 1;
}

.sidebar-group:not(.has-divider) {
  height: 26px;
  padding-top: 6px;
}

.sidebar-group-text {
  font-size: 12px;
  font-weight: 400;
  line-height: 16px;
  color: var(--text-tertiary);
  white-space: nowrap;
  overflow: hidden;
  max-width: 160px;
  opacity: 1;
  transform: translate3d(0, 0, 0);
  transition: opacity 150ms var(--ease-enter) 60ms,
              transform 150ms var(--ease-enter) 60ms,
              max-width 150ms var(--ease-enter) 60ms;
}

.shell.is-collapsed .sidebar-group-text {
  opacity: 0;
  transform: translate3d(-4px, 0, 0);
  max-width: 0;
  transition: opacity 90ms var(--ease-exit),
              transform 90ms var(--ease-exit),
              max-width 90ms var(--ease-exit);
}

.sidebar-group.has-divider::after {
  content: '';
  position: absolute;
  left: 50%;
  top: 50%;
  width: 20px;
  height: 1px;
  background: var(--border-subtle);
  opacity: 0;
  transform: translate3d(-50%, -50%, 0) scaleX(0.4);
  pointer-events: none;
  transition: opacity 90ms var(--ease-exit), transform 90ms var(--ease-exit);
}

.shell.is-collapsed .sidebar-group.has-divider::after {
  opacity: 1;
  transform: translate3d(-50%, -50%, 0) scaleX(1);
  transition: opacity 150ms var(--ease-enter) 60ms, transform 150ms var(--ease-enter) 60ms;
}

.nav-item {
  position: relative;
  z-index: 1;
  display: flex;
  align-items: center;
  gap: 10px;
  width: 100%;
  height: 34px;
  padding: 0 13px;
  box-sizing: border-box;
  border-radius: var(--r-md);
  color: var(--text-secondary);
  text-decoration: none;
  font-size: 14px;
  font-weight: 400;
  line-height: 20px;
  white-space: nowrap;
  flex: none;
  transition: background-color 140ms var(--ease-standard),
              color 150ms var(--ease-standard),
              gap var(--dur-base) var(--ease-standard);
}

.shell.is-collapsed .nav-item {
  gap: 0;
}

.nav-ico {
  flex: none;
  color: var(--text-tertiary);
  transition: color 150ms var(--ease-standard);
}

.nav-label {
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  max-width: 160px;
  opacity: 1;
  transform: translate3d(0, 0, 0);
  transition: opacity 150ms var(--ease-enter) 60ms,
              transform 150ms var(--ease-enter) 60ms,
              max-width 150ms var(--ease-enter) 60ms;
}

.shell.is-collapsed .nav-label {
  opacity: 0;
  transform: translate3d(-4px, 0, 0);
  max-width: 0;
  pointer-events: none;
  transition: opacity 90ms var(--ease-exit),
              transform 90ms var(--ease-exit),
              max-width 90ms var(--ease-exit);
}

.nav-item:not(.active):hover {
  background: var(--surface-row-hover);
  color: var(--text-primary);
}

.nav-item:hover .nav-ico {
  color: var(--text-secondary);
}

.nav-item.active {
  background: transparent;
  color: var(--text-primary);
  font-weight: 500;
}

.nav-item.active .nav-ico {
  color: var(--text-primary);
}

.nav-badge {
  margin-left: auto;
  min-width: 18px;
  max-width: 48px;
  height: 18px;
  padding: 0 5px;
  box-sizing: border-box;
  border-radius: 9999px;
  font-size: 11px;
  font-weight: 500;
  line-height: 14px;
  display: grid;
  place-items: center;
  color: var(--err-text);
  background: var(--err-bg);
  overflow: hidden;
  opacity: 1;
  transition: opacity 150ms var(--ease-enter) 60ms,
              max-width 150ms var(--ease-enter) 60ms;
}

.shell.is-collapsed .nav-badge {
  opacity: 0;
  max-width: 0;
  min-width: 0;
  padding: 0;
  margin-left: 0;
  pointer-events: none;
  transition: opacity 90ms var(--ease-exit), max-width 90ms var(--ease-exit);
}

.nav-badge-dot {
  position: absolute;
  top: 7px;
  right: 8px;
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--err-dot);
  box-shadow: 0 0 0 2px var(--surface-sidebar);
  opacity: 0;
  transform: scale(0.5);
  pointer-events: none;
  transition: opacity 90ms var(--ease-exit), transform 90ms var(--ease-exit);
}

.shell.is-collapsed .nav-badge-dot {
  opacity: 1;
  transform: scale(1);
  transition: opacity 150ms var(--ease-enter) 60ms, transform 150ms var(--ease-enter) 60ms;
}

/* 侧栏底部区域 */
.sidebar .foot {
  border-top: 1px solid var(--border-subtle);
  padding-top: 10px;
  margin-top: 8px;
  display: flex;
  flex-direction: column;
  gap: 2px;
  flex: none;
}

.foot-row {
  display: flex;
  align-items: center;
  gap: 10px;
  width: 100%;
  height: 36px;
  padding: 0 13px;
  border: 0;
  border-radius: var(--r-md);
  background: transparent;
  color: var(--text-secondary);
  font-family: inherit;
  font-size: 13px;
  font-weight: 400;
  line-height: 18px;
  cursor: pointer;
  white-space: nowrap;
  box-sizing: border-box;
  transition: background-color 140ms var(--ease-standard),
              color 140ms var(--ease-standard),
              gap var(--dur-base) var(--ease-standard);
}

.shell.is-collapsed .foot-row {
  gap: 0;
}

.foot-row:hover {
  background: var(--surface-recessed);
  color: var(--text-primary);
}

.foot-ico-wrap {
  width: 18px;
  height: 18px;
  flex: none;
  display: grid;
  place-items: center;
}

.foot-ico {
  flex: none;
  color: var(--text-tertiary);
  transition: color 140ms var(--ease-standard);
}

.foot-row:hover .foot-ico {
  color: var(--text-primary);
}

.foot-label {
  flex: 1;
  min-width: 0;
  text-align: left;
  white-space: nowrap;
  overflow: hidden;
  max-width: 160px;
  opacity: 1;
  transform: translate3d(0, 0, 0);
  transition: opacity 150ms var(--ease-enter) 60ms,
              transform 150ms var(--ease-enter) 60ms,
              max-width 150ms var(--ease-enter) 60ms;
}

.shell.is-collapsed .foot-label {
  flex: 0 1 0;
  opacity: 0;
  transform: translate3d(-4px, 0, 0);
  max-width: 0;
  pointer-events: none;
  transition: opacity 90ms var(--ease-exit),
              transform 90ms var(--ease-exit),
              max-width 90ms var(--ease-exit);
}

.logout-row:hover {
  background: var(--err-bg);
  color: var(--err-text);
}

.logout-row:hover .foot-ico {
  color: var(--err-text);
}

.identity {
  max-width: 110px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 深色模式平滑滑动开关（带按压微拉伸与轻阻尼回弹） */
.theme-toggle__track {
  position: relative;
  width: 38px;
  height: 22px;
  flex: none;
  border-radius: 999px;
  background: var(--control-off);
  opacity: 1;
  transform: scale(1);
  transition: background-color var(--dur-base) var(--ease-standard),
              opacity 150ms var(--ease-enter) 60ms,
              transform 150ms var(--ease-enter) 60ms,
              width 150ms var(--ease-enter) 60ms;
}

.shell.is-collapsed .theme-toggle__track {
  width: 0;
  opacity: 0;
  transform: scale(0.8);
  overflow: hidden;
  pointer-events: none;
  transition: background-color var(--dur-base) var(--ease-standard),
              opacity 90ms var(--ease-exit),
              transform 90ms var(--ease-exit),
              width 90ms var(--ease-exit);
}

.theme-toggle__track.is-on {
  background: var(--brand-accent);
}

.theme-toggle__thumb {
  position: absolute;
  top: 3px;
  left: 3px;
  width: 16px;
  height: 16px;
  border-radius: 50%;
  background: #FFFFFF;
  box-shadow: 0 1px 3px rgba(16, 24, 40, 0.22);
  transform: translate3d(0, 0, 0);
  will-change: transform;
  transition: transform var(--dur-base) var(--ease-spring),
              width var(--dur-instant) var(--ease-standard),
              margin-left var(--dur-instant) var(--ease-standard);
}

.theme-toggle__track.is-on .theme-toggle__thumb {
  transform: translate3d(16px, 0, 0);
}

.theme-row:active .theme-toggle__thumb {
  width: 19px;
}

.theme-row:active .theme-toggle__track.is-on .theme-toggle__thumb {
  margin-left: -3px;
}

/* 24h 成功率行（独立作用域类名，避免污染业务页） */
.sidebar-status-row {
  display: flex;
  align-items: center;
  gap: 10px;
  width: 100%;
  height: 34px;
  padding: 0 13px;
  font-size: 12px;
  font-weight: 400;
  line-height: 16px;
  color: var(--text-tertiary);
  white-space: nowrap;
  box-sizing: border-box;
  transition: gap var(--dur-base) var(--ease-standard);
}

.shell.is-collapsed .sidebar-status-row {
  gap: 0;
}

.status-dot-wrap {
  width: 18px;
  height: 18px;
  flex: none;
  display: grid;
  place-items: center;
}

.status-dot {
  width: 7px;
  height: 7px;
  flex: none;
  border-radius: 50%;
  background: var(--ok-dot);
}

.status-dot.unknown {
  background: var(--neutral-dot);
}

.status-dot.warn {
  background: var(--warn-dot);
}

.status-label {
  flex: 1;
  min-width: 0;
  white-space: nowrap;
  overflow: hidden;
  max-width: 160px;
  opacity: 1;
  transform: translate3d(0, 0, 0);
  transition: opacity 150ms var(--ease-enter) 60ms,
              transform 150ms var(--ease-enter) 60ms,
              max-width 150ms var(--ease-enter) 60ms;
}

.status-val {
  font-size: 12px;
  font-weight: 500;
  color: var(--text-secondary);
  white-space: nowrap;
  overflow: hidden;
  max-width: 80px;
  opacity: 1;
  transition: opacity 150ms var(--ease-enter) 60ms,
              max-width 150ms var(--ease-enter) 60ms;
}

.shell.is-collapsed .status-label,
.shell.is-collapsed .status-val {
  flex: 0 1 0;
  opacity: 0;
  max-width: 0;
  transform: translate3d(-4px, 0, 0);
  pointer-events: none;
  transition: opacity 90ms var(--ease-exit),
              transform 90ms var(--ease-exit),
              max-width 90ms var(--ease-exit);
}

/* ---------- 右侧工作区：顶部全局栏 + 2400px 宽屏流式内容区 ---------- */

.workspace {
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 100dvh;
}

.topbar {
  position: sticky;
  top: 0;
  z-index: 30;
  height: 60px;
  padding: 0 28px;
  background: var(--surface-sidebar);
  border-bottom: 1px solid var(--border-subtle);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  box-sizing: border-box;
}

.breadcrumb {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  white-space: nowrap;
}

.bc-group {
  font-size: 13px;
  font-weight: 400;
  color: var(--text-tertiary);
}

.bc-sep {
  font-size: 13px;
  color: var(--text-disabled);
}

.bc-current {
  display: inline-block;
  font-size: 14px;
  font-weight: 500;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
}

.topbar-right {
  display: flex;
  align-items: center;
  gap: 10px;
  flex: none;
}

.global-search {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  width: clamp(240px, 26vw, 340px);
  height: 36px;
  padding: 0 12px;
  border-radius: var(--r-md);
  background: var(--bg-canvas);
  border: 1px solid transparent;
  color: var(--text-tertiary);
  font-family: inherit;
  font-size: 13px;
  font-weight: 400;
  cursor: pointer;
  box-sizing: border-box;
  transition: border-color 120ms var(--ease-quick), background-color 120ms var(--ease-quick);
}

.global-search:hover {
  border-color: var(--border-default);
}

.search-ico {
  flex: none;
  color: var(--text-tertiary);
}

.search-placeholder {
  flex: 1;
  text-align: left;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.topbar-icon-btn {
  position: relative;
  width: 36px;
  height: 36px;
  padding: 0;
  border-radius: var(--r-md);
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-secondary);
  display: grid;
  place-items: center;
  cursor: pointer;
  transition: background-color 140ms var(--ease-standard),
              color 140ms var(--ease-standard),
              border-color 140ms var(--ease-standard),
              transform var(--dur-instant) var(--ease-standard);
}

.topbar-icon-btn:active {
  transform: scale(0.95);
}

.topbar-icon-btn:hover {
  background: var(--surface-recessed);
  color: var(--text-primary);
}

.topbar-icon-btn.active {
  background: var(--surface-recessed);
  color: var(--text-primary);
}

.topbar-icon-btn svg {
  flex: none;
}

.alert-dot {
  position: absolute;
  top: 7px;
  right: 8px;
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--err-dot);
  box-shadow: 0 0 0 2px var(--surface-sidebar);
}

.content {
  width: 100%;
  max-width: 2400px;
  margin-inline: auto;
  min-width: 0;
  flex: 1;
  padding: 20px 28px 32px;
  box-sizing: border-box;
}

.page-head {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 18px;
}

.page-title {
  min-width: 0;
}

.page-head h1 {
  margin: 0;
  font-size: 24px;
  font-weight: 600;
  letter-spacing: -0.02em;
  line-height: 32px;
  color: var(--text-primary);
}

.page-head p {
  margin: 4px 0 0;
  color: var(--text-tertiary);
  font-size: 13px;
  font-weight: 400;
  line-height: 18px;
}

.page-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.page-actions > * {
  /* 只能用 backwards：用 both 会一直压住禁用按钮的半透明 */
  animation: actions-in var(--dur-fast) var(--ease-enter) backwards;
}

@keyframes actions-in {
  from {
    opacity: 0;
    transform: translate3d(0, 3px, 0);
  }
  to {
    opacity: 1;
    transform: translate3d(0, 0, 0);
  }
}

.skip-link {
  position: absolute;
  left: 16px;
  top: -48px;
  z-index: 60;
  padding: 8px 12px;
  border-radius: var(--r-md);
  background: var(--primary-bg);
  color: var(--primary-ink);
  text-decoration: none;
  font-size: 13px;
  font-weight: 500;
}

.skip-link:focus {
  top: 12px;
}

/* 页面内容、面包屑与页头微动效：采用无阻塞 CSS 关键帧入场，旧路由同步卸载 Teleport 后立即挂载新页，彻底杜绝 out-in 过渡卡死 */
.page-stage {
  min-width: 0;
  animation: page-switch-in 200ms var(--ease-enter);
}

@keyframes page-switch-in {
  from {
    opacity: 0;
    transform: translate3d(0, 6px, 0);
  }
  to {
    opacity: 1;
    transform: none;
  }
}

.bc-current,
.page-title {
  animation: head-switch-in var(--dur-fast) var(--ease-enter);
}

@keyframes head-switch-in {
  from {
    opacity: 0;
    transform: translate3d(6px, 0, 0);
  }
  to {
    opacity: 1;
    transform: none;
  }
}

.login-shell,
.shell {
  animation: shell-fade-in 180ms var(--ease-enter);
}

@keyframes shell-fade-in {
  from {
    opacity: 0;
  }
  to {
    opacity: 1;
  }
}

@media (max-width: 960px) {
  .topbar {
    padding: 0 18px;
  }
  .content {
    padding: 16px 18px 28px;
  }
  .global-search {
    width: 210px;
  }
}

.mobile-menu-btn {
  display: none;
}

@media (max-width: 767px) {
  .shell {
    grid-template-columns: minmax(0, 1fr);
  }
  .sidebar {
    position: fixed;
    left: 0;
    width: 264px;
    z-index: 60;
    transform: translateX(-100%);
    transition: transform var(--dur-base) var(--ease-standard);
  }
  .shell.nav-open .sidebar {
    transform: none;
    box-shadow: var(--shadow-overlay);
  }
  .nav-scrim {
    position: fixed;
    inset: 0;
    z-index: 55;
    background: var(--backdrop-scrim);
  }
  .topbar {
    padding: 0 12px;
    gap: 8px;
  }
  .mobile-menu-btn {
    display: grid;
    flex: none;
  }
  .breadcrumb {
    flex: 1;
  }
  .bc-group,
  .bc-sep,
  .global-search .search-placeholder,
  .global-search kbd {
    display: none;
  }
  .topbar-right {
    gap: 4px;
  }
  .global-search {
    width: 36px;
    padding: 0;
    justify-content: center;
    background: transparent;
  }
  .content {
    padding: 16px 14px 28px;
  }
  .page-head {
    flex-direction: column;
    align-items: stretch;
    gap: 12px;
  }
}

@media (prefers-reduced-motion: reduce) {
  .page-stage,
  .bc-current,
  .page-title,
  .login-shell,
  .shell {
    animation: none;
  }
}
</style>
