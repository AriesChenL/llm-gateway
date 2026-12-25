<script setup lang="ts">
import { computed } from 'vue'

/** 美元金额：固定 6 位小数，前 3 位小数正常显示、后 3 位尾数调淡，量级一眼可读又不丢精度。 */
const props = defineProps<{ value: number | string | null | undefined; strong?: boolean; /** 上游没返回用量，按内容长度估算 */ estimated?: boolean }>()

const parts = computed(() => {
  const n = Number(props.value ?? 0)
  const fixed = Math.abs(n).toFixed(6)
  const [int, dec] = fixed.split('.')
  return { sign: n < 0 ? '-' : '', head: `${int}.${dec.slice(0, 3)}`, tail: dec.slice(3) }
})
</script>

<template>
  <span class="money num" :class="{ strong }" :title="estimated ? '上游没返回完整用量，按内容长度估算' : undefined"><template v-if="estimated">≈ </template>{{ parts.sign }}${{ parts.head }}<span class="tail">{{ parts.tail }}</span></span>
</template>

<style scoped>
.money { white-space: nowrap; font-weight: 500; }
.money.strong { font-weight: 600; }
.tail { color: var(--text-tertiary); font-weight: 400; }
</style>
