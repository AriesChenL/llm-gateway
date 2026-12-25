<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import { PhArrowLeft, PhArrowSquareOut, PhBrain, PhCopy, PhLink, PhFunnel, PhCaretUp, PhCaretDown, PhX, PhLightning, PhArrowsLeftRight, PhCode, PhWrench } from '@phosphor-icons/vue'
import { copyText, fmtInt, fmtMs, fmtTime } from '../api'
import { useLookups } from '../lookups'
import { fallbackReasonLabel } from '../utils/fallback'
import { finishNotice, parseResponsePreview } from '../utils/session'
import StatusBadge from './StatusBadge.vue'
import Money from './Money.vue'
import CodeBlock from './CodeBlock.vue'
import SmoothCollapse from './SmoothCollapse.vue'
import { attemptStatusBadge, statusKind } from './status'

export interface Attempt { channelId: number; status: number; error: string | null; ms: number; model?: string | null }
export interface Log {
  traceId: string; createdAt: string; userId: number; apiKeyId: number; model: string; requestedModel: string | null
  upstreamModel: string | null; stream: boolean; channelId: number | null; statusCode: number | null; error: string | null
  attempts: Attempt[]; ttftMs: number | null; durationMs: number
  inputTokens: number; outputTokens: number; cacheReadTokens: number; cacheWriteTokens: number; cost: number; usageEstimated?: boolean
  systemHash?: string | null; prefixHash?: string | null; messageCount?: number | null; requestPreview?: string | null
  responsePreview?: string | null; sessionId?: string | null; customHeaders?: Record<string, string> | null
  fallbackFromModel?: string | null; fallbackReason?: string | null; clientApp?: string | null
}

/** 「加为筛选」能用的字段，和 Trace 页的筛选条件一一对应。 */
export type FilterField = 'userId' | 'apiKeyId' | 'channelId' | 'model' | 'status' | 'prefixHash' | 'clientApp' | 'sessionId'

/** back：从会话回溯里打开时，左上角显示「返回会话」 */
const props = defineProps<{ log: Log | null; hasPrev: boolean; hasNext: boolean; back?: boolean }>()
const emit = defineEmits<{ close: []; prev: []; next: []; filter: [field: FilterField, value: string] }>()
const router = useRouter()
const { lookups, userName, channelName, keyLabel } = useLookups()
const previewOpen = ref(false)
const responseOpen = ref(true)

/** 渠道尝试按顺序发生，用累计耗时排成时间轴；被熔断跳过的尝试没有耗时。 */
const timeline = computed(() => {
  if (!props.log) return []
  const total = Math.max(props.log.attempts.reduce((s, a) => s + Math.max(a.ms, 0), 0), props.log.durationMs, 1)
  let offset = 0
  return props.log.attempts.map((a, i) => {
    const row = { ...a, index: i + 1, left: (offset / total) * 100, width: (Math.max(a.ms, 0) / total) * 100 }
    offset += Math.max(a.ms, 0)
    return row
  })
})

const attemptBadge = (a: Attempt) => attemptStatusBadge(a.status, true)

const isFinal = (a: Attempt) => props.log != null && a.channelId === props.log.channelId && a.status === props.log.statusCode

const errorSource = computed(() => {
  if (!props.log) return null
  const failed = [...timeline.value].reverse().find((a) => a.error && a.status !== -1 && !(a.status >= 200 && a.status < 300))
  if (failed) return { title: `#${failed.index} ${channelName(failed.channelId)} 上游返回`, text: failed.error! }
  return props.log.error ? { title: '请求中断', text: props.log.error } : null
})

const keyPrefix = computed(() => lookups.keys.find((k) => k.id === props.log?.apiKeyId)?.keyPrefix)
const link = computed(() => (props.log ? `${location.origin}/logs?traceId=${props.log.traceId}` : ''))
const failover = computed(() => (props.log?.attempts.length ?? 0) > 1)
const fallbackLabel = computed(() => {
  if (!props.log?.fallbackFromModel) return null
  return fallbackReasonLabel(props.log.fallbackReason)
})

const hasPrefixDiagnostics = computed(() => {
  const l = props.log
  return l != null && (Boolean(l.prefixHash) || Boolean(l.systemHash) || l.messageCount != null || Boolean(l.requestPreview))
})

const cacheHitSummary = computed(() => {
  const l = props.log
  if (!l) return null
  const totalIn = l.inputTokens + l.cacheReadTokens + l.cacheWriteTokens
  if (totalIn <= 0) return null
  if (l.cacheReadTokens <= 0) return { hit: false, label: '未命中缓存' }
  const pct = (l.cacheReadTokens / totalIn) * 100
  return { hit: true, label: `缓存命中 ${pct >= 10 ? pct.toFixed(1) : pct.toFixed(2)}%` }
})

const formattedPreview = computed(() => {
  const raw = props.log?.requestPreview
  if (!raw) return null
  try {
    return { text: JSON.stringify(JSON.parse(raw), null, 2), truncated: false, chars: raw.length }
  } catch {
    return { text: raw, truncated: raw.includes('... [truncated,'), chars: raw.length }
  }
})

const parsedResponse = computed(() => parseResponsePreview(props.log?.responsePreview))
const customHeaderEntries = computed(() => Object.entries(props.log?.customHeaders ?? {}))

function openSessionReplay() {
  const sid = props.log?.sessionId
  if (!sid) return
  emit('close')
  void router.push({ path: '/sessions', query: { sessionId: sid } })
}
</script>

<template>
  <el-drawer append-to-body :model-value="log != null" :size="back ? 'min(880px, 95vw)' : '640px'" title="Trace 详情" :with-header="false" @close="emit('close')">
    <div v-if="log" class="trace">
      <header class="top">
        <el-button v-if="back" size="small" @click="emit('close')"><PhArrowLeft :size="14" />返回会话</el-button>
        <StatusBadge :kind="log.statusCode == null ? 'err' : statusKind(log.statusCode)" size="md"
          :label="log.statusCode ?? (log.error ? '中断' : '-')" />
        <div class="title">
          <div class="title-line">
            <h2 class="mono">{{ log.model }}</h2>
            <StatusBadge v-if="log.stream" kind="info" :icon="PhLightning" label="流式" />
            <StatusBadge v-if="fallbackLabel" kind="warn" :icon="PhArrowsLeftRight" :label="fallbackLabel" />
            <StatusBadge v-else-if="failover" kind="warn" :icon="PhArrowsLeftRight" label="换渠道" />
          </div>
          <p class="num">{{ fmtTime(log.createdAt) }} · 共 {{ log.attempts.length }} 次路由记录</p>
        </div>
        <div class="pager">
          <el-tooltip content="上一条（↑ 或 k）"><el-button circle size="small" :disabled="!hasPrev" aria-label="上一条" @click="emit('prev')"><PhCaretUp :size="14" /></el-button></el-tooltip>
          <el-tooltip content="下一条（↓ 或 j）"><el-button circle size="small" :disabled="!hasNext" aria-label="下一条" @click="emit('next')"><PhCaretDown :size="14" /></el-button></el-tooltip>
          <el-button v-if="!back" circle size="small" text aria-label="关闭" @click="emit('close')"><PhX :size="16" /></el-button>
        </div>
      </header>

      <div class="body">
        <div class="id-box">
          <code class="mono">{{ log.traceId }}</code>
          <el-button size="small" @click="copyText(log.traceId, '已复制 Trace ID')"><PhCopy :size="13" />复制 ID</el-button>
          <el-button size="small" @click="copyText(link, '已复制链接')"><PhLink :size="13" />复制链接</el-button>
        </div>

        <dl class="summary">
          <div>
            <dt>用户</dt>
            <dd>{{ userName(log.userId) }}</dd>
            <button type="button" class="pin" @click="emit('filter', 'userId', String(log.userId))"><PhFunnel :size="12" />加为筛选</button>
          </div>
          <div>
            <dt>API Key</dt>
            <dd>{{ keyLabel(log.apiKeyId) }}<span v-if="keyPrefix" class="sub mono">{{ keyPrefix }}…</span></dd>
            <button type="button" class="pin" @click="emit('filter', 'apiKeyId', String(log.apiKeyId))"><PhFunnel :size="12" />加为筛选</button>
          </div>
          <div>
            <dt>最终渠道</dt>
            <dd>{{ log.channelId == null ? '未发往上游' : channelName(log.channelId) }}</dd>
            <button v-if="log.channelId != null" type="button" class="pin" @click="emit('filter', 'channelId', String(log.channelId))"><PhFunnel :size="12" />加为筛选</button>
          </div>
          <div>
            <dt>模型 · 上游名</dt>
            <dd class="mono">{{ log.model }}<span v-if="log.upstreamModel && log.upstreamModel !== log.model" class="sub"> → {{ log.upstreamModel }}</span></dd>
            <p v-if="log.fallbackFromModel" class="note fallback-note">
              由 <span class="mono">{{ log.fallbackFromModel }}</span> {{ fallbackLabel }}（按实际模型计费）
            </p>
            <p v-if="log.requestedModel" class="note">请求名 <span class="mono">{{ log.requestedModel }}</span>（别名）</p>
            <button type="button" class="pin" @click="emit('filter', 'model', log.model)"><PhFunnel :size="12" />加为筛选</button>
          </div>
          <div v-if="log.clientApp">
            <dt>客户端 / 工具</dt>
            <dd>{{ log.clientApp }}</dd>
            <button type="button" class="pin" @click="emit('filter', 'clientApp', log.clientApp)"><PhFunnel :size="12" />加为筛选</button>
          </div>
          <div v-if="log.sessionId">
            <dt>Session ID</dt>
            <dd class="mono session-val">{{ log.sessionId }}</dd>
            <div class="pin-row">
              <button v-if="!back" type="button" class="pin" @click="openSessionReplay"><PhArrowSquareOut :size="12" />查看完整会话</button>
              <button type="button" class="pin" @click="emit('filter', 'sessionId', log.sessionId)"><PhFunnel :size="12" />加为筛选</button>
            </div>
          </div>
          <div v-if="customHeaderEntries.length">
            <dt>自定义标签</dt>
            <dd class="header-tags">
              <span v-for="[k, v] in customHeaderEntries" :key="k" class="header-tag mono">{{ k }}={{ v }}</span>
            </dd>
          </div>
          <div>
            <dt>首字 / 总耗时</dt>
            <dd class="num">{{ fmtMs(log.ttftMs) }} / {{ fmtMs(log.durationMs) }}</dd>
          </div>
          <div>
            <dt>最终状态</dt>
            <dd class="num">{{ log.statusCode == null ? '-' : 'HTTP ' + log.statusCode }}
              <span v-if="failover && log.statusCode === 200" class="sub">已自动切换渠道</span></dd>
            <button v-if="log.statusCode != null" type="button" class="pin" @click="emit('filter', 'status', String(log.statusCode))"><PhFunnel :size="12" />加为筛选</button>
          </div>
        </dl>

        <div class="usage">
          <div><span>输入</span><b class="num">{{ fmtInt(log.inputTokens) }}</b></div>
          <div><span>缓存读</span><b class="num">{{ fmtInt(log.cacheReadTokens) }}</b></div>
          <div><span>缓存写</span><b class="num">{{ fmtInt(log.cacheWriteTokens) }}</b></div>
          <div><span>输出</span><b class="num">{{ fmtInt(log.outputTokens) }}</b></div>
          <div class="cost"><span :title="log.usageEstimated ? '上游未返回完整用量，按内容长度估算' : undefined">费用<template v-if="log.usageEstimated">（估算）</template></span><b><Money :value="log.cost" /></b></div>
        </div>

        <section v-if="hasPrefixDiagnostics" class="drawer-sec">
          <div class="section-head">
            <h3 class="section-title">缓存诊断</h3>
            <span v-if="cacheHitSummary" class="cache-pill num" :class="{ hit: cacheHitSummary.hit }">
              {{ cacheHitSummary.label }}
            </span>
          </div>
          <dl class="prefix-grid">
            <div class="prefix-cell">
              <dt>
                <el-tooltip content="同一会话的指纹应保持不变，变了就用不上缓存">
                  <span>前缀指纹</span>
                </el-tooltip>
              </dt>
              <dd>
                <code class="mono">{{ log.prefixHash ?? '–' }}</code>
                <button v-if="log.prefixHash" type="button" class="icon-copy" title="复制前缀指纹"
                  @click="copyText(log.prefixHash, '已复制前缀指纹')">
                  <PhCopy :size="12" />
                </button>
              </dd>
              <button v-if="log.prefixHash" type="button" class="pin"
                @click="emit('filter', 'prefixHash', log.prefixHash)">
                <PhFunnel :size="12" />按前缀筛选
              </button>
            </div>
            <div class="prefix-cell">
              <dt>
                <el-tooltip content="每轮都变，说明 System 里有时间等动态内容，用不上缓存">
                  <span>System 指纹</span>
                </el-tooltip>
              </dt>
              <dd>
                <code class="mono">{{ log.systemHash ?? '无 System' }}</code>
                <button v-if="log.systemHash" type="button" class="icon-copy" title="复制 System 指纹"
                  @click="copyText(log.systemHash, '已复制 System 指纹')">
                  <PhCopy :size="12" />
                </button>
              </dd>
            </div>
            <div class="prefix-cell">
              <dt>消息条数</dt>
              <dd class="num">{{ log.messageCount == null ? '–' : `${fmtInt(log.messageCount)} 条` }}
                <span v-if="log.messageCount != null" class="sub">含 system</span>
              </dd>
            </div>
          </dl>

          <div v-if="formattedPreview" class="preview-box">
            <button type="button" class="preview-toggle" :aria-expanded="previewOpen" @click="previewOpen = !previewOpen">
              <PhCode :size="14" />
              <span class="preview-label">发给上游的请求</span>
              <span class="preview-meta num">{{ fmtInt(formattedPreview.chars) }} 字符</span>
              <span v-if="formattedPreview.truncated" class="trunc-tag">已截断</span>
              <span class="preview-arrow">
                <PhCaretUp v-if="previewOpen" :size="13" />
                <PhCaretDown v-else :size="13" />
              </span>
            </button>
            <SmoothCollapse :open="previewOpen">
              <div class="preview-body">
                <CodeBlock
                  :code="formattedPreview.text"
                  lang="json"
                  compact
                  filename="upstream-request.json"
                  copy-label="复制快照"
                  copied-toast="已复制上游请求快照"
                />
              </div>
            </SmoothCollapse>
          </div>
        </section>

        <section v-if="parsedResponse" class="drawer-sec">
          <div class="preview-box">
            <button type="button" class="preview-toggle" :aria-expanded="responseOpen" @click="responseOpen = !responseOpen">
              <PhCode :size="14" />
              <span class="preview-label">模型回复</span>
              <span v-if="parsedResponse.toolCalls.length" class="trunc-tag">{{ parsedResponse.toolCalls.length }} 个工具调用</span>
              <span class="preview-arrow">
                <PhCaretUp v-if="responseOpen" :size="13" />
                <PhCaretDown v-else :size="13" />
              </span>
            </button>
            <SmoothCollapse :open="responseOpen">
              <div class="resp-preview-body">
                <StatusBadge v-if="finishNotice(parsedResponse.stopReason)" kind="warn" :label="finishNotice(parsedResponse.stopReason)!.text" />
                <div v-if="parsedResponse.reasoning" class="resp-block">
                  <div class="resp-block-lbl"><PhBrain :size="12" />思考过程</div>
                  <pre class="resp-pre">{{ parsedResponse.reasoning }}</pre>
                </div>
                <div v-if="parsedResponse.toolCalls.length" class="resp-block">
                  <div class="resp-block-lbl"><PhWrench :size="12" />工具调用</div>
                  <div v-for="(tc, idx) in parsedResponse.toolCalls" :key="tc.id || idx" class="resp-tool">
                    <span class="mono resp-tool-name">{{ tc.name }}</span>
                    <pre v-if="tc.arguments" class="resp-pre mono">{{ tc.arguments }}</pre>
                  </div>
                </div>
                <div v-if="parsedResponse.text" class="resp-block">
                  <div class="resp-block-lbl">助手输出</div>
                  <pre class="resp-pre">{{ parsedResponse.text }}</pre>
                </div>
              </div>
            </SmoothCollapse>
          </div>
        </section>

        <section class="drawer-sec">
          <div class="section-head">
            <h3 class="section-title">渠道尝试记录</h3>
            <span class="hint num">总跨度 {{ fmtMs(log.durationMs) }} · 按顺序执行</span>
          </div>
          <p v-if="!timeline.length" class="none">这个请求没有发往任何上游（鉴权、限流、余额或没有可用渠道时会这样）</p>
          <div v-for="a in timeline" :key="a.index" class="attempt" :class="{ skipped: a.status === -1 }">
            <div class="attempt-head">
              <span class="idx num">#{{ a.index }}</span>
              <span class="name">{{ channelName(a.channelId) }}</span>
              <span v-if="a.model" class="attempt-model mono">{{ a.model }}</span>
              <StatusBadge :kind="attemptBadge(a).kind" :label="attemptBadge(a).label" />
              <span class="ms num" :class="{ ok: a.status >= 200 && a.status < 300 }">
                <template v-if="a.status === -1">0 ms · 未发起连接</template>
                <template v-else-if="isFinal(a) && log.ttftMs != null">首字 {{ fmtMs(log.ttftMs) }} · 耗时 {{ fmtMs(a.ms) }}</template>
                <template v-else>{{ fmtMs(a.ms) }}</template>
              </span>
            </div>
            <div v-if="a.status !== -1" class="track">
              <i :class="attemptBadge(a).kind" :style="{ left: a.left + '%', width: `max(${a.width}%, 3px)` }" />
            </div>
            <p v-if="a.error" class="attempt-error mono" :class="{ muted: a.status === -1 }">{{ a.error }}</p>
          </div>
        </section>

        <section v-if="errorSource" class="drawer-sec">
          <div class="section-head">
            <h3 class="section-title">错误内容（{{ errorSource.title }}）</h3>
            <el-button size="small" @click="copyText(errorSource!.text, '已复制错误内容')"><PhCopy :size="13" />复制错误</el-button>
          </div>
          <pre class="mono error">{{ errorSource.text }}</pre>
        </section>
      </div>
    </div>
  </el-drawer>
</template>

<style scoped>
.trace {
  display: flex;
  flex-direction: column;
  height: 100%;
  background: var(--surface-overlay);
}

.top {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 18px 20px 16px;
  border-bottom: 1px solid var(--border-subtle);
}

.title {
  flex: 1;
  min-width: 0;
}

.title-line {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.title h2 {
  margin: 0;
  font-size: 18px;
  font-weight: 600;
  line-height: 24px;
  letter-spacing: -0.01em;
  color: var(--text-primary);
}

.title p {
  margin: 4px 0 0;
  color: var(--text-tertiary);
  font-size: 12px;
  font-weight: 400;
}

.pager {
  display: flex;
  gap: 6px;
}

.pager .el-button + .el-button {
  margin-left: 0;
}

.body {
  flex: 1;
  overflow: auto;
  padding: 18px 20px 24px;
}

.id-box {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 12px;
  border-radius: var(--r-lg);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
}

.id-box code {
  flex: 1;
  font-size: 13px;
  color: var(--text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
}

.id-box .el-button + .el-button {
  margin-left: 0;
}

.summary {
  display: grid;
  grid-template-columns: 1fr 1fr;
  margin: 14px 0;
  border-radius: var(--r-lg);
  overflow: hidden;
  border: 1px solid var(--border-subtle);
}

.summary > div {
  position: relative;
  padding: 12px 14px;
  background: var(--surface-card-nested);
  transition: background-color 120ms var(--ease-quick);
}

.summary > div:nth-child(odd) {
  border-right: 1px solid var(--border-subtle);
}

.summary > div:nth-child(n + 3) {
  border-top: 1px solid var(--border-subtle);
}

.summary > div:last-child:nth-child(odd) {
  grid-column: 1 / -1;
  border-right: 0;
}

.summary > div:hover {
  background: var(--surface-recessed);
}

.summary dt {
  font-size: 12px;
  font-weight: 400;
  color: var(--text-tertiary);
  margin-bottom: 4px;
}

.summary dd {
  margin: 0;
  font-size: 14px;
  font-weight: 500;
  color: var(--text-primary);
}

.summary .sub {
  margin-left: 6px;
  color: var(--text-tertiary);
  font-weight: 400;
  font-size: 12px;
}

.summary .note {
  margin: 4px 0 0;
  font-size: 12px;
  color: var(--text-tertiary);
}
.summary .fallback-note {
  color: var(--warn-text);
}
.attempt-model {
  font-size: 12px;
  padding: 1px 6px;
  border-radius: var(--r-xs);
  color: var(--text-secondary);
  background: var(--surface-card);
  border: 1px solid var(--border-subtle);
}

.pin {
  position: absolute;
  top: 10px;
  right: 10px;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 8px;
  border-radius: var(--r-sm);
  font-family: inherit;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  color: var(--accent);
  background: var(--accent-soft);
  border: 1px solid var(--accent-border);
  opacity: 0;
  transition: opacity 120ms var(--ease-quick);
}

.summary > div:hover .pin,
.pin:focus-visible {
  opacity: 1;
}
/* 触屏没有悬停，直接显示 */
@media (hover: none) {
  .pin { opacity: 1; }
}

.usage {
  display: grid;
  grid-template-columns: repeat(5, 1fr);
  gap: 8px;
  margin-bottom: 20px;
}

@media (max-width: 560px) {
  .summary {
    grid-template-columns: 1fr;
  }
  .summary > div:nth-child(odd) {
    border-right: 0;
  }
  .summary > div + div {
    border-top: 1px solid var(--border-subtle);
  }
  .usage {
    grid-template-columns: repeat(2, 1fr);
  }
}

.usage > div {
  padding: 10px 12px;
  border-radius: var(--r-lg);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
}

.usage > div > span {
  display: block;
  font-size: 12px;
  color: var(--text-tertiary);
  margin-bottom: 4px;
}

.usage b {
  font-size: 14px;
  font-weight: 600;
  color: var(--text-primary);
}

.usage .cost {
  background: var(--surface-recessed);
  border-color: var(--border-default);
}

.cache-pill {
  font-size: 12px;
  font-weight: 500;
  padding: 2px 8px;
  border-radius: 9999px;
  color: var(--text-tertiary);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
}

.cache-pill.hit {
  color: var(--ok-text);
  background: var(--ok-bg);
  border-color: var(--ok-border);
}

.prefix-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  margin: 0;
  border-radius: var(--r-lg);
  overflow: hidden;
  border: 1px solid var(--border-subtle);
}

.prefix-cell {
  position: relative;
  padding: 10px 12px;
  background: var(--surface-card-nested);
  transition: background-color 120ms var(--ease-quick);
}

.prefix-cell + .prefix-cell {
  border-left: 1px solid var(--border-subtle);
}

.prefix-cell:hover {
  background: var(--surface-recessed);
}

.prefix-cell:hover .pin {
  opacity: 1;
}

.prefix-cell dt {
  font-size: 12px;
  color: var(--text-tertiary);
  margin-bottom: 4px;
}

.prefix-cell dd {
  margin: 0;
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  font-weight: 500;
  color: var(--text-primary);
  min-width: 0;
}

.prefix-cell dd code {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.prefix-cell .sub {
  color: var(--text-tertiary);
  font-weight: 400;
  font-size: 12px;
}

.icon-copy {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 22px;
  height: 22px;
  padding: 0;
  border: 1px solid transparent;
  border-radius: var(--r-sm);
  background: transparent;
  color: var(--text-tertiary);
  cursor: pointer;
  flex: none;
  transition: background-color 120ms var(--ease-quick), color 120ms var(--ease-quick);
}

.icon-copy:hover {
  background: var(--surface-card);
  border-color: var(--border-subtle);
  color: var(--text-primary);
}

.preview-box {
  margin-top: 10px;
}

.preview-toggle {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 9px 12px;
  border-radius: var(--r-lg);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  color: var(--text-secondary);
  font-family: inherit;
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
  transition: background-color 120ms var(--ease-quick), border-color 120ms var(--ease-quick), color 120ms var(--ease-quick);
}

.preview-toggle:hover {
  background: var(--surface-recessed);
  border-color: var(--border-default);
  color: var(--text-primary);
}

.preview-label {
  color: var(--text-primary);
}

.preview-meta {
  font-size: 12px;
  font-weight: 400;
  color: var(--text-tertiary);
}

.trunc-tag {
  font-size: 12px;
  padding: 1px 6px;
  border-radius: var(--r-xs);
  color: var(--warn-text);
  background: var(--warn-bg);
  border: 1px solid var(--warn-border);
}

.preview-arrow {
  margin-left: auto;
  display: inline-flex;
  color: var(--text-tertiary);
}

.preview-body {
  padding-top: 8px;
}

.drawer-sec + .drawer-sec {
  margin-top: 20px;
}

.section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin: 0 0 10px;
}

.hint {
  font-size: 12px;
  color: var(--text-tertiary);
}

.none {
  color: var(--text-tertiary);
  font-size: 13px;
  margin: 0 0 16px;
}

.attempt {
  margin-bottom: 10px;
  padding: 12px 14px;
  border-radius: var(--r-lg);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
}

.attempt.skipped {
  border: 1px dashed var(--border-strong);
  background: transparent;
}

.attempt-head {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 14px;
}

.attempt-head .idx {
  color: var(--text-tertiary);
  font-size: 12px;
}

.attempt-head .name {
  font-weight: 500;
  color: var(--text-primary);
}

.attempt-head .ms {
  margin-left: auto;
  color: var(--text-tertiary);
  font-size: 12px;
}

.attempt-head .ms.ok {
  color: var(--ok-text);
}

.track {
  position: relative;
  height: 5px;
  margin-top: 10px;
  border-radius: 9999px;
  background: var(--surface-recessed-strong);
}

.track i {
  position: absolute;
  top: 0;
  bottom: 0;
  border-radius: 9999px;
}

.track i.ok { background: var(--ok-dot); }
.track i.warn { background: var(--warn-dot); }
.track i.err { background: var(--err-dot); }

.attempt.skipped .attempt-error {
  border-top: 1px dashed var(--border-strong);
  padding-top: 8px;
}

.attempt-error {
  margin: 8px 0 0;
  font-size: 12px;
  color: var(--err-text);
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 80px;
  overflow: auto;
}

.attempt-error.muted {
  color: var(--text-tertiary);
}

pre.error {
  margin: 0;
  padding: 12px 14px;
  border-radius: var(--r-lg);
  font-size: 13px;
  line-height: 1.54;
  white-space: pre-wrap;
  word-break: break-all;
  color: var(--err-text);
  background: var(--err-bg);
  border: 1px solid var(--err-border);
}

.session-val {
  word-break: break-all;
}
.pin-row {
  position: absolute;
  top: 10px;
  right: 10px;
  display: flex;
  gap: 6px;
}
.pin-row .pin {
  position: static;
}
.header-tags {
  display: flex;
  gap: 5px;
  flex-wrap: wrap;
}
.header-tag {
  font-size: 12px;
  padding: 1px 6px;
  border-radius: var(--r-xs);
  border: 1px solid var(--accent-border);
  background: var(--accent-soft);
  color: var(--accent);
}
.resp-preview-body {
  margin-top: 8px;
  padding: 12px 14px;
  display: flex;
  flex-direction: column;
  gap: 10px;
  border: 1px solid var(--border-subtle);
  border-radius: var(--r-md);
}
.resp-block {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.resp-block-lbl {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 12px;
  font-weight: 600;
  color: var(--text-tertiary);
}
.resp-tool {
  padding: 6px 8px;
  border-radius: var(--r-xs);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
}
.resp-tool-name {
  font-size: 12px;
  font-weight: 600;
  color: var(--accent);
}
.resp-pre {
  margin: 4px 0 0;
  font-size: 12px;
  line-height: 1.5;
  color: var(--text-primary);
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 220px;
  overflow-y: auto;
}
</style>
