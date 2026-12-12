<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { FormInstance, FormRules } from 'element-plus'
import {
  PhPlus, PhArrowRight, PhWarning, PhCheck, PhUsers, PhWallet, PhKey, PhMagnifyingGlass, PhArrowClockwise, PhCurrencyDollar,
} from '@phosphor-icons/vue'
import { api, fmtInt, fmtTime } from '../api'
import { toast } from '../notify'
import { useLookups } from '../lookups'
import { useClientPagination } from '../composables/useClientPagination'
import { useResizableColumns } from '../composables/useResizableColumns'
import StatusBadge from '../components/StatusBadge.vue'
import Money from '../components/Money.vue'
import TableSkeleton from '../components/TableSkeleton.vue'
import EmptyState from '../components/EmptyState.vue'
import AppPagination from '../components/AppPagination.vue'

interface User { id: number; name: string; balance: number; groupRatio: number; createdAt: string }
type BalanceFilter = 'all' | 'alert' | 'healthy'

const QUICK_AMOUNTS = [10, 50, 100, 500]
/** 余额低于此值（美元）标为「余额偏低」提醒及时充值。 */
const LOW_BALANCE_USD = 5

const route = useRoute()
const router = useRouter()
const { lookups, ensure, refresh } = useLookups()
const rows = ref<User[]>([])
const loading = ref(true)
const search = ref('')
const statusFilter = ref<BalanceFilter>('all')

async function load() {
  loading.value = true
  try {
    rows.value = await api<User[]>('GET', '/users')
  } finally {
    loading.value = false
  }
}

onMounted(async () => {
  await Promise.all([load(), ensure()])
  // 命令面板「新增用户」带过来的
  if (route.query.action === 'new') {
    router.replace({ query: {} })
    openCreate()
  }
})

// ---------- 汇总统计与前端筛选 ----------

const balanceState = (u: User) => {
  const b = Number(u.balance)
  if (b <= 0) return 'overdue' as const
  if (b < LOW_BALANCE_USD) return 'low' as const
  return 'healthy' as const
}

const keyCountMap = computed(() => {
  const m = new Map<number, number>()
  for (const k of lookups.keys) m.set(k.userId, (m.get(k.userId) ?? 0) + 1)
  return m
})
const keyCount = (u: User) => keyCountMap.value.get(u.id) ?? 0

const stats = computed(() => {
  let totalBalance = 0
  let overdue = 0
  let low = 0
  let usersWithKeys = 0
  for (const u of rows.value) {
    totalBalance += Number(u.balance)
    const st = balanceState(u)
    if (st === 'overdue') overdue++
    else if (st === 'low') low++
    if (keyCount(u) > 0) usersWithKeys++
  }
  const alert = overdue + low
  return {
    total: rows.value.length,
    healthy: rows.value.length - alert,
    alert,
    overdue,
    low,
    totalBalance,
    totalKeys: lookups.keys.length,
    usersWithKeys,
  }
})

const filtered = computed(() => {
  const q = search.value.trim().toLowerCase()
  return rows.value.filter((u) => {
    const st = balanceState(u)
    if (statusFilter.value === 'alert' && st === 'healthy') return false
    if (statusFilter.value === 'healthy' && st !== 'healthy') return false
    if (!q) return true
    return u.name.toLowerCase().includes(q) || String(u.id) === q.replace(/^#/, '')
  })
})

const { page, pageSize, total: filteredTotal, pagedRows, resetPage, pageSizes } = useClientPagination(filtered)
const { colWidth, headerCellClass, onHeaderMouseMove, onHeaderMouseDown, onHeaderDragend, onHeaderDblClick } = useResizableColumns('users')
watch([search, statusFilter], resetPage)

function toggleAlertFilter() {
  statusFilter.value = statusFilter.value === 'alert' ? 'all' : 'alert'
}

const initials = (name: string) => {
  const clean = name.trim()
  return clean ? Array.from(clean)[0].toUpperCase() : '?'
}
const avatarTone = (id: number) => `tone-${id % 5}`
const ratioTone = (ratio: number) => (ratio < 1 ? 'discount' : ratio > 1 ? 'markup' : 'standard')
const rowClass = ({ row }: { row: User }) => {
  const st = balanceState(row)
  return st === 'overdue' ? 'is-overdue' : st === 'low' ? 'is-low' : ''
}

// ---------- 新增 / 编辑 ----------

const userDialog = ref(false)
const saving = ref(false)
const editingId = ref<number | null>(null)
const formRef = ref<FormInstance>()
const userForm = ref({ name: '', groupRatio: 1 })
const rules: FormRules = { name: [{ required: true, message: '请填写用户名称', trigger: 'blur' }] }

function openCreate() {
  editingId.value = null
  userForm.value = { name: '', groupRatio: 1 }
  userDialog.value = true
  formRef.value?.clearValidate()
}

function openEdit(u: User) {
  editingId.value = u.id
  userForm.value = { name: u.name, groupRatio: Number(u.groupRatio) }
  userDialog.value = true
  formRef.value?.clearValidate()
}

async function saveUser() {
  if (!(await formRef.value?.validate().catch(() => false))) return
  saving.value = true
  try {
    if (editingId.value == null) await api('POST', '/users', userForm.value)
    else await api('PUT', `/users/${editingId.value}`, userForm.value)
    userDialog.value = false
    toast.success(`用户「${userForm.value.name}」已保存`)
    await Promise.all([load(), refresh()])
  } finally {
    saving.value = false
  }
}

// ---------- 充值 ----------

const topUpUser = ref<User | null>(null)
const amount = ref('50.00')
const toppingUp = ref(false)
const amountValue = computed(() => Number(amount.value))
const amountValid = computed(() => amount.value !== '' && Number.isFinite(amountValue.value) && amountValue.value !== 0)

function openTopUp(u: User) {
  topUpUser.value = u
  amount.value = '50.00'
}

async function confirmTopUp() {
  if (!amountValid.value) return
  toppingUp.value = true
  try {
    const { balance } = await api<{ balance: number }>('POST', `/users/${topUpUser.value!.id}/topup`, { amount: amountValue.value })
    toast.success(`已为「${topUpUser.value!.name}」${amountValue.value > 0 ? '充值' : '冲正'} $${Math.abs(amountValue.value).toFixed(2)}，当前余额 $${Number(balance).toFixed(2)}`)
    topUpUser.value = null
    await load()
  } finally {
    toppingUp.value = false
  }
}

const openKeys = (u: User) => router.push({ path: '/keys', query: { userId: String(u.id) } })
const openTraces = (u: User) => router.push({ path: '/logs', query: { userId: String(u.id), range: '7d' } })
</script>

<template>
  <div class="users">
    <Teleport to="#page-actions" defer>
      <el-button :loading="loading" @click="load"><PhArrowClockwise v-if="!loading" :size="14" />刷新</el-button>
      <el-button type="primary" @click="openCreate"><PhPlus :size="14" weight="bold" />新增用户</el-button>
    </Teleport>

    <div class="kpis">
      <div class="kpi glass-l1">
        <div class="kpi-head"><span>用户总数</span><PhUsers :size="15" /></div>
        <div class="kpi-value"><span class="num">{{ fmtInt(stats.total) }}</span></div>
        <div class="kpi-foot num">正常 {{ stats.healthy }} · 需关注 {{ stats.alert }}</div>
      </div>
      <div class="kpi glass-l1">
        <div class="kpi-head"><span>账户总余额</span><PhWallet :size="15" /></div>
        <div class="kpi-value"><Money :value="stats.totalBalance" strong /></div>
        <div class="kpi-foot">全部用户净余额（USD）</div>
      </div>
      <button type="button" class="kpi glass-l1 kpi-btn" :class="{ active: statusFilter === 'alert' }" @click="toggleAlertFilter">
        <span class="kpi-head"><span>余额预警</span><PhWarning :size="15" /></span>
        <span class="kpi-value">
          <span class="num" :class="{ bad: stats.overdue > 0, warn: stats.overdue === 0 && stats.low > 0 }">{{ fmtInt(stats.alert) }}</span>
          <StatusBadge v-if="stats.alert === 0" kind="ok" :icon="PhCheck" label="全部充足" />
          <StatusBadge v-else-if="stats.overdue > 0" kind="err" :label="`${stats.overdue} 欠费${stats.low ? ` · ${stats.low} 偏低` : ''}`" />
          <StatusBadge v-else kind="warn" :label="`${stats.low} 余额偏低`" />
        </span>
        <span class="kpi-foot">余额不足或低于 ${{ LOW_BALANCE_USD }} · 点击筛选</span>
      </button>
      <div class="kpi glass-l1">
        <div class="kpi-head"><span>已发放密钥</span><PhKey :size="15" /></div>
        <div class="kpi-value"><span class="num">{{ fmtInt(stats.totalKeys) }}</span></div>
        <div class="kpi-foot num">覆盖 {{ stats.usersWithKeys }} / {{ stats.total }} 位用户</div>
      </div>
    </div>

    <section class="panel">
      <div class="panel-toolbar">
        <el-input v-model="search" placeholder="搜索用户名或 #ID…" clearable class="w-search">
          <template #prefix><PhMagnifyingGlass :size="13" /></template>
        </el-input>
        <el-radio-group v-model="statusFilter" class="segmented">
          <el-radio-button value="all">全部（{{ stats.total }}）</el-radio-button>
          <el-radio-button value="alert">需关注（{{ stats.alert }}）</el-radio-button>
          <el-radio-button value="healthy">正常（{{ stats.healthy }}）</el-radio-button>
        </el-radio-group>
        <span class="toolbar-meta num">显示 {{ filtered.length }} / {{ rows.length }} 位用户</span>
      </div>

      <TableSkeleton v-if="loading && !rows.length" :cols="6" :rows="5" />
      <EmptyState v-else-if="!rows.length" title="还没有用户" description="先建一个用户并充值，再给它发 API Key。">
        <el-button type="primary" @click="openCreate"><PhPlus :size="13" />新增用户</el-button>
      </EmptyState>
      <EmptyState v-else-if="!filtered.length" title="没有匹配的用户" description="调整搜索关键词或切换余额状态筛选后再试。">
        <el-button @click="search = ''; statusFilter = 'all'">重置筛选</el-button>
      </EmptyState>
      <el-table v-else :data="pagedRows" border :fit="true" row-key="id" :row-class-name="rowClass"
        :header-cell-class-name="headerCellClass" @mousemove="onHeaderMouseMove" @mousedown.capture="onHeaderMouseDown"
        @header-dragend="onHeaderDragend" @dblclick="onHeaderDblClick">
        <el-table-column column-key="user" label="用户" :width="colWidth('user')" min-width="220">
          <template #default="{ row }">
            <div class="user-cell">
              <span class="avatar" :class="avatarTone(row.id)" aria-hidden="true">{{ initials(row.name) }}</span>
              <div class="user-meta">
                <b :title="row.name">{{ row.name }}</b>
                <small class="mono">#{{ row.id }}</small>
              </div>
            </div>
          </template>
        </el-table-column>
        <el-table-column column-key="status" label="状态" :width="colWidth('status')" min-width="116">
          <template #default="{ row }">
            <StatusBadge v-if="balanceState(row) === 'overdue'" kind="err" :icon="PhWarning" label="余额不足" />
            <StatusBadge v-else-if="balanceState(row) === 'low'" kind="warn" :icon="PhWarning" label="余额偏低" />
            <StatusBadge v-else kind="ok" :icon="PhCheck" label="正常" />
          </template>
        </el-table-column>
        <el-table-column column-key="balance" label="账户余额（USD）" :width="colWidth('balance')" min-width="156" align="right" header-align="right">
          <template #default="{ row }">
            <Money :value="row.balance" strong :class="{ neg: balanceState(row) === 'overdue', low: balanceState(row) === 'low' }" />
          </template>
        </el-table-column>
        <el-table-column column-key="groupRatio" label="计费倍率" :width="colWidth('groupRatio')" min-width="96" align="right" header-align="right">
          <template #default="{ row }">
            <span class="ratio mono" :class="ratioTone(Number(row.groupRatio))">{{ Number(row.groupRatio).toFixed(1) }}×</span>
          </template>
        </el-table-column>
        <el-table-column column-key="keys" label="API Key" :width="colWidth('keys')" min-width="98" align="right" header-align="right">
          <template #default="{ row }">
            <button type="button" class="key-pill" :class="{ empty: keyCount(row) === 0 }" @click="openKeys(row)">
              <PhKey :size="12" />
              <span class="num">{{ keyCount(row) }} 个</span>
            </button>
          </template>
        </el-table-column>
        <el-table-column column-key="createdAt" label="创建时间" :width="colWidth('createdAt')" min-width="176" align="right" header-align="right">
          <template #default="{ row }"><span class="num muted-strong nowrap">{{ fmtTime(row.createdAt) }}</span></template>
        </el-table-column>
        <el-table-column column-key="actions" label="操作" width="180" align="right" header-align="right" fixed="right" :resizable="false">
          <template #default="{ row }">
            <div class="table-ops">
              <button type="button" class="topup-pill" @click="openTopUp(row)"><PhCurrencyDollar :size="12" weight="bold" />充值</button>
              <el-button link @click="openTraces(row)">Trace</el-button>
              <el-button link @click="openEdit(row)">编辑</el-button>
            </div>
          </template>
        </el-table-column>
      </el-table>
      <AppPagination
        v-model:page="page"
        v-model:page-size="pageSize"
        :page-sizes="pageSizes"
        :total="filteredTotal"
        :loading="loading"
      />
    </section>

    <el-dialog append-to-body v-model="userDialog" :title="editingId == null ? '新增用户' : '编辑用户'" width="440px">
      <el-form ref="formRef" :model="userForm" :rules="rules" label-width="80px" @submit.prevent>
        <el-form-item label="名称" prop="name"><el-input v-model="userForm.name" /></el-form-item>
        <el-form-item label="计费倍率">
          <el-input-number v-model="userForm.groupRatio" :min="0" :precision="2" :step="0.1" />
          <span class="hint">每次扣费都乘以这个倍率</span>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="userDialog = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveUser">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog append-to-body :model-value="topUpUser != null" :title="`为用户「${topUpUser?.name}」充值`" width="440px" @close="topUpUser = null">
      <template v-if="topUpUser">
        <div class="preview">
          <div><span>当前余额</span><b class="num" :class="{ neg: Number(topUpUser.balance) <= 0 }">${{ Number(topUpUser.balance).toFixed(2) }}</b></div>
          <PhArrowRight :size="14" />
          <div class="after"><span>充值后预计</span>
            <b class="num" :class="Number(topUpUser.balance) + (amountValid ? amountValue : 0) > 0 ? 'pos' : 'neg'">
              ${{ (Number(topUpUser.balance) + (amountValid ? amountValue : 0)).toFixed(2) }}</b>
          </div>
        </div>
        <label class="lbl" for="topup-amount">充值金额（美元）</label>
        <el-input id="topup-amount" v-model="amount" size="large" class="amount" inputmode="decimal" @keyup.enter="confirmTopUp">
          <template #prefix>$</template>
          <template #suffix>USD</template>
        </el-input>
        <p v-if="amount !== '' && !amountValid" class="err">请输入非 0 的金额（填负数可冲正充错的金额）</p>
        <div class="quick">
          <button v-for="q in QUICK_AMOUNTS" :key="q" type="button" :class="{ on: amountValue === q }" @click="amount = q.toFixed(2)">+${{ q }}</button>
        </div>
      </template>
      <template #footer>
        <el-button @click="topUpUser = null">取消</el-button>
        <el-button type="primary" :disabled="!amountValid" :loading="toppingUp" @click="confirmTopUp">
          确认{{ amountValue < 0 ? '冲正' : '充值' }} ${{ amountValid ? Math.abs(amountValue).toFixed(2) : '0.00' }}
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.kpis { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 12px; margin-bottom: 12px; }
.kpi { padding: 14px 16px; display: flex; flex-direction: column; gap: 8px; text-align: left; font: inherit; color: inherit; }
.kpi-btn { cursor: pointer; transition: border-color 120ms var(--ease-quick), background-color 120ms var(--ease-quick); }
.kpi-btn:hover { border-color: var(--border-strong); }
.kpi-btn.active { border-color: var(--accent-border); box-shadow: var(--glass-l1-rim), var(--accent-ring); }
.kpi-head { display: flex; justify-content: space-between; align-items: center; font-size: 12px; color: var(--text-secondary); font-weight: 500; }
.kpi-head svg { color: var(--text-tertiary); }
.kpi-value { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 24px; font-weight: 650; letter-spacing: -0.03em; line-height: 1.15; }
.kpi-value :deep(.money) { font-size: 24px; }
.kpi-foot { display: block; font-size: 11.5px; color: var(--text-tertiary); }
.bad { color: var(--err-text); }
.warn { color: var(--warn-text); }

.w-search { width: 240px; }
.toolbar-meta { margin-left: auto; font-size: 12px; color: var(--text-tertiary); }

.user-cell { display: flex; align-items: center; gap: 10px; min-width: 0; }
.avatar {
  width: 30px; height: 30px; flex: none; border-radius: var(--r-md); display: grid; place-items: center;
  font-size: 12.5px; font-weight: 650; border: 1px solid transparent;
}
.tone-0 { color: var(--accent); background: var(--accent-soft); border-color: var(--accent-border); }
.tone-1 { color: var(--ok-text); background: var(--ok-bg); border-color: var(--ok-border); }
.tone-2 { color: var(--warn-text); background: var(--warn-bg); border-color: var(--warn-border); }
.tone-3 { color: #7c3aed; background: rgba(124, 58, 237, 0.1); border-color: rgba(124, 58, 237, 0.24); }
.tone-4 { color: #0284c7; background: rgba(2, 132, 199, 0.1); border-color: rgba(2, 132, 199, 0.24); }
:global(html.dark) .tone-3 { color: #c4b5fd; background: rgba(167, 139, 250, 0.14); border-color: rgba(167, 139, 250, 0.28); }
:global(html.dark) .tone-4 { color: #7dd3fc; background: rgba(56, 189, 248, 0.14); border-color: rgba(56, 189, 248, 0.28); }

.user-meta { display: flex; flex-direction: column; min-width: 0; line-height: 1.35; }
.user-meta b { font-weight: 600; color: var(--text-primary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.user-meta small { font-size: 11px; color: var(--text-tertiary); }

.neg, .neg :deep(.tail) { color: var(--err-text) !important; }
.low { color: var(--warn-text); }
:deep(.el-table__row.is-overdue > td:first-child) { box-shadow: inset 2.5px 0 0 var(--err-solid); }
:deep(.el-table__row.is-low > td:first-child) { box-shadow: inset 2.5px 0 0 var(--warn-solid); }

.ratio {
  display: inline-block; font-size: 11.5px; font-weight: 600; padding: 2px 8px; border-radius: var(--r-sm);
  border: 1px solid var(--border-subtle); background: var(--surface-recessed-strong); color: var(--text-secondary);
}
.ratio.discount { color: var(--ok-text); background: var(--ok-bg); border-color: var(--ok-border); }
.ratio.markup { color: var(--accent); background: var(--accent-soft); border-color: var(--accent-border); }

.key-pill {
  display: inline-flex; align-items: center; gap: 5px; height: 24px; padding: 0 9px; border-radius: 9999px;
  border: 1px solid var(--border-default); background: var(--glass-l2-bg); color: var(--text-primary);
  font: inherit; font-size: 12px; font-weight: 500; cursor: pointer;
  transition: border-color 120ms var(--ease-quick), color 120ms var(--ease-quick), background-color 120ms var(--ease-quick);
}
.key-pill:hover { border-color: var(--accent-border); color: var(--accent); background: var(--accent-soft); }
.key-pill.empty { color: var(--text-tertiary); background: var(--surface-recessed); border-color: var(--border-subtle); }

.topup-pill {
  display: inline-flex; align-items: center; gap: 3px; height: 26px; padding: 0 10px; border-radius: var(--r-sm);
  border: 1px solid var(--accent-border); background: var(--accent-soft); color: var(--accent);
  font: inherit; font-size: 12px; font-weight: 600; cursor: pointer; white-space: nowrap;
  transition: background-color 120ms var(--ease-quick), color 120ms var(--ease-quick), border-color 120ms var(--ease-quick);
}
.topup-pill:hover { background: var(--accent); border-color: var(--accent); color: var(--accent-ink); }
.nowrap { white-space: nowrap; }

.muted-strong { color: var(--text-secondary); }
.hint { margin-left: 10px; font-size: 12px; color: var(--text-tertiary); }
.preview { display: flex; align-items: center; justify-content: space-between; padding: 12px 14px; border-radius: var(--r-lg);
  background: var(--surface-recessed); border: 1px solid var(--border-subtle); margin-bottom: 16px; color: var(--text-tertiary); }
.preview span { display: block; font-size: 11.5px; margin-bottom: 4px; }
.preview b { font-size: 16px; font-weight: 650; color: var(--text-primary); }
.preview .after { text-align: right; }
.preview .pos { color: var(--ok-text); }
.lbl { display: block; font-size: 12.5px; font-weight: 600; margin-bottom: 8px; }
.amount :deep(.el-input__inner) { font-family: var(--font-mono); font-size: 16px; font-weight: 650; }
.err { margin: 6px 0 0; font-size: 11.5px; color: var(--err-text); }
.quick { display: grid; grid-template-columns: repeat(4, 1fr); gap: 8px; margin-top: 10px; }
.quick button { padding: 7px 0; border-radius: var(--r-md); border: 1px solid var(--border-default); background: var(--glass-l2-bg);
  font: inherit; font-family: var(--font-mono); font-size: 12.5px; cursor: pointer; color: var(--text-primary); transition: background-color 120ms var(--ease-quick); }
.quick button:hover { background: var(--surface-input-hover); }
.quick button.on { color: var(--accent); background: var(--accent-soft); border-color: var(--accent-border); }

@media (min-width: 1680px) {
  .kpis { gap: 16px; margin-bottom: 16px; }
  .kpi { padding: 16px 20px; }
}

@media (max-width: 1120px) {
  .kpis { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}

@media (max-width: 639px) {
  .kpis { grid-template-columns: 1fr; }
}
</style>
