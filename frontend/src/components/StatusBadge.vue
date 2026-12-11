<script setup lang="ts">
import { computed, type Component } from 'vue'
import { PhCheck, PhWarning, PhXCircle, PhProhibit, PhSkipForward, PhInfo } from '@phosphor-icons/vue'

/**
 * 状态徽章：设计规范要求状态必须「图标 + 文字」一起出现，不能只靠颜色区分。
 * skip（熔断跳过）用虚线描边，和实心的失败区分开。
 */
export type BadgeKind = 'ok' | 'warn' | 'err' | 'neutral' | 'skip' | 'info'

const props = defineProps<{ kind: BadgeKind; label: string | number; icon?: Component; size?: 'sm' | 'md' }>()

const DEFAULT_ICONS: Record<BadgeKind, Component> = {
  ok: PhCheck, warn: PhWarning, err: PhXCircle, neutral: PhProhibit, skip: PhSkipForward, info: PhInfo,
}
const icon = computed(() => props.icon ?? DEFAULT_ICONS[props.kind])
</script>

<template>
  <span class="badge" :class="[kind, size ?? 'sm']">
    <component :is="icon" :size="size === 'md' ? 13 : 11" weight="bold" aria-hidden="true" />
    <span>{{ label }}</span>
  </span>
</template>

<style scoped>
.badge {
  display: inline-flex; align-items: center; gap: 4px; white-space: nowrap;
  border-radius: var(--r-sm); border: 1px solid; font-weight: 600; line-height: 1;
}
.badge.sm { font-size: 11.5px; padding: 3px 6px; }
.badge.md { font-size: 12.5px; padding: 5px 8px; }
.ok { color: var(--ok-text); background: var(--ok-bg); border-color: var(--ok-border); }
.warn { color: var(--warn-text); background: var(--warn-bg); border-color: var(--warn-border); }
.err { color: var(--err-text); background: var(--err-bg); border-color: var(--err-border); }
.neutral { color: var(--neutral-text); background: var(--neutral-bg); border-color: var(--neutral-border); }
.skip { color: var(--neutral-text); background: transparent; border-color: var(--border-strong); border-style: dashed; }
.info { color: var(--accent); background: var(--accent-soft); border-color: var(--accent-border); }
</style>
