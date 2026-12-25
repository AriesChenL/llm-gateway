<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import {
  PhArrowClockwise,
  PhCheckCircle,
  PhDownloadSimple,
  PhEye,
  PhFileArrowUp,
  PhMagnifyingGlass,
  PhShieldCheck,
  PhWarning,
} from '@phosphor-icons/vue'
import {
  api,
  fmtTime,
  type AuditLogPage,
  type AuditLogView,
  type ConfigImportResult,
  type ConfigSnapshot,
} from '../api'
import { confirmDanger, toast } from '../notify'
import AppPagination from '../components/AppPagination.vue'
import EmptyState from '../components/EmptyState.vue'
import { useLoad } from '../composables/useLoad'
import LoadError from '../components/LoadError.vue'
import TableSkeleton from '../components/TableSkeleton.vue'

type OpsTab = 'audit' | 'backup'

const activeTab = ref<OpsTab>('audit')

// ---------- 操作审计日志 ----------
const RESOURCE_OPTIONS = [
  { value: '', label: '全部资源' },
  { value: 'channel', label: '渠道' },
  { value: 'model', label: '模型' },
  { value: 'user', label: '用户与余额' },
  { value: 'api_key', label: 'API Key' },
  { value: 'admin_token', label: 'Agent 令牌' },
  { value: 'breaker', label: '熔断策略' },
  { value: 'alert_webhook', label: '告警通道' },
  { value: 'trace_retention', label: 'Trace 留存' },
  { value: 'config', label: '配置导入' },
] as const

const RESOURCE_LABEL: Record<string, string> = Object.fromEntries(
  RESOURCE_OPTIONS.filter((o) => o.value).map((o) => [o.value, o.label]),
)

const auditPage = ref<AuditLogPage>({ items: [], total: 0, page: 1, size: 20 })
const resourceFilter = ref('')
const searchQuery = ref('')
const currentPage = ref(1)
const pageSize = ref(20)
const detailItem = ref<AuditLogView | null>(null)

const { loading: auditLoading, loadError: auditError, load: loadAudit } = useLoad(async () => {
  const q = new URLSearchParams({
    page: String(currentPage.value),
    size: String(pageSize.value),
  })
  if (resourceFilter.value) q.set('resourceType', resourceFilter.value)
  if (searchQuery.value.trim()) q.set('search', searchQuery.value.trim())
  const res = await api<AuditLogPage>('GET', `/ops/audit-logs?${q}`)
  return () => { auditPage.value = res }
}, () => auditPage.value.items.length > 0)

const reloadFirstPage = () => {
  currentPage.value = 1
  void loadAudit()
}
watch(resourceFilter, reloadFirstPage)
let searchTimer: ReturnType<typeof setTimeout> | undefined
watch(searchQuery, () => {
  clearTimeout(searchTimer)
  searchTimer = setTimeout(reloadFirstPage, 300)
})

onMounted(() => {
  void loadAudit()
})

function formatJson(val: unknown): string {
  if (val == null) return '（无）'
  try {
    return JSON.stringify(val, null, 2)
  } catch {
    return String(val)
  }
}

// ---------- 配置快照导出 / 导入 ----------
const exporting = ref(false)
const exportedPreview = ref('')
const importText = ref('')
const importMode = ref<'merge' | 'skip_existing'>('merge')
const dryRunLoading = ref(false)
const applyLoading = ref(false)
const importResult = ref<ConfigImportResult | null>(null)
const fileInputRef = ref<HTMLInputElement | null>(null)

function saveSnapshotFile(content: string, name: string) {
  const url = URL.createObjectURL(new Blob([content], { type: 'application/json;charset=utf-8' }))
  const a = document.createElement('a')
  a.href = url
  a.download = `${name}-${new Date().toISOString().slice(0, 19).replace(/[T:]/g, '-')}.json`
  a.click()
  URL.revokeObjectURL(url)
}

async function downloadSnapshot() {
  exporting.value = true
  try {
    const content = JSON.stringify(await api<ConfigSnapshot>('GET', '/ops/config/export'), null, 2)
    exportedPreview.value = content
    saveSnapshotFile(content, 'llm-gateway-config')
    toast.success('配置快照已下载')
  } finally {
    exporting.value = false
  }
}

async function previewCurrentSnapshot() {
  exporting.value = true
  try {
    const snap = await api<ConfigSnapshot>('GET', '/ops/config/export')
    exportedPreview.value = JSON.stringify(snap, null, 2)
  } finally {
    exporting.value = false
  }
}

function triggerFilePick() {
  fileInputRef.value?.click()
}

async function readFile(file: File | undefined) {
  if (file) importText.value = await file.text()
}

async function onFileSelected(ev: Event) {
  const input = ev.target as HTMLInputElement
  await readFile(input.files?.[0])
  input.value = ''
}

/** 当前输入的快照；内容不对时给出原因，直接显示在输入框下面 */
const parsed = computed<{ snapshot: ConfigSnapshot | null; error: string }>(() => {
  const raw = importText.value.trim()
  if (!raw) return { snapshot: null, error: '' }
  try {
    const value = JSON.parse(raw) as ConfigSnapshot
    if (typeof value?.schemaVersion !== 'number') return { snapshot: null, error: '这不是本网关导出的快照：缺少 schemaVersion' }
    return { snapshot: value, error: '' }
  } catch {
    return { snapshot: null, error: 'JSON 格式不正确，请检查内容是否完整' }
  }
})
const checked = computed(() => (importResult.value?.dryRun ? importResult.value : null))
// 内容或方式改了，之前的检查结果就不算数了
watch([importText, importMode], () => { importResult.value = null })

async function runDryRun() {
  const { snapshot } = parsed.value
  if (!snapshot) return
  dryRunLoading.value = true
  try {
    importResult.value = await api<ConfigImportResult>('POST', '/ops/config/import', {
      mode: importMode.value,
      dryRun: true,
      snapshot,
    })
  } finally {
    dryRunLoading.value = false
  }
}

async function applyImport() {
  const { snapshot } = parsed.value
  const plan = checked.value
  if (!snapshot || !plan) return
  const created = plan.modelsCreated + plan.breakerRulesCreated + plan.alertWebhooksCreated
  const updated = plan.modelsUpdated + plan.breakerRulesUpdated + plan.channelsUpdated + plan.alertWebhooksUpdated
  await confirmDanger(
    '导入这份配置？',
    `会新增 ${created} 项、更新 ${updated} 项，导入后立即生效。已有的渠道 Key 和 Webhook 签名密钥不会改动。导入前会先下载一份当前配置。`,
    '导入',
  )
  applyLoading.value = true
  try {
    saveSnapshotFile(JSON.stringify(await api<ConfigSnapshot>('GET', '/ops/config/export'), null, 2), 'before-import')
    importResult.value = await api<ConfigImportResult>('POST', '/ops/config/import', {
      mode: importMode.value,
      dryRun: false,
      snapshot,
    })
    toast.success('配置已导入，之前的配置已下载备份')
    await loadAudit()
  } finally {
    applyLoading.value = false
  }
}
</script>

<template>
  <div class="ops-page">
    <Teleport to="#page-actions" defer>
      <el-button v-if="activeTab === 'audit'" :loading="auditLoading" @click="loadAudit">
        <PhArrowClockwise v-if="!auditLoading" :size="15" />刷新
      </el-button>
    </Teleport>

    <div class="underline-tabs" role="tablist">
      <button type="button" role="tab" class="underline-tab" :aria-selected="activeTab === 'audit'" :class="{ active: activeTab === 'audit' }" @click="activeTab = 'audit'">
        操作审计日志
      </button>
      <button type="button" role="tab" class="underline-tab" :aria-selected="activeTab === 'backup'" :class="{ active: activeTab === 'backup' }" @click="activeTab = 'backup'">
        配置快照导入导出
      </button>
    </div>

    <!-- Tab 1：管理操作审计日志 -->
    <section v-if="activeTab === 'audit'" class="panel">
      <div class="panel-toolbar">
        <div class="toolbar-title">
          <h2>后台变更审计日志</h2>
          <span class="toolbar-count num">共 {{ auditPage.total }} 条</span>
        </div>
        <div class="toolbar-right">
          <el-select v-model="resourceFilter" aria-label="按资源筛选" :empty-values="[null, undefined]" style="width: 140px">
            <el-option v-for="o in RESOURCE_OPTIONS" :key="o.value" :value="o.value" :label="o.label" />
          </el-select>
          <el-input
            v-model="searchQuery"
            clearable
            placeholder="搜索摘要、目标或动作…"
            style="width: 240px"
          >
            <template #prefix><PhMagnifyingGlass :size="14" /></template>
          </el-input>
        </div>
      </div>

      <TableSkeleton v-if="auditLoading && !auditPage.items.length" :cols="6" :rows="5" />
      <LoadError v-else-if="auditError" what="审计记录" :message="auditError" :loading="auditLoading" @retry="loadAudit" />
      <EmptyState v-else-if="!auditPage.items.length && (searchQuery.trim() || resourceFilter)" title="没有匹配的审计记录" description="换个关键词，或重置筛选后再试。">
        <el-button @click="searchQuery = ''; resourceFilter = ''">重置筛选</el-button>
      </EmptyState>
      <EmptyState
        v-else-if="!auditPage.items.length"
        title="暂无审计记录"
        description="后续在后台对渠道、模型定价、用户余额、API Key、熔断策略或告警通道的每次写操作都会自动记录于此。"
      />

      <template v-else>
        <el-table :data="auditPage.items" border :fit="true">
          <el-table-column label="时间" width="182">
            <template #default="{ row }: { row: AuditLogView }">
              <span class="num muted-sm">{{ fmtTime(row.createdAt) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="资源" width="112">
            <template #default="{ row }: { row: AuditLogView }">
              <span class="res-pill">{{ RESOURCE_LABEL[row.resourceType] ?? row.resourceType }}</span>
            </template>
          </el-table-column>
          <el-table-column label="动作" width="188">
            <template #default="{ row }: { row: AuditLogView }">
              <code class="action-code mono">{{ row.action }}</code>
            </template>
          </el-table-column>
          <el-table-column label="变更摘要" min-width="260">
            <template #default="{ row }: { row: AuditLogView }">
              <span class="summary-text">{{ row.summary }}</span>
            </template>
          </el-table-column>
          <el-table-column label="操作者 / IP" width="168">
            <template #default="{ row }: { row: AuditLogView }">
              <div class="actor-cell">
                <span v-if="row.actorName && row.actorName !== 'master'" class="actor-cli mono">{{ row.actorName }}</span>
                <span v-else class="muted-sm">管理员</span>
                <span class="mono muted-sm">{{ row.actorIp || '-' }}</span>
              </div>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="124" align="right" header-align="right" fixed="right">
            <template #default="{ row }: { row: AuditLogView }">
              <button type="button" class="op-btn primary" @click="detailItem = row">对比快照</button>
            </template>
          </el-table-column>
        </el-table>

        <AppPagination
          v-model:page="currentPage"
          v-model:page-size="pageSize"
          :total="auditPage.total"
          :loading="auditLoading"
          @change="loadAudit"
          @size-change="currentPage = 1; loadAudit()"
        />
      </template>
    </section>

    <!-- Tab 2：配置快照导出与导入 -->
    <div v-else class="backup-grid">
      <section class="panel backup-card">
        <div class="card-head">
          <div>
            <h2>导出配置</h2>
            <p class="card-desc">导出模型目录与定价、降级链、熔断配置与规则、渠道路由结构、告警通道结构与 Trace 留存策略。</p>
          </div>
          <div class="card-actions">
            <el-button :loading="exporting" @click="previewCurrentSnapshot"><PhEye :size="14" />在线预览</el-button>
            <el-button :loading="exporting" @click="downloadSnapshot"><PhDownloadSimple :size="14" />下载 JSON</el-button>
          </div>
        </div>
        <div class="info-strip">
          <PhShieldCheck :size="14" />不包含上游 API Key、代理密码、Webhook 地址与密钥，也不包含用户、余额和 API Key，不能代替数据库备份。
        </div>
        <pre v-if="exportedPreview" class="json-box mono">{{ exportedPreview }}</pre>
      </section>

      <section class="panel backup-card">
        <div class="card-head">
          <div>
            <h2>导入配置</h2>
            <p class="card-desc">选择或粘贴导出的 JSON，先检查会改动什么，再导入。</p>
          </div>
          <div class="card-actions">
            <input ref="fileInputRef" type="file" accept=".json,application/json" style="display: none" @change="onFileSelected" />
            <el-button @click="triggerFilePick"><PhFileArrowUp :size="14" />选择 JSON 文件</el-button>
          </div>
        </div>

        <div class="import-controls">
          <el-radio-group v-model="importMode">
            <el-radio value="merge">新增并更新已有的</el-radio>
            <el-radio value="skip_existing">只新增，已有的不动</el-radio>
          </el-radio-group>
          <div class="import-btns">
            <el-button :type="checked ? undefined : 'primary'" :loading="dryRunLoading" :disabled="!parsed.snapshot" @click="runDryRun">检查改动</el-button>
            <el-button :type="checked ? 'primary' : undefined" :loading="applyLoading" :disabled="!checked" @click="applyImport">导入</el-button>
          </div>
        </div>

        <el-input
          v-model="importText"
          type="textarea"
          :rows="10"
          class="mono-area"
          placeholder="粘贴导出的 JSON，或把 .json 文件拖到这里"
          aria-label="配置快照 JSON"
          :aria-invalid="!!parsed.error"
          @dragover.prevent
          @drop.prevent="readFile($event.dataTransfer?.files[0])"
        />
        <p v-if="parsed.error" class="import-error" role="alert">{{ parsed.error }}</p>

        <div v-if="importResult" class="result-card" :class="importResult.dryRun ? 'is-dry' : 'is-done'">
          <div class="result-head">
            <PhCheckCircle :size="16" />
            <strong>{{ importResult.dryRun ? '检查结果（还没有导入）' : '导入已生效' }}</strong>
          </div>
          <div class="result-metrics num">
            <span>模型：新增 {{ importResult.modelsCreated }} · 更新 {{ importResult.modelsUpdated }} · 跳过 {{ importResult.modelsSkipped }}</span>
            <span>熔断规则：新增 {{ importResult.breakerRulesCreated }} · 更新 {{ importResult.breakerRulesUpdated }} · 跳过 {{ importResult.breakerRulesSkipped }}</span>
            <span>渠道结构：更新 {{ importResult.channelsUpdated }} · 跳过 {{ importResult.channelsSkipped }}</span>
            <span>告警通道：新增 {{ importResult.alertWebhooksCreated }} · 更新 {{ importResult.alertWebhooksUpdated }} · 跳过 {{ importResult.alertWebhooksSkipped }}</span>
            <span>全局熔断：{{ importResult.breakerSettingsUpdated ? '将更新' : '未包含' }} · Trace 留存：{{ importResult.traceRetentionUpdated ? '将更新' : '未包含' }}</span>
          </div>
          <ul v-if="importResult.warnings.length" class="warn-list">
            <li v-for="(w, idx) in importResult.warnings" :key="idx">
              <PhWarning :size="13" /><span>{{ w }}</span>
            </li>
          </ul>
        </div>
      </section>
    </div>

    <!-- 审计详情前后快照对比抽屉 -->
    <el-drawer
      append-to-body
      :model-value="detailItem != null"
      size="680px"
      title="审计记录变更详情"
      @close="detailItem = null"
    >
      <template v-if="detailItem">
        <div class="drawer-meta">
          <div><span class="k">操作摘要</span><b>{{ detailItem.summary }}</b></div>
          <div class="drawer-meta-grid">
            <div><span class="k">动作</span><code class="mono">{{ detailItem.action }}</code></div>
            <div><span class="k">资源</span><span>{{ RESOURCE_LABEL[detailItem.resourceType] ?? detailItem.resourceType }} #{{ detailItem.resourceId || '-' }}</span></div>
            <div><span class="k">时间</span><span class="num">{{ fmtTime(detailItem.createdAt) }}</span></div>
            <div><span class="k">操作者</span><span class="mono">{{ detailItem.actorName || 'master' }}</span></div>
            <div><span class="k">来源 IP</span><span class="mono">{{ detailItem.actorIp || '-' }}</span></div>
          </div>
        </div>

        <div class="diff-grid">
          <div class="diff-col">
            <h4>变更前（Before）</h4>
            <pre class="json-box mono">{{ formatJson(detailItem.beforeState) }}</pre>
          </div>
          <div class="diff-col">
            <h4>变更后（After）</h4>
            <pre class="json-box mono">{{ formatJson(detailItem.afterState) }}</pre>
          </div>
        </div>
      </template>
    </el-drawer>
  </div>
</template>

<style scoped>
.import-error {
  margin: 0;
  font-size: 13px;
  color: var(--err-text);
}

.ops-page {
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.muted-sm {
  font-size: 12px;
  color: var(--text-tertiary);
}
.res-pill {
  display: inline-block;
  font-size: 12px;
  padding: 2px 8px;
  border-radius: var(--r-sm);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
  color: var(--text-secondary);
}
.action-code {
  font-size: 12px;
  color: var(--text-primary);
}
.summary-text {
  font-size: 13px;
  color: var(--text-primary);
}
.actor-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.actor-cli {
  align-self: flex-start;
  font-size: 11px;
  padding: 1px 6px;
  border-radius: var(--r-xs);
  color: var(--accent);
  background: var(--accent-soft);
  border: 1px solid var(--accent-border);
}
.backup-grid {
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.backup-card {
  padding: 20px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.card-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}
.card-head h2 {
  margin: 0 0 4px;
  font-size: 16px;
  font-weight: 600;
  color: var(--text-primary);
}
.card-desc {
  margin: 0;
  font-size: 13px;
  color: var(--text-secondary);
}
.card-actions {
  display: flex;
  gap: 8px;
}
.info-strip {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 14px;
  font-size: 12px;
  color: var(--text-secondary);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
  border-radius: var(--r-md);
}
.import-controls {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.import-btns {
  display: flex;
  gap: 8px;
}
.mono-area :deep(textarea) {
  font-family: var(--font-mono), monospace;
  font-size: 12px;
}
.json-box {
  margin: 0;
  padding: 12px 14px;
  max-height: 360px;
  overflow: auto;
  font-size: 12px;
  line-height: 1.5;
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
  border-radius: var(--r-md);
  color: var(--text-primary);
  white-space: pre-wrap;
  word-break: break-word;
}
.result-card {
  padding: 14px 16px;
  border-radius: var(--r-md);
  border: 1px solid;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.result-card.is-dry {
  background: var(--accent-soft);
  border-color: var(--accent-border);
}
.result-card.is-done {
  background: var(--ok-bg);
  border-color: var(--ok-border);
}
.result-head {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  color: var(--text-primary);
}
.result-metrics {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  color: var(--text-secondary);
}
.warn-list {
  list-style: none;
  margin: 0;
  padding: 8px 10px;
  background: var(--warn-bg);
  border: 1px solid var(--warn-border);
  border-radius: var(--r-sm);
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  color: var(--warn-text);
}
.warn-list li {
  display: flex;
  align-items: flex-start;
  gap: 6px;
}
.drawer-meta {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 14px;
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
  border-radius: var(--r-md);
  margin-bottom: 16px;
  font-size: 13px;
}
.drawer-meta > div:first-child,
.drawer-meta-grid > div {
  display: grid;
  grid-template-columns: 64px minmax(0, 1fr);
  align-items: baseline;
  overflow-wrap: anywhere;
}
.drawer-meta .k {
  color: var(--text-tertiary);
  font-size: 12px;
}
.drawer-meta-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}
.diff-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}
.diff-col h4 {
  margin: 0 0 8px;
  font-size: 13px;
  font-weight: 600;
  color: var(--text-secondary);
}
@media (max-width: 720px) {
  .diff-grid, .drawer-meta-grid { grid-template-columns: 1fr; }
}
</style>
