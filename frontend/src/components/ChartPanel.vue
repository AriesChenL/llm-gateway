<script setup lang="ts">
import { computed } from 'vue'
import { use } from 'echarts/core'
import { CanvasRenderer } from 'echarts/renderers'
import { BarChart, LineChart } from 'echarts/charts'
import { GridComponent, LegendComponent, TooltipComponent } from 'echarts/components'
import VChart from 'vue-echarts'
import { isDark } from '../theme'

use([CanvasRenderer, BarChart, LineChart, GridComponent, LegendComponent, TooltipComponent])

/**
 * 看板图表的统一外壳：标题、空状态，以及深浅两套配色和坐标轴样式。
 * 分类色取自 dataviz 参考配色（已用校验脚本验证浅色、深色前 6 个槽位），按固定顺序分配，不循环。
 */
const props = defineProps<{
  title: string
  hint?: string
  categories: string[]
  series: { name: string; type: 'bar' | 'line'; data: (number | null)[]; stack?: string }[]
  valueFormat?: (v: number) => string
  empty?: boolean
}>()

const emit = defineEmits<{ select: [seriesName: string, index: number] }>()

const LIGHT = ['#257de0', '#f47230', '#00b894', '#f2a600', '#ee7fac', '#008a17']
const DARK = ['#338ced', '#e76624', '#00a888', '#d28e05', '#e24d8b', '#0aac23']

const option = computed(() => {
  const dark = isDark.value
  const ink3 = dark ? '#6f7a8c' : '#7d8798'
  const ink = dark ? '#e9eef5' : '#0f1826'
  const hairline = dark ? 'rgba(255,255,255,0.07)' : 'rgba(15,30,60,0.07)'
  const gap = dark ? 'rgba(20,26,36,0.9)' : 'rgba(255,255,255,0.9)'
  const fmt = props.valueFormat ?? ((v: number) => v.toLocaleString('en-US'))
  return {
    color: dark ? DARK : LIGHT,
    textStyle: { fontFamily: 'Geist Variable, PingFang SC, sans-serif' },
    grid: { left: 8, right: 12, top: props.series.length > 1 ? 34 : 12, bottom: 4, containLabel: true },
    legend: props.series.length > 1
      ? { top: 0, left: 0, icon: 'roundRect', itemWidth: 10, itemHeight: 10, textStyle: { color: ink3, fontSize: 12 } }
      : undefined,
    tooltip: {
      trigger: 'axis',
      axisPointer: { type: props.series.some((s) => s.type === 'bar') ? 'shadow' : 'line' },
      backgroundColor: dark ? 'rgba(26,34,47,0.92)' : 'rgba(255,255,255,0.92)',
      borderColor: dark ? 'rgba(255,255,255,0.1)' : 'rgba(15,30,60,0.08)',
      textStyle: { color: ink, fontSize: 12 },
      valueFormatter: (v: number | null) => (v == null ? '-' : fmt(v)),
    },
    xAxis: {
      type: 'category',
      data: props.categories,
      axisLine: { lineStyle: { color: hairline } },
      axisTick: { show: false },
      axisLabel: { color: ink3, fontSize: 11, hideOverlap: true },
    },
    yAxis: {
      type: 'value',
      splitLine: { lineStyle: { color: hairline } },
      axisLabel: { color: ink3, fontSize: 11, formatter: (v: number) => fmt(v) },
    },
    series: props.series.map((s) => s.type === 'bar'
      ? { ...s, barMaxWidth: 18, itemStyle: { borderColor: gap, borderWidth: 1, borderRadius: s.stack ? 0 : [4, 4, 0, 0] },
          emphasis: { focus: 'series' } }
      : { ...s, smooth: false, showSymbol: false, symbolSize: 8, lineStyle: { width: 2 }, connectNulls: false }),
  }
})

function onClick(p: { seriesName?: string; dataIndex?: number }) {
  if (p.seriesName != null && p.dataIndex != null) emit('select', p.seriesName, p.dataIndex)
}
</script>

<template>
  <section class="chart-panel glass">
    <header>
      <h3>{{ title }}</h3>
      <span v-if="hint" class="hint">{{ hint }}</span>
    </header>
    <div v-if="empty" class="empty">这段时间没有数据</div>
    <VChart v-else class="chart" :option="option" autoresize @click="onClick" />
  </section>
</template>

<style scoped>
.chart-panel { border-radius: var(--radius-lg); padding: 14px 16px 10px; min-width: 0; }
header { display: flex; align-items: baseline; justify-content: space-between; gap: 8px; margin-bottom: 6px; }
h3 { margin: 0; font-size: 14px; font-weight: 600; letter-spacing: -0.01em; }
.chart { height: 220px; }
.empty { height: 220px; display: grid; place-items: center; color: var(--ink-3); font-size: 13px; }
</style>
