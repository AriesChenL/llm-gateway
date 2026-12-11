<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api } from '../api'
import { useLookups } from '../lookups'

interface Price {
  name: string; inputPrice: number; outputPrice: number; cacheReadPrice: number; cacheWritePrice: number
}

const rows = ref<Price[]>([])
const loading = ref(false)
const dialog = ref(false)
const editing = ref(false)
const form = ref(blank())

function blank() {
  return { name: '', inputPrice: 0, outputPrice: 0, cacheReadPrice: 0, cacheWritePrice: 0 }
}

async function load() {
  loading.value = true
  try {
    rows.value = await api<Price[]>('GET', '/models')
  } finally {
    loading.value = false
  }
}
const route = useRoute()
const router = useRouter()
const { refresh: refreshLookups } = useLookups()

onMounted(async () => {
  await load()
  // 命令面板「新增模型价格」带过来的
  if (route.query.action === 'new') {
    router.replace({ query: {} })
    openCreate()
  }
})

function openCreate() {
  editing.value = false
  form.value = blank()
  dialog.value = true
}

function openEdit(p: Price) {
  editing.value = true
  form.value = { name: p.name, inputPrice: Number(p.inputPrice), outputPrice: Number(p.outputPrice),
    cacheReadPrice: Number(p.cacheReadPrice), cacheWritePrice: Number(p.cacheWritePrice) }
  dialog.value = true
}

async function save() {
  if (!form.value.name.trim()) return ElMessage.error('请填写模型名')
  await api('PUT', '/models', { ...form.value, name: form.value.name.trim() })
  dialog.value = false
  ElMessage.success('已保存')
  await Promise.all([load(), refreshLookups()])
}

async function remove(p: Price) {
  await ElMessageBox.confirm(`删除「${p.name}」的价格？删除后这个模型的请求会被拒绝。`, '确认', { type: 'warning' })
  await api('DELETE', `/models?name=${encodeURIComponent(p.name)}`)
  await load()
}

const usd = (v: number) => '$' + Number(v)
</script>

<template>
  <section class="panel">
  <div class="toolbar">
    <el-button type="primary" @click="openCreate">新增模型价格</el-button>
    <span class="hint">单位：美元 / 百万 token，按对外模型名计价，再乘以用户倍率。没有价格的模型不能调用。</span>
  </div>

  <el-table :data="rows" v-loading="loading" empty-text="还没有配置价格">
    <el-table-column prop="name" label="模型" min-width="160" />
    <el-table-column label="输入" width="110"><template #default="{ row }">{{ usd(row.inputPrice) }}</template></el-table-column>
    <el-table-column label="输出" width="110"><template #default="{ row }">{{ usd(row.outputPrice) }}</template></el-table-column>
    <el-table-column label="缓存读" width="110"><template #default="{ row }">{{ usd(row.cacheReadPrice) }}</template></el-table-column>
    <el-table-column label="缓存写" width="110"><template #default="{ row }">{{ usd(row.cacheWritePrice) }}</template></el-table-column>
    <el-table-column label="操作" width="130">
      <template #default="{ row }">
        <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
        <el-button link type="danger" @click="remove(row)">删除</el-button>
      </template>
    </el-table-column>
  </el-table>

  <el-dialog append-to-body v-model="dialog" :title="editing ? '编辑价格' : '新增模型价格'" width="460px">
    <el-form label-width="96px">
      <el-form-item label="模型名" required><el-input v-model="form.name" :disabled="editing" /></el-form-item>
      <el-form-item label="输入"><el-input-number v-model="form.inputPrice" :min="0" :precision="4" :step="0.1" /></el-form-item>
      <el-form-item label="输出"><el-input-number v-model="form.outputPrice" :min="0" :precision="4" :step="0.1" /></el-form-item>
      <el-form-item label="缓存读"><el-input-number v-model="form.cacheReadPrice" :min="0" :precision="4" :step="0.1" /></el-form-item>
      <el-form-item label="缓存写"><el-input-number v-model="form.cacheWritePrice" :min="0" :precision="4" :step="0.1" /></el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="dialog = false">取消</el-button>
      <el-button type="primary" @click="save">保存</el-button>
    </template>
  </el-dialog>
  </section>
</template>

<style scoped>
.hint { color: var(--el-text-color-secondary); font-size: 13px; }
</style>
