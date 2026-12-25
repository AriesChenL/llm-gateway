<script setup lang="ts">
import { ref } from 'vue'
import { useRouter } from 'vue-router'
import { PhLock, PhArrowRight, PhSun, PhMoon } from '@phosphor-icons/vue'
import { adminToken, api } from '../api'
import { APP_NAME, APP_SUBTITLE } from '../constants/brand'
import { isDark, toggleTheme } from '../theme'
import BrandLogo from '../components/BrandLogo.vue'

const router = useRouter()
const token = ref('')
const loading = ref(false)
const host = location.host

async function login() {
  if (!token.value.trim()) return
  adminToken.set(token.value.trim())
  loading.value = true
  try {
    // 还没有任何渠道说明是第一次用，直接带去配置
    const channels = await api<unknown[]>('GET', '/channels')
    router.push(channels.length ? '/stats' : '/setup')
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
      class="theme-btn"
      :title="isDark ? '当前深色模式，点击切换浅色' : '当前浅色模式，点击切换深色'"
      :aria-label="isDark ? '切换到浅色模式' : '切换到深色模式'"
      @click="toggleTheme"
    >
      <Transition name="icon-swap" mode="out-in">
        <PhMoon v-if="isDark" key="moon" :size="18" weight="fill" class="theme-btn__icon moon" />
        <PhSun v-else key="sun" :size="18" weight="fill" class="theme-btn__icon sun" />
      </Transition>
    </button>

    <section class="card">
      <BrandLogo :size="44" />
      <h1>{{ APP_NAME }}</h1>
      <p class="sub">使用部署时配置的管理员 Token 登录{{ APP_SUBTITLE }}</p>
      <el-form @submit.prevent="login">
        <div class="lbl"><label for="admin-token">管理员 Token</label><span class="mono">GATEWAY_ADMIN_TOKEN</span></div>
        <el-input id="admin-token" v-model="token" type="password" show-password size="large" aria-label="管理员 Token" autofocus>
          <template #prefix><PhLock :size="16" /></template>
        </el-input>
        <el-button type="primary" native-type="submit" size="large" :loading="loading" class="submit">
          登录{{ APP_SUBTITLE }}<PhArrowRight :size="16" />
        </el-button>
      </el-form>
      <footer><i class="dot" />{{ host }}</footer>
    </section>
  </main>
</template>

<style scoped>
.login {
  min-height: 100dvh;
  display: grid;
  place-items: center;
  padding: 24px;
  box-sizing: border-box;
  background: var(--bg-canvas);
}

.theme-btn {
  position: fixed;
  top: 20px;
  right: 20px;
  width: 36px;
  height: 36px;
  padding: 0;
  border-radius: var(--r-md);
  border: 1px solid var(--border-default);
  background: var(--surface-card);
  box-shadow: var(--shadow-control);
  display: grid;
  place-items: center;
  cursor: pointer;
  color: var(--text-primary);
  transition: background-color 140ms var(--ease-standard),
              border-color 140ms var(--ease-standard),
              transform var(--dur-instant) var(--ease-standard);
}

.theme-btn:hover {
  background: var(--surface-card-nested);
  border-color: var(--border-strong);
}

.theme-btn:active {
  transform: scale(0.94);
}

.theme-btn:focus-visible {
  outline: none;
  box-shadow: var(--accent-ring);
}

.theme-btn .sun { color: var(--warn-dot); }
.theme-btn .moon { color: var(--accent); }

.card {
  width: min(420px, 100%);
  border-radius: var(--r-modal);
  padding: 36px 32px 24px;
  box-sizing: border-box;
  background: var(--surface-card);
  border: 1px solid var(--border-subtle);
  box-shadow: var(--shadow-overlay);
}

h1 {
  margin: 20px 0 6px;
  font-size: 22px;
  font-weight: 600;
  line-height: 28px;
  letter-spacing: -0.02em;
  color: var(--text-primary);
}

.sub {
  margin: 0 0 24px;
  color: var(--text-tertiary);
  font-size: 13px;
  font-weight: 400;
}

.lbl {
  display: flex;
  justify-content: space-between;
  align-items: baseline;
  margin-bottom: 8px;
  font-size: 13px;
  font-weight: 500;
  color: var(--text-primary);
}

.lbl span {
  font-size: 11px;
  font-weight: 500;
  color: var(--text-tertiary);
}

.submit {
  width: 100%;
  margin-top: 20px;
}

.submit :deep(span) {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

footer {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 24px;
  padding-top: 16px;
  border-top: 1px solid var(--border-subtle);
  font-size: 12px;
  color: var(--text-tertiary);
}

.dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--ok-dot);
}
</style>
