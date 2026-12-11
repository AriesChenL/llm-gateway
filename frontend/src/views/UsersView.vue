<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api, fmtTime, fmtUsd } from '../api'

interface User { id: number; name: string; balance: number; groupRatio: number; createdAt: string }
interface Key {
  id: number; name: string | null; keyPrefix: string; enabled: boolean; rpmLimit: number | null; createdAt: string
}

const rows = ref<User[]>([])
const loading = ref(false)

const userDialog = ref(false)
const editingId = ref<number | null>(null)
const userForm = ref({ name: '', groupRatio: 1 })

const keysUser = ref<User | null>(null)
const keys = ref<Key[]>([])
const newKey = ref('')

/** 新建或编辑密钥的弹窗；rpmLimit 为 null 表示不限。 */
const keyDialog = ref(false)
const editingKeyId = ref<number | null>(null)
const keyForm = ref({ name: '', limited: false, rpmLimit: 60 })

async function load() {
  loading.value = true
  try {
    rows.value = await api<User[]>('GET', '/users')
  } finally {
    loading.value = false
  }
}
onMounted(load)

function openCreate() {
  editingId.value = null
  userForm.value = { name: '', groupRatio: 1 }
  userDialog.value = true
}

function openEdit(u: User) {
  editingId.value = u.id
  userForm.value = { name: u.name, groupRatio: Number(u.groupRatio) }
  userDialog.value = true
}

async function saveUser() {
  if (!userForm.value.name.trim()) return ElMessage.error('请填写名称')
  if (editingId.value == null) await api('POST', '/users', userForm.value)
  else await api('PUT', `/users/${editingId.value}`, userForm.value)
  userDialog.value = false
  ElMessage.success('已保存')
  await load()
}

async function topUp(u: User) {
  const { value } = await ElMessageBox.prompt(`给「${u.name}」充值（美元，填负数可冲正）`, '充值', {
    inputPattern: /^-?\d+(\.\d+)?$/, inputErrorMessage: '请输入数字',
  })
  if (Number(value) === 0) return ElMessage.error('金额不能为 0')
  const { balance } = await api<{ balance: number }>('POST', `/users/${u.id}/topup`, { amount: Number(value) })
  ElMessage.success(`当前余额 ${fmtUsd(balance)}`)
  await load()
}

async function openKeys(u: User) {
  keysUser.value = u
  keys.value = await api<Key[]>('GET', `/users/${u.id}/keys`)
}

function openCreateKey() {
  editingKeyId.value = null
  keyForm.value = { name: '', limited: false, rpmLimit: 60 }
  keyDialog.value = true
}

function openEditKey(k: Key) {
  editingKeyId.value = k.id
  keyForm.value = { name: k.name ?? '', limited: k.rpmLimit != null, rpmLimit: k.rpmLimit ?? 60 }
  keyDialog.value = true
}

async function saveKey() {
  const body = { name: keyForm.value.name.trim() || null, rpmLimit: keyForm.value.limited ? keyForm.value.rpmLimit : null }
  if (editingKeyId.value == null) {
    const res = await api<{ key: string }>('POST', `/users/${keysUser.value!.id}/keys`, body)
    newKey.value = res.key
  } else {
    await api('PUT', `/keys/${editingKeyId.value}`, body)
    ElMessage.success('已保存，立即生效')
  }
  keyDialog.value = false
  await openKeys(keysUser.value!)
}

async function disableKey(k: Key) {
  await ElMessageBox.confirm(`停用密钥 ${k.keyPrefix}…？停用后立即不能调用。`, '确认', { type: 'warning' })
  await api('DELETE', `/keys/${k.id}`)
  await openKeys(keysUser.value!)
}

async function copy(text: string) {
  await navigator.clipboard.writeText(text)
  ElMessage.success('已复制')
}
</script>

<template>
  <section class="panel">
  <div class="toolbar">
    <el-button type="primary" @click="openCreate">新增用户</el-button>
  </div>

  <el-table :data="rows" v-loading="loading" empty-text="还没有用户">
    <el-table-column prop="id" label="ID" width="60" />
    <el-table-column prop="name" label="名称" min-width="140" />
    <el-table-column label="余额" width="150">
      <template #default="{ row }">
        <span :style="{ color: Number(row.balance) <= 0 ? 'var(--el-color-danger)' : '' }">{{ fmtUsd(row.balance) }}</span>
      </template>
    </el-table-column>
    <el-table-column label="倍率" width="80"><template #default="{ row }">{{ Number(row.groupRatio) }}</template></el-table-column>
    <el-table-column label="创建时间" width="170"><template #default="{ row }">{{ fmtTime(row.createdAt) }}</template></el-table-column>
    <el-table-column label="操作" width="200">
      <template #default="{ row }">
        <el-button link type="primary" @click="topUp(row)">充值</el-button>
        <el-button link type="primary" @click="openKeys(row)">密钥</el-button>
        <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
      </template>
    </el-table-column>
  </el-table>

  <el-dialog append-to-body v-model="userDialog" :title="editingId == null ? '新增用户' : '编辑用户'" width="420px">
    <el-form label-width="80px">
      <el-form-item label="名称" required><el-input v-model="userForm.name" /></el-form-item>
      <el-form-item label="倍率">
        <el-input-number v-model="userForm.groupRatio" :min="0" :precision="2" :step="0.1" />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="userDialog = false">取消</el-button>
      <el-button type="primary" @click="saveUser">保存</el-button>
    </template>
  </el-dialog>

  <el-drawer append-to-body :model-value="keysUser != null" @close="keysUser = null; newKey = ''"
    :title="`「${keysUser?.name}」的密钥`" size="560px">
    <el-alert v-if="newKey" type="success" :closable="false" style="margin-bottom: 16px"
      title="新密钥只显示这一次，请现在复制保存">
      <div class="new-key">
        <code>{{ newKey }}</code>
        <el-button size="small" @click="copy(newKey)">复制</el-button>
      </div>
    </el-alert>
    <el-button type="primary" @click="openCreateKey" style="margin-bottom: 12px">新建密钥</el-button>
    <el-table :data="keys" empty-text="还没有密钥">
      <el-table-column label="密钥" width="130"><template #default="{ row }">{{ row.keyPrefix }}…</template></el-table-column>
      <el-table-column prop="name" label="备注" />
      <el-table-column label="每分钟上限" width="100">
        <template #default="{ row }">{{ row.rpmLimit ?? '不限' }}</template>
      </el-table-column>
      <el-table-column label="状态" width="80">
        <template #default="{ row }">
          <el-tag :type="row.enabled ? 'success' : 'info'">{{ row.enabled ? '启用' : '已停用' }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="110">
        <template #default="{ row }">
          <template v-if="row.enabled">
            <el-button link type="primary" @click="openEditKey(row)">编辑</el-button>
            <el-button link type="danger" @click="disableKey(row)">停用</el-button>
          </template>
        </template>
      </el-table-column>
    </el-table>
  </el-drawer>

  <el-dialog v-model="keyDialog" :title="editingKeyId == null ? '新建密钥' : '编辑密钥'" width="420px" append-to-body>
    <el-form label-width="96px">
      <el-form-item label="备注">
        <el-input v-model="keyForm.name" placeholder="可选，比如用在哪台机器" />
      </el-form-item>
      <el-form-item label="限制请求数">
        <el-switch v-model="keyForm.limited" />
      </el-form-item>
      <el-form-item v-if="keyForm.limited" label="每分钟上限">
        <el-input-number v-model="keyForm.rpmLimit" :min="1" :step="10" />
        <span class="unit">次 / 分钟</span>
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="keyDialog = false">取消</el-button>
      <el-button type="primary" @click="saveKey">保存</el-button>
    </template>
  </el-dialog>
  </section>
</template>

<style scoped>
.new-key { display: flex; gap: 8px; align-items: center; margin-top: 6px; }
.new-key code { word-break: break-all; }
.unit { margin-left: 8px; color: var(--el-text-color-secondary); }
</style>
