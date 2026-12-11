<script setup lang="ts">
import { type Component } from 'vue'
import { PhTray } from '@phosphor-icons/vue'

/** 空状态：虚线凹槽 + 图标 + 标题 + 说明当前条件 + 恢复操作。 */
defineProps<{ title: string; description?: string; icon?: Component }>()
</script>

<template>
  <div class="empty">
    <span class="icon glass-l2"><component :is="icon ?? PhTray" :size="20" /></span>
    <p class="title">{{ title }}</p>
    <p v-if="description" class="desc">{{ description }}</p>
    <div v-if="$slots.default" class="actions"><slot /></div>
  </div>
</template>

<style scoped>
.empty {
  margin: 16px; padding: 36px 16px; border: 1px dashed var(--border-strong); border-radius: var(--r-lg);
  display: flex; flex-direction: column; align-items: center; text-align: center; background: var(--surface-recessed);
}
.icon { width: 44px; height: 44px; border-radius: 12px; display: grid; place-items: center; color: var(--text-secondary); }
.title { margin: 14px 0 4px; font-size: 14px; font-weight: 600; color: var(--text-primary); }
.desc { margin: 0; font-size: 12px; color: var(--text-secondary); max-width: 460px; line-height: 1.6; }
.actions { margin-top: 14px; display: flex; gap: 8px; }
</style>
