<script setup lang="ts">
import { computed } from 'vue'
import { PhCopy, PhLink, PhFunnel, PhCaretUp, PhCaretDown, PhX, PhLightning, PhArrowsLeftRight } from '@phosphor-icons/vue'
import { copyText, fmtInt, fmtTime } from '../api'
import { useLookups } from '../lookups'
import StatusBadge, { type BadgeKind } from './StatusBadge.vue'
import Money from './Money.vue'
import { statusKind } from './status'

export interface Attempt { channelId: number; status: number; error: string | null; ms: number }
export interface Log {
  traceId: string; createdAt: string; userId: number; apiKeyId: number; model: string; requestedModel: string | null
  upstreamModel: string | null; stream: boolean; channelId: number | null; statusCode: number | null; error: string | null
  attempts: Attempt[]; ttftMs: number | null; durationMs: number
  inputTokens: number; outputTokens: number; cacheReadTokens: number; cacheWriteTokens: number; cost: number
}

/** 「加为筛选」能用的字段，和 Trace 页的筛选条件一一对应。 */
export type FilterField = 'userId' | 'apiKeyId' | 'channelId' | 'model' | 'status'

const props = defineProps<{ log: Log | null; hasPrev: boolean; hasNext: boolean }>()
const emit = defineEmits<{ close: []; prev: []; next: []; filter: [field: FilterField, value: string] }>()
const { lookups, userName, channelName, keyLabel } = useLookups()

const STATUS_TEXT: Record<number, string> = {
  200: '成功', 401: '鉴权失败', 402: '余额不足', 403: '无权限', 404: '模型不存在', 429: '限流', 502: '上游失败', 503: '不可用',
}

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

const attemptBadge = (a: Attempt): { kind: BadgeKind; label: string } =>
  a.status === -1 ? { kind: 'skip', label: '熔断跳过' }
    : a.status === 0 ? { kind: 'err', label: '连接失败' }
      : { kind: statusKind(a.status), label: `${a.status} ${STATUS_TEXT[a.status] ?? ''}`.trim() }

const isFinal = (a: Attempt) => props.log != null && a.channelId === props.log.channelId && a.status === props.log.statusCode

/** 错误内容：最后一次失败尝试的上游返回，没有时用请求本身的错误。 */
const errorSource = computed(() => {
  if (!props.log) return null
  const failed = [...timeline.value].reverse().find((a) => a.error && a.status !== -1 && !(a.status >= 200 && a.status < 300))
  if (failed) return { title: `#${failed.index} ${channelName(failed.channelId)} 上游返回`, text: failed.error! }
  return props.log.error ? { title: '请求中断', text: props.log.error } : null
})

const keyPrefix = computed(() => lookups.keys.find((k) => k.id === props.log?.apiKeyId)?.keyPrefix)
const link = computed(() => (props.log ? `${location.origin}/logs?traceId=${props.log.traceId}` : ''))
const failover = computed(() => (props.log?.attempts.length ?? 0) > 1)
</script>

<template>
  <el-drawer append-to-body :model-value="log != null" size="620px" :with-header="false" @close="emit('close')">
    <div v-if="log" class="trace">
      <header class="top">
        <StatusBadge :kind="log.statusCode == null ? 'err' : statusKind(log.statusCode)" size="md"
          :label="log.statusCode ?? (log.error ? '中断' : '-')" />
        <div class="title">
          <div class="title-line">
            <h2 class="mono">{{ log.model }}</h2>
            <StatusBadge v-if="log.stream" kind="info" :icon="PhLightning" label="流式" />
            <StatusBadge v-if="failover" kind="warn" :icon="PhArrowsLeftRight" label="换渠道" />
          </div>
          <p class="num">{{ fmtTime(log.createdAt) }} · 共 {{ log.attempts.length }} 次路由记录</p>
        </div>
        <div class="pager">
          <el-tooltip content="上一条（↑ 或 k）"><el-button circle size="small" :disabled="!hasPrev" @click="emit('prev')"><PhCaretUp :size="14" /></el-button></el-tooltip>
          <el-tooltip content="下一条（↓ 或 j）"><el-button circle size="small" :disabled="!hasNext" @click="emit('next')"><PhCaretDown :size="14" /></el-button></el-tooltip>
          <el-button circle size="small" text aria-label="关闭" @click="emit('close')"><PhX :size="15" /></el-button>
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
            <button class="pin" @click="emit('filter', 'userId', String(log.userId))"><PhFunnel :size="11" />加为筛选</button>
          </div>
          <div>
            <dt>API Key</dt>
            <dd>{{ keyLabel(log.apiKeyId) }}<span v-if="keyPrefix" class="sub mono">{{ keyPrefix }}…</span></dd>
            <button class="pin" @click="emit('filter', 'apiKeyId', String(log.apiKeyId))"><PhFunnel :size="11" />加为筛选</button>
          </div>
          <div>
            <dt>最终渠道</dt>
            <dd>{{ log.channelId == null ? '未发往上游' : channelName(log.channelId) }}</dd>
            <button v-if="log.channelId != null" class="pin" @click="emit('filter', 'channelId', String(log.channelId))"><PhFunnel :size="11" />加为筛选</button>
          </div>
          <div>
            <dt>模型 · 上游名</dt>
            <dd class="mono">{{ log.model }}<span v-if="log.upstreamModel && log.upstreamModel !== log.model" class="sub"> → {{ log.upstreamModel }}</span></dd>
            <p v-if="log.requestedModel" class="note">请求名 <span class="mono">{{ log.requestedModel }}</span>（别名）</p>
            <button class="pin" @click="emit('filter', 'model', log.model)"><PhFunnel :size="11" />加为筛选</button>
          </div>
          <div>
            <dt>首字 / 总耗时</dt>
            <dd class="num">{{ log.ttftMs == null ? '-' : fmtInt(log.ttftMs) + ' ms' }} / {{ fmtInt(log.durationMs) }} ms</dd>
          </div>
          <div>
            <dt>最终状态</dt>
            <dd class="num">{{ log.statusCode == null ? '-' : 'HTTP ' + log.statusCode }}
              <span v-if="failover && log.statusCode === 200" class="sub">已自动容灾</span></dd>
            <button v-if="log.statusCode != null" class="pin" @click="emit('filter', 'status', String(log.statusCode))"><PhFunnel :size="11" />加为筛选</button>
          </div>
        </dl>

        <div class="usage">
          <div><span>输入</span><b class="num">{{ fmtInt(log.inputTokens) }}</b></div>
          <div><span>缓存读</span><b class="num">{{ fmtInt(log.cacheReadTokens) }}</b></div>
          <div><span>缓存写</span><b class="num">{{ fmtInt(log.cacheWriteTokens) }}</b></div>
          <div><span>输出</span><b class="num">{{ fmtInt(log.outputTokens) }}</b></div>
          <div class="cost"><span>费用</span><b><Money :value="log.cost" /></b></div>
        </div>

        <section>
          <div class="section-head">
            <h3 class="section-title">渠道尝试时间轴</h3>
            <span class="hint num">总跨度 {{ fmtInt(log.durationMs) }} ms · 按顺序执行</span>
          </div>
          <p v-if="!timeline.length" class="none">这个请求没有发往任何上游（鉴权、限流、余额或没有可用渠道时会这样）</p>
          <div v-for="a in timeline" :key="a.index" class="attempt" :class="{ skipped: a.status === -1 }">
            <div class="attempt-head">
              <span class="idx num">#{{ a.index }}</span>
              <span class="name">{{ channelName(a.channelId) }}</span>
              <StatusBadge :kind="attemptBadge(a).kind" :label="attemptBadge(a).label" />
              <span class="ms num" :class="{ ok: a.status >= 200 && a.status < 300 }">
                <template v-if="a.status === -1">0 ms · 未发起连接</template>
                <template v-else-if="isFinal(a) && log.ttftMs != null">首字 {{ fmtInt(log.ttftMs) }} ms · 耗时 {{ fmtInt(a.ms) }} ms</template>
                <template v-else>{{ fmtInt(a.ms) }} ms</template>
              </span>
            </div>
            <div v-if="a.status !== -1" class="track">
              <i :class="attemptBadge(a).kind" :style="{ left: a.left + '%', width: `max(${a.width}%, 3px)` }" />
            </div>
            <p v-if="a.error" class="attempt-error mono" :class="{ muted: a.status === -1 }">{{ a.error }}</p>
          </div>
        </section>

        <section v-if="errorSource">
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
.trace { display: flex; flex-direction: column; height: 100%; }
.top { display: flex; align-items: flex-start; gap: 12px; padding: 16px 18px 14px; border-bottom: 1px solid var(--border-subtle); }
.title { flex: 1; min-width: 0; }
.title-line { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.title h2 { margin: 0; font-size: 15.5px; font-weight: 600; }
.title p { margin: 4px 0 0; color: var(--text-tertiary); font-size: 11.5px; }
.pager { display: flex; gap: 6px; }
.pager .el-button + .el-button { margin-left: 0; }

.body { flex: 1; overflow: auto; padding: 14px 18px 22px; }

.id-box { display: flex; align-items: center; gap: 8px; padding: 10px 12px; border-radius: var(--r-lg); background: var(--surface-recessed); border: 1px solid var(--border-subtle); }
.id-box code { flex: 1; font-size: 12px; color: var(--text-secondary); overflow: hidden; text-overflow: ellipsis; }
.id-box .el-button + .el-button { margin-left: 0; }

.summary { display: grid; grid-template-columns: 1fr 1fr; margin: 12px 0; border-radius: var(--r-lg); overflow: hidden; border: 1px solid var(--border-subtle); }
.summary > div { position: relative; padding: 10px 12px; background: var(--surface-recessed); }
.summary > div:nth-child(odd) { border-right: 1px solid var(--border-subtle); }
.summary > div:nth-child(n + 3) { border-top: 1px solid var(--border-subtle); }
.summary > div:hover { background: var(--surface-row-selected); }
.summary dt { font-size: 11.5px; color: var(--text-tertiary); margin-bottom: 4px; }
.summary dd { margin: 0; font-size: 13px; font-weight: 600; }
.summary .sub { margin-left: 6px; color: var(--text-tertiary); font-weight: 400; font-size: 12px; }
.summary .note { margin: 3px 0 0; font-size: 11.5px; color: var(--text-tertiary); }
.pin {
  position: absolute; top: 8px; right: 8px; display: inline-flex; align-items: center; gap: 3px;
  padding: 2px 6px; border-radius: var(--r-sm); font: inherit; font-size: 11px; font-weight: 500; cursor: pointer;
  color: var(--accent); background: var(--accent-soft); border: 1px solid var(--accent-border);
  opacity: 0; transition: opacity 120ms var(--ease-quick);
}
.summary > div:hover .pin, .pin:focus-visible { opacity: 1; }

.usage { display: grid; grid-template-columns: repeat(5, 1fr); gap: 8px; margin-bottom: 18px; }
.usage > div { padding: 9px 11px; border-radius: var(--r-lg); background: var(--surface-recessed); border: 1px solid var(--border-subtle); }
.usage span { display: block; font-size: 11.5px; color: var(--text-tertiary); margin-bottom: 3px; }
.usage b { font-size: 14px; font-weight: 650; }
.usage .cost { background: var(--accent-soft); border-color: var(--accent-border); }
.usage .cost span { color: var(--accent); }
.usage .cost :deep(.money) { color: var(--accent); }

.section-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin: 0 0 10px; }
.hint { font-size: 11.5px; color: var(--text-tertiary); }
.none { color: var(--text-tertiary); font-size: 12.5px; margin: 0 0 16px; }

.attempt { margin-bottom: 10px; padding: 10px 12px; border-radius: var(--r-lg); border: 1px solid var(--border-subtle); background: var(--surface-recessed); }
.attempt.skipped { border: 1px dashed var(--border-strong); background: transparent; }
.attempt-head { display: flex; align-items: center; gap: 8px; font-size: 13px; }
.attempt-head .idx { color: var(--text-tertiary); font-size: 11.5px; }
.attempt-head .name { font-weight: 600; }
.attempt-head .ms { margin-left: auto; color: var(--text-tertiary); font-size: 11.5px; }
.attempt-head .ms.ok { color: var(--ok-text); }
.track { position: relative; height: 5px; margin-top: 9px; border-radius: 9999px; background: var(--surface-recessed-strong); }
.track i { position: absolute; top: 0; bottom: 0; border-radius: 9999px; }
.track i.ok { background: var(--ok-solid); }
.track i.warn { background: var(--warn-solid); }
.track i.err { background: var(--err-solid); }
.attempt.skipped .attempt-error { border-top: 1px dashed var(--border-strong); padding-top: 8px; }
.attempt-error { margin: 8px 0 0; font-size: 11.5px; color: var(--err-text); white-space: pre-wrap; word-break: break-all; max-height: 72px; overflow: auto; }
.attempt-error.muted { color: var(--text-tertiary); }

pre.error {
  margin: 0; padding: 12px; border-radius: var(--r-lg); font-size: 12px; white-space: pre-wrap; word-break: break-all;
  color: var(--err-text); background: var(--err-bg); border: 1px solid var(--err-border);
}
</style>
