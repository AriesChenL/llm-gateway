<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { FormInstance, FormRules } from 'element-plus'
import { PhPlus, PhInfo, PhWarning, PhMagnifyingGlass } from '@phosphor-icons/vue'
import { api, type Model, type ModelUpsert } from '../api'
import { toast, confirmDanger } from '../notify'
import { useLookups } from '../lookups'
import { useClientPagination } from '../composables/useClientPagination'
import { useResizableColumns } from '../composables/useResizableColumns'
import {
  fmtMultiplier,
  formatDaysSummary,
  formatTierRange,
  formatUsdPrice,
  getPricingBadges,
  hasAdvancedPricing,
  isCrossMidnight,
} from '../utils/pricing'
import StatusBadge from '../components/StatusBadge.vue'
import TableSkeleton from '../components/TableSkeleton.vue'
import EmptyState from '../components/EmptyState.vue'
import AppPagination from '../components/AppPagination.vue'
import ModelPricingEditor, { type PricingEditorData } from '../components/ModelPricingEditor.vue'

type CatalogModel = Model

const route = useRoute()
const router = useRouter()
const { refresh: refreshLookups } = useLookups()
const rows = ref<CatalogModel[]>([])
const loading = ref(true)
const search = ref('')

const filtered = computed(() => {
  const q = search.value.trim().toLowerCase()
  if (!q) return rows.value
  return rows.value.filter((m) =>
    m.name.toLowerCase().includes(q)
    || m.aliases.some((a) => a.toLowerCase().includes(q))
    || m.deployments.some((d) => d.channelName.toLowerCase().includes(q) || d.upstreamModel.toLowerCase().includes(q)),
  )
})

const { page, pageSize, total, pagedRows, resetPage, pageSizes } = useClientPagination(filtered)
const { colWidth, headerCellClass, onHeaderMouseMove, onHeaderMouseDown, onHeaderDragend, onHeaderDblClick } = useResizableColumns('models')
watch(search, resetPage)

const dialog = ref(false)
const saving = ref(false)
const editing = ref(false)
const formRef = ref<FormInstance>()
const pricingEditorRef = ref<InstanceType<typeof ModelPricingEditor> | null>(null)
const pendingEditorData = ref<PricingEditorData | null>(null)
const pricingExpanded = ref(false)
const form = ref(blank())

const dialogWidth = computed(() =>
  form.value.priced && pricingExpanded.value ? 'min(760px, calc(100vw - 32px))' : '560px',
)

watch(pricingEditorRef, (editor) => {
  if (editor && pendingEditorData.value) {
    editor.load(pendingEditorData.value)
    pendingEditorData.value = null
  }
})

function blank() {
  return { name: '', aliases: [] as string[], priced: true }
}

const rules: FormRules = {
  name: [{ required: true, message: '请填写对外模型名', trigger: 'blur' }],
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
  if (route.query.action === 'new') {
    router.replace({ query: {} })
    openCreate()
  }
})

function initEditor(data: PricingEditorData) {
  pendingEditorData.value = data
  nextTick(() => {
    if (pricingEditorRef.value && pendingEditorData.value) {
      pricingEditorRef.value.load(pendingEditorData.value)
      pendingEditorData.value = null
    }
  })
}

function openCreate() {
  editing.value = false
  form.value = blank()
  pricingExpanded.value = false
  dialog.value = true
  formRef.value?.clearValidate()
  initEditor({
    inputPrice: 0,
    outputPrice: 0,
    cacheReadPrice: 0,
    cacheWritePrice: 0,
    pricingRules: null,
  })
}

function openEdit(m: CatalogModel) {
  editing.value = true
  const isPriced = m.inputPrice != null || hasAdvancedPricing(m.pricingRules)
  form.value = { name: m.name, aliases: [...m.aliases], priced: isPriced }
  pricingExpanded.value = hasAdvancedPricing(m.pricingRules)
  dialog.value = true
  formRef.value?.clearValidate()
  initEditor({
    inputPrice: m.inputPrice,
    outputPrice: m.outputPrice,
    cacheReadPrice: m.cacheReadPrice,
    cacheWritePrice: m.cacheWritePrice,
    pricingRules: m.pricingRules ?? null,
  })
}

async function save() {
  if (!(await formRef.value?.validate().catch(() => false))) return
  const f = form.value
  let payload: ModelUpsert = {
    name: f.name.trim(),
    aliases: f.aliases.map((a) => a.trim()).filter(Boolean),
    pricingRules: null,
  }

  if (f.priced && pricingEditorRef.value) {
    const check = pricingEditorRef.value.validate()
    if (!check.valid) {
      toast.error(check.firstError ?? '请检查定价规则配置')
      return
    }
    const pricing = pricingEditorRef.value.getPayload()
    payload = { ...payload, ...pricing }
  }

  saving.value = true
  try {
    await api('PUT', '/models', payload)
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

const usd = (v: number | null) => formatUsdPrice(v)

function overrideSummary(w: NonNullable<NonNullable<CatalogModel['pricingRules']>['timeWindows']>[number]): string {
  const parts: string[] = []
  if (w.inputPrice != null) parts.push(`入 ${usd(w.inputPrice)}`)
  if (w.outputPrice != null) parts.push(`出 ${usd(w.outputPrice)}`)
  if (w.cacheReadPrice != null) parts.push(`缓读 ${usd(w.cacheReadPrice)}`)
  if (w.cacheWritePrice != null) parts.push(`缓写 ${usd(w.cacheWritePrice)}`)
  return parts.length ? parts.join(' · ') : '沿用基础/阶梯价'
}
</script>

<template>
  <section class="panel">
    <Teleport to="#page-actions" defer>
      <el-button type="primary" @click="openCreate"><PhPlus :size="15" weight="bold" />新增模型</el-button>
    </Teleport>

    <div class="panel-toolbar">
      <div class="toolbar-title">
        <h2>模型目录</h2>
        <span class="toolbar-count num">共 {{ rows.length }} 个模型</span>
      </div>
      <div class="toolbar-right">
        <el-input v-model="search" placeholder="搜索模型名、别名或渠道…" clearable class="w-search">
          <template #prefix><PhMagnifyingGlass :size="14" /></template>
        </el-input>
      </div>
    </div>

    <div class="info-strip">
      <PhInfo :size="14" />调用方统一使用此处定义的模型名或别名；不同上游渠道的差异化命名在「渠道」页分别映射。价格单位为美元 / 百万 Token，支持上下文长度阶梯与分时峰谷定价。
    </div>

    <TableSkeleton v-if="loading && !rows.length" :cols="4" :rows="4" />
    <EmptyState v-else-if="!rows.length" title="模型目录是空的" description="先添加一个对外模型（统一名），再到「渠道」里配置哪些上游提供它。">
      <el-button type="primary" @click="openCreate"><PhPlus :size="14" />新增模型</el-button>
    </EmptyState>
    <EmptyState v-else-if="!filtered.length" title="没有匹配的模型" description="调整搜索关键词后再试。">
      <el-button @click="search = ''">清空搜索</el-button>
    </EmptyState>
    <el-table v-else :data="pagedRows" border :fit="true"
      :header-cell-class-name="headerCellClass" @mousemove="onHeaderMouseMove" @mousedown.capture="onHeaderMouseDown"
      @header-dragend="onHeaderDragend" @dblclick="onHeaderDblClick">
      <el-table-column column-key="name" label="对外模型 / 别名" :width="colWidth('name')" min-width="236">
        <template #default="{ row }">
          <div class="name"><span class="mono model-name cell-ellipsis" :title="row.name">{{ row.name }}</span></div>
          <StatusBadge v-if="row.inputPrice == null && !hasAdvancedPricing(row.pricingRules)" kind="warn" label="未定价" class="unpriced" />
          <div v-if="row.aliases.length" class="aliases">
            <span class="lbl">别名</span><span v-for="a in row.aliases" :key="a" class="alias mono">{{ a }}</span>
          </div>
        </template>
      </el-table-column>
      <el-table-column column-key="prices" label="价格（美元 / 1M Token）" :width="colWidth('prices')" min-width="300">
        <template #default="{ row }: { row: CatalogModel }">
          <template v-if="row.inputPrice != null || hasAdvancedPricing(row.pricingRules)">
            <div class="prices">
              <span class="k">输入</span><span class="num val-main">{{ usd(row.inputPrice) }}</span>
              <span class="k">输出</span><span class="num val-main">{{ usd(row.outputPrice) }}</span>
              <span class="k">缓存读</span><span class="num">{{ usd(row.cacheReadPrice) }}</span>
              <span class="k">缓存写</span><span class="num">{{ usd(row.cacheWritePrice) }}</span>
            </div>

            <!-- 仅含进阶定价规则时在价格下方呈现紧凑微徽章 + L3 实色悬停明细弹层 -->
            <el-popover
              v-if="hasAdvancedPricing(row.pricingRules)"
              trigger="hover"
              placement="top-start"
              :width="400"
              :show-after="120"
              popper-class="pricing-rule-popover"
            >
              <template #reference>
                <div class="rule-badges">
                  <span
                    v-for="b in getPricingBadges(row)"
                    :key="b.label"
                    class="rule-badge mono"
                    :class="`badge-${b.kind}`"
                  >
                    {{ b.label }}
                  </span>
                </div>
              </template>

              <div class="pop-content">
                <div v-if="row.pricingRules?.lengthTiers?.length" class="pop-section">
                  <div class="pop-sec-head">
                    <span class="pop-sec-title">上下文长度阶梯</span>
                    <span class="pop-pill pop-pill-tier">
                      {{ row.pricingRules.lengthTierMode === 'progressive' ? '超额累进' : '全量按档' }}
                    </span>
                  </div>
                  <div class="pop-tier-table mono">
                    <div class="pop-tier-row pop-tier-head">
                      <span>Prompt 区间</span><span>输入</span><span>输出</span><span>缓读</span><span>缓写</span>
                    </div>
                    <div
                      v-for="(t, i) in row.pricingRules.lengthTiers"
                      :key="i"
                      class="pop-tier-row"
                    >
                      <span class="pop-range">{{ formatTierRange(row.pricingRules.lengthTiers, i) }}</span>
                      <span>{{ usd(t.inputPrice) }}</span>
                      <span>{{ usd(t.outputPrice) }}</span>
                      <span>{{ usd(t.cacheReadPrice) }}</span>
                      <span>{{ usd(t.cacheWritePrice) }}</span>
                    </div>
                  </div>
                </div>

                <div v-if="row.pricingRules?.timeWindows?.length" class="pop-section">
                  <div class="pop-sec-head">
                    <span class="pop-sec-title">分时峰谷定价</span>
                    <span class="pop-pill pop-pill-tz mono">{{ row.pricingRules.timeZone || 'UTC' }}</span>
                  </div>
                  <div class="pop-win-list">
                    <div v-for="(w, i) in row.pricingRules.timeWindows" :key="i" class="pop-win-item">
                      <div class="pop-win-main">
                        <span class="pop-win-name">{{ w.name || `时段 ${i + 1}` }}</span>
                        <span class="pop-win-time mono">
                          {{ w.startTime }}–{{ isCrossMidnight(w.startTime, w.endTime) ? `次日 ${w.endTime}` : w.endTime }}
                        </span>
                        <span class="pop-win-days">{{ formatDaysSummary(w.daysOfWeek) }}</span>
                      </div>
                      <div class="pop-win-effect mono">
                        <template v-if="w.mode === 'multiplier'">
                          <span class="pop-mult" :class="{ surcharge: (w.multiplier ?? 1) > 1 }">{{ fmtMultiplier(w.multiplier) }}×</span>
                        </template>
                        <template v-else>
                          <span class="pop-override">{{ overrideSummary(w) }}</span>
                        </template>
                      </div>
                    </div>
                  </div>
                </div>

                <div
                  v-if="row.pricingRules?.lengthTiers?.length && row.pricingRules?.timeWindows?.length"
                  class="pop-stack-foot"
                >
                  叠加规则：先按总 Prompt Token 长度命中阶梯，再叠加首个命中的分时窗口。
                </div>
              </div>
            </el-popover>
          </template>
          <span v-else class="unpriced-text"><PhWarning :size="14" />未定价（调用会被拒绝）</span>
        </template>
      </el-table-column>
      <el-table-column column-key="deployments" label="提供渠道（渠道名 · 上游名）" :width="colWidth('deployments')" min-width="320">
        <template #default="{ row }">
          <span v-if="!row.deployments.length" class="muted small">暂无渠道提供，请前往「渠道」页绑定</span>
          <div class="chips">
            <span v-for="d in row.deployments" :key="d.channelId" class="chip" :class="{ off: !d.enabled }"
              :title="`${d.channelName} · ${d.upstreamModel}${d.enabled ? '' : '（已停用）'}`">
              <i class="dot" /><span class="chip-text">{{ d.channelName }} · <span class="mono">{{ d.upstreamModel }}</span></span>
              <span v-if="!d.enabled" class="small nowrap">已停用</span>
            </span>
          </div>
        </template>
      </el-table-column>
      <el-table-column column-key="actions" label="操作" width="148" align="right" header-align="right" fixed="right" :resizable="false">
        <template #default="{ row }">
          <div class="table-ops">
            <button type="button" class="op-btn" @click="openEdit(row)">编辑</button>
            <button type="button" class="op-btn danger" @click="remove(row)">删除</button>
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

    <el-dialog
      append-to-body
      v-model="dialog"
      :title="editing ? '编辑模型' : '新增模型'"
      :width="dialogWidth"
      class="model-dialog"
    >
      <el-form ref="formRef" :model="form" :rules="rules" label-width="88px" @submit.prevent>
        <el-form-item label="对外模型名" prop="name">
          <el-input v-model="form.name" :disabled="editing" class="mono-input" placeholder="比如 claude-sonnet-4.5" />
        </el-form-item>
        <el-form-item label="调用别名">
          <el-select v-model="form.aliases" multiple filterable allow-create default-first-option :reserve-keyword="false"
            placeholder="输入别名按回车添加…" class="mono-input" style="width: 100%" aria-label="别名" />
          <div class="form-hint">请求传入任意别名时，网关将自动映射至该对外模型并记录原请求名</div>
        </el-form-item>
        <el-form-item label="启用定价" class="priced-switch-item">
          <el-switch v-model="form.priced" />
          <span class="switch-text">{{ form.priced ? '按每百万 Token（USD）计费，支持长度阶梯与分时峰谷' : '未定价的模型调用会被拒绝' }}</span>
        </el-form-item>
      </el-form>

      <div v-show="form.priced" class="editor-divider">
        <ModelPricingEditor
          ref="pricingEditorRef"
          @expanded-change="pricingExpanded = $event"
        />
      </div>

      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存模型</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.w-search { width: 240px; }
.model-name {
  font-size: 14px;
  font-weight: 500;
  color: var(--text-primary);
}
.unpriced { margin-top: 6px; }
.aliases { margin-top: 6px; display: flex; flex-wrap: wrap; gap: 5px; align-items: center; }
.aliases .lbl { font-size: 12px; color: var(--text-tertiary); margin-right: 2px; }
.alias {
  font-size: 12px;
  padding: 2px 7px;
  border-radius: var(--r-sm);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
  white-space: nowrap;
}
.prices {
  display: grid;
  grid-template-columns: auto 68px auto 68px;
  gap: 4px 12px;
  align-items: baseline;
  font-size: 13px;
}
.prices .k { color: var(--text-tertiary); font-size: 12px; }
.prices .num { text-align: right; }
.prices .val-main { font-weight: 500; color: var(--text-primary); }

/* 价格列下方紧凑高级定价微徽章 */
.rule-badges {
  margin-top: 6px;
  display: inline-flex;
  flex-wrap: wrap;
  gap: 6px;
  cursor: pointer;
}
.rule-badge {
  display: inline-flex;
  align-items: center;
  height: 20px;
  padding: 0 7px;
  border-radius: 9999px;
  font-size: 11px;
  font-weight: 500;
  line-height: 14px;
  white-space: nowrap;
}
.badge-tier {
  background: var(--accent-soft);
  border: 1px solid var(--accent-border);
  color: var(--accent);
}
.badge-window-discount,
.badge-window-override {
  background: var(--ok-bg);
  border: 1px solid var(--ok-border);
  color: var(--ok-text);
}
.badge-window-surcharge {
  background: var(--warn-bg);
  border: 1px solid var(--warn-border);
  color: var(--warn-text);
}

.unpriced-text {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  color: var(--warn-text);
  font-size: 13px;
}
.chips { display: flex; flex-direction: column; align-items: flex-start; gap: 5px; min-width: 0; }
.chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  max-width: 100%;
  box-sizing: border-box;
  overflow: hidden;
  font-size: 12px;
  padding: 3px 9px;
  border-radius: var(--r-sm);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
}
.chip .dot { width: 6px; height: 6px; flex: none; border-radius: 50%; background: var(--ok-dot); }
.chip-text { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.nowrap { white-space: nowrap; flex: none; }
.chip.off { color: var(--text-tertiary); border-style: dashed; }
.chip.off .dot { background: var(--text-disabled); }
.small { font-size: 12px; }
.form-hint { font-size: 12px; color: var(--text-tertiary); line-height: 1.5; margin-top: 4px; }
.switch-text { margin-left: 10px; font-size: 13px; color: var(--text-secondary); }
.priced-switch-item { margin-bottom: 12px; }
.editor-divider {
  padding-top: 12px;
  border-top: 1px solid var(--border-subtle);
}
.mono-input :deep(.el-input__inner), .mono-input :deep(.el-select__selected-item) { font-family: var(--font-mono); }
</style>

<style>
/* 弹窗动态拓宽平滑过渡 + 滚动体限制 */
.model-dialog.el-dialog {
  transition: width 200ms var(--ease-out);
}
.model-dialog .el-dialog__body {
  max-height: 76vh;
  overflow-y: auto;
}

/* L3 实色价格规则详情 Popover */
.pricing-rule-popover.el-popper.is-light {
  padding: 14px 16px !important;
  border-radius: var(--r-lg) !important;
}
.pricing-rule-popover .pop-content {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.pricing-rule-popover .pop-section {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.pricing-rule-popover .pop-sec-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.pricing-rule-popover .pop-sec-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-primary);
}
.pricing-rule-popover .pop-pill {
  font-size: 11px;
  font-weight: 500;
  padding: 2px 7px;
  border-radius: 9999px;
}
.pricing-rule-popover .pop-pill-tier {
  background: var(--accent-soft);
  border: 1px solid var(--accent-border);
  color: var(--accent);
}
.pricing-rule-popover .pop-pill-tz {
  background: var(--surface-recessed);
  border: 1px solid var(--border-default);
  color: var(--text-secondary);
}
.pricing-rule-popover .pop-tier-table {
  display: flex;
  flex-direction: column;
  gap: 3px;
  font-size: 12px;
}
.pricing-rule-popover .pop-tier-row {
  display: grid;
  grid-template-columns: minmax(84px, 1.35fr) repeat(4, minmax(46px, 1fr));
  gap: 6px;
  padding: 4px 6px;
  border-radius: var(--r-xs);
  color: var(--text-primary);
  text-align: right;
}
.pricing-rule-popover .pop-tier-row > span:first-child {
  text-align: left;
}
.pricing-rule-popover .pop-tier-head {
  font-family: var(--font-sans);
  font-size: 11px;
  font-weight: 500;
  color: var(--text-tertiary);
  background: var(--surface-card-nested);
}
.pricing-rule-popover .pop-range {
  color: var(--text-secondary);
  font-weight: 500;
}
.pricing-rule-popover .pop-win-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.pricing-rule-popover .pop-win-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 6px 10px;
  border-radius: var(--r-sm);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
  font-size: 12px;
}
.pricing-rule-popover .pop-win-main {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  min-width: 0;
}
.pricing-rule-popover .pop-win-name {
  font-weight: 500;
  color: var(--text-primary);
}
.pricing-rule-popover .pop-win-time {
  color: var(--text-secondary);
}
.pricing-rule-popover .pop-win-days {
  font-size: 11px;
  color: var(--text-tertiary);
}
.pricing-rule-popover .pop-mult {
  font-weight: 600;
  color: var(--ok-text);
}
.pricing-rule-popover .pop-mult.surcharge {
  color: var(--warn-text);
}
.pricing-rule-popover .pop-override {
  font-size: 11px;
  color: var(--ok-text);
}
.pricing-rule-popover .pop-stack-foot {
  padding-top: 8px;
  border-top: 1px dashed var(--border-default);
  font-size: 11px;
  color: var(--text-tertiary);
  line-height: 1.5;
}
</style>
