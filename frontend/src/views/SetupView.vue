<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { PhArrowRight, PhCheckCircle, PhDownloadSimple } from '@phosphor-icons/vue'
import { api, copyText, type OfficialModelPrice, type OfficialPricingCatalog } from '../api'
import CodeBlock from '../components/CodeBlock.vue'
import SegmentedControl from '../components/SegmentedControl.vue'
import {
  CHANNEL_TEMPLATES, getChannelTemplate, suggestUniqueChannelName,
  type ChannelProtocol, type ChannelTemplateId,
} from '../constants/channelTemplates'
import { PROTOCOL_OPTIONS } from '../constants/protocols'
import { useLeaveGuard } from '../composables/useUnsavedGuard'
import { confirmAction, toast } from '../notify'
import { buildQuickKeySnippet, buildSdkSnippet, getDefaultGatewayBaseUrl, type QuickKeySnippetId, type SdkLang } from '../utils/guideSnippets'
import { matchOfficialModel } from '../utils/officialPricing'
import { runSetup, SETUP_BALANCE_USD } from '../utils/setup'

/** 首次配置：选厂商、填 Key、选模型，一次建好渠道、模型价格、用户余额与 API Key。 */
const router = useRouter()
const templateId = ref<ChannelTemplateId>('openai')
const template = computed(() => getChannelTemplate(templateId.value))
const protocol = ref<ChannelProtocol>('openai')
const baseUrl = ref(template.value.baseUrl)
const apiKey = ref('')
const upstreamModels = ref<string[]>([])
const selected = ref<string[]>([])
const official = ref<OfficialModelPrice[]>([])
const fetching = ref(false)
const saving = ref(false)
const createdKey = ref('')
const client = ref<QuickKeySnippetId>('claude_code')

const templateOptions = CHANNEL_TEMPLATES.map((t) => ({ value: t.id, label: t.label }))
const clientOptions: { value: QuickKeySnippetId; label: string }[] = [
  { value: 'claude_code', label: 'Claude Code' },
  { value: 'codex_cli', label: 'Codex' },
  { value: 'curl', label: 'curl' },
]
/** Jev 只有决策接口，不能接到聊天客户端里 */
const decisionOnly = computed(() => protocol.value === 'typesafe')
const sdk = ref<SdkLang>('curl')
const sdkOptions: { value: SdkLang; label: string }[] = [
  { value: 'curl', label: 'curl' },
  { value: 'python', label: 'Python' },
  { value: 'node', label: 'Node.js' },
]
const unpriced = computed(() => selected.value.filter((m) => !matchOfficialModel(m, official.value)))
const missing = computed(() => [
  !/^https?:\/\/[^/\s]+/.test(baseUrl.value.trim()) && '以 https:// 开头的 Base URL',
  !apiKey.value.trim() && '上游 API Key',
  !selected.value.length && '至少一个模型',
].filter(Boolean) as string[])
const ready = computed(() => !missing.value.some((m) => m !== '至少一个模型'))
/** 漏写 https:// 时自动补上 */
function completeUrl() {
  const url = baseUrl.value.trim()
  if (url && !/^https?:\/\//.test(url)) baseUrl.value = `https://${url}`
}
const keyCopied = ref(false)
useLeaveGuard(() => !!createdKey.value && !keyCopied.value, () =>
  confirmAction('还没有复制 API Key', '离开后不能再查看完整的 API Key，只能重新建一个。', '仍然离开'))
async function copyKey() {
  await copyText(createdKey.value, '已复制 API Key')
  keyCopied.value = true
}
const snippet = computed(() => {
  const params = { baseUrl: getDefaultGatewayBaseUrl(), model: selected.value[0] ?? '', apiKey: createdKey.value }
  return decisionOnly.value ? buildSdkSnippet(sdk.value, 'decisions', params) : buildQuickKeySnippet(client.value, params)
})

onMounted(async () => {
  // 拿不到官方标价也能继续，只是模型先按免费计
  official.value = await api<OfficialPricingCatalog>('GET', '/models/official-pricing')
    .then((r) => r.models).catch(() => [])
})

function pickTemplate(id: ChannelTemplateId) {
  templateId.value = id
  protocol.value = template.value.protocol
  baseUrl.value = template.value.baseUrl
  upstreamModels.value = []
  selected.value = []
  channelName = ''
}

async function fetchModels() {
  fetching.value = true
  try {
    const res = await api<{ models: string[] }>('POST', '/channels/upstream-models', {
      protocol: protocol.value, baseUrl: baseUrl.value.trim(), apiKey: apiKey.value.trim(), proxyUrl: '', channelId: null,
    })
    upstreamModels.value = res.models
    // 官方账号的列表可能有上百个，先只勾常用的
    selected.value = res.models.length <= 10
      ? res.models
      : res.models.filter((m) => matchOfficialModel(m, official.value)?.popular).slice(0, 10)
    if (!res.models.length) toast.warning('上游没有返回模型列表，请直接输入模型名')
    else toast.success(`获取到 ${res.models.length} 个模型，已勾选 ${selected.value.length} 个`)
  } finally {
    fetching.value = false
  }
}

/** 第一次点「完成配置」时定下来，失败后重试沿用同一个名字，不会建出第二个渠道 */
let channelName = ''

async function finish() {
  saving.value = true
  try {
    if (!channelName) {
      const channels = await api<{ name: string }[]>('GET', '/channels')
      channelName = suggestUniqueChannelName(template.value.defaultName || 'upstream', channels.map((c) => c.name))
    }
    createdKey.value = await runSetup({
      channelName,
      protocol: protocol.value,
      baseUrl: baseUrl.value.trim(),
      apiKey: apiKey.value.trim(),
      models: selected.value.map((m) => m.trim()).filter(Boolean),
    }, official.value, api)
    apiKey.value = ''
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <div class="setup">
    <section v-if="!createdKey" class="panel box">
      <h2>三步接好第一个上游</h2>
      <el-form label-position="top" @submit.prevent>
        <el-form-item label="1. 选择厂商">
          <el-select :model-value="templateId" aria-label="厂商" @update:model-value="pickTemplate($event as ChannelTemplateId)">
            <el-option v-for="o in templateOptions" :key="o.value" :value="o.value" :label="o.label" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="template.allowedProtocols.length > 1" label="接口协议">
          <el-select v-model="protocol" aria-label="接口协议">
            <el-option v-for="p in PROTOCOL_OPTIONS.filter((o) => template.allowedProtocols.includes(o.value))" :key="p.value" :value="p.value" :label="p.label" />
          </el-select>
        </el-form-item>
        <el-form-item label="Base URL">
          <el-input v-model="baseUrl" inputmode="url" @blur="completeUrl" :placeholder="template.baseUrlPlaceholder" aria-label="Base URL" />
        </el-form-item>
        <el-form-item label="2. 上游 API Key">
          <el-input v-model="apiKey" type="password" show-password autocomplete="off" :placeholder="template.apiKeyPlaceholder" aria-label="上游 API Key" />
        </el-form-item>
        <el-form-item label="3. 要使用的模型">
          <div class="models">
            <el-button :loading="fetching" :disabled="!ready" @click="fetchModels"><PhDownloadSimple :size="14" />获取模型列表</el-button>
            <el-select v-model="selected" multiple filterable allow-create default-first-option :reserve-keyword="false" placeholder="从列表选择，或直接输入模型名后回车" aria-label="要使用的模型">
              <el-option v-for="m in upstreamModels" :key="m" :value="m" :label="m" />
            </el-select>
          </div>
        </el-form-item>
      </el-form>
      <p class="note">价格按 OpenRouter 官方标价自动填好，之后可在「模型」页修改。会新建用户「我」并充入 ${{ SETUP_BALANCE_USD }} 额度，仅用于统计花费。</p>
      <p v-if="unpriced.length" class="note warn">{{ unpriced.join('、') }} 没有查到官方标价，先按免费计。</p>
      <div class="actions">
        <span v-if="missing.length" class="note missing">还差：{{ missing.join('、') }}</span>
        <el-button @click="router.push('/channels')">自己手动配置</el-button>
        <el-button type="primary" :loading="saving" :disabled="missing.length > 0" @click="finish">完成配置<PhArrowRight :size="14" /></el-button>
      </div>
    </section>

    <section v-else class="panel box">
      <h2><PhCheckCircle :size="20" weight="fill" class="ok" />可以用了</h2>
      <p class="note warn">下面的 API Key 只显示这一次，请现在复制保存。</p>
      <div class="key-row"><code class="mono">{{ createdKey }}</code><el-button :type="keyCopied ? undefined : 'primary'" @click="copyKey">{{ keyCopied ? '已复制' : '复制 API Key' }}</el-button></div>
      <SegmentedControl v-if="decisionOnly" v-model="sdk" :options="sdkOptions" aria-label="语言" />
      <SegmentedControl v-else v-model="client" :options="clientOptions" aria-label="客户端" />
      <CodeBlock :code="snippet.code" :lang="snippet.lang" :filename="snippet.filename" />
      <div class="actions">
        <el-button v-if="!decisionOnly" @click="router.push('/playground')">在后台试一句</el-button>
        <el-button :type="keyCopied ? 'primary' : undefined" @click="router.push('/stats')">完成</el-button>
      </div>
    </section>
  </div>
</template>

<style scoped>
.setup { max-width: 820px; margin: 0 auto; }
.box { padding: 24px; display: flex; flex-direction: column; gap: 14px; }
.box h2 { font-size: 18px; margin: 0; display: flex; align-items: center; gap: 8px; }
.ok { color: var(--ok-solid); }
.models { display: flex; gap: 10px; width: 100%; align-items: flex-start; }
.models .el-select { flex: 1; min-width: 0; }
.note { margin: 0; color: var(--text-secondary); font-size: 13px; }
.warn { color: var(--warn-text); }
/* 说明占据左侧空位，按钮靠右 */
.missing { margin-right: auto; align-self: center; }
@media (max-width: 767px) { .actions { flex-wrap: wrap; } .missing { width: 100%; } }
.key-row { display: flex; gap: 10px; align-items: center; }
.key-row code { flex: 1; min-width: 0; overflow-wrap: anywhere; padding: 8px 12px; border-radius: var(--r-md); background: var(--surface-recessed); }
.actions { display: flex; justify-content: flex-end; gap: 10px; }
</style>
