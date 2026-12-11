<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { FormInstance, FormRules } from 'element-plus'
import { PhPlus, PhInfo, PhWarning } from '@phosphor-icons/vue'
import { api } from '../api'
import { toast, confirmDanger } from '../notify'
import { useLookups } from '../lookups'
import StatusBadge from '../components/StatusBadge.vue'
import TableSkeleton from '../components/TableSkeleton.vue'
import EmptyState from '../components/EmptyState.vue'

/** 模型目录的一项：统一的对外模型名、价格（未定价时为 null）、别名，以及由哪些渠道提供。 */
interface Deployment { channelId: number; channelName: string; upstreamModel: string; enabled: boolean }
interface CatalogModel {
  name: string; inputPrice: number | null; outputPrice: number | null; cacheReadPrice: number | null
  cacheWritePrice: number | null; aliases: string[]; deployments: Deployment[]
}

const PRICE_FIELDS = [
  { key: 'inputPrice', label: '输入 (Input)' },
  { key: 'outputPrice', label: '输出 (Output)' },
  { key: 'cacheReadPrice', label: '缓存读 (Cache Read)' },
  { key: 'cacheWritePrice', label: '缓存写 (Cache Write)' },
] as const

const route = useRoute()
const router = useRouter()
const { refresh: refreshLookups } = useLookups()
const rows = ref<CatalogModel[]>([])
const loading = ref(true)
const dialog = ref(false)
const saving = ref(false)
const editing = ref(false)
const formRef = ref<FormInstance>()
const form = ref(blank())

function blank() {
  return { name: '', aliases: [] as string[], priced: true,
    inputPrice: '0', outputPrice: '0', cacheReadPrice: '0', cacheWritePrice: '0' }
}

const priceRule = { validator: (_: unknown, v: string, cb: (e?: Error) => void) =>
  (!form.value.priced || (v !== '' && Number(v) >= 0) ? cb() : cb(new Error('请输入不小于 0 的价格'))), trigger: 'blur' }
const rules: FormRules = {
  name: [{ required: true, message: '请填写对外模型名', trigger: 'blur' }],
  inputPrice: [priceRule], outputPrice: [priceRule], cacheReadPrice: [priceRule], cacheWritePrice: [priceRule],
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
  formRef.value?.clearValidate()
}

function openEdit(m: CatalogModel) {
  editing.value = true
  const s = (v: number | null) => String(Number(v ?? 0))
  form.value = { name: m.name, aliases: [...m.aliases], priced: m.inputPrice != null,
    inputPrice: s(m.inputPrice), outputPrice: s(m.outputPrice), cacheReadPrice: s(m.cacheReadPrice), cacheWritePrice: s(m.cacheWritePrice) }
  dialog.value = true
  formRef.value?.clearValidate()
}

async function save() {
  if (!(await formRef.value?.validate().catch(() => false))) return
  const f = form.value
  const prices = f.priced ? { inputPrice: Number(f.inputPrice), outputPrice: Number(f.outputPrice),
    cacheReadPrice: Number(f.cacheReadPrice), cacheWritePrice: Number(f.cacheWritePrice) } : {}
  saving.value = true
  try {
    await api('PUT', '/models', { name: f.name.trim(), aliases: f.aliases.map((a) => a.trim()).filter(Boolean), ...prices })
    dialog.value = false
    toast.success(`模型「${f.name.trim()}」已保存，立即生效`)
    await Promise.all([load(), refreshLookups()])
  } finally {
    saving.value = false
  }
}

async function remove(m: CatalogModel) {
  await confirmDanger(`确认从目录删除「${m.name}」？`, '它的别名会一起删除，之后用这个名字或别名的请求会返回「模型不存在」。还有渠道在提供它时无法删除。')
  await api('DELETE', `/models?name=${encodeURIComponent(m.name)}`)
  toast.success(`模型「${m.name}」已删除`)
  await Promise.all([load(), refreshLookups()])
}

/** 价格最多保留到有意义的位数：$3.00、$0.125、$0.375。 */
const usd = (v: number | null) => {
  const n = Number(v ?? 0)
  const digits = Math.max(2, (String(n).split('.')[1] ?? '').length)
  return '$' + n.toFixed(Math.min(digits, 4))
}
</script>

<template>
  <section class="panel">
    <Teleport to="#page-actions" defer>
      <el-button type="primary" @click="openCreate"><PhPlus :size="14" weight="bold" />新增模型</el-button>
    </Teleport>

    <div class="info-strip">
      <PhInfo :size="14" />调用方统一使用此处定义的模型名或别名；不同上游渠道的差异化命名在「渠道」页分别映射。价格单位为美元 / 百万 Token。
    </div>

    <TableSkeleton v-if="loading && !rows.length" :cols="4" :rows="4" />
    <EmptyState v-else-if="!rows.length" title="模型目录是空的" description="先添加一个对外模型（统一名），再到「渠道」里配置哪些上游提供它。">
      <el-button type="primary" @click="openCreate"><PhPlus :size="13" />新增模型</el-button>
    </EmptyState>
    <el-table v-else :data="rows">
      <el-table-column label="对外模型 / 别名" min-width="230">
        <template #default="{ row }">
          <div class="name"><b class="mono">{{ row.name }}</b></div>
          <StatusBadge v-if="row.inputPrice == null" kind="warn" label="未定价" class="unpriced" />
          <div v-if="row.aliases.length" class="aliases">
            <span class="lbl">别名</span><span v-for="a in row.aliases" :key="a" class="alias mono">{{ a }}</span>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="价格（美元 / 1M Token）" min-width="250">
        <template #default="{ row }">
          <div v-if="row.inputPrice != null" class="prices">
            <span class="k">输入</span><b class="num">{{ usd(row.inputPrice) }}</b>
            <span class="k">输出</span><b class="num">{{ usd(row.outputPrice) }}</b>
            <span class="k">缓存读</span><span class="num">{{ usd(row.cacheReadPrice) }}</span>
            <span class="k">缓存写</span><span class="num">{{ usd(row.cacheWritePrice) }}</span>
          </div>
          <span v-else class="unpriced-text"><PhWarning :size="13" />未定价（调用会被拒绝）</span>
        </template>
      </el-table-column>
      <el-table-column label="提供渠道（渠道名 · 上游名）" min-width="320">
        <template #default="{ row }">
          <span v-if="!row.deployments.length" class="muted small">暂无渠道提供，请前往「渠道」页绑定</span>
          <div class="chips">
            <span v-for="d in row.deployments" :key="d.channelId" class="chip" :class="{ off: !d.enabled }">
              <i class="dot" />{{ d.channelName }} · <span class="mono">{{ d.upstreamModel }}</span>
              <span v-if="!d.enabled" class="small">已停用</span>
            </span>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="110" align="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
          <el-button link type="danger" @click="remove(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog append-to-body v-model="dialog" :title="editing ? '编辑模型' : '新增模型'" width="540px">
      <el-form ref="formRef" :model="form" :rules="rules" label-width="88px" @submit.prevent>
        <el-form-item label="对外模型名" prop="name">
          <el-input v-model="form.name" :disabled="editing" class="mono-input" placeholder="比如 claude-sonnet-4.5" />
        </el-form-item>
        <el-form-item label="调用别名">
          <el-select v-model="form.aliases" multiple filterable allow-create default-first-option :reserve-keyword="false"
            placeholder="输入别名按回车添加…" class="mono-input" style="width: 100%" aria-label="别名" />
          <div class="form-hint">请求传入任意别名时，网关将自动映射至该对外模型并记录原请求名</div>
        </el-form-item>
        <el-form-item label="启用定价">
          <el-switch v-model="form.priced" />
          <span class="switch-text">{{ form.priced ? '按每百万 Token（USD）计费' : '未定价的模型调用会被拒绝' }}</span>
        </el-form-item>
        <el-form-item v-if="form.priced" label="单价配置">
          <div class="price-box">
            <el-form-item v-for="f in PRICE_FIELDS" :key="f.key" :prop="f.key" :label="f.label" label-position="top">
              <el-input v-model="form[f.key]" class="mono-input" inputmode="decimal">
                <template #prefix>$</template>
                <template #suffix>/1M</template>
              </el-input>
            </el-form-item>
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存模型</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.name b { font-size: 13px; }
.unpriced { margin-top: 6px; }
.aliases { margin-top: 6px; display: flex; flex-wrap: wrap; gap: 4px; align-items: center; }
.aliases .lbl { font-size: 11.5px; color: var(--text-tertiary); margin-right: 2px; }
.alias { font-size: 11px; padding: 2px 6px; border-radius: var(--r-sm); background: var(--surface-recessed); border: 1px solid var(--border-subtle); white-space: nowrap; }
.prices { display: grid; grid-template-columns: auto 64px auto 64px; gap: 4px 12px; align-items: baseline; font-size: 12.5px; }
.prices .k { color: var(--text-tertiary); font-size: 12px; }
.prices .num { text-align: right; }
.unpriced-text { display: inline-flex; align-items: center; gap: 6px; color: var(--warn-text); font-size: 12.5px; }
.chips { display: flex; flex-direction: column; align-items: flex-start; gap: 4px; }
.chip { display: inline-flex; align-items: center; gap: 6px; font-size: 12px; padding: 3px 8px; border-radius: var(--r-sm);
  background: var(--surface-recessed); border: 1px solid var(--border-subtle); }
.chip .dot { width: 6px; height: 6px; border-radius: 50%; background: var(--ok-solid); }
.chip.off { color: var(--text-tertiary); border-style: dashed; }
.chip.off .dot { background: var(--text-disabled); }
.small { font-size: 11px; }
.form-hint { font-size: 11.5px; color: var(--text-tertiary); line-height: 1.5; margin-top: 4px; }
.switch-text { margin-left: 10px; font-size: 12.5px; color: var(--text-secondary); }
.price-box { width: 100%; display: grid; grid-template-columns: 1fr 1fr; gap: 0 12px; padding: 12px 12px 0; border-radius: var(--r-lg);
  background: var(--surface-recessed); border: 1px solid var(--border-subtle); box-sizing: border-box; }
.price-box :deep(.el-form-item__label) { font-size: 11.5px; padding-bottom: 4px; line-height: 1.3; }
.mono-input :deep(.el-input__inner), .mono-input :deep(.el-select__selected-item) { font-family: var(--font-mono); }
</style>
