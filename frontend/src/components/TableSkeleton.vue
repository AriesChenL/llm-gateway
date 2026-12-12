<script setup lang="ts">
/** 表格加载中的骨架：几行和列宽大致对应的微光条，不用整页转圈遮挡。 */
withDefaults(defineProps<{ rows?: number; cols?: number }>(), { rows: 5, cols: 5 })
const widths = [70, 55, 85, 40, 60, 75, 50]
</script>

<template>
  <div class="skeleton" aria-busy="true" aria-label="加载中">
    <div v-for="r in rows" :key="r" class="row">
      <span v-for="c in cols" :key="c" class="skeleton-bar" :style="{ width: widths[(r + c) % widths.length] + '%' }" />
    </div>
  </div>
</template>

<style scoped>
.skeleton { padding: 8px 20px; }
.row { display: grid; grid-template-columns: repeat(v-bind(cols), 1fr); gap: 20px; padding: 16px 0; border-bottom: 1px solid var(--border-subtle); }
.row:last-child { border-bottom: 0; }
</style>
