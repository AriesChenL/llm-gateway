<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { api, fmtInt, fmtTime, fmtUsd } from '../api'

interface Attempt { channelId: number; status: number; error: string | null; ms: number }
interface Log {
  trace_id: string; created_at: string; user_id: number; model: string; upstream_model: string | null
  stream: boolean; channel_id: number | null; status_code: number | null; error: string | null
  attempts: Attempt[]; ttft_ms: number | null; duration_ms: number
  input_tokens: number; output_tokens: number; cache_read_tokens: number; cache_write_tokens: number; cost: number
}

const PAGE = 50
const filter = reactive({ userId: '', channelId: '', model: '' })
const rows = ref<Log[]>([])
const loading = ref(false)
const hasMore = ref(false)

async function load(more = false) {
  const q = new URLSearchParams({ limit: String(PAGE) })
  if (filter.userId) q.set('userId', filter.userId)
  if (filter.channelId) q.set('channelId', filter.channelId)
  if (filter.model) q.set('model', filter.model)
  if (more && rows.value.length) q.set('before', rows.value[rows.value.length - 1].created_at)
  loading.value = true
  try {
    const page = await api<Log[]>('GET', `/logs?${q}`)
    rows.value = more ? [...rows.value, ...page] : page
    hasMore.value = page.length === PAGE
  } finally {
    loading.value = false
  }
}
onMounted(() => load())

const statusType = (s: number | null) => (s === 200 ? 'success' : s != null && s < 500 ? 'warning' : 'danger')
</script>

<template>
  <div class="toolbar">
    <el-input v-model="filter.userId" placeholder="用户 ID" clearable style="width: 120px" />
    <el-input v-model="filter.channelId" placeholder="渠道 ID" clearable style="width: 120px" />
    <el-input v-model="filter.model" placeholder="模型" clearable style="width: 180px" />
    <el-button type="primary" @click="load()" :loading="loading">查询</el-button>
  </div>

  <el-table :data="rows" v-loading="loading" border row-key="trace_id" empty-text="没有请求记录">
    <el-table-column type="expand">
      <template #default="{ row }">
        <div class="detail">
          <p><b>Trace ID：</b>{{ row.trace_id }}</p>
          <p><b>上游模型：</b>{{ row.upstream_model ?? '-' }}　<b>流式：</b>{{ row.stream ? '是' : '否' }}</p>
          <p v-if="row.error"><b>错误：</b><code>{{ row.error }}</code></p>
          <b>渠道尝试（按顺序）：</b>
          <el-table :data="row.attempts" size="small" border style="margin-top: 8px" empty-text="未发往上游">
            <el-table-column prop="channelId" label="渠道 ID" width="90" />
            <el-table-column prop="status" label="状态码" width="90">
              <template #default="{ row: a }">{{ a.status || '连接失败' }}</template>
            </el-table-column>
            <el-table-column prop="ms" label="耗时 ms" width="100" />
            <el-table-column prop="error" label="错误" show-overflow-tooltip />
          </el-table>
        </div>
      </template>
    </el-table-column>
    <el-table-column label="时间" width="170">
      <template #default="{ row }">{{ fmtTime(row.created_at) }}</template>
    </el-table-column>
    <el-table-column prop="user_id" label="用户" width="70" />
    <el-table-column prop="model" label="模型" min-width="130" />
    <el-table-column label="渠道" width="70">
      <template #default="{ row }">{{ row.channel_id ?? '-' }}</template>
    </el-table-column>
    <el-table-column label="状态" width="90">
      <template #default="{ row }">
        <el-tag :type="statusType(row.status_code)">{{ row.status_code ?? (row.error ? '中断' : '-') }}</el-tag>
        <el-tag v-if="row.attempts.length > 1" type="info" size="small" style="margin-left: 4px">重试</el-tag>
      </template>
    </el-table-column>
    <el-table-column label="首字 / 总耗时" width="130">
      <template #default="{ row }">{{ row.ttft_ms ?? '-' }} / {{ row.duration_ms }} ms</template>
    </el-table-column>
    <el-table-column label="输入 / 缓存读 / 缓存写 / 输出" min-width="220">
      <template #default="{ row }">
        {{ fmtInt(row.input_tokens) }} / {{ fmtInt(row.cache_read_tokens) }} /
        {{ fmtInt(row.cache_write_tokens) }} / {{ fmtInt(row.output_tokens) }}
      </template>
    </el-table-column>
    <el-table-column label="费用" width="110">
      <template #default="{ row }">{{ fmtUsd(row.cost) }}</template>
    </el-table-column>
  </el-table>
  <div style="text-align: center; margin-top: 12px" v-if="hasMore">
    <el-button @click="load(true)" :loading="loading">加载更多</el-button>
  </div>
</template>

<style scoped>
.detail { padding: 8px 24px; }
.detail p { margin: 4px 0; }
code { white-space: pre-wrap; word-break: break-all; }
</style>
