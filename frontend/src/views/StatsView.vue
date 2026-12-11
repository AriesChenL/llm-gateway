<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, fmtInt, fmtUsd } from '../api'

interface Row {
  channelId: number | null; model: string; requests: number; errors: number
  avgTtftMs: number | null; p95DurationMs: number
  inputTokens: number; outputTokens: number; cacheReadTokens: number; cacheWriteTokens: number
  cacheHitRate: number | null; cost: number
}

const hours = ref(24)
const rows = ref<Row[]>([])
const channelNames = ref<Record<number, string>>({})
const loading = ref(false)

async function load() {
  loading.value = true
  try {
    const [stats, channels] = await Promise.all([
      api<Row[]>('GET', `/stats?hours=${hours.value}`),
      api<{ id: number; name: string }[]>('GET', '/channels'),
    ])
    rows.value = stats
    channelNames.value = Object.fromEntries(channels.map((c) => [c.id, c.name]))
  } finally {
    loading.value = false
  }
}
onMounted(load)

const sum = (k: keyof Row) => rows.value.reduce((s, r) => s + Number(r[k] ?? 0), 0)
const totals = computed(() => {
  const requests = sum('requests')
  const cacheRead = sum('cacheReadTokens')
  const allInput = sum('inputTokens') + cacheRead + sum('cacheWriteTokens')
  return {
    requests,
    errorRate: requests ? sum('errors') / requests : 0,
    cacheHitRate: allInput ? cacheRead / allInput : 0,
    cost: sum('cost'),
  }
})

const pct = (v: number | null) => (v == null ? '-' : (Number(v) * 100).toFixed(1) + '%')
const rangeLabel = computed(() => ({ 1: '近 1 小时', 24: '近 24 小时', 168: '近 7 天' } as Record<number, string>)[hours.value])
const channelLabel = (id: number | null) => (id == null ? '（未路由）' : channelNames.value[id] ?? `#${id}（已删除）`)
</script>

<template>
  <div>
    <div class="kpis">
      <div class="kpi glass hero">
        <span class="label">请求数</span>
        <span class="value num">{{ fmtInt(totals.requests) }}</span>
        <span class="foot">{{ rangeLabel }}</span>
      </div>
      <div class="kpi glass">
        <span class="label">错误率</span>
        <span class="value num" :class="{ bad: totals.errorRate > 0.05 }">{{ pct(totals.errorRate) }}</span>
        <span class="foot">非 200 的请求占比</span>
      </div>
      <div class="kpi glass">
        <span class="label">缓存命中率</span>
        <span class="value num">{{ pct(totals.cacheHitRate) }}</span>
        <span class="foot">缓存读 / 全部输入 token</span>
      </div>
      <div class="kpi glass">
        <span class="label">费用</span>
        <span class="value num">{{ fmtUsd(totals.cost) }}</span>
        <span class="foot">已乘用户倍率</span>
      </div>
    </div>

    <section class="panel">
      <div class="toolbar">
        <el-radio-group v-model="hours" @change="load">
          <el-radio-button :value="1">近 1 小时</el-radio-button>
          <el-radio-button :value="24">近 24 小时</el-radio-button>
          <el-radio-button :value="168">近 7 天</el-radio-button>
        </el-radio-group>
        <el-button @click="load" :loading="loading">刷新</el-button>
      </div>

      <el-table :data="rows" v-loading="loading" empty-text="这段时间还没有请求，调用一次网关后这里就会出现数据">
        <el-table-column label="渠道" min-width="140">
          <template #default="{ row }">{{ channelLabel(row.channelId) }}</template>
        </el-table-column>
        <el-table-column prop="model" label="模型" min-width="120" />
        <el-table-column label="请求 / 错误" width="110">
          <template #default="{ row }">
            {{ row.requests }} / <span :class="{ bad: row.errors }">{{ row.errors }}</span>
          </template>
        </el-table-column>
        <el-table-column label="平均首字" width="100">
          <template #default="{ row }">{{ row.avgTtftMs == null ? '-' : row.avgTtftMs + ' ms' }}</template>
        </el-table-column>
        <el-table-column label="P95 耗时" width="100">
          <template #default="{ row }">{{ Math.round(row.p95DurationMs) }} ms</template>
        </el-table-column>
        <el-table-column label="输入 / 输出" min-width="120">
          <template #default="{ row }">{{ fmtInt(row.inputTokens) }} / {{ fmtInt(row.outputTokens) }}</template>
        </el-table-column>
        <el-table-column label="缓存读 / 写" min-width="120">
          <template #default="{ row }">{{ fmtInt(row.cacheReadTokens) }} / {{ fmtInt(row.cacheWriteTokens) }}</template>
        </el-table-column>
        <el-table-column label="缓存命中率" width="130">
          <template #default="{ row }">
            <div class="hit">
              <span class="num">{{ pct(row.cacheHitRate) }}</span>
              <span v-if="row.cacheHitRate != null" class="bar"><i :style="{ width: Number(row.cacheHitRate) * 100 + '%' }" /></span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="费用" min-width="110">
          <template #default="{ row }">{{ fmtUsd(row.cost) }}</template>
        </el-table-column>
      </el-table>
    </section>
  </div>
</template>

<style scoped>
.kpis {
  display: grid;
  grid-template-columns: 1.4fr 1fr 1fr 1fr;
  gap: 14px;
  margin-bottom: 18px;
}

.kpi {
  border-radius: var(--radius-lg);
  padding: 16px 18px 18px;
  display: flex;
  flex-direction: column;
  gap: 6px;
  transition: transform 0.3s var(--ease-spring);
}
.kpi:hover { transform: translateY(-2px); }
.kpi .label { font-size: 12.5px; color: var(--ink-3); font-weight: 500; }
.kpi .value { font-size: 28px; font-weight: 600; letter-spacing: -0.03em; line-height: 1.1; }
.kpi.hero .value { font-size: 38px; }
.kpi .foot { font-size: 12px; color: var(--ink-3); }

.bad { color: var(--el-color-danger); }

.hit { display: flex; align-items: center; gap: 8px; }
.hit .bar {
  flex: 1;
  height: 4px;
  border-radius: 2px;
  background: color-mix(in srgb, var(--ink) 8%, transparent);
  overflow: hidden;
}
.hit .bar i { display: block; height: 100%; border-radius: 2px; background: var(--accent); }

@media (max-width: 1100px) {
  .kpis { grid-template-columns: 1fr 1fr; }
}
</style>
