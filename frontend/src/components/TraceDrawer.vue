<script setup lang="ts">
import { computed } from 'vue'
import { PhCopy, PhLink, PhFunnel, PhCaretUp, PhCaretDown } from '@phosphor-icons/vue'
import { copyText, fmtInt, fmtTime, fmtUsd } from '../api'
import { useLookups } from '../lookups'

export interface Attempt { channelId: number; status: number; error: string | null; ms: number }
export interface Log {
  traceId: string; createdAt: string; userId: number; apiKeyId: number; model: string; requestedModel: string | null
  upstreamModel: string | null
  stream: boolean; channelId: number | null; statusCode: number | null; error: string | null
  attempts: Attempt[]; ttftMs: number | null; durationMs: number
  inputTokens: number; outputTokens: number; cacheReadTokens: number; cacheWriteTokens: number; cost: number
}

/** 「加为筛选」能用的字段，和 Trace 页的筛选条件一一对应。 */
export type FilterField = 'userId' | 'apiKeyId' | 'channelId' | 'model' | 'status'

const props = defineProps<{ log: Log | null; hasPrev: boolean; hasNext: boolean }>()
const emit = defineEmits<{ close: []; prev: []; next: []; filter: [field: FilterField, value: string] }>()
const { userName, channelName, keyLabel } = useLookups()

/** 渠道尝试按顺序发生，用累计耗时排成时间轴；被熔断跳过的尝试没有耗时，画成虚线标记。 */
const timeline = computed(() => {
  if (!props.log) return []
  const total = Math.max(props.log.attempts.reduce((s, a) => s + Math.max(a.ms, 0), 0), props.log.durationMs, 1)
  let offset = 0
  return props.log.attempts.map((a) => {
    const row = { ...a, left: (offset / total) * 100, width: (Math.max(a.ms, 0) / total) * 100 }
    offset += Math.max(a.ms, 0)
    return row
  })
})

const attemptLabel = (a: Attempt) => (a.status === -1 ? '熔断跳过' : a.status === 0 ? '连接失败' : String(a.status))
const attemptKind = (a: Attempt) =>
  a.status === -1 ? 'skipped' : a.status >= 200 && a.status < 300 ? 'ok' : a.status > 0 && a.status < 500 && a.status !== 401 && a.status !== 403 && a.status !== 429 ? 'warn' : 'bad'
const statusType = (s: number | null) => (s === 200 ? 'success' : s != null && s < 500 ? 'warning' : 'danger')
const link = computed(() => props.log ? `${location.origin}/logs?traceId=${props.log.traceId}` : '')
</script>

<template>
  <el-drawer append-to-body :model-value="log != null" size="620px" :with-header="false" @close="emit('close')">
    <div v-if="log" class="trace">
      <header class="top">
        <div class="title">
          <el-tag :type="statusType(log.statusCode)" size="large">{{ log.statusCode ?? (log.error ? '中断' : '-') }}</el-tag>
          <div>
            <h2>{{ log.model }}</h2>
            <p>{{ fmtTime(log.createdAt) }} · {{ log.stream ? '流式' : '非流式' }}</p>
          </div>
        </div>
        <div class="pager">
          <el-tooltip content="上一条（↑ 或 k）"><el-button circle :disabled="!hasPrev" @click="emit('prev')"><PhCaretUp :size="16" /></el-button></el-tooltip>
          <el-tooltip content="下一条（↓ 或 j）"><el-button circle :disabled="!hasNext" @click="emit('next')"><PhCaretDown :size="16" /></el-button></el-tooltip>
        </div>
      </header>

      <div class="id-row">
        <code class="mono">{{ log.traceId }}</code>
        <el-button size="small" @click="copyText(log.traceId, '已复制 Trace ID')"><PhCopy :size="14" />&nbsp;复制 ID</el-button>
        <el-button size="small" @click="copyText(link, '已复制链接')"><PhLink :size="14" />&nbsp;复制链接</el-button>
      </div>

      <dl class="summary">
        <div>
          <dt>用户</dt>
          <dd>{{ userName(log.userId) }}<button class="pin" title="加为筛选" @click="emit('filter', 'userId', String(log.userId))"><PhFunnel :size="13" /></button></dd>
        </div>
        <div>
          <dt>API Key</dt>
          <dd>{{ keyLabel(log.apiKeyId) }}<button class="pin" title="加为筛选" @click="emit('filter', 'apiKeyId', String(log.apiKeyId))"><PhFunnel :size="13" /></button></dd>
        </div>
        <div>
          <dt>渠道</dt>
          <dd>{{ log.channelId == null ? '未发往上游' : channelName(log.channelId) }}
            <button v-if="log.channelId != null" class="pin" title="加为筛选" @click="emit('filter', 'channelId', String(log.channelId))"><PhFunnel :size="13" /></button></dd>
        </div>
        <div>
          <dt>模型</dt>
          <dd>{{ log.model }}<span v-if="log.upstreamModel && log.upstreamModel !== log.model" class="sub"> → {{ log.upstreamModel }}</span>
            <span v-if="log.requestedModel" class="sub">（请求名 {{ log.requestedModel }}）</span>
            <button class="pin" title="加为筛选" @click="emit('filter', 'model', log.model)"><PhFunnel :size="13" /></button></dd>
        </div>
        <div>
          <dt>首字 / 总耗时</dt>
          <dd class="num">{{ log.ttftMs ?? '-' }} / {{ log.durationMs }} ms</dd>
        </div>
        <div>
          <dt>状态</dt>
          <dd>{{ log.statusCode ?? '-' }}
            <button v-if="log.statusCode != null" class="pin" title="加为筛选" @click="emit('filter', 'status', String(log.statusCode))"><PhFunnel :size="13" /></button></dd>
        </div>
      </dl>

      <div class="usage">
        <div><span>输入</span><b class="num">{{ fmtInt(log.inputTokens) }}</b></div>
        <div><span>缓存读</span><b class="num">{{ fmtInt(log.cacheReadTokens) }}</b></div>
        <div><span>缓存写</span><b class="num">{{ fmtInt(log.cacheWriteTokens) }}</b></div>
        <div><span>输出</span><b class="num">{{ fmtInt(log.outputTokens) }}</b></div>
        <div class="cost"><span>费用</span><b class="num">{{ fmtUsd(log.cost) }}</b></div>
      </div>

      <section>
        <h3>渠道尝试 <span class="hint">按时间顺序</span></h3>
        <p v-if="!timeline.length" class="none">这个请求没有发往任何上游（鉴权、限流、余额或没有可用渠道时会这样）</p>
        <div v-for="(a, i) in timeline" :key="i" class="attempt">
          <div class="attempt-head">
            <span class="name">{{ channelName(a.channelId) }}</span>
            <span class="status" :class="attemptKind(a)">{{ attemptLabel(a) }}</span>
            <span class="ms num">{{ a.status === -1 ? '' : a.ms + ' ms' }}</span>
          </div>
          <div class="track">
            <i v-if="a.status === -1" class="skip" :style="{ left: a.left + '%' }" />
            <i v-else :class="attemptKind(a)" :style="{ left: a.left + '%', width: `max(${a.width}%, 3px)` }" />
          </div>
          <p v-if="a.error" class="attempt-error mono">{{ a.error }}</p>
        </div>
      </section>

      <section v-if="log.error">
        <h3>错误 <el-button link size="small" @click="copyText(log.error!)"><PhCopy :size="13" />&nbsp;复制</el-button></h3>
        <pre class="mono error">{{ log.error }}</pre>
      </section>
    </div>
  </el-drawer>
</template>

<style scoped>
.trace { padding: 4px 4px 24px; }
.top { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; }
.title { display: flex; gap: 12px; align-items: center; }
.title h2 { margin: 0; font-size: 20px; font-weight: 600; letter-spacing: -0.02em; }
.title p { margin: 2px 0 0; color: var(--ink-3); font-size: 13px; }
.pager { display: flex; gap: 6px; }

.id-row { display: flex; align-items: center; gap: 8px; margin: 16px 0 18px; flex-wrap: wrap; }
.id-row code { font-size: 12.5px; color: var(--ink-2); margin-right: auto; }

.summary {
  display: grid; grid-template-columns: 1fr 1fr; gap: 1px; margin: 0 0 14px;
  border-radius: var(--radius-md); overflow: hidden; background: var(--glass-hairline);
}
.summary > div { background: var(--glass-bg-strong); padding: 10px 12px; }
.summary dt { font-size: 12px; color: var(--ink-3); margin-bottom: 3px; }
.summary dd { margin: 0; font-size: 14px; font-weight: 500; display: flex; align-items: center; gap: 4px; }
.summary .sub { color: var(--ink-3); font-weight: 400; }
.pin {
  margin-left: auto; border: 0; background: none; color: var(--ink-3); cursor: pointer; padding: 2px;
  border-radius: 6px; opacity: 0; transition: opacity 0.15s ease, background-color 0.15s ease;
}
.summary > div:hover .pin, .pin:focus-visible { opacity: 1; }
.pin:hover { background: color-mix(in srgb, var(--ink) 8%, transparent); color: var(--accent); }

.usage { display: grid; grid-template-columns: repeat(5, 1fr); gap: 8px; margin-bottom: 22px; }
.usage > div { padding: 10px 12px; border-radius: var(--radius-sm); background: color-mix(in srgb, var(--ink) 3.5%, transparent); }
.usage span { display: block; font-size: 12px; color: var(--ink-3); }
.usage b { font-size: 15px; font-weight: 600; }
.usage .cost b { color: var(--accent); }

section h3 { font-size: 14px; font-weight: 600; margin: 0 0 10px; display: flex; align-items: center; gap: 8px; }
.none { color: var(--ink-3); font-size: 13px; margin: 0 0 16px; }

.attempt { margin-bottom: 14px; }
.attempt-head { display: flex; align-items: center; gap: 8px; font-size: 13px; margin-bottom: 6px; }
.attempt-head .name { font-weight: 500; }
.attempt-head .ms { margin-left: auto; color: var(--ink-3); font-size: 12px; }
.status { font-size: 12px; padding: 1px 7px; border-radius: 6px; font-weight: 500; }
.status.ok { color: var(--el-color-success); background: color-mix(in srgb, var(--el-color-success) 12%, transparent); }
.status.warn { color: var(--el-color-warning); background: color-mix(in srgb, var(--el-color-warning) 14%, transparent); }
.status.bad { color: var(--el-color-danger); background: color-mix(in srgb, var(--el-color-danger) 12%, transparent); }
.status.skipped { color: var(--ink-3); background: color-mix(in srgb, var(--ink) 6%, transparent); }

.track { position: relative; height: 8px; border-radius: 4px; background: color-mix(in srgb, var(--ink) 5%, transparent); }
.track i { position: absolute; top: 0; bottom: 0; border-radius: 4px; }
.track i.ok { background: var(--el-color-success); }
.track i.warn { background: var(--el-color-warning); }
.track i.bad { background: var(--el-color-danger); }
.track i.skip { width: 0; border-left: 2px dashed var(--ink-3); top: -2px; bottom: -2px; border-radius: 0; }
.attempt-error {
  margin: 6px 0 0; font-size: 12px; color: var(--ink-2); white-space: pre-wrap; word-break: break-all;
  max-height: 72px; overflow: auto;
}
pre.error {
  margin: 0; padding: 12px; border-radius: var(--radius-sm); font-size: 12px; white-space: pre-wrap; word-break: break-all;
  background: color-mix(in srgb, var(--el-color-danger) 7%, transparent); color: var(--ink);
}
</style>
