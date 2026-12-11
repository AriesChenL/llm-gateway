<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { api, fmtInt, fmtTime, fmtUsd } from '../api'

interface Attempt { channelId: number; status: number; error: string | null; ms: number }
interface Log {
  traceId: string; createdAt: string; userId: number; model: string; upstreamModel: string | null
  stream: boolean; channelId: number | null; statusCode: number | null; error: string | null
  attempts: Attempt[]; ttftMs: number | null; durationMs: number
  inputTokens: number; outputTokens: number; cacheReadTokens: number; cacheWriteTokens: number; cost: number
}

const PAGE = 50
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

const route = useRoute()
const router = useRouter()
const filter = reactive({ traceId: '', userId: '', channelId: '', model: '' })
const rows = ref<Log[]>([])
const loading = ref(false)
const hasMore = ref(false)
/** 按 Trace ID 查到的那一条自动展开。 */
const expanded = ref<string[]>([])

async function load(more = false) {
  const traceId = filter.traceId.trim()
  if (traceId && !UUID.test(traceId)) {
    ElMessage.error('Trace ID 格式不对，应该是响应头 x-trace-id 里的那串 UUID')
    return
  }
  // 把 Trace ID 放进地址栏，链接可以直接发给别人打开
  router.replace({ query: traceId ? { traceId } : {} })
  const q = new URLSearchParams({ limit: String(PAGE) })
  if (traceId) q.set('traceId', traceId)
  if (filter.userId) q.set('userId', filter.userId)
  if (filter.channelId) q.set('channelId', filter.channelId)
  if (filter.model) q.set('model', filter.model)
  if (more && rows.value.length) q.set('before', rows.value[rows.value.length - 1].createdAt)
  loading.value = true
  try {
    const page = await api<Log[]>('GET', `/logs?${q}`)
    rows.value = more ? [...rows.value, ...page] : page
    hasMore.value = page.length === PAGE
    expanded.value = traceId ? page.map((l) => l.traceId) : []
  } finally {
    loading.value = false
  }
}
onMounted(() => {
  if (typeof route.query.traceId === 'string') filter.traceId = route.query.traceId
  load()
})

const statusType = (s: number | null) => (s === 200 ? 'success' : s != null && s < 500 ? 'warning' : 'danger')
</script>

<template>
  <section class="panel">
  <div class="toolbar">
    <el-input v-model="filter.traceId" placeholder="Trace ID（响应头 x-trace-id）" clearable style="width: 330px"
      @keyup.enter="load()" />
    <el-input v-model="filter.userId" placeholder="用户 ID" clearable style="width: 120px" />
    <el-input v-model="filter.channelId" placeholder="渠道 ID" clearable style="width: 120px" />
    <el-input v-model="filter.model" placeholder="模型" clearable style="width: 180px" />
    <el-button type="primary" @click="load()" :loading="loading">查询</el-button>
  </div>

  <el-table :data="rows" v-loading="loading" row-key="traceId" :expand-row-keys="expanded"
    :empty-text="filter.traceId.trim() ? '没有找到这个 Trace ID 的记录' : '没有请求记录'">
    <el-table-column type="expand">
      <template #default="{ row }">
        <div class="detail">
          <p><b>Trace ID：</b>{{ row.traceId }}</p>
          <p><b>上游模型：</b>{{ row.upstreamModel ?? '-' }}　<b>流式：</b>{{ row.stream ? '是' : '否' }}</p>
          <p v-if="row.error"><b>错误：</b><code>{{ row.error }}</code></p>
          <b>渠道尝试（按顺序）：</b>
          <el-table :data="row.attempts" size="small" style="margin-top: 8px" empty-text="未发往上游">
            <el-table-column prop="channelId" label="渠道 ID" width="90" />
            <el-table-column prop="status" label="状态码" width="90">
              <template #default="{ row: a }">{{ a.status === -1 ? '熔断跳过' : a.status || '连接失败' }}</template>
            </el-table-column>
            <el-table-column prop="ms" label="耗时 ms" width="100" />
            <el-table-column prop="error" label="错误" show-overflow-tooltip />
          </el-table>
        </div>
      </template>
    </el-table-column>
    <el-table-column label="时间" width="170">
      <template #default="{ row }">{{ fmtTime(row.createdAt) }}</template>
    </el-table-column>
    <el-table-column prop="userId" label="用户" width="70" />
    <el-table-column prop="model" label="模型" min-width="120" />
    <el-table-column label="渠道" width="70">
      <template #default="{ row }">{{ row.channelId ?? '-' }}</template>
    </el-table-column>
    <el-table-column label="状态" width="140">
      <template #default="{ row }">
        <el-tag :type="statusType(row.statusCode)">{{ row.statusCode ?? (row.error ? '中断' : '-') }}</el-tag>
        <el-tag v-if="row.attempts.length > 1" type="info" size="small" style="margin-left: 4px">换渠道</el-tag>
      </template>
    </el-table-column>
    <el-table-column label="首字 / 总耗时" width="130">
      <template #default="{ row }">{{ row.ttftMs ?? '-' }} / {{ row.durationMs }} ms</template>
    </el-table-column>
    <el-table-column label="输入 / 缓存读 / 缓存写 / 输出" min-width="220">
      <template #default="{ row }">
        {{ fmtInt(row.inputTokens) }} / {{ fmtInt(row.cacheReadTokens) }} /
        {{ fmtInt(row.cacheWriteTokens) }} / {{ fmtInt(row.outputTokens) }}
      </template>
    </el-table-column>
    <el-table-column label="费用" width="110">
      <template #default="{ row }">{{ fmtUsd(row.cost) }}</template>
    </el-table-column>
  </el-table>
  <div style="text-align: center; margin-top: 12px" v-if="hasMore">
    <el-button @click="load(true)" :loading="loading">加载更多</el-button>
  </div>
  </section>
</template>

<style scoped>
.detail { padding: 8px 24px; }
.detail p { margin: 4px 0; }
code { white-space: pre-wrap; word-break: break-all; }
</style>
