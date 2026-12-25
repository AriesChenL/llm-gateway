<script setup lang="ts">
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { PhArrowRight, PhLock, PhMoon, PhSun, PhWarningCircle } from '@phosphor-icons/vue'
import { adminToken, api } from '../api'
import { APP_NAME, APP_SUBTITLE } from '../constants/brand'
import { isDark, toggleTheme } from '../theme'
import BrandLogo from '../components/BrandLogo.vue'
import CosmosBackdrop from '../components/CosmosBackdrop.vue'

const router = useRouter()
const route = useRoute()
const token = ref('')
const loading = ref(false)
const error = ref('')
const inputRef = ref<{ select: () => void } | null>(null)
const host = location.host

const cardRef = ref<HTMLElement | null>(null)

/** 卡片边框靠近光的一侧跟着亮起来。 */
function onLight(x: number, y: number) {
  const card = cardRef.value
  if (!card) return
  const box = card.getBoundingClientRect()
  card.style.setProperty('--x', `${x - box.left}px`)
  card.style.setProperty('--y', `${y - box.top}px`)
}

/** 登录后回到原来要去的页面；只接受站内路径，防止被带去外部地址。 */
function redirectTarget(): string | null {
  const to = route.query.redirect
  return typeof to === 'string' && /^\/(?![/\\])/.test(to) && !to.startsWith('/login') ? to : null
}

async function login() {
  const value = token.value.trim()
  if (loading.value) return
  if (!value) {
    error.value = '请输入 Token'
    return
  }
  error.value = ''
  loading.value = true
  adminToken.set(value)
  try {
    // 还没有任何渠道说明是第一次用，直接带去配置
    const channels = await api<unknown[]>('GET', '/channels')
    await router.push(channels.length ? redirectTarget() ?? '/stats' : '/setup')
  } catch {
    // 401 时 api() 会清掉 token；其他失败也不能留着没验证过的 token
    error.value = adminToken.get() ? '暂时连不上网关，请稍后重试' : 'Token 不正确，请检查后重试'
    adminToken.clear()
    inputRef.value?.select()
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <main class="login">
    <CosmosBackdrop @light="onLight" />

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

    <section ref="cardRef" class="card">
      <BrandLogo :size="44" />
      <h1>{{ APP_NAME }}</h1>
      <p class="sub">用管理员 Token 登录{{ APP_SUBTITLE }}</p>
      <el-form @submit.prevent="login">
        <label class="lbl" for="admin-token">管理员 Token</label>
        <el-input
          id="admin-token"
          ref="inputRef"
          v-model="token"
          type="password"
          show-password
          size="large"
          autofocus
          autocomplete="current-password"
          :class="{ 'is-wrong': error }"
          :aria-invalid="Boolean(error)"
          aria-describedby="admin-token-hint"
          @input="error = ''"
        >
          <template #prefix><PhLock :size="16" /></template>
        </el-input>
        <p id="admin-token-hint" class="hint" :class="{ wrong: error }" role="status">
          <template v-if="error"><PhWarningCircle :size="14" weight="fill" />{{ error }}</template>
          <template v-else>部署时在 .env 里设置的 <code class="mono">GATEWAY_ADMIN_TOKEN</code></template>
        </p>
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
  --card-bg: #FFFFFF;
  --card-line: rgba(148, 163, 184, 0.35);
  --card-lit: rgba(5, 150, 105, 0.75);
  --card-shadow: 0 24px 60px -18px rgba(15, 23, 42, 0.28);

  position: relative;
  isolation: isolate;
  overflow: hidden;
  min-height: 100dvh;
  display: grid;
  place-items: center;
  padding: 24px;
  box-sizing: border-box;
}

html.dark .login {
  --card-bg: #0A0C11;
  --card-line: rgba(255, 255, 255, 0.07);
  --card-lit: rgba(167, 243, 208, 0.85);
  --card-shadow: 0 32px 80px -20px #000;
}

@keyframes rise { from { opacity: 0; transform: translate3d(0, 14px, 0); } }

/* ---------- 卡片 ---------- */

.card {
  position: relative;
  width: min(400px, 100%);
  border-radius: 22px;
  padding: 36px 32px 22px;
  box-sizing: border-box;
  background: var(--card-bg);
  border: 1px solid var(--card-line);
  box-shadow: var(--card-shadow);
  animation: rise 620ms var(--ease-enter) 120ms both;
}

/* 只画边框那一圈：被光照到的一段发亮 */
.card::before {
  content: '';
  position: absolute;
  inset: -1px;
  padding: 1px;
  border-radius: inherit;
  pointer-events: none;
  background: radial-gradient(300px circle at var(--x, 50%) var(--y, 0), var(--card-lit), transparent);
  -webkit-mask: linear-gradient(#000 0 0) content-box exclude, linear-gradient(#000 0 0);
  mask: linear-gradient(#000 0 0) content-box exclude, linear-gradient(#000 0 0);
}

h1 {
  margin: 22px 0 4px;
  font-size: 26px;
  font-weight: 600;
  line-height: 32px;
  letter-spacing: -0.03em;
  color: var(--text-primary);
}

.sub {
  margin: 0 0 28px;
  color: var(--text-secondary);
  font-size: 14px;
  line-height: 20px;
}

.lbl {
  display: block;
  margin-bottom: 8px;
  font-size: 13px;
  font-weight: 500;
  color: var(--text-primary);
}

.is-wrong :deep(.el-input__wrapper) {
  box-shadow: 0 0 0 1px var(--err-dot) inset, var(--err-ring);
}

.hint {
  display: flex;
  align-items: center;
  gap: 5px;
  min-height: 18px;
  margin: 8px 0 0;
  font-size: 12px;
  line-height: 18px;
  color: var(--text-tertiary);
}

.hint.wrong {
  color: var(--err-text);
}

.submit {
  width: 100%;
  margin-top: 22px;
}

footer {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  margin-top: 22px;
  font-family: var(--font-mono);
  font-size: 12px;
  color: var(--text-tertiary);
}

.dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--brand-accent);
}

.theme-btn {
  position: fixed;
  top: 20px;
  right: 20px;
  width: 36px;
  height: 36px;
  padding: 0;
  border-radius: var(--r-md);
  border: 1px solid var(--card-line);
  background: var(--card-bg);
  box-shadow: var(--shadow-control);
  display: grid;
  place-items: center;
  cursor: pointer;
  color: var(--text-primary);
  transition: border-color 140ms var(--ease-standard), transform var(--dur-instant) var(--ease-standard);
}

.theme-btn:hover { border-color: var(--border-strong); }
.theme-btn:active { transform: scale(0.94); }

.theme-btn:focus-visible {
  outline: none;
  box-shadow: var(--accent-ring);
}

.theme-btn .sun { color: var(--warn-dot); }
.theme-btn .moon { color: var(--brand-accent); }

@media (max-width: 767px) {
  .card { padding: 30px 24px 20px; }
}

@media (prefers-reduced-motion: reduce) {
  .card { animation: none; }
}
</style>
