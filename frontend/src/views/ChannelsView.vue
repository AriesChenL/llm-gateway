<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { FormInstance, FormRules } from 'element-plus'
import {
  PhFlask, PhPlus, PhInfo, PhArrowRight, PhDownloadSimple, PhLock, PhArrowClockwise, PhShieldWarning, PhCheckCircle, PhXCircle, PhWarning,
} from '@phosphor-icons/vue'
import { api } from '../api'
import { toast, confirmDanger } from '../notify'
import { useLookups } from '../lookups'
import { refreshHealth } from '../health'
import StatusBadge from '../components/StatusBadge.vue'
import TableSkeleton from '../components/TableSkeleton.vue'
import EmptyState from '../components/EmptyState.vue'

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

const route = useRoute()
const router = useRouter()
const { lookups, ensure, refresh: refreshLookups } = useLookups()
const rows = ref<Channel[]>([])
const health = ref<Record<number, Health>>({})
const loading = ref(true)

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

onMounted(async () => {
  await Promise.all([load(), ensure()])
  // 命令面板「新增渠道」带过来的
  if (route.query.action === 'new') {
    router.replace({ query: {} })
    openCreate()
  }
})

// ---------- 熔断状态 ----------

const STATE = {
  CLOSED: { kind: 'ok', label: '正常', icon: undefined },
  OPEN: { kind: 'err', label: '熔断中', icon: PhXCircle },
  HALF_OPEN: { kind: 'warn', label: '试探中', icon: PhArrowClockwise },
} as const

/** 熔断剩余时间，比如「38 秒后」「4 分钟后」；已到期时是「下一个请求时」。 */
function eta(until: string | null) {
  if (!until) return null
  const s = Math.round((new Date(until).getTime() - Date.now()) / 1000)
  if (s <= 0) return '下一个请求时'
  return s < 120 ? `${s} 秒后` : `${Math.round(s / 60)} 分钟后`
}

async function resetBreaker(c: Channel) {
  await api('POST', `/channels/${c.id}/reset-breaker`)
  toast.success(`已恢复「${c.name}」，下一个请求会重新尝试它`)
  await Promise.all([load(), refreshHealth()])
}

async function toggle(c: Channel, enabled: boolean) {
  await api('PUT', `/channels/${c.id}`, {
    name: c.name, protocol: c.protocol, baseUrl: c.baseUrl, priority: c.priority, weight: c.weight, enabled,
    deployments: Object.entries(c.deployments).map(([model, upstreamModel]) => ({ model, upstreamModel })),
  })
  c.enabled = enabled
  toast.success(`渠道「${c.name}」已${enabled ? '启用' : '停用'}`)
  refreshHealth().catch(() => {})
}

async function remove(c: Channel) {
  await confirmDanger(`确认删除渠道「${c.name}」？`,
    '删除后该渠道将立即从路由池中移除，不再承接任何模型流量；历史 Trace 与统计账单仍会保留。此操作不可撤销。')
  await api('DELETE', `/channels/${c.id}`)
  toast.success(`渠道「${c.name}」已删除`)
  await Promise.all([load(), refreshLookups(), refreshHealth()])
}

// ---------- 新增 / 编辑 ----------

const dialog = ref(false)
const saving = ref(false)
const editingId = ref<number | null>(null)
const formRef = ref<FormInstance>()
const form = ref(blank())

function blank() {
  return { name: '', protocol: 'openai', baseUrl: '', apiKey: '', deployments: [{ model: '', upstreamModel: '' }] as DeploymentRow[],
    priority: 0, weight: 1, enabled: true }
}

const rules = computed<FormRules>(() => ({
  name: [{ required: true, message: '请填写渠道名称', trigger: 'blur' }],
  baseUrl: [
    { required: true, message: '请填写上游地址', trigger: 'blur' },
    { pattern: /^https?:\/\/[^/\s]+/, message: '必须以 https:// 或 http:// 协议开头', trigger: 'blur' },
  ],
  apiKey: editingId.value == null ? [{ required: true, message: '新建渠道需要填写上游 API Key', trigger: 'blur' }] : [],
}))

function openCreate() {
  editingId.value = null
  form.value = blank()
  upstreamOptions.value = []
  dialog.value = true
  formRef.value?.clearValidate()
}

function openEdit(c: Channel) {
  editingId.value = c.id
  form.value = { name: c.name, protocol: c.protocol, baseUrl: c.baseUrl, apiKey: '',
    deployments: Object.entries(c.deployments).map(([model, up]) => ({ model, upstreamModel: up === model ? '' : up })),
    priority: c.priority, weight: c.weight, enabled: c.enabled }
  upstreamOptions.value = []
  dialog.value = true
  formRef.value?.clearValidate()
}

const upstreamOptions = ref<string[]>([])
const fetchingUpstream = ref(false)

async function fetchUpstreamModels() {
  fetchingUpstream.value = true
  try {
    const res = await api<{ models: string[] }>('POST', '/channels/upstream-models', {
      protocol: form.value.protocol, baseUrl: form.value.baseUrl, apiKey: form.value.apiKey || null, channelId: editingId.value,
    })
    upstreamOptions.value = res.models
    toast.success(`拉到 ${res.models.length} 个上游模型，可以在「上游模型名」里直接选`)
  } finally {
    fetchingUpstream.value = false
  }
}

const usedModels = () => new Set(form.value.deployments.map((d) => d.model))
const deploymentError = ref('')

async function save() {
  const valid = await formRef.value?.validate().catch(() => false)
  deploymentError.value = form.value.deployments.some((d) => d.model) ? '' : '至少选一个对外模型'
  if (!valid || deploymentError.value) return
  const f = form.value
  const body = { name: f.name, protocol: f.protocol, baseUrl: f.baseUrl, apiKey: f.apiKey || null,
    deployments: f.deployments.filter((d) => d.model).map((d) => ({ model: d.model, upstreamModel: d.upstreamModel || null })),
    priority: f.priority, weight: f.weight, enabled: f.enabled }
  saving.value = true
  try {
    if (editingId.value == null) await api('POST', '/channels', body)
    else await api('PUT', `/channels/${editingId.value}`, body)
    dialog.value = false
    toast.success(`渠道「${f.name}」配置已保存`)
    await Promise.all([load(), refreshLookups(), refreshHealth()])
  } finally {
    saving.value = false
  }
}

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

const testHeadline = (r: TestResult) =>
  r.ok ? '连接正常' : r.status === 0 ? '连不上上游' : r.status === 401 || r.status === 403 ? 'Key 无效或没有权限' : '上游返回错误'

async function resetAfterTest() {
  await resetBreaker(testing.value!)
  testing.value = null
}

const rowClass = ({ row }: { row: Channel }) => (row.enabled ? '' : 'is-off')
</script>

<template>
  <section class="panel">
    <Teleport to="#page-actions" defer>
      <el-button type="primary" @click="openCreate"><PhPlus :size="14" weight="bold" />新增渠道</el-button>
    </Teleport>

    <div class="info-strip">
      <PhInfo :size="14" />同优先级内，同一会话固定路由至同一渠道以最大化上游缓存命中；不同会话按权重分配，上游异常时自动切换备用渠道。
    </div>

    <TableSkeleton v-if="loading && !rows.length" :cols="8" :rows="4" />
    <EmptyState v-else-if="!rows.length" title="还没有渠道" description="渠道是一个上游账号。添加后，在「模型」里登记的对外模型就能路由到它。">
      <el-button type="primary" @click="openCreate"><PhPlus :size="13" />新增渠道</el-button>
    </EmptyState>
    <el-table v-else :data="rows" :row-class-name="rowClass">
      <el-table-column prop="id" label="ID" width="54" />
      <el-table-column label="名称" min-width="120">
        <template #default="{ row }"><b>{{ row.name }}</b></template>
      </el-table-column>
      <el-table-column label="协议" width="104">
        <template #default="{ row }"><span class="proto mono" :class="row.protocol">{{ row.protocol }}</span></template>
      </el-table-column>
      <el-table-column label="Base URL" min-width="130" show-overflow-tooltip>
        <template #default="{ row }"><span class="mono url">{{ row.baseUrl }}</span></template>
      </el-table-column>
      <el-table-column label="提供的模型（对外 → 上游）" min-width="230">
        <template #default="{ row }">
          <div class="chips">
            <span v-for="(up, m) in row.deployments" :key="m" class="chip mono">
              {{ m }}<template v-if="up !== m"><PhArrowRight :size="10" />{{ up }}</template>
            </span>
          </div>
        </template>
      </el-table-column>
      <el-table-column prop="priority" label="优先级" width="64" align="right" />
      <el-table-column prop="weight" label="权重" width="56" align="right" />
      <el-table-column label="熔断状态" width="112">
        <template #default="{ row }">
          <template v-if="health[row.id]">
            <el-popover v-if="health[row.id].state !== 'CLOSED'" placement="bottom-end" :width="280" trigger="hover">
              <template #reference>
                <span><StatusBadge :kind="STATE[health[row.id].state].kind" :label="STATE[health[row.id].state].label"
                  :icon="STATE[health[row.id].state].icon" /></span>
              </template>
              <div class="breaker-pop">
                <p class="t"><PhShieldWarning :size="14" />熔断已触发 · 暂停路由</p>
                <p>原因：{{ health[row.id].reason ?? '错误率过高' }}</p>
                <p v-if="eta(health[row.id].openUntil)">预计恢复：<b class="num">{{ eta(health[row.id].openUntil) }}</b> 自动进入试探</p>
              </div>
            </el-popover>
            <StatusBadge v-else kind="ok" label="正常" />
            <div v-if="health[row.id].failureRate >= 0" class="sub num">错误率 {{ health[row.id].failureRate.toFixed(1) }}%</div>
          </template>
        </template>
      </el-table-column>
      <el-table-column label="启用" width="76">
        <template #default="{ row }">
          <el-switch :model-value="row.enabled" :aria-label="`启用 ${row.name}`" @change="(v: string | number | boolean) => toggle(row, Boolean(v))" />
        </template>
      </el-table-column>
      <el-table-column label="操作" width="220" align="right">
        <template #default="{ row }">
          <el-button v-if="health[row.id] && health[row.id].state !== 'CLOSED'" size="small" class="restore"
            @click="resetBreaker(row)">恢复</el-button>
          <el-button link type="primary" @click="openTest(row)">测试</el-button>
          <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
          <el-button link type="danger" @click="remove(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog append-to-body v-model="dialog" :title="editingId == null ? '新增渠道' : '编辑渠道'" width="700px">
      <el-form ref="formRef" :model="form" :rules="rules" label-width="88px" @submit.prevent>
        <el-form-item label="名称" prop="name"><el-input v-model="form.name" placeholder="比如 anthropic-官方" /></el-form-item>
        <el-form-item label="协议" required>
          <el-radio-group v-model="form.protocol" class="segmented">
            <el-radio-button value="openai">OpenAI</el-radio-button>
            <el-radio-button value="anthropic">Anthropic</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="Base URL" prop="baseUrl">
          <el-input v-model="form.baseUrl" class="mono-input" placeholder="https://api.openai.com（不带 /v1）" />
        </el-form-item>
        <el-form-item label="API Key" prop="apiKey">
          <el-input v-model="form.apiKey" type="password" show-password
            :placeholder="editingId == null ? '上游账号的 API Key' : '留空则保持原有密钥不变'">
            <template #prefix><PhLock :size="13" /></template>
          </el-input>
        </el-form-item>
        <el-form-item label="提供的模型" required :error="deploymentError">
          <div class="deployments">
            <div class="deploy-head"><span>对外模型（目录统一名）</span><span /><span>上游模型名（可选或手填）</span><span>操作</span></div>
            <div v-for="(d, i) in form.deployments" :key="i" class="deploy-row">
              <el-select v-model="d.model" filterable placeholder="选择对外模型" aria-label="对外模型" class="mono-input">
                <el-option v-for="m in lookups.models" :key="m" :value="m" :label="m" :disabled="m !== d.model && usedModels().has(m)" />
              </el-select>
              <PhArrowRight :size="13" class="arrow" />
              <el-select v-model="d.upstreamModel" filterable allow-create default-first-option clearable class="mono-input"
                :placeholder="d.model ? `和对外名相同（${d.model}）` : '先选对外模型'" aria-label="上游模型名">
                <el-option v-for="m in upstreamOptions" :key="m" :value="m" :label="m" />
              </el-select>
              <el-button link type="danger" :disabled="form.deployments.length === 1" @click="form.deployments.splice(i, 1)">移除</el-button>
            </div>
            <div class="deploy-actions">
              <el-button size="small" @click="form.deployments.push({ model: '', upstreamModel: '' })"><PhPlus :size="12" />添加一行</el-button>
              <el-button size="small" :loading="fetchingUpstream" @click="fetchUpstreamModels">
                <PhDownloadSimple v-if="!fetchingUpstream" :size="12" />{{ fetchingUpstream ? '拉取上游模型…' : '从上游拉取模型列表' }}
              </el-button>
              <span class="hint">目录未收录的模型请先在「模型」页添加</span>
            </div>
          </div>
        </el-form-item>
        <el-form-item label="路由策略">
          <div class="strategy">
            <span class="lbl">优先级</span><el-input-number v-model="form.priority" size="small" />
            <span class="lbl">权重</span><el-input-number v-model="form.weight" :min="1" size="small" />
            <span class="lbl push">启用渠道</span><el-switch v-model="form.enabled" />
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存配置</el-button>
      </template>
    </el-dialog>

    <el-dialog append-to-body :model-value="testing != null" width="540px" @close="testing = null">
      <template #header>
        <div class="test-title">
          <span class="el-dialog__title">测试渠道「{{ testing?.name }}」</span>
          <StatusBadge v-if="testing && health[testing.id] && health[testing.id].state !== 'CLOSED'"
            :kind="STATE[health[testing.id].state].kind" :label="STATE[health[testing.id].state].label" :icon="STATE[health[testing.id].state].icon" />
        </div>
      </template>
      <p class="desc">使用该渠道当前配置向上游发送一条 ping 请求，验证 Key 与网络连通性。测试不计费、不记入 Trace，也不影响熔断统计。</p>
      <div class="test-bar">
        <el-select v-model="testModel" class="mono-input" style="flex: 1">
          <el-option v-for="m in Object.keys(testing?.deployments ?? {})" :key="m" :value="m" :label="m" />
        </el-select>
        <el-button type="primary" :loading="testRunning" @click="runTest">
          <PhFlask v-if="!testRunning" :size="14" />{{ testRunning ? '正在测试连接…' : '开始测试' }}
        </el-button>
      </div>
      <div v-if="testResult" class="result" :class="testResult.ok ? 'ok' : 'bad'">
        <div class="result-head">
          <b><component :is="testResult.ok ? PhCheckCircle : PhXCircle" :size="15" />{{ testHeadline(testResult) }}</b>
          <span class="num">HTTP {{ testResult.status || '-' }} · {{ testResult.latencyMs }} ms</span>
        </div>
        <div class="meta">发送的上游模型名：<b class="mono">{{ testResult.upstreamModel }}</b></div>
        <pre class="mono">{{ testResult.message || '（空响应）' }}</pre>
      </div>
      <div v-if="testResult?.ok && testing && health[testing.id]?.state !== 'CLOSED'" class="restore-bar">
        <span><PhWarning :size="14" />该渠道目前仍在熔断状态，测试已通过可立即恢复路由</span>
        <el-button size="small" class="restore" @click="resetAfterTest">现在恢复</el-button>
      </div>
      <template #footer><el-button @click="testing = null">关闭</el-button></template>
    </el-dialog>
  </section>
</template>

<style scoped>
.proto { display: inline-block; font-size: 11px; font-weight: 600; padding: 2px 7px; border-radius: var(--r-sm); border: 1px solid; }
.proto.openai { color: var(--accent); background: var(--accent-soft); border-color: var(--accent-border); }
.proto.anthropic { color: var(--warn-text); background: var(--warn-bg); border-color: var(--warn-border); }
.url { color: var(--text-secondary); font-size: 12px; }
.chips { display: flex; flex-wrap: wrap; gap: 4px; }
.chip {
  display: inline-flex; align-items: center; gap: 4px; font-size: 11.5px; padding: 2px 7px; border-radius: var(--r-sm);
  background: var(--surface-recessed); border: 1px solid var(--border-subtle); color: var(--text-primary);
}
.chip svg { color: var(--text-tertiary); }
.sub { font-size: 11px; color: var(--text-tertiary); margin-top: 4px; }
.restore {
  --el-button-bg-color: var(--warn-bg) !important; --el-button-border-color: var(--warn-border) !important;
  --el-button-text-color: var(--warn-text) !important; --el-button-hover-bg-color: var(--warn-bg) !important;
  --el-button-hover-text-color: var(--warn-text) !important; --el-button-hover-border-color: var(--warn-solid) !important;
  margin-right: 10px;
}
.breaker-pop p { margin: 0 0 4px; font-size: 12px; color: var(--text-secondary); line-height: 1.5; }
.breaker-pop .t { display: flex; align-items: center; gap: 6px; font-weight: 600; color: var(--err-text); margin-bottom: 6px; }

.deployments { width: 100%; padding: 10px 12px; border-radius: var(--r-lg); background: var(--surface-recessed); border: 1px solid var(--border-subtle); box-sizing: border-box; }
.deploy-head, .deploy-row { display: grid; grid-template-columns: 1fr 16px 1.25fr 40px; gap: 8px; align-items: center; }
.deploy-head { font-size: 11.5px; color: var(--text-tertiary); margin-bottom: 6px; line-height: 1.4; }
.deploy-row { margin-bottom: 8px; }
.arrow { color: var(--text-tertiary); }
.deploy-actions { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
.deploy-actions .el-button + .el-button { margin-left: 0; }
.deploy-actions .hint { margin-left: auto; font-size: 11.5px; color: var(--text-tertiary); }
.strategy { display: flex; align-items: center; gap: 10px; width: 100%; }
.strategy .lbl { font-size: 12.5px; color: var(--text-secondary); }
.strategy .push { margin-left: auto; }
.mono-input :deep(.el-input__inner), .mono-input :deep(.el-select__selected-item), :deep(.mono-input .el-input__inner) { font-family: var(--font-mono); }

.test-title { display: flex; align-items: center; gap: 8px; }
.desc { margin: 0 0 14px; font-size: 12.5px; color: var(--text-secondary); line-height: 1.6; }
.test-bar { display: flex; gap: 10px; margin-bottom: 14px; }
.result { border-radius: var(--r-lg); padding: 12px 14px; border: 1px solid; }
.result.ok { background: var(--ok-bg); border-color: var(--ok-border); }
.result.bad { background: var(--err-bg); border-color: var(--err-border); }
.result-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px; }
.result-head b { display: inline-flex; align-items: center; gap: 6px; font-size: 13px; }
.result.ok .result-head b, .result.ok .result-head .num { color: var(--ok-text); }
.result.bad .result-head b, .result.bad .result-head .num { color: var(--err-text); }
.result-head .num { font-size: 12px; font-weight: 600; }
.meta { font-size: 12px; color: var(--text-secondary); margin-bottom: 8px; }
.result pre { margin: 0; padding: 10px 12px; border-radius: var(--r-md); background: var(--surface-input); font-size: 12px;
  white-space: pre-wrap; word-break: break-all; max-height: 150px; overflow: auto; color: var(--text-primary); }
.restore-bar { display: flex; align-items: center; justify-content: space-between; gap: 10px; margin-top: 12px; padding: 10px 12px;
  border-radius: var(--r-lg); background: var(--warn-bg); border: 1px solid var(--warn-border); font-size: 12.5px; color: var(--warn-text); }
.restore-bar span { display: inline-flex; align-items: center; gap: 6px; }
.restore-bar .restore { margin-right: 0; }
</style>
