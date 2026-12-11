<script setup lang="ts">
import { ref, watch } from 'vue'

/** 时长输入：数字 + 单位（秒 / 分钟 / 小时），对外始终是秒。 */
const seconds = defineModel<number>({ required: true })
defineProps<{ disabled?: boolean; ariaLabel?: string }>()

const UNITS = [
  { label: '秒', size: 1 },
  { label: '分钟', size: 60 },
  { label: '小时', size: 3600 },
]

/** 选能整除的最大单位：600 秒显示成 10 分钟。 */
const pick = (s: number) => [...UNITS].reverse().find((u) => s > 0 && s % u.size === 0) ?? UNITS[0]

const unit = ref(pick(seconds.value).size)
const amount = ref(seconds.value / unit.value)

watch(seconds, (s) => {
  if (s === amount.value * unit.value) return
  unit.value = pick(s).size
  amount.value = s / unit.value
})
watch([amount, unit], ([a, u]) => {
  if (a != null) seconds.value = Math.round(a * u)
})
</script>

<template>
  <div class="duration">
    <el-input-number v-model="amount" :min="1" :step="1" :precision="0" controls-position="right" :disabled="disabled"
      :aria-label="ariaLabel" />
    <el-select v-model="unit" :disabled="disabled" class="unit" aria-label="单位">
      <el-option v-for="u in UNITS" :key="u.size" :value="u.size" :label="u.label" />
    </el-select>
  </div>
</template>

<style scoped>
.duration { display: inline-flex; gap: 6px; }
.duration :deep(.el-input-number) { width: 104px; }
.unit { width: 84px; }
</style>
