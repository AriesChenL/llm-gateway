<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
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

/** 藏在黑暗里的线路，与品牌图标同一个意思：多路汇入，一路流出。 */
const STREAMS = [
  'M-40 120C260 120 380 450 720 450',
  'M-40 300C220 300 420 450 720 450',
  'M-40 470C240 470 460 450 720 450',
  'M-40 640C220 640 420 450 720 450',
  'M-40 800C260 800 380 450 720 450',
  'M720 450C960 450.5 1200 450 1480 450',
]

/** 固定种子的伪随机星点：每次打开都一样，前面一小部分平时就隐约可见。 */
const STARS = (() => {
  let seed = 20261225
  const next = () => (seed = (seed * 16807) % 2147483647) / 2147483647
  return Array.from({ length: 320 }, () => ({
    x: Math.round(next() * 1440),
    y: Math.round(next() * 900),
    r: +(0.5 + next() ** 3 * 1.7).toFixed(2),
    tone: next() > 0.82 ? 1 + Math.floor(next() * 3) : 0,
  }))
})()
const FAINT_STARS = STARS.slice(0, 70)

/* ---------- 手电筒：光束整体平移，里面的画面反向平移，只动 transform 不重绘 ---------- */

const beamRef = ref<HTMLElement | null>(null)
const revealRef = ref<HTMLElement | null>(null)
const cardRef = ref<HTMLElement | null>(null)
const calm = window.matchMedia('(prefers-reduced-motion: reduce)').matches
const pos = { x: innerWidth * 0.3, y: innerHeight * 0.26 }
const target = { ...pos }
let following = false
let frame = 0

function paint() {
  if (!beamRef.value || !revealRef.value || !cardRef.value) return
  beamRef.value.style.transform = `translate3d(${pos.x}px, ${pos.y}px, 0)`
  revealRef.value.style.transform = `translate3d(${-pos.x}px, ${-pos.y}px, 0)`
  // 卡片边框靠近光的一侧跟着亮起来
  const box = cardRef.value.getBoundingClientRect()
  cardRef.value.style.setProperty('--x', `${pos.x - box.left}px`)
  cardRef.value.style.setProperty('--y', `${pos.y - box.top}px`)
}

function tick(now: number) {
  frame = 0
  if (!following) {
    // 没有鼠标（或还没动过）时，光自己缓慢巡游
    target.x = innerWidth * (0.5 + 0.34 * Math.sin(now / 3100 - 1.2))
    target.y = innerHeight * (0.45 + 0.3 * Math.sin(now / 2300 - 0.6))
  }
  const ease = calm ? 1 : following ? 0.16 : 0.03
  pos.x += (target.x - pos.x) * ease
  pos.y += (target.y - pos.y) * ease
  paint()
  const settled = Math.abs(target.x - pos.x) + Math.abs(target.y - pos.y) < 0.2
  if (!settled || (!following && !calm)) frame = requestAnimationFrame(tick)
}

function onPointer(e: PointerEvent) {
  following = true
  target.x = e.clientX
  target.y = e.clientY
  if (!frame) frame = requestAnimationFrame(tick)
}

onMounted(() => {
  window.addEventListener('pointermove', onPointer, { passive: true })
  window.addEventListener('pointerdown', onPointer, { passive: true })
  paint()
  if (!calm) frame = requestAnimationFrame(tick)
})
onBeforeUnmount(() => {
  window.removeEventListener('pointermove', onPointer)
  window.removeEventListener('pointerdown', onPointer)
  cancelAnimationFrame(frame)
})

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
      <svg class="sky faint" viewBox="0 0 1440 900" preserveAspectRatio="xMidYMid slice">
        <circle v-for="(p, i) in FAINT_STARS" :key="i" :cx="p.x" :cy="p.y" :r="p.r" />
      </svg>
      <div ref="beamRef" class="beam">
        <i class="light" />
        <div ref="revealRef" class="reveal">
          <svg class="sky" viewBox="0 0 1440 900" preserveAspectRatio="xMidYMid slice">
            <circle v-for="(p, i) in STARS" :key="i" :cx="p.x" :cy="p.y" :r="p.r * 1.25" :class="`tone-${p.tone}`" />
            <g class="streams">
              <path v-for="d in STREAMS" :key="d" :d="d" />
            </g>
            <g class="pulses">
              <path v-for="(d, i) in STREAMS" :key="d" :d="d" pathLength="100" :style="{ animationDelay: `${i * -1.7}s` }" />
            </g>
          </svg>
        </div>
      </div>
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
/* 浅色：清晨的灰雾，光束是一团亮白，照出底下的颜色 */
.login {
  --space: #DFE3EA;
  --space-edge: #D3D8E1;
  --light: radial-gradient(closest-side, #FFFFFF 0%, rgba(255, 255, 255, 0.92) 26%, rgba(236, 253, 245, 0.6) 52%, rgba(255, 255, 255, 0) 100%);
  --star: #94A3B8;
  --tone-1: #059669;
  --tone-2: #0284C7;
  --tone-3: #D97706;
  --stream: rgba(5, 150, 105, 0.5);
  --pulse: #047857;
  --faint-alpha: 0.5;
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

/* 深色：近乎全黑的宇宙，中心比边缘只亮一点点 */
html.dark .login {
  --space: #06070B;
  --space-edge: #020204;
  --light: radial-gradient(closest-side, rgba(236, 255, 246, 0.42) 0%, rgba(190, 250, 220, 0.27) 14%, rgba(110, 231, 183, 0.15) 32%, rgba(45, 190, 170, 0.07) 54%, rgba(14, 165, 233, 0.025) 76%, rgba(14, 165, 233, 0) 100%);
  --star: #E2E8F0;
  --tone-1: #6EE7B7;
  --tone-2: #7DD3FC;
  --tone-3: #FCD34D;
  --stream: rgba(110, 231, 183, 0.55);
  --pulse: #ECFDF5;
  --faint-alpha: 0.2;
  --card-bg: #0A0C11;
  --card-line: rgba(255, 255, 255, 0.07);
  --card-lit: rgba(167, 243, 208, 0.85);
  --card-shadow: 0 32px 80px -20px #000;
}

/* ---------- 手电筒场景 ---------- */

.scene {
  position: absolute;
  inset: 0;
  z-index: -1;
  overflow: hidden;
  pointer-events: none;
  background: radial-gradient(ellipse at 50% 45%, var(--space), var(--space-edge) 75%);
}

.sky {
  display: block;
  width: 100%;
  height: 100%;
  fill: var(--star);
}

.faint { opacity: var(--faint-alpha); }

.beam {
  --r: 380px;
  position: absolute;
  left: calc(var(--r) * -1);
  top: calc(var(--r) * -1);
  width: calc(var(--r) * 2);
  height: calc(var(--r) * 2);
  overflow: hidden;
  -webkit-mask: radial-gradient(closest-side, #000 30%, rgba(0, 0, 0, 0.55) 62%, transparent);
  mask: radial-gradient(closest-side, #000 30%, rgba(0, 0, 0, 0.55) 62%, transparent);
  will-change: transform;
}

.light {
  position: absolute;
  inset: 0;
  background: var(--light);
}

.reveal {
  position: absolute;
  left: var(--r);
  top: var(--r);
  width: 100vw;
  height: 100dvh;
  will-change: transform;
}

.tone-1 { fill: var(--tone-1); }
.tone-2 { fill: var(--tone-2); }
.tone-3 { fill: var(--tone-3); }

.streams path {
  fill: none;
  stroke: var(--stream);
  stroke-width: 1.25;
}

.pulses path {
  fill: none;
  stroke: var(--pulse);
  stroke-width: 2;
  stroke-linecap: round;
  stroke-dasharray: 3 200;
  stroke-dashoffset: 3;
  animation: flow 8.5s linear infinite;
}

@keyframes flow { to { stroke-dashoffset: -100; } }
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
  .beam { --r: 260px; }
  .card { padding: 30px 24px 20px; }
}

@media (prefers-reduced-motion: reduce) {
  .card { animation: none; }
  .pulses { display: none; }
}
</style>
