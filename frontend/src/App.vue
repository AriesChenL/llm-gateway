<script setup lang="ts">
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { PhChartLineUp, PhListMagnifyingGlass, PhPlugs, PhCurrencyDollar, PhUsers, PhKey, PhSignOut } from '@phosphor-icons/vue'
import { adminToken } from './api'
import CommandPalette from './components/CommandPalette.vue'

const route = useRoute()
const paletteOpen = ref(false)
const isMac = navigator.platform.toLowerCase().includes('mac')
const router = useRouter()

const menu = [
  { path: '/stats', label: '监控统计', icon: PhChartLineUp },
  { path: '/logs', label: '请求 Trace', icon: PhListMagnifyingGlass },
  { path: '/channels', label: '渠道', icon: PhPlugs },
  { path: '/models', label: '模型价格', icon: PhCurrencyDollar },
  { path: '/keys', label: 'API Key', icon: PhKey },
  { path: '/users', label: '用户', icon: PhUsers },
]

function logout() {
  adminToken.clear()
  router.push('/login')
}
</script>

<template>
  <div class="backdrop" aria-hidden="true">
    <span class="blob a" /><span class="blob b" /><span class="blob c" />
  </div>
  <div class="grain" aria-hidden="true" />

  <router-view v-if="route.path === '/login'" />
  <div v-else class="shell">
    <a class="skip-link" href="#main">跳到主要内容</a>
    <aside class="sidebar glass">
      <div class="brand">
        <span class="mark" aria-hidden="true">G</span>
        <div>
          <div class="brand-name">LLM Gateway</div>
          <div class="brand-sub">管理后台</div>
        </div>
      </div>
      <button type="button" class="palette-trigger" @click="paletteOpen = true">
        <span>搜索或跳转…</span><kbd>{{ isMac ? '⌘' : 'Ctrl' }} K</kbd>
      </button>
      <nav class="nav" aria-label="主导航">
        <router-link v-for="m in menu" :key="m.path" :to="m.path" class="nav-item"
          :class="{ active: route.path === m.path }">
          <component :is="m.icon" :size="18" :weight="route.path === m.path ? 'fill' : 'regular'" />
          <span>{{ m.label }}</span>
        </router-link>
      </nav>
      <button class="nav-item logout" type="button" @click="logout">
        <PhSignOut :size="18" />
        <span>退出</span>
      </button>
    </aside>

    <main id="main" class="content">
      <header class="page-head">
        <h1>{{ route.meta.title }}</h1>
        <p v-if="route.meta.subtitle">{{ route.meta.subtitle }}</p>
      </header>
      <router-view v-slot="{ Component }">
        <transition name="page" mode="out-in">
          <component :is="Component" :key="route.path" />
        </transition>
      </router-view>
    </main>
    <CommandPalette v-model="paletteOpen" />
  </div>
</template>

<style>
.shell {
  position: relative;
  z-index: 2;
  display: grid;
  grid-template-columns: 236px minmax(0, 1fr);
  gap: 20px;
  min-height: 100dvh;
  padding: 16px 20px 16px 16px;
  box-sizing: border-box;
}

.sidebar {
  position: sticky;
  top: 16px;
  height: calc(100dvh - 32px);
  border-radius: var(--radius-lg);
  padding: 18px 12px 12px;
  display: flex;
  flex-direction: column;
  box-sizing: border-box;
}

.brand { display: flex; align-items: center; gap: 12px; padding: 4px 8px 22px; }
.brand .mark {
  width: 36px;
  height: 36px;
  border-radius: 11px;
  display: grid;
  place-items: center;
  font-family: var(--font-mono);
  font-weight: 600;
  color: var(--accent-ink);
  background: linear-gradient(145deg, color-mix(in srgb, var(--accent) 80%, white), var(--accent));
  box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.45), 0 6px 16px -6px color-mix(in srgb, var(--accent) 70%, transparent);
}
.brand-name { font-weight: 600; letter-spacing: -0.02em; font-size: 15px; }
.brand-sub { font-size: 12px; color: var(--ink-3); margin-top: 1px; }

.nav { display: flex; flex-direction: column; gap: 2px; flex: 1; }

.palette-trigger {
  display: flex; align-items: center; justify-content: space-between; margin: 0 2px 14px; padding: 8px 10px;
  border-radius: 11px; border: 1px solid var(--glass-hairline); background: var(--field-bg); color: var(--ink-3);
  font: inherit; font-size: 13px; cursor: pointer; transition: border-color 0.2s ease;
}
.palette-trigger:hover { border-color: color-mix(in srgb, var(--ink) 18%, transparent); }
.palette-trigger kbd {
  font-family: var(--font-mono); font-size: 11px; padding: 1px 6px; border-radius: 6px;
  border: 1px solid var(--glass-hairline); background: color-mix(in srgb, var(--ink) 4%, transparent);
}

.nav-item {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 9px 12px;
  border-radius: 12px;
  color: var(--ink-2);
  text-decoration: none;
  font-size: 14px;
  font-weight: 500;
  border: 1px solid transparent;
  background: none;
  cursor: pointer;
  font-family: inherit;
  transition: background-color 0.2s ease, color 0.2s ease, transform 0.25s var(--ease-spring);
}
.nav-item:hover { background: color-mix(in srgb, var(--ink) 5%, transparent); color: var(--ink); }
.nav-item:active { transform: scale(0.98); }
.nav-item.active {
  color: var(--accent);
  background: color-mix(in srgb, var(--accent) 12%, var(--glass-bg-strong));
  border-color: var(--glass-border);
  box-shadow: var(--glass-highlight), 0 4px 14px -8px color-mix(in srgb, var(--accent) 60%, transparent);
}
.logout { margin-top: 8px; width: 100%; }

.content { min-width: 0; max-width: 1440px; padding: 10px 4px 32px; }

.page-head { padding: 8px 4px 20px; }
.page-head h1 { margin: 0; font-size: 28px; font-weight: 600; letter-spacing: -0.03em; line-height: 1.15; }
.page-head p { margin: 6px 0 0; color: var(--ink-3); font-size: 14px; }

.skip-link {
  position: absolute;
  left: 16px;
  top: -40px;
  z-index: 10;
  padding: 8px 12px;
  border-radius: 10px;
  background: var(--accent);
  color: var(--accent-ink);
  text-decoration: none;
}
.skip-link:focus { top: 12px; }

.page-enter-active,
.page-leave-active { transition: opacity 0.22s ease, transform 0.32s var(--ease-spring); }
.page-enter-from { opacity: 0; transform: translateY(8px); }
.page-leave-to { opacity: 0; transform: translateY(-4px); }
</style>
