<script setup lang="ts">
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { PhArrowRight, PhLock, PhMoon, PhSun, PhWarningCircle } from '@phosphor-icons/vue'
import { adminToken, api } from '../api'
import { APP_NAME, APP_SUBTITLE } from '../constants/brand'
import { isDark, toggleTheme } from '../theme'
import BrandLogo from '../components/BrandLogo.vue'

const router = useRouter()
const route = useRoute()
const token = ref('')
const loading = ref(false)
const error = ref('')
const inputRef = ref<{ select: () => void } | null>(null)
const host = location.host

/** 背景里汇入网关的上游线路，与品牌图标同一个意思：多路进、一路出。 */
const INFLOWS = [
  'M-40 120C260 120 380 450 720 450',
  'M-40 300C220 300 420 450 720 450',
  'M-40 470C240 470 460 450 720 450',
  'M-40 640C220 640 420 450 720 450',
  'M-40 800C260 800 380 450 720 450',
]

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
    <div class="scene" aria-hidden="true">
      <i class="wash wash-a" />
      <i class="wash wash-b" />
      <i class="wash wash-c" />
      <svg class="streams" viewBox="0 0 1440 900" preserveAspectRatio="xMidYMid slice" fill="none">
        <defs>
          <linearGradient id="login-in" gradientUnits="userSpaceOnUse" x1="0" y1="0" x2="720" y2="0">
            <stop offset="0" class="stop-edge" />
            <stop offset="1" class="stop-core" />
          </linearGradient>
          <linearGradient id="login-out" gradientUnits="userSpaceOnUse" x1="720" y1="0" x2="1440" y2="0">
            <stop offset="0" class="stop-core" />
            <stop offset="1" class="stop-edge" />
          </linearGradient>
        </defs>
        <g stroke="url(#login-in)">
          <path v-for="d in INFLOWS" :key="d" :d="d" />
        </g>
        <!-- 纯水平线的渐变包围盒高度为 0，留半个像素的起伏才画得出来 -->
        <path d="M720 450C960 450.5 1200 450 1480 450" stroke="url(#login-out)" />
        <g class="pulses">
          <path v-for="(d, i) in INFLOWS" :key="d" :d="d" pathLength="100" :style="{ animationDelay: `${i * -1.7}s` }" />
          <path d="M720 450C960 450.5 1200 450 1480 450" pathLength="100" class="out" />
        </g>
      </svg>
      <div class="halo">
        <i class="halo-glow" />
        <i class="halo-ring" />
      </div>
      <i class="grain" />
    </div>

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
/* 浅色：晨光，薄荷与天蓝打底，一点暖橘 */
.login {
  --glow-1: #6EE7B7;
  --glow-2: #7DD3FC;
  --glow-3: #FDBA74;
  --wash-alpha: 0.5;
  --halo-alpha: 0.8;
  --ring-line: rgba(255, 255, 255, 0.95);
  --stream-core: #34D399;
  --stream-edge: #CBD5E1;
  --pulse: #059669;
  --grain-alpha: 0.3;
  --card-bg: #FFFFFF;
  --card-line: rgba(255, 255, 255, 0.9);
  --card-shadow: 0 24px 60px -16px rgba(15, 80, 60, 0.22), 0 2px 6px rgba(16, 24, 40, 0.04);

  position: relative;
  isolation: isolate;
  overflow: hidden;
  min-height: 100dvh;
  display: grid;
  place-items: center;
  padding: 24px;
  box-sizing: border-box;
}

/* 深色：暗场里的翡翠辉光，暖色只留一丝 */
html.dark .login {
  --glow-1: #10B981;
  --glow-2: #0EA5E9;
  --glow-3: #D97706;
  --wash-alpha: 0.17;
  --halo-alpha: 0.72;
  --ring-line: rgba(167, 243, 208, 0.5);
  --stream-core: #10B981;
  --stream-edge: rgba(148, 163, 184, 0.16);
  --pulse: #A7F3D0;
  --grain-alpha: 0.4;
  --card-bg: #11141B;
  --card-line: rgba(255, 255, 255, 0.1);
  --card-shadow: 0 32px 80px -20px rgba(0, 0, 0, 0.8), inset 0 1px 0 rgba(255, 255, 255, 0.06);
}

/* ---------- 光晕场景：模糊层只做位移与旋转，由合成器处理，不逐帧重绘 ---------- */

.scene {
  position: absolute;
  inset: 0;
  z-index: -1;
  pointer-events: none;
  background: var(--bg-canvas); /* 噪点要和底色混合，底色得在同一层 */
}

.scene i {
  position: absolute;
  display: block;
}

.wash {
  width: 60vmax;
  height: 60vmax;
  border-radius: 50%;
  opacity: var(--wash-alpha);
  background: radial-gradient(closest-side, var(--c), transparent);
  animation: drift 26s ease-in-out infinite alternate;
}

.wash-a { --c: var(--glow-1); left: -18vmax; top: -22vmax; }
.wash-b { --c: var(--glow-2); right: -20vmax; top: -10vmax; animation-duration: 32s; animation-delay: -8s; }
.wash-c { --c: var(--glow-3); left: 28vw; bottom: -44vmax; animation-duration: 38s; animation-delay: -16s; }

.streams {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  stroke-width: 1.25;
}

.stop-core { stop-color: var(--stream-core); }
.stop-edge { stop-color: var(--stream-edge); }

.pulses path {
  stroke: var(--pulse);
  stroke-width: 2;
  stroke-linecap: round;
  stroke-dasharray: 3 200;
  stroke-dashoffset: 3;
  animation: flow 8.5s linear infinite;
}

.pulses .out {
  animation-duration: 3.4s;
}

.halo {
  --d: min(780px, 178vw);
  position: absolute;
  left: 50%;
  top: 50%;
  width: var(--d);
  height: var(--d);
  margin: calc(var(--d) / -2) 0 0 calc(var(--d) / -2);
  animation: bloom 1100ms var(--ease-enter) both;
}

.halo i {
  inset: 0;
  border-radius: 50%;
}

.halo-glow {
  opacity: var(--halo-alpha);
  background: conic-gradient(from 210deg, var(--glow-1), var(--glow-2) 28%, transparent 46%, var(--glow-3) 62%, transparent 74%, var(--glow-1));
  -webkit-mask: radial-gradient(closest-side, transparent 58%, #000 76%, transparent 94%);
  mask: radial-gradient(closest-side, transparent 58%, #000 76%, transparent 94%);
  filter: blur(22px);
  will-change: transform;
  animation: spin 48s linear infinite;
}

.halo-ring {
  background: conic-gradient(from 20deg, var(--ring-line), transparent 30%, var(--ring-line) 55%, transparent 80%, var(--ring-line));
  -webkit-mask: radial-gradient(closest-side, transparent calc(80% - 1.5px), #000 80%, transparent calc(80% + 1.5px));
  mask: radial-gradient(closest-side, transparent calc(80% - 1.5px), #000 80%, transparent calc(80% + 1.5px));
  animation: spin 70s linear infinite reverse;
}

/* 细噪点打散大面积渐变的色带 */
.grain {
  inset: 0;
  opacity: var(--grain-alpha);
  mix-blend-mode: soft-light;
  background-image: url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' width='160' height='160'%3E%3Cfilter id='n'%3E%3CfeTurbulence type='fractalNoise' baseFrequency='.9' numOctaves='2' stitchTiles='stitch'/%3E%3CfeColorMatrix values='0 0 0 0 .5 0 0 0 0 .5 0 0 0 0 .5 0 0 0 .9 0'/%3E%3C/filter%3E%3Crect width='160' height='160' filter='url(%23n)'/%3E%3C/svg%3E");
}

@keyframes drift { to { transform: translate3d(5vmax, 4vmax, 0) scale(1.08); } }
@keyframes spin { to { transform: rotate(360deg); } }
@keyframes flow { to { stroke-dashoffset: -100; } }
@keyframes bloom { from { opacity: 0; transform: scale(0.86); } }
@keyframes rise { from { opacity: 0; transform: translate3d(0, 14px, 0); } }

/* ---------- 卡片 ---------- */

.card {
  width: min(400px, 100%);
  border-radius: 22px;
  padding: 36px 32px 22px;
  box-sizing: border-box;
  background: var(--card-bg);
  border: 1px solid var(--card-line);
  box-shadow: var(--card-shadow);
  animation: rise 620ms var(--ease-enter) 120ms both;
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
  .streams { display: none; }
  .card { padding: 30px 24px 20px; }
}

@media (prefers-reduced-motion: reduce) {
  .wash, .halo, .halo i, .card { animation: none; }
  .pulses { display: none; }
}
</style>
