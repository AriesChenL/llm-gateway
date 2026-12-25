<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import {
  PhArrowSquareOut,
  PhArrowsLeftRight,
  PhBrain,
  PhCaretRight,
  PhClock,
  PhCode,
  PhCopy,
  PhLightning,
  PhLink,
  PhWrench,
  PhX,
} from '@phosphor-icons/vue'
import { api, ApiError, copyText, fmtDurationHuman, fmtInt, fmtMs, fmtPercent, fmtTime, type SessionSummary } from '../api'
import { useLookups } from '../lookups'
import { fallbackReasonLabel } from '../utils/fallback'
import { extractLastInputCue, finishNotice, parseResponsePreview } from '../utils/session'
import type { Log } from './TraceDrawer.vue'
import { useLoad } from '../composables/useLoad'
import CodeBlock from './CodeBlock.vue'
import LoadError from './LoadError.vue'
import Money from './Money.vue'
import StatusBadge from './StatusBadge.vue'
import { statusKind } from './status'

interface SessionDetailResponse {
  summary: SessionSummary
  turns: Log[]
  truncated: boolean
}

/** covered：正在看其中一步的 Trace，先收起自己，保留内容和滚动位置 */
const props = defineProps<{
  sessionId: string | null
  covered?: boolean
}>()

const emit = defineEmits<{
  close: []
  openTrace: [log: Log, turns: Log[]]
}>()

const router = useRouter()
const { channelName, userName, keyLabel } = useLookups()

const detail = ref<SessionDetailResponse | null>(null)
const expandedReqIds = ref<Set<string>>(new Set())
const expandedReasoningIds = ref<Set<string>>(new Set())

const shareLink = computed(() =>
  props.sessionId ? `${location.origin}/sessions?sessionId=${encodeURIComponent(props.sessionId)}` : '',
)

const summary = computed(() => detail.value?.summary ?? null)
const turns = computed(() => detail.value?.turns ?? [])

const spanMs = computed(() => {
  if (!summary.value) return 0
  const start = new Date(summary.value.firstAt).getTime()
  const end = new Date(summary.value.lastAt).getTime()
  return Number.isFinite(start) && Number.isFinite(end) ? Math.max(0, end - start) : 0
})

const spanText = computed(() => formatSpanMs(spanMs.value))
const totalDurationText = computed(() => formatSpanMs(summary.value?.totalDurationMs ?? 0))

function formatSpanMs(ms: number): string {
  if (ms < 1000) return `${Math.round(ms)} ms`
  if (ms < 60_000) return `${(ms / 1000).toFixed(1)} 秒`
  return fmtDurationHuman(Math.round(ms / 1000))
}

const mergedTagEntries = computed(() => Object.entries(summary.value?.customHeaders ?? {}))

const { loading, loadError, load } = useLoad(async () => {
  const res = await api<SessionDetailResponse>('GET', `/sessions/detail?sessionId=${encodeURIComponent(props.sessionId!)}`)
    .catch((e) => {
      if (e instanceof ApiError && /not found/i.test(e.message)) e.message = '没有找到这个会话，可能已经超过保留时间'
      throw e
    })
  return () => { detail.value = res }
}, () => false)

watch(
  () => props.sessionId,
  (sid) => {
    expandedReqIds.value = new Set()
    expandedReasoningIds.value = new Set()
    detail.value = null
    if (sid) load()
  },
  { immediate: true },
)

function offsetFromStart(createdAt: string): string {
  if (!summary.value) return '+0ms'
  const delta = new Date(createdAt).getTime() - new Date(summary.value.firstAt).getTime()
  if (!Number.isFinite(delta) || delta <= 0) return '+0s'
  if (delta < 1000) return `+${delta}ms`
  return `+${(delta / 1000).toFixed(1)}s`
}

function toggleReqPreview(traceId: string) {
  const next = new Set(expandedReqIds.value)
  if (next.has(traceId)) next.delete(traceId)
  else next.add(traceId)
  expandedReqIds.value = next
}

function toggleReasoning(traceId: string) {
  const next = new Set(expandedReasoningIds.value)
  if (next.has(traceId)) next.delete(traceId)
  else next.add(traceId)
  expandedReasoningIds.value = next
}

function toggleAllRequests(expand: boolean) {
  expandedReqIds.value = expand ? new Set(turns.value.map((t) => t.traceId)) : new Set()
}

function formatJsonPretty(raw: string): string {
  try {
    return JSON.stringify(JSON.parse(raw), null, 2)
  } catch {
    return raw
  }
}

function openInLogs() {
  if (!props.sessionId) return
  const sid = props.sessionId
  emit('close')
  void router.push({ path: '/logs', query: { sessionId: sid } })
}
</script>

<template>
  <el-drawer
    append-to-body
    :model-value="sessionId != null && !covered"
    title="会话回溯"
    size="min(880px, 95vw)"
    :with-header="false"
    @close="covered || emit('close')"
  >
    <div v-if="sessionId" class="replay">
      <header class="top">
        <div class="top-main">
          <div class="title-line">
            <h2 class="mono session-title" :title="sessionId">{{ sessionId }}</h2>
            <StatusBadge v-if="summary" kind="info" :label="`${summary.turns} 轮调用`" />
            <StatusBadge v-if="summary && summary.errors > 0" kind="err" :label="`${summary.errors} 次失败`" />
            <StatusBadge v-if="summary && summary.fallbackCount > 0" kind="warn" :icon="PhArrowsLeftRight" :label="`${summary.fallbackCount} 次降级`" />
          </div>
          <p v-if="summary" class="sub-line num">
            {{ fmtTime(summary.firstAt) }} → {{ fmtTime(summary.lastAt) }}
            · 跨度 {{ spanText }}
            · 模型累计耗时 {{ totalDurationText }}
          </p>
        </div>
        <div class="top-ops">
          <el-button size="small" @click="copyText(sessionId, '已复制 Session ID')"><PhCopy :size="13" />复制</el-button>
          <el-button size="small" @click="copyText(shareLink, '已复制回溯链接')"><PhLink :size="13" />链接</el-button>
          <el-button size="small" @click="openInLogs"><PhArrowSquareOut :size="13" />Trace 列表</el-button>
          <el-button circle size="small" text aria-label="关闭" @click="emit('close')"><PhX :size="16" /></el-button>
        </div>
      </header>

      <div v-if="loading" class="loading-box">
        <el-skeleton :rows="6" animated />
      </div>

      <LoadError v-else-if="loadError" what="会话" :message="loadError" :loading="loading" @retry="load" />

      <div v-else-if="summary" class="body">
        <!-- 会话汇总指标条 -->
        <div class="kpi-strip">
          <div class="metric">
            <span>归属 · 客户端</span>
            <strong>{{ userName(summary.userId) }} · {{ keyLabel(summary.apiKeyId) }}</strong>
            <small v-if="summary.clientApp">{{ summary.clientApp }}</small>
          </div>
          <div class="metric">
            <span>累计 Token（入 / 缓读 / 出）</span>
            <strong class="num mono">{{ fmtInt(summary.inputTokens) }} / {{ fmtInt(summary.cacheReadTokens) }} / {{ fmtInt(summary.outputTokens) }}</strong>
            <small class="num">缓存命中 {{ summary.cacheHitRate == null ? '-' : fmtPercent(summary.cacheHitRate) }}</small>
          </div>
          <div class="metric">
            <span>会话总费用</span>
            <strong><Money :value="summary.totalCost" /></strong>
            <small class="mono">{{ summary.models.join(' · ') }}</small>
          </div>
        </div>

        <div v-if="mergedTagEntries.length" class="tag-strip">
          <span class="tag-lbl">自定义标签</span>
          <span v-for="[k, v] in mergedTagEntries" :key="k" class="tag-chip mono">
            <em>{{ k }}</em>={{ v }}
          </span>
        </div>

        <div class="timeline-bar">
          <span class="timeline-title">
            ReAct 对话回溯时间轴（按调用先后正序，共 {{ turns.length }} 步<template v-if="detail?.truncated">，仅展示前 500 步</template>）
          </span>
          <div class="timeline-ops">
            <button type="button" class="mini-link" @click="toggleAllRequests(true)">全部展开请求快照</button>
            <button type="button" class="mini-link" @click="toggleAllRequests(false)">全部折叠</button>
          </div>
        </div>

        <!-- 逐步回溯时间轴 -->
        <ol class="turns-list">
          <li v-for="(turn, idx) in turns" :key="turn.traceId" class="turn-card" :class="{ failed: turn.statusCode !== 200 }">
            <div class="turn-head">
              <div class="turn-id">
                <span class="step-badge num">Step {{ idx + 1 }}</span>
                <StatusBadge
                  :kind="turn.statusCode == null ? 'err' : statusKind(turn.statusCode)"
                  :label="turn.statusCode ?? '中断'"
                />
                <span class="mono turn-model">{{ turn.model }}</span>
                <span v-if="turn.channelId != null" class="turn-ch">{{ channelName(turn.channelId) }}</span>
                <StatusBadge v-if="turn.stream" kind="info" :icon="PhLightning" label="流式" />
                <StatusBadge
                  v-if="turn.fallbackFromModel"
                  kind="warn"
                  :icon="PhArrowsLeftRight"
                  :label="`${fallbackReasonLabel(turn.fallbackReason)} ← ${turn.fallbackFromModel}`"
                />
              </div>
              <div class="turn-meta num">
                <span class="offset"><PhClock :size="12" />{{ offsetFromStart(turn.createdAt) }}</span>
                <span>{{ fmtMs(turn.ttftMs) }} / {{ fmtMs(turn.durationMs) }}</span>
                <span><Money :value="turn.cost" :estimated="turn.usageEstimated" /></span>
                <button type="button" class="mini-link" @click="emit('openTrace', turn, turns)">完整 Trace</button>
              </div>
            </div>

            <!-- 单步扩展标签 & 用量 -->
            <div class="turn-sub">
              <span class="num mono token-mini">
                入 {{ fmtInt(turn.inputTokens) }} · 缓读 {{ fmtInt(turn.cacheReadTokens) }} · 出 {{ fmtInt(turn.outputTokens) }}
                <template v-if="turn.messageCount != null"> · {{ turn.messageCount }} 条消息</template>
              </span>
              <div v-if="turn.customHeaders && Object.keys(turn.customHeaders).length" class="turn-tags">
                <span v-for="(val, key) in turn.customHeaders" :key="key" class="turn-tag mono">
                  {{ key }}={{ val }}
                </span>
              </div>
            </div>

            <!-- 本步输入触发摘要 -->
            <div v-if="extractLastInputCue(turn.requestPreview)" class="io-box input-box">
              <span class="io-role">{{ extractLastInputCue(turn.requestPreview)!.role }}</span>
              <span class="io-text">{{ extractLastInputCue(turn.requestPreview)!.summary }}</span>
            </div>

            <!-- 失败错误展示 -->
            <div v-if="turn.error" class="turn-error mono">{{ turn.error }}</div>

            <!-- 模型响应与 Tool Call 预览 -->
            <template v-if="parseResponsePreview(turn.responsePreview)">
              <div class="resp-box">
                <StatusBadge v-if="finishNotice(parseResponsePreview(turn.responsePreview)!.stopReason)" kind="warn"
                  :label="finishNotice(parseResponsePreview(turn.responsePreview)!.stopReason)!.text" />
                <div
                  v-if="parseResponsePreview(turn.responsePreview)!.reasoning"
                  class="reasoning-wrap"
                >
                  <button
                    type="button"
                    class="turn-collapse-btn"
                    :aria-expanded="expandedReasoningIds.has(turn.traceId)"
                    @click="toggleReasoning(turn.traceId)"
                  >
                    <PhCaretRight :size="12" :class="{ rotated: expandedReasoningIds.has(turn.traceId) }" />
                    <PhBrain :size="13" />
                    <span>思考过程（{{ parseResponsePreview(turn.responsePreview)!.reasoning!.length }} 字）</span>
                  </button>
                  <pre v-if="expandedReasoningIds.has(turn.traceId)" class="reasoning-pre">{{ parseResponsePreview(turn.responsePreview)!.reasoning }}</pre>
                </div>

                <div
                  v-if="parseResponsePreview(turn.responsePreview)!.toolCalls.length"
                  class="tools-wrap"
                >
                  <div
                    v-for="(tc, tIdx) in parseResponsePreview(turn.responsePreview)!.toolCalls"
                    :key="tc.id || tIdx"
                    class="tool-pill"
                  >
                    <div class="tool-head">
                      <PhWrench :size="13" class="tool-icon" />
                      <span class="mono tool-name">{{ tc.name }}</span>
                      <span v-if="tc.id" class="mono tool-id">{{ tc.id }}</span>
                    </div>
                    <pre v-if="tc.arguments" class="tool-args mono">{{ formatJsonPretty(tc.arguments) }}</pre>
                  </div>
                </div>

                <div
                  v-if="parseResponsePreview(turn.responsePreview)!.text"
                  class="assistant-text"
                >
                  {{ parseResponsePreview(turn.responsePreview)!.text }}
                </div>
              </div>
            </template>

            <!-- 可折叠的发往上游请求快照 -->
            <div v-if="turn.requestPreview" class="req-toggle-wrap">
              <button type="button" class="turn-collapse-btn" :aria-expanded="expandedReqIds.has(turn.traceId)" @click="toggleReqPreview(turn.traceId)">
                <PhCaretRight :size="12" :class="{ rotated: expandedReqIds.has(turn.traceId) }" />
                <PhCode :size="13" />
                <span>发往上游请求快照（{{ fmtInt(turn.requestPreview.length) }} 字符）</span>
              </button>
              <div v-if="expandedReqIds.has(turn.traceId)" class="req-code">
                <CodeBlock :code="formatJsonPretty(turn.requestPreview)" />
              </div>
            </div>
          </li>
        </ol>
      </div>
    </div>
  </el-drawer>
</template>

<style scoped>
.replay {
  height: 100%;
  display: flex;
  flex-direction: column;
  background: var(--surface-card);
}
.top {
  padding: 16px 20px;
  border-bottom: 1px solid var(--border-subtle);
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.top-main {
  min-width: min(100%, 320px);
  flex: 1 1 320px;
}
.title-line {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.session-title {
  margin: 0;
  font-size: 16px;
  font-weight: 600;
  color: var(--text-primary);
  word-break: break-all;
}
.sub-line {
  margin: 4px 0 0;
  font-size: 12px;
  color: var(--text-tertiary);
}
.top-ops {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}
.loading-box {
  padding: 24px 20px;
}
.body {
  flex: 1;
  overflow-y: auto;
  padding: 16px 20px 28px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.kpi-strip {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
}
@media (max-width: 680px) {
  .kpi-strip {
    grid-template-columns: 1fr;
  }
}
.metric {
  padding: 10px 12px;
  border-radius: var(--r-md);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.metric > span {
  font-size: 11px;
  color: var(--text-tertiary);
}
.metric strong {
  font-size: 13px;
  color: var(--text-primary);
}
.metric small {
  font-size: 11px;
  color: var(--text-secondary);
}
.tag-strip {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.tag-lbl {
  font-size: 12px;
  color: var(--text-tertiary);
}
.tag-chip {
  font-size: 11px;
  padding: 2px 8px;
  border-radius: var(--r-xs);
  border: 1px solid var(--accent-border);
  background: var(--accent-soft);
  color: var(--accent);
}
.tag-chip em {
  font-style: normal;
  opacity: 0.78;
}
.timeline-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.timeline-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-primary);
}
.timeline-ops {
  display: inline-flex;
  gap: 12px;
}
.mini-link {
  border: none;
  background: transparent;
  padding: 0;
  font-size: 12px;
  color: var(--accent);
  cursor: pointer;
}
.mini-link:hover {
  text-decoration: underline;
}
.turns-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.turn-card {
  padding: 12px 14px;
  border-radius: var(--r-md);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.turn-card.failed {
  border-color: var(--err-border);
}
.turn-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.turn-id {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
}
.step-badge {
  font-size: 11px;
  font-weight: 600;
  padding: 2px 7px;
  border-radius: var(--r-xs);
  background: var(--accent-soft);
  color: var(--accent);
  border: 1px solid var(--accent-border);
}
.turn-model {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-primary);
}
.turn-ch {
  font-size: 12px;
  color: var(--text-secondary);
}
.turn-meta {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  font-size: 12px;
  color: var(--text-secondary);
}
.offset {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  color: var(--text-tertiary);
}
.turn-sub {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.token-mini {
  font-size: 11px;
  color: var(--text-tertiary);
}
.turn-tags {
  display: inline-flex;
  gap: 5px;
  flex-wrap: wrap;
}
.turn-tag {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: var(--r-xs);
  background: var(--surface-card);
  border: 1px solid var(--border-subtle);
  color: var(--text-secondary);
}
.io-box {
  display: flex;
  align-items: baseline;
  gap: 8px;
  padding: 7px 10px;
  border-radius: var(--r-sm);
  background: var(--surface-card);
  border: 1px solid var(--border-subtle);
  font-size: 12px;
}
.io-role {
  flex-shrink: 0;
  font-weight: 600;
  font-size: 11px;
  padding: 1px 6px;
  border-radius: var(--r-xs);
  background: var(--surface-recessed);
  color: var(--text-secondary);
}
.io-text {
  color: var(--text-secondary);
  line-height: 1.45;
  word-break: break-word;
}
.turn-error {
  padding: 8px 10px;
  border-radius: var(--r-sm);
  background: var(--err-bg);
  border: 1px solid var(--err-border);
  color: var(--err-text);
  font-size: 12px;
  white-space: pre-wrap;
  word-break: break-word;
}
.resp-box {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px 12px;
  border-radius: var(--r-sm);
  background: var(--surface-card);
  border: 1px solid var(--border-subtle);
}
.turn-collapse-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  width: auto;
  height: auto;
  border: none;
  background: transparent;
  padding: 2px 0;
  font-size: 12px;
  color: var(--text-secondary);
  white-space: nowrap;
  cursor: pointer;
}
.turn-collapse-btn:hover {
  color: var(--text-primary);
}
.rotated {
  transform: rotate(90deg);
}
.reasoning-pre {
  margin: 6px 0 0;
  padding: 8px 10px;
  border-radius: var(--r-xs);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
  font-size: 12px;
  line-height: 1.5;
  color: var(--text-secondary);
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 240px;
  overflow-y: auto;
}
.tools-wrap {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.tool-pill {
  padding: 7px 10px;
  border-radius: var(--r-xs);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
}
.tool-head {
  display: flex;
  align-items: center;
  gap: 6px;
}
.tool-icon {
  color: var(--accent);
}
.tool-name {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-primary);
}
.tool-id {
  font-size: 11px;
  color: var(--text-tertiary);
}
.tool-args {
  margin: 5px 0 0;
  font-size: 11px;
  line-height: 1.45;
  color: var(--text-secondary);
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 160px;
  overflow-y: auto;
}
.assistant-text {
  font-size: 13px;
  line-height: 1.55;
  color: var(--text-primary);
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 280px;
  overflow-y: auto;
}
.req-code {
  margin-top: 6px;
}
</style>
