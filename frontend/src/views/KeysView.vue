<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { PhCopy } from '@phosphor-icons/vue'
import { api, copyText, fmtAgo, fmtInt, fmtTime, fmtUsd } from '../api'
import { useLookups } from '../lookups'

interface KeyRow {
  id: number; name: string | null; keyPrefix: string; enabled: boolean; rpmLimit: number | null; createdAt: string
  userId: number; userName: string; lastUsedAt: string | null; requests24h: number; cost24h: number
}

const route = useRoute()
const router = useRouter()
const { lookups, ensure, refresh } = useLookups()
const rows = ref<KeyRow[]>([])
const loading = ref(false)
const search = ref('')
const userId = ref(typeof route.query.userId === 'string' ? route.query.userId : '')

/** 新建或编辑；rpmLimit 为 null 表示不限。 */
const dialog = ref(false)
const editingId = ref<number | null>(null)
const form = ref({ userId: '', name: '', limited: false, rpmLimit: 60 })
const createdKey = ref('')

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
}

function openEdit(k: KeyRow) {
  editingId.value = k.id
  form.value = { userId: String(k.userId), name: k.name ?? '', limited: k.rpmLimit != null, rpmLimit: k.rpmLimit ?? 60 }
  dialog.value = true
}

async function save() {
  if (!form.value.userId) return ElMessage.error('请选择用户')
  const body = { name: form.value.name.trim() || null, rpmLimit: form.value.limited ? form.value.rpmLimit : null }
  if (editingId.value == null) {
    const res = await api<{ key: string }>('POST', `/users/${form.value.userId}/keys`, body)
    createdKey.value = res.key
  } else {
    await api('PUT', `/keys/${editingId.value}`, body)
    ElMessage.success('已保存，立即生效')
  }
  dialog.value = false
  await Promise.all([load(), refresh()])
}

async function disable(k: KeyRow) {
  await ElMessageBox.confirm(`停用密钥 ${k.keyPrefix}…？停用后立即不能调用。`, '确认', { type: 'warning' })
  await api('DELETE', `/keys/${k.id}`)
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
</script>

<template>
  <section class="panel">
    <div class="toolbar">
      <el-button type="primary" @click="openCreate">新建密钥</el-button>
      <el-input v-model="search" placeholder="搜索备注、前缀或用户" clearable class="w-search" @keyup.enter="load" @clear="load" />
      <el-select v-model="userId" placeholder="全部用户" clearable filterable class="w-user" @change="onUserChange">
        <el-option v-for="u in lookups.users" :key="u.id" :value="String(u.id)" :label="u.name" />
      </el-select>
      <span class="hint">共 {{ rows.length }} 个，启用 {{ enabledCount }} 个</span>
    </div>

    <el-table :data="rows" v-loading="loading" empty-text="还没有密钥，点「新建密钥」给用户发一个">
      <el-table-column label="密钥" width="130">
        <template #default="{ row }"><span class="mono">{{ row.keyPrefix }}…</span></template>
      </el-table-column>
      <el-table-column label="备注" min-width="120">
        <template #default="{ row }">{{ row.name || '-' }}</template>
      </el-table-column>
      <el-table-column prop="userName" label="用户" min-width="110" />
      <el-table-column label="每分钟上限" width="100">
        <template #default="{ row }">{{ row.rpmLimit ?? '不限' }}</template>
      </el-table-column>
      <el-table-column label="状态" width="80">
        <template #default="{ row }">
          <el-tag :type="row.enabled ? 'success' : 'info'">{{ row.enabled ? '启用' : '已停用' }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="最近使用" width="120">
        <template #default="{ row }">
          <el-tooltip v-if="row.lastUsedAt" :content="fmtTime(row.lastUsedAt)"><span>{{ fmtAgo(row.lastUsedAt) }}</span></el-tooltip>
          <span v-else class="muted">从未使用</span>
        </template>
      </el-table-column>
      <el-table-column label="近 24 小时" width="140">
        <template #default="{ row }"><span class="num">{{ fmtInt(row.requests24h) }} 次 · {{ fmtUsd(row.cost24h) }}</span></template>
      </el-table-column>
      <el-table-column label="操作" width="190">
        <template #default="{ row }">
          <el-button link type="primary" @click="viewTraces(row)">查看 Trace</el-button>
          <template v-if="row.enabled">
            <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
            <el-button link type="danger" @click="disable(row)">停用</el-button>
          </template>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog append-to-body v-model="dialog" :title="editingId == null ? '新建密钥' : '编辑密钥'" width="440px">
      <el-form label-width="96px">
        <el-form-item label="用户" required>
          <el-select v-model="form.userId" filterable :disabled="editingId != null" placeholder="选择用户" style="width: 100%">
            <el-option v-for="u in lookups.users" :key="u.id" :value="String(u.id)" :label="u.name" />
          </el-select>
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.name" placeholder="可选，比如用在哪台机器" />
        </el-form-item>
        <el-form-item label="限制请求数">
          <el-switch v-model="form.limited" />
        </el-form-item>
        <el-form-item v-if="form.limited" label="每分钟上限">
          <el-input-number v-model="form.rpmLimit" :min="1" :step="10" />
          <span class="unit">次 / 分钟</span>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog append-to-body :model-value="!!createdKey" title="密钥已创建" width="520px" @close="createdKey = ''">
      <p class="once">这串密钥只显示这一次，关闭后就看不到了，请现在复制保存。</p>
      <div class="new-key">
        <code class="mono">{{ createdKey }}</code>
        <el-button type="primary" @click="copyText(createdKey, '已复制密钥')"><PhCopy :size="15" />&nbsp;复制</el-button>
      </div>
      <template #footer><el-button @click="createdKey = ''">我已保存</el-button></template>
    </el-dialog>
  </section>
</template>

<style scoped>
.w-search { width: 240px; }
.w-user { width: 160px; }
.muted { color: var(--ink-3); }
.unit { margin-left: 8px; color: var(--ink-3); }
.once { margin: 0 0 12px; color: var(--ink-2); }
.new-key { display: flex; gap: 10px; align-items: center; padding: 12px; border-radius: var(--radius-sm);
  background: color-mix(in srgb, var(--accent) 8%, transparent); }
.new-key code { flex: 1; word-break: break-all; font-size: 13px; }
</style>
