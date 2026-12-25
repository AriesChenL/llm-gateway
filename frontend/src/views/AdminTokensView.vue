<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import type { FormInstance, FormRules } from 'element-plus'
import { PhCopy, PhInfo, PhPlus, PhShieldWarning, PhTerminalWindow } from '@phosphor-icons/vue'
import {
  api,
  copyText,
  fmtAgo,
  fmtShortTime,
  type AdminScope,
  type AdminTokenUpsert,
  type AdminTokenView,
  type CreatedAdminToken,
  ADMIN_SCOPE_LABEL,
} from '../api'
import { confirmDanger, toast } from '../notify'
import CodeBlock from '../components/CodeBlock.vue'
import EmptyState from '../components/EmptyState.vue'
import StatusBadge from '../components/StatusBadge.vue'
import { useUnsavedGuard } from '../composables/useUnsavedGuard'
import SegmentedControl from '../components/SegmentedControl.vue'
import { useLoad } from '../composables/useLoad'
import LoadError from '../components/LoadError.vue'
import TableSkeleton from '../components/TableSkeleton.vue'

interface ScopeOption {
  code: AdminScope
  label: string
  desc: string
}

const SCOPE_OPTIONS: readonly ScopeOption[] = [
  { code: 'read', label: '只读观测 (read)', desc: '查看统计、Trace、Session 回溯、容灾矩阵、模型/渠道/Key 列表与导出快照' },
  { code: 'keys', label: '密钥管理 (keys)', desc: '含只读权限 + 创建/充值用户、签发/更新/吊销业务 API Key' },
  { code: 'routing', label: '路由运维 (routing)', desc: '含只读权限 + 配置模型/降级路径/渠道/熔断/告警/Session Header 与调试台' },
  { code: 'admin', label: '全权限 (admin)', desc: '完整管理权限，含配置导入、Trace 清理以及管理令牌自身的签发与吊销' },
]

const rows = ref<AdminTokenView[]>([])
const dialogOpen = ref(false)
const editingId = ref<number | null>(null)
const saving = ref(false)
const togglingId = ref<number | null>(null)
const createdToken = ref<CreatedAdminToken | null>(null)

const form = ref<{
  name: string
  scopes: AdminScope[]
  enabled: boolean
}>({
  name: '',
  scopes: ['read'],
  enabled: true,
})
/** 有效期选项：天数，0 为永不过期，'keep' 为编辑时保持原来的时间 */
const expiry = ref<number | 'keep'>(90)
const EXPIRY_OPTIONS = [
  { value: 7, label: '7 天' },
  { value: 30, label: '30 天' },
  { value: 90, label: '90 天' },
  { value: 0, label: '永不过期' },
]
const expiryOptions = computed(() =>
  editingId.value != null && originalExpiresAt.value ? [{ value: 'keep', label: '保持不变' }, ...EXPIRY_OPTIONS] : EXPIRY_OPTIONS)
const originalExpiresAt = ref<string | null>(null)
const expiresAt = computed(() => {
  if (expiry.value === 'keep') return originalExpiresAt.value
  return expiry.value ? new Date(Date.now() + expiry.value * 86_400_000).toISOString() : null
})
const formRef = ref<FormInstance>()
const rules: FormRules = {
  name: [{ required: true, message: '请填写令牌名称', trigger: 'blur' }],
  scopes: [{ required: true, type: 'array', min: 1, message: '至少选择一项权限', trigger: 'change' }],
}
const { beforeClose } = useUnsavedGuard(() => dialogOpen.value, () => [form.value.name, form.value.scopes, expiry.value])

/** 上级权限已经包含的下级权限：显示为已勾选、不能单独取消 */
const isImplied = (code: AdminScope) =>
  (code !== 'admin' && form.value.scopes.includes('admin'))
  || (code === 'read' && form.value.scopes.some((s) => s === 'keys' || s === 'routing'))

function toggleScope(code: AdminScope, on: boolean) {
  form.value.scopes = on ? [...form.value.scopes, code] : form.value.scopes.filter((s) => s !== code)
  formRef.value?.validateField('scopes').catch(() => {})
}

const gatewayOrigin = computed(() =>
  typeof location !== 'undefined' && location.origin ? location.origin : 'http://localhost:8080',
)

const cliLoginSnippet = computed(() => {
  if (!createdToken.value) return ''
  return `# 1. 登录并保存凭据到 ~/.llmgw/config.json（权限 0600）
llmgw auth login --url ${gatewayOrigin.value} --token ${createdToken.value.token}

# 2. 验证当前权限范围
llmgw auth whoami

# 3. 也可以通过环境变量免登录运行（适合 CI / 容器内 Agent）
export LLMGW_URL="${gatewayOrigin.value}"
export LLMGW_TOKEN="${createdToken.value.token}"`
})

const quickGuideSnippet = computed(() => `# 安装 llmgw CLI（仓库根目录执行一次）
cd cli && npm install && npm run build && npm link

# 常见 Agent 调用命令（管道或非交互终端自动输出 JSON）
llmgw keys create --user 1 --name "react-agent-key" --budget 50 --period monthly
llmgw sessions list --tag-key agent --tag-value researcher --size 10
llmgw sessions replay react-sess-20261217-01
llmgw channels health
llmgw matrix`)

const { loading, loadError, load } = useLoad(async () => {
  rows.value = await api<AdminTokenView[]>('GET', '/tokens')
}, () => rows.value.length > 0)

onMounted(() => {
  void load()
})

function openCreate() {
  editingId.value = null
  form.value = { name: '', scopes: ['read'], enabled: true }
  originalExpiresAt.value = null
  expiry.value = 90
  dialogOpen.value = true
  formRef.value?.clearValidate()
}

function openEdit(row: AdminTokenView) {
  editingId.value = row.id
  form.value = {
    name: row.name,
    scopes: [...row.scopes],
    enabled: row.enabled,
  }
  originalExpiresAt.value = row.expiresAt
  expiry.value = row.expiresAt ? 'keep' : 0
  dialogOpen.value = true
  formRef.value?.clearValidate()
}

function isExpired(row: AdminTokenView): boolean {
  return Boolean(row.expiresAt && new Date(row.expiresAt).getTime() <= Date.now())
}

async function save() {
  if (!(await formRef.value?.validate().catch(() => false))) return
  const name = form.value.name.trim()
  const payload: AdminTokenUpsert = {
    name,
    scopes: [...form.value.scopes],
    enabled: form.value.enabled,
    expiresAt: expiresAt.value,
  }
  saving.value = true
  try {
    if (editingId.value == null) {
      const res = await api<CreatedAdminToken>('POST', '/tokens', payload)
      dialogOpen.value = false
      createdToken.value = res
      toast.success(`已签发 Agent 令牌「${res.name}」`)
    } else {
      await api('PUT', `/tokens/${editingId.value}`, payload)
      dialogOpen.value = false
      toast.success(`已更新 Agent 令牌「${name}」`)
    }
    await load()
  } finally {
    saving.value = false
  }
}

async function toggleEnabled(row: AdminTokenView, nextEnabled: boolean) {
  togglingId.value = row.id
  try {
    await api('PUT', `/tokens/${row.id}`, {
      name: row.name,
      scopes: row.scopes,
      enabled: nextEnabled,
      expiresAt: row.expiresAt,
    } satisfies AdminTokenUpsert)
    toast.success(`令牌「${row.name}」已${nextEnabled ? '启用' : '停用'}`)
    await load()
  } finally {
    togglingId.value = null
  }
}

async function remove(row: AdminTokenView) {
  await confirmDanger(
    `吊销令牌「${row.name}」？`,
    '删除后使用该令牌的 Agent / CLI 将立即收到 401，无法恢复。',
    '吊销',
  )
  await api('DELETE', `/tokens/${row.id}`)
  toast.success(`令牌「${row.name}」已吊销`)
  await load()
}
</script>

<template>
  <div class="tokens-page">
    <Teleport to="#page-actions" defer>
      <el-button type="primary" @click="openCreate">
        <PhPlus :size="15" weight="bold" />签发 Agent 令牌
      </el-button>
    </Teleport>

    <section class="panel">
      <div class="panel-toolbar">
        <div class="toolbar-title">
          <h2>Agent / CLI 管理令牌</h2>
          <span class="toolbar-count num">共 {{ rows.length }} 把令牌</span>
        </div>
      </div>

      <div class="info-strip">
        <PhInfo :size="14" />
        <span>
          给外部 AI Agent 或 <code class="mono">llmgw</code> CLI 签发独立的受控管理令牌（前缀 <code class="mono">agw_adm_</code>），无需暴露超级 <code class="mono">GATEWAY_ADMIN_TOKEN</code>；支持按 Scope 最小权限隔离、独立吊销，所有写操作均在「审计与备份」记录具体操作者。
        </span>
      </div>

      <TableSkeleton v-if="loading && !rows.length" :cols="6" :rows="3" />
      <LoadError v-else-if="loadError" what="令牌" :message="loadError" :loading="loading" @retry="load" />
      <EmptyState
        v-else-if="!rows.length"
        title="还没有签发 Agent 管理令牌"
        description="签发一把带最小权限（如只读观测或密钥管理）的令牌，即可让外部 Agent 通过 llmgw CLI 自动开 Key、排查 Session 或检查渠道健康。"
      >
        <el-button type="primary" @click="openCreate"><PhPlus :size="14" />签发第一把令牌</el-button>
      </EmptyState>

      <el-table v-else :data="rows" border :fit="true">
        <el-table-column label="启用" width="76">
          <template #default="{ row }: { row: AdminTokenView }">
            <el-switch :model-value="row.enabled" :loading="togglingId === row.id" size="small"
              :aria-label="`启用 ${row.name}`" @change="toggleEnabled(row, Boolean($event))" />
          </template>
        </el-table-column>
        <el-table-column label="名称 / 前缀" min-width="210">
          <template #default="{ row }: { row: AdminTokenView }">
            <div class="name-cell">
              <span class="tok-name">{{ row.name }}</span>
              <span class="mono tok-prefix">{{ row.tokenPrefix }}…</span>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="权限范围" min-width="210">
          <template #default="{ row }: { row: AdminTokenView }">
            <div class="scope-chips">
              <span v-for="s in row.scopes" :key="s" class="scope-chip" :class="`s-${s}`">
                {{ ADMIN_SCOPE_LABEL[s] ?? s }}
              </span>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="状态" width="120">
          <template #default="{ row }: { row: AdminTokenView }">
            <StatusBadge v-if="!row.enabled" kind="neutral" label="已停用" />
            <StatusBadge v-else-if="isExpired(row)" kind="err" label="已过期" />
            <StatusBadge v-else kind="ok" label="生效中" />
          </template>
        </el-table-column>

        <el-table-column label="过期时间" width="152">
          <template #default="{ row }: { row: AdminTokenView }">
            <span class="num muted-sm">{{ row.expiresAt ? fmtShortTime(row.expiresAt) : '永不过期' }}</span>
          </template>
        </el-table-column>

        <el-table-column label="最近使用" width="136">
          <template #default="{ row }: { row: AdminTokenView }">
            <span class="muted-sm">{{ fmtAgo(row.lastUsedAt) }}</span>
          </template>
        </el-table-column>

        <el-table-column label="操作" width="147" align="right" header-align="right" fixed="right">
          <template #default="{ row }: { row: AdminTokenView }">
            <div class="table-ops">
              <button type="button" class="op-btn" @click="openEdit(row)">编辑</button>
              <button type="button" class="op-btn danger" @click="remove(row)">吊销</button>
            </div>
          </template>
        </el-table-column>
      </el-table>
    </section>

    <section class="panel panel-body cli-guide-panel">
      <div class="guide-head">
        <PhTerminalWindow :size="16" class="guide-icon" />
        <h3>llmgw CLI 快速上手（供外部 Agent 调用）</h3>
      </div>
      <p class="guide-desc">
        仓库内置零运行时依赖 TypeScript CLI（<code class="mono">cli/</code>）及 Agent Skill 说明（<code class="mono">cli/SKILL.md</code>），支持管道自动 JSON 输出与结构化错误码。
      </p>
      <CodeBlock :code="quickGuideSnippet" lang="bash" compact />
    </section>

    <!-- 签发 / 编辑弹窗 -->
    <el-dialog
      append-to-body
      v-model="dialogOpen"
      :before-close="beforeClose"
      :title="editingId == null ? '签发 Agent 管理令牌' : '编辑 Agent 管理令牌'"
      width="560px"
    >
      <el-form id="token-form" ref="formRef" :model="form" :rules="rules" label-width="88px" @submit.prevent="save">
        <el-form-item label="令牌名称" prop="name">
          <el-input v-model="form.name" placeholder="比如 sre-readonly" maxlength="64" />
        </el-form-item>

        <el-form-item label="权限范围" prop="scopes">
          <div class="scope-group" role="group" aria-label="权限范围">
            <div v-for="opt in SCOPE_OPTIONS" :key="opt.code" class="scope-opt">
              <el-checkbox
                :model-value="form.scopes.includes(opt.code) || isImplied(opt.code)"
                :disabled="isImplied(opt.code)"
                @change="toggleScope(opt.code, Boolean($event))"
              >{{ opt.label }}</el-checkbox>
              <p class="scope-desc">{{ opt.desc }}</p>
            </div>
          </div>
        </el-form-item>

        <el-form-item label="有效期">
          <SegmentedControl v-model="expiry" :options="expiryOptions" size="sm" aria-label="有效期" />
          <div class="form-hint num">{{ expiresAt ? `${fmtShortTime(expiresAt)} 自动失效` : '一直有效，直到手动停用或吊销' }}</div>
        </el-form-item>
      </el-form>

      <template #footer>
        <el-button @click="dialogOpen = false">取消</el-button>
        <el-button type="primary" :loading="saving" native-type="submit" form="token-form">
          {{ editingId == null ? '签发' : '保存' }}
        </el-button>
      </template>
    </el-dialog>

    <!-- 一次性明文令牌与 CLI 登录命令展示弹窗 -->
    <el-dialog
      append-to-body
      :model-value="createdToken != null"
      title="Agent 管理令牌已签发（请立即保存）"
      width="620px"
      :close-on-click-modal="false"
      :close-on-press-escape="false"
      @close="createdToken = null"
    >
      <div v-if="createdToken" class="created-body">
        <div class="warn-box">
          <PhShieldWarning :size="16" />
          <span>明文令牌仅展示这一次，关闭弹窗后无法再次查看；如丢失请吊销并重新签发。</span>
        </div>

        <div class="token-reveal">
          <code class="mono">{{ createdToken.token }}</code>
          <el-button type="primary" @click="copyText(createdToken.token, '已复制管理令牌')">
            <PhCopy :size="13" />复制令牌
          </el-button>
        </div>

        <div class="cli-init-box">
          <div class="cli-init-title">一键配置 llmgw CLI</div>
          <CodeBlock :code="cliLoginSnippet" lang="bash" compact />
        </div>
      </div>

      <template #footer>
        <el-button @click="createdToken = null">我已保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.tokens-page {
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.name-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.tok-name {
  font-weight: 500;
  color: var(--text-primary);
}
.tok-prefix {
  font-size: 11px;
  color: var(--text-tertiary);
}
.scope-chips {
  display: flex;
  gap: 5px;
  flex-wrap: wrap;
}
.scope-chip {
  font-size: 11px;
  padding: 1px 7px;
  border-radius: var(--r-xs);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  color: var(--text-secondary);
}
.scope-chip.s-keys,
.scope-chip.s-routing {
  color: var(--accent);
  background: var(--accent-soft);
  border-color: var(--accent-border);
}
.scope-chip.s-admin {
  color: var(--warn-text);
  background: var(--warn-bg);
  border-color: var(--warn-border);
}
.muted-sm {
  font-size: 12px;
  color: var(--text-secondary);
}
.cli-guide-panel {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.guide-head {
  display: flex;
  align-items: center;
  gap: 8px;
}
.guide-head h3 {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: var(--text-primary);
}
.guide-icon {
  color: var(--accent);
}
.guide-desc {
  margin: 0;
  font-size: 13px;
  color: var(--text-secondary);
}
.scope-group {
  display: flex;
  flex-direction: column;
  gap: 8px;
  width: 100%;
}
.scope-opt {
  padding: 8px 10px;
  border-radius: var(--r-sm);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
}
.scope-desc {
  margin: 2px 0 0 22px;
  font-size: 12px;
  color: var(--text-tertiary);
  line-height: 1.4;
}
.expiry-row {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}
.created-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.token-reveal {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 10px 12px;
  border-radius: var(--r-md);
  border: 1px solid var(--accent-border);
  background: var(--accent-soft);
}
.token-reveal code {
  font-size: 12px;
  word-break: break-all;
  color: var(--text-primary);
}
.cli-init-title {
  font-size: 13px;
  font-weight: 500;
  margin-bottom: 6px;
  color: var(--text-primary);
}
</style>
