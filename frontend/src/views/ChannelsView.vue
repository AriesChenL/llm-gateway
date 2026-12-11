<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { PhFlask } from '@phosphor-icons/vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api, fmtTime } from '../api'
import { useLookups } from '../lookups'

/** deployments：对外模型 → 在这个渠道上游的名字。 */
interface Channel {
  id: number; name: string; protocol: 'openai' | 'anthropic'; baseUrl: string
  deployments: Record<string, string>; priority: number; weight: number; enabled: boolean
}
/** 渠道弹窗里的一行：对外模型从目录里选，上游名留空表示和对外名相同。 */
interface DeploymentRow { model: string; upstreamModel: string }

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
  return { name: '', protocol: 'openai', baseUrl: '', apiKey: '', deployments: [{ model: '', upstreamModel: '' }] as DeploymentRow[],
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
const { lookups, ensure, refresh: refreshLookups } = useLookups()

onMounted(async () => {
  await Promise.all([load(), ensure()])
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
  testModel.value = Object.keys(c.deployments)[0]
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
  upstreamOptions.value = []
  dialog.value = true
}

function openEdit(c: Channel) {
  editingId.value = c.id
  form.value = { name: c.name, protocol: c.protocol, baseUrl: c.baseUrl, apiKey: '',
    deployments: Object.entries(c.deployments).map(([model, up]) => ({ model, upstreamModel: up === model ? '' : up })),
    priority: c.priority, weight: c.weight, enabled: c.enabled }
  upstreamOptions.value = []
  dialog.value = true
}

// ---------- 上游模型列表：给「上游模型名」下拉框用 ----------

const upstreamOptions = ref<string[]>([])
const fetchingUpstream = ref(false)

async function fetchUpstreamModels() {
  fetchingUpstream.value = true
  try {
    const res = await api<{ models: string[] }>('POST', '/channels/upstream-models', {
      protocol: form.value.protocol, baseUrl: form.value.baseUrl, apiKey: form.value.apiKey || null, channelId: editingId.value,
    })
    upstreamOptions.value = res.models
    ElMessage.success(`拉到 ${res.models.length} 个上游模型，可以在「上游模型名」里直接选`)
  } finally {
    fetchingUpstream.value = false
  }
}

const usedModels = () => new Set(form.value.deployments.map((d) => d.model))

function payload(f: ReturnType<typeof blank>) {
  return { name: f.name, protocol: f.protocol, baseUrl: f.baseUrl, apiKey: f.apiKey || null,
    deployments: f.deployments.filter((d) => d.model).map((d) => ({ model: d.model, upstreamModel: d.upstreamModel || null })),
    priority: f.priority, weight: f.weight, enabled: f.enabled }
}

async function save() {
  if (!form.value.deployments.some((d) => d.model)) return ElMessage.error('至少选一个对外模型')
  saving.value = true
  try {
    if (editingId.value == null) await api('POST', '/channels', payload(form.value))
    else await api('PUT', `/channels/${editingId.value}`, payload(form.value))
    dialog.value = false
    ElMessage.success('已保存')
    await Promise.all([load(), refreshLookups()])
  } finally {
    saving.value = false
  }
}

async function toggle(c: Channel, enabled: boolean) {
  await api('PUT', `/channels/${c.id}`, { name: c.name, protocol: c.protocol, baseUrl: c.baseUrl,
    deployments: Object.entries(c.deployments).map(([model, upstreamModel]) => ({ model, upstreamModel })),
    priority: c.priority, weight: c.weight, enabled })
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
        <el-tag v-for="(up, m) in row.deployments" :key="m" type="info" class="model-tag">
          {{ m }}<template v-if="up !== m"> → {{ up }}</template>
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

  <el-dialog append-to-body v-model="dialog" :title="editingId == null ? '新增渠道' : '编辑渠道'" width="720px">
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
      <el-form-item label="提供的模型" required>
        <div class="deployments">
          <div class="deploy-head">
            <span>对外模型（模型目录里的统一名）</span><span>在这个渠道上游叫什么</span><span />
          </div>
          <div v-for="(d, i) in form.deployments" :key="i" class="deploy-row">
            <el-select v-model="d.model" filterable placeholder="选择对外模型" aria-label="对外模型">
              <el-option v-for="m in lookups.models" :key="m" :value="m" :label="m"
                :disabled="m !== d.model && usedModels().has(m)" />
            </el-select>
            <el-select v-model="d.upstreamModel" filterable allow-create default-first-option clearable
              :placeholder="d.model ? `和对外名相同（${d.model}）` : '先选对外模型'" aria-label="上游模型名">
              <el-option v-for="m in upstreamOptions" :key="m" :value="m" :label="m" />
            </el-select>
            <el-button link type="danger" :disabled="form.deployments.length === 1"
              @click="form.deployments.splice(i, 1)">移除</el-button>
          </div>
          <div class="deploy-actions">
            <el-button size="small" @click="form.deployments.push({ model: '', upstreamModel: '' })">添加一行</el-button>
            <el-button size="small" :loading="fetchingUpstream" @click="fetchUpstreamModels">从上游拉取模型列表</el-button>
            <span class="hint">目录里没有的模型，先去「模型」页添加</span>
          </div>
        </div>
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
          <el-option v-for="m in Object.keys(testing?.deployments ?? {})" :key="m" :value="m" :label="m" />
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
.deployments { width: 100%; }
.deploy-head, .deploy-row { display: grid; grid-template-columns: 1fr 1.3fr 44px; gap: 8px; align-items: center; }
.deploy-head { font-size: 12px; color: var(--ink-3); margin-bottom: 4px; }
.deploy-row { margin-bottom: 8px; }
.deploy-actions { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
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
