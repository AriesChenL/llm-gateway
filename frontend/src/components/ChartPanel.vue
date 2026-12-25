<script setup lang="ts">
import { computed } from 'vue'
import { use } from 'echarts/core'
import { CanvasRenderer } from 'echarts/renderers'
import { BarChart, LineChart } from 'echarts/charts'
import { GridComponent, LegendComponent, MarkLineComponent, TooltipComponent } from 'echarts/components'
import VChart from 'vue-echarts'
import { isDark } from '../theme'
import { escapeHtml } from '../utils/markdown'

use([CanvasRenderer, BarChart, LineChart, GridComponent, LegendComponent, MarkLineComponent, TooltipComponent])

/**
 * 看板图表外壳：纯白/深墨扁平卡片、柔彩现代色板、圆角胶囊柱与极浅水平网格线。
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

// 柔和现代色板：翡翠绿、柔靛蓝、暖琥珀、天青、柔粉、青碧
const LIGHT = ['#22C55E', '#6366F1', '#F59E0B', '#0EA5E9', '#EC4899', '#14B8A6']
const DARK = ['#34D399', '#818CF8', '#FBBF24', '#38BDF8', '#F472B6', '#2DD4BF']

const palette = computed(() => (isDark.value ? DARK : LIGHT))

const option = computed(() => {
  const dark = isDark.value
  const axis = dark ? '#8B95A5' : '#667085'
  const grid = dark ? 'rgba(255,255,255,0.06)' : '#F0F2F5'
  const ink = dark ? '#F3F4F6' : '#111318'
  const ink3 = dark ? '#8B95A5' : '#667085'
  const gap = dark ? '#14171F' : '#FFFFFF'
  const fmt = props.valueFormat ?? ((v: number) => v.toLocaleString('en-US'))
  const stacked = props.series.filter((s) => s.stack)
  const topStacked = stacked[stacked.length - 1]?.name
  const hasBar = props.series.some((s) => s.type === 'bar')
  return {
    animationDuration: 240,
    animationDurationUpdate: 180,
    color: palette.value,
    textStyle: { fontFamily: '"Geist Variable", "PingFang SC", "Microsoft YaHei UI", sans-serif' },
    grid: { left: 4, right: 10, top: 14, bottom: 2, containLabel: true },
    tooltip: {
      trigger: 'axis',
      axisPointer: hasBar
        ? { type: 'shadow', shadowStyle: { color: dark ? 'rgba(255,255,255,0.03)' : 'rgba(17,19,24,0.03)' } }
        : { type: 'line', lineStyle: { color: ink3, type: [3, 3] } },
      backgroundColor: dark ? '#191D27' : '#FFFFFF',
      borderColor: dark ? 'rgba(255,255,255,0.11)' : '#E4E7EC',
      borderWidth: 1,
      borderRadius: 10,
      padding: [10, 12],
      extraCssText: dark
        ? 'box-shadow: 0 20px 48px -10px rgba(0,0,0,0.65);'
        : 'box-shadow: 0 16px 40px -8px rgba(16,24,40,0.12);',
      textStyle: { color: ink, fontSize: 12 },
      // 返回值会被 ECharts 当 HTML 插入，模型名等外部文本必须转义
      formatter: (items: { axisValue: string; marker: string; seriesName: string; value: number | null }[]) => {
        const rows = items.filter((i) => i.value != null && (!hasBar || i.value !== 0))
          .map((i) => `<div style="display:flex;gap:12px;justify-content:space-between;line-height:20px"><span>${i.marker}${escapeHtml(i.seriesName)}</span>`
            + `<span style="font-family:'Geist Mono Variable',monospace;font-weight:500">${fmt(i.value as number)}</span></div>`).join('')
        return `<div style="font-family:'Geist Mono Variable',monospace;font-size:12px;color:${ink3};margin-bottom:4px">${escapeHtml(items[0]?.axisValue ?? '')}</div>`
          + (rows || `<div style="color:${ink3}">没有数据</div>`)
          + `<div style="margin-top:6px;color:${palette.value[0]};font-size:12px;font-weight:500">点击查看 Trace →</div>`
      },
    },
    xAxis: {
      type: 'category',
      data: props.categories,
      axisLine: { show: false },
      axisTick: { show: false },
      axisLabel: { color: axis, fontSize: 12, fontFamily: 'Geist Mono Variable, monospace', hideOverlap: true },
    },
    yAxis: {
      type: 'value',
      splitLine: { lineStyle: { color: grid } },
      axisLabel: { color: axis, fontSize: 12, fontFamily: 'Geist Mono Variable, monospace', formatter: (v: number) => fmt(v) },
    },
    series: props.series.map((s, i) => {
      if (s.type === 'bar') {
        const isTop = !s.stack || s.name === topStacked
        return {
          ...s,
          barMaxWidth: 22,
          cursor: 'pointer',
          itemStyle: {
            borderColor: gap,
            borderWidth: 1.5,
            borderRadius: isTop ? [6, 6, 0, 0] : [2, 2, 2, 2],
          },
          emphasis: { focus: 'series' },
        }
      }
      const color = palette.value[i % palette.value.length]
      return {
        ...s,
        smooth: 0.2,
        cursor: 'pointer',
        showSymbol: true,
        symbol: 'circle',
        symbolSize: s.hollow ? 7 : 6,
        lineStyle: { width: 2, cap: 'round', join: 'round', color },
        itemStyle: s.hollow ? { borderWidth: 2, color: dark ? '#14171F' : '#FFFFFF', borderColor: color } : undefined,
        areaStyle: props.area ? {
          color: { type: 'linear', x: 0, y: 0, x2: 0, y2: 1, colorStops: [
            { offset: 0, color: `${color}26` }, { offset: 1, color: `${color}00` },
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
  <section class="chart-panel surface-card">
    <header>
      <h3 class="section-title">{{ title }}</h3>
      <span v-if="hint" class="hint">{{ hint }}</span>
    </header>
    <ul v-if="series.length > 1 && !empty" class="legend">
      <li v-for="(s, i) in series" :key="s.name">
        <i :class="{ hollow: s.hollow }" :style="{ '--c': palette[i % palette.length] }" />{{ s.name }}
      </li>
    </ul>
    <div v-if="empty" class="empty">这段时间没有数据</div>
    <VChart v-else class="chart" :option="option" autoresize @click="onClick" />
  </section>
</template>

<style scoped>
.chart-panel {
  display: flex;
  flex-direction: column;
  padding: 18px 20px 14px;
  min-width: 0;
}

header {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
}

.hint {
  font-size: 12px;
  font-weight: 400;
  color: var(--text-tertiary);
}

.legend {
  list-style: none;
  display: flex;
  flex-wrap: wrap;
  gap: 6px 16px;
  margin: 10px 0 0;
  padding: 0;
}

.legend li {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-family: var(--font-mono);
  font-size: 12px;
  font-weight: 400;
  color: var(--text-secondary);
}

.legend i {
  --c: var(--brand-accent);
  width: 8px;
  height: 8px;
  border-radius: 9999px;
  background: var(--c, var(--brand-accent));
}

.legend i.hollow {
  background: transparent;
  border: 2px solid var(--c, var(--brand-accent));
  width: 6px;
  height: 6px;
}

.chart {
  flex: 1 1 236px;
  min-height: 236px;
  height: 236px;
  margin-top: 8px;
}

.empty {
  height: 236px;
  display: grid;
  place-items: center;
  color: var(--text-tertiary);
  font-size: 13px;
}

@media (min-width: 1800px) {
  .chart,
  .empty {
    height: 276px;
  }
}
</style>
