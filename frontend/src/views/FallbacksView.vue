<script setup lang="ts">
import { useRouter } from 'vue-router'
import { computed, onMounted, ref } from 'vue'
import {
  PhArrowRight,
  PhInfo,
  PhMagnifyingGlass,
  PhPlus,
  PhShieldCheck,
} from '@phosphor-icons/vue'
import { api, type Channel, type Model, type ModelFallbackPolicyUpsert } from '../api'
import { confirmDanger, toast } from '../notify'
import { useLookups } from '../lookups'
import {
  hasActiveFallbackPolicy,
  hasCrossModelStep,
  summarizeTriggers,
} from '../utils/fallback'
import EmptyState from '../components/EmptyState.vue'
import FallbackPolicyDialog from '../components/FallbackPolicyDialog.vue'
import SegmentedControl from '../components/SegmentedControl.vue'
import StatusBadge from '../components/StatusBadge.vue'
import { useLoad } from '../composables/useLoad'
import LoadError from '../components/LoadError.vue'
import TableSkeleton from '../components/TableSkeleton.vue'

type FilterMode = 'all' | 'configured' | 'default'

const { refresh: refreshLookups } = useLookups()
const models = ref<Model[]>([])
const channels = ref<Channel[]>([])
const search = ref('')
const filterMode = ref<FilterMode>('all')
const togglingModel = ref<string | null>(null)

const dialogOpen = ref(false)
const dialogModelName = ref<string | null>(null)

const channelNameById = computed(() => new Map(channels.value.map((c) => [c.id, c.name])))

const FILTER_OPTIONS = [
  { value: 'all', label: '全部模型' },
  { value: 'configured', label: '已配置路径' },
  { value: 'default', label: '默认重试' },
] as const

const kpi = computed(() => {
  const total = models.value.length
  const configured = models.value.filter((m) => m.fallbackPolicy != null)
  const active = configured.filter((m) => hasActiveFallbackPolicy(m.fallbackPolicy))
  const crossModel = active.filter((m) => hasCrossModelStep(m.fallbackPolicy, m.name))
  const contentGuarded = active.filter((m) => {
    const p = m.fallbackPolicy
    if (!p) return false
    const dt = p.defaultTriggers
    if (dt?.onEmptyResponse || dt?.onRefusal) return true
    return p.steps.some((s) => s.triggers?.onEmptyResponse || s.triggers?.onRefusal)
  })
  return {
    total,
    configuredCount: configured.length,
    activeCount: active.length,
    crossModelCount: crossModel.length,
    contentGuardedCount: contentGuarded.length,
    defaultCount: total - active.length,
  }
})

const filteredModels = computed(() => {
  const q = search.value.trim().toLowerCase()
  const list = models.value.filter((m) => {
    const hasPolicy = m.fallbackPolicy != null
    if (filterMode.value === 'configured' && !hasPolicy) return false
    if (filterMode.value === 'default' && hasPolicy) return false
    if (!q) return true
    if (m.name.toLowerCase().includes(q)) return true
    if (m.aliases.some((a) => a.toLowerCase().includes(q))) return true
    if (m.fallbackPolicy?.steps.some((s) =>
      s.model.toLowerCase().includes(q)
      || (s.channelId != null && (channelNameById.value.get(s.channelId) ?? '').toLowerCase().includes(q)),
    )) {
      return true
    }
    return false
  })
  // 已启用的自定义路径置顶，其次已保存草稿，再次默认重试
  return [...list].sort((a, b) => {
    const rank = (m: Model) => (hasActiveFallbackPolicy(m.fallbackPolicy) ? 0 : m.fallbackPolicy ? 1 : 2)
    return rank(a) - rank(b) || a.name.localeCompare(b.name)
  })
})

const router = useRouter()
const { loading, loadError, loaded, load } = useLoad(async () => {
  const [mList, cList] = await Promise.all([
    api<Model[]>('GET', '/models'),
    api<Channel[]>('GET', '/channels'),
  ])
  models.value = mList
  channels.value = cList
}, () => models.value.length > 0)

onMounted(() => {
  void load()
})

function openCreate() {
  dialogModelName.value = null
  dialogOpen.value = true
}

function openEdit(modelName: string) {
  dialogModelName.value = modelName
  dialogOpen.value = true
}

async function onSaved() {
  await Promise.all([load(), refreshLookups()])
}

async function toggleEnabled(m: Model, nextEnabled: boolean) {
  if (!m.fallbackPolicy) return
  togglingModel.value = m.name
  try {
    await api('PUT', '/models/fallback-policy', {
      model: m.name,
      fallbackPolicy: { ...m.fallbackPolicy, enabled: nextEnabled },
    } satisfies ModelFallbackPolicyUpsert)
    toast.success(`模型「${m.name}」自定义降级路径已${nextEnabled ? '启用' : '停用'}`)
    await Promise.all([load(), refreshLookups()])
  } finally {
    togglingModel.value = null
  }
}

async function resetToDefault(m: Model) {
  await confirmDanger(
    `恢复模型「${m.name}」为默认路由？`,
    '将清空该模型的自定义降级路径配置，恢复默认的同模型多渠道重试行为。',
    '恢复默认',
  )
  await api('PUT', '/models/fallback-policy', {
    model: m.name,
    fallbackPolicy: null,
  } satisfies ModelFallbackPolicyUpsert)
  toast.success(`模型「${m.name}」已恢复默认路由`)
  await Promise.all([load(), refreshLookups()])
}

function channelLabel(channelId: number | null): string {
  if (channelId == null) return '自动选渠道'
  return channelNameById.value.get(channelId) ?? `渠道 #${channelId}`
}
</script>

<template>
  <div class="fallbacks-page">
    <Teleport to="#page-actions" defer>
      <el-button type="primary" :disabled="!models.length" @click="openCreate">
        <PhPlus :size="15" weight="bold" />新建降级路径
      </el-button>
    </Teleport>

    <!-- 顶部四格概览 -->
    <div class="kpi-grid">
      <div class="panel kpi-card">
        <span class="kpi-label">已启用自定义路径</span>
        <div class="kpi-value num">{{ loaded ? kpi.activeCount : '-' }}</div>
        <span class="kpi-sub num">共配置 {{ kpi.configuredCount }} / {{ kpi.total }} 个模型</span>
      </div>
      <div class="panel kpi-card">
        <span class="kpi-label">会换模型的路径</span>
        <div class="kpi-value num">{{ loaded ? kpi.crossModelCount : '-' }}</div>
        <span class="kpi-sub">失败后会换用别的模型</span>
      </div>
      <div class="panel kpi-card">
        <span class="kpi-label">空响应或拒答时降级</span>
        <div class="kpi-value num">{{ loaded ? kpi.contentGuardedCount : '-' }}</div>
        <span class="kpi-sub">回复为空或被拒答时，换下一步</span>
      </div>
      <div class="panel kpi-card">
        <span class="kpi-label">默认同模型重试</span>
        <div class="kpi-value num">{{ loaded ? kpi.defaultCount : '-' }}</div>
        <span class="kpi-sub">失败时换用同一模型的其他渠道</span>
      </div>
    </div>

    <section class="panel">
      <div class="panel-toolbar">
        <div class="toolbar-title">
          <span class="toolbar-count num">共 {{ filteredModels.length }} 个模型</span>
        </div>
        <div class="toolbar-right">
          <SegmentedControl
            :model-value="filterMode"
            :options="[...FILTER_OPTIONS]"
            size="sm"
            @update:model-value="filterMode = $event as FilterMode"
          />
          <el-input v-model="search" placeholder="搜索模型或渠道…" clearable class="w-search">
            <template #prefix><PhMagnifyingGlass :size="14" /></template>
          </el-input>
        </div>
      </div>

      <div class="info-strip">
        <PhInfo :size="14" />
        <span>
          按顺序尝试每一步，成功就停。每一步可以指定渠道，也可以自动选。
        </span>
      </div>

      <TableSkeleton v-if="loading && !models.length" :cols="4" :rows="4" />
      <LoadError v-else-if="loadError" what="降级路径" :message="loadError" :loading="loading" @retry="load" />
      <EmptyState
        v-else-if="!models.length"
        title="还没有模型"
        description="先添加渠道和模型，再设置降级路径。"
      >
        <el-button type="primary" @click="router.push('/models')">去新建模型</el-button>
      </EmptyState>
      <EmptyState
        v-else-if="!filteredModels.length"
        title="没有匹配的模型"
        description="调整筛选状态或搜索关键词后再试。"
      >
        <el-button @click="search = ''; filterMode = 'all'">重置筛选</el-button>
      </EmptyState>

      <div v-else class="policy-list">
        <div v-for="m in filteredModels" :key="m.name" class="policy-row">
          <div class="row-head">
            <div class="row-title">
              <span class="mono model-title">{{ m.name }}</span>
              <StatusBadge
                v-if="hasActiveFallbackPolicy(m.fallbackPolicy)"
                kind="ok"
                label="已启用"
              />
              <StatusBadge
                v-else-if="m.fallbackPolicy"
                kind="warn"
                label="已停用"
              />
              <StatusBadge
                v-else
                kind="neutral"
                label="默认"
              />
              <span v-if="m.fallbackPolicy && hasCrossModelStep(m.fallbackPolicy, m.name)" class="micro-pill accent">
                跨模型
              </span>
            </div>

            <div class="row-ops">
              <el-switch
                v-if="m.fallbackPolicy"
                :model-value="m.fallbackPolicy.enabled"
                :loading="togglingModel === m.name"
                size="small"
                :aria-label="`启用 ${m.name} 的降级路径`"
                @change="toggleEnabled(m, Boolean($event))"
              />
              <button type="button" class="op-btn" @click="openEdit(m.name)">
                {{ m.fallbackPolicy ? '编辑' : '设置' }}
              </button>
              <button v-if="m.fallbackPolicy" type="button" class="op-btn danger" @click="resetToDefault(m)">
                恢复默认
              </button>
            </div>
          </div>

          <!-- 路径链路可视化 -->
          <div v-if="m.fallbackPolicy?.steps?.length" class="flow-strip">
            <template v-for="(step, idx) in m.fallbackPolicy.steps" :key="`${step.model}-${step.channelId ?? 'auto'}-${idx}`">
              <PhArrowRight v-if="idx > 0" :size="14" class="flow-arrow" />
              <div class="step-pill" :class="{ pinned: step.channelId != null, cross: step.model !== m.name }">
                <span class="step-num num">{{ idx + 1 }}</span>
                <span class="step-ch">{{ channelLabel(step.channelId) }}</span>
                <span class="step-sep">·</span>
                <span class="step-model mono">{{ step.model }}</span>
                <span v-if="step.ignoreBreaker" class="step-flag" title="渠道熔断时也尝试">
                  <PhShieldCheck :size="12" />熔断时也尝试
                </span>
                <span v-if="step.triggers" class="step-flag custom-trig" title="该步已覆写独立触发条件">
                  单独设置了条件
                </span>
              </div>
            </template>
          </div>

          <div v-else class="default-summary">
            <span>
              按优先级尝试 <span class="mono">{{ m.name }}</span> 的 {{ m.deployments.filter((d) => d.enabled).length }} 个可用渠道
            </span>
            <span v-if="m.fallbackModels?.length" class="legacy-chain">
              ，都失败后换用：<span class="mono">{{ m.fallbackModels.join(' → ') }}</span>
            </span>
          </div>

          <div v-if="m.fallbackPolicy" class="trigger-badges">
            <span class="lbl">默认触发</span>
            <span
              v-for="b in summarizeTriggers(m.fallbackPolicy.defaultTriggers)"
              :key="b.label"
              class="trig-pill"
              :class="`t-${b.kind}`"
            >
              {{ b.label }}
            </span>
            <span
              v-if="m.fallbackPolicy.sanitizeOnFallback !== false"
              class="trig-pill"
              title="换模型或渠道时，自动去掉对方不支持的内容"
            >
              去掉不兼容参数
            </span>
          </div>
        </div>
      </div>
    </section>

    <FallbackPolicyDialog
      v-model="dialogOpen"
      :model-name="dialogModelName"
      :models="models"
      @saved="onSaved"
    />
  </div>
</template>

<style scoped>
.fallbacks-page {
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.w-search {
  width: 220px;
}
.policy-list {
  padding: 16px 20px 20px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.policy-row {
  padding: 14px 16px;
  border-radius: var(--r-md);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.row-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.row-title {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.model-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--text-primary);
}
.micro-pill {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: var(--r-xs);
  border: 1px solid var(--border-subtle);
}
.micro-pill.accent {
  color: var(--accent);
  background: var(--accent-soft);
  border-color: var(--accent-border);
}
.row-ops {
  display: inline-flex;
  align-items: center;
  gap: 10px;
}
.flow-strip {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.flow-arrow {
  color: var(--text-tertiary);
  flex-shrink: 0;
}
.step-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 4px 9px;
  border-radius: var(--r-sm);
  font-size: 12px;
  background: var(--surface-card);
  border: 1px solid var(--border-subtle);
  color: var(--text-primary);
}
.step-pill.pinned {
  border-color: var(--accent-border);
  background: var(--accent-soft);
}
.step-pill.cross .step-model {
  color: var(--accent);
  font-weight: 500;
}
.step-num {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 16px;
  height: 16px;
  padding: 0 4px;
  border-radius: 999px;
  font-size: 10px;
  font-weight: 600;
  background: var(--surface-recessed);
  color: var(--text-secondary);
}
.step-ch {
  color: var(--text-secondary);
}
.step-sep {
  color: var(--text-tertiary);
}
.step-flag {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  font-size: 10px;
  padding: 1px 5px;
  border-radius: var(--r-xs);
  background: var(--warn-bg);
  color: var(--warn-text);
}
.step-flag.custom-trig {
  background: var(--surface-recessed);
  color: var(--text-secondary);
}
.default-summary {
  font-size: 12px;
  color: var(--text-secondary);
}
.trigger-badges {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.lbl {
  font-size: 11px;
  color: var(--text-tertiary);
}
.trig-pill {
  font-size: 11px;
  padding: 1px 7px;
  border-radius: var(--r-xs);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card);
  color: var(--text-secondary);
}
.trig-pill.t-accent {
  color: var(--accent);
  background: var(--accent-soft);
  border-color: var(--accent-border);
}
.trig-pill.t-warn {
  color: var(--warn-text);
  background: var(--warn-bg);
  border-color: var(--warn-border);
}
</style>
