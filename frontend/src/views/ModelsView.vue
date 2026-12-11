<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api } from '../api'
import { useLookups } from '../lookups'

/** 模型目录的一项：统一的对外模型名、价格（未定价时为 null）、别名，以及由哪些渠道提供。 */
interface Deployment { channelId: number; channelName: string; upstreamModel: string; enabled: boolean }
interface CatalogModel {
  name: string; inputPrice: number | null; outputPrice: number | null; cacheReadPrice: number | null
  cacheWritePrice: number | null; aliases: string[]; deployments: Deployment[]
}

const route = useRoute()
const router = useRouter()
const { refresh: refreshLookups } = useLookups()
const rows = ref<CatalogModel[]>([])
const loading = ref(false)
const dialog = ref(false)
const editing = ref(false)
const form = ref(blank())

function blank() {
  return { name: '', aliases: [] as string[], priced: true, inputPrice: 0, outputPrice: 0, cacheReadPrice: 0, cacheWritePrice: 0 }
}

async function load() {
  loading.value = true
  try {
    rows.value = await api<CatalogModel[]>('GET', '/models')
  } finally {
    loading.value = false
  }
}

onMounted(async () => {
  await load()
  // 命令面板「新增模型」带过来的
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

function openEdit(m: CatalogModel) {
  editing.value = true
  form.value = {
    name: m.name, aliases: [...m.aliases], priced: m.inputPrice != null,
    inputPrice: Number(m.inputPrice ?? 0), outputPrice: Number(m.outputPrice ?? 0),
    cacheReadPrice: Number(m.cacheReadPrice ?? 0), cacheWritePrice: Number(m.cacheWritePrice ?? 0),
  }
  dialog.value = true
}

async function save() {
  const f = form.value
  if (!f.name.trim()) return ElMessage.error('请填写对外模型名')
  const prices = f.priced
    ? { inputPrice: f.inputPrice, outputPrice: f.outputPrice, cacheReadPrice: f.cacheReadPrice, cacheWritePrice: f.cacheWritePrice }
    : {}
  await api('PUT', '/models', { name: f.name.trim(), aliases: f.aliases.map((a) => a.trim()).filter(Boolean), ...prices })
  dialog.value = false
  ElMessage.success('已保存，立即生效')
  await Promise.all([load(), refreshLookups()])
}

async function remove(m: CatalogModel) {
  await ElMessageBox.confirm(`从目录里删除「${m.name}」？它的别名也会一起删掉。`, '确认', { type: 'warning' })
  await api('DELETE', `/models?name=${encodeURIComponent(m.name)}`)
  await Promise.all([load(), refreshLookups()])
}

const usd = (v: number | null) => (v == null ? '-' : '$' + Number(v))
</script>

<template>
  <section class="panel">
    <div class="toolbar">
      <el-button type="primary" @click="openCreate">新增模型</el-button>
      <span class="hint">调用方只用这里的统一名（或别名）。各渠道对同一个模型的叫法不同时，在渠道里填「上游模型名」即可。</span>
    </div>

    <el-table :data="rows" v-loading="loading" empty-text="模型目录是空的，先添加一个对外模型">
      <el-table-column label="对外模型" min-width="170">
        <template #default="{ row }">
          <div class="name">
            <span class="mono">{{ row.name }}</span>
            <el-tag v-if="row.inputPrice == null" type="warning" size="small">未定价，调用会被拒绝</el-tag>
          </div>
          <div v-if="row.aliases.length" class="aliases">
            别名：<span v-for="a in row.aliases" :key="a" class="alias mono">{{ a }}</span>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="价格（美元 / 百万 token）" min-width="210">
        <template #default="{ row }">
          <div v-if="row.inputPrice != null" class="prices num">
            <span>输入 {{ usd(row.inputPrice) }}</span><span>输出 {{ usd(row.outputPrice) }}</span>
            <span>缓存读 {{ usd(row.cacheReadPrice) }}</span><span>缓存写 {{ usd(row.cacheWritePrice) }}</span>
          </div>
          <span v-else class="muted">-</span>
        </template>
      </el-table-column>
      <el-table-column label="由哪些渠道提供（上游叫法）" min-width="280">
        <template #default="{ row }">
          <span v-if="!row.deployments.length" class="muted">还没有渠道提供，去「渠道」里添加</span>
          <el-tag v-for="d in row.deployments" :key="d.channelId" :type="d.enabled ? 'info' : ''" :class="{ off: !d.enabled }"
            class="deploy-tag">
            {{ d.channelName }}<template v-if="d.upstreamModel !== row.name"> · <span class="mono">{{ d.upstreamModel }}</span></template>
            <template v-if="!d.enabled">（已停用）</template>
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="120">
        <template #default="{ row }">
          <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
          <el-button link type="danger" @click="remove(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog append-to-body v-model="dialog" :title="editing ? '编辑模型' : '新增模型'" width="500px">
      <el-form label-width="96px">
        <el-form-item label="对外模型名" required>
          <el-input v-model="form.name" :disabled="editing" placeholder="比如 claude-sonnet-4.5" />
        </el-form-item>
        <el-form-item label="别名">
          <el-select v-model="form.aliases" multiple filterable allow-create default-first-option :reserve-keyword="false"
            placeholder="输入别名后回车，可多个" style="width: 100%" aria-label="别名" />
          <div class="form-hint">调用方用别名请求时按这个模型处理，计费和统计都记在统一名上</div>
        </el-form-item>
        <el-form-item label="定价">
          <el-switch v-model="form.priced" />
          <span class="form-hint inline">{{ form.priced ? '' : '未定价的模型调用会被拒绝' }}</span>
        </el-form-item>
        <template v-if="form.priced">
          <el-form-item label="输入"><el-input-number v-model="form.inputPrice" :min="0" :precision="4" :step="0.1" /></el-form-item>
          <el-form-item label="输出"><el-input-number v-model="form.outputPrice" :min="0" :precision="4" :step="0.1" /></el-form-item>
          <el-form-item label="缓存读"><el-input-number v-model="form.cacheReadPrice" :min="0" :precision="4" :step="0.1" /></el-form-item>
          <el-form-item label="缓存写"><el-input-number v-model="form.cacheWritePrice" :min="0" :precision="4" :step="0.1" /></el-form-item>
        </template>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.name { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.aliases { margin-top: 4px; font-size: 12px; color: var(--ink-3); }
.alias { display: inline-block; white-space: nowrap; margin-right: 8px; color: var(--ink-2); }
.prices { display: grid; grid-template-columns: auto auto; gap: 2px 14px; font-size: 12.5px; color: var(--ink-2); }
.muted { color: var(--ink-3); font-size: 13px; }
.deploy-tag { margin: 2px 4px 2px 0; height: auto; white-space: normal; line-height: 1.4; padding: 2px 8px; }
.deploy-tag.off { opacity: 0.55; }
.form-hint { font-size: 12px; color: var(--ink-3); line-height: 1.4; margin-top: 4px; }
.form-hint.inline { margin: 0 0 0 10px; }
</style>
