<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import {
  PhArrowCounterClockwise,
  PhArrowRight,
  PhCheck,
  PhCode,
  PhCopy,
  PhEye,
  PhEyeSlash,
  PhInfo,
  PhListMagnifyingGlass,
  PhPlus,
  PhTerminalWindow,
} from '@phosphor-icons/vue'
import { api, type Model } from '../api'
import { SUPPORTED_UPSTREAM_SUMMARY } from '../constants/protocols'
import { copyToClipboard } from '../utils/clipboard'
import { useSlidingIndicator } from '../composables/useSlidingIndicator'
import CodeBlock from '../components/CodeBlock.vue'
import SegmentedControl from '../components/SegmentedControl.vue'
import StatusBadge, { type BadgeKind } from '../components/StatusBadge.vue'
import {
  buildClientSnippet,
  buildSdkSnippet,
  DEFAULT_API_KEY_PLACEHOLDER,
  FALLBACK_MODELS,
  getDefaultGatewayBaseUrl,
  INGRESS_PROTOCOLS,
  isDevGatewayFallback,
  maskPreviewKey,
  resolveGatewayBase,
  type ClientApp,
  type IngressProtocol,
  type SdkLang,
} from '../utils/guideSnippets'

interface ModelOption {
  name: string
  meta: string
}

const router = useRouter()
const isMac = typeof navigator !== 'undefined' && navigator.platform.toLowerCase().includes('mac')
const OPENAI_ERR_SHAPE = '{"error":{...}}'
const ANTHROPIC_ERR_KEY = '"type":"error"'
const isDevMode = isDevGatewayFallback()
const defaultBaseUrl = getDefaultGatewayBaseUrl()
const BASE_URL_STORAGE_KEY = `gateway-guide-base-url:${typeof window !== 'undefined' ? window.location.origin : 'default'}`

function loadSavedBaseUrl(): string {
  try {
    const saved = localStorage.getItem(BASE_URL_STORAGE_KEY)?.trim()
    if (saved) return saved
  } catch {
    // 隐私模式或禁用存储时回退默认地址
  }
  return defaultBaseUrl
}

const baseUrlInput = ref(loadSavedBaseUrl())
const catalogModels = ref<Model[]>([])
const defaultModel = ref<string>(FALLBACK_MODELS[0])
const selectedModel = ref<string>(FALLBACK_MODELS[0])
/** 预览 API Key 仅存当前页面内存，绝不写入 localStorage / sessionStorage。 */
const previewKey = ref('')
const showKey = ref(false)

const workspaceMode = ref<'sdk' | 'client'>('sdk')
const activeProtocol = ref<IngressProtocol>('openai')
const activeSdkLang = ref<SdkLang>('curl')
const activeClientApp = ref<ClientApp>('claude_code')
const protoTabsRef = ref<HTMLElement | null>(null)

const WORKSPACE_MODE_OPTIONS = [
  { value: 'sdk', label: '代码 SDK', icon: PhCode },
  { value: 'client', label: '主流客户端', icon: PhTerminalWindow },
] as const

const {
  style: protoBarStyle,
  ready: protoBarReady,
  visible: protoBarVisible,
} = useSlidingIndicator({
  container: protoTabsRef,
  activeKey: activeProtocol,
  activeSelector: '.underline-tab.active',
  axis: 'x',
})

const snippetTransitionKey = computed(() =>
  workspaceMode.value === 'sdk'
    ? `sdk:${activeProtocol.value}:${activeSdkLang.value}`
    : `client:${activeClientApp.value}`,
)

const traceInput = ref('')
const copiedTarget = ref<string | null>(null)
let copyResetTimer: ReturnType<typeof setTimeout> | undefined

onBeforeUnmount(() => {
  if (copyResetTimer) clearTimeout(copyResetTimer)
})

const resolvedBaseUrl = computed(() => resolveGatewayBase(baseUrlInput.value))
const isBaseUrlModified = computed(() => resolvedBaseUrl.value !== defaultBaseUrl)
const isDirty = computed(
  () => isBaseUrlModified.value || selectedModel.value.trim() !== defaultModel.value || previewKey.value.trim().length > 0,
)

watch(baseUrlInput, (val) => {
  try {
    const normalized = resolveGatewayBase(val)
    if (!val.trim() || normalized === defaultBaseUrl) {
      localStorage.removeItem(BASE_URL_STORAGE_KEY)
    } else {
      localStorage.setItem(BASE_URL_STORAGE_KEY, val.trim())
    }
  } catch {
    // 忽略本地存储不可用场景
  }
})

/** 模型下拉选项：优先展示真实目录（含别名与启用渠道数），目录为空时回退 gpt-4o / claude-sonnet-4。 */
const modelOptions = computed<ModelOption[]>(() => {
  if (!catalogModels.value.length) {
    return [
      { name: FALLBACK_MODELS[0], meta: '默认示例 · OpenAI' },
      { name: FALLBACK_MODELS[1], meta: '默认示例 · Anthropic' },
    ]
  }
  return catalogModels.value.map((m) => {
    const enabledCount = m.deployments.filter((d) => d.enabled).length
    const parts: string[] = []
    if (m.aliases.length) {
      const shown = m.aliases.slice(0, 2).join(', ')
      parts.push(`别名 ${shown}${m.aliases.length > 2 ? ` +${m.aliases.length - 2}` : ''}`)
    }
    if (enabledCount > 0) parts.push(`${enabledCount} 启用渠道`)
    else parts.push('暂无启用渠道')
    if (m.inputPrice == null) parts.push('未定价')
    return { name: m.name, meta: parts.join(' · ') }
  })
})

async function loadCatalogModels() {
  try {
    const list = await api<Model[]>('GET', '/models')
    catalogModels.value = list
    if (!list.length) return
    const best =
      list.find((m) => m.inputPrice != null && m.deployments.some((d) => d.enabled))
      ?? list.find((m) => m.deployments.some((d) => d.enabled))
      ?? list[0]
    defaultModel.value = best.name
    if (selectedModel.value === FALLBACK_MODELS[0] || !selectedModel.value.trim()) {
      selectedModel.value = best.name
    }
  } catch {
    // 拉取失败时 api() 已弹出错误提示，页面继续使用默认回退模型名
  }
}

onMounted(() => {
  loadCatalogModels()
})

const realSnippetParams = computed(() => ({
  baseUrl: resolvedBaseUrl.value,
  model: selectedModel.value.trim() || defaultModel.value,
  apiKey: previewKey.value.trim() || DEFAULT_API_KEY_PLACEHOLDER,
}))

/** 预览 Key 处于掩码态时，屏幕展示掩码版本，但点击复制始终输出真实完整 Key。 */
const displaySnippetParams = computed(() => {
  const hasRealKey = previewKey.value.trim().length > 0
  if (!hasRealKey || showKey.value) return realSnippetParams.value
  return {
    ...realSnippetParams.value,
    apiKey: maskPreviewKey(previewKey.value),
  }
})

const activeSnippet = computed(() =>
  workspaceMode.value === 'sdk'
    ? buildSdkSnippet(activeSdkLang.value, activeProtocol.value, realSnippetParams.value)
    : buildClientSnippet(activeClientApp.value, realSnippetParams.value),
)

const activeDisplaySnippet = computed(() =>
  workspaceMode.value === 'sdk'
    ? buildSdkSnippet(activeSdkLang.value, activeProtocol.value, displaySnippetParams.value)
    : buildClientSnippet(activeClientApp.value, displaySnippetParams.value),
)

const SDK_LANG_OPTIONS: readonly { id: SdkLang; label: string }[] = [
  { id: 'curl', label: 'curl' },
  { id: 'python', label: 'Python' },
  { id: 'node', label: 'Node.js' },
]

const CLIENT_APP_OPTIONS: readonly { id: ClientApp; label: string }[] = [
  { id: 'claude_code', label: 'Claude Code' },
  { id: 'codex_cli', label: 'Codex CLI' },
  { id: 'cursor_cherry', label: 'Cursor & Cherry Studio' },
]

interface StatusGuideRow {
  code: number
  kind: BadgeKind
  errorType: string
  reason: string
  links: readonly { label: string; to: string | { path: string; query?: Record<string, string> } }[]
}

/** 严格对照后端 RelayFilter 链与 BillingService / ForwardFilter 真实触发条件。 */
const STATUS_GUIDE_ROWS: readonly StatusGuideRow[] = [
  {
    code: 401,
    kind: 'err',
    errorType: 'authentication_error',
    reason: 'API Key 缺失、无效或已停用；注意 /v1/models 与 OpenAI 入口仅认 Bearer 头',
    links: [{ label: 'API Key', to: '/keys' }],
  },
  {
    code: 402,
    kind: 'warn',
    errorType: 'insufficient_quota',
    reason: '所属用户账户余额 ≤ 0，请先充值',
    links: [{ label: '用户', to: '/users' }],
  },
  {
    code: 404,
    kind: 'warn',
    errorType: 'model_not_found',
    reason: '请求的 model 不在对外模型目录中，也不是已配置的模型别名',
    links: [{ label: '模型', to: '/models' }],
  },
  {
    code: 429,
    kind: 'warn',
    errorType: 'rate_limit_error',
    reason: '超过该 API Key 的每分钟上限（rpmLimit），响应附带 Retry-After 秒数',
    links: [{ label: 'API Key', to: '/keys' }],
  },
  {
    code: 502,
    kind: 'err',
    errorType: 'upstream_error',
    reason: '已尝试全部候选上游渠道但均失败，可凭 x-trace-id 查看各渠道报错',
    links: [{ label: '请求 Trace', to: { path: '/logs', query: { status: '502' } } }],
  },
  {
    code: 503,
    kind: 'err',
    errorType: 'model_not_available / upstream_unavailable',
    reason: '模型未配置价格、无已启用渠道提供该模型，或全部渠道处于熔断冷却中',
    links: [
      { label: '渠道', to: '/channels' },
      { label: '熔断策略', to: '/breaker' },
    ],
  },
]

function selectProtocolCard(id: IngressProtocol) {
  activeProtocol.value = id
  workspaceMode.value = 'sdk'
}

function resetBaseUrl() {
  baseUrlInput.value = defaultBaseUrl
}

function resetConfig() {
  baseUrlInput.value = defaultBaseUrl
  selectedModel.value = defaultModel.value
  previewKey.value = ''
  showKey.value = false
}

async function copyInline(targetId: string, text: string, successMsg: string) {
  const ok = await copyToClipboard(text, { successMessage: successMsg })
  if (!ok) return
  copiedTarget.value = targetId
  if (copyResetTimer) clearTimeout(copyResetTimer)
  copyResetTimer = setTimeout(() => {
    if (copiedTarget.value === targetId) copiedTarget.value = null
  }, 1800)
}

function goTrace() {
  const id = traceInput.value.trim()
  if (!id) return
  router.push({ path: '/logs', query: { traceId: id } })
}
</script>

<template>
  <div class="guide page-view">
    <Teleport to="#page-actions" defer>
      <el-button v-if="isDirty" text @click="resetConfig">
        <PhArrowCounterClockwise :size="14" />恢复默认
      </el-button>
      <el-button @click="router.push('/keys?action=new')">
        <PhPlus :size="14" />新建密钥
      </el-button>
    </Teleport>

    <!-- 顶部交互式参数工作台（Live Config Bar，不吸顶） -->
    <section class="panel config-panel" aria-label="实时示例参数">
      <div class="config-grid">
        <div class="cfg-field">
          <div class="cfg-label">
            <label for="guide-base-url">网关地址（Base URL）</label>
            <button v-if="isBaseUrlModified" type="button" class="inline-action" @click="resetBaseUrl">
              恢复默认地址
            </button>
            <el-tooltip
              v-else-if="isDevMode"
              content="开发模式下 Vite（5173）仅代理 /admin，未代理 /v1；已自动指向本地 8080 网关，可随时改为线上域名"
              placement="top"
            >
              <span class="micro-pill">本地开发 :8080</span>
            </el-tooltip>
          </div>
          <el-input
            id="guide-base-url"
            v-model="baseUrlInput"
            :placeholder="defaultBaseUrl"
            spellcheck="false"
            class="mono-input"
          >
            <template #suffix>
              <button
                type="button"
                class="input-icon-btn"
                :class="{ copied: copiedTarget === 'base-url' }"
                :aria-label="copiedTarget === 'base-url' ? '已复制网关地址' : '复制网关地址'"
                @click="copyInline('base-url', resolvedBaseUrl, '已复制网关地址')"
              >
                <PhCheck v-if="copiedTarget === 'base-url'" :size="14" weight="bold" />
                <PhCopy v-else :size="14" />
              </button>
            </template>
          </el-input>
        </div>

        <div class="cfg-field">
          <div class="cfg-label">
            <label for="guide-model">示例模型（Model）</label>
            <span class="micro-pill">{{ catalogModels.length ? `目录 ${catalogModels.length} 个` : '示例回退' }}</span>
          </div>
          <el-select
            id="guide-model"
            v-model="selectedModel"
            filterable
            allow-create
            default-first-option
            placeholder="选择或输入模型名"
            class="mono-select"
            style="width: 100%"
          >
            <el-option
              v-for="opt in modelOptions"
              :key="opt.name"
              :label="opt.name"
              :value="opt.name"
            >
              <div class="model-opt">
                <span class="mono model-opt-name">{{ opt.name }}</span>
                <span class="model-opt-meta">{{ opt.meta }}</span>
              </div>
            </el-option>
          </el-select>
        </div>

        <div class="cfg-field">
          <div class="cfg-label">
            <label for="guide-api-key">预览 API Key</label>
            <span class="micro-pill">仅内存预览 · 不落盘</span>
          </div>
          <el-input
            id="guide-api-key"
            v-model="previewKey"
            :type="showKey ? 'text' : 'password'"
            :placeholder="DEFAULT_API_KEY_PLACEHOLDER"
            clearable
            autocomplete="off"
            spellcheck="false"
            class="mono-input"
          >
            <template #suffix>
              <button
                type="button"
                class="input-icon-btn"
                :aria-label="showKey ? '隐藏明文密钥' : '显示明文密钥'"
                @click="showKey = !showKey"
              >
                <PhEyeSlash v-if="showKey" :size="14" />
                <PhEye v-else :size="14" />
              </button>
            </template>
          </el-input>
        </div>
      </div>

      <div class="config-foot">
        <PhInfo :size="14" />
        <span>修改上方参数，下方全部代码与客户端配置实时同步；网关支持 {{ SUPPORTED_UPSTREAM_SUMMARY }} 等上游协议透明互转。</span>
      </div>
    </section>

    <!-- 区块 A：4 套标准协议入口速查卡（对话 + 向量）+ GET /v1/models 发现端点 -->
    <section class="proto-section" aria-label="标准协议入口">
      <div class="proto-grid">
        <div
          v-for="proto in INGRESS_PROTOCOLS"
          :key="proto.id"
          class="panel proto-card"
          :class="{ active: activeProtocol === proto.id }"
          role="button"
          tabindex="0"
          :aria-pressed="activeProtocol === proto.id"
          @click="selectProtocolCard(proto.id)"
          @keydown.enter.prevent="selectProtocolCard(proto.id)"
          @keydown.space.prevent="selectProtocolCard(proto.id)"
        >
          <div class="proto-top">
            <h2>{{ proto.label }}</h2>
            <span v-if="activeProtocol === proto.id" class="proto-active-pill">当前查看</span>
          </div>

          <div class="endpoint-groove">
            <span class="method-tag post mono">{{ proto.method }}</span>
            <code class="mono endpoint-path" :title="`${resolvedBaseUrl}${proto.path}`">{{ proto.path }}</code>
            <button
              type="button"
              class="mini-copy"
              :class="{ copied: copiedTarget === `proto-${proto.id}` }"
              :title="`复制完整地址 ${resolvedBaseUrl}${proto.path}`"
              @click.stop="copyInline(`proto-${proto.id}`, `${resolvedBaseUrl}${proto.path}`, `已复制 ${proto.path} 地址`)"
            >
              <PhCheck v-if="copiedTarget === `proto-${proto.id}`" :size="13" weight="bold" />
              <PhCopy v-else :size="13" />
            </button>
          </div>

          <div class="proto-auth">
            <code class="mono auth-chip">{{ proto.authHeader }}</code>
            <span class="auth-note">{{ proto.authNote }}</span>
          </div>
          <p class="proto-use">{{ proto.useCase }}</p>
        </div>
      </div>

      <div class="models-strip surface-card">
        <span class="method-tag get mono">GET</span>
        <code class="mono models-path">/v1/models</code>
        <button
          type="button"
          class="mini-copy"
          :class="{ copied: copiedTarget === 'proto-models' }"
          :title="`复制完整地址 ${resolvedBaseUrl}/v1/models`"
          @click="copyInline('proto-models', `${resolvedBaseUrl}/v1/models`, '已复制 /v1/models 地址')"
        >
          <PhCheck v-if="copiedTarget === 'proto-models'" :size="13" weight="bold" />
          <PhCopy v-else :size="13" />
        </button>
        <span class="models-desc">
          模型发现接口 · 仅支持 <code class="mono inline-code">Authorization: Bearer &lt;KEY&gt;</code> · 返回已有启用渠道的对外统一模型名（不计费、不限流、不返回 <code class="mono inline-code">x-trace-id</code>）
        </span>
      </div>
    </section>

    <!-- 区块 B + C：宽屏双栏工作区 -->
    <div class="workspace-grid">
      <!-- 左主栏：分场景代码示例工作台 -->
      <section class="panel code-workspace" aria-label="代码示例与客户端配置">
        <div class="panel-toolbar workspace-toolbar">
          <SegmentedControl
            v-model="workspaceMode"
            :options="WORKSPACE_MODE_OPTIONS"
            class="mode-segmented"
            aria-label="接入方式"
          />

          <div class="pill-tabs" role="tablist" :aria-label="workspaceMode === 'sdk' ? '编程语言' : '客户端'">
            <template v-if="workspaceMode === 'sdk'">
              <button
                v-for="item in SDK_LANG_OPTIONS"
                :key="item.id"
                type="button"
                role="tab"
                :aria-selected="activeSdkLang === item.id"
                class="pill-tab"
                :class="{ active: activeSdkLang === item.id }"
                @click="activeSdkLang = item.id"
              >
                {{ item.label }}
              </button>
            </template>
            <template v-else>
              <button
                v-for="item in CLIENT_APP_OPTIONS"
                :key="item.id"
                type="button"
                role="tab"
                :aria-selected="activeClientApp === item.id"
                class="pill-tab"
                :class="{ active: activeClientApp === item.id }"
                @click="activeClientApp = item.id"
              >
                {{ item.label }}
              </button>
            </template>
          </div>
        </div>

        <div v-if="workspaceMode === 'sdk'" class="protocol-subbar underline-tabs has-sliding-bar" role="tablist" aria-label="入口协议">
          <span class="subbar-label">入口协议</span>
          <div ref="protoTabsRef" class="subbar-items">
            <button
              v-for="proto in INGRESS_PROTOCOLS"
              :key="proto.id"
              type="button"
              role="tab"
              :aria-selected="activeProtocol === proto.id"
              class="underline-tab"
              :class="{ active: activeProtocol === proto.id }"
              @click="activeProtocol = proto.id"
            >
              {{ proto.label }}
            </button>
            <span
              v-show="protoBarVisible"
              class="underline-tabs__bar"
              :class="{ 'is-ready': protoBarReady }"
              :style="protoBarStyle"
              aria-hidden="true"
            />
          </div>
        </div>

        <div class="code-stage">
          <Transition name="tab-panel" mode="out-in">
            <div :key="snippetTransitionKey" class="code-stage-pane">
              <CodeBlock
                :code="activeSnippet.code"
                :display-code="activeDisplaySnippet.code"
                :lang="activeSnippet.lang"
                :filename="activeSnippet.filename"
                copied-toast="已复制完整配置代码"
              />

              <ul v-if="workspaceMode === 'client' && activeSnippet.tips?.length" class="client-tips">
                <li v-for="(tip, idx) in activeSnippet.tips" :key="idx">
                  <PhInfo :size="13" />
                  <span>{{ tip }}</span>
                </li>
              </ul>
            </div>
          </Transition>
        </div>
      </section>

      <!-- 右伴随栏：两张排障速查卡 -->
      <aside class="side-rail" aria-label="联调与排障速查">
        <section class="panel side-card">
          <div class="side-head">
            <PhListMagnifyingGlass :size="16" class="side-icon" />
            <h3 class="section-title">x-trace-id 联调直达</h3>
          </div>
          <p class="side-desc">
            <code class="mono inline-code">POST</code> 转发入口的所有响应均携带全小写
            <code class="mono inline-code">x-trace-id</code> 头；其中 401 鉴权失败与 400/413 请求体校验失败不落库 Trace。
          </p>
          <div class="trace-form">
            <el-input
              v-model="traceInput"
              placeholder="粘贴响应头 x-trace-id（UUID）"
              clearable
              spellcheck="false"
              class="mono-input"
              @keyup.enter="goTrace"
            />
            <el-button type="primary" :disabled="!traceInput.trim()" @click="goTrace">查 Trace</el-button>
          </div>
          <p class="side-foot">
            任意页面按 <kbd>{{ isMac ? '⌘' : 'Ctrl' }} K</kbd> 直接粘贴 UUID 也可跳转至该条 Trace。
          </p>
        </section>

        <section class="panel side-card">
          <div class="side-head">
            <h3 class="section-title">常见状态码速查</h3>
            <span class="micro-pill">真实网关契约</span>
          </div>
          <ul class="status-list">
            <li v-for="row in STATUS_GUIDE_ROWS" :key="row.code" class="guide-status-row">
              <div class="status-row-top">
                <StatusBadge :kind="row.kind" :label="row.code" />
                <code class="mono err-type">{{ row.errorType }}</code>
                <span class="status-links">
                  <button
                    v-for="lnk in row.links"
                    :key="lnk.label"
                    type="button"
                    class="jump-link"
                    @click="router.push(lnk.to)"
                  >
                    <span>{{ lnk.label }}</span>
                    <PhArrowRight :size="11" />
                  </button>
                </span>
              </div>
              <p class="status-reason">{{ row.reason }}</p>
            </li>
          </ul>
          <div class="error-format-note">
            <span>
              <code class="mono inline-code">400</code>（非 JSON 或缺 model）/<code class="mono inline-code">413</code>（体超 30MB）由网关直接拦截；上游 401/403/429/5xx 自动容灾切渠道。
              错体格式：OpenAI 为 <code class="mono inline-code">{{ OPENAI_ERR_SHAPE }}</code>，Anthropic 顶层多 <code class="mono inline-code">{{ ANTHROPIC_ERR_KEY }}</code>。
            </span>
          </div>
        </section>
      </aside>
    </div>
  </div>
</template>

<style scoped>
.guide {
  display: flex;
  flex-direction: column;
  gap: 16px;
  min-width: 0;
}

/* ---------- 顶部 Live Config Bar ---------- */

.config-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 230px), 1fr));
  gap: 14px;
  padding: 18px 20px;
}

.cfg-field {
  display: flex;
  flex-direction: column;
  gap: 6px;
  min-width: 0;
}

.cfg-label {
  min-height: 24px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 13px;
  font-weight: 500;
  color: var(--text-secondary);
}

.micro-pill {
  flex: none;
  font-size: 11px;
  font-weight: 500;
  padding: 2px 7px;
  border-radius: 9999px;
  color: var(--text-tertiary);
  background: var(--surface-recessed);
  border: 1px solid var(--border-subtle);
  white-space: nowrap;
}

.inline-action {
  padding: 0;
  border: 0;
  background: none;
  font-family: inherit;
  font-size: 12px;
  font-weight: 500;
  color: var(--accent);
  cursor: pointer;
}
.inline-action:hover { text-decoration: underline; }

.mono-input :deep(.el-input__inner),
.mono-select :deep(.el-select__selected-item) {
  font-family: var(--font-mono), monospace;
  font-size: 13px;
}

.input-icon-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 24px;
  height: 24px;
  padding: 0;
  border: 0;
  border-radius: var(--r-sm);
  background: transparent;
  color: var(--text-tertiary);
  cursor: pointer;
  transition: background-color 120ms var(--ease-quick), color 120ms var(--ease-quick);
}
.input-icon-btn:hover { background: var(--surface-recessed); color: var(--text-primary); }
.input-icon-btn.copied { color: var(--ok-text); }

.model-opt {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  width: 100%;
  min-width: 0;
}
.model-opt-name {
  font-size: 13px;
  font-weight: 500;
  overflow: hidden;
  text-overflow: ellipsis;
}
.model-opt-meta {
  flex: none;
  font-size: 11px;
  color: var(--text-tertiary);
}

.config-foot {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 20px;
  font-size: 12px;
  color: var(--text-secondary);
  border-top: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
}
.config-foot svg { flex: none; color: var(--text-tertiary); }

/* ---------- 区块 A：3 套协议入口速查卡 ---------- */

.proto-section {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.proto-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 16px;
}

.proto-card {
  padding: 16px 18px;
  display: flex;
  flex-direction: column;
  gap: 10px;
  cursor: pointer;
  min-width: 0;
  transition: border-color 140ms var(--ease-quick), box-shadow 140ms var(--ease-quick);
}

.proto-card:hover {
  border-color: var(--border-strong);
}

.proto-card.active {
  border-color: var(--primary-bg);
}

.proto-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.proto-top h2 {
  margin: 0;
  font-size: 16px;
  font-weight: 600;
  letter-spacing: -0.01em;
  color: var(--text-primary);
}

.proto-active-pill {
  font-size: 11px;
  font-weight: 500;
  padding: 2px 8px;
  border-radius: 9999px;
  color: var(--ok-text);
  background: var(--ok-bg);
}

.endpoint-groove {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 7px 10px;
  border-radius: var(--r-md);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
  min-width: 0;
}

.method-tag {
  flex: none;
  font-size: 11px;
  font-weight: 500;
  padding: 2px 6px;
  border-radius: var(--r-xs);
  line-height: 14px;
}
.method-tag.post {
  color: var(--ok-text);
  background: var(--ok-bg);
}
.method-tag.get {
  color: var(--accent);
  background: var(--accent-soft);
}

.endpoint-path {
  flex: 1;
  min-width: 0;
  font-size: 13px;
  font-weight: 500;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.mini-copy {
  flex: none;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 24px;
  height: 24px;
  padding: 0;
  border-radius: var(--r-sm);
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-tertiary);
  cursor: pointer;
  transition: background-color 120ms var(--ease-quick), color 120ms var(--ease-quick), border-color 120ms var(--ease-quick);
}
.mini-copy:hover {
  color: var(--text-primary);
  background: var(--surface-card);
  border-color: var(--border-default);
}
.mini-copy.copied {
  color: var(--ok-text);
  background: var(--ok-bg);
  border-color: var(--ok-border);
}

.proto-auth {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}

.auth-chip {
  display: inline-block;
  align-self: flex-start;
  max-width: 100%;
  font-size: 12px;
  padding: 2px 7px;
  border-radius: var(--r-xs);
  color: var(--text-primary);
  background: var(--surface-recessed);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.auth-note {
  font-size: 12px;
  color: var(--text-tertiary);
  line-height: 1.45;
}

.proto-use {
  margin: 0;
  font-size: 13px;
  color: var(--text-secondary);
  line-height: 1.5;
}

.models-strip {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 10px 18px;
  border-radius: var(--r-lg);
  font-size: 13px;
  color: var(--text-secondary);
}
.models-path {
  font-size: 13px;
  font-weight: 500;
  color: var(--text-primary);
}
.models-desc {
  line-height: 1.5;
}
.inline-code {
  font-size: 12px;
  padding: 1px 6px;
  border-radius: var(--r-xs);
  background: var(--surface-recessed);
  color: var(--text-primary);
}

/* ---------- 区块 B + C：宽屏双栏工作区 ---------- */

.workspace-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.55fr) minmax(320px, 0.85fr);
  gap: 16px;
  align-items: start;
}

.code-workspace {
  min-width: 0;
}

.workspace-toolbar {
  justify-content: space-between;
  gap: 10px;
}

.pill-tabs {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.pill-tab {
  height: 30px;
  padding: 0 12px;
  border-radius: 8px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-tertiary);
  font-family: inherit;
  font-size: 13px;
  font-weight: 400;
  cursor: pointer;
  white-space: nowrap;
  transition: background-color 140ms var(--ease-standard),
              border-color 140ms var(--ease-standard),
              color 140ms var(--ease-standard),
              transform var(--dur-instant) var(--ease-standard);
}

.pill-tab:hover {
  color: var(--text-primary);
  background: var(--surface-recessed);
}

.pill-tab:active {
  transform: scale(0.97);
}

.pill-tab.active {
  color: var(--primary-ink);
  background: var(--primary-bg);
  border-color: var(--primary-bg);
  font-weight: 500;
}

.protocol-subbar {
  padding: 0 20px;
  gap: 16px;
  background: var(--surface-card);
}

.subbar-label {
  flex: none;
  font-size: 12px;
  font-weight: 500;
  color: var(--text-tertiary);
  white-space: nowrap;
}

.subbar-items {
  position: relative;
  display: flex;
  align-items: center;
  gap: 24px;
  min-width: 0;
  overflow-x: auto;
  scrollbar-width: none;
}

.subbar-items .underline-tabs__bar {
  bottom: 0; /* 容器可横向滚动，伸出去会被裁掉 */
}

.code-stage {
  padding: 18px 20px 20px;
  min-width: 0;
}

.code-stage-pane {
  display: flex;
  flex-direction: column;
  gap: 12px;
  min-width: 0;
}

.client-tips {
  list-style: none;
  margin: 0;
  padding: 12px 14px;
  display: flex;
  flex-direction: column;
  gap: 6px;
  border-radius: var(--r-md);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
}

.client-tips li {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  font-size: 13px;
  line-height: 1.5;
  color: var(--text-secondary);
}

.client-tips svg {
  flex: none;
  margin-top: 3px;
  color: var(--text-tertiary);
}

/* ---------- 右伴随栏：排障速查卡 ---------- */

.side-rail {
  display: flex;
  flex-direction: column;
  gap: 16px;
  min-width: 0;
}

.side-card {
  padding: 18px 20px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  min-width: 0;
}

.side-head {
  display: flex;
  align-items: center;
  gap: 8px;
}
.side-head .micro-pill {
  margin-left: auto;
}
.side-icon {
  color: var(--text-secondary);
  flex: none;
}

.side-desc {
  margin: 0;
  font-size: 13px;
  line-height: 1.55;
  color: var(--text-secondary);
}

.trace-form {
  display: flex;
  align-items: center;
  gap: 8px;
}
.trace-form .el-input {
  flex: 1;
  min-width: 0;
}

.side-foot {
  margin: 0;
  font-size: 12px;
  color: var(--text-tertiary);
  line-height: 1.5;
}

.status-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
}

.guide-status-row {
  display: flex;
  flex-direction: column;
  align-items: stretch;
  gap: 6px;
  padding: 12px 0;
  border-bottom: 1px solid var(--border-subtle);
  text-align: left;
  white-space: normal;
  width: 100%;
  box-sizing: border-box;
}
.guide-status-row:first-child { padding-top: 2px; }
.guide-status-row:last-child { border-bottom: 0; padding-bottom: 2px; }

.status-row-top {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.err-type {
  font-family: var(--font-mono), monospace;
  font-size: 13px;
  color: var(--text-primary);
  word-break: break-word;
}

.status-links {
  margin-left: auto;
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
}

.jump-link {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 0;
  border: 0;
  background: none;
  font-family: inherit;
  font-size: 12px;
  font-weight: 500;
  color: var(--accent);
  cursor: pointer;
  white-space: nowrap;
}
.jump-link:hover { text-decoration: underline; }

.status-reason {
  margin: 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--text-secondary);
  text-align: left;
  white-space: normal;
}

.error-format-note {
  padding: 10px 12px;
  border-radius: var(--r-md);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
  font-size: 12px;
  line-height: 1.55;
  color: var(--text-tertiary);
}

/* ---------- 响应式断点 ---------- */

@media (max-width: 1279px) {
  .workspace-grid {
    grid-template-columns: 1fr;
  }
  .side-rail {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    align-items: start;
  }
}

@media (max-width: 1023px) {
  .config-grid {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 959px) {
  .proto-grid {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 767px) {
  .side-rail {
    grid-template-columns: 1fr;
  }
}
</style>
