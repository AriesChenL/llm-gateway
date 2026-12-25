<script setup lang="ts">
import { PhArrowClockwise, PhWarningCircle } from '@phosphor-icons/vue'
import EmptyState from './EmptyState.vue'

/** 加载失败：说明原因并给出重试，避免被当成「没有数据」。 */
defineProps<{ what: string; message: string; loading?: boolean }>()
defineEmits<{ retry: [] }>()
</script>

<template>
  <EmptyState :title="`${what}加载失败`" :description="message" :icon="PhWarningCircle" role="alert">
    <el-button :loading="loading" @click="$emit('retry')"><PhArrowClockwise v-if="!loading" :size="14" />重新加载</el-button>
  </EmptyState>
</template>
