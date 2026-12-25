<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import {
  PhArrowSquareOut,
  PhArrowsLeftRight,
  PhCaretDown,
  PhCaretLeft,
  PhCaretRight,
  PhCaretUp,
  PhCopy,
  PhFlask,
  PhGlobe,
  PhLightning,
  PhSidebarSimple,
  PhX,
} from '@phosphor-icons/vue'
import {
  copyText,
  fmtInt,
  fmtShortTime,
  type PlaygroundAttempt,
  type PlaygroundSseEvent,
} from '../api'
import { getIngressProtocolLabel, getProtocolDisplayName } from '../constants/protocols'
import {
  CACHE_HIT_RATE_BASELINE,
  calcCacheHitRate,
  calcTotalInputTokens,
  fmtMs,
  fmtPercent,
} from '../utils/format'
import {
  formatSseEvents,
  isKeySseEvent,
  type PlaygroundTurn,
} from '../utils/playgroundSse'
import { useSlidingIndicator } from '../composables/useSlidingIndicator'
import CodeBlock from './CodeBlock.vue'
import Money from './Money.vue'
import SegmentedControl from './SegmentedControl.vue'
import SmoothCollapse from './SmoothCollapse.vue'
import StatusBadge, { type BadgeKind } from './StatusBadge.vue'
import { attemptStatusBadge, statusKind } from './status'

export type { PlaygroundTurn }

const LIVE_SSE_WINDOW = 60
const LIVE_SSE_THROTTLE_MS = 250
const KEY_FRAMES_AUTO_THRESHOLD = 200
const SSE_PAGE_SIZE = 120
const SSE_LOAD_STEP = 200

const prettyJsonCache = new WeakMap<object, string>()

const props = withDefaults(defineProps<{
  turn: PlaygroundTurn | null
  turnIndex: number
  totalTurns: number
  mode?: 'panel' | 'drawer'
  active?: boolean
}>(), {
  mode: 'panel',
  active: true,
})

const emit = defineEmits<{
  prev: []
  next: []
  close: []
}>()

const router = useRouter()

const activeTab = ref<'request' | 'response'>('response')
const responseView = ref<'merged' | 'sse'>('merged')
const detailTabsRef = ref<HTMLElement | null>(null)
const keyFramesOnly = ref(false)
const sseDisplayLimit = ref(SSE_PAGE_SIZE)
const reqHeadersOpen = ref(false)
const resHeadersOpen = ref(false)
const attemptsOpen = ref(false)

const {
  style: detailBarStyle,
  ready: detailBarReady,
  visible: detailBarVisible,
} = useSlidingIndicator({
  container: detailTabsRef,
  activeKey: activeTab,
  activeSelector: '.underline-tab.active',
  axis: 'x',
})

/** 流式期 SSE 视图节流刷新计数（每 250ms 最多刷一次，且仅在 SSE Tab 激活时触发）。 */
const sseRenderTick = ref(0)
let sseThrottleTimer: ReturnType<typeof setTimeout> | null = null
let lastSseRenderAt = 0

function clearSseTimer() {
  if (sseThrottleTimer !== null) {
    clearTimeout(sseThrottleTimer)
    sseThrottleTimer = null
  }
}

onBeforeUnmount(clearSseTimer)

function storedSseCountOf(turn: PlaygroundTurn | null): number {
  if (!turn) return 0
  return turn.rawSseEvents.length || turn.response?.rawSseEvents?.length || 0
}

watch(
  () => props.turn?.id,
  () => {
    clearSseTimer()
    sseDisplayLimit.value = SSE_PAGE_SIZE
    const storedLen = storedSseCountOf(props.turn)
    keyFramesOnly.value = props.turn?.status !== 'streaming' && storedLen > KEY_FRAMES_AUTO_THRESHOLD
    attemptsOpen.value = (props.turn?.routing?.attempts.length ?? 0) > 1
    if (props.turn?.status === 'streaming' && !props.turn.response?.body) {
      responseView.value = 'sse'
    } else {
      responseView.value = 'merged'
    }
    sseRenderTick.value++
  },
  { immediate: true },
)

watch(
  () => props.turn?.status,
  (next, prev) => {
    if (prev === 'streaming' && next && next !== 'streaming') {
      clearSseTimer()
      sseDisplayLimit.value = SSE_PAGE_SIZE
      keyFramesOnly.value = storedSseCountOf(props.turn) > KEY_FRAMES_AUTO_THRESHOLD
      if (next === 'done' && responseView.value === 'sse' && props.turn?.response?.body) {
        responseView.value = 'merged'
      }
      sseRenderTick.value++
    }
  },
)

watch(keyFramesOnly, () => {
  sseDisplayLimit.value = SSE_PAGE_SIZE
})

const usage = computed(() => props.turn?.usage ?? null)
const routing = computed(() => props.turn?.routing ?? null)
const timing = computed(() => props.turn?.timing ?? null)

const totalInput = computed(() => {
  const u = usage.value
  if (!u) return 0
  return Math.max(0, u.totalInputTokens || calcTotalInputTokens(u.uncachedInputTokens, u.cacheReadTokens, u.cacheCreationTokens))
})

const hitRate = computed(() => {
  const u = usage.value
  if (!u) return 0
  if (typeof u.cacheHitRate === 'number' && Number.isFinite(u.cacheHitRate)) return u.cacheHitRate
  return calcCacheHitRate(u.cacheReadTokens, totalInput.value) ?? 0
})

const hitRatePercent = computed(() => (usage.value ? fmtPercent(hitRate.value, 1, '0.0%') : '-'))

const hitRateTone = computed<'ok' | 'info' | 'neutral'>(() => {
  if (hitRate.value >= CACHE_HIT_RATE_BASELINE) return 'ok'
  if (hitRate.value > 0) return 'info'
  return 'neutral'
})

const cacheStatusTag = computed<{ kind: BadgeKind; label: string }>(() => {
  if (!props.turn) return { kind: 'neutral', label: '等待请求' }
  if (props.turn.status === 'streaming') return { kind: 'info', label: '统计中…' }
  const u = usage.value
  if (!u || totalInput.value === 0) return { kind: 'neutral', label: '暂无统计' }
  if (u.cacheReadTokens > 0) {
    return hitRate.value >= CACHE_HIT_RATE_BASELINE
      ? { kind: 'ok', label: '达标命中' }
      : { kind: 'info', label: '部分命中' }
  }
  if (u.cacheCreationTokens > 0) return { kind: 'info', label: '首次写入缓存' }
  return { kind: 'neutral', label: '未命中缓存' }
})

const barSegments = computed(() => {
  const u = usage.value
  const total = totalInput.value
  if (!u || total <= 0) {
    return { read: 0, write: 0, uncached: 0 }
  }
  const read = (u.cacheReadTokens / total) * 100
  const write = (u.cacheCreationTokens / total) * 100
  const uncached = Math.max(0, 100 - read - write)
  return { read, write, uncached }
})

const sseTotalCount = computed(() => {
  const t = props.turn
  if (!t) return 0
  return t.sseTotalCount || t.rawSseEvents.length || t.response?.rawSseEvents?.length || 0
})

const showSseSwitch = computed(() => Boolean(props.turn && (props.turn.stream || sseTotalCount.value > 0)))

const responseViewOptions = computed(() => [
  { value: 'merged', label: '合并 JSON' },
  { value: 'sse', label: `SSE 流 (${fmtInt(sseTotalCount.value)})` },
])

const isSseTabVisible = computed(() =>
  props.active
  && activeTab.value === 'response'
  && showSseSwitch.value
  && responseView.value === 'sse',
)

watch(
  [() => props.turn?.sseVersion, () => props.turn?.status, isSseTabVisible],
  () => {
    if (!isSseTabVisible.value) {
      clearSseTimer()
      return
    }
    if (props.turn?.status !== 'streaming') {
      clearSseTimer()
      lastSseRenderAt = performance.now()
      sseRenderTick.value++
      return
    }
    const elapsed = performance.now() - lastSseRenderAt
    if (elapsed >= LIVE_SSE_THROTTLE_MS) {
      clearSseTimer()
      lastSseRenderAt = performance.now()
      sseRenderTick.value++
    } else if (sseThrottleTimer === null) {
      sseThrottleTimer = setTimeout(() => {
        sseThrottleTimer = null
        if (isSseTabVisible.value) {
          lastSseRenderAt = performance.now()
          sseRenderTick.value++
        }
      }, Math.max(0, LIVE_SSE_THROTTLE_MS - elapsed))
    }
  },
  { immediate: true },
)

const sseStoredEvents = computed<readonly PlaygroundSseEvent[]>(() => {
  if (!isSseTabVisible.value) return []
  void sseRenderTick.value
  const t = props.turn
  if (!t) return []
  if (t.rawSseEvents.length) return t.rawSseEvents
  return t.response?.rawSseEvents ?? []
})

const filteredSseEvents = computed<readonly PlaygroundSseEvent[]>(() => {
  if (!isSseTabVisible.value) return []
  const events = sseStoredEvents.value
  if (props.turn?.status === 'streaming') return events
  if (!keyFramesOnly.value || events.length <= 100) return events
  const total = events.length
  const out: PlaygroundSseEvent[] = []
  for (let i = 0; i < total; i++) {
    const ev = events[i]
    if (isKeySseEvent(ev, i, total)) out.push(ev)
  }
  return out
})

const visibleSseEvents = computed<readonly PlaygroundSseEvent[]>(() => {
  if (!isSseTabVisible.value) return []
  const events = filteredSseEvents.value
  if (!events.length) return []
  if (props.turn?.status === 'streaming') {
    return events.length > LIVE_SSE_WINDOW ? events.slice(-LIVE_SSE_WINDOW) : events
  }
  if (!keyFramesOnly.value && events.length > sseDisplayLimit.value) {
    return events.slice(0, sseDisplayLimit.value)
  }
  return events
})

const hasMoreSseFrames = computed(() =>
  isSseTabVisible.value
  && props.turn?.status !== 'streaming'
  && !keyFramesOnly.value
  && visibleSseEvents.value.length < filteredSseEvents.value.length,
)

function prettyJson(value: unknown, emptyFallback: string): string {
  if (value === null || value === undefined) return emptyFallback
  if (typeof value === 'string') {
    const trimmed = value.trim()
    if (!trimmed) return emptyFallback
    try {
      return JSON.stringify(JSON.parse(trimmed), null, 2)
    } catch {
      return value
    }
  }
  if (typeof value === 'object') {
    const cached = prettyJsonCache.get(value)
    if (cached !== undefined) return cached
    try {
      const formatted = JSON.stringify(value, null, 2)
      prettyJsonCache.set(value, formatted)
      return formatted
    } catch {
      return String(value)
    }
  }
  return String(value)
}

const formattedRequestBody = computed(() => {
  if (!props.active || activeTab.value !== 'request') return ''
  return prettyJson(props.turn?.request?.body, '// 尚未生成请求体')
})

const formattedResponseBody = computed(() => {
  if (!props.active || activeTab.value !== 'response') return ''
  if (showSseSwitch.value && responseView.value === 'sse') return ''
  const t = props.turn
  if (!t) return '// 暂无响应'
  if (t.status === 'streaming' && !t.response?.body) {
    return '// 流式响应生成中，完成后自动展示合并后的标准入口 JSON…'
  }
  if (t.response?.body !== undefined && t.response?.body !== null) {
    return prettyJson(t.response.body, '// 空响应体')
  }
  if (t.error?.rawError) {
    return prettyJson(t.error.rawError, t.error.message)
  }
  return '// 暂无响应数据'
})

const formattedSseCode = computed(() => {
  if (!isSseTabVisible.value) return ''
  const list = visibleSseEvents.value
  if (!list.length) {
    return props.turn?.status === 'streaming'
      ? '# 等待上游推送首帧 SSE…'
      : '# 本轮无 SSE 原始帧'
  }
  const body = formatSseEvents(list)
  if (props.turn?.status === 'streaming' && sseTotalCount.value > list.length) {
    return `# 实时流式接收中：已收 ${sseTotalCount.value} 帧，当前节流预览最新 ${list.length} 帧（已暂停高亮）；结束后可按需展开\n\n${body}`
  }
  return body
})

function getFullSseCopyText(): string {
  const list = filteredSseEvents.value
  if (!list.length) return formattedSseCode.value
  return formatSseEvents(list)
}

const sseFilename = computed(() => {
  const total = sseTotalCount.value
  const shown = visibleSseEvents.value.length
  if (props.turn?.status === 'streaming') {
    return total > shown ? `stream.sse (最新 ${shown}/${total} 帧)` : `stream.sse (${total} 帧)`
  }
  if (keyFramesOnly.value && sseStoredEvents.value.length > 100) {
    return `stream.sse (关键 ${shown}/${total} 帧)`
  }
  if (shown < total) {
    return `stream.sse (前 ${shown}/${total} 帧)`
  }
  return `stream.sse (${total} 帧)`
})

function loadMoreSseFrames() {
  sseDisplayLimit.value = Math.min(filteredSseEvents.value.length, sseDisplayLimit.value + SSE_LOAD_STEP)
}

function showAllSseFrames() {
  sseDisplayLimit.value = filteredSseEvents.value.length
}

const requestHeadersList = computed(() => Object.entries(props.turn?.request?.headers ?? {}))
const responseHeadersList = computed(() => Object.entries(props.turn?.response?.headers ?? {}))

const responseStatusBadge = computed<{ kind: BadgeKind; label: string }>(() => {
  const t = props.turn
  if (!t) return { kind: 'neutral', label: '-' }
  if (t.status === 'streaming') return { kind: 'info', label: '流式接收中' }
  if (t.status === 'aborted') return { kind: 'warn', label: '已手动停止' }
  const code = t.response?.status ?? t.error?.status ?? null
  if (code == null) return { kind: 'err', label: '失败' }
  return { kind: statusKind(code), label: `HTTP ${code}` }
})

function attemptBadge(a: PlaygroundAttempt): { kind: BadgeKind; label: string } {
  return attemptStatusBadge(a.status, false)
}

function openTrace() {
  if (!props.turn?.traceId) return
  router.push({ path: '/logs', query: { traceId: props.turn.traceId } })
}
</script>

<template>
  <div class="inspector" :class="`mode-${mode}`">
    <header class="insp-head">
      <div class="stepper">
        <el-button circle size="small" :disabled="totalTurns === 0 || turnIndex <= 0" aria-label="上一轮" @click="emit('prev')">
          <PhCaretLeft :size="13" />
        </el-button>
        <div class="step-label">
          <span class="step-title num">
            <template v-if="turn && totalTurns > 0">第 {{ turnIndex + 1 }} / {{ totalTurns }} 轮</template>
            <template v-else>单轮观测检查器</template>
          </span>
          <span v-if="turn" class="step-time num">{{ fmtShortTime(turn.createdAt) }}</span>
        </div>
        <el-button circle size="small" :disabled="totalTurns === 0 || turnIndex >= totalTurns - 1" aria-label="下一轮" @click="emit('next')">
          <PhCaretRight :size="13" />
        </el-button>
      </div>

      <div class="head-actions">
        <el-button v-if="turn?.traceStored && turn.traceId" size="small" @click="openTrace">
          <PhArrowSquareOut :size="13" />查 Trace
        </el-button>
        <el-tooltip :content="mode === 'drawer' ? '关闭检查器' : '收起右侧观测'">
          <el-button circle size="small" text aria-label="关闭检查器" @click="emit('close')">
            <PhX v-if="mode === 'drawer'" :size="15" />
            <PhSidebarSimple v-else :size="15" />
          </el-button>
        </el-tooltip>
      </div>
    </header>

    <div v-if="!turn" class="insp-empty">
      <span class="empty-icon" aria-hidden="true"><PhFlask :size="22" /></span>
      <h3>等待第一轮请求</h3>
      <p>发送任意消息后，这里将实时呈现本轮 Prompt Caching 命中比例、Token 与费用拆分、路由渠道尝试记录，以及完整的入口请求与响应 JSON / SSE 帧。</p>
    </div>

    <div v-else class="insp-body">
      <!-- 置顶缓存与路由观测卡 -->
      <section class="obs-card">
        <div class="cache-head">
          <div class="cache-rate-group">
            <div class="cache-eyebrow">
              <span>Prompt Caching 命中率</span>
              <StatusBadge :kind="cacheStatusTag.kind" :label="cacheStatusTag.label" />
            </div>
            <div class="cache-rate-row">
              <strong class="cache-rate num" :class="hitRateTone">{{ hitRatePercent }}</strong>
              <span class="baseline-label num">基线 {{ CACHE_HIT_RATE_BASELINE * 100 }}%</span>
            </div>
          </div>
          <div class="total-in">
            <span class="label">总输入 Token</span>
            <strong class="num">{{ fmtInt(totalInput) }}</strong>
          </div>
        </div>

        <!-- 水平三段堆叠比例条 + left: 75% 虚线基线 -->
        <div class="cache-bar-wrap">
          <div class="cache-bar" role="img" :aria-label="`缓存读 ${barSegments.read.toFixed(1)}%，缓存写 ${barSegments.write.toFixed(1)}%，普通输入 ${barSegments.uncached.toFixed(1)}%`">
            <span v-if="barSegments.read > 0" class="seg seg-read" :style="{ width: `${barSegments.read}%` }" />
            <span v-if="barSegments.write > 0" class="seg seg-write" :style="{ width: `${barSegments.write}%` }" />
            <span v-if="barSegments.uncached > 0" class="seg seg-uncached" :style="{ width: `${barSegments.uncached}%` }" />
            <i class="baseline-marker" aria-hidden="true" title="75% 命中率参考基线" />
          </div>
          <div class="bar-legend">
            <span><i class="dot read" />缓存读 <b class="num">{{ barSegments.read.toFixed(0) }}%</b></span>
            <span><i class="dot write" />缓存写 <b class="num">{{ barSegments.write.toFixed(0) }}%</b></span>
            <span><i class="dot uncached" />普通输入 <b class="num">{{ barSegments.uncached.toFixed(0) }}%</b></span>
          </div>
        </div>

        <!-- 6 格精准指标矩阵 -->
        <div class="metric-grid">
          <div class="metric-cell" :class="{ 'is-ok': (usage?.cacheReadTokens ?? 0) > 0 }">
            <span class="m-label">缓存读</span>
            <b class="m-val num">{{ usage ? fmtInt(usage.cacheReadTokens) : '-' }}</b>
          </div>
          <div class="metric-cell" :class="{ 'is-info': (usage?.cacheCreationTokens ?? 0) > 0 }">
            <span class="m-label">缓存写</span>
            <b class="m-val num">{{ usage ? fmtInt(usage.cacheCreationTokens) : '-' }}</b>
          </div>
          <div class="metric-cell">
            <span class="m-label">普通输入</span>
            <b class="m-val num">{{ usage ? fmtInt(usage.uncachedInputTokens) : '-' }}</b>
          </div>
          <div class="metric-cell">
            <span class="m-label">输出 Token</span>
            <b class="m-val num">{{ usage ? fmtInt(usage.outputTokens) : '-' }}</b>
          </div>
          <div class="metric-cell">
            <span class="m-label">思考 Token</span>
            <b class="m-val num">{{ usage ? fmtInt(usage.reasoningTokens) : '-' }}</b>
          </div>
          <div class="metric-cell is-cost">
            <span class="m-label">本轮费用</span>
            <b class="m-val"><Money v-if="usage" :value="usage.costUsd" strong /><template v-else>-</template></b>
          </div>
        </div>

        <!-- 路由与耗时网格 -->
        <dl class="route-grid">
          <div class="route-cell">
            <dt>命中渠道</dt>
            <dd>
              <span class="route-main">{{ routing?.channelName ?? (turn.status === 'streaming' ? '路由中…' : '未命中渠道') }}</span>
              <StatusBadge v-if="(routing?.failoverCount ?? 0) > 0" kind="warn" :icon="PhArrowsLeftRight" :label="`换渠道 ×${routing!.failoverCount}`" />
              <button
                v-if="(routing?.attempts.length ?? 0) > 0"
                type="button"
                class="mini-toggle"
                @click="attemptsOpen = !attemptsOpen"
              >
                <span>{{ routing!.attempts.length }} 次尝试</span>
                <PhCaretUp v-if="attemptsOpen" :size="11" />
                <PhCaretDown v-else :size="11" />
              </button>
            </dd>
          </div>
          <div class="route-cell">
            <dt>上游协议 · 模型</dt>
            <dd class="mono-dd">
              <span class="proto-chip">{{ getProtocolDisplayName(routing?.upstreamProtocol) }}</span>
              <span class="mono truncate" :title="routing?.upstreamModel ?? ''">{{ routing?.upstreamModel ?? '-' }}</span>
              <StatusBadge v-if="routing?.proxyUsed" kind="info" :icon="PhGlobe" label="代理" />
            </dd>
          </div>
          <div class="route-cell">
            <dt>首字 / 总耗时</dt>
            <dd class="num">
              {{ fmtMs(timing?.ttftMs) }}
              <span class="sep">/</span>
              {{ timing ? fmtMs(timing.totalMs) : (turn.status === 'streaming' ? '进行中…' : '-') }}
            </dd>
          </div>
          <div class="route-cell">
            <dt>入口协议 · 模式</dt>
            <dd>
              <span>{{ getIngressProtocolLabel(turn.ingressProtocol) }}</span>
              <StatusBadge v-if="turn.stream" kind="info" :icon="PhLightning" label="流式" />
              <StatusBadge v-else kind="neutral" label="非流式" />
            </dd>
          </div>
        </dl>

        <!-- 可展开迷你尝试时间轴 -->
        <div v-if="attemptsOpen && (routing?.attempts.length ?? 0) > 0" class="attempts-box">
          <div v-for="(a, idx) in routing!.attempts" :key="`${a.channelId}-${idx}`" class="attempt-row" :class="{ skipped: a.status === -1 }">
            <div class="attempt-top">
              <span class="idx num">#{{ idx + 1 }}</span>
              <span class="cname">{{ a.channelName }}</span>
              <span class="cproto mono">{{ a.protocol }}</span>
              <StatusBadge :kind="attemptBadge(a).kind" :label="attemptBadge(a).label" />
              <span class="clat num">{{ a.status === -1 ? '跳过' : fmtMs(a.latencyMs) }}</span>
            </div>
            <p v-if="a.error" class="attempt-err mono">{{ a.error }}</p>
          </div>
        </div>
      </section>

      <!-- 下半区：请求详情 / 响应详情 下划线二级 Tab -->
      <section class="detail-section">
        <div class="detail-tabs underline-tabs has-sliding-bar">
          <div ref="detailTabsRef" class="detail-tab-group" role="tablist" aria-label="报文视图">
            <button
              type="button"
              role="tab"
              :aria-selected="activeTab === 'request'"
              class="underline-tab"
              :class="{ active: activeTab === 'request' }"
              @click="activeTab = 'request'"
            >
              请求详情
            </button>
            <button
              type="button"
              role="tab"
              :aria-selected="activeTab === 'response'"
              class="underline-tab"
              :class="{ active: activeTab === 'response' }"
              @click="activeTab = 'response'"
            >
              响应详情
            </button>
            <span
              v-show="detailBarVisible"
              class="underline-tabs__bar"
              :class="{ 'is-ready': detailBarReady }"
              :style="detailBarStyle"
              aria-hidden="true"
            />
          </div>

          <SegmentedControl
            v-if="activeTab === 'response' && showSseSwitch"
            v-model="responseView"
            :options="responseViewOptions"
            size="sm"
            class="sub-seg"
            aria-label="响应格式视图"
          />
        </div>

        <Transition name="tab-panel" mode="out-in">
          <!-- Tab 1: 请求详情 -->
          <div v-if="activeTab === 'request'" key="request" class="detail-pane">
            <div class="endpoint-strip">
              <span class="method-pill mono">{{ turn.request?.method ?? 'POST' }}</span>
              <code class="path-text mono">{{ turn.request?.path ?? '-' }}</code>
            </div>

            <div class="headers-fold">
              <button type="button" class="fold-trigger" :aria-expanded="reqHeadersOpen" @click="reqHeadersOpen = !reqHeadersOpen">
                <PhCaretRight :size="12" class="collapse-caret" :class="{ 'is-open': reqHeadersOpen }" />
                <span>Request Headers（已脱敏）</span>
                <span class="count-pill num">{{ requestHeadersList.length }}</span>
              </button>
              <SmoothCollapse :open="reqHeadersOpen">
                <dl class="headers-kv mono">
                  <template v-for="[k, v] in requestHeadersList" :key="k">
                    <dt>{{ k }}</dt>
                    <dd>{{ v }}</dd>
                  </template>
                </dl>
              </SmoothCollapse>
            </div>

            <CodeBlock
              lang="json"
              filename="request.json"
              :code="formattedRequestBody"
              placeholder-key=""
              copied-toast="已复制请求 JSON"
              compact
            />
          </div>

          <!-- Tab 2: 响应详情 -->
          <div v-else key="response" class="detail-pane">
            <div class="trace-strip">
              <StatusBadge :kind="responseStatusBadge.kind" :label="responseStatusBadge.label" />
              <div v-if="turn.traceId" class="trace-chip">
                <span class="chip-k mono">x-trace-id</span>
                <code class="chip-v mono" :title="turn.traceId">{{ turn.traceId }}</code>
                <button
                  type="button"
                  class="icon-action"
                  title="复制 x-trace-id"
                  @click="copyText(turn.traceId, '已复制 x-trace-id')"
                >
                  <PhCopy :size="12" />
                </button>
                <button
                  v-if="turn.traceStored"
                  type="button"
                  class="icon-action accent"
                  title="在请求 Trace 页打开"
                  @click="openTrace"
                >
                  <PhArrowSquareOut :size="12" />
                </button>
              </div>
            </div>

            <div v-if="responseHeadersList.length" class="headers-fold">
              <button type="button" class="fold-trigger" :aria-expanded="resHeadersOpen" @click="resHeadersOpen = !resHeadersOpen">
                <PhCaretRight :size="12" class="collapse-caret" :class="{ 'is-open': resHeadersOpen }" />
                <span>Response Headers</span>
                <span class="count-pill num">{{ responseHeadersList.length }}</span>
              </button>
              <SmoothCollapse :open="resHeadersOpen">
                <dl class="headers-kv mono">
                  <template v-for="[k, v] in responseHeadersList" :key="k">
                    <dt>{{ k }}</dt>
                    <dd>{{ v }}</dd>
                  </template>
                </dl>
              </SmoothCollapse>
            </div>

            <div v-if="isSseTabVisible && turn.status === 'streaming'" class="sse-filter-bar live-bar">
              <span class="live-dot" aria-hidden="true" />
              <span>流式接收中（节流预览最新 {{ LIVE_SSE_WINDOW }} 帧，已暂停高亮）</span>
              <span class="muted num">已收 {{ fmtInt(sseTotalCount) }} 帧</span>
            </div>

            <div v-else-if="isSseTabVisible && sseStoredEvents.length > 100" class="sse-filter-bar">
              <el-switch v-model="keyFramesOnly" size="small" />
              <span>仅看含 usage / 首尾关键帧</span>
              <span class="muted num">
                显示 {{ fmtInt(visibleSseEvents.length) }} / {{ fmtInt(sseTotalCount) }} 帧
                <template v-if="turn.sseOmittedCount > 0">（已裁剪 {{ fmtInt(turn.sseOmittedCount) }} 中间帧）</template>
              </span>
            </div>

            <CodeBlock
              v-if="!showSseSwitch || responseView === 'merged'"
              lang="json"
              filename="response.json"
              :code="formattedResponseBody"
              placeholder-key=""
              copied-toast="已复制响应 JSON"
              compact
            />
            <template v-else>
              <CodeBlock
                lang="json"
                :filename="sseFilename"
                :code="formattedSseCode"
                :get-copy-text="getFullSseCopyText"
                :disable-highlight="turn.status === 'streaming'"
                placeholder-key=""
                copied-toast="已复制 SSE 原始帧"
                compact
              />
              <div v-if="hasMoreSseFrames" class="sse-pager">
                <span class="muted num">
                  已渲染前 {{ fmtInt(visibleSseEvents.length) }} / {{ fmtInt(filteredSseEvents.length) }} 帧
                </span>
                <div class="sse-pager-actions">
                  <button type="button" class="pager-btn" @click="loadMoreSseFrames">
                    再加载 {{ Math.min(SSE_LOAD_STEP, filteredSseEvents.length - visibleSseEvents.length) }} 帧
                  </button>
                  <button type="button" class="pager-btn accent" @click="showAllSseFrames">
                    展开全部（{{ fmtInt(filteredSseEvents.length) }} 帧）
                  </button>
                </div>
              </div>
            </template>
          </div>
        </Transition>
      </section>
    </div>
  </div>
</template>

<style scoped>
.inspector {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  min-width: 0;
  background: var(--surface-card);
}

.insp-head {
  flex: none;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 12px 16px;
  border-bottom: 1px solid var(--border-subtle);
}

.stepper {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}
.stepper .el-button + .el-button { margin-left: 0; }

.step-label {
  display: flex;
  flex-direction: column;
  min-width: 0;
}
.step-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-primary);
  line-height: 1.25;
}
.step-time {
  font-size: 11px;
  color: var(--text-tertiary);
  margin-top: 2px;
}

.head-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex: none;
}
.head-actions .el-button + .el-button { margin-left: 0; }

.insp-empty {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  text-align: center;
  padding: 32px 24px;
  color: var(--text-secondary);
}
.empty-icon {
  width: 44px;
  height: 44px;
  border-radius: var(--r-lg);
  display: grid;
  place-items: center;
  color: var(--text-primary);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-default);
  margin-bottom: 12px;
}
.insp-empty h3 {
  margin: 0 0 6px;
  font-size: 14px;
  font-weight: 600;
  color: var(--text-primary);
}
.insp-empty p {
  margin: 0;
  font-size: 13px;
  line-height: 1.6;
  max-width: 300px;
  color: var(--text-tertiary);
}

.insp-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 14px;
  contain: content;
  overflow-anchor: none;
}

/* ---------- 置顶缓存与路由观测卡 ---------- */

.obs-card {
  border-radius: var(--r-lg);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  padding: 14px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.cache-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
}

.cache-eyebrow {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  color: var(--text-secondary);
  font-weight: 500;
}

.cache-rate-row {
  display: flex;
  align-items: baseline;
  gap: 8px;
  margin-top: 4px;
}

.cache-rate {
  font-family: var(--font-sans);
  font-variant-numeric: tabular-nums;
  font-size: 32px;
  font-weight: 400;
  letter-spacing: -0.03em;
  line-height: 38px;
}
.cache-rate.ok { color: var(--ok-text); }
.cache-rate.info { color: var(--accent); }
.cache-rate.neutral { color: var(--text-tertiary); }

.baseline-label {
  font-size: 12px;
  color: var(--text-tertiary);
}

.total-in {
  text-align: right;
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.total-in .label {
  font-size: 12px;
  color: var(--text-tertiary);
}
.total-in strong {
  font-size: 14px;
  font-weight: 600;
  color: var(--text-primary);
}

/* 三段比例条 + 75% 虚线基线 */
.cache-bar-wrap {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.cache-bar {
  position: relative;
  height: 10px;
  border-radius: 9999px;
  background: var(--surface-recessed-strong);
  border: 1px solid var(--border-subtle);
  display: flex;
  overflow: visible;
}

.cache-bar .seg {
  height: 100%;
  transition: width 240ms var(--ease-out);
}
.cache-bar .seg:first-child { border-top-left-radius: 9999px; border-bottom-left-radius: 9999px; }
.cache-bar .seg:nth-last-child(2) { border-top-right-radius: 9999px; border-bottom-right-radius: 9999px; }
.cache-bar .seg-read { background: var(--ok-dot); }
.cache-bar .seg-write { background: var(--accent); }
.cache-bar .seg-uncached { background: var(--neutral-dot); }

.baseline-marker {
  position: absolute;
  left: 75%;
  top: -3px;
  bottom: -3px;
  width: 0;
  border-left: 1.5px dashed var(--text-tertiary);
  pointer-events: none;
}

.bar-legend {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  font-size: 12px;
  color: var(--text-secondary);
}
.bar-legend span {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}
.bar-legend b {
  color: var(--text-primary);
  font-weight: 500;
}
.bar-legend .dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  display: inline-block;
}
.bar-legend .dot.read { background: var(--ok-dot); }
.bar-legend .dot.write { background: var(--accent); }
.bar-legend .dot.uncached { background: var(--neutral-dot); }

/* 6 格指标矩阵 */
.metric-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
}

.metric-cell {
  padding: 8px 10px;
  border-radius: var(--r-md);
  background: var(--surface-card);
  border: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}
.metric-cell .m-label {
  font-size: 12px;
  color: var(--text-tertiary);
}
.metric-cell .m-val {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
}
.metric-cell.is-ok {
  background: var(--ok-bg);
  border-color: var(--ok-border);
}
.metric-cell.is-ok .m-val { color: var(--ok-text); }
.metric-cell.is-info {
  background: var(--accent-soft);
  border-color: var(--accent-border);
}
.metric-cell.is-info .m-val { color: var(--accent); }
.metric-cell.is-cost {
  background: var(--surface-card);
  border-color: var(--border-default);
}
.metric-cell.is-cost :deep(.money) { font-size: 13px; }

/* 路由与耗时网格 */
.route-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  margin: 0;
  border-radius: var(--r-md);
  border: 1px solid var(--border-subtle);
  overflow: hidden;
  background: var(--surface-card);
}

.route-cell {
  padding: 8px 10px;
  min-width: 0;
}
.route-cell:nth-child(odd) { border-right: 1px solid var(--border-subtle); }
.route-cell:nth-child(n + 3) { border-top: 1px solid var(--border-subtle); }
.route-cell dt {
  font-size: 11px;
  color: var(--text-tertiary);
  margin-bottom: 4px;
}
.route-cell dd {
  margin: 0;
  font-size: 13px;
  font-weight: 500;
  color: var(--text-primary);
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
  min-width: 0;
}
.route-main {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 100%;
}
.mono-dd .truncate {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 12px;
}
.proto-chip {
  font-size: 11px;
  padding: 2px 6px;
  border-radius: var(--r-xs);
  background: var(--surface-recessed);
  color: var(--text-secondary);
  font-weight: 500;
}
.sep { color: var(--text-tertiary); font-weight: 400; }

.mini-toggle {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 2px 6px;
  border-radius: var(--r-sm);
  border: 1px solid var(--border-default);
  background: var(--surface-card-nested);
  color: var(--text-secondary);
  font-family: inherit;
  font-size: 11px;
  font-weight: 500;
  cursor: pointer;
}
.mini-toggle:hover {
  border-color: var(--border-strong);
  color: var(--text-primary);
}

/* 迷你尝试时间轴 */
.attempts-box {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding-top: 4px;
}
.attempt-row {
  padding: 8px 10px;
  border-radius: var(--r-md);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card);
}
.attempt-row.skipped {
  border-style: dashed;
  border-color: var(--border-strong);
  background: transparent;
}
.attempt-top {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  flex-wrap: wrap;
}
.attempt-top .idx { color: var(--text-tertiary); }
.attempt-top .cname { font-weight: 600; color: var(--text-primary); }
.attempt-top .cproto { font-size: 11px; color: var(--text-tertiary); }
.attempt-top .clat { margin-left: auto; color: var(--text-secondary); }
.attempt-err {
  margin: 6px 0 0;
  font-size: 12px;
  color: var(--err-text);
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 64px;
  overflow-y: auto;
}

/* ---------- 下半区：请求 / 响应详情 ---------- */

.detail-section {
  display: flex;
  flex-direction: column;
  gap: 10px;
  min-width: 0;
}

.detail-tabs {
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.detail-tab-group {
  position: relative;
  display: inline-flex;
  align-items: center;
  gap: 24px;
}

.sub-seg {
  margin-bottom: 4px;
}

.detail-pane {
  display: flex;
  flex-direction: column;
  gap: 10px;
  min-width: 0;
}

.endpoint-strip {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 12px;
  border-radius: var(--r-md);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
}
.method-pill {
  font-size: 11px;
  font-weight: 500;
  padding: 2px 6px;
  border-radius: var(--r-xs);
  color: var(--ok-text);
  background: var(--ok-bg);
}
.path-text {
  font-size: 13px;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.trace-strip {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.trace-chip {
  flex: 1;
  min-width: 0;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 5px 10px;
  border-radius: var(--r-md);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
}
.chip-k {
  flex: none;
  font-size: 11px;
  color: var(--text-tertiary);
}
.chip-v {
  flex: 1;
  min-width: 0;
  font-size: 12px;
  color: var(--text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.icon-action {
  flex: none;
  width: 24px;
  height: 24px;
  border-radius: var(--r-sm);
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-secondary);
  display: grid;
  place-items: center;
  cursor: pointer;
  transition: background-color 120ms var(--ease-quick), color 120ms var(--ease-quick);
}
.icon-action:hover {
  background: var(--surface-recessed);
  color: var(--text-primary);
}
.icon-action.accent { color: var(--accent); }
.icon-action.accent:hover { background: var(--accent-soft); }

.headers-fold {
  border-radius: var(--r-md);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  overflow: hidden;
}
.fold-trigger {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px 12px;
  border: 0;
  background: transparent;
  color: var(--text-secondary);
  font-family: inherit;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  text-align: left;
}
.fold-trigger:hover {
  color: var(--text-primary);
  background: var(--surface-recessed);
}
.count-pill {
  margin-left: auto;
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 9999px;
  background: var(--surface-recessed);
  color: var(--text-tertiary);
}

.headers-kv {
  margin: 0;
  padding: 8px 12px;
  border-top: 1px solid var(--border-subtle);
  display: grid;
  grid-template-columns: auto minmax(0, 1fr);
  gap: 4px 10px;
  font-size: 12px;
}
.headers-kv dt {
  color: var(--text-tertiary);
  white-space: nowrap;
}
.headers-kv dd {
  margin: 0;
  color: var(--text-primary);
  word-break: break-all;
}

.sse-filter-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 7px 12px;
  border-radius: var(--r-md);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  font-size: 12px;
  color: var(--text-secondary);
}
.sse-filter-bar .muted {
  margin-left: auto;
}
.live-bar .live-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--ok-dot);
  box-shadow: 0 0 0 3px var(--ok-bg);
  flex: none;
}

.sse-pager {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  padding: 8px 12px;
  border-radius: var(--r-md);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  font-size: 12px;
}
.sse-pager-actions {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}
.pager-btn {
  border: 1px solid var(--border-default);
  border-radius: var(--r-sm);
  background: var(--surface-card);
  color: var(--text-secondary);
  padding: 4px 10px;
  font-family: inherit;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  transition: border-color 120ms var(--ease-quick), color 120ms var(--ease-quick), background-color 120ms var(--ease-quick);
}
.pager-btn:hover {
  border-color: var(--border-strong);
  color: var(--text-primary);
  background: var(--surface-card-nested);
}
.pager-btn.accent {
  color: var(--primary-ink);
  border-color: var(--primary-bg);
  background: var(--primary-bg);
}
.pager-btn.accent:hover {
  background: var(--primary-hover);
  border-color: var(--primary-hover);
}
</style>
