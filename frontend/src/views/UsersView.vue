<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api, fmtTime, fmtUsd } from '../api'
import { useLookups } from '../lookups'

interface User { id: number; name: string; balance: number; groupRatio: number; createdAt: string }

const route = useRoute()
const router = useRouter()
const { lookups, ensure, refresh } = useLookups()
const rows = ref<User[]>([])
const loading = ref(false)

const userDialog = ref(false)
const editingId = ref<number | null>(null)
const userForm = ref({ name: '', groupRatio: 1 })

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
  await Promise.all([load(), refresh()])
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

const keyCount = (u: User) => lookups.keys.filter((k) => k.userId === u.id).length
const openKeys = (u: User) => router.push({ path: '/keys', query: { userId: String(u.id) } })
const openTraces = (u: User) => router.push({ path: '/logs', query: { userId: String(u.id), range: '7d' } })
</script>

<template>
  <section class="panel">
    <div class="toolbar">
      <el-button type="primary" @click="openCreate">新增用户</el-button>
      <span class="hint">倍率乘在每次扣费上；余额不大于 0 时请求会被拒绝</span>
    </div>

    <el-table :data="rows" v-loading="loading" empty-text="还没有用户，点「新增用户」开始">
      <el-table-column prop="id" label="ID" width="60" />
      <el-table-column prop="name" label="名称" min-width="140" />
      <el-table-column label="余额" width="150">
        <template #default="{ row }">
          <span class="num" :class="{ bad: Number(row.balance) <= 0 }">{{ fmtUsd(row.balance) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="倍率" width="80"><template #default="{ row }">{{ Number(row.groupRatio) }}</template></el-table-column>
      <el-table-column label="创建时间" width="170"><template #default="{ row }">{{ fmtTime(row.createdAt) }}</template></el-table-column>
      <el-table-column label="操作" width="280">
        <template #default="{ row }">
          <el-button link type="primary" @click="topUp(row)">充值</el-button>
          <el-button link type="primary" @click="openKeys(row)">密钥（{{ keyCount(row) }}）</el-button>
          <el-button link type="primary" @click="openTraces(row)">查看 Trace</el-button>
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
  </section>
</template>

<style scoped>
.bad { color: var(--el-color-danger); }
</style>
