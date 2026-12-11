<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { FormInstance, FormRules } from 'element-plus'
import { PhCopy, PhPlus, PhMagnifyingGlass, PhCheckCircle, PhShieldWarning } from '@phosphor-icons/vue'
import { api, copyText, fmtAgo, fmtInt, fmtTime } from '../api'
import { toast, confirmDanger } from '../notify'
import { useLookups } from '../lookups'
import StatusBadge from '../components/StatusBadge.vue'
import Money from '../components/Money.vue'
import TableSkeleton from '../components/TableSkeleton.vue'
import EmptyState from '../components/EmptyState.vue'

interface KeyRow {
  id: number; name: string | null; keyPrefix: string; enabled: boolean; rpmLimit: number | null; createdAt: string
  userId: number; userName: string; lastUsedAt: string | null; requests24h: number; cost24h: number
}

const route = useRoute()
const router = useRouter()
const { lookups, ensure, refresh, userName } = useLookups()
const rows = ref<KeyRow[]>([])
const loading = ref(true)
const search = ref('')
const userId = ref(typeof route.query.userId === 'string' ? route.query.userId : '')

/** 新建或编辑；rpmLimit 为 null 表示不限。 */
const dialog = ref(false)
const saving = ref(false)
const editingId = ref<number | null>(null)
const formRef = ref<FormInstance>()
const form = ref({ userId: '', name: '', limited: false, rpmLimit: 60 })
const created = ref<{ key: string; userId: string; name: string; rpmLimit: number | null } | null>(null)

const rules: FormRules = {
  userId: [{ required: true, message: '请选择这个密钥属于哪个用户', trigger: 'change' }],
  rpmLimit: [{ validator: (_: unknown, v: number, cb: (e?: Error) => void) =>
    (!form.value.limited || (Number.isInteger(v) && v > 0) ? cb() : cb(new Error('请输入大于 0 的整数，或关闭限流开关设为「不限」'))), trigger: 'blur' }],
}

async function load() {
  loading.value = true
  const q = new URLSearchParams()
  if (userId.value) q.set('userId', userId.value)
  if (search.value.trim()) q.set('q', search.value.trim())
  try {
    rows.value = await api<KeyRow[]>('GET', `/keys?${q}`)
  } finally {
    loading.value = false
  }
}

function onUserChange() {
  router.replace({ query: userId.value ? { userId: userId.value } : {} })
  load()
}

function openCreate() {
  editingId.value = null
  form.value = { userId: userId.value || (lookups.users[0] ? String(lookups.users[0].id) : ''), name: '', limited: false, rpmLimit: 60 }
  dialog.value = true
  formRef.value?.clearValidate()
}

function openEdit(k: KeyRow) {
  editingId.value = k.id
  form.value = { userId: String(k.userId), name: k.name ?? '', limited: k.rpmLimit != null, rpmLimit: k.rpmLimit ?? 60 }
  dialog.value = true
  formRef.value?.clearValidate()
}

async function save() {
  if (!(await formRef.value?.validate().catch(() => false))) return
  const f = form.value
  const body = { name: f.name.trim() || null, rpmLimit: f.limited ? f.rpmLimit : null }
  saving.value = true
  try {
    if (editingId.value == null) {
      const res = await api<{ key: string }>('POST', `/users/${f.userId}/keys`, body)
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
  await confirmDanger(`确认停用密钥 ${k.keyPrefix}…？`, '停用后使用这个密钥的请求会立即被拒绝；之后可以在这里重新启用。', '确认停用')
  await api('DELETE', `/keys/${k.id}`)
  toast.success(`密钥 ${k.keyPrefix}… 已停用`)
  await load()
}

async function enable(k: KeyRow) {
  await api('PUT', `/keys/${k.id}`, { name: k.name, rpmLimit: k.rpmLimit, enabled: true })
  toast.success(`密钥 ${k.keyPrefix}… 已重新启用`)
  await load()
}

const viewTraces = (k: KeyRow) => router.push({ path: '/logs', query: { apiKeyId: String(k.id), range: '7d' } })

onMounted(async () => {
  await ensure()
  await load()
  // 命令面板「新建密钥」带过来的
  if (route.query.action === 'new') {
    router.replace({ query: { ...route.query, action: undefined } })
    openCreate()
  }
})

const enabledCount = computed(() => rows.value.filter((k) => k.enabled).length)
const rowClass = ({ row }: { row: KeyRow }) => (row.enabled ? '' : 'is-off')
</script>

<template>
  <section class="panel">
    <Teleport to="#page-actions" defer>
      <el-button type="primary" @click="openCreate"><PhPlus :size="14" weight="bold" />新建密钥</el-button>
    </Teleport>

    <div class="panel-toolbar">
      <el-input v-model="search" placeholder="搜索备注、Key 前缀或用户…" clearable class="w-search" @keyup.enter="load" @clear="load">
        <template #prefix><PhMagnifyingGlass :size="13" /></template>
      </el-input>
      <el-select v-model="userId" placeholder="全部用户" clearable filterable class="w-user" :class="{ 'filter-active': userId }" @change="onUserChange">
        <el-option v-for="u in lookups.users" :key="u.id" :value="String(u.id)" :label="u.name" />
      </el-select>
      <span class="count num">共 {{ rows.length }} 个，启用 {{ enabledCount }} 个</span>
    </div>

    <TableSkeleton v-if="loading && !rows.length" :cols="7" :rows="4" />
    <EmptyState v-else-if="!rows.length" title="还没有密钥" description="给用户发一个 API Key，调用方用它访问网关；可以单独设置每分钟上限。">
      <el-button type="primary" @click="openCreate"><PhPlus :size="13" />新建密钥</el-button>
    </EmptyState>
    <el-table v-else :data="rows" :row-class-name="rowClass">
      <el-table-column label="密钥前缀" width="130">
        <template #default="{ row }"><span class="prefix mono">{{ row.keyPrefix }}…</span></template>
      </el-table-column>
      <el-table-column label="备注" min-width="120">
        <template #default="{ row }">{{ row.name || '-' }}</template>
      </el-table-column>
      <el-table-column prop="userName" label="所属用户" min-width="110" />
      <el-table-column label="每分钟上限" width="100" align="right">
        <template #default="{ row }"><span v-if="row.rpmLimit != null" class="num">{{ row.rpmLimit }} / 分</span><span v-else class="muted">不限</span></template>
      </el-table-column>
      <el-table-column label="状态" width="96">
        <template #default="{ row }"><StatusBadge :kind="row.enabled ? 'ok' : 'neutral'" :label="row.enabled ? '启用' : '已停用'" /></template>
      </el-table-column>
      <el-table-column label="最近使用" width="110">
        <template #default="{ row }">
          <el-tooltip v-if="row.lastUsedAt" :content="fmtTime(row.lastUsedAt)"><span>{{ fmtAgo(row.lastUsedAt) }}</span></el-tooltip>
          <span v-else class="muted">从未使用</span>
        </template>
      </el-table-column>
      <el-table-column label="近 24 小时用量 / 花费" min-width="170" align="right">
        <template #default="{ row }"><span class="num">{{ fmtInt(row.requests24h) }} 次 · </span><Money :value="row.cost24h" strong /></template>
      </el-table-column>
      <el-table-column label="操作" width="200" align="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="viewTraces(row)">查看 Trace</el-button>
          <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
          <el-button v-if="row.enabled" link type="danger" @click="disable(row)">停用</el-button>
          <el-button v-else link type="primary" @click="enable(row)">启用</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog append-to-body v-model="dialog" :title="editingId == null ? '新建密钥' : '编辑密钥'" width="460px">
      <el-form ref="formRef" :model="form" :rules="rules" label-width="96px" @submit.prevent>
        <el-form-item label="用户" prop="userId">
          <el-select v-model="form.userId" filterable :disabled="editingId != null" placeholder="选择用户" style="width: 100%">
            <el-option v-for="u in lookups.users" :key="u.id" :value="String(u.id)" :label="u.name" />
          </el-select>
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.name" placeholder="可选，比如用在哪台机器" />
        </el-form-item>
        <el-form-item label="限制请求数">
          <el-switch v-model="form.limited" />
          <span class="switch-text">{{ form.limited ? '超过上限返回 429' : '不限' }}</span>
        </el-form-item>
        <el-form-item v-if="form.limited" label="每分钟上限" prop="rpmLimit">
          <el-input-number v-model="form.rpmLimit" :min="1" :step="10" />
          <span class="switch-text">次 / 分钟</span>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog append-to-body :model-value="!!created" width="540px" @close="created = null">
      <template #header><span class="el-dialog__title created-title"><PhCheckCircle :size="17" />密钥已创建</span></template>
      <template v-if="created">
        <div class="once">
          <PhShieldWarning :size="15" />
          <span><b>请立即复制并妥善保存：</b>此明文密钥仅在此刻展示一次，关闭窗口后系统只保留前缀，将无法再次查看完整密钥。</span>
        </div>
        <div class="new-key">
          <code class="mono">{{ created.key }}</code>
          <el-button type="primary" size="small" @click="copyText(created.key, '已复制密钥')"><PhCopy :size="13" />复制密钥</el-button>
        </div>
        <p class="meta">
          用户：<b>{{ userName(+created.userId) }}</b><i>·</i>备注：<b>{{ created.name || '-' }}</b><i>·</i>上限：<b class="num">{{ created.rpmLimit == null ? '不限' : created.rpmLimit + ' / 分' }}</b>
        </p>
      </template>
      <template #footer><el-button @click="created = null">我已保存</el-button></template>
    </el-dialog>
  </section>
</template>

<style scoped>
.w-search { width: 240px; }
.w-user { width: 136px; }
.count { margin-left: auto; font-size: 12px; color: var(--text-secondary); }
.prefix { display: inline-block; font-size: 11.5px; font-weight: 600; padding: 2px 7px; border-radius: var(--r-sm);
  background: var(--surface-recessed-strong); border: 1px solid var(--border-subtle); }
.switch-text { margin-left: 10px; font-size: 12.5px; color: var(--text-secondary); }
.created-title { display: inline-flex; align-items: center; gap: 7px; }
.created-title svg { color: var(--ok-solid); }
.once { display: flex; gap: 8px; padding: 10px 12px; border-radius: var(--r-lg); font-size: 12.5px; line-height: 1.6;
  color: var(--warn-text); background: var(--warn-bg); border: 1px solid var(--warn-border); }
.once svg { flex: none; margin-top: 3px; }
.new-key { display: flex; align-items: center; gap: 10px; margin: 14px 0 10px; padding: 10px 12px; border-radius: var(--r-lg);
  background: var(--surface-input); border: 1px solid var(--accent); box-shadow: var(--accent-ring); }
.new-key code { flex: 1; font-size: 12.5px; font-weight: 600; word-break: break-all; }
.meta { margin: 0; font-size: 12px; color: var(--text-tertiary); }
.meta b { color: var(--text-primary); font-weight: 600; }
.meta i { font-style: normal; margin: 0 8px; }
</style>
