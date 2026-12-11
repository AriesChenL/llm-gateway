<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { FormInstance, FormRules } from 'element-plus'
import { PhPlus, PhArrowRight, PhWarning } from '@phosphor-icons/vue'
import { api, fmtTime } from '../api'
import { toast } from '../notify'
import { useLookups } from '../lookups'
import StatusBadge from '../components/StatusBadge.vue'
import Money from '../components/Money.vue'
import TableSkeleton from '../components/TableSkeleton.vue'
import EmptyState from '../components/EmptyState.vue'

interface User { id: number; name: string; balance: number; groupRatio: number; createdAt: string }

const QUICK_AMOUNTS = [10, 50, 100, 500]

const route = useRoute()
const router = useRouter()
const { lookups, ensure, refresh } = useLookups()
const rows = ref<User[]>([])
const loading = ref(true)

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

const keyCount = (u: User) => lookups.keys.filter((k) => k.userId === u.id).length
const openKeys = (u: User) => router.push({ path: '/keys', query: { userId: String(u.id) } })
const openTraces = (u: User) => router.push({ path: '/logs', query: { userId: String(u.id), range: '7d' } })
</script>

<template>
  <section class="panel">
    <Teleport to="#page-actions" defer>
      <el-button type="primary" @click="openCreate"><PhPlus :size="14" weight="bold" />新增用户</el-button>
    </Teleport>

    <TableSkeleton v-if="loading && !rows.length" :cols="6" :rows="4" />
    <EmptyState v-else-if="!rows.length" title="还没有用户" description="先建一个用户并充值，再给它发 API Key。">
      <el-button type="primary" @click="openCreate"><PhPlus :size="13" />新增用户</el-button>
    </EmptyState>
    <el-table v-else :data="rows">
      <el-table-column prop="id" label="ID" width="60" />
      <el-table-column label="名称" min-width="160"><template #default="{ row }"><b>{{ row.name }}</b></template></el-table-column>
      <el-table-column label="账户余额（USD）" min-width="220" align="right">
        <template #default="{ row }">
          <div class="balance">
            <StatusBadge v-if="Number(row.balance) <= 0" kind="err" :icon="PhWarning" label="余额不足" />
            <Money :value="row.balance" strong :class="{ neg: Number(row.balance) <= 0 }" />
          </div>
        </template>
      </el-table-column>
      <el-table-column label="计费倍率" width="100" align="right">
        <template #default="{ row }"><span class="ratio mono">{{ Number(row.groupRatio).toFixed(1) }}×</span></template>
      </el-table-column>
      <el-table-column label="创建时间" width="190"><template #default="{ row }"><span class="num muted-strong">{{ fmtTime(row.createdAt) }}</span></template></el-table-column>
      <el-table-column label="操作" width="260" align="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openTopUp(row)">充值</el-button>
          <el-button link type="primary" @click="openKeys(row)">密钥（{{ keyCount(row) }}）</el-button>
          <el-button link @click="openTraces(row)">查看 Trace</el-button>
          <el-button link @click="openEdit(row)">编辑</el-button>
        </template>
      </el-table-column>
    </el-table>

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
  </section>
</template>

<style scoped>
.balance { display: inline-flex; align-items: center; gap: 8px; }
.neg, .neg :deep(.tail) { color: var(--err-text) !important; }
.ratio { font-size: 11.5px; font-weight: 600; padding: 2px 6px; border-radius: var(--r-sm); background: var(--surface-recessed-strong); border: 1px solid var(--border-subtle); }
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
</style>
