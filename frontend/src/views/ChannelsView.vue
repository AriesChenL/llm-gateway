<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { PhFlask } from '@phosphor-icons/vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api, fmtTime } from '../api'
import { useLookups } from '../lookups'

interface Channel {
  id: number; name: string; protocol: 'openai' | 'anthropic'; baseUrl: string
  models: string[]; modelMap: Record<string, string>; priority: number; weight: number; enabled: boolean
}

/** 渠道的熔断状态，见后端 ChannelHealthStatus。 */
interface Health {
  channelId: number; state: 'CLOSED' | 'OPEN' | 'HALF_OPEN'; failureRate: number; recentCalls: number
  openUntil: string | null; reason: string | null
}

const rows = ref<Channel[]>([])
const health = ref<Record<number, Health>>({})
const loading = ref(false)
const dialog = ref(false)
const saving = ref(false)
const editingId = ref<number | null>(null)
const form = ref(blank())

function blank() {
  return { name: '', protocol: 'openai', baseUrl: '', apiKey: '', models: [] as string[], mapText: '',
    priority: 0, weight: 1, enabled: true }
}

async function load() {
  loading.value = true
  try {
    const [channels, statuses] = await Promise.all([
      api<Channel[]>('GET', '/channels'),
      api<Health[]>('GET', '/channels/health'),
    ])
    rows.value = channels
    health.value = Object.fromEntries(statuses.map((h) => [h.channelId, h]))
  } finally {
    loading.value = false
  }
}
const route = useRoute()
const router = useRouter()
const { refresh: refreshLookups } = useLookups()

onMounted(async () => {
  await load()
  // 命令面板「新增渠道」带过来的
  if (route.query.action === 'new') {
    router.replace({ query: {} })
    openCreate()
  }
})

// ---------- 测试渠道 ----------

interface TestResult { ok: boolean; status: number; latencyMs: number; model: string; upstreamModel: string; message: string }
const testing = ref<Channel | null>(null)
const testModel = ref('')
const testRunning = ref(false)
const testResult = ref<TestResult | null>(null)

function openTest(c: Channel) {
  testing.value = c
  testModel.value = c.models[0]
  testResult.value = null
}

async function runTest() {
  testRunning.value = true
  try {
    testResult.value = await api<TestResult>('POST', `/channels/${testing.value!.id}/test`, { model: testModel.value })
  } finally {
    testRunning.value = false
  }
}

async function resetAfterTest() {
  await resetBreaker(testing.value!)
  testing.value = null
}

function openCreate() {
  editingId.value = null
  form.value = blank()
  dialog.value = true
}

function openEdit(c: Channel) {
  editingId.value = c.id
  form.value = { name: c.name, protocol: c.protocol, baseUrl: c.baseUrl, apiKey: '', models: [...c.models],
    mapText: Object.entries(c.modelMap).map(([k, v]) => `${k}=${v}`).join('\n'),
    priority: c.priority, weight: c.weight, enabled: c.enabled }
  dialog.value = true
}

/** 把每行「对外模型名=上游模型名」解析成对象；有格式不对的行时提示并返回 null。 */
function parseMap(text: string): Record<string, string> | null {
  const map: Record<string, string> = {}
  for (const line of text.split('\n').map((l) => l.trim()).filter(Boolean)) {
    const i = line.indexOf('=')
    if (i <= 0 || i === line.length - 1) {
      ElMessage.error(`模型映射格式不对：${line}`)
      return null
    }
    map[line.slice(0, i).trim()] = line.slice(i + 1).trim()
  }
  return map
}

function payload(f: ReturnType<typeof blank>, modelMap: Record<string, string>) {
  return { name: f.name, protocol: f.protocol, baseUrl: f.baseUrl, apiKey: f.apiKey || null, models: f.models,
    modelMap, priority: f.priority, weight: f.weight, enabled: f.enabled }
}

async function save() {
  const modelMap = parseMap(form.value.mapText)
  if (!modelMap) return
  saving.value = true
  try {
    if (editingId.value == null) await api('POST', '/channels', payload(form.value, modelMap))
    else await api('PUT', `/channels/${editingId.value}`, payload(form.value, modelMap))
    dialog.value = false
    ElMessage.success('已保存')
    await Promise.all([load(), refreshLookups()])
  } finally {
    saving.value = false
  }
}

async function toggle(c: Channel, enabled: boolean) {
  await api('PUT', `/channels/${c.id}`, { name: c.name, protocol: c.protocol, baseUrl: c.baseUrl, models: c.models,
    modelMap: c.modelMap, priority: c.priority, weight: c.weight, enabled })
  c.enabled = enabled
}

async function resetBreaker(c: Channel) {
  await api('POST', `/channels/${c.id}/reset-breaker`)
  ElMessage.success(`已恢复「${c.name}」`)
  await load()
}

const stateLabel = { CLOSED: '正常', OPEN: '熔断中', HALF_OPEN: '试探中' }
const stateType = { CLOSED: 'success', OPEN: 'danger', HALF_OPEN: 'warning' } as const

async function remove(c: Channel) {
  await ElMessageBox.confirm(`删除渠道「${c.name}」？`, '确认', { type: 'warning' })
  await api('DELETE', `/channels/${c.id}`)
  await load()
}
</script>

<template>
  <section class="panel">
  <div class="toolbar">
    <el-button type="primary" @click="openCreate">新增渠道</el-button>
    <span class="hint">同优先级内，同一会话固定走同一个渠道（命中上游缓存），不同会话按权重分散；失败时自动换下一个。</span>
  </div>

  <el-table :data="rows" v-loading="loading" empty-text="还没有渠道">
    <el-table-column prop="id" label="ID" width="60" />
    <el-table-column prop="name" label="名称" min-width="118" />
    <el-table-column label="协议" width="110">
      <template #default="{ row }"><el-tag>{{ row.protocol }}</el-tag></template>
    </el-table-column>
    <el-table-column prop="baseUrl" label="Base URL" min-width="120" show-overflow-tooltip />
    <el-table-column label="模型" min-width="150">
      <template #default="{ row }">
        <el-tag v-for="m in row.models" :key="m" type="info" class="model-tag">
          {{ m }}<template v-if="row.modelMap[m]"> → {{ row.modelMap[m] }}</template>
        </el-tag>
      </template>
    </el-table-column>
    <el-table-column prop="priority" label="优先级" width="70" />
    <el-table-column prop="weight" label="权重" width="60" />
    <el-table-column label="熔断状态" width="110">
      <template #default="{ row }">
        <template v-if="health[row.id]">
          <el-tooltip v-if="health[row.id].reason" placement="top"
            :content="`${health[row.id].reason}；${health[row.id].openUntil ? '预计 ' + fmtTime(health[row.id].openUntil!) + ' 后试探恢复' : ''}`">
            <el-tag :type="stateType[health[row.id].state]">{{ stateLabel[health[row.id].state] }}</el-tag>
          </el-tooltip>
          <el-tag v-else :type="stateType[health[row.id].state]">{{ stateLabel[health[row.id].state] }}</el-tag>
          <div v-if="health[row.id].failureRate >= 0" class="sub">错误率 {{ health[row.id].failureRate.toFixed(0) }}%</div>
        </template>
      </template>
    </el-table-column>
    <el-table-column label="启用" width="80">
      <template #default="{ row }">
        <el-switch :model-value="row.enabled" @change="(v: string | number | boolean) => toggle(row, Boolean(v))" />
      </template>
    </el-table-column>
    <el-table-column label="操作" width="216">
      <template #default="{ row }">
        <el-button v-if="health[row.id] && health[row.id].state !== 'CLOSED'" link type="warning"
          @click="resetBreaker(row)">恢复</el-button>
        <el-button link type="primary" @click="openTest(row)">测试</el-button>
        <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
        <el-button link type="danger" @click="remove(row)">删除</el-button>
      </template>
    </el-table-column>
  </el-table>

  <el-dialog append-to-body v-model="dialog" :title="editingId == null ? '新增渠道' : '编辑渠道'" width="560px">
    <el-form label-width="96px">
      <el-form-item label="名称" required><el-input v-model="form.name" /></el-form-item>
      <el-form-item label="协议" required>
        <el-radio-group v-model="form.protocol">
          <el-radio-button value="openai">OpenAI</el-radio-button>
          <el-radio-button value="anthropic">Anthropic</el-radio-button>
        </el-radio-group>
      </el-form-item>
      <el-form-item label="Base URL" required>
        <el-input v-model="form.baseUrl" placeholder="https://api.openai.com（不带 /v1）" />
      </el-form-item>
      <el-form-item label="API Key" :required="editingId == null">
        <el-input v-model="form.apiKey" type="password" show-password
          :placeholder="editingId == null ? '' : '留空则不修改'" />
      </el-form-item>
      <el-form-item label="模型" required>
        <el-select v-model="form.models" multiple filterable allow-create default-first-option
          placeholder="输入模型名后回车" style="width: 100%" />
      </el-form-item>
      <el-form-item label="模型映射">
        <el-input v-model="form.mapText" type="textarea" :rows="3"
          placeholder="每行一条：对外模型名=上游模型名，不需要映射就留空" />
      </el-form-item>
      <el-form-item label="优先级"><el-input-number v-model="form.priority" /></el-form-item>
      <el-form-item label="权重"><el-input-number v-model="form.weight" :min="1" /></el-form-item>
      <el-form-item label="启用"><el-switch v-model="form.enabled" /></el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="dialog = false">取消</el-button>
      <el-button type="primary" :loading="saving" @click="save">保存</el-button>
    </template>
  </el-dialog>
    <el-dialog append-to-body :model-value="testing != null" :title="`测试渠道「${testing?.name}」`" width="520px"
      @close="testing = null">
      <p class="hint">用这个渠道的配置发一句「ping」，验证 Key 和网络。不计费、不记 Trace、不影响熔断统计。</p>
      <div class="test-bar">
        <el-select v-model="testModel" style="width: 240px">
          <el-option v-for="m in testing?.models ?? []" :key="m" :value="m" :label="m" />
        </el-select>
        <el-button type="primary" :loading="testRunning" @click="runTest"><PhFlask :size="15" />&nbsp;开始测试</el-button>
      </div>
      <div v-if="testResult" class="test-result" :class="testResult.ok ? 'ok' : 'bad'">
        <div class="test-head">
          <b>{{ testResult.ok ? '连接正常' : testResult.status === 0 ? '连不上上游' : testResult.status === 401 || testResult.status === 403 ? 'Key 无效或没有权限' : '上游返回错误' }}</b>
          <span class="num">HTTP {{ testResult.status || '-' }} · {{ testResult.latencyMs }} ms</span>
        </div>
        <div class="test-meta">发送的上游模型：<span class="mono">{{ testResult.upstreamModel }}</span></div>
        <pre class="mono">{{ testResult.message || '（空响应）' }}</pre>
        <el-button v-if="testResult.ok && health[testing!.id]?.state !== 'CLOSED'" type="warning" plain @click="resetAfterTest">
          渠道还在熔断中，现在恢复
        </el-button>
      </div>
    </el-dialog>
  </section>
</template>

<style scoped>
.hint { color: var(--el-text-color-secondary); font-size: 13px; }
.sub { color: var(--el-text-color-secondary); font-size: 12px; margin-top: 2px; }
.test-bar { display: flex; gap: 10px; margin: 14px 0; }
.test-result { border-radius: var(--radius-md); padding: 12px 14px; }
.test-result.ok { background: color-mix(in srgb, var(--el-color-success) 9%, transparent); }
.test-result.bad { background: color-mix(in srgb, var(--el-color-danger) 9%, transparent); }
.test-head { display: flex; justify-content: space-between; align-items: baseline; margin-bottom: 6px; }
.test-head .num { color: var(--ink-3); font-size: 12px; }
.test-meta { font-size: 12.5px; color: var(--ink-2); margin-bottom: 8px; }
.test-result pre { margin: 0 0 10px; white-space: pre-wrap; word-break: break-all; font-size: 12px; max-height: 160px; overflow: auto; }
/* 模型映射可能很长，允许标签内换行而不是被截断 */
.model-tag { margin: 2px; height: auto; min-height: 24px; white-space: normal; line-height: 1.4; padding: 2px 8px; }
</style>
