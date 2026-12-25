<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { FormInstance, FormRules } from 'element-plus'
import { PhPlus, PhInfo, PhArrowCounterClockwise } from '@phosphor-icons/vue'
import { api, fmtInt } from '../api'
import { QUOTA_RULE_VENDOR_SUMMARY } from '../constants/protocols'
import { fmtDurationHuman } from '../utils/format'
import { toast, confirmAction, confirmDanger } from '../notify'
import { useClientPagination } from '../composables/useClientPagination'
import { useResizableColumns } from '../composables/useResizableColumns'
import { useSlidingIndicator } from '../composables/useSlidingIndicator'
import DurationInput from '../components/DurationInput.vue'
import StatusBadge from '../components/StatusBadge.vue'
import { useLeaveGuard, useUnsavedGuard } from '../composables/useUnsavedGuard'
import { useLoad } from '../composables/useLoad'
import LoadError from '../components/LoadError.vue'
import TableSkeleton from '../components/TableSkeleton.vue'
import EmptyState from '../components/EmptyState.vue'
import AppPagination from '../components/AppPagination.vue'

interface Toggle { enabled: boolean; openSeconds: number }
interface SlowRouting {
  enabled: boolean
  ttftThresholdMs: number
  windowSize: number
  minimumCalls: number
  degradeSeconds: number
}
interface Settings {
  windowSize: number; minimumCalls: number; failureRateThreshold: number; openSeconds: number; halfOpenCalls: number
  authFailure: Toggle; quotaExhausted: Toggle; retryAfter: Toggle
  slowRouting: SlowRouting
}
interface Rule { id: number; name: string; statusCodes: number[]; keyword: string | null; openSeconds: number; enabled: boolean }

const BUILT_IN = [
  { key: 'authFailure', name: '上游鉴权失败', when: '上游返回 401 / 403，通常是渠道 Key 失效或没权限', verb: '熔断' },
  { key: 'quotaExhausted', name: '上游账号额度用完', when: `按错误信息识别 ${QUOTA_RULE_VENDOR_SUMMARY} 的余额不足提示`, verb: '熔断' },
  { key: 'retryAfter', name: '上游要求稍后重试', when: '429 / 503 带 Retry-After 头时照上游要求冷却', verb: '最长冷却' },
] as const
const COMMON_CODES = [429, 500, 502, 503, 504, 529]

const route = useRoute()
const router = useRouter()
const activeTab = ref<'base' | 'rules'>('base')
const breakerTabsRef = ref<HTMLElement | null>(null)
const saving = ref(false)
const usingDefaults = ref(true)
const saved = ref<Settings>()
const form = ref<Settings>()
const rules = ref<Rule[]>([])
const { page, pageSize, total: rulesTotal, pagedRows: pagedRules, pageSizes } = useClientPagination(rules)
const { colWidth, headerCellClass, onHeaderMouseMove, onHeaderMouseDown, onHeaderDragend, onHeaderDblClick } = useResizableColumns('breaker-rules')
const {
  style: tabBarStyle,
  ready: tabBarReady,
  visible: tabBarVisible,
  update: updateTabBar,
} = useSlidingIndicator({
  container: breakerTabsRef,
  activeKey: activeTab,
  activeSelector: '.underline-tab.active',
  axis: 'x',
})
watch(() => rules.value.length, () => { nextTick(updateTabBar) })

const dirty = computed(() => JSON.stringify(form.value) !== JSON.stringify(saved.value))
useLeaveGuard(() => dirty.value)
const minCallsTooMany = computed(() => !!form.value && form.value.minimumCalls > form.value.windowSize)
const slowMinCallsTooMany = computed(() =>
  !!form.value?.slowRouting && form.value.slowRouting.minimumCalls > form.value.slowRouting.windowSize)
const hasValidationError = computed(() => minCallsTooMany.value || slowMinCallsTooMany.value)

function applyView(v: { settings: Settings; usingDefaults: boolean }) {
  saved.value = v.settings
  form.value = structuredClone(v.settings)
  usingDefaults.value = v.usingDefaults
}

const { loading, loadError, load } = useLoad(async () => {
  const [view, list] = await Promise.all([
    api<{ settings: Settings; usingDefaults: boolean }>('GET', '/breaker/settings'),
    api<Rule[]>('GET', '/breaker/rules'),
  ])
  applyView(view)
  rules.value = list
}, () => form.value != null)

onMounted(async () => {
  await load()
  if (route.query.action === 'new') {
    router.replace({ query: {} })
    activeTab.value = 'rules'
    openCreate()
  }
})

const discard = () => { form.value = JSON.parse(JSON.stringify(saved.value)) }

async function save() {
  if (!form.value || hasValidationError.value) return
  saving.value = true
  try {
    applyView(await api('PUT', '/breaker/settings', form.value))
    toast.success('熔断配置已保存，立即生效')
  } finally {
    saving.value = false
  }
}

async function restoreDefaults() {
  await confirmAction('恢复默认熔断配置？', '错误率阈值和三条内置规则会回到部署配置文件里的值；自定义规则不受影响。', '恢复默认')
  applyView(await api('DELETE', '/breaker/settings'))
  toast.success('已恢复默认配置')
}

// ---------- 自定义规则 ----------

const dialog = ref(false)
const ruleSaving = ref(false)
const editingId = ref<number | null>(null)
const ruleFormRef = ref<FormInstance>()
const ruleForm = ref(blankRule())
const { beforeClose } = useUnsavedGuard(() => dialog.value, () => ruleForm.value)

function blankRule() {
  return { name: '', statusCodes: [] as number[], keyword: '', openSeconds: 300, enabled: true }
}

const ruleRules: FormRules = {
  name: [{ required: true, message: '请给规则起个名字，熔断原因里会显示它', trigger: 'blur' }],
  statusCodes: [{ validator: (_: unknown, v: number[], cb: (e?: Error) => void) => {
    if (v.some((c) => !Number.isInteger(c) || c < 400 || c > 599)) return cb(new Error('状态码要在 400 到 599 之间'))
    if (!v.length && !ruleForm.value.keyword.trim()) return cb(new Error('状态码和错误关键词至少填一个'))
    cb()
  }, trigger: 'change' }],
}

function openCreate() {
  editingId.value = null
  ruleForm.value = blankRule()
  dialog.value = true
  ruleFormRef.value?.clearValidate()
}

function openEdit(r: Rule) {
  editingId.value = r.id
  ruleForm.value = { name: r.name, statusCodes: [...r.statusCodes], keyword: r.keyword ?? '', openSeconds: r.openSeconds, enabled: r.enabled }
  dialog.value = true
  ruleFormRef.value?.clearValidate()
}

function onCodesChange(v: (number | string)[]) {
  ruleForm.value.statusCodes = [...new Set(v.map(Number))].sort((a, b) => a - b)
}

const ruleBody = (f: ReturnType<typeof blankRule>) =>
  ({ name: f.name.trim(), statusCodes: f.statusCodes, keyword: f.keyword.trim() || null, openSeconds: f.openSeconds, enabled: f.enabled })

async function saveRule() {
  if (!(await ruleFormRef.value?.validate().catch(() => false))) return
  ruleSaving.value = true
  try {
    if (editingId.value == null) await api('POST', '/breaker/rules', ruleBody(ruleForm.value))
    else await api('PUT', `/breaker/rules/${editingId.value}`, ruleBody(ruleForm.value))
    dialog.value = false
    toast.success(`规则「${ruleForm.value.name.trim()}」已保存，立即生效`)
    rules.value = await api<Rule[]>('GET', '/breaker/rules')
  } finally {
    ruleSaving.value = false
  }
}

async function toggleRule(r: Rule, enabled: boolean) {
  await api('PUT', `/breaker/rules/${r.id}`, ruleBody({ ...r, keyword: r.keyword ?? '', enabled }))
  r.enabled = enabled
  toast.success(`规则「${r.name}」已${enabled ? '启用' : '停用'}`)
}

async function removeRule(r: Rule) {
  await confirmDanger(`删除规则「${r.name}」？`, '删除后立即不再按这条规则熔断；已经因为它熔断的渠道会熔断到原定时间。', '删除')
  await api('DELETE', `/breaker/rules/${r.id}`)
  toast.success(`规则「${r.name}」已删除`)
  rules.value = await api<Rule[]>('GET', '/breaker/rules')
}

const rowClass = ({ row }: { row: Rule }) => (row.enabled ? '' : 'is-off')
</script>

<template>
  <div class="breaker">
    <Teleport to="#page-actions" defer>
      <template v-if="activeTab === 'base'">
        <el-button v-if="form && !usingDefaults" @click="restoreDefaults"><PhArrowCounterClockwise :size="15" />恢复默认</el-button>
      </template>
      <el-button v-else-if="rules.length" type="primary" @click="openCreate"><PhPlus :size="15" weight="bold" />新建规则</el-button>
    </Teleport>

    <div ref="breakerTabsRef" class="breaker-tabs underline-tabs has-sliding-bar" role="tablist" aria-label="熔断策略视图">
      <button type="button" role="tab" :aria-selected="activeTab === 'base'" class="underline-tab" :class="{ active: activeTab === 'base' }" @click="activeTab = 'base'">
        错误率与内置规则
      </button>
      <button type="button" role="tab" :aria-selected="activeTab === 'rules'" class="underline-tab" :class="{ active: activeTab === 'rules' }" @click="activeTab = 'rules'">
        自定义规则
        <span class="tab-count num">{{ rules.length }}</span>
      </button>
      <span
        v-show="tabBarVisible"
        class="underline-tabs__bar"
        :class="{ 'is-ready': tabBarReady }"
        :style="tabBarStyle"
        aria-hidden="true"
      />
    </div>

    <div v-if="activeTab === 'base'" class="notice-banner surface-card">
      <PhInfo :size="15" />
      <span>保存后立即生效，错误率重新统计。已经暂停的渠道会到原定时间再恢复。</span>
      <StatusBadge v-if="usingDefaults" kind="info" label="当前为部署默认值" class="src" />
    </div>

    <TableSkeleton v-if="loading && !form" :cols="3" :rows="5" />
    <LoadError v-else-if="loadError" what="熔断策略" :message="loadError" :loading="loading" @retry="load" />
    <Transition v-else-if="form" name="tab-panel" mode="out-in">
      <div :key="activeTab" class="breaker-tab-pane">
        <section v-if="activeTab === 'base'" class="panel">
        <div class="panel-toolbar">
          <div class="toolbar-title">
            <h2>按错误率熔断</h2>
            <span class="toolbar-count">连不上、超时、断流、401 / 403 / 429 / 5xx 算渠道出错；400、404 等调用方问题不算</span>
          </div>
        </div>
        <div class="rate-grid">
          <label>统计最近<el-input-number v-model="form.windowSize" :min="1" :max="1000" controls-position="right" aria-label="统计窗口" />次调用</label>
          <label :class="{ bad: minCallsTooMany }">至少有<el-input-number v-model="form.minimumCalls" :min="1" :max="1000" controls-position="right" aria-label="最少调用次数" />次调用才开始判断</label>
          <label>错误率达到<el-input-number v-model="form.failureRateThreshold" :min="1" :max="100" :precision="0" controls-position="right" aria-label="错误率阈值" />% 就熔断</label>
          <label>熔断<DurationInput v-model="form.openSeconds" aria-label="熔断时长" />后放请求试探</label>
          <label>试探时放<el-input-number v-model="form.halfOpenCalls" :min="1" :max="100" controls-position="right" aria-label="试探请求数" />个请求，成功就恢复</label>
        </div>
        <p v-if="minCallsTooMany" class="err">「至少有几次调用」不能多于「统计最近几次」</p>
        <p v-else class="summary">
          效果：某个渠道最近 <b>{{ form.windowSize }}</b> 次调用里（至少 <b>{{ form.minimumCalls }}</b> 次时），出错比例达到
          <b>{{ form.failureRateThreshold }}%</b> 就暂停使用 <b>{{ fmtDurationHuman(form.openSeconds) }}</b>，之后放
          <b>{{ form.halfOpenCalls }}</b> 个请求试探。
        </p>
      </section>

      <section v-if="activeTab === 'base' && form.slowRouting" class="panel">
        <div class="panel-toolbar">
          <div class="toolbar-title">
            <h2>响应慢的渠道排到后面</h2>
            <span class="toolbar-count">没有报错但首字很慢时，优先用其他渠道；没有别的渠道时仍会使用</span>
          </div>
          <div class="toolbar-right">
            <el-switch v-model="form.slowRouting.enabled" aria-label="开启慢渠道自动降权" />
          </div>
        </div>
        <div class="rate-grid" :class="{ 'is-disabled': !form.slowRouting.enabled }">
          <label>P90 首字耗时达到<el-input-number v-model="form.slowRouting.ttftThresholdMs" :min="500" :max="120000" :step="500" :disabled="!form.slowRouting.enabled" controls-position="right" aria-label="慢响应阈值" />ms 触发降权</label>
          <label>统计最近<el-input-number v-model="form.slowRouting.windowSize" :min="3" :max="200" :disabled="!form.slowRouting.enabled" controls-position="right" aria-label="慢响应统计窗口" />次成功调用</label>
          <label :class="{ bad: slowMinCallsTooMany }">至少有<el-input-number v-model="form.slowRouting.minimumCalls" :min="1" :max="200" :disabled="!form.slowRouting.enabled" controls-position="right" aria-label="慢响应最少样本" />次调用才判断</label>
          <label>降权持续<DurationInput v-model="form.slowRouting.degradeSeconds" :disabled="!form.slowRouting.enabled" aria-label="降权时长" /></label>
        </div>
        <p v-if="slowMinCallsTooMany" class="err">「至少有几次调用」不能多于「统计最近几次」</p>
        <p v-else class="summary">
          <template v-if="form.slowRouting.enabled">
            效果：某渠道最近 <b>{{ form.slowRouting.windowSize }}</b> 次成功请求（至少 <b>{{ form.slowRouting.minimumCalls }}</b> 次）的 P90 首字耗时达到
            <b>{{ fmtInt(form.slowRouting.ttftThresholdMs) }} ms</b> 时，自动降权 <b>{{ fmtDurationHuman(form.slowRouting.degradeSeconds) }}</b>；当 P90 回落至阈值 80% 以下时提前恢复。
          </template>
          <template v-else>
            已关闭：不管快慢，只按优先级选择渠道。
          </template>
        </p>
      </section>

      <section v-if="activeTab === 'base'" class="panel">
        <div class="panel-toolbar">
          <div class="toolbar-title">
            <h2>内置规则</h2>
            <span class="toolbar-count">命中后立刻熔断，不等错误率累积</span>
          </div>
        </div>
        <ul class="builtins">
          <li v-for="b in BUILT_IN" :key="b.key" :class="{ off: !form[b.key].enabled }">
            <el-switch v-model="form[b.key].enabled" :aria-label="b.name" />
            <div class="desc"><b>{{ b.name }}</b><span>{{ b.when }}</span></div>
            <div class="dur"><span>{{ b.verb }}</span><DurationInput v-model="form[b.key].openSeconds" :disabled="!form[b.key].enabled" :aria-label="b.name + '时长'" /></div>
          </li>
        </ul>
      </section>

      <section v-if="activeTab === 'rules'" class="panel">
        <div class="panel-toolbar">
          <div class="toolbar-title">
            <span class="toolbar-count num">共 {{ rules.length }} 条 · 改动立即生效</span>
          </div>
        </div>
        <EmptyState v-if="!rules.length" title="还没有自定义规则"
          description="比如：上游返回 529，或错误里出现 overloaded 时熔断 5 分钟。上游出了新的错误格式时，在这里加一条就行。">
          <el-button type="primary" @click="openCreate"><PhPlus :size="14" />新建规则</el-button>
        </EmptyState>
        <el-table v-else :data="pagedRules" border :fit="true" :row-class-name="rowClass"
          :header-cell-class-name="headerCellClass" @mousemove="onHeaderMouseMove" @mousedown.capture="onHeaderMouseDown"
          @header-dragend="onHeaderDragend" @dblclick="onHeaderDblClick">
          <el-table-column column-key="enabled" label="启用" :width="colWidth('enabled')" min-width="78">
            <template #default="{ row }"><el-switch :model-value="row.enabled" :aria-label="'启用 ' + row.name" @change="(v: boolean) => toggleRule(row, v)" /></template>
          </el-table-column>
          <el-table-column column-key="name" label="名称" :width="colWidth('name')" min-width="184" show-overflow-tooltip>
            <template #default="{ row }"><span class="primary-cell cell-ellipsis">{{ row.name }}</span></template>
          </el-table-column>
          <el-table-column column-key="conditions" label="条件" :width="colWidth('conditions')" min-width="350">
            <template #default="{ row }">
              <div class="cond">
                <template v-if="row.statusCodes.length">
                  <span class="k">状态码</span><span v-for="c in row.statusCodes" :key="c" class="chip mono">{{ c }}</span>
                </template>
                <span v-if="row.statusCodes.length && row.keyword" class="and">且</span>
                <template v-if="row.keyword"><span class="k">错误包含</span><span class="chip mono">{{ row.keyword }}</span></template>
              </div>
            </template>
          </el-table-column>
          <el-table-column column-key="openSeconds" label="熔断时长" :width="colWidth('openSeconds')" min-width="150" show-overflow-tooltip align="right" header-align="right">
            <template #default="{ row }"><span class="num nowrap">{{ fmtDurationHuman(row.openSeconds) }}</span></template>
          </el-table-column>
          <el-table-column column-key="actions" label="操作" width="148" align="right" header-align="right" fixed="right" :resizable="false">
            <template #default="{ row }">
              <div class="table-ops">
                <button type="button" class="op-btn" @click="openEdit(row)">编辑</button>
                <button type="button" class="op-btn danger" @click="removeRule(row)">删除</button>
              </div>
            </template>
          </el-table-column>
        </el-table>
        <AppPagination
          v-model:page="page"
          v-model:page-size="pageSize"
          :page-sizes="pageSizes"
          :total="rulesTotal"
          :loading="loading"
        />
      </section>
      </div>
    </Transition>

    <Transition name="save-bar">
      <div v-if="dirty" class="save-bar" role="region" aria-label="未保存的修改">
        <span>有未保存的修改</span>
        <el-button @click="discard">放弃</el-button>
        <el-button type="primary" :disabled="hasValidationError" :loading="saving" @click="save">保存</el-button>
      </div>
    </Transition>

    <el-dialog append-to-body v-model="dialog" :before-close="beforeClose" :title="editingId == null ? '新建熔断规则' : '编辑熔断规则'" width="500px">
      <el-form id="rule-form" ref="ruleFormRef" :model="ruleForm" :rules="ruleRules" label-width="88px" @submit.prevent="saveRule">
        <el-form-item label="规则名称" prop="name">
          <el-input v-model="ruleForm.name" maxlength="100" placeholder="比如 上游过载" />
        </el-form-item>
        <el-form-item label="状态码" prop="statusCodes">
          <el-select :model-value="ruleForm.statusCodes" multiple filterable allow-create default-first-option :reserve-keyword="false"
            placeholder="选择或输入，回车添加" style="width: 100%" aria-label="状态码" @update:model-value="onCodesChange">
            <el-option v-for="c in COMMON_CODES" :key="c" :value="c" :label="String(c)" />
          </el-select>
        </el-form-item>
        <el-form-item label="错误关键词">
          <el-input v-model="ruleForm.keyword" maxlength="200" placeholder="比如 overloaded，不区分大小写" class="mono-input"
            @blur="ruleFormRef?.validateField('statusCodes')" />
          <div class="form-hint">状态码和关键词至少填一个；都填时要同时满足</div>
        </el-form-item>
        <el-form-item label="熔断时长">
          <DurationInput v-model="ruleForm.openSeconds" aria-label="规则熔断时长" />
        </el-form-item>
        <el-form-item label="启用">
          <el-switch v-model="ruleForm.enabled" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" :loading="ruleSaving" native-type="submit" form="rule-form">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
/* 有修改时才出现，跟着视口走，滚到哪里都能保存 */
.save-bar {
  position: sticky;
  bottom: 16px;
  z-index: 10;
  align-self: center;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 8px 8px 20px;
  border-radius: 9999px;
  border: 1px solid var(--border-default);
  background: var(--surface-overlay);
  box-shadow: var(--shadow-overlay);
  font-size: 13px;
}
.save-bar .el-button + .el-button { margin-left: 0; }
.save-bar span { margin-right: 8px; }
.save-bar-enter-active, .save-bar-leave-active { transition: opacity 0.15s; }
.save-bar-enter-from, .save-bar-leave-to { opacity: 0; }

.breaker { display: flex; flex-direction: column; gap: 16px; }
.breaker-tab-pane { display: flex; flex-direction: column; gap: 16px; }
.breaker-tabs { margin-top: -4px; }
.tab-count {
  font-size: 11px;
  font-weight: 500;
  padding: 1px 6px;
  border-radius: 9999px;
  background: var(--surface-recessed);
  color: var(--text-tertiary);
}
.underline-tab.active .tab-count {
  background: var(--ok-bg);
  color: var(--ok-text);
}

.notice-banner {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 12px 18px;
  font-size: 13px;
  color: var(--text-secondary);
}
.notice-banner svg { color: var(--text-tertiary); flex: none; }
.notice-banner > span:not(.src) { flex: 1 1 200px; min-width: 0; }
.notice-banner .src { margin-left: auto; flex: none; }

.primary-cell {
  font-size: 14px;
  font-weight: 500;
  color: var(--text-primary);
}

.rate-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(min(100%, 340px), 1fr));
  gap: 14px 24px;
  padding: 20px;
  max-width: 1120px;
  box-sizing: border-box;
}
.rate-grid.is-disabled {
  opacity: 0.55;
}
.rate-grid label {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 14px;
  color: var(--text-secondary);
}
.rate-grid label.bad :deep(.el-input__wrapper) { box-shadow: 0 0 0 1px var(--err-dot) inset; }
.rate-grid :deep(.el-input-number) { width: 104px; }
.summary, .err { margin: 0; padding: 0 20px 20px; font-size: 13px; max-width: 1120px; box-sizing: border-box; }
.summary { color: var(--text-secondary); }
.summary b { color: var(--text-primary); font-family: var(--font-mono), monospace; font-weight: 600; }
.err { color: var(--err-text); }

.builtins { list-style: none; margin: 0; padding: 4px 0; }
.builtins li { display: flex; align-items: center; gap: 14px; padding: 14px 20px; }
.builtins li + li { border-top: 1px solid var(--border-subtle); }
.builtins .desc { flex: 1; display: flex; flex-direction: column; gap: 3px; }
.builtins .desc b { font-size: 14px; font-weight: 500; color: var(--text-primary); }
.builtins .desc span { font-size: 12px; color: var(--text-tertiary); }
.builtins .dur { display: flex; align-items: center; gap: 8px; font-size: 13px; color: var(--text-secondary); }
.builtins li.off .desc { opacity: 0.55; }

.cond { display: flex; flex-wrap: wrap; align-items: center; gap: 5px; }
.cond .k { font-size: 12px; color: var(--text-tertiary); margin-right: 2px; }
.cond .and { font-size: 12px; font-weight: 600; color: var(--accent); margin: 0 4px; }
.chip {
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  box-sizing: border-box;
  font-size: 12px;
  padding: 2px 8px;
  border-radius: var(--r-sm);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
}
.nowrap { white-space: nowrap; }
@media (max-width: 767px) {
  .builtins li { flex-wrap: wrap; }
  .builtins .desc { flex-basis: calc(100% - 60px); }
  .notice-banner { flex-wrap: wrap; }
}
</style>
