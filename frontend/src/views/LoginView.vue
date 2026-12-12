<script setup lang="ts">
import { ref } from 'vue'
import { useRouter } from 'vue-router'
import { PhHexagon, PhLock, PhArrowRight, PhSun, PhMoon } from '@phosphor-icons/vue'
import { adminToken, api } from '../api'
import { isDark, toggleTheme } from '../theme'

const router = useRouter()
const token = ref('')
const loading = ref(false)
const host = location.host

async function login() {
  if (!token.value.trim()) return
  adminToken.set(token.value.trim())
  loading.value = true
  try {
    await api('GET', '/models')
    router.push('/stats')
  } catch {
    // api() 已经清掉 token 并提示了原因
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <main class="login">
    <button
      type="button"
      class="theme-btn glass-l2"
      :title="isDark ? '当前深色模式，点击切换浅色' : '当前浅色模式，点击切换深色'"
      :aria-label="isDark ? '切换到浅色模式' : '切换到深色模式'"
      @click="toggleTheme"
    >
      <transition name="theme-icon" mode="out-in">
        <PhMoon v-if="isDark" key="moon" :size="16" weight="fill" class="theme-btn__icon moon" />
        <PhSun v-else key="sun" :size="16" weight="fill" class="theme-btn__icon sun" />
      </transition>
    </button>
    <section class="card glass-l3">
      <span class="mark" aria-hidden="true"><PhHexagon :size="22" weight="bold" /></span>
      <h1>LLM Gateway</h1>
      <p class="sub">使用部署时配置的管理员 Token 登录控制台</p>
      <el-form @submit.prevent="login">
        <div class="lbl"><label for="admin-token">管理员 Token</label><span class="mono">GATEWAY_ADMIN_TOKEN</span></div>
        <el-input id="admin-token" v-model="token" type="password" show-password size="large" aria-label="管理员 Token" autofocus>
          <template #prefix><PhLock :size="14" /></template>
        </el-input>
        <el-button type="primary" native-type="submit" size="large" :loading="loading" class="submit">
          登录管理后台<PhArrowRight :size="14" />
        </el-button>
      </el-form>
      <footer><i class="dot" />{{ host }}</footer>
    </section>
  </main>
</template>

<style scoped>
.login { min-height: 100dvh; display: grid; place-items: center; padding: 24px; box-sizing: border-box;
  background-image: linear-gradient(var(--border-subtle) 1px, transparent 1px), linear-gradient(90deg, var(--border-subtle) 1px, transparent 1px);
  background-size: 48px 48px; }
.theme-btn {
  position: fixed; top: 16px; right: 16px; width: 32px; height: 32px; padding: 0; border-radius: var(--r-md);
  display: grid; place-items: center; cursor: pointer; color: var(--text-primary);
  transition: background-color 120ms var(--ease-quick), border-color 120ms var(--ease-quick);
}
.theme-btn:hover { background: var(--surface-input-hover); border-color: var(--border-strong); }
.theme-btn:focus-visible { outline: none; box-shadow: var(--accent-ring); }
.theme-btn .sun { color: var(--warn-solid); }
.theme-btn .moon { color: var(--pager-active-text); }
.theme-icon-enter-active,
.theme-icon-leave-active {
  transition: opacity 150ms var(--ease-quick), transform 220ms cubic-bezier(0.22, 1, 0.36, 1) !important;
}
.theme-icon-enter-from { opacity: 0; transform: scale(0.72) rotate(-25deg); }
.theme-icon-leave-to { opacity: 0; transform: scale(0.72) rotate(25deg); }
.card { width: min(390px, 100%); border-radius: var(--r-modal); padding: 32px 30px 20px; box-sizing: border-box; }
.mark { width: 42px; height: 42px; border-radius: var(--r-lg); display: grid; place-items: center; color: var(--accent-ink); background: var(--accent); }
h1 { margin: 18px 0 6px; font-size: 21px; font-weight: 650; letter-spacing: -0.02em; }
.sub { margin: 0 0 22px; color: var(--text-secondary); font-size: 13px; }
.lbl { display: flex; justify-content: space-between; align-items: baseline; margin-bottom: 8px; font-size: 12.5px; font-weight: 600; }
.lbl span { font-size: 11px; font-weight: 500; color: var(--text-tertiary); }
.submit { width: 100%; margin-top: 18px; }
.submit :deep(span) { display: inline-flex; align-items: center; gap: 6px; }
footer { display: flex; align-items: center; gap: 7px; margin-top: 20px; padding-top: 14px; border-top: 1px solid var(--border-subtle);
  font-size: 12px; color: var(--text-tertiary); }
.dot { width: 6px; height: 6px; border-radius: 50%; background: var(--ok-solid); }
</style>
