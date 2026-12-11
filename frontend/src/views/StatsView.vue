<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, fmtInt, fmtUsd } from '../api'

interface Row {
  channel_id: number | null; model: string; requests: number; errors: number
  avg_ttft_ms: number | null; p95_duration_ms: number
  input_tokens: number; output_tokens: number; cache_read_tokens: number; cache_write_tokens: number
  cache_hit_rate: number | null; cost: number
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
  const cacheRead = sum('cache_read_tokens')
  const allInput = sum('input_tokens') + cacheRead + sum('cache_write_tokens')
  return {
    requests,
    errorRate: requests ? sum('errors') / requests : 0,
    cacheHitRate: allInput ? cacheRead / allInput : 0,
    cost: sum('cost'),
  }
})

const pct = (v: number | null) => (v == null ? '-' : (Number(v) * 100).toFixed(1) + '%')
const channelLabel = (id: number | null) => (id == null ? '（未路由）' : channelNames.value[id] ?? `#${id}（已删除）`)
</script>

<template>
  <div class="toolbar">
    <el-radio-group v-model="hours" @change="load">
      <el-radio-button :value="1">近 1 小时</el-radio-button>
      <el-radio-button :value="24">近 24 小时</el-radio-button>
      <el-radio-button :value="168">近 7 天</el-radio-button>
    </el-radio-group>
    <el-button @click="load" :loading="loading">刷新</el-button>
  </div>

  <el-row :gutter="16" style="margin-bottom: 16px">
    <el-col :span="6"><el-card><el-statistic title="请求数" :value="totals.requests" /></el-card></el-col>
    <el-col :span="6"><el-card><el-statistic title="错误率" :value="pct(totals.errorRate)" /></el-card></el-col>
    <el-col :span="6"><el-card><el-statistic title="缓存命中率" :value="pct(totals.cacheHitRate)" /></el-card></el-col>
    <el-col :span="6"><el-card><el-statistic title="费用" :value="fmtUsd(totals.cost)" /></el-card></el-col>
  </el-row>

  <el-table :data="rows" v-loading="loading" border empty-text="这段时间没有请求">
    <el-table-column label="渠道" min-width="110">
      <template #default="{ row }">{{ channelLabel(row.channel_id) }}</template>
    </el-table-column>
    <el-table-column prop="model" label="模型" min-width="120" />
    <el-table-column label="请求 / 错误" width="110">
      <template #default="{ row }">
        {{ row.requests }} / <span :style="{ color: row.errors ? 'var(--el-color-danger)' : '' }">{{ row.errors }}</span>
      </template>
    </el-table-column>
    <el-table-column label="平均首字" width="100">
      <template #default="{ row }">{{ row.avg_ttft_ms == null ? '-' : row.avg_ttft_ms + ' ms' }}</template>
    </el-table-column>
    <el-table-column label="P95 耗时" width="100">
      <template #default="{ row }">{{ Math.round(row.p95_duration_ms) }} ms</template>
    </el-table-column>
    <el-table-column label="输入 / 输出" min-width="120">
      <template #default="{ row }">{{ fmtInt(row.input_tokens) }} / {{ fmtInt(row.output_tokens) }}</template>
    </el-table-column>
    <el-table-column label="缓存读 / 写" min-width="120">
      <template #default="{ row }">{{ fmtInt(row.cache_read_tokens) }} / {{ fmtInt(row.cache_write_tokens) }}</template>
    </el-table-column>
    <el-table-column label="缓存命中率" width="110">
      <template #default="{ row }">{{ pct(row.cache_hit_rate) }}</template>
    </el-table-column>
    <el-table-column label="费用" min-width="110">
      <template #default="{ row }">{{ fmtUsd(row.cost) }}</template>
    </el-table-column>
  </el-table>
</template>
