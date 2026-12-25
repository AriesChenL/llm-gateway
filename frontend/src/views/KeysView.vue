<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { FormInstance, FormRules } from 'element-plus'
import {
  PhArrowRight, PhCopy, PhPlus, PhMagnifyingGlass, PhCheckCircle, PhShieldWarning, } from '@phosphor-icons/vue'
import { api, copyText, fmtAgo, fmtInt, fmtTime, fmtUsd, type BudgetPeriod } from '../api'
import { toast, confirmAction } from '../notify'
import { useLookups } from '../lookups'
import { useClientSort } from '../composables/useClientSort'
import { useClientPagination } from '../composables/useClientPagination'
import { useResizableColumns } from '../composables/useResizableColumns'
import StatusBadge, { type BadgeKind } from '../components/StatusBadge.vue'
import Money from '../components/Money.vue'
import { useUnsavedGuard } from '../composables/useUnsavedGuard'
import { useLoad } from '../composables/useLoad'
import LoadError from '../components/LoadError.vue'
import SegmentedControl from '../components/SegmentedControl.vue'
import TableSkeleton from '../components/TableSkeleton.vue'
import EmptyState from '../components/EmptyState.vue'
import AppPagination from '../components/AppPagination.vue'
import CodeBlock from '../components/CodeBlock.vue'
import {
  buildQuickKeySnippet,
  getDefaultGatewayBaseUrl,
  pickDefaultModel,
  type QuickKeySnippetId,
} from '../utils/guideSnippets'

interface KeyRow {
  id: number; name: string | null; keyPrefix: string; keySuffix?: string | null; enabled: boolean
  rpmLimit: number | null; tpmLimit: number | null
  budgetUsd: number | null; budgetPeriod: BudgetPeriod | null; budgetFallbackModel: string | null
  allowedModels: string[]; expiresAt: string | null; createdAt: string
  userId: number; userName: string; lastUsedAt: string | null; requests24h: number; cost24h: number
  periodCost: number | null
}

/** 预算按 UTC 零点重置，显示成浏览器所在时区的时间 */
const resetClock = new Date(Date.UTC(2026, 0, 5)).toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit', hour12: false })
const resetWeekday = new Date(Date.UTC(2026, 0, 5)).toLocaleDateString('zh-CN', { weekday: 'short' })

const BUDGET_PERIODS: readonly { value: BudgetPeriod; label: string; short: string }[] = [
  { value: 'daily', label: `每日（${resetClock} 重置）`, short: '今日' },
  { value: 'weekly', label: `每周（${resetWeekday} ${resetClock} 重置）`, short: '本周' },
  { value: 'monthly', label: `每月（UTC 1 号零点，本地 ${resetClock} 重置）`, short: '本月' },
  { value: 'total', label: '累计总预算（不重置）', short: '累计' },
]

function periodLabel(p: BudgetPeriod | null | undefined): string {
  return BUDGET_PERIODS.find((x) => x.value === (p ?? 'monthly'))?.short ?? '本月'
}

function isExpired(k: KeyRow): boolean {
  return !!k.expiresAt && new Date(k.expiresAt).getTime() <= Date.now()
}

function budgetRatio(k: KeyRow): number {
  if (!k.budgetUsd || k.budgetUsd <= 0) return 0
  return Math.min(100, Math.round((Number(k.periodCost ?? 0) / Number(k.budgetUsd)) * 100))
}

function fmtTpm(v: number): string {
  if (v >= 1_000_000) return `${(v / 1_000_000).toFixed(v % 1_000_000 === 0 ? 0 : 1)}M`
  if (v >= 1_000) return `${(v / 1_000).toFixed(v % 1_000 === 0 ? 0 : 1)}k`
  return String(v)
}

const route = useRoute()
const router = useRouter()
const { lookups, ensure, refresh, userName } = useLookups()
const rows = ref<KeyRow[]>([])
const search = ref('')
const userId = ref(typeof route.query.userId === 'string' ? route.query.userId : '')
const { sorted, onSortChange } = useClientSort(rows, {
  name: (k) => k.name, userName: (k) => k.userName, lastUsedAt: (k) => k.lastUsedAt, cost24h: (k) => Number(k.cost24h),
})
const { page, pageSize, total, pagedRows, resetPage, pageSizes } = useClientPagination(sorted)
const { colWidth, headerCellClass, onHeaderMouseMove, onHeaderMouseDown, onHeaderDragend, onHeaderDblClick } = useResizableColumns('keys')

const dialog = ref(false)
const saving = ref(false)
const editingId = ref<number | null>(null)
const formRef = ref<FormInstance>()
const form = ref({
  userId: '',
  name: '',
  limited: false,
  rpmLimit: 60,
  tpmLimited: false,
  tpmLimit: 100000,
  budgetEnabled: false,
  budgetUsd: 10,
  budgetPeriod: 'monthly' as BudgetPeriod,
  budgetFallbackModel: '',
  allowedModels: [] as string[],
  expiresAt: null as Date | null,
})
const created = ref<{ key: string; userId: string; name: string; rpmLimit: number | null } | null>(null)
function copyCreatedKey() {
  if (created.value) copyText(created.value.key, '已复制')
}
const quickTab = ref<QuickKeySnippetId>('curl')
const QUICK_TABS: readonly { id: QuickKeySnippetId; label: string }[] = [
  { id: 'curl', label: 'curl' },
  { id: 'claude_code', label: 'Claude Code' },
  { id: 'codex_cli', label: 'Codex CLI' },
  { id: 'openai_sdk', label: 'OpenAI SDK' },
]
const defaultGatewayUrl = getDefaultGatewayBaseUrl()

const quickSnippet = computed(() => {
  if (!created.value) return null
  const prefer = quickTab.value === 'claude_code' ? 'anthropic' : 'openai'
  return buildQuickKeySnippet(quickTab.value, {
    baseUrl: defaultGatewayUrl,
    model: pickDefaultModel(lookups.models, prefer),
    apiKey: created.value.key,
  })
})

function openGuideFromCreated() {
  created.value = null
  router.push('/guide')
}

const rules: FormRules = {
  userId: [{ required: true, message: '请选择属于哪个用户', trigger: 'change' }],
  rpmLimit: [{ validator: (_: unknown, v: number, cb: (e?: Error) => void) =>
    (!form.value.limited || (Number.isInteger(v) && v > 0) ? cb() : cb(new Error('请输入大于 0 的整数，或关闭限流开关设为「不限」'))), trigger: 'blur' }],
  tpmLimit: [{ validator: (_: unknown, v: number, cb: (e?: Error) => void) =>
    (!form.value.tpmLimited || (Number.isInteger(v) && v > 0) ? cb() : cb(new Error('请输入大于 0 的整数'))), trigger: 'blur' }],
  budgetUsd: [{ validator: (_: unknown, v: number, cb: (e?: Error) => void) =>
    (!form.value.budgetEnabled || (Number.isFinite(v) && v > 0) ? cb() : cb(new Error('请输入大于 0 的美元金额'))), trigger: 'blur' }],
}

const { loading, loadError, loaded, load } = useLoad(async () => {
  const q = new URLSearchParams()
  if (userId.value) q.set('userId', userId.value)
  if (search.value.trim()) q.set('q', search.value.trim())
  const [list] = await Promise.all([api<KeyRow[]>('GET', `/keys?${q}`), ensure()])
  return () => { rows.value = list }
}, () => rows.value.length > 0)

let searchTimer: ReturnType<typeof setTimeout> | undefined
watch(search, () => {
  clearTimeout(searchTimer)
  searchTimer = setTimeout(onSearch, 300)
})

function onSearch() {
  resetPage()
  load()
}

function onUserChange() {
  resetPage()
  router.replace({ query: userId.value ? { userId: userId.value } : {} })
  load()
}

const { beforeClose } = useUnsavedGuard(() => dialog.value, () => form.value)

function openCreate() {
  editingId.value = null
  form.value = {
    userId: userId.value || (lookups.users[0] ? String(lookups.users[0].id) : ''),
    name: '',
    limited: false,
    rpmLimit: 60,
    tpmLimited: false,
    tpmLimit: 100000,
    budgetEnabled: false,
    budgetUsd: 10,
    budgetPeriod: 'monthly',
    budgetFallbackModel: '',
    allowedModels: [],
    expiresAt: null,
  }
  dialog.value = true
  formRef.value?.clearValidate()
}

function openEdit(k: KeyRow) {
  editingId.value = k.id
  form.value = {
    userId: String(k.userId),
    name: k.name ?? '',
    limited: k.rpmLimit != null,
    rpmLimit: k.rpmLimit ?? 60,
    tpmLimited: k.tpmLimit != null,
    tpmLimit: k.tpmLimit ?? 100000,
    budgetEnabled: k.budgetUsd != null,
    budgetUsd: k.budgetUsd != null ? Number(k.budgetUsd) : 10,
    budgetPeriod: (k.budgetPeriod ?? 'monthly') as BudgetPeriod,
    budgetFallbackModel: k.budgetFallbackModel ?? '',
    allowedModels: [...(k.allowedModels ?? [])],
    expiresAt: k.expiresAt ? new Date(k.expiresAt) : null,
  }
  dialog.value = true
  formRef.value?.clearValidate()
}

async function save() {
  if (!(await formRef.value?.validate().catch(() => false))) return
  const f = form.value
  const body = {
    name: f.name.trim() || null,
    rpmLimit: f.limited ? f.rpmLimit : null,
    tpmLimit: f.tpmLimited ? f.tpmLimit : null,
    budgetUsd: f.budgetEnabled ? f.budgetUsd : null,
    budgetPeriod: f.budgetEnabled ? f.budgetPeriod : null,
    budgetFallbackModel: f.budgetEnabled && f.budgetFallbackModel ? f.budgetFallbackModel : null,
    allowedModels: f.allowedModels,
    expiresAt: f.expiresAt ? f.expiresAt.toISOString() : null,
  }
  saving.value = true
  try {
    if (editingId.value == null) {
      const res = await api<{ key: string }>('POST', `/users/${f.userId}/keys`, body)
      quickTab.value = 'curl'
      created.value = { key: res.key, userId: f.userId, name: body.name ?? '', rpmLimit: body.rpmLimit }
    } else {
      await api('PUT', `/keys/${editingId.value}`, body)
      toast.success('已保存，立即生效')
    }
    dialog.value = false
    await Promise.all([load(), refresh()])
  } finally {
    saving.value = false
  }
}

async function disable(k: KeyRow) {
  await confirmAction(`停用API Key ${k.keyPrefix}…？`, '停用后，使用它的请求会立即被拒绝。之后可以重新启用。', '停用')
  await api('DELETE', `/keys/${k.id}`)
  toast.success(`API Key ${k.keyPrefix}… 已停用`)
  await load()
}

async function enable(k: KeyRow) {
  await api('PUT', `/keys/${k.id}`, {
    name: k.name,
    rpmLimit: k.rpmLimit,
    tpmLimit: k.tpmLimit,
    budgetUsd: k.budgetUsd,
    budgetPeriod: k.budgetPeriod,
    budgetFallbackModel: k.budgetFallbackModel,
    allowedModels: k.allowedModels,
    expiresAt: k.expiresAt,
    enabled: true,
  })
  toast.success(`API Key ${k.keyPrefix}… 已重新启用`)
  await load()
}

const viewTraces = (k: KeyRow) => router.push({ path: '/logs', query: { apiKeyId: String(k.id), range: '7d' } })

onMounted(async () => {
  await load()
  if (route.query.action === 'new') {
    router.replace({ query: { ...route.query, action: undefined } })
    openCreate()
  }
})

watch(() => route.query.action, (action) => {
  if (action === 'new') {
    router.replace({ query: { ...route.query, action: undefined } })
    openCreate()
  }
})

function keyStatus(k: KeyRow): { kind: BadgeKind; label: string } {
  if (!k.enabled) return { kind: 'neutral', label: '已停用' }
  if (isExpired(k)) return { kind: 'err', label: '已过期' }
  if (k.budgetUsd != null && budgetRatio(k) >= 100) {
    return k.budgetFallbackModel ? { kind: 'warn', label: '预算用完，已降级' } : { kind: 'err', label: '预算已用完' }
  }
  return { kind: 'ok', label: '正常' }
}

const enabledCount = computed(() => rows.value.filter((k) => k.enabled).length)
const rowClass = ({ row }: { row: KeyRow }) => (row.enabled ? '' : 'is-off')
</script>

<template>
  <section class="panel">
    <Teleport to="#page-actions" defer>
      <el-button v-if="rows.length || !loaded" type="primary" @click="openCreate"><PhPlus :size="15" weight="bold" />新建 API Key</el-button>
    </Teleport>

    <div class="panel-toolbar">
      <div class="toolbar-title">
        <span class="toolbar-count num">共 {{ rows.length }} 个 · 启用 {{ enabledCount }} 个</span>
      </div>
      <div class="toolbar-right">
        <el-select v-model="userId" placeholder="全部用户" aria-label="按用户筛选" clearable filterable class="w-user" :class="{ 'filter-active': userId }" @change="onUserChange">
          <el-option v-for="u in lookups.users" :key="u.id" :value="String(u.id)" :label="u.name" />
        </el-select>
        <el-input v-model="search" placeholder="搜索备注、开头几位或用户…" clearable class="w-search">
          <template #prefix><PhMagnifyingGlass :size="14" /></template>
        </el-input>
      </div>
    </div>

    <TableSkeleton v-if="loading && !rows.length" :cols="7" :rows="4" />
    <LoadError v-else-if="loadError" what="API Key " :message="loadError" :loading="loading" @retry="load" />
    <EmptyState v-else-if="!rows.length && (search.trim() || userId)" title="没有匹配的 API Key" description="换个关键词，或重置筛选后再试。">
      <el-button @click="search = ''; userId = ''; onUserChange()">重置筛选</el-button>
    </EmptyState>
    <EmptyState v-else-if="!rows.length" title="还没有 API Key" description="调用方用它访问网关，可以单独设置上限。">
      <el-button type="primary" @click="openCreate"><PhPlus :size="14" />新建 API Key</el-button>
    </EmptyState>
    <el-table v-else :data="pagedRows" border :fit="true" :row-class-name="rowClass"
      :header-cell-class-name="headerCellClass" @mousemove="onHeaderMouseMove" @mousedown.capture="onHeaderMouseDown"
      @sort-change="onSortChange" @header-dragend="onHeaderDragend" @dblclick="onHeaderDblClick">
      <el-table-column column-key="enabled" label="启用" :width="colWidth('enabled')" min-width="74">
        <template #default="{ row }">
          <el-switch :model-value="row.enabled" :aria-label="`启用 ${row.name || row.keyPrefix}`" @change="row.enabled ? disable(row) : enable(row)" />
        </template>
      </el-table-column>
      <el-table-column column-key="prefix" label="API Key" :width="colWidth('prefix')" min-width="180">
        <template #default="{ row }">
          <span class="prefix mono" :title="row.keySuffix ? `${row.keyPrefix}••••••••${row.keySuffix}` : `${row.keyPrefix}••••••••（只在创建时显示完整内容）`">
            <span>{{ row.keyPrefix }}</span><span class="mask">••••••••</span><span v-if="row.keySuffix">{{ row.keySuffix }}</span>
          </span>
        </template>
      </el-table-column>
      <el-table-column column-key="name" prop="name" sortable="custom" label="备注" :width="colWidth('name')" min-width="120" show-overflow-tooltip>
        <template #default="{ row }"><span class="primary-cell cell-ellipsis">{{ row.name || '-' }}</span></template>
      </el-table-column>
      <el-table-column column-key="userName" prop="userName" sortable="custom" label="用户" :width="colWidth('userName')" min-width="104" show-overflow-tooltip>
        <template #default="{ row }"><span class="cell-ellipsis">{{ row.userName }}</span></template>
      </el-table-column>
      <el-table-column column-key="rpmLimit" label="限流 / 预算 / 白名单" :width="colWidth('rpmLimit')" min-width="180">
        <template #default="{ row }">
          <div class="gov-cell">
            <div class="gov-tags">
              <span v-if="row.rpmLimit != null" class="gov-tag num">{{ row.rpmLimit }} RPM</span>
              <span v-if="row.tpmLimit != null" class="gov-tag num">{{ fmtTpm(row.tpmLimit) }} TPM</span>
              <el-tooltip v-if="row.allowedModels?.length" :content="`仅允许访问：${row.allowedModels.join(', ')}`">
                <span class="gov-tag accent">限 {{ row.allowedModels.length }} 模型</span>
              </el-tooltip>
              <span v-if="row.rpmLimit == null && row.tpmLimit == null && !row.allowedModels?.length && row.budgetUsd == null" class="muted">不限</span>
            </div>
            <div v-if="row.budgetUsd != null" class="budget-mini">
              <div class="budget-line num">
                <span>{{ periodLabel(row.budgetPeriod) }} ${{ Number(row.periodCost ?? 0).toFixed(2) }} / {{ fmtUsd(row.budgetUsd) }}</span>
                <span v-if="row.budgetFallbackModel" class="fb-mini mono" :title="`预算用尽自动降级到 ${row.budgetFallbackModel}`">→ {{ row.budgetFallbackModel }}</span>
              </div>
              <div class="budget-track">
                <i :class="{ warn: budgetRatio(row) >= 80 && budgetRatio(row) < 100, over: budgetRatio(row) >= 100 }"
                  :style="{ width: budgetRatio(row) + '%' }" />
              </div>
            </div>
          </div>
        </template>
      </el-table-column>
      <el-table-column column-key="status" label="状态" :width="colWidth('status')" min-width="98">
        <template #default="{ row }">
          <el-tooltip v-if="row.expiresAt" :content="`过期时间：${fmtTime(row.expiresAt)}`">
            <StatusBadge v-bind="keyStatus(row)" />
          </el-tooltip>
          <StatusBadge v-else v-bind="keyStatus(row)" />
        </template>
      </el-table-column>
      <el-table-column column-key="lastUsedAt" prop="lastUsedAt" sortable="custom" label="最近使用" :width="colWidth('lastUsedAt')" min-width="108">
        <template #default="{ row }">
          <el-tooltip v-if="row.lastUsedAt" :content="fmtTime(row.lastUsedAt)"><span class="time-cell nowrap">{{ fmtAgo(row.lastUsedAt) }}</span></el-tooltip>
          <span v-else class="muted nowrap">从未使用</span>
        </template>
      </el-table-column>
      <el-table-column column-key="usage24h" prop="cost24h" sortable="custom" label="近 24 小时" :width="colWidth('usage24h')" min-width="128" align="right" header-align="right">
        <template #default="{ row }"><div class="num-col num"><Money :value="row.cost24h" /><small>{{ fmtInt(row.requests24h) }} 次</small></div></template>
      </el-table-column>
      <el-table-column column-key="actions" label="操作" width="147" align="right" header-align="right" fixed="right" :resizable="false">
        <template #default="{ row }">
          <div class="table-ops">
            <button type="button" class="op-btn" @click="viewTraces(row)">Trace</button>
            <button type="button" class="op-btn" @click="openEdit(row)">编辑</button>
          </div>
        </template>
      </el-table-column>
    </el-table>
    <AppPagination
      v-model:page="page"
      v-model:page-size="pageSize"
      :page-sizes="pageSizes"
      :total="total"
      :loading="loading"
    />

    <el-dialog append-to-body v-model="dialog" :before-close="beforeClose" :title="editingId == null ? '新建 API Key' : '编辑 API Key'" width="540px">
      <el-form id="key-form" ref="formRef" :model="form" :rules="rules" label-width="104px" @submit.prevent="save">
        <el-form-item label="用户" prop="userId">
          <el-select v-model="form.userId" filterable :disabled="editingId != null" placeholder="选择用户" style="width: 100%">
            <el-option v-for="u in lookups.users" :key="u.id" :value="String(u.id)" :label="u.name" />
          </el-select>
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.name" placeholder="可选，比如 Claude Code / CI 专用" />
        </el-form-item>
        <el-form-item label="RPM 限流" prop="rpmLimit">
          <el-switch v-model="form.limited" aria-label="限制每分钟请求数" />
          <template v-if="form.limited">
            <el-input-number v-model="form.rpmLimit" aria-label="每分钟请求数上限" :min="1" :step="10" style="margin-left: 10px" />
            <span class="switch-text">次 / 分钟</span>
          </template>
          <span v-else class="switch-text">不限</span>
        </el-form-item>
        <el-form-item label="TPM 限流" prop="tpmLimit">
          <el-switch v-model="form.tpmLimited" aria-label="限制每分钟 Token 数" />
          <template v-if="form.tpmLimited">
            <el-input-number v-model="form.tpmLimit" aria-label="每分钟 Token 上限" :min="100" :step="10000" style="margin-left: 10px" />
            <span class="switch-text">Token / 分钟</span>
          </template>
          <span v-else class="switch-text">不限</span>
        </el-form-item>
        <el-form-item label="周期预算">
          <el-switch v-model="form.budgetEnabled" />
          <span class="switch-text">{{ form.budgetEnabled ? '超出后仍可调用免费模型' : '不限（仅受所属用户余额限制）' }}</span>
        </el-form-item>
        <template v-if="form.budgetEnabled">
          <el-form-item label="预算上限" prop="budgetUsd">
            <div class="budget-inputs">
              <el-input-number v-model="form.budgetUsd" aria-label="预算金额" :min="0.01" :precision="2" :step="5" />
              <span class="unit">USD</span>
              <el-select v-model="form.budgetPeriod" aria-label="预算周期" style="flex: 1">
                <el-option v-for="p in BUDGET_PERIODS" :key="p.value" :value="p.value" :label="p.label" />
              </el-select>
            </div>
          </el-form-item>
          <el-form-item label="超限降级模型">
            <el-select v-model="form.budgetFallbackModel" filterable clearable placeholder="留空则拒绝请求；选择后改用这个模型" style="width: 100%">
              <el-option v-for="m in lookups.models" :key="m" :value="m" :label="m" />
            </el-select>
          </el-form-item>
        </template>
        <el-form-item label="模型白名单">
          <el-select v-model="form.allowedModels" multiple filterable clearable placeholder="留空表示可用全部模型" style="width: 100%">
            <el-option v-for="m in lookups.models" :key="m" :value="m" :label="m" />
          </el-select>
        </el-form-item>
        <el-form-item label="过期时间">
          <el-date-picker v-model="form.expiresAt" type="datetime" clearable placeholder="留空表示永不过期" style="width: 100%" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" :loading="saving" native-type="submit" form="key-form">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog
      append-to-body
      :model-value="!!created"
      width="min(620px, calc(100vw - 32px))"
      :close-on-click-modal="false"
      :close-on-press-escape="false"
      @close="created = null"
    >
      <template #header="{ titleId }"><span :id="titleId" class="el-dialog__title created-title"><PhCheckCircle :size="18" />API Key 已创建</span></template>
      <template v-if="created">
        <div class="warn-box">
          <PhShieldWarning :size="16" />
          <span><b>请现在复制保存。</b>完整内容只显示这一次，关闭后不能再查看。</span>
        </div>
        <div class="new-key">
          <code class="mono">{{ created.key }}</code>
          <el-button type="primary" size="small" @click="copyCreatedKey"><PhCopy :size="13" />复制</el-button>
        </div>
        <p class="meta">
          用户：<b>{{ userName(+created.userId) }}</b><i>·</i>备注：<b>{{ created.name || '-' }}</b><i>·</i>上限：<b class="num">{{ created.rpmLimit == null ? '不限' : created.rpmLimit + ' / 分' }}</b>
        </p>

        <div v-if="quickSnippet" class="quick-snippet">
          <div class="quick-head">
            <div class="quick-title">
              <span>接入代码</span>
              <span class="quick-badge">已填入新 Key</span>
            </div>
            <SegmentedControl v-model="quickTab" :options="QUICK_TABS.map((t) => ({ value: t.id, label: t.label }))" size="sm" aria-label="接入方式" />
          </div>
          <CodeBlock
            compact
            :code="quickSnippet.code"
            :lang="quickSnippet.lang"
            :filename="quickSnippet.filename"
            copied-toast="已复制接入代码"
          />
        </div>
      </template>
      <template #footer>
        <div class="created-footer">
          <button type="button" class="guide-link" @click="openGuideFromCreated">
            <span>查看完整接入指南</span>
            <PhArrowRight :size="14" />
          </button>
          <el-button @click="created = null">我已保存</el-button>
        </div>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.w-search { width: 260px; }
.w-user { width: 140px; }
.primary-cell {
  font-size: 14px;
  font-weight: 500;
  color: var(--text-primary);
}
.time-cell {
  font-size: 13px;
  color: var(--text-secondary);
}
.prefix {
  display: inline-flex;
  align-items: center;
  max-width: 100%;
  box-sizing: border-box;
  overflow: hidden;
  font-size: 13px;
  font-weight: 500;
  padding: 3px 9px;
  border-radius: var(--r-sm);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
  white-space: nowrap;
}
.prefix .mask {
  color: var(--text-tertiary);
  font-weight: 400;
  letter-spacing: 0.04em;
  margin: 0 1px;
}
.nowrap { white-space: nowrap; }
.switch-text { margin-left: 10px; font-size: 13px; color: var(--text-secondary); }
.gov-cell { display: flex; flex-direction: column; gap: 5px; }
.gov-tags { display: flex; flex-wrap: wrap; gap: 4px; align-items: center; }
.gov-tag {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: var(--r-xs);
  color: var(--text-secondary);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
  white-space: nowrap;
}
.gov-tag.accent {
  color: var(--accent);
  background: var(--accent-soft);
  border-color: var(--accent-border);
}
.budget-mini { display: flex; flex-direction: column; gap: 3px; }
.budget-line {
  display: flex;
  flex-direction: column;
  gap: 1px;
  font-size: 12px;
  color: var(--text-secondary);
}
.fb-mini {
  font-size: 11px;
  color: var(--accent);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.budget-track {
  height: 4px;
  border-radius: 9999px;
  background: var(--surface-recessed-strong);
  overflow: hidden;
}
.budget-track i {
  display: block;
  height: 100%;
  border-radius: 9999px;
  background: var(--ok-dot);
}
.budget-track i.warn { background: var(--warn-dot); }
.budget-track i.over { background: var(--err-dot); }
.budget-inputs { display: flex; align-items: center; gap: 8px; width: 100%; }
.budget-inputs .unit { font-size: 12px; color: var(--text-tertiary); }
.created-title { display: inline-flex; align-items: center; gap: 7px; }
.created-title svg { color: var(--ok-dot); }
.new-key {
  display: flex;
  align-items: center;
  gap: 10px;
  margin: 14px 0 10px;
  padding: 10px 12px;
  border-radius: var(--r-lg);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-strong);
}
.new-key code { flex: 1; font-size: 13px; font-weight: 500; word-break: break-all; color: var(--text-primary); }
.meta { margin: 0; font-size: 12px; color: var(--text-tertiary); }
.meta b { color: var(--text-primary); font-weight: 600; }
.meta i { font-style: normal; margin: 0 8px; }
.quick-snippet {
  margin-top: 16px;
  padding-top: 14px;
  border-top: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: 10px;
  min-width: 0;
}
.quick-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.quick-title {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  font-weight: 600;
  color: var(--text-primary);
}
.quick-badge {
  font-size: 11px;
  font-weight: 500;
  padding: 2px 7px;
  border-radius: 9999px;
  color: var(--ok-text);
  background: var(--ok-bg);
}
.quick-tabs {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
}
.quick-tab {
  height: 28px;
  padding: 0 10px;
  border-radius: var(--r-sm);
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-tertiary);
  font-family: inherit;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  white-space: nowrap;
  transition: background-color 120ms var(--ease-quick), border-color 120ms var(--ease-quick), color 120ms var(--ease-quick);
}
.quick-tab:hover {
  color: var(--text-primary);
  background: var(--surface-recessed);
}
.quick-tab.active {
  color: var(--primary-ink);
  background: var(--primary-bg);
  border-color: var(--primary-bg);
  font-weight: 500;
}
.created-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  width: 100%;
}
.guide-link {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 0;
  border: 0;
  background: none;
  font-family: inherit;
  font-size: 13px;
  font-weight: 500;
  color: var(--accent);
  cursor: pointer;
}
.guide-link:hover { text-decoration: underline; }
</style>
