<script setup lang="ts">
import { computed } from 'vue'
import { use } from 'echarts/core'
import { CanvasRenderer } from 'echarts/renderers'
import { BarChart, LineChart } from 'echarts/charts'
import { GridComponent, LegendComponent, MarkLineComponent, TooltipComponent } from 'echarts/components'
import VChart from 'vue-echarts'
import { isDark } from '../theme'

use([CanvasRenderer, BarChart, LineChart, GridComponent, LegendComponent, MarkLineComponent, TooltipComponent])

/**
 * 看板图表外壳：标题、图例、空状态，以及按设计规范的柱/线样式。
 * 分类色按固定顺序分配：前 5 个是「画师」选的色相，第 6 个（「其他」）换成了通过校验的绿色——
 * 原稿的中性灰饱和度太低，和玫红在色弱视角下分不开（dataviz validate_palette.js 浅色、深色均已通过）。
 */
export interface Series {
  name: string
  type: 'bar' | 'line'
  data: (number | null)[]
  stack?: string
  /** 空心圆节点（p95 这类次要序列） */
  hollow?: boolean
}

const props = defineProps<{
  title: string
  hint?: string
  categories: string[]
  series: Series[]
  valueFormat?: (v: number) => string
  /** 单序列折线下方填充渐变 */
  area?: boolean
  /** 一条虚线基准线（比如缓存命中率 75%） */
  baseline?: number
  empty?: boolean
}>()

const emit = defineEmits<{ select: [seriesName: string, index: number] }>()

const LIGHT = ['#0A66FF', '#D95F02', '#0D9488', '#CA8A04', '#BE3473', '#008A17']
const DARK = ['#4D9BFF', '#E76624', '#00A888', '#D28E05', '#E86CA0', '#0AAC23']

const palette = computed(() => (isDark.value ? DARK : LIGHT))

const option = computed(() => {
  const dark = isDark.value
  const axis = dark ? '#64748B' : '#7B879B'
  const grid = dark ? 'rgba(255,255,255,0.068)' : 'rgba(15,23,42,0.065)'
  const ink = dark ? '#F1F5FA' : '#0F172A'
  const ink3 = dark ? '#64748B' : '#7B879B'
  const gap = dark ? 'rgba(17,22,31,0.95)' : 'rgba(255,255,255,0.95)'
  const fmt = props.valueFormat ?? ((v: number) => v.toLocaleString('en-US'))
  const stacked = props.series.filter((s) => s.stack)
  const topStacked = stacked[stacked.length - 1]?.name
  const hasBar = props.series.some((s) => s.type === 'bar')
  return {
    animationDuration: 240,
    animationDurationUpdate: 180,
    color: palette.value,
    textStyle: { fontFamily: 'Geist Variable, PingFang SC, sans-serif' },
    grid: { left: 4, right: 10, top: 14, bottom: 2, containLabel: true },
    tooltip: {
      trigger: 'axis',
      axisPointer: hasBar
        ? { type: 'shadow', shadowStyle: { color: dark ? 'rgba(255,255,255,0.035)' : 'rgba(15,23,42,0.03)' } }
        : { type: 'line', lineStyle: { color: ink3, type: [3, 3] } },
      backgroundColor: dark ? 'rgba(18,24,34,0.92)' : 'rgba(252,253,255,0.94)',
      borderColor: dark ? 'rgba(255,255,255,0.11)' : 'rgba(15,23,42,0.105)',
      borderRadius: 8,
      padding: [8, 10],
      extraCssText: 'backdrop-filter: blur(24px); box-shadow: 0 12px 32px -8px rgba(15,23,42,0.18);',
      textStyle: { color: ink, fontSize: 12 },
      formatter: (items: { axisValue: string; marker: string; seriesName: string; value: number | null }[]) => {
        const rows = items.filter((i) => i.value != null && (!hasBar || i.value !== 0))
          .map((i) => `<div style="display:flex;gap:10px;justify-content:space-between"><span>${i.marker}${i.seriesName}</span>`
            + `<b style="font-family:'Geist Mono Variable',monospace">${fmt(i.value as number)}</b></div>`).join('')
        return `<div style="font-family:'Geist Mono Variable',monospace;color:${ink3};margin-bottom:4px">${items[0]?.axisValue ?? ''}</div>`
          + (rows || `<div style="color:${ink3}">没有数据</div>`)
          + `<div style="margin-top:6px;color:${palette.value[0]};font-size:11.5px">点击查看 Trace →</div>`
      },
    },
    xAxis: {
      type: 'category',
      data: props.categories,
      axisLine: { show: false },
      axisTick: { show: false },
      axisLabel: { color: axis, fontSize: 10.5, fontFamily: 'Geist Mono Variable, monospace', hideOverlap: true },
    },
    yAxis: {
      type: 'value',
      splitLine: { lineStyle: { color: grid } },
      axisLabel: { color: axis, fontSize: 10.5, fontFamily: 'Geist Mono Variable, monospace', formatter: (v: number) => fmt(v) },
    },
    series: props.series.map((s, i) => {
      if (s.type === 'bar') {
        return {
          ...s, barMaxWidth: 24, cursor: 'pointer',
          itemStyle: { borderColor: gap, borderWidth: 1.5, borderRadius: !s.stack || s.name === topStacked ? [3.5, 3.5, 0, 0] : 0 },
          emphasis: { focus: 'series' },
        }
      }
      const color = palette.value[i]
      return {
        ...s, smooth: false, cursor: 'pointer',
        showSymbol: true, symbol: 'circle', symbolSize: s.hollow ? 7 : 6,
        // 空心点把 itemStyle.color 换成底色，线色要显式给，否则折线会跟着变成底色
        lineStyle: { width: 2, cap: 'round', join: 'round', color },
        itemStyle: s.hollow ? { borderWidth: 2, color: dark ? '#111827' : '#ffffff', borderColor: color } : undefined,
        areaStyle: props.area ? {
          color: { type: 'linear', x: 0, y: 0, x2: 0, y2: 1, colorStops: [
            { offset: 0, color: `${color}2e` }, { offset: 1, color: `${color}00` },
          ] },
        } : undefined,
        markLine: props.baseline != null && i === 0 ? {
          symbol: 'none', silent: true, label: { show: false },
          lineStyle: { color: ink3, type: [4, 3], width: 1 }, data: [{ yAxis: props.baseline }],
        } : undefined,
      }
    }),
  }
})

function onClick(p: { seriesName?: string; dataIndex?: number }) {
  if (p.seriesName != null && p.dataIndex != null) emit('select', p.seriesName, p.dataIndex)
}
</script>

<template>
  <section class="chart-panel glass-l1">
    <header>
      <h3 class="section-title">{{ title }}</h3>
      <span v-if="hint" class="hint">{{ hint }}</span>
    </header>
    <ul v-if="series.length > 1 && !empty" class="legend">
      <li v-for="(s, i) in series" :key="s.name">
        <i :class="{ hollow: s.hollow }" :style="{ '--c': palette[i] }" />{{ s.name }}
      </li>
    </ul>
    <div v-if="empty" class="empty">这段时间没有数据</div>
    <VChart v-else class="chart" :option="option" autoresize @click="onClick" />
  </section>
</template>

<style scoped>
.chart-panel { padding: 14px 16px 10px; min-width: 0; }
header { display: flex; align-items: baseline; justify-content: space-between; gap: 8px; }
.hint { font-size: 11.5px; color: var(--text-tertiary); }
.legend { list-style: none; display: flex; flex-wrap: wrap; gap: 4px 14px; margin: 8px 0 0; padding: 0; }
.legend li { display: inline-flex; align-items: center; gap: 6px; font-family: var(--font-mono); font-size: 11px; color: var(--text-secondary); }
.legend i { --c: var(--accent); width: 8px; height: 8px; border-radius: 2px; background: var(--c, var(--accent)); }
.legend i.hollow { background: transparent; border: 2px solid var(--c, var(--accent)); border-radius: 50%; width: 6px; height: 6px; }
.chart { height: 228px; margin-top: 4px; }
.empty { height: 228px; display: grid; place-items: center; color: var(--text-tertiary); font-size: 12.5px; }

@media (min-width: 1800px) {
  .chart, .empty { height: 268px; }
}
</style>
