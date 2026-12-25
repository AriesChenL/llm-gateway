<script lang="ts">
import { ref, shallowRef } from 'vue'
import type { PlaygroundIngressProtocol } from '../api'
import type { PlaygroundTurn } from '../utils/playgroundSse'

/** 对话和参数放在模块级：去看一眼 Trace 或渠道再回来，对话还在，正在生成的也不会断。 */
const AUTO_CHANNEL = 'auto' as const

const selectedModel = ref('')
const ingressProtocol = ref<PlaygroundIngressProtocol>('openai')
const selectedChannelId = ref<number | typeof AUTO_CHANNEL>(AUTO_CHANNEL)
const stream = ref(true)
const systemPrompt = ref('')
const temperature = ref<number | null>(null)
const maxTokens = ref<number | null>(null)
const enablePromptCaching = ref(true)
const advancedOpen = ref(false)

// ---------- 对话与聚焦状态 ----------
const turns = shallowRef<PlaygroundTurn[]>([])
const focusedTurnId = ref<string | null>(null)
const inputText = ref('')
/** 正在修改第几轮（下标）；发送时才替换这一轮和它后面的对话 */
const editingIndex = ref<number | null>(null)
const streaming = ref(false)
let abortController: AbortController | null = null
let activeStreamFlushAndCancel: ((flushPending: boolean) => void) | null = null
</script>

<script setup lang="ts">
import { computed, markRaw, nextTick, onBeforeUnmount, onMounted, shallowReactive, watch } from 'vue'
import { useRouter } from 'vue-router'
import {
  PhChatCircleText,
  PhFlask,
  PhGlobe,
  PhPaperPlaneTilt,
  PhPlus,
  PhSidebarSimple,
  PhSlidersHorizontal,
  PhStopCircle,
} from '@phosphor-icons/vue'
import {
  api,
  fmtInt,
  playgroundChat,
  playgroundChatStream,
  type Channel,
  type Model,
  type PlaygroundChatRequest,
  type PlaygroundChatResult,
  type PlaygroundChunkEvent,
  type PlaygroundErrorPayload,
  type PlaygroundMessage,
  type PlaygroundSseEvent,
} from '../api'
import {
  INGRESS_PROTOCOL_OPTIONS,
  getIngressProtocolLabel,
  getProtocolShortLabel,
} from '../constants/protocols'
import {
  LONG_CACHE_SYSTEM_TEMPLATE,
  QUICK_PROMPTS,
  type QuickPromptPreset,
} from '../constants/playgroundPresets'
import { calcCacheHitRate, fmtPercent } from '../utils/format'
import { confirmDanger, toast } from '../notify'
import {
  SSE_COMPACT_TRIGGER,
  compactSseEventsInPlace,
} from '../utils/playgroundSse'
import Money from '../components/Money.vue'
import PlaygroundInspector from '../components/PlaygroundInspector.vue'
import PlaygroundTurnCard from '../components/PlaygroundTurnCard.vue'
import SmoothCollapse from '../components/SmoothCollapse.vue'

const router = useRouter()

// ---------- 目录与渠道数据 ----------
const models = ref<Model[]>([])
const channels = ref<Channel[]>([])
const loadingCatalog = ref(true)

const STREAM_FLUSH_MS = 50
const SCROLL_NEAR_BOTTOM_PX = 80

// ---------- 布局响应式 ----------
const isWide = ref(typeof window !== 'undefined' ? window.innerWidth >= 1280 : true)
const inspectorOpen = ref(true)
const drawerOpen = ref(false)

const streamRef = ref<HTMLElement>()
const inputRef = ref<HTMLTextAreaElement>()
let mq: MediaQueryList | null = null
let scrollRaf: number | null = null
let scrollForcePending = false
let userNearBottom = true

const onMqChange = (e: MediaQueryListEvent) => {
  isWide.value = e.matches
  if (e.matches) drawerOpen.value = false
}

// ---------- 计算属性 ----------
const enabledChannels = computed(() => channels.value.filter((c) => c.enabled))

const channelServesSelected = (ch: Channel) =>
  !selectedModel.value || Object.prototype.hasOwnProperty.call(ch.deployments, selectedModel.value)

const currentChannelName = computed(() => {
  if (selectedChannelId.value === AUTO_CHANNEL) return '自动路由'
  return channels.value.find((c) => c.id === selectedChannelId.value)?.name ?? `#${selectedChannelId.value}`
})

const hasAdvancedChanges = computed(() =>
  systemPrompt.value.trim().length > 0
  || temperature.value !== null
  || maxTokens.value !== null
  || (ingressProtocol.value === 'anthropic' && enablePromptCaching.value),
)

const activeParamsSummary = computed(() => {
  const parts: string[] = [
    getIngressProtocolLabel(ingressProtocol.value),
    currentChannelName.value,
    stream.value ? 'Stream' : '非流式',
  ]
  if (ingressProtocol.value === 'anthropic') {
    parts.push(enablePromptCaching.value ? '缓存断点: 开' : '缓存断点: 关')
  }
  if (temperature.value !== null) parts.push(`Temp ${temperature.value}`)
  if (maxTokens.value !== null) parts.push(`Max ${maxTokens.value}`)
  if (systemPrompt.value.trim()) parts.push(`System ${systemPrompt.value.trim().length} 字`)
  return parts.join(' · ')
})

const focusedIndex = computed(() => {
  if (!turns.value.length) return -1
  const idx = turns.value.findIndex((t) => t.id === focusedTurnId.value)
  return idx >= 0 ? idx : turns.value.length - 1
})

const focusedTurn = computed<PlaygroundTurn | null>(() =>
  focusedIndex.value >= 0 ? turns.value[focusedIndex.value] : null,
)

const effectiveFocusedTurnId = computed<string | null>(() => focusedTurn.value?.id ?? null)

const sessionSummary = computed(() => {
  let totalInput = 0
  let cacheRead = 0
  let totalOutput = 0
  let totalCost = 0
  let uncounted = 0
  for (const t of turns.value) {
    const u = t.usage
    if (!u) {
      if (t.status !== 'streaming') uncounted++
      continue
    }
    totalInput += u.totalInputTokens
    cacheRead += u.cacheReadTokens
    totalOutput += u.outputTokens
    totalCost += Number(u.costUsd ?? 0)
  }
  const hitRate = calcCacheHitRate(cacheRead, totalInput)
  return {
    count: turns.value.length,
    totalInput,
    cacheRead,
    hitRateText: fmtPercent(hitRate, 1, '0.0%'),
    totalOutput,
    totalCost,
    uncounted,
  }
})

// 切换模型时，如果当前定向渠道不提供新模型则自动回退「自动路由」
watch(selectedModel, (model) => {
  if (selectedChannelId.value === AUTO_CHANNEL || !model) return
  const ch = channels.value.find((c) => c.id === selectedChannelId.value)
  if (ch && !Object.prototype.hasOwnProperty.call(ch.deployments, model)) {
    selectedChannelId.value = AUTO_CHANNEL
  }
})

// ---------- 数据加载 ----------
async function loadCatalog() {
  loadingCatalog.value = true
  try {
    const [mList, cList] = await Promise.all([
      api<Model[]>('GET', '/models'),
      api<Channel[]>('GET', '/channels'),
    ])
    models.value = mList
    channels.value = cList
    if (!selectedModel.value && mList.length) {
      const preferred = mList.find((m) => m.deployments.some((d) => d.enabled)) ?? mList[0]
      selectedModel.value = preferred.name
    }
  } finally {
    loadingCatalog.value = false
  }
}

onMounted(() => {
  if (typeof window !== 'undefined' && window.matchMedia) {
    mq = window.matchMedia('(min-width: 1280px)')
    isWide.value = mq.matches
    mq.addEventListener('change', onMqChange)
  }
  loadCatalog()
})

onBeforeUnmount(() => {
  if (scrollRaf !== null) {
    cancelAnimationFrame(scrollRaf)
    scrollRaf = null
  }
  if (mq) mq.removeEventListener('change', onMqChange)
})

// ---------- 交互辅助 ----------
function autoResizeTextarea() {
  const el = inputRef.value
  if (!el) return
  el.style.height = 'auto'
  const clamped = Math.min(Math.max(el.scrollHeight, 52), 160)
  el.style.height = `${clamped}px`
}

watch(inputText, () => {
  nextTick(autoResizeTextarea)
})

function onStreamScroll() {
  const el = streamRef.value
  if (!el) return
  userNearBottom = el.scrollHeight - el.scrollTop - el.clientHeight < SCROLL_NEAR_BOTTOM_PX
}

/** 合帧安全滚动：同一帧内多次调用只执行一次 rAF 读写，且仅当用户处于底部 80px 内才跟随，严禁 smooth 堆积。 */
function scheduleScrollToBottom(force = false) {
  if (force) {
    scrollForcePending = true
    userNearBottom = true
  }
  if (scrollRaf !== null) return
  scrollRaf = requestAnimationFrame(() => {
    scrollRaf = null
    const shouldForce = scrollForcePending
    scrollForcePending = false
    const el = streamRef.value
    if (!el) return
    const dist = el.scrollHeight - el.scrollTop - el.clientHeight
    if (shouldForce || userNearBottom || dist < SCROLL_NEAR_BOTTOM_PX) {
      el.scrollTop = el.scrollHeight
      userNearBottom = true
    }
  })
}

function applyLongCacheTemplate() {
  systemPrompt.value = LONG_CACHE_SYSTEM_TEMPLATE
  if (ingressProtocol.value === 'anthropic') {
    enablePromptCaching.value = true
  }
  toast.success('已填入 > 1,200 tokens 长上下文缓存测试模板，连续对话第 2 轮即可观察缓存命中')
}

function applyQuickPrompt(card: QuickPromptPreset) {
  if (card.fillSystem && !systemPrompt.value.trim()) {
    systemPrompt.value = LONG_CACHE_SYSTEM_TEMPLATE
    if (ingressProtocol.value === 'anthropic') {
      enablePromptCaching.value = true
    }
    toast.success('已同步填入长上下文系统提示词，建议发送后再追问一轮观察缓存命中')
  }
  inputText.value = card.prompt
  nextTick(() => {
    autoResizeTextarea()
    inputRef.value?.focus()
  })
}

function focusTurn(turn: PlaygroundTurn, openDrawerOnNarrow = false) {
  focusedTurnId.value = turn.id
  if (isWide.value) {
    if (openDrawerOnNarrow) inspectorOpen.value = true
  } else if (openDrawerOnNarrow) {
    drawerOpen.value = true
  }
}

function stepTurn(delta: number) {
  const next = focusedIndex.value + delta
  if (next >= 0 && next < turns.value.length) {
    focusedTurnId.value = turns.value[next].id
  }
}

async function startNewSession() {
  if (turns.value.length) {
    await confirmDanger('新建会话？', `当前的 ${turns.value.length} 轮对话会被清空，请求记录仍可以在 Trace 里查到。`, '清空并新建')
  }
  if (streaming.value) abortGeneration(false)
  turns.value = []
  cancelEdit()
  focusedTurnId.value = null
  drawerOpen.value = false
  nextTick(() => inputRef.value?.focus())
}

function abortGeneration(showNotice = true) {
  if (!abortController) return
  activeStreamFlushAndCancel?.(true)
  activeStreamFlushAndCancel = null
  abortController.abort()
  abortController = null
  const active = turns.value.find((t) => t.status === 'streaming')
  if (active) {
    active.status = 'aborted'
  }
  streaming.value = false
  if (showNotice) toast.warning('已停止当前生成')
}

function editAndResend(turnIdx: number) {
  const target = turns.value[turnIdx]
  if (!target) return
  editingIndex.value = turnIdx
  inputText.value = target.userContent
  nextTick(() => {
    autoResizeTextarea()
    inputRef.value?.focus()
  })
}

function cancelEdit() {
  if (editingIndex.value == null) return
  editingIndex.value = null
  inputText.value = ''
}

async function regenerateTurn(turnIdx: number) {
  if (streaming.value) return
  const target = turns.value[turnIdx]
  if (!target) return
  const later = turns.value.length - turnIdx - 1
  if (later) await confirmDanger(`重新生成第 ${turnIdx + 1} 轮？`, `后面的 ${later} 轮对话会一起删除。`, '重新生成')
  const prompt = target.userContent
  editingIndex.value = null
  turns.value = turns.value.slice(0, turnIdx)
  sendPrompt(prompt)
}

function buildHistoryMessages(baseTurns: PlaygroundTurn[], nextUserPrompt: string): PlaygroundMessage[] {
  const list: PlaygroundMessage[] = []
  for (const t of baseTurns) {
    if (t.status === 'done' || (t.status === 'aborted' && t.assistantContent.trim())) {
      list.push({ role: 'user', content: t.userContent })
      list.push({ role: 'assistant', content: t.assistantContent })
    }
  }
  list.push({ role: 'user', content: nextUserPrompt })
  return list
}

function onInputKeydown(e: KeyboardEvent) {
  // 严格拦截中文输入法组合选字态，防止按回车上屏误发送
  if (e.isComposing || e.keyCode === 229) return
  if (e.key === 'Enter' && !e.shiftKey) {
    e.preventDefault()
    onSubmit()
  }
}

function onSubmit() {
  const text = inputText.value.trim()
  if (!text || streaming.value) return
  if (!selectedModel.value) {
    toast.warning('请先选择一个模型')
    return
  }
  if (editingIndex.value != null) {
    turns.value = turns.value.slice(0, editingIndex.value)
    editingIndex.value = null
  }
  inputText.value = ''
  nextTick(autoResizeTextarea)
  sendPrompt(text)
}

/** 将成功完成的响应结果统一落盘到轮次对象（流式优先沿用已采集帧，非流式对响应帧做安全裁剪）。 */
function applyDoneToTurn(
  turn: PlaygroundTurn,
  done: PlaygroundChatResult,
  streamBuffer?: { events: PlaygroundSseEvent[]; totalCount: number },
) {
  if (streamBuffer && streamBuffer.events.length > 0) {
    compactSseEventsInPlace(streamBuffer.events, true)
    turn.rawSseEvents = streamBuffer.events
    turn.sseTotalCount = streamBuffer.totalCount
    turn.sseOmittedCount = Math.max(0, streamBuffer.totalCount - streamBuffer.events.length)
  } else {
    const incomingEvents = done.response?.rawSseEvents ?? []
    const compacted = markRaw([...incomingEvents])
    compactSseEventsInPlace(compacted, true)
    turn.rawSseEvents = compacted
    turn.sseTotalCount = incomingEvents.length
    turn.sseOmittedCount = Math.max(0, incomingEvents.length - compacted.length)
  }

  turn.traceId = done.traceId
  turn.traceStored = done.traceStored
  turn.request = done.request ? markRaw(done.request) : turn.request
  turn.response = done.response
    ? markRaw({ ...done.response, rawSseEvents: turn.rawSseEvents })
    : null
  turn.routing = done.routing ? markRaw(done.routing) : null
  turn.timing = done.timing ? markRaw(done.timing) : null
  turn.usage = done.usage ? markRaw(done.usage) : null
  turn.assistantContent = done.assistant.content ?? turn.assistantContent
  turn.reasoningContent = done.assistant.reasoningContent ?? turn.reasoningContent
  turn.finishReason = done.assistant.finishReason
  turn.sseVersion++
  turn.status = 'done'
}

/** 将结构化错误统一落盘到轮次对象，流式场景保留此前已收到的元信息与原始帧。 */
function applyErrorToTurn(turn: PlaygroundTurn, err: PlaygroundErrorPayload, preserveExisting: boolean) {
  turn.error = markRaw(err)
  turn.traceId = err.traceId ?? (preserveExisting ? turn.traceId : null)
  turn.traceStored = err.traceStored
  if (err.request || !preserveExisting) {
    turn.request = err.request ? markRaw(err.request) : null
  }
  if (err.response || !preserveExisting) {
    turn.response = err.response
      ? markRaw(preserveExisting ? { ...err.response, rawSseEvents: turn.rawSseEvents } : err.response)
      : null
  }
  if (err.routing || !preserveExisting) {
    turn.routing = err.routing ? markRaw(err.routing) : null
  }
  if (err.timing || !preserveExisting) {
    turn.timing = err.timing ? markRaw(err.timing) : null
  }
  if (preserveExisting) turn.sseVersion++
  turn.status = 'error'
}

async function sendPrompt(promptText: string) {
  if (!selectedModel.value) {
    toast.warning('请先选择一个模型')
    return
  }

  const history = buildHistoryMessages(turns.value, promptText)
  const reqPayload: PlaygroundChatRequest = {
    model: selectedModel.value,
    ingressProtocol: ingressProtocol.value,
    channelId: selectedChannelId.value === AUTO_CHANNEL ? null : selectedChannelId.value,
    stream: stream.value,
    systemPrompt: systemPrompt.value.trim() ? systemPrompt.value : null,
    messages: history,
    temperature: temperature.value,
    maxTokens: maxTokens.value,
    enablePromptCaching: ingressProtocol.value === 'anthropic' ? enablePromptCaching.value : false,
  }

  const rawSseBuffer: PlaygroundSseEvent[] = markRaw([])
  const turn = shallowReactive<PlaygroundTurn>({
    id: `${Date.now()}-${Math.random().toString(36).slice(2, 8)}`,
    index: turns.value.length + 1,
    createdAt: new Date().toISOString(),
    userContent: promptText,
    model: selectedModel.value,
    ingressProtocol: ingressProtocol.value,
    stream: stream.value,
    status: 'streaming',
    assistantContent: '',
    reasoningContent: '',
    finishReason: null,
    traceId: null,
    traceStored: false,
    request: null,
    response: null,
    routing: null,
    timing: null,
    usage: null,
    error: null,
    rawSseEvents: rawSseBuffer,
    sseTotalCount: 0,
    sseOmittedCount: 0,
    sseVersion: 0,
    reasoningExpanded: false,
  })

  turns.value = [...turns.value, turn]
  focusedTurnId.value = turn.id
  streaming.value = true
  abortController = new AbortController()
  scheduleScrollToBottom(true)

  // 非响应式流式合帧缓冲：高频 SSE 帧先落普通 JS 内存，按 ~50ms + rAF 合并刷入 Vue（<= 20 Hz）
  let pendingText = ''
  let pendingReasoning = ''
  let accText = ''
  let accReasoning = ''
  let totalSseCount = 0
  let pendingSseAdded = 0
  let flushTimer: ReturnType<typeof setTimeout> | null = null
  let flushRaf: number | null = null
  let lastFlushAt = 0

  const cancelScheduledFlush = () => {
    if (flushTimer !== null) {
      clearTimeout(flushTimer)
      flushTimer = null
    }
    if (flushRaf !== null) {
      cancelAnimationFrame(flushRaf)
      flushRaf = null
    }
  }

  const flushBufferedToTurn = (scroll = true) => {
    let textChanged = false
    if (pendingText) {
      accText += pendingText
      pendingText = ''
      turn.assistantContent = accText
      textChanged = true
    }
    if (pendingReasoning) {
      accReasoning += pendingReasoning
      pendingReasoning = ''
      turn.reasoningContent = accReasoning
      textChanged = true
    }
    if (pendingSseAdded > 0) {
      pendingSseAdded = 0
      turn.sseTotalCount = totalSseCount
      turn.sseOmittedCount = Math.max(0, totalSseCount - rawSseBuffer.length)
      turn.sseVersion++
    }
    if (scroll && textChanged) {
      scheduleScrollToBottom(false)
    }
  }

  const runFrameFlush = () => {
    flushRaf = null
    lastFlushAt = performance.now()
    flushBufferedToTurn(true)
  }

  const scheduleFlush = () => {
    if (flushRaf !== null || flushTimer !== null) return
    const elapsed = performance.now() - lastFlushAt
    if (elapsed >= STREAM_FLUSH_MS) {
      flushRaf = requestAnimationFrame(runFrameFlush)
    } else {
      flushTimer = setTimeout(() => {
        flushTimer = null
        flushRaf = requestAnimationFrame(runFrameFlush)
      }, Math.max(0, STREAM_FLUSH_MS - elapsed))
    }
  }

  const ingestChunks = (chunks: PlaygroundChunkEvent[]) => {
    for (let i = 0; i < chunks.length; i++) {
      const chunk = chunks[i]
      if (chunk.reasoningDelta) pendingReasoning += chunk.reasoningDelta
      if (chunk.textDelta) pendingText += chunk.textDelta
      if (chunk.sseEvent) {
        totalSseCount++
        rawSseBuffer.push(chunk.sseEvent)
        pendingSseAdded++
      }
    }
    if (rawSseBuffer.length > SSE_COMPACT_TRIGGER) {
      compactSseEventsInPlace(rawSseBuffer, false)
    }
    scheduleFlush()
  }

  activeStreamFlushAndCancel = (flushPending: boolean) => {
    cancelScheduledFlush()
    if (flushPending) {
      compactSseEventsInPlace(rawSseBuffer, true)
      flushBufferedToTurn(false)
    }
  }

  try {
    if (reqPayload.stream) {
      await playgroundChatStream(
        reqPayload,
        {
          onMeta(meta) {
            turn.traceId = meta.traceId
            turn.request = meta.request ? markRaw(meta.request) : null
          },
          onChunks: ingestChunks,
          onDone(done) {
            cancelScheduledFlush()
            flushBufferedToTurn(false)
            applyDoneToTurn(turn, done, { events: rawSseBuffer, totalCount: totalSseCount })
            scheduleScrollToBottom(false)
          },
          onError(err) {
            cancelScheduledFlush()
            compactSseEventsInPlace(rawSseBuffer, true)
            flushBufferedToTurn(false)
            applyErrorToTurn(turn, err, true)
            scheduleScrollToBottom(true)
          },
        },
        abortController.signal,
      )
    } else {
      const res = await playgroundChat(reqPayload, abortController.signal)
      if (res.ok) {
        applyDoneToTurn(turn, res.data)
      } else {
        applyErrorToTurn(turn, res.error, false)
      }
      scheduleScrollToBottom(true)
    }
  } catch (e: any) {
    cancelScheduledFlush()
    compactSseEventsInPlace(rawSseBuffer, true)
    flushBufferedToTurn(false)
    if (e?.name === 'AbortError' || abortController?.signal.aborted) {
      if (turn.status === 'streaming') turn.status = 'aborted'
    } else {
      turn.status = 'error'
      const raw = e instanceof Error ? e.message : String(e)
      turn.error = markRaw({
        error: true as const,
        status: 0,
        errorType: 'network_error',
        message: '连不上网关，请检查网络后重试',
        rawError: raw,
        traceId: turn.traceId,
        traceStored: turn.traceStored,
        request: turn.request,
        response: turn.response,
        routing: turn.routing,
        timing: turn.timing,
      })
    }
  } finally {
    cancelScheduledFlush()
    activeStreamFlushAndCancel = null
    abortController = null
    streaming.value = false
  }
}

function toggleTurnReasoning(turn: PlaygroundTurn) {
  turn.reasoningExpanded = !turn.reasoningExpanded
}

function goTrace(traceId: string | null) {
  if (!traceId) return
  router.push({ path: '/logs', query: { traceId } })
}

function goChannels() {
  router.push('/channels')
}
</script>

<template>
  <div class="playground page-view">
    <Teleport to="#page-actions" defer>
      <el-button v-if="isWide" @click="inspectorOpen = !inspectorOpen">
        <PhSidebarSimple :size="15" />
        {{ inspectorOpen ? '收起观测' : '展开观测' }}
      </el-button>
      <el-button v-else @click="drawerOpen = true">
        <PhSidebarSimple :size="15" />
        本轮观测
        <span v-if="focusedTurn" class="turn-pill num">#{{ focusedTurn.index }}</span>
      </el-button>
      <el-button @click="startNewSession">
        <PhPlus :size="15" />新建会话
      </el-button>
    </Teleport>

    <div class="workbench" :class="{ 'single-col': !isWide || !inspectorOpen }">
      <!-- 左栏：多轮对话调试工作区 -->
      <section class="panel chat-pane">
        <!-- 1. 顶部参数条 -->
        <div class="config-bar">
          <div class="config-row">
            <el-select
              v-model="selectedModel"
              class="model-select"
              filterable
              :loading="loadingCatalog"
              placeholder="选择调试模型"
              aria-label="模型"
            >
              <el-option v-for="m in models" :key="m.name" :label="m.name" :value="m.name">
                <div class="opt-row">
                  <span class="mono opt-main">{{ m.name }}</span>
                  <span class="opt-sub num">{{ m.deployments.filter((d) => d.enabled).length }} 渠道</span>
                </div>
              </el-option>
            </el-select>

            <el-select v-model="ingressProtocol" class="proto-select" placeholder="入口协议" aria-label="入口协议">
              <el-option v-for="p in INGRESS_PROTOCOL_OPTIONS" :key="p.value" :label="p.label" :value="p.value">
                <div class="opt-row">
                  <span class="opt-main">{{ p.label }}</span>
                  <span class="mono opt-sub">{{ p.endpoint }}</span>
                </div>
              </el-option>
            </el-select>

            <el-select v-model="selectedChannelId" class="channel-select" placeholder="路由渠道" aria-label="路由渠道">
              <el-option :value="AUTO_CHANNEL" label="自动路由">
                <div class="opt-row">
                  <span class="opt-main">自动路由</span>
                  <span class="opt-sub">亲和 + 熔断容灾</span>
                </div>
              </el-option>
              <el-option
                v-for="ch in enabledChannels"
                :key="ch.id"
                :value="ch.id"
                :label="ch.name"
                :disabled="!channelServesSelected(ch)"
              >
                <div class="opt-row">
                  <span class="opt-main">{{ ch.name }}</span>
                  <span class="opt-tags">
                    <span class="opt-sub mono">{{ getProtocolShortLabel(ch.protocol) }}</span>
                    <PhGlobe v-if="ch.proxyUrl" :size="12" class="proxy-ico" title="已配置代理" />
                    <span v-if="!channelServesSelected(ch)" class="opt-unavail">未部署</span>
                  </span>
                </div>
              </el-option>
            </el-select>

            <label class="stream-toggle" title="启用 SSE 流式响应以观测首字耗时 TTFT 与逐帧输出">
              <el-switch v-model="stream" size="small" />
              <span>Stream</span>
            </label>

            <div class="config-right">
              <button
                type="button"
                class="tool-btn"
                :class="{ active: advancedOpen }"
                @click="advancedOpen = !advancedOpen"
              >
                <PhSlidersHorizontal :size="14" />
                <span>高级参数</span>
                <i v-if="hasAdvancedChanges" class="adv-dot" aria-label="已修改高级参数" />
              </button>
            </div>
          </div>

          <!-- 折叠高级参数区（SmoothCollapse 零抖动平滑折叠） -->
          <SmoothCollapse :open="advancedOpen">
            <div class="advanced-box">
              <div class="sys-field">
                <div class="field-head">
                  <label class="field-label">System Prompt</label>
                  <button type="button" class="link-btn" @click="applyLongCacheTemplate">
                    <PhFlask :size="12" />填入长上下文缓存测试模板（&gt; 1,200 tokens）
                  </button>
                </div>
                <el-input
                  v-model="systemPrompt"
                  type="textarea"
                  :rows="3"
                  resize="vertical"
                  placeholder="可选：填写系统指令；建议填入 > 1,024 tokens 长前缀以实测 Prompt Caching 命中"
                />
              </div>

              <div class="param-grid">
                <div class="param-item">
                  <div class="field-head">
                    <label class="field-label">Temperature</label>
                    <button v-if="temperature !== null" type="button" class="link-btn muted-link" @click="temperature = null">
                      恢复默认
                    </button>
                  </div>
                  <div class="temp-row">
                    <el-slider
                      :model-value="temperature ?? 1"
                      :min="0"
                      :max="2"
                      :step="0.1"
                      :show-tooltip="false"
                      @update:model-value="(v: number | number[]) => { temperature = Array.isArray(v) ? v[0] : v }"
                    />
                    <el-input-number
                      v-model="temperature"
                      :min="0"
                      :max="2"
                      :step="0.1"
                      :precision="1"
                      :controls="false"
                      size="small"
                      placeholder="默认"
                      class="temp-num"
                    />
                  </div>
                </div>

                <div class="param-item">
                  <div class="field-head">
                    <label class="field-label">Max Tokens</label>
                    <button v-if="maxTokens !== null" type="button" class="link-btn muted-link" @click="maxTokens = null">
                      恢复默认
                    </button>
                  </div>
                  <el-input-number
                    v-model="maxTokens"
                    :min="1"
                    :max="128000"
                    :step="256"
                    :controls="false"
                    size="small"
                    placeholder="留空使用模型默认"
                    class="max-tok-input"
                  />
                </div>

                <div class="param-item">
                  <div class="field-head">
                    <label class="field-label">Prompt Caching 断点</label>
                  </div>
                  <el-tooltip
                    :disabled="ingressProtocol === 'anthropic'"
                    content="只有 Anthropic 协议需要手动断点，其他协议由上游自动缓存"
                    placement="top"
                  >
                    <div class="cache-switch-row" :class="{ disabled: ingressProtocol !== 'anthropic' }">
                      <el-switch
                        v-model="enablePromptCaching"
                        size="small"
                        :disabled="ingressProtocol !== 'anthropic'"
                      />
                      <span class="cache-switch-text">
                        <template v-if="ingressProtocol === 'anthropic'">
                          自动注入 <code class="mono">cache_control</code>
                        </template>
                        <template v-else>上游自动前缀缓存</template>
                      </span>
                    </div>
                  </el-tooltip>
                </div>
              </div>
            </div>
          </SmoothCollapse>

          <!-- 会话累计汇总微条 -->
          <div v-if="turns.length >= 1" class="session-strip">
            <span class="num">共 <b>{{ sessionSummary.count }}</b> 轮</span>
            <span class="dot-sep">·</span>
            <span class="num">
              总输入 <b>{{ fmtInt(sessionSummary.totalInput) }}</b>
              <span class="muted">（缓存命中 {{ fmtInt(sessionSummary.cacheRead) }} · {{ sessionSummary.hitRateText }}）</span>
            </span>
            <span class="dot-sep">·</span>
            <span class="num">总输出 <b>{{ fmtInt(sessionSummary.totalOutput) }}</b></span>
            <span class="dot-sep">·</span>
            <span>累计费用 <Money :value="sessionSummary.totalCost" strong /><span v-if="sessionSummary.uncounted" class="muted">（{{ sessionSummary.uncounted }} 轮没有用量数据，没有计入）</span></span>
          </div>
        </div>

        <!-- 2. 中间多轮消息流 -->
        <div ref="streamRef" class="message-stream" @scroll.passive="onStreamScroll">
          <div class="stream-inner">
            <!-- 空对话态 -->
            <div v-if="!turns.length" class="empty-chat">
              <div class="empty-badge" aria-hidden="true">
                <PhFlask :size="26" weight="duotone" />
              </div>
              <h2>开始调试模型与 Prompt Caching</h2>
              <p>选择任意目录模型与标准入口协议发起多轮对话，实时观察首字耗时、渠道路由、思考过程、缓存读写命中率及原始请求/响应明细。</p>

              <div class="prompt-cards">
                <button
                  v-for="card in QUICK_PROMPTS"
                  :key="card.id"
                  type="button"
                  class="prompt-card"
                  @click="applyQuickPrompt(card)"
                >
                  <span class="card-head">
                    <span class="card-ico"><component :is="card.icon" :size="16" /></span>
                    <span class="card-title">{{ card.title }}</span>
                  </span>
                  <span class="card-desc">{{ card.desc }}</span>
                </button>
              </div>
            </div>

            <!-- 多轮消息列表（独立子组件隔离，流式生成第 N 轮时第 1 ~ N-1 轮零重算、零 DOM 重建） -->
            <template v-else>
              <PlaygroundTurnCard
                v-for="(turn, idx) in turns"
                :key="turn.id"
                :turn="turn"
                :idx="idx"
                :focused="effectiveFocusedTurnId === turn.id"
                :streaming="streaming"
                @focus="(open) => focusTurn(turn, open)"
                @edit="editAndResend(idx)"
                @regenerate="regenerateTurn(idx)"
                @toggle-reasoning="toggleTurnReasoning(turn)"
                @go-trace="goTrace"
                @go-channels="goChannels"
              />
            </template>
          </div>
        </div>

        <!-- 3. 底部多行输入区 -->
        <div class="composer-wrap">
          <p v-if="editingIndex != null" class="composer-note editing">
            正在修改第 {{ editingIndex + 1 }} 轮，发送后会替换它{{ editingIndex + 1 < turns.length ? '和后面的对话' : '' }}
            <button type="button" class="link-btn" @click="cancelEdit">取消修改</button>
          </p>
          <div class="composer-box">
            <textarea
              ref="inputRef"
              v-model="inputText"
              class="composer-input"
              aria-label="调试消息"
              rows="2"
              placeholder="输入调试消息…（Enter 发送，Shift + Enter 换行）"
              @keydown="onInputKeydown"
              @input="autoResizeTextarea"
            />
            <div class="composer-foot">
              <div class="composer-meta">
                <button
                  type="button"
                  class="sys-chip"
                  :class="{ active: advancedOpen || systemPrompt.trim().length > 0 }"
                  @click="advancedOpen = !advancedOpen"
                >
                  <PhChatCircleText :size="13" />
                  <span>System Prompt</span>
                </button>
                <span class="param-summary" :title="activeParamsSummary">{{ activeParamsSummary }}</span>
              </div>

              <div class="composer-actions">
                <el-button v-if="streaming" type="danger" @click="abortGeneration(true)">
                  <PhStopCircle :size="15" weight="fill" />停止生成
                </el-button>
                <el-button v-else type="primary" :disabled="!inputText.trim() || !selectedModel" @click="onSubmit">
                  <PhPaperPlaneTilt :size="15" weight="fill" />发送
                </el-button>
              </div>
            </div>
          </div>
          <p class="composer-note">内容会发给所选渠道的上游，并保存到请求 Trace。模型的回复可能有误。</p>
        </div>
      </section>

      <!-- 右栏（宽屏 >= 1280px 且未收起时常驻；收起时完全卸载零计算） -->
      <aside v-if="isWide && inspectorOpen" class="panel inspector-pane">
        <PlaygroundInspector
          :turn="focusedTurn"
          :turn-index="focusedIndex"
          :total-turns="turns.length"
          :active="isWide && inspectorOpen"
          mode="panel"
          @prev="stepTurn(-1)"
          @next="stepTurn(1)"
          @close="inspectorOpen = false"
        />
      </aside>
    </div>

    <!-- 窄分屏（< 1280px）浮岛抽屉检查器（关闭时销毁组件，杜绝后台重计算） -->
    <el-drawer
      v-model="drawerOpen"
      append-to-body
      destroy-on-close
      class="rtl"
      size="min(540px, calc(100vw - 24px))"
      :with-header="false"
    >
      <PlaygroundInspector
        v-if="drawerOpen"
        :turn="focusedTurn"
        :turn-index="focusedIndex"
        :total-turns="turns.length"
        :active="drawerOpen"
        mode="drawer"
        @prev="stepTurn(-1)"
        @next="stepTurn(1)"
        @close="drawerOpen = false"
      />
    </el-drawer>
  </div>
</template>

<style scoped>
.composer-note {
  margin: 8px 4px 0;
  font-size: 12px;
  color: var(--text-tertiary);
}

.composer-note.editing {
  margin: 0 4px 8px;
  color: var(--text-primary);
}
.playground {
  height: calc(100dvh - 188px);
  min-height: 540px;
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.turn-pill {
  padding: 2px 6px;
  border-radius: 9999px;
  font-size: 11px;
  font-weight: 500;
  color: var(--text-primary);
  background: var(--surface-recessed);
  border: 1px solid var(--border-subtle);
}

.workbench {
  flex: 1;
  min-height: 0;
  display: grid;
  grid-template-columns: minmax(0, 1fr) clamp(400px, 38%, 680px);
  gap: 16px;
}

.workbench.single-col {
  grid-template-columns: minmax(0, 1fr);
}

.chat-pane,
.inspector-pane {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  min-width: 0;
  /* 纯白/深墨实色扁平双栏，严守零 backdrop-filter 60fps 性能红线 */
  background: var(--surface-card);
  border: 1px solid var(--border-subtle);
  border-radius: var(--r-card);
  box-shadow: var(--shadow-card);
  contain: layout style paint;
}

/* ---------- 顶部参数条 ---------- */

.config-bar {
  flex: none;
  border-bottom: 1px solid var(--border-subtle);
}

.config-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 12px 20px;
}

.config-row :deep(.el-select__wrapper) {
  min-height: 34px;
  height: 34px;
}

.model-select {
  width: 150px;
  flex: 1 1 130px;
  max-width: 260px;
}
.model-select :deep(.el-select__selected-item) {
  font-family: var(--font-mono);
  font-size: 13px;
}

.proto-select {
  width: 128px;
  flex: 0 1 128px;
}

.channel-select {
  width: 108px;
  flex: 0 1 108px;
}

.opt-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  width: 100%;
}
.opt-main {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.opt-sub {
  font-size: 12px;
  color: var(--text-tertiary);
  flex: none;
}
.opt-tags {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex: none;
}
.proxy-ico { color: var(--accent); }
.opt-unavail {
  font-size: 11px;
  color: var(--warn-text);
}

.stream-toggle {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  font-weight: 500;
  color: var(--text-secondary);
  cursor: pointer;
  user-select: none;
  padding: 0 4px;
}

.config-right {
  margin-left: auto;
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.tool-btn {
  position: relative;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 34px;
  padding: 0 12px;
  border-radius: var(--r-md);
  border: 1px solid var(--border-default);
  background: var(--surface-card);
  color: var(--text-secondary);
  box-shadow: var(--shadow-control);
  font-family: inherit;
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
  transition: background-color 140ms var(--ease-standard),
              border-color 140ms var(--ease-standard),
              color 140ms var(--ease-standard),
              transform var(--dur-instant) var(--ease-standard);
}
.tool-btn:not(:disabled):active {
  transform: scale(0.975);
}
.tool-btn.icon-only {
  width: 34px;
  padding: 0;
  justify-content: center;
}
.tool-btn:hover:not(:disabled) {
  border-color: var(--border-strong);
  color: var(--text-primary);
  background: var(--surface-card-nested);
}
.tool-btn.active {
  color: var(--primary-ink);
  background: var(--primary-bg);
  border-color: var(--primary-bg);
  box-shadow: none;
}
.tool-btn:disabled {
  opacity: 0.42;
  cursor: not-allowed;
}
.adv-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--brand-accent);
}

/* 高级参数折叠面板 */
.advanced-box {
  max-height: 40vh;
  overflow-y: auto;
  padding: 12px 20px 14px;
  border-top: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.field-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 6px;
}
.field-label {
  font-size: 12px;
  font-weight: 500;
  color: var(--text-secondary);
}

.link-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  border: 0;
  padding: 0;
  background: transparent;
  color: var(--accent);
  font-family: inherit;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
}
.link-btn:hover { text-decoration: underline; }
.link-btn.muted-link { color: var(--text-tertiary); font-weight: 400; }
.link-btn.muted-link:hover { color: var(--text-primary); }

.param-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
  align-items: start;
}
@media (max-width: 760px) {
  .param-grid {
    grid-template-columns: 1fr;
  }
}

.temp-row {
  display: flex;
  align-items: center;
  gap: 10px;
}
.temp-row :deep(.el-slider) { flex: 1; }
.temp-num { width: 64px; flex: none; }
.max-tok-input { width: 100%; }

.cache-switch-row {
  display: flex;
  align-items: center;
  gap: 8px;
  height: 30px;
  padding: 0 10px;
  border-radius: var(--r-md);
  border: 1px solid var(--border-subtle);
  background: var(--surface-input);
}
.cache-switch-row.disabled {
  background: var(--surface-recessed);
  color: var(--text-tertiary);
}
.cache-switch-text {
  font-size: 12px;
  color: var(--text-secondary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* 会话累计汇总微条 */
.session-strip {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 8px 20px;
  border-top: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  font-size: 12px;
  color: var(--text-secondary);
}
.session-strip b { color: var(--text-primary); font-weight: 600; }
.dot-sep { color: var(--text-tertiary); }

/* ---------- 中间多轮消息流 ---------- */

.message-stream {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 18px 20px;
  contain: content;
  overflow-anchor: none;
  will-change: scroll-position;
}

.stream-inner {
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 16px;
}

/* 空对话态 */
.empty-chat {
  padding: 40px 12px 20px;
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
}
.empty-badge {
  width: 52px;
  height: 52px;
  border-radius: 14px;
  display: grid;
  place-items: center;
  color: var(--primary-ink);
  background: var(--primary-bg);
  margin-bottom: 16px;
}
.empty-chat h2 {
  margin: 0 0 8px;
  font-size: 16px;
  font-weight: 600;
  letter-spacing: -0.01em;
  color: var(--text-primary);
}
.empty-chat > p {
  margin: 0 0 24px;
  max-width: 540px;
  font-size: 14px;
  line-height: 1.6;
  color: var(--text-secondary);
}

.prompt-cards {
  width: 100%;
  max-width: 1040px;
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
  text-align: left;
}
@media (max-width: 780px) {
  .prompt-cards {
    grid-template-columns: 1fr;
  }
}

.prompt-card {
  padding: 14px 16px;
  border-radius: var(--r-lg);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  cursor: pointer;
  font-family: inherit;
  text-align: left;
  display: flex;
  flex-direction: column;
  gap: 8px;
  transition: border-color 140ms var(--ease-quick), background-color 140ms var(--ease-quick), box-shadow 140ms var(--ease-quick);
}
.prompt-card:hover {
  border-color: var(--border-strong);
  background: var(--surface-card);
  box-shadow: var(--shadow-control);
}
.card-head {
  display: flex;
  align-items: center;
  gap: 8px;
}
.card-ico {
  width: 28px;
  height: 28px;
  border-radius: 8px;
  display: grid;
  place-items: center;
  color: var(--text-primary);
  background: var(--surface-card);
  border: 1px solid var(--border-subtle);
  flex: none;
}
.card-title {
  font-size: 14px;
  font-weight: 500;
  color: var(--text-primary);
}
.card-desc {
  display: block;
  margin: 0;
  font-size: 12px;
  line-height: 1.5;
  color: var(--text-tertiary);
}

/* ---------- 底部多行输入区（与顶部工具栏统一 20px 左右边界，取消窄 max-width 割裂感） ---------- */

.composer-wrap {
  flex: none;
  padding: 16px 20px;
  border-top: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
}

.composer-box {
  width: 100%;
  box-sizing: border-box;
  border-radius: var(--r-lg);
  border: 1px solid var(--border-default);
  background: var(--surface-input);
  padding: 12px 14px 10px;
  transition: border-color 140ms var(--ease-standard), box-shadow 140ms var(--ease-standard);
}
.composer-box:focus-within {
  border-color: var(--border-strong);
  box-shadow: var(--accent-ring);
}

.composer-input {
  width: 100%;
  min-height: 52px;
  max-height: 160px;
  resize: none;
  border: 0;
  outline: 0;
  padding: 0;
  background: transparent;
  color: var(--text-primary);
  font-family: var(--font-sans);
  font-size: 14px;
  line-height: 1.6;
  box-sizing: border-box;
}
.composer-input::placeholder {
  color: var(--text-tertiary);
}

.composer-foot {
  margin-top: 8px;
  padding-top: 10px;
  border-top: 1px solid var(--border-subtle);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.composer-meta {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  flex: 1;
}

.sys-chip {
  flex: none;
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 28px;
  padding: 0 10px;
  border-radius: 7px;
  border: 1px solid var(--border-default);
  background: var(--surface-card-nested);
  color: var(--text-secondary);
  font-family: inherit;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
}
.sys-chip:hover {
  border-color: var(--border-strong);
  color: var(--text-primary);
}
.sys-chip.active {
  color: var(--primary-ink);
  background: var(--primary-bg);
  border-color: var(--primary-bg);
}

.param-summary {
  font-size: 12px;
  color: var(--text-tertiary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.composer-actions {
  flex: none;
}
</style>
