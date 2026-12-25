<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import type { FormInstance, FormRules } from 'element-plus'
import { PhBell, PhInfo, PhPaperPlaneTilt, PhPlus, PhShieldCheck } from '@phosphor-icons/vue'
import {
  api,
  fmtAgo,
  fmtDurationHuman,
  fmtTime,
  fmtUsd,
  type AlertEventCode,
  type AlertProvider,
  type AlertTestResult,
  type AlertWebhook,
  type AlertWebhookUpsert,
} from '../api'
import { confirmDanger, toast } from '../notify'
import StatusBadge from '../components/StatusBadge.vue'
import { useUnsavedGuard } from '../composables/useUnsavedGuard'
import { useLoad } from '../composables/useLoad'
import LoadError from '../components/LoadError.vue'
import TableSkeleton from '../components/TableSkeleton.vue'
import EmptyState from '../components/EmptyState.vue'
import DurationInput from '../components/DurationInput.vue'

const PROVIDERS: readonly { value: AlertProvider; label: string; placeholder: string; secretHint: string }[] = [
  {
    value: 'feishu',
    label: '飞书机器人',
    placeholder: 'https://open.feishu.cn/open-apis/bot/v2/hook/...',
    secretHint: '可选：飞书自定义机器人「签名校验」密钥，系统自动计算 timestamp + sign',
  },
  {
    value: 'wecom',
    label: '企业微信',
    placeholder: 'https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=...',
    secretHint: '企业微信群机器人通常无需签名密钥，留空即可',
  },
  {
    value: 'slack',
    label: 'Slack',
    placeholder: 'https://hooks.slack.com/services/...',
    secretHint: 'Slack Incoming Webhook 通常无需签名密钥，留空即可',
  },
  {
    value: 'discord',
    label: 'Discord',
    placeholder: 'https://discord.com/api/webhooks/...',
    secretHint: 'Discord Webhook 通常无需签名密钥，留空即可',
  },
  {
    value: 'generic',
    label: '自定义 Webhook',
    placeholder: 'https://hooks.example.com/llm-gateway/alerts',
    secretHint: '可选：填写后请求头自动附加 X-Gateway-Signature: sha256=<HMAC>',
  },
]

const EVENT_OPTIONS: readonly { code: AlertEventCode; label: string; desc: string }[] = [
  { code: 'channel_tripped', label: '渠道熔断', desc: '上游故障触发渠道熔断时推送' },
  { code: 'channel_recovered', label: '渠道恢复', desc: '半开试探成功或手动恢复健康时推送' },
  { code: 'channel_degraded', label: '慢渠道降权', desc: 'P90 首字耗时超阈值自动降权时推送' },
  { code: 'key_budget_warning', label: 'Key 预算预警', desc: 'API Key 周期花费达到预算 80% 时推送' },
  { code: 'key_budget_exceeded', label: 'Key 预算用尽', desc: 'API Key 预算耗尽触发降级或 402 时推送' },
  { code: 'user_low_balance', label: '用户余额偏低', desc: '结算后用户余额低于设定阈值时推送' },
]

const ALL_EVENTS: AlertEventCode[] = EVENT_OPTIONS.map((e) => e.code)

const rows = ref<AlertWebhook[]>([])
const testingId = ref<number | null>(null)

const dialog = ref(false)
const saving = ref(false)
const editingId = ref<number | null>(null)
const editingHasSecret = ref(false)
const formRef = ref<FormInstance>()

function blankForm() {
  return {
    name: '',
    provider: 'feishu' as AlertProvider,
    url: '',
    secret: '',
    clearSecret: false,
    events: ['channel_tripped', 'channel_degraded', 'key_budget_exceeded', 'user_low_balance'] as AlertEventCode[],
    lowBalanceThreshold: 5,
    cooldownSeconds: 300,
    enabled: true,
  }
}

const form = ref(blankForm())
const currentProvider = computed(() => PROVIDERS.find((p) => p.value === form.value.provider) ?? PROVIDERS[0])

const rules: FormRules = {
  name: [{ required: true, message: '请填写告警通道名称', trigger: 'blur' }],
  url: [{
    required: true,
    validator: (_: unknown, v: string, cb: (e?: Error) => void) => {
      const s = (v ?? '').trim()
      if (!s) return cb(new Error('请填写 Webhook URL'))
      if (!/^https?:\/\/\S+$/i.test(s)) return cb(new Error('必须是合法的 HTTP 或 HTTPS 地址'))
      cb()
    },
    trigger: 'blur',
  }],
  events: [{
    validator: (_: unknown, v: AlertEventCode[], cb: (e?: Error) => void) =>
      (v && v.length > 0 ? cb() : cb(new Error('请至少勾选一种需要推送的事件'))),
    trigger: 'change',
  }],
}

const providerLabel = (p: AlertProvider) => PROVIDERS.find((x) => x.value === p)?.label ?? p
const eventLabel = (c: AlertEventCode) => EVENT_OPTIONS.find((x) => x.code === c)?.label ?? c

const { loading, loadError, load } = useLoad(async () => {
  rows.value = await api<AlertWebhook[]>('GET', '/alerts/webhooks')
}, () => rows.value.length > 0)

onMounted(load)
const { beforeClose } = useUnsavedGuard(() => dialog.value, () => form.value)

function openCreate() {
  editingId.value = null
  editingHasSecret.value = false
  form.value = blankForm()
  dialog.value = true
  formRef.value?.clearValidate()
}

function openEdit(row: AlertWebhook) {
  editingId.value = row.id
  editingHasSecret.value = row.hasSecret
  form.value = {
    name: row.name,
    provider: row.provider,
    url: row.url,
    secret: '',
    clearSecret: false,
    events: [...row.events],
    lowBalanceThreshold: Number(row.lowBalanceThreshold ?? 5),
    cooldownSeconds: row.cooldownSeconds,
    enabled: row.enabled,
  }
  dialog.value = true
  formRef.value?.clearValidate()
}

async function save() {
  if (!(await formRef.value?.validate().catch(() => false))) return
  const f = form.value
  const payload: AlertWebhookUpsert = {
    name: f.name.trim(),
    provider: f.provider,
    url: f.url.trim(),
    secret: f.clearSecret ? null : (f.secret.trim() || null),
    clearSecret: f.clearSecret,
    events: f.events,
    lowBalanceThreshold: f.lowBalanceThreshold,
    cooldownSeconds: f.cooldownSeconds,
    enabled: f.enabled,
  }
  saving.value = true
  try {
    if (editingId.value == null) {
      await api('POST', '/alerts/webhooks', payload)
      toast.success(`告警通道「${payload.name}」已创建`)
    } else {
      await api('PUT', `/alerts/webhooks/${editingId.value}`, payload)
      toast.success(`告警通道「${payload.name}」已保存`)
    }
    dialog.value = false
    await load()
  } finally {
    saving.value = false
  }
}

async function toggleEnabled(row: AlertWebhook, enabled: boolean) {
  await api('PUT', `/alerts/webhooks/${row.id}`, {
    name: row.name,
    provider: row.provider,
    url: row.url,
    events: row.events,
    lowBalanceThreshold: Number(row.lowBalanceThreshold),
    cooldownSeconds: row.cooldownSeconds,
    enabled,
  })
  row.enabled = enabled
  toast.success(`通道「${row.name}」已${enabled ? '启用' : '停用'}`)
}

async function sendTest(row: AlertWebhook) {
  testingId.value = row.id
  try {
    const res = await api<AlertTestResult>('POST', `/alerts/webhooks/${row.id}/test`, {})
    if (res.ok) {
      toast.success(`测试推送成功（HTTP ${res.statusCode} · ${res.latencyMs} ms）`)
    } else {
      toast.error(`测试推送失败：${res.message}`)
    }
    await load()
  } finally {
    testingId.value = null
  }
}

async function remove(row: AlertWebhook) {
  await confirmDanger(`删除告警通道「${row.name}」？`, '删除后将不再向该 Webhook 推送任何事件通知。', '删除')
  await api('DELETE', `/alerts/webhooks/${row.id}`)
  toast.success(`已删除告警通道「${row.name}」`)
  await load()
}

const enabledCount = computed(() => rows.value.filter((r) => r.enabled).length)
const rowClass = ({ row }: { row: AlertWebhook }) => (row.enabled ? '' : 'is-off')
</script>

<template>
  <section class="panel">
    <Teleport to="#page-actions" defer>
      <el-button type="primary" @click="openCreate"><PhPlus :size="15" weight="bold" />新增告警通道</el-button>
    </Teleport>

    <div class="panel-toolbar">
      <div class="toolbar-title">
        <h2>Webhook 告警通道</h2>
        <span class="toolbar-count num">共 {{ rows.length }} 个 · 启用 {{ enabledCount }} 个</span>
      </div>
    </div>

    <div class="info-strip">
      <PhInfo :size="14" />所有告警通过虚拟线程异步投递，绝不阻塞模型转发；内置按「通道 × 事件 × 目标」冷却去重，防止上游抖动期间群消息刷屏。
    </div>

    <TableSkeleton v-if="loading && !rows.length" :cols="6" :rows="3" />
    <LoadError v-else-if="loadError" what="告警通道" :message="loadError" :loading="loading" @retry="load" />
    <EmptyState
      v-else-if="!rows.length"
      title="还没有配置告警通知"
      description="绑定一个飞书、企业微信、Slack、Discord 或自定义 Webhook，渠道熔断、慢响应降权、Key 预算告警与余额不足将第一时间通知到群。"
    >
      <el-button type="primary" @click="openCreate"><PhBell :size="14" />新增告警通道</el-button>
    </EmptyState>

    <el-table v-else :data="rows" border :fit="true" :row-class-name="rowClass">
      <el-table-column label="启用" width="78">
        <template #default="{ row }: { row: AlertWebhook }">
          <el-switch :model-value="row.enabled" :aria-label="`启用 ${row.name}`"
            @change="(v: string | number | boolean) => toggleEnabled(row, Boolean(v))" />
        </template>
      </el-table-column>

      <el-table-column label="通道名称" min-width="190">
        <template #default="{ row }: { row: AlertWebhook }">
          <div class="name-cell">
            <span class="primary-cell">{{ row.name }}</span>
            <span class="url-sub mono" :title="row.url">{{ row.url }}</span>
          </div>
        </template>
      </el-table-column>

      <el-table-column label="类型" width="120">
        <template #default="{ row }: { row: AlertWebhook }">
          <div class="provider-col">
            <span class="provider-pill">{{ providerLabel(row.provider) }}</span>
            <span v-if="row.hasSecret" class="sec-tag" title="已配置加密签名密钥"><PhShieldCheck :size="12" />已签名</span>
          </div>
        </template>
      </el-table-column>

      <el-table-column label="订阅事件" min-width="240">
        <template #default="{ row }: { row: AlertWebhook }">
          <div class="event-chips">
            <span v-for="ev in row.events" :key="ev" class="ev-chip">{{ eventLabel(ev) }}</span>
          </div>
        </template>
      </el-table-column>

      <el-table-column label="阈值与冷却" width="160">
        <template #default="{ row }: { row: AlertWebhook }">
          <div class="meta-col num">
            <span>冷却 {{ row.cooldownSeconds === 0 ? '不限' : fmtDurationHuman(row.cooldownSeconds) }}</span>
            <small v-if="row.events.includes('user_low_balance')">低余额 &le; {{ fmtUsd(row.lowBalanceThreshold) }}</small>
          </div>
        </template>
      </el-table-column>

      <el-table-column label="最近投递" width="136">
        <template #default="{ row }: { row: AlertWebhook }">
          <template v-if="row.lastTriggeredAt">
            <el-tooltip :content="row.lastError ? `${fmtTime(row.lastTriggeredAt)} · ${row.lastError}` : fmtTime(row.lastTriggeredAt)">
              <div class="delivery-cell">
                <StatusBadge :kind="row.lastError ? 'err' : 'ok'" :label="row.lastError ? (row.lastStatus ? `HTTP ${row.lastStatus}` : '失败') : `HTTP ${row.lastStatus ?? 200}`" />
                <small class="num">{{ fmtAgo(row.lastTriggeredAt) }}</small>
              </div>
            </el-tooltip>
          </template>
          <span v-else class="muted">尚未触发</span>
        </template>
      </el-table-column>

      <el-table-column label="操作" width="206" align="right" header-align="right" fixed="right">
        <template #default="{ row }: { row: AlertWebhook }">
          <div class="table-ops">
            <button type="button" class="op-btn primary" :disabled="testingId === row.id" @click="sendTest(row)">
              {{ testingId === row.id ? '发送中…' : '发测试' }}
            </button>
            <button type="button" class="op-btn" @click="openEdit(row)">编辑</button>
            <button type="button" class="op-btn danger" @click="remove(row)">删除</button>
          </div>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog append-to-body v-model="dialog" :before-close="beforeClose" :title="editingId == null ? '新增告警通道' : '编辑告警通道'" width="590px">
      <el-form id="alert-form" ref="formRef" :model="form" :rules="rules" label-width="112px" @submit.prevent="save">
        <el-form-item label="通道名称" prop="name">
          <el-input v-model="form.name" placeholder="例如：运维飞书值班群 / Slack #ai-ops" />
        </el-form-item>
        <el-form-item label="通道类型" prop="provider">
          <el-select v-model="form.provider" style="width: 100%">
            <el-option v-for="p in PROVIDERS" :key="p.value" :value="p.value" :label="p.label" />
          </el-select>
        </el-form-item>
        <el-form-item label="Webhook 地址" prop="url">
          <el-input v-model="form.url" class="mono-input" :placeholder="currentProvider.placeholder" />
        </el-form-item>
        <el-form-item label="签名密钥">
          <el-input v-model="form.secret" type="password" show-password
            :disabled="form.clearSecret"
            :placeholder="editingHasSecret ? '已保存加密密钥，留空保持不变' : '可选，留空表示不启用签名'" />
          <div class="secret-foot">
            <span class="form-hint">{{ currentProvider.secretHint }}</span>
            <el-checkbox v-if="editingHasSecret" v-model="form.clearSecret" size="small">清空已有密钥</el-checkbox>
          </div>
        </el-form-item>
        <el-form-item label="订阅事件" prop="events">
          <div class="ev-select-all">
            <el-button link type="primary" size="small" @click="form.events = [...ALL_EVENTS]">全选</el-button>
          </div>
          <el-checkbox-group v-model="form.events" class="ev-grid">
            <el-checkbox v-for="ev in EVENT_OPTIONS" :key="ev.code" :value="ev.code">
              <span class="ev-opt-title">{{ ev.label }}</span>
            </el-checkbox>
          </el-checkbox-group>
        </el-form-item>
        <el-form-item v-if="form.events.includes('user_low_balance')" label="低余额阈值">
          <el-input-number v-model="form.lowBalanceThreshold" :min="0" :precision="2" :step="5" />
          <span class="switch-text">USD（余额降至此值及以下时告警）</span>
        </el-form-item>
        <el-form-item label="防刷屏冷却">
          <DurationInput v-model="form.cooldownSeconds" aria-label="冷却时长" />
          <span class="switch-text">同一目标同事件在冷却期内不重复发送</span>
        </el-form-item>
        <el-form-item label="状态">
          <el-switch v-model="form.enabled" />
          <span class="switch-text">{{ form.enabled ? '已启用，实时接收告警推送' : '已停用' }}</span>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" :loading="saving" native-type="submit" form="alert-form">
          <PhPaperPlaneTilt v-if="!saving" :size="14" />保存通道
        </el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.name-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}
.primary-cell {
  font-size: 14px;
  font-weight: 500;
  color: var(--text-primary);
}
.url-sub {
  font-size: 12px;
  color: var(--text-tertiary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.provider-col {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 4px;
}
.provider-pill {
  font-size: 12px;
  font-weight: 500;
  padding: 2px 8px;
  border-radius: var(--r-sm);
  color: var(--text-primary);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
}
.sec-tag {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  font-size: 11px;
  color: var(--ok-text);
}
.event-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}
.ev-chip {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: var(--r-xs);
  color: var(--text-secondary);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
}
.meta-col {
  display: flex;
  flex-direction: column;
  gap: 2px;
  font-size: 12px;
  color: var(--text-secondary);
}
.meta-col small {
  font-size: 11px;
  color: var(--text-tertiary);
}
.delivery-cell {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 3px;
}
.delivery-cell small {
  font-size: 11px;
  color: var(--text-tertiary);
}
.secret-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  width: 100%;
  margin-top: 4px;
}
.ev-select-all {
  width: 100%;
  margin-bottom: 2px;
}
.ev-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 4px 12px;
  width: 100%;
}
.ev-opt-title {
  font-size: 13px;
}
.switch-text {
  margin-left: 10px;
  font-size: 13px;
  color: var(--text-secondary);
}
</style>
