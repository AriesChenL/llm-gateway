<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import {
  PhArrowClockwise,
  PhCheckCircle,
  PhDownloadSimple,
  PhEye,
  PhFileArrowUp,
  PhInfo,
  PhMagnifyingGlass,
  PhShieldCheck,
  PhUploadSimple,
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
import EmptyState from '../components/EmptyState.vue'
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

const auditLoading = ref(true)
const auditPage = ref<AuditLogPage>({ items: [], total: 0, page: 1, size: 20 })
const resourceFilter = ref('')
const searchQuery = ref('')
const currentPage = ref(1)
const pageSize = ref(20)
const detailItem = ref<AuditLogView | null>(null)

async function loadAudit() {
  auditLoading.value = true
  try {
    const q = new URLSearchParams({
      page: String(currentPage.value),
      size: String(pageSize.value),
    })
    if (resourceFilter.value) q.set('resourceType', resourceFilter.value)
    if (searchQuery.value.trim()) q.set('search', searchQuery.value.trim())
    auditPage.value = await api<AuditLogPage>('GET', `/ops/audit-logs?${q}`)
  } finally {
    auditLoading.value = false
  }
}

watch(resourceFilter, () => {
  currentPage.value = 1
  void loadAudit()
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

async function downloadSnapshot() {
  exporting.value = true
  try {
    const snap = await api<ConfigSnapshot>('GET', '/ops/config/export')
    const content = JSON.stringify(snap, null, 2)
    exportedPreview.value = content
    const blob = new Blob([content], { type: 'application/json;charset=utf-8' })
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = `llm-gateway-config-${new Date().toISOString().slice(0, 10)}.json`
    a.click()
    URL.revokeObjectURL(url)
    toast.success('已导出脱敏配置快照')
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

async function onFileSelected(ev: Event) {
  const input = ev.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) return
  importText.value = await file.text()
  importResult.value = null
  input.value = ''
}

function parseSnapshotText(): ConfigSnapshot | null {
  const raw = importText.value.trim()
  if (!raw) {
    toast.error('请先上传或粘贴 JSON 配置快照')
    return null
  }
  try {
    const parsed = JSON.parse(raw) as ConfigSnapshot
    if (!parsed || typeof parsed !== 'object' || typeof parsed.schemaVersion !== 'number') {
      toast.error('快照格式不正确：缺少 schemaVersion 字段')
      return null
    }
    return parsed
  } catch {
    toast.error('JSON 解析失败，请检查快照文本格式')
    return null
  }
}

async function runDryRun() {
  const snapshot = parseSnapshotText()
  if (!snapshot) return
  dryRunLoading.value = true
  try {
    importResult.value = await api<ConfigImportResult>('POST', '/ops/config/import', {
      mode: importMode.value,
      dryRun: true,
      snapshot,
    })
    toast.success('预检完成，请确认下方变更预览')
  } finally {
    dryRunLoading.value = false
  }
}

async function applyImport() {
  const snapshot = parseSnapshotText()
  if (!snapshot) return
  await confirmDanger(
    '确认导入配置快照？',
    `将按「${importMode.value === 'merge' ? '合并更新已有项' : '仅导入新增项'}」模式写入当前环境并广播集群刷新；渠道明文 Key 与 Webhook 签名密钥不会被覆盖。`,
    '确认导入',
  )
  applyLoading.value = true
  try {
    importResult.value = await api<ConfigImportResult>('POST', '/ops/config/import', {
      mode: importMode.value,
      dryRun: false,
      snapshot,
    })
    toast.success('配置快照导入成功并已写入审计日志')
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
        <PhArrowClockwise :size="15" />刷新日志
      </el-button>
      <el-button v-else type="primary" :loading="exporting" @click="downloadSnapshot">
        <PhDownloadSimple :size="15" />导出脱敏快照
      </el-button>
    </Teleport>

    <div class="ops-tabs" role="tablist">
      <button type="button" class="ops-tab" :class="{ active: activeTab === 'audit' }" @click="activeTab = 'audit'">
        操作审计日志
      </button>
      <button type="button" class="ops-tab" :class="{ active: activeTab === 'backup' }" @click="activeTab = 'backup'">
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
        <div class="toolbar-filters">
          <el-select v-model="resourceFilter" style="width: 140px">
            <el-option v-for="o in RESOURCE_OPTIONS" :key="o.value" :value="o.value" :label="o.label" />
          </el-select>
          <el-input
            v-model="searchQuery"
            clearable
            placeholder="搜索摘要、目标或动作…"
            style="width: 240px"
            @keyup.enter="currentPage = 1; loadAudit()"
            @clear="currentPage = 1; loadAudit()"
          >
            <template #prefix><PhMagnifyingGlass :size="14" /></template>
          </el-input>
          <el-button @click="currentPage = 1; loadAudit()">查询</el-button>
        </div>
      </div>

      <TableSkeleton v-if="auditLoading && !auditPage.items.length" :cols="6" :rows="5" />
      <EmptyState
        v-else-if="!auditPage.items.length"
        title="暂无审计记录"
        description="后续在后台对渠道、模型定价、用户余额、API Key、熔断策略或告警通道的每次写操作都会自动记录于此。"
      />

      <template v-else>
        <el-table :data="auditPage.items" border :fit="true">
          <el-table-column label="时间" width="172">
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
          <el-table-column label="操作" width="108" align="right" header-align="right" fixed="right">
            <template #default="{ row }: { row: AuditLogView }">
              <button type="button" class="op-btn primary" @click="detailItem = row">对比快照</button>
            </template>
          </el-table-column>
        </el-table>

        <div class="pager-bar">
          <el-pagination
            v-model:current-page="currentPage"
            v-model:page-size="pageSize"
            layout="total, prev, pager, next"
            :total="auditPage.total"
            @current-change="loadAudit"
          />
        </div>
      </template>
    </section>

    <!-- Tab 2：配置快照导出与导入 -->
    <div v-else class="backup-grid">
      <section class="panel backup-card">
        <div class="card-head">
          <div>
            <h2>导出脱敏配置快照</h2>
            <p class="card-desc">导出模型目录与定价、降级链、熔断配置与规则、渠道路由结构、告警通道结构与 Trace 留存策略。</p>
          </div>
          <div class="card-actions">
            <el-button :loading="exporting" @click="previewCurrentSnapshot"><PhEye :size="14" />在线预览</el-button>
            <el-button type="primary" :loading="exporting" @click="downloadSnapshot"><PhDownloadSimple :size="14" />下载 JSON</el-button>
          </div>
        </div>
        <div class="info-strip">
          <PhShieldCheck :size="14" />安全保障：导出文件不含上游 API Key、代理密码、Webhook 完整地址与签名密钥；也不含用户、余额与 API Key，不能代替数据库备份。
        </div>
        <pre v-if="exportedPreview" class="json-box mono">{{ exportedPreview }}</pre>
      </section>

      <section class="panel backup-card">
        <div class="card-head">
          <div>
            <h2>导入配置快照</h2>
            <p class="card-desc">上传或粘贴快照 JSON，建议先执行「预检差异 (Dry-Run)」确认变更范围与提示，再一键原子写入。</p>
          </div>
          <div class="card-actions">
            <input ref="fileInputRef" type="file" accept=".json,application/json" style="display: none" @change="onFileSelected" />
            <el-button @click="triggerFilePick"><PhFileArrowUp :size="14" />选择 JSON 文件</el-button>
          </div>
        </div>

        <div class="import-controls">
          <el-radio-group v-model="importMode">
            <el-radio value="merge">合并更新已有项（merge）</el-radio>
            <el-radio value="skip_existing">仅导入新增项（skip_existing）</el-radio>
          </el-radio-group>
          <div class="import-btns">
            <el-button :loading="dryRunLoading" @click="runDryRun"><PhInfo :size="14" />预检差异（Dry-Run）</el-button>
            <el-button type="primary" :loading="applyLoading" @click="applyImport"><PhUploadSimple :size="14" />确认执行导入</el-button>
          </div>
        </div>

        <el-input
          v-model="importText"
          type="textarea"
          :rows="10"
          class="mono-area"
          placeholder="粘贴由「导出脱敏快照」生成的 JSON 内容，或点击右上角选择本地 .json 文件…"
        />

        <div v-if="importResult" class="result-card" :class="importResult.dryRun ? 'is-dry' : 'is-done'">
          <div class="result-head">
            <PhCheckCircle :size="16" />
            <strong>{{ importResult.dryRun ? '预检结果（尚未写入数据库）' : '导入已生效' }}</strong>
            <span class="muted-sm">模式：{{ importResult.mode }}</span>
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
.ops-page {
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.ops-tabs {
  display: inline-flex;
  gap: 4px;
  border-bottom: 1px solid var(--border-subtle);
}
.ops-tab {
  border: none;
  background: transparent;
  padding: 9px 16px;
  font-size: 14px;
  color: var(--text-secondary);
  cursor: pointer;
  border-bottom: 2px solid transparent;
  margin-bottom: -1px;
}
.ops-tab.active {
  color: var(--text-primary);
  font-weight: 600;
  border-bottom-color: var(--accent);
}
.toolbar-filters {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.muted-sm {
  font-size: 12px;
  color: var(--text-tertiary);
}
.res-pill {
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
.pager-bar {
  display: flex;
  justify-content: flex-end;
  padding: 12px 16px;
  border-top: 1px solid var(--border-subtle);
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
.drawer-meta .k {
  display: inline-block;
  min-width: 64px;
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
