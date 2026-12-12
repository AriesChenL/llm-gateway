<script setup lang="ts">
import { type Component } from 'vue'
import { PhSkipForward } from '@phosphor-icons/vue'

/**
 * 柔色圆点状态胶囊：默认展示 6×6 实心语义圆点 + 文字；
 * 调用方显式传入 :icon 时展示轻量 12px 图标；skip（熔断跳过）保留虚线描边。
 */
export type BadgeKind = 'ok' | 'warn' | 'err' | 'neutral' | 'skip' | 'info'

defineProps<{ kind: BadgeKind; label: string | number; icon?: Component; size?: 'sm' | 'md' }>()
</script>

<template>
  <span class="badge" :class="[kind, size ?? 'sm']">
    <component v-if="icon" :is="icon" :size="12" weight="bold" aria-hidden="true" />
    <PhSkipForward v-else-if="kind === 'skip'" :size="12" weight="bold" aria-hidden="true" />
    <i v-else class="dot" aria-hidden="true" />
    <span>{{ label }}</span>
  </span>
</template>

<style scoped>
.badge {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  white-space: nowrap;
  border-radius: var(--r-sm);
  border: 1px solid transparent;
  font-size: 12px;
  font-weight: 500;
  line-height: 16px;
}

.badge.sm {
  padding: 4px 10px;
}

.badge.md {
  padding: 5px 10px;
}

.dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  flex: none;
}

.ok {
  color: var(--ok-text);
  background: var(--ok-bg);
}
.ok .dot {
  background: var(--ok-dot);
}

.warn {
  color: var(--warn-text);
  background: var(--warn-bg);
}
.warn .dot {
  background: var(--warn-dot);
}

.err {
  color: var(--err-text);
  background: var(--err-bg);
}
.err .dot {
  background: var(--err-dot);
}

.neutral {
  color: var(--neutral-text);
  background: var(--neutral-bg);
}
.neutral .dot {
  background: var(--neutral-dot);
}

.skip {
  color: var(--neutral-text);
  background: transparent;
  border-color: var(--border-strong);
  border-style: dashed;
}

.info {
  color: var(--accent);
  background: var(--accent-soft);
}
.info .dot {
  background: var(--accent);
}
</style>
