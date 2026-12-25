<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  PhArrowDown,
  PhArrowUp,
  PhInfo,
  PhPlus,
  PhSlidersHorizontal,
  PhSparkle,
  PhTrash,
} from '@phosphor-icons/vue'
import {
  api,
  type FallbackErrorType,
  type FallbackPolicy,
  type FallbackStep,
  type FallbackTriggers,
  type Model,
  type ModelFallbackPolicyUpsert,
} from '../api'
import { confirmDanger, toast } from '../notify'
import {
  cloneTriggers,
  defaultFallbackTriggers,
  FALLBACK_ERROR_TYPE_OPTIONS,
  MAX_FALLBACK_STEPS,
  PRESET_REFUSAL_KEYWORDS,
  validateFallbackPolicyDraft,
} from '../utils/fallback'
import { useUnsavedGuard } from '../composables/useUnsavedGuard'
import SegmentedControl from './SegmentedControl.vue'

interface EditableStep {
  uid: number
  mode: 'auto' | 'pinned'
  model: string
  channelId: number | null
  ignoreBreaker: boolean
  overrideTriggers: boolean
  triggers: FallbackTriggers
}

const props = defineProps<{
  modelValue: boolean
  modelName?: string | null
  models: Model[]
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  saved: []
}>()

const visible = computed({
  get: () => props.modelValue,
  set: (v) => emit('update:modelValue', v),
})

const lockedModel = computed(() => Boolean(props.modelName))
const selectedModelName = ref('')
const enabled = ref(true)
const sanitizeOnFallback = ref(true)
const defaultTriggers = ref<FallbackTriggers>(defaultFallbackTriggers())
const steps = ref<EditableStep[]>([])
const saving = ref(false)
let nextUid = 1

const modelByName = computed(() => new Map(props.models.map((m) => [m.name, m])))
const currentModel = computed(() => modelByName.value.get(selectedModelName.value) ?? null)
const hasExistingPolicy = computed(() => Boolean(currentModel.value?.fallbackPolicy))

const ERROR_MODE_OPTIONS = [
  { value: 'default', label: '复用全局故障转移（推荐）' },
  { value: 'custom', label: '仅特定错误触发' },
] as const

const STEP_MODE_OPTIONS = [
  { value: 'auto', label: '模型自动选渠道' },
  { value: 'pinned', label: '指定渠道 + 模型' },
] as const

function loadForModel(name: string) {
  selectedModelName.value = name
  const target = modelByName.value.get(name)
  const existing = target?.fallbackPolicy
  if (existing) {
    enabled.value = existing.enabled
    sanitizeOnFallback.value = existing.sanitizeOnFallback ?? true
    defaultTriggers.value = cloneTriggers(existing.defaultTriggers)
    steps.value = (existing.steps ?? []).map((s) => ({
      uid: nextUid++,
      mode: s.channelId != null ? 'pinned' : 'auto',
      model: s.model,
      channelId: s.channelId ?? null,
      ignoreBreaker: Boolean(s.ignoreBreaker),
      overrideTriggers: s.triggers != null,
      triggers: cloneTriggers(s.triggers),
    }))
  } else {
    enabled.value = true
    sanitizeOnFallback.value = true
    defaultTriggers.value = defaultFallbackTriggers()
    const initialSteps: EditableStep[] = []
    if (name) {
      initialSteps.push({
        uid: nextUid++,
        mode: 'auto',
        model: name,
        channelId: null,
        ignoreBreaker: false,
        overrideTriggers: false,
        triggers: defaultFallbackTriggers(),
      })
      for (const fb of target?.fallbackModels ?? []) {
        if (modelByName.value.has(fb)) {
          initialSteps.push({
            uid: nextUid++,
            mode: 'auto',
            model: fb,
            channelId: null,
            ignoreBreaker: false,
            overrideTriggers: false,
            triggers: defaultFallbackTriggers(),
          })
        }
      }
    }
    steps.value = initialSteps
  }
}

watch(
  () => [props.modelValue, props.modelName] as const,
  ([open, name]) => {
    if (!open) return
    if (name) {
      loadForModel(name)
    } else {
      const firstUnconfigured = props.models.find((m) => !m.fallbackPolicy) ?? props.models[0]
      loadForModel(firstUnconfigured?.name ?? '')
    }
  },
  { immediate: true },
)

const { mark, canLeave, beforeClose } = useUnsavedGuard(
  () => props.modelValue,
  () => [enabled.value, sanitizeOnFallback.value, defaultTriggers.value, steps.value],
)

async function onPickTargetModel(name: string) {
  if (!(await canLeave())) return
  loadForModel(name)
  mark()
}

function deploymentsOf(modelName: string) {
  return modelByName.value.get(modelName)?.deployments ?? []
}

function onStepModeChange(step: EditableStep, mode: string) {
  step.mode = mode === 'pinned' ? 'pinned' : 'auto'
  if (step.mode === 'auto') {
    step.channelId = null
  } else {
    const deps = deploymentsOf(step.model)
    const firstEnabled = deps.find((d) => d.enabled) ?? deps[0]
    step.channelId = firstEnabled?.channelId ?? null
  }
}

function onStepModelChange(step: EditableStep, modelName: string) {
  step.model = modelName
  if (step.mode === 'pinned') {
    const deps = deploymentsOf(modelName)
    if (!deps.some((d) => d.channelId === step.channelId)) {
      const firstEnabled = deps.find((d) => d.enabled) ?? deps[0]
      step.channelId = firstEnabled?.channelId ?? null
    }
  }
}

function addStep() {
  if (steps.value.length >= MAX_FALLBACK_STEPS) {
    toast.warning(`最多支持 ${MAX_FALLBACK_STEPS} 个步骤`)
    return
  }
  const usedAutoModels = new Set(steps.value.filter((s) => s.mode === 'auto').map((s) => s.model))
  const suggestedModel = props.models.find((m) => m.name !== selectedModelName.value && !usedAutoModels.has(m.name))?.name
    ?? selectedModelName.value
    ?? props.models[0]?.name
    ?? ''
  steps.value.push({
    uid: nextUid++,
    mode: 'auto',
    model: suggestedModel,
    channelId: null,
    ignoreBreaker: false,
    overrideTriggers: false,
    triggers: defaultFallbackTriggers(),
  })
}

function moveStep(index: number, delta: -1 | 1) {
  const next = index + delta
  if (next < 0 || next >= steps.value.length) return
  const copy = [...steps.value]
  const [item] = copy.splice(index, 1)
  copy.splice(next, 0, item)
  steps.value = copy
}

function removeStep(index: number) {
  steps.value.splice(index, 1)
}

function toggleClientErrorInDefault(triggers: FallbackTriggers, checked: boolean) {
  const next = new Set<FallbackErrorType>(triggers.errorTypes)
  if (checked) next.add('client_error')
  else next.delete('client_error')
  triggers.errorTypes = [...next]
}

function fillPresetKeywords(triggers: FallbackTriggers) {
  const merged = new Set([...triggers.refusalKeywords, ...PRESET_REFUSAL_KEYWORDS])
  triggers.refusalKeywords = [...merged]
}

function buildPayload(): FallbackPolicy {
  const mappedSteps: FallbackStep[] = steps.value.map((s) => ({
    model: s.model.trim(),
    channelId: s.mode === 'pinned' ? s.channelId : null,
    ignoreBreaker: s.ignoreBreaker,
    triggers: s.overrideTriggers ? normalizeTriggersPayload(s.triggers) : null,
  }))
  return {
    enabled: enabled.value,
    defaultTriggers: normalizeTriggersPayload(defaultTriggers.value),
    steps: mappedSteps,
    sanitizeOnFallback: sanitizeOnFallback.value,
  }
}

function normalizeTriggersPayload(t: FallbackTriggers): FallbackTriggers {
  const errorTypes: FallbackErrorType[] = t.errorMode === 'default'
    ? (t.errorTypes.includes('client_error') ? ['client_error'] : [])
    : [...t.errorTypes]
  return {
    errorMode: t.errorMode,
    errorTypes,
    onEmptyResponse: t.onEmptyResponse,
    onRefusal: t.onRefusal,
    refusalKeywords: t.onRefusal ? t.refusalKeywords.map((k) => k.trim()).filter(Boolean) : [],
  }
}

const formError = ref('')
watch([steps, defaultTriggers, enabled, selectedModelName], () => { formError.value = '' }, { deep: true })

async function save() {
  if (!selectedModelName.value) {
    formError.value = '请先选择模型'
    return
  }
  const policy = buildPayload()
  const err = validateFallbackPolicyDraft(policy, props.models)
  if (err) {
    formError.value = err
    return
  }

  saving.value = true
  try {
    const body: ModelFallbackPolicyUpsert = {
      model: selectedModelName.value,
      fallbackPolicy: policy,
    }
    await api('PUT', '/models/fallback-policy', body)
    toast.success(`模型「${selectedModelName.value}」自定义降级路径已保存，立即生效`)
    visible.value = false
    emit('saved')
  } finally {
    saving.value = false
  }
}

async function clearPolicy() {
  if (!selectedModelName.value) return
  await confirmDanger(
    `清空「${selectedModelName.value}」的自定义降级路径？`,
    '清空后该模型将恢复默认的同模型多渠道重试（及旧版跨模型降级链）。',
    '清空路径',
  )
  saving.value = true
  try {
    await api('PUT', '/models/fallback-policy', {
      model: selectedModelName.value,
      fallbackPolicy: null,
    } satisfies ModelFallbackPolicyUpsert)
    toast.success(`模型「${selectedModelName.value}」已恢复默认路由`)
    visible.value = false
    emit('saved')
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
    :title="lockedModel ? `编辑降级路径 · ${selectedModelName}` : '新建降级路径'"
    width="min(780px, calc(100vw - 32px))"
    class="fallback-dialog"
  >
    <div class="fb-body">
      <div class="fb-top-bar">
        <div class="fb-model-pick">
          <span class="fb-label">目标对外模型</span>
          <span v-if="lockedModel" class="locked-pill mono">{{ selectedModelName }}</span>
          <el-select
            v-else
            :model-value="selectedModelName"
            aria-label="要设置降级的模型"
            filterable
            placeholder="选择要配置的对外模型…"
            class="mono-input model-select"
            @change="onPickTargetModel"
          >
            <el-option
              v-for="m in models"
              :key="m.name"
              :value="m.name"
              :label="m.name"
            >
              <div class="opt-row">
                <span class="mono">{{ m.name }}</span>
                <span class="opt-meta">{{ m.fallbackPolicy?.enabled ? '已启用路径' : `${m.deployments.length} 渠道` }}</span>
              </div>
            </el-option>
          </el-select>
        </div>

        <label class="fb-enable-toggle">
          <span>启用自定义路径</span>
          <el-switch v-model="enabled" aria-label="启用降级路径" />
        </label>
      </div>

      <div class="info-strip">
        <PhInfo :size="14" />
        <span>
          启用后将严格按下方步骤顺序执行，可自由混排「指定渠道 + 模型」与「模型自动选渠道」并突破同模型限制；跨模型命中后按实际执行模型计费，响应头返回 <code class="mono">x-fallback-model</code>。
        </span>
      </div>

      <!-- 步骤编排区 -->
      <div class="section-block">
        <div class="section-head">
          <div>
            <h3>执行与降级步骤</h3>
            <p class="section-sub">第 1 步为首选路由，失败或命中降级条件时依次流转至下一步（最多 {{ MAX_FALLBACK_STEPS }} 步）</p>
          </div>
          <el-button size="small" @click="addStep" :disabled="steps.length >= MAX_FALLBACK_STEPS">
            <PhPlus :size="13" weight="bold" />添加步骤
          </el-button>
        </div>

        <div v-if="!steps.length" class="steps-empty">
          还没有配置步骤，点击「添加步骤」开始编排首选路由与降级目标。
        </div>

        <div v-else class="steps-list">
          <div v-for="(step, idx) in steps" :key="step.uid" class="step-card">
            <div class="step-head">
              <div class="step-badge-wrap">
                <span class="step-index num" :class="{ primary: idx === 0 }">
                  {{ idx === 0 ? '1 · 首选' : `${idx + 1} · 降级 ${idx}` }}
                </span>
                <SegmentedControl
                  :model-value="step.mode"
                  :options="[...STEP_MODE_OPTIONS]"
                  size="sm"
                  @update:model-value="onStepModeChange(step, $event)"
                />
              </div>
              <div class="step-actions">
                <button type="button" class="icon-btn" :disabled="idx === 0" title="上移" @click="moveStep(idx, -1)">
                  <PhArrowUp :size="14" />
                </button>
                <button type="button" class="icon-btn" :disabled="idx === steps.length - 1" title="下移" @click="moveStep(idx, 1)">
                  <PhArrowDown :size="14" />
                </button>
                <button type="button" class="icon-btn danger" title="删除步骤" @click="removeStep(idx)">
                  <PhTrash :size="14" />
                </button>
              </div>
            </div>

            <div class="step-fields">
              <div class="field-col">
                <label class="field-lbl">目标模型</label>
                <el-select
                  :model-value="step.model"
                  aria-label="这一步使用的模型"
                  filterable
                  placeholder="选择对外模型…"
                  class="mono-input"
                  style="width: 100%"
                  @change="onStepModelChange(step, $event)"
                >
                  <el-option v-for="m in models" :key="m.name" :value="m.name" :label="m.name">
                    <div class="opt-row">
                      <span class="mono">{{ m.name }}</span>
                      <span class="opt-meta">{{ m.deployments.filter((d) => d.enabled).length }} 可用渠道</span>
                    </div>
                  </el-option>
                </el-select>
              </div>

              <div v-if="step.mode === 'pinned'" class="field-col">
                <label class="field-lbl">指定渠道</label>
                <el-select
                  v-model="step.channelId"
                  aria-label="这一步使用的渠道"
                  filterable
                  placeholder="选择已部署该模型的渠道…"
                  style="width: 100%"
                >
                  <el-option
                    v-for="dep in deploymentsOf(step.model)"
                    :key="dep.channelId"
                    :value="dep.channelId"
                    :label="`${dep.channelName} · ${dep.upstreamModel}${dep.enabled ? '' : '（已停用）'}`"
                  >
                    <div class="opt-row">
                      <span>{{ dep.channelName }}</span>
                      <span class="opt-meta mono">{{ dep.upstreamModel }}{{ dep.enabled ? '' : ' · 已停用' }}</span>
                    </div>
                  </el-option>
                </el-select>
                <div v-if="step.model && !deploymentsOf(step.model).length" class="field-warn">
                  该模型暂无已绑定渠道，请先前往「渠道」页部署
                </div>
              </div>

              <div v-else class="field-col auto-hint-box">
                <label class="field-lbl">渠道选择策略</label>
                <div class="auto-hint">
                  按健康分层、优先级与会话亲和自动遍历 <span class="mono">{{ step.model || '所选模型' }}</span> 的全部启用渠道（自动跳过本请求已尝试过的渠道）
                </div>
              </div>
            </div>

            <div class="step-foot">
              <label class="inline-switch">
                <el-switch v-model="step.ignoreBreaker" aria-label="熔断时也尝试" size="small" />
                <span>熔断时也尝试</span>
              </label>

              <button
                type="button"
                class="override-btn"
                :class="{ active: step.overrideTriggers }"
                @click="step.overrideTriggers = !step.overrideTriggers"
              >
                <PhSlidersHorizontal :size="13" />
                {{ step.overrideTriggers ? '已单独设置触发条件' : '使用默认触发条件 · 单独设置' }}
              </button>
            </div>

            <!-- 单步独立触发条件 -->
            <div v-if="step.overrideTriggers" class="step-triggers-box">
              <div class="sub-trigger-head">
                <span class="sub-trigger-title">仅对当前步骤生效的降级条件</span>
                <SegmentedControl
                  :model-value="step.triggers.errorMode"
                  :options="[...ERROR_MODE_OPTIONS]"
                  size="sm"
                  @update:model-value="step.triggers.errorMode = $event as 'default' | 'custom'"
                />
              </div>

              <div v-if="step.triggers.errorMode === 'default'" class="default-extra">
                <el-checkbox
                  :model-value="step.triggers.errorTypes.includes('client_error')"
                  @change="toggleClientErrorInDefault(step.triggers, Boolean($event))"
                >
                  额外包含 400/404/422 等上游客户端错误
                </el-checkbox>
              </div>
              <div v-else class="error-grid">
                <el-checkbox-group v-model="step.triggers.errorTypes" class="error-check-group">
                  <el-checkbox v-for="opt in FALLBACK_ERROR_TYPE_OPTIONS" :key="opt.code" :value="opt.code">
                    {{ opt.label }}
                  </el-checkbox>
                </el-checkbox-group>
              </div>

              <div class="content-switches compact">
                <label class="inline-switch">
                  <el-switch v-model="step.triggers.onEmptyResponse" aria-label="空响应时降级" size="small" />
                  <span>空响应时降级</span>
                </label>
                <label class="inline-switch">
                  <el-switch v-model="step.triggers.onRefusal" aria-label="拒答时降级" size="small" />
                  <span>拒答 / 安全拦截时降级</span>
                </label>
              </div>

              <div v-if="step.triggers.onRefusal" class="kw-box">
                <div class="kw-head">
                  <span>自定义拒答关键词（可选，留空仅按协议标志判断）</span>
                  <div class="kw-ops">
                    <button type="button" class="link-btn" @click="fillPresetKeywords(step.triggers)">
                      <PhSparkle :size="12" />填入常用拒答短语
                    </button>
                    <button v-if="step.triggers.refusalKeywords.length" type="button" class="link-btn muted-link" @click="step.triggers.refusalKeywords = []">
                      清空
                    </button>
                  </div>
                </div>
                <el-select
                  v-model="step.triggers.refusalKeywords"
                  aria-label="拒答关键词"
                  multiple
                  filterable
                  allow-create
                  default-first-option
                  :reserve-keyword="false"
                  size="small"
                  placeholder="输入拒答短语按回车添加（大小写不敏感）…"
                  style="width: 100%"
                />
              </div>
            </div>
          </div>
        </div>
      </div>

      <!-- 路径级默认降级触发条件 -->
      <div class="section-block">
        <div class="section-head">
          <div>
            <h3>默认降级触发条件</h3>
            <p class="section-sub">未单独覆写条件的步骤统一沿用此配置</p>
          </div>
          <SegmentedControl
            :model-value="defaultTriggers.errorMode"
            :options="[...ERROR_MODE_OPTIONS]"
            size="sm"
            @update:model-value="defaultTriggers.errorMode = $event as 'default' | 'custom'"
          />
        </div>

        <div class="trigger-panel">
          <div v-if="defaultTriggers.errorMode === 'default'" class="default-mode-panel">
            <p class="mode-desc">
              默认复用现有故障转移与熔断判定（网络故障、超时、断流、401/403、429、5xx 以及自定义熔断规则命中均自动切下一步）。
            </p>
            <el-checkbox
              :model-value="defaultTriggers.errorTypes.includes('client_error')"
              @change="toggleClientErrorInDefault(defaultTriggers, Boolean($event))"
            >
              同时将 400 / 404 / 422 等上游客户端错误纳入降级（适合绕过单渠道不支持参数或上游策略拒绝）
            </el-checkbox>
          </div>

          <div v-else class="custom-mode-panel">
            <p class="mode-desc">仅在命中下方勾选的错误类型时降级，未勾选的错误将直接返回给调用方：</p>
            <el-checkbox-group v-model="defaultTriggers.errorTypes" class="error-check-group">
              <el-checkbox v-for="opt in FALLBACK_ERROR_TYPE_OPTIONS" :key="opt.code" :value="opt.code" :title="opt.hint">
                {{ opt.label }}
              </el-checkbox>
            </el-checkbox-group>
          </div>

          <div class="divider-line" />

          <div class="content-triggers-block">
            <div class="content-switches">
              <div class="switch-card">
                <div class="switch-card-head">
                  <span class="switch-card-title">空响应时降级</span>
                  <el-switch v-model="defaultTriggers.onEmptyResponse" aria-label="空响应时降级" />
                </div>
                <p class="switch-card-desc">上游返回 HTTP 200 但无任何非空正文且无工具调用时，自动切换至下一步。</p>
              </div>
              <div class="switch-card">
                <div class="switch-card-head">
                  <span class="switch-card-title">拒答 / 安全拦截时降级</span>
                  <el-switch v-model="defaultTriggers.onRefusal" aria-label="拒答时降级" />
                </div>
                <p class="switch-card-desc">自动识别 <span class="mono">content_filter</span>、<span class="mono">refusal</span>、<span class="mono">SAFETY</span> 等协议级安全拦截标志。</p>
              </div>
            </div>

            <div v-if="defaultTriggers.onRefusal" class="kw-box">
              <div class="kw-head">
                <span>自定义拒答关键词（可选 · 匹配到即判定拒答并降级，留空则仅按协议标志判断）</span>
                <div class="kw-ops">
                  <button type="button" class="link-btn" @click="fillPresetKeywords(defaultTriggers)">
                    <PhSparkle :size="12" />填入常用中英文拒答短语
                  </button>
                  <button v-if="defaultTriggers.refusalKeywords.length" type="button" class="link-btn muted-link" @click="defaultTriggers.refusalKeywords = []">
                    清空
                  </button>
                </div>
              </div>
              <el-select
                v-model="defaultTriggers.refusalKeywords"
                aria-label="拒答关键词"
                multiple
                filterable
                allow-create
                default-first-option
                :reserve-keyword="false"
                placeholder="输入拒答关键词按回车添加，如 I cannot / 无法满足…"
                style="width: 100%"
              />
            </div>

            <div v-if="defaultTriggers.onEmptyResponse || defaultTriggers.onRefusal" class="stream-note">
              <PhInfo :size="13" />
              <span>
                设置关键词后，流式回复会稍晚开始显示。
              </span>
            </div>

            <div class="divider-line" />

            <div class="switch-card">
              <div class="switch-card-head">
                <span class="switch-card-title">去掉不兼容的参数（推荐）</span>
                <el-switch v-model="sanitizeOnFallback" aria-label="去掉不兼容的参数" />
              </div>
              <p class="switch-card-desc">
                主路首次请求仍 100% 原样透传；仅在切渠道或跨模型降级时自动剥离 Anthropic 思考签名/<span class="mono">redacted_thinking</span>、Responses <span class="mono">previous_response_id</span>/<span class="mono">encrypted_content</span>、Gemini <span class="mono">thought_signature</span>、跨模型不兼容推理参数及超长 <span class="mono">tool_call_id</span>，防止降级触发 400。
              </p>
            </div>
          </div>
        </div>
      </div>
    </div>

    <template #footer>
      <p v-if="formError" class="foot-error" role="alert">{{ formError }}</p>
      <div class="dialog-footer">
        <div>
          <el-button v-if="hasExistingPolicy" text type="danger" :disabled="saving" @click="clearPolicy">
            恢复默认
          </el-button>
        </div>
        <div class="footer-right">
          <el-button @click="visible = false">取消</el-button>
          <el-button type="primary" :loading="saving" @click="save">保存</el-button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.foot-error {
  margin: 0 0 12px;
  text-align: left;
  font-size: 13px;
  color: var(--err-text);
}
.fb-body {
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.fb-top-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.fb-model-pick {
  display: flex;
  align-items: center;
  gap: 10px;
  flex: 1;
  min-width: 240px;
}
.fb-label {
  font-size: 13px;
  font-weight: 500;
  color: var(--text-secondary);
  white-space: nowrap;
}
.model-select {
  flex: 1;
  max-width: 340px;
}
.locked-pill {
  font-size: 13px;
  font-weight: 500;
  padding: 4px 10px;
  border-radius: var(--r-sm);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
  color: var(--text-primary);
}
.fb-enable-toggle {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  font-weight: 500;
  color: var(--text-primary);
}
.section-block {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.section-head h3 {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: var(--text-primary);
}
.section-sub {
  margin: 2px 0 0;
  font-size: 12px;
  color: var(--text-tertiary);
}
.steps-empty {
  padding: 20px;
  text-align: center;
  font-size: 13px;
  color: var(--text-tertiary);
  border: 1px dashed var(--border-default);
  border-radius: var(--r-md);
}
.steps-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.step-card {
  padding: 12px 14px;
  border-radius: var(--r-md);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.step-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.step-badge-wrap {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.step-index {
  font-size: 12px;
  font-weight: 600;
  padding: 2px 8px;
  border-radius: var(--r-xs);
  background: var(--surface-recessed);
  color: var(--text-secondary);
  border: 1px solid var(--border-subtle);
}
.step-index.primary {
  color: var(--accent);
  background: var(--accent-soft);
  border-color: var(--accent-border);
}
.step-actions {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
.icon-btn {
  width: 26px;
  height: 26px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: 1px solid var(--border-subtle);
  border-radius: var(--r-xs);
  background: var(--surface-card);
  color: var(--text-secondary);
  cursor: pointer;
}
.icon-btn:hover:not(:disabled) {
  color: var(--text-primary);
  border-color: var(--border-default);
}
.icon-btn.danger:hover:not(:disabled) {
  color: var(--err-text);
  border-color: var(--err-border);
}
.icon-btn:disabled {
  opacity: 0.38;
  cursor: not-allowed;
}
.step-fields {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
}
@media (max-width: 640px) {
  .step-fields {
    grid-template-columns: 1fr;
  }
}
.field-col {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.field-lbl {
  font-size: 12px;
  color: var(--text-secondary);
}
.auto-hint {
  font-size: 12px;
  line-height: 1.45;
  color: var(--text-tertiary);
  padding: 6px 10px;
  border-radius: var(--r-sm);
  border: 1px dashed var(--border-subtle);
  background: var(--surface-card);
}
.field-warn {
  font-size: 12px;
  color: var(--warn-text);
}
.step-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.inline-switch {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--text-secondary);
  cursor: pointer;
}
.override-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  padding: 3px 9px;
  border-radius: var(--r-xs);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card);
  color: var(--text-secondary);
  cursor: pointer;
}
.override-btn.active {
  color: var(--accent);
  background: var(--accent-soft);
  border-color: var(--accent-border);
}
.step-triggers-box {
  padding: 10px 12px;
  border-radius: var(--r-sm);
  background: var(--surface-card);
  border: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.sub-trigger-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.sub-trigger-title {
  font-size: 12px;
  font-weight: 500;
  color: var(--text-secondary);
}
.trigger-panel {
  padding: 12px 14px;
  border-radius: var(--r-md);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.mode-desc {
  margin: 0 0 8px;
  font-size: 12px;
  color: var(--text-secondary);
}
.error-check-group {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(175px, 1fr));
  gap: 6px 12px;
}
.divider-line {
  height: 1px;
  background: var(--border-subtle);
}
.content-triggers-block {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.content-switches {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
}
.content-switches.compact {
  display: flex;
  gap: 18px;
  flex-wrap: wrap;
}
@media (max-width: 640px) {
  .content-switches {
    grid-template-columns: 1fr;
  }
}
.switch-card {
  padding: 10px 12px;
  border-radius: var(--r-sm);
  background: var(--surface-card);
  border: 1px solid var(--border-subtle);
}
.switch-card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.switch-card-title {
  font-size: 13px;
  font-weight: 500;
  color: var(--text-primary);
}
.switch-card-desc {
  margin: 5px 0 0;
  font-size: 12px;
  line-height: 1.45;
  color: var(--text-tertiary);
}
.kw-box {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.kw-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 12px;
  color: var(--text-secondary);
}
.kw-ops {
  display: inline-flex;
  align-items: center;
  gap: 10px;
}
.link-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  border: none;
  background: transparent;
  padding: 0;
  font-size: 12px;
  color: var(--accent);
  cursor: pointer;
}
.link-btn.muted-link {
  color: var(--text-tertiary);
}
.stream-note {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  font-size: 12px;
  line-height: 1.45;
  color: var(--text-tertiary);
}
.opt-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.opt-meta {
  font-size: 11px;
  color: var(--text-tertiary);
}
.dialog-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
</style>
