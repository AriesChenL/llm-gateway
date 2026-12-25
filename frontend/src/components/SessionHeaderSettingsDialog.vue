<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { PhInfo } from '@phosphor-icons/vue'
import { api, type TraceHeaderSettings } from '../api'
import { toast } from '../notify'
import { buildSessionSnippet } from '../utils/session'
import { useUnsavedGuard } from '../composables/useUnsavedGuard'
import CodeBlock from './CodeBlock.vue'
import SegmentedControl from './SegmentedControl.vue'

const props = defineProps<{
  modelValue: boolean
  settings: TraceHeaderSettings
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  saved: [settings: TraceHeaderSettings]
}>()

const visible = computed({
  get: () => props.modelValue,
  set: (v) => emit('update:modelValue', v),
})

const form = ref<TraceHeaderSettings>({
  sessionHeaders: ['X-Session-Id', 'X-Conversation-Id', 'X-Claude-Code-Session-Id', 'Session-Id'],
  tagPrefix: 'X-Tag-',
  extraHeaders: [],
  sessionAffinityEnabled: true,
})
const snippetKind = ref<'curl' | 'python' | 'node'>('python')
const saving = ref(false)

const SNIPPET_OPTIONS = [
  { value: 'python', label: 'Python SDK' },
  { value: 'node', label: 'Node SDK' },
  { value: 'curl', label: 'cURL' },
] as const

const previewCode = computed(() => buildSessionSnippet(form.value, snippetKind.value))
const previewLang = computed(() => (snippetKind.value === 'python' ? 'python' : snippetKind.value === 'node' ? 'typescript' : 'bash'))

watch(
  () => [props.modelValue, props.settings] as const,
  ([open, s]) => {
    if (!open) return
    form.value = {
      sessionHeaders: [...(s.sessionHeaders ?? [])],
      tagPrefix: s.tagPrefix ?? '',
      extraHeaders: [...(s.extraHeaders ?? [])],
      sessionAffinityEnabled: Boolean(s.sessionAffinityEnabled),
    }
  },
  { immediate: true },
)

const { beforeClose } = useUnsavedGuard(() => props.modelValue, () => form.value)

async function save() {
  saving.value = true
  try {
    const payload: TraceHeaderSettings = {
      sessionHeaders: form.value.sessionHeaders.map((h) => h.trim()).filter(Boolean),
      tagPrefix: form.value.tagPrefix.trim(),
      extraHeaders: form.value.extraHeaders.map((h) => h.trim()).filter(Boolean),
      sessionAffinityEnabled: form.value.sessionAffinityEnabled,
    }
    const updated = await api<TraceHeaderSettings>('PUT', '/sessions/settings', payload)
    toast.success('自定义 Header 与会话归类策略已保存，立即生效')
    visible.value = false
    emit('saved', updated)
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <el-dialog
    append-to-body
    v-model="visible"
    :before-close="beforeClose"
    title="自定义 Header 与 Session 归类配置"
    width="min(680px, calc(100vw - 32px))"
  >
    <div class="sh-body">
      <div class="info-strip">
        <PhInfo :size="14" />
        <span>
          调用方在请求头中传入 Session ID 与自定义标签后，网关将自动归类同一 ReAct Agent 会话的每次调用并在响应头回显 <code class="mono">x-session-id</code>；敏感鉴权头（如 Authorization / Cookie）永不采集且绝不透传给上游。
        </span>
      </div>

      <el-form id="session-header-form" label-width="118px" @submit.prevent="save">
        <el-form-item label="Session Header">
          <el-select
            v-model="form.sessionHeaders"
            multiple
            filterable
            allow-create
            default-first-option
            :reserve-keyword="false"
            placeholder="输入 Header 名按回车添加，如 X-Session-Id…"
            class="mono-input"
            style="width: 100%"
          >
            <el-option value="X-Session-Id" label="X-Session-Id" />
            <el-option value="X-Conversation-Id" label="X-Conversation-Id" />
            <el-option value="X-Thread-Id" label="X-Thread-Id" />
            <el-option value="X-Run-Id" label="X-Run-Id" />
          </el-select>
          <div class="form-hint">按顺序优先取首个非空请求头作为 Session ID（最多 10 个，大小写不敏感）</div>
        </el-form-item>

        <el-form-item label="扩展标签前缀">
          <el-input
            v-model="form.tagPrefix"
            clearable
            class="mono-input"
            placeholder="例如 X-Tag-（留空则关闭前缀自动采集）"
          />
          <div class="form-hint">
            自动采集以此开头的全部自定义头并去掉前缀存入标签，例如 <code class="mono">{{ form.tagPrefix || 'X-Tag-' }}Agent: planner</code> → <code class="mono">agent=planner</code>
          </div>
        </el-form-item>

        <el-form-item label="额外采集 Header">
          <el-select
            v-model="form.extraHeaders"
            multiple
            filterable
            allow-create
            default-first-option
            :reserve-keyword="false"
            placeholder="可选，精确指定额外采集的自定义 Header（如 X-Agent-Step）…"
            class="mono-input"
            style="width: 100%"
          >
            <el-option value="X-Agent-Name" label="X-Agent-Name" />
            <el-option value="X-Agent-Step" label="X-Agent-Step" />
            <el-option value="X-Task-Id" label="X-Task-Id" />
            <el-option value="X-Env" label="X-Env" />
          </el-select>
          <div class="form-hint">除了前缀自动采集外，也可按精确 Header 名单独白名单采集（最多 20 个）</div>
        </el-form-item>

        <el-form-item label="Session 亲和路由">
          <div class="affinity-row">
            <el-switch v-model="form.sessionAffinityEnabled" />
            <span class="affinity-text">
              {{ form.sessionAffinityEnabled ? '携带 Session ID 时优先按 Session 固定路由渠道，最大化多轮 Prompt Cache 命中' : '关闭，始终按消息内容前缀计算渠道亲和' }}
            </span>
          </div>
        </el-form-item>
      </el-form>

      <div class="snippet-block">
        <div class="snippet-head">
          <span class="snippet-title">接入示例（按上方配置实时生成）</span>
          <div class="snippet-ops">
            <SegmentedControl
              :model-value="snippetKind"
              :options="[...SNIPPET_OPTIONS]"
              size="sm"
              @update:model-value="snippetKind = $event as 'curl' | 'python' | 'node'"
            />
          </div>
        </div>
        <CodeBlock :code="previewCode" :lang="previewLang" compact />
      </div>
    </div>

    <template #footer>
      <el-button @click="visible = false">取消</el-button>
      <el-button type="primary" :loading="saving" native-type="submit" form="session-header-form">保存配置</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.sh-body {
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.affinity-row {
  display: flex;
  align-items: center;
  gap: 10px;
}
.affinity-text {
  font-size: 12px;
  color: var(--text-secondary);
  line-height: 1.4;
}
.snippet-block {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding-top: 8px;
  border-top: 1px solid var(--border-subtle);
}
.snippet-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.snippet-title {
  font-size: 13px;
  font-weight: 500;
  color: var(--text-primary);
}
.snippet-ops {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}
</style>
