<script setup lang="ts">
import { computed } from 'vue'
import {
  PhArrowClockwise,
  PhArrowSquareOut,
  PhArrowsLeftRight,
  PhBrain,
  PhCaretRight,
  PhCopy,
  PhPencilSimple,
  PhWarning,
} from '@phosphor-icons/vue'
import { copyText, fmtInt, fmtMs, fmtShortTime } from '../api'
import { calcCacheHitRate, fmtPercent } from '../utils/format'
import { finishNotice } from '../utils/session'
import { renderMarkdown } from '../utils/markdown'
import type { PlaygroundTurn } from '../utils/playgroundSse'
import Money from './Money.vue'
import SmoothCollapse from './SmoothCollapse.vue'
import StatusBadge, { type BadgeKind } from './StatusBadge.vue'
import { statusKind } from './status'

const props = defineProps<{
  turn: PlaygroundTurn
  idx: number
  focused: boolean
  streaming: boolean
}>()

const emit = defineEmits<{
  focus: [openInspector: boolean]
  edit: []
  regenerate: []
  toggleReasoning: []
  goTrace: [traceId: string]
  goChannels: []
}>()

/** 独立组件内缓存 Markdown HTML：流式输出第 N 轮时，已完成的历史轮次 0 次重算、0 次 DOM 重建。 */
const renderedMarkdown = computed(() => renderMarkdown(props.turn.assistantContent))
const createdTimeText = computed(() => fmtShortTime(props.turn.createdAt))
const reasoningLenText = computed(() => fmtInt(props.turn.reasoningContent.length))

/** 回复没有正常结束或内容为空时的说明 */
const notice = computed(() => {
  const t = props.turn
  if (t.status !== 'done') return null
  const known = finishNotice(t.finishReason)
  if (known) return known
  return t.assistantContent || t.reasoningContent || t.finishReason?.includes('tool') ? null : { label: '空回复', text: '模型返回了空内容' }
})

const statusBadge = computed<{ kind: BadgeKind; label: string }>(() => {
  const t = props.turn
  if (t.status === 'streaming') return { kind: 'info', label: '生成中' }
  if (t.status === 'aborted') return { kind: 'warn', label: '已停止' }
  const code = t.response?.status ?? t.error?.status ?? null
  if (!code) return { kind: 'err', label: t.error?.errorType === 'network_error' ? '未连上' : '错误' }
  if (notice.value) return { kind: 'warn', label: `${code} · ${notice.value.label}` }
  return { kind: statusKind(code), label: String(code) }
})

const cacheStatusBadge = computed<{ kind: BadgeKind; label: string }>(() => {
  const t = props.turn
  const u = t.usage
  if (!u) return { kind: 'neutral', label: t.status === 'streaming' ? '统计中' : '暂无用量' }
  if (u.cacheReadTokens > 0) {
    const rate = u.cacheHitRate ?? calcCacheHitRate(u.cacheReadTokens, u.totalInputTokens) ?? 0
    return { kind: 'ok', label: `缓存命中 ${fmtPercent(rate, 0, '0%')}` }
  }
  if (u.cacheCreationTokens > 0) {
    return { kind: 'info', label: `缓存写入 +${fmtInt(u.cacheCreationTokens)}` }
  }
  return { kind: 'neutral', label: '无缓存' }
})
</script>

<template>
  <article class="turn-group" :class="{ 'is-streaming': turn.status === 'streaming' }">
    <!-- User 消息块（v-memo 隔离，流式期间零重渲染） -->
    <div v-memo="[turn.userContent, turn.index, streaming]" class="user-block">
      <div class="msg-meta">
        <span class="role-tag user">USER</span>
        <span class="turn-idx num">#{{ turn.index }}</span>
        <span class="msg-time num">{{ createdTimeText }}</span>
        <div class="hover-actions">
          <button type="button" class="mini-act" @click="copyText(turn.userContent, '已复制用户消息')">
            <PhCopy :size="12" />复制
          </button>
          <button type="button" class="mini-act" :disabled="streaming" @click="emit('edit')">
            <PhPencilSimple :size="12" />编辑重发
          </button>
        </div>
      </div>
      <div class="user-text">{{ turn.userContent }}</div>
    </div>

    <!-- Assistant 轮次卡片 -->
    <div
      class="assistant-card"
      :class="{ focused, failed: turn.status === 'error' }"
      @click="emit('focus', false)"
    >
      <div class="msg-meta">
        <span class="role-tag assistant">ASSISTANT</span>
        <span class="model-tag mono">{{ turn.model }}</span>
        <span v-if="turn.status === 'streaming'" class="stream-pulse" title="正在流式接收">
          <i />流式生成中
        </span>
        <div class="hover-actions always-subtle" @click.stop>
          <button
            v-if="turn.assistantContent"
            type="button"
            class="mini-act"
            @click="copyText(turn.assistantContent, '已复制回复正文')"
          >
            <PhCopy :size="12" />复制正文
          </button>
          <button
            type="button"
            class="mini-act"
            :disabled="streaming"
            @click="emit('regenerate')"
          >
            <PhArrowClockwise :size="12" />重新生成
          </button>
        </div>
      </div>

      <!-- 可折叠思考过程卡片（默认折叠，手动点击通过 SmoothCollapse 平滑展开，不影响流式性能） -->
      <div v-if="turn.reasoningContent" class="reasoning-box" @click.stop>
        <button
          type="button"
          class="reasoning-toggle"
          :aria-expanded="turn.reasoningExpanded"
          @click="emit('toggleReasoning')"
        >
          <PhBrain :size="14" class="brain-ico" />
          <span>思考过程</span>
          <span v-if="turn.status === 'streaming' && !turn.assistantContent" class="thinking-badge">思考中…</span>
          <span class="muted num">{{ reasoningLenText }} 字符</span>
          <PhCaretRight :size="12" class="caret collapse-caret" :class="{ 'is-open': turn.reasoningExpanded }" />
        </button>
        <SmoothCollapse :open="turn.reasoningExpanded">
          <div class="reasoning-body">
            {{ turn.reasoningContent }}
          </div>
        </SmoothCollapse>
      </div>

      <!-- 正文区（安全轻量化 Markdown 渲染 + 流式尾光标） -->
      <div
        v-if="turn.assistantContent || turn.status === 'streaming'"
        class="assistant-body"
        :class="{ streaming: turn.status === 'streaming' }"
      >
        <div
          v-if="turn.assistantContent"
          v-memo="[renderedMarkdown]"
          class="markdown"
          v-html="renderedMarkdown"
        />
        <span v-if="turn.status === 'streaming' && !turn.assistantContent && !turn.reasoningContent" class="waiting-hint">
          正在等待上游首字响应…
        </span>
        <span v-if="turn.status === 'streaming'" class="stream-cursor" aria-hidden="true" />
      </div>

      <p v-if="notice" class="finish-notice"><PhWarning :size="14" />{{ notice.text }}</p>

      <!-- 内联错误面板 -->
      <div v-if="turn.status === 'error' && turn.error" class="error-panel" @click.stop>
        <div class="err-head">
          <PhWarning :size="16" weight="fill" class="err-ico" />
          <StatusBadge :kind="statusKind(turn.error.status || 502)" :label="turn.error.status ? `HTTP ${turn.error.status}` : '请求失败'" />
          <strong class="err-title">{{ turn.error.message }}</strong>
        </div>
        <pre v-if="turn.error.rawError && turn.error.rawError !== turn.error.message" class="err-raw mono">{{ turn.error.rawError }}</pre>
        <div class="err-actions">
          <el-button size="small" type="primary" :disabled="streaming" @click="emit('regenerate')">
            <PhArrowClockwise :size="13" />重试本轮
          </el-button>
          <el-button v-if="turn.error.errorType !== 'network_error'" size="small" @click="emit('goChannels')">前往渠道检查配置</el-button>
          <el-button v-if="turn.traceStored && turn.traceId" size="small" @click="emit('goTrace', turn.traceId)">
            <PhArrowSquareOut :size="13" />查看 Trace
          </el-button>
        </div>
      </div>

      <!-- 底部单轮观测摘要条（点击聚焦检查器；窄屏弹出抽屉） -->
      <div class="turn-footer" @click.stop="emit('focus', true)">
        <div class="footer-metrics">
          <StatusBadge :kind="statusBadge.kind" :label="statusBadge.label" />

          <span v-if="turn.routing?.channelName" class="f-item channel-name">
            {{ turn.routing.channelName }}
            <StatusBadge
              v-if="turn.routing.failoverCount > 0"
              kind="warn"
              :icon="PhArrowsLeftRight"
              label="换渠道"
            />
          </span>

          <span v-if="turn.timing" class="f-item num">
            {{ fmtMs(turn.timing.ttftMs, '-', true) }}
            <span class="muted">/</span>
            {{ fmtMs(turn.timing.totalMs, '-', true) }}
          </span>

          <span v-if="turn.usage" class="f-item num">
            入 {{ fmtInt(turn.usage.totalInputTokens) }}
            <span class="muted">/</span>
            出 {{ fmtInt(turn.usage.outputTokens) }}
          </span>

          <StatusBadge :kind="cacheStatusBadge.kind" :label="cacheStatusBadge.label" />

          <Money v-if="turn.usage" :value="turn.usage.costUsd" />
        </div>

        <div class="footer-actions" @click.stop>
          <button type="button" class="foot-link" :disabled="streaming" @click="emit('regenerate')">
            重新生成
          </button>
          <button v-if="turn.traceStored && turn.traceId" type="button" class="foot-link" @click="emit('goTrace', turn.traceId)">
            查 Trace
          </button>
          <button type="button" class="foot-link accent" @click="emit('focus', true)">
            查看明细
          </button>
        </div>
      </div>
    </div>
  </article>
</template>

<style scoped>
.finish-notice {
  display: flex;
  align-items: center;
  gap: 6px;
  margin: 0 0 12px;
  font-size: 13px;
  color: var(--warn-text);
}
/* 轮次消息组：独立布局/样式隔离；仅首次挂载做 140ms 纯 opacity 淡入（零布局/高度动画） */
.turn-group {
  display: flex;
  flex-direction: column;
  gap: 10px;
  contain: layout style;
  animation: turn-mount-in 140ms var(--ease-enter);
}
@keyframes turn-mount-in {
  from { opacity: 0; }
  to { opacity: 1; }
}

.msg-meta {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.role-tag {
  font-family: var(--font-mono);
  font-size: 11px;
  font-weight: 500;
  letter-spacing: 0.02em;
  padding: 2px 6px;
  border-radius: var(--r-xs);
}
.role-tag.user {
  color: var(--text-secondary);
  background: var(--surface-recessed);
}
.role-tag.assistant {
  color: var(--primary-ink);
  background: var(--primary-bg);
}

.turn-idx,
.msg-time {
  font-size: 12px;
  color: var(--text-tertiary);
}
.model-tag {
  font-size: 12px;
  color: var(--text-secondary);
}

.stream-pulse {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  font-weight: 500;
  color: var(--ok-text);
}
.stream-pulse i {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--ok-dot);
  box-shadow: 0 0 0 3px var(--ok-bg);
  animation: pulse-dot 1.2s ease-in-out infinite;
}

@keyframes pulse-dot {
  0%, 100% { opacity: 1; transform: scale(1); }
  50% { opacity: 0.45; transform: scale(0.85); }
}

.hover-actions {
  margin-left: auto;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  opacity: 0;
  transition: opacity 120ms var(--ease-quick);
}
.user-block:hover .hover-actions,
.assistant-card:hover .hover-actions,
.assistant-card.focused .hover-actions,
.hover-actions:focus-within {
  opacity: 1;
}

.mini-act {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 3px 8px;
  border-radius: var(--r-sm);
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-secondary);
  font-family: inherit;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
}
.mini-act:hover:not(:disabled) {
  background: var(--surface-recessed);
  color: var(--text-primary);
}
.mini-act:disabled {
  opacity: 0.4;
  cursor: not-allowed;
}

/* User 消息块 */
.user-block {
  padding: 12px 16px;
  border-radius: var(--r-lg);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
}
.user-text {
  margin-top: 8px;
  font-size: 14px;
  line-height: 1.65;
  color: var(--text-primary);
  white-space: pre-wrap;
  word-break: break-word;
}

/* Assistant 轮次卡片 */
.assistant-card {
  position: relative;
  border-radius: var(--r-lg);
  border: 1px solid var(--border-default);
  background: var(--surface-card);
  box-shadow: var(--shadow-card);
  padding: 14px 16px 0;
  overflow: hidden;
  transition: border-color 140ms var(--ease-quick), background-color 140ms var(--ease-quick);
}
.assistant-card::before {
  content: '';
  position: absolute;
  left: 0;
  top: 0;
  bottom: 0;
  width: 2.5px;
  background: transparent;
  transition: background-color 140ms var(--ease-quick);
}
.assistant-card.focused {
  border-color: var(--border-strong);
}
.assistant-card.focused::before {
  background: var(--primary-bg);
}
.assistant-card.failed::before {
  background: var(--err-dot);
}

/* 可折叠思考过程卡片 */
.reasoning-box {
  margin-top: 10px;
  border-radius: var(--r-md);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  overflow: hidden;
}
.reasoning-toggle {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px 12px;
  border: 0;
  background: transparent;
  color: var(--text-secondary);
  font-family: inherit;
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
}
.reasoning-toggle:hover {
  background: var(--surface-recessed);
  color: var(--text-primary);
}
.brain-ico { color: var(--text-secondary); }
.thinking-badge {
  font-size: 11px;
  font-weight: 500;
  padding: 2px 6px;
  border-radius: 9999px;
  color: var(--accent);
  background: var(--accent-soft);
}
.reasoning-toggle .caret { margin-left: auto; }
.reasoning-body {
  padding: 10px 12px;
  border-top: 1px solid var(--border-subtle);
  font-size: 13px;
  line-height: 1.65;
  color: var(--text-secondary);
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 260px;
  overflow-y: auto;
}

/* Assistant Markdown 正文区 */
.assistant-body {
  margin-top: 12px;
  padding-bottom: 14px;
  font-size: 14px;
  line-height: 1.7;
  color: var(--text-primary);
  word-break: break-word;
}
.waiting-hint {
  font-size: 13px;
  color: var(--text-tertiary);
}
.stream-cursor {
  display: inline-block;
  width: 7px;
  height: 16px;
  margin-left: 3px;
  vertical-align: text-bottom;
  border-radius: 2px;
  background: var(--primary-bg);
  animation: blink-cursor 0.9s steps(2, start) infinite;
}
@keyframes blink-cursor {
  0%, 49% { opacity: 1; }
  50%, 100% { opacity: 0; }
}

.markdown :deep(.md-p) { margin: 0 0 10px; }
.markdown :deep(.md-p:last-child) { margin-bottom: 0; }
.markdown :deep(.md-h) { margin: 14px 0 6px; font-weight: 600; letter-spacing: -0.01em; line-height: 1.4; }
.markdown :deep(.md-h1) { font-size: 16px; }
.markdown :deep(.md-h2) { font-size: 16px; }
.markdown :deep(.md-h3) { font-size: 14px; }
.markdown :deep(.md-h4) { font-size: 14px; }
.markdown :deep(.md-list) { margin: 6px 0 10px; padding-left: 20px; }
.markdown :deep(.md-list li) { margin: 4px 0; }
.markdown :deep(.md-quote) {
  margin: 8px 0;
  padding: 8px 12px;
  border-left: 2px solid var(--border-strong);
  background: var(--surface-card-nested);
  border-radius: 0 var(--r-sm) var(--r-sm) 0;
  color: var(--text-secondary);
}
.markdown :deep(.md-hr) {
  border: 0;
  border-top: 1px solid var(--border-subtle);
  margin: 12px 0;
}
.markdown :deep(.md-inline-code) {
  font-size: 13px;
  padding: 1px 6px;
  border-radius: var(--r-xs);
  background: var(--surface-recessed);
  border: 1px solid var(--border-subtle);
  color: var(--text-primary);
}
.markdown :deep(.md-link) {
  color: var(--accent);
  text-decoration: none;
}
.markdown :deep(.md-link:hover) { text-decoration: underline; }
.markdown :deep(.md-code-wrap) {
  margin: 10px 0;
  border-radius: var(--r-md);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  overflow: hidden;
}
.markdown :deep(.md-code-head) {
  padding: 5px 12px;
  font-size: 11px;
  font-weight: 500;
  letter-spacing: 0.02em;
  color: var(--text-tertiary);
  border-bottom: 1px solid var(--border-subtle);
  background: var(--surface-recessed);
}
.markdown :deep(.md-pre) {
  margin: 0;
  padding: 12px 14px;
  overflow-x: auto;
  font-size: 13px;
  line-height: 1.54;
}
.markdown :deep(.md-pre code) {
  white-space: pre;
}

/* 内联错误面板 */
.error-panel {
  margin: 10px 0 14px;
  padding: 12px 14px;
  border-radius: var(--r-md);
  background: var(--err-bg);
  border: 1px solid var(--err-border);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.err-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.err-ico { color: var(--err-dot); flex: none; }
.err-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--err-text);
  word-break: break-word;
}
.err-raw {
  margin: 0;
  padding: 10px 12px;
  border-radius: var(--r-sm);
  background: var(--surface-input);
  border: 1px solid var(--err-border);
  font-size: 12px;
  color: var(--err-text);
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 120px;
  overflow-y: auto;
}
.err-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.err-actions .el-button + .el-button { margin-left: 0; }

/* 底部单轮观测摘要条 */
.turn-footer {
  margin: 0 -16px;
  padding: 10px 16px;
  border-top: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  cursor: pointer;
  transition: background-color 120ms var(--ease-quick);
}
.turn-footer:hover {
  background: var(--surface-recessed);
}

.footer-metrics {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 12px;
  color: var(--text-secondary);
}
.f-item {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}
.channel-name {
  font-weight: 500;
  color: var(--text-primary);
}

.footer-actions {
  display: inline-flex;
  align-items: center;
  gap: 12px;
  margin-left: auto;
}
.foot-link {
  border: 0;
  padding: 0;
  background: transparent;
  color: var(--text-secondary);
  font-family: inherit;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
}
.foot-link:hover:not(:disabled) { color: var(--text-primary); }
.foot-link.accent { color: var(--accent); }
.foot-link.accent:hover { text-decoration: underline; }
.foot-link:disabled { opacity: 0.4; cursor: not-allowed; }

@media (prefers-reduced-motion: reduce) {
  .stream-pulse i,
  .stream-cursor {
    animation: none;
  }
}
</style>
