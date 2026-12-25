<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { isDark } from '../theme'
import { createNebula } from './nebulaShader'

/**
 * 登录页背景：一片绕着中心缓慢旋转的星尘与星云，平时几乎看不见，光束照到哪里哪里显出来。
 * 星云由显卡计算（nebulaShader），星尘每帧重画，亮度都由离光的距离决定。
 */
const emit = defineEmits<{ light: [x: number, y: number] }>()

type Rgb = readonly [number, number, number]
const THEMES = {
  dark: {
    star: [[236, 242, 255], [150, 240, 205], [150, 214, 255], [255, 214, 150]] as Rgb[],
    faint: 0.13, lit: 1, halo: 1,
  },
  light: {
    star: [[100, 116, 139], [16, 150, 110], [14, 130, 200], [215, 130, 40]] as Rgb[],
    faint: 0.1, lit: 0.62, halo: 0.45,
  },
}
const palette = () => (isDark.value ? THEMES.dark : THEMES.light)

const nebulaRef = ref<HTMLCanvasElement | null>(null)
const dustRef = ref<HTMLCanvasElement | null>(null)

const calm = window.matchMedia('(prefers-reduced-motion: reduce)').matches
const pos = { x: innerWidth * 0.3, y: innerHeight * 0.26 }
const target = { ...pos }
let following = false
let frame = 0
let last = 0
let spin = 0
let nebula: ReturnType<typeof createNebula> = null

/** 固定种子，每次打开都是同一片星空。 */
function seeded(seed: number) {
  return () => (seed = (seed * 16807) % 2147483647) / 2147483647
}

// ---------- 星尘 ----------

interface Grain { r: number; a: number; size: number; glow: number; tone: number; phase: number; drift: number }

const GRAINS: Grain[] = (() => {
  const next = seeded(20261225)
  const gauss = () => (next() + next() + next() - 1.5) / 1.5
  return Array.from({ length: 2400 }, (_, i) => {
    // 前四分之三落在两条旋臂上，其余均匀散开当作远处的星
    const arm = i < 1800
    const r = arm ? 0.16 + 0.95 * next() ** 0.75 : Math.sqrt(next()) * 1.3
    const a = arm ? (i % 2) * Math.PI + r * 4.6 + gauss() * (0.75 - r * 0.25) : next() * Math.PI * 2
    const big = next() ** 9
    return {
      r, a,
      size: 0.55 + next() * 0.6 + big * 1.5,
      glow: 0.25 + next() * 0.55 + big * 0.6,
      tone: next() < 0.66 ? 0 : 1 + Math.floor(next() * 3),
      phase: next() * Math.PI * 2,
      drift: arm ? 0.011 / (0.35 + r) : 0.002,
    }
  })
})()

/** 最亮的那些带一圈柔光，提前画成小图，逐帧只贴图。 */
let halos: HTMLCanvasElement[] = []
function buildHalos() {
  const { star, halo } = palette()
  halos = star.map(([r, g, b]) => {
    const c = document.createElement('canvas')
    c.width = c.height = 48
    const ctx = c.getContext('2d')
    if (ctx) {
      const grad = ctx.createRadialGradient(24, 24, 0, 24, 24, 24)
      grad.addColorStop(0, `rgba(${r},${g},${b},.9)`)
      grad.addColorStop(0.12, `rgba(${r},${g},${b},${0.35 * halo})`)
      grad.addColorStop(0.45, `rgba(${r},${g},${b},${0.07 * halo})`)
      grad.addColorStop(1, `rgba(${r},${g},${b},0)`)
      ctx.fillStyle = grad
      ctx.fillRect(0, 0, 48, 48)
    }
    return c
  })
}

const TILT = -0.34
const FLAT = 0.52

function drawDust(now: number) {
  const canvas = dustRef.value
  const ctx = canvas?.getContext('2d')
  if (!canvas || !ctx) return
  const dpr = Math.min(devicePixelRatio || 1, 2)
  const w = innerWidth
  const h = innerHeight
  if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
    canvas.width = Math.round(w * dpr)
    canvas.height = Math.round(h * dpr)
  }
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0)
  ctx.clearRect(0, 0, w, h)
  const { star, faint, lit } = palette()
  const fills = star.map(([r, g, b]) => `rgb(${r},${g},${b})`)
  const reach = Math.max(w, h) * 0.6
  const sin = Math.sin(TILT)
  const cos = Math.cos(TILT)
  const spread = 2 * 210 ** 2
  for (const g of GRAINS) {
    const a = g.a + spin * g.drift
    const ex = Math.cos(a) * g.r * reach
    const ey = Math.sin(a) * g.r * reach * FLAT
    const x = w / 2 + ex * cos - ey * sin
    const y = h / 2 + ex * sin + ey * cos
    if (x < -20 || y < -20 || x > w + 20 || y > h + 20) continue
    const light = Math.exp(-((x - pos.x) ** 2 + (y - pos.y) ** 2) / spread)
    const twinkle = calm ? 1 : 0.8 + 0.2 * Math.sin(now / 900 + g.phase)
    const alpha = Math.min(1, g.glow * twinkle * (faint + lit * light))
    if (alpha < 0.02) continue
    ctx.globalAlpha = alpha
    if (g.size > 1.35) {
      const s = g.size * (9 + light * 5)
      ctx.drawImage(halos[g.tone], x - s / 2, y - s / 2, s, s)
    } else {
      ctx.fillStyle = fills[g.tone]
      ctx.fillRect(x - g.size / 2, y - g.size / 2, g.size, g.size)
    }
  }
  ctx.globalAlpha = 1
}

// ---------- 光束 ----------

function paint(now: number) {
  nebula?.({ ...pos, radius: innerWidth < 768 ? 300 : 460, time: spin, dark: isDark.value })
  drawDust(now)
  emit('light', pos.x, pos.y)
}

function tick(now: number) {
  const dt = Math.min(64, last ? now - last : 16)
  last = now
  spin += dt / 1000
  if (!following) {
    // 没有鼠标（或还没动过）时，光自己缓慢巡游
    target.x = innerWidth * (0.5 + 0.34 * Math.sin(now / 3100 - 1.2))
    target.y = innerHeight * (0.45 + 0.3 * Math.sin(now / 2300 - 0.6))
  }
  const ease = 1 - Math.exp(-dt / (following ? 95 : 520))
  pos.x += (target.x - pos.x) * ease
  pos.y += (target.y - pos.y) * ease
  paint(now)
  frame = requestAnimationFrame(tick)
}

function onPointer(e: PointerEvent) {
  following = true
  target.x = e.clientX
  target.y = e.clientY
  if (!calm) return
  Object.assign(pos, target)
  paint(0)
}

const redraw = () => paint(0)

onMounted(() => {
  buildHalos()
  if (nebulaRef.value) nebula = createNebula(nebulaRef.value)
  paint(0)
  window.addEventListener('pointermove', onPointer, { passive: true })
  window.addEventListener('pointerdown', onPointer, { passive: true })
  if (calm) window.addEventListener('resize', redraw)
  else frame = requestAnimationFrame(tick)
})
watch(isDark, () => {
  buildHalos()
  if (calm) redraw()
})
onBeforeUnmount(() => {
  window.removeEventListener('pointermove', onPointer)
  window.removeEventListener('pointerdown', onPointer)
  window.removeEventListener('resize', redraw)
  cancelAnimationFrame(frame)
})
</script>

<template>
  <div class="cosmos" aria-hidden="true">
    <canvas ref="nebulaRef" />
    <canvas ref="dustRef" />
  </div>
</template>

<style scoped>
.cosmos {
  position: absolute;
  inset: 0;
  z-index: -1;
  overflow: hidden;
  pointer-events: none;
  background: #DCE1E8;
}

html.dark .cosmos {
  background: #030407;
}

canvas {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
}
</style>
