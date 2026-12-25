<script setup lang="ts">
import { computed, ref, useId } from 'vue'
import { use } from 'echarts/core'
import { CanvasRenderer } from 'echarts/renderers'
import { BarChart, LineChart } from 'echarts/charts'
import { GridComponent, LegendComponent, MarkLineComponent, TooltipComponent } from 'echarts/components'
import VChart from 'vue-echarts'
import { prefersReducedMotion } from '../utils/motion'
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
  loading?: boolean
}>()

/** seriesName 为空表示点的是整个时间段，而不是某一段柱子 */
const emit = defineEmits<{ select: [seriesName: string | null, index: number] }>()

const titleId = useId()
const chartRef = ref<InstanceType<typeof VChart>>()
const asTable = ref(false)
const fmtValue = (v: number | null) => (v == null ? '-' : props.valueFormat ? props.valueFormat(v) : v.toLocaleString('en-US'))

/** 给读屏软件的一句话概括 */
const description = computed(() => {
  const parts = props.series.map((s) => {
    const max = s.data.reduce<number>((m, v, i) => ((v ?? -Infinity) > (s.data[m] ?? -Infinity) ? i : m), 0)
    return `${s.name}最高 ${fmtValue(s.data[max])}，在 ${props.categories[max]}`
  })
  return `${props.title}：${parts.join('；')}`
})

// 浅色一组与白底的对比度都不低于 3:1
const LIGHT = ['#1E6EF4', '#C2710C', '#15924A', '#DB2777', '#7C5CF0', '#0D9488']
const DARK = ['#5CB8FF', '#FBBF24', '#34D399', '#F472B6', '#A78BFA', '#2DD4BF']

const palette = computed(() => (isDark.value ? DARK : LIGHT))

const option = computed(() => {
  const dark = isDark.value
  const axis = dark ? '#A0A0A8' : '#6A6A70'
  const grid = dark ? 'rgba(255,255,255,0.08)' : '#EFEFF2'
  const ink = dark ? '#F5F5F7' : '#1D1D1F'
  const ink3 = dark ? '#A0A0A8' : '#6A6A70'
  const gap = dark ? '#1F1F22' : '#FFFFFF'
  const fmt = props.valueFormat ?? ((v: number) => v.toLocaleString('en-US'))
  const stacked = props.series.filter((s) => s.stack)
  const topStacked = stacked[stacked.length - 1]?.name
  const hasBar = props.series.some((s) => s.type === 'bar')
  return {
    animation: !prefersReducedMotion(),
    animationDuration: 240,
    animationDurationUpdate: 180,
    color: palette.value,
    textStyle: { fontFamily: '-apple-system, BlinkMacSystemFont, "Geist Variable", "PingFang SC", "Microsoft YaHei UI", sans-serif' },
    grid: { left: 4, right: 10, top: 14, bottom: 2, containLabel: true },
    tooltip: {
      trigger: 'axis',
      axisPointer: hasBar
        ? { type: 'shadow', shadowStyle: { color: dark ? 'rgba(255,255,255,0.03)' : 'rgba(17,19,24,0.03)' } }
        : { type: 'line', lineStyle: { color: ink3, type: [3, 3] } },
      backgroundColor: dark ? '#2A2A2E' : '#FFFFFF',
      borderColor: dark ? 'rgba(255,255,255,0.14)' : '#DCDCE1',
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
            + `<span style="font-variant-numeric:tabular-nums;font-weight:500">${fmt(i.value as number)}</span></div>`).join('')
        return `<div style="font-variant-numeric:tabular-nums;font-size:12px;color:${ink3};margin-bottom:4px">${escapeHtml(items[0]?.axisValue ?? '')}</div>`
          + (rows || `<div style="color:${ink3}">没有数据</div>`)
          + (rows ? `<div style="margin-top:6px;color:${ink3};font-size:12px">点击查看 Trace</div>` : '')
      },
    },
    xAxis: {
      type: 'category',
      data: props.categories,
      axisLine: { show: false },
      axisTick: { show: false },
      axisLabel: { color: axis, fontSize: 12, hideOverlap: true },
    },
    yAxis: {
      type: 'value',
      splitLine: { lineStyle: { color: grid } },
      axisLabel: { color: axis, fontSize: 12, formatter: (v: number) => fmt(v) },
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
            borderWidth: 0.5,
            borderRadius: isTop ? [4, 4, 0, 0] : 0,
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
        itemStyle: s.hollow ? { borderWidth: 2, color: dark ? '#1F1F22' : '#FFFFFF', borderColor: color } : undefined,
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

const hasData = (index: number) => props.series.some((s) => s.data[index])

/** 点中某一段柱子：带上这一段的名称 */
function onSeriesClick(p: { componentSubType?: string; seriesName?: string; dataIndex?: number }) {
  if (p.componentSubType === 'bar' && p.seriesName != null && p.dataIndex != null) emit('select', p.seriesName, p.dataIndex)
}

/** 点在图上其他位置：按横坐标找到对应的时间段，不用对准线上的小圆点 */
function onCanvasClick(e: { target?: unknown; offsetX: number; offsetY: number }) {
  const chart = chartRef.value
  if (!chart || (e.target && props.series.some((s) => s.type === 'bar'))) return
  const point: [number, number] = [e.offsetX, e.offsetY]
  if (!chart.containPixel('grid', point)) return
  const index = chart.convertFromPixel({ gridIndex: 0 }, point)[0]
  if (hasData(index)) emit('select', null, index)
}
</script>

<template>
  <section class="chart-panel surface-card" :aria-labelledby="titleId">
    <header>
      <h3 :id="titleId" class="section-title">{{ title }}</h3>
      <span v-if="hint" class="hint">{{ hint }}</span>
      <button v-if="!empty && !loading" type="button" class="view-toggle" :aria-pressed="asTable" @click="asTable = !asTable">
        {{ asTable ? '看图表' : '看表格' }}
      </button>
    </header>
    <ul v-if="series.length > 1 && !empty && !asTable" class="legend">
      <li v-for="(s, i) in series" :key="s.name">
        <i :class="{ hollow: s.hollow }" :style="{ '--c': palette[i % palette.length] }" />{{ s.name }}
      </li>
    </ul>
    <div v-if="loading && !series.some((s) => s.data.some((v) => v))" class="empty"><el-skeleton :rows="4" animated /></div>
    <div v-else-if="empty" class="empty">这段时间没有数据</div>
    <div v-else-if="asTable" class="data-table" tabindex="0" role="region" :aria-label="`${title}数据`">
      <table>
        <thead><tr><th scope="col">时间</th><th v-for="s in series" :key="s.name" scope="col">{{ s.name }}</th></tr></thead>
        <tbody>
          <tr v-for="(c, i) in categories" :key="i">
            <th scope="row">
              <button v-if="hasData(i)" type="button" :aria-label="`查看 ${c} 的 Trace`" @click="emit('select', null, i)">{{ c }}</button>
              <template v-else>{{ c }}</template>
            </th>
            <td v-for="s in series" :key="s.name" class="num">{{ fmtValue(s.data[i]) }}</td>
          </tr>
        </tbody>
      </table>
    </div>
    <VChart v-else ref="chartRef" class="chart" role="img" :aria-label="description" :option="option" autoresize @click="onSeriesClick" @zr:click="onCanvasClick" />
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
  gap: 8px;
}

.hint {
  font-size: 12px;
  font-weight: 400;
  color: var(--text-tertiary);
}

.view-toggle {
  margin-left: auto;
  flex: none;
  border: 0;
  background: none;
  padding: 2px 6px;
  border-radius: var(--r-sm);
  color: var(--text-secondary);
  font: inherit;
  font-size: 12px;
  cursor: pointer;
}

.view-toggle:hover {
  background: var(--surface-row-hover);
  color: var(--text-primary);
}

.data-table {
  height: 236px;
  margin-top: 8px;
  overflow: auto;
  font-size: 12px;
}

.data-table table {
  width: 100%;
  border-collapse: collapse;
}

.data-table th,
.data-table td {
  padding: 6px 10px;
  text-align: right;
  white-space: nowrap;
  font-weight: 400;
  border-bottom: 1px solid var(--border-subtle);
}

.data-table th:first-child {
  text-align: left;
}

.data-table thead th {
  position: sticky;
  top: 0;
  background: var(--surface-card);
  color: var(--text-secondary);
  font-weight: 500;
}

.data-table button {
  border: 0;
  background: none;
  padding: 0;
  font: inherit;
  color: var(--text-primary);
  text-decoration: underline;
  text-underline-offset: 3px;
  cursor: pointer;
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
  font-size: 12px;
  font-weight: 400;
  color: var(--text-secondary);
}

.legend i {
  --c: var(--accent);
  width: 8px;
  height: 8px;
  border-radius: 9999px;
  background: var(--c);
}

.legend i.hollow {
  background: transparent;
  border: 2px solid var(--c);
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
  .data-table,
  .empty {
    height: 276px;
  }
}
</style>
