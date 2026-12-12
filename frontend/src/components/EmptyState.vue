<script setup lang="ts">
import { type Component } from 'vue'
import { PhTray } from '@phosphor-icons/vue'

/** 空状态：虚线凹槽 + 图标 + 标题 + 说明当前条件 + 恢复操作。 */
defineProps<{ title: string; description?: string; icon?: Component }>()
</script>

<template>
  <div class="empty">
    <span class="icon"><component :is="icon ?? PhTray" :size="20" /></span>
    <p class="title">{{ title }}</p>
    <p v-if="description" class="desc">{{ description }}</p>
    <div v-if="$slots.default" class="actions"><slot /></div>
  </div>
</template>

<style scoped>
.empty {
  margin: 20px;
  padding: 40px 20px;
  border: 1px dashed var(--border-strong);
  border-radius: var(--r-lg);
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
  background: var(--surface-card-nested);
}
.icon {
  width: 44px;
  height: 44px;
  border-radius: var(--r-lg);
  display: grid;
  place-items: center;
  color: var(--text-secondary);
  background: var(--surface-card);
  border: 1px solid var(--border-default);
  box-shadow: var(--shadow-control);
}
.title {
  margin: 14px 0 4px;
  font-size: 14px;
  font-weight: 600;
  color: var(--text-primary);
}
.desc {
  margin: 0;
  font-size: 13px;
  font-weight: 400;
  color: var(--text-tertiary);
  max-width: 460px;
  line-height: 1.55;
}
.actions {
  margin-top: 16px;
  display: flex;
  gap: 8px;
}
</style>
