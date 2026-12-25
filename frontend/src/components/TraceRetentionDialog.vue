<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { PhBroom, PhClockCounterClockwise, PhDatabase } from '@phosphor-icons/vue'
import { api, fmtAgo, fmtInt, fmtTime, type TraceRetentionRequest, type TraceRetentionView } from '../api'
import { confirmDanger, toast } from '../notify'
import { useUnsavedGuard } from '../composables/useUnsavedGuard'
import { useLoad } from '../composables/useLoad'
import LoadError from './LoadError.vue'

const props = defineProps<{ modelValue: boolean }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean]; cleaned: [] }>()

const saving = ref(false)
const running = ref(false)
const view = ref<TraceRetentionView | null>(null)

const form = ref({
  autoCleanupEnabled: true,
  limitPreview: true,
  previewDays: 7,
  limitLogs: true,
  logDays: 90,
})

function syncForm(data: TraceRetentionView) {
  view.value = data
  form.value = {
    autoCleanupEnabled: data.autoCleanupEnabled,
    limitPreview: data.previewRetentionDays != null,
    previewDays: data.previewRetentionDays ?? 7,
    limitLogs: data.logRetentionDays != null,
    logDays: data.logRetentionDays ?? 90,
  }
}

const { beforeClose, mark } = useUnsavedGuard(() => props.modelValue, () => form.value)
const { loading, loadError, load } = useLoad(async () => {
  syncForm(await api<TraceRetentionView>('GET', '/logs/retention'))
  mark()
}, () => false)

const daysError = computed(() =>
  form.value.limitPreview && form.value.limitLogs && form.value.previewDays > form.value.logDays
    ? '快照的保留天数不能大于完整日志的保留天数' : '')

watch(() => props.modelValue, (open) => {
  if (open) load()
})

function buildPayload(): TraceRetentionRequest {
  const previewRetentionDays = form.value.limitPreview ? form.value.previewDays : null
  const logRetentionDays = form.value.limitLogs ? form.value.logDays : null
  return {
    previewRetentionDays,
    logRetentionDays,
    autoCleanupEnabled: form.value.autoCleanupEnabled,
  }
}

async function save() {
  const payload = buildPayload()
  saving.value = true
  try {
    syncForm(await api<TraceRetentionView>('PUT', '/logs/retention', payload))
    mark()
    toast.success('Trace 留存策略已保存')
  } finally {
    saving.value = false
  }
}

async function runNow() {
  const payload = buildPayload()
  const effects = [
    payload.previewRetentionDays != null && `清空 ${payload.previewRetentionDays} 天前的请求快照`,
    payload.logRetentionDays != null && `删除 ${payload.logRetentionDays} 天前的完整日志`,
  ].filter(Boolean).join('，')
  await confirmDanger('立即清理过期 Trace？', `会先保存当前设置，然后${effects}。清理后无法恢复。`, '保存并清理')
  running.value = true
  try {
    await api<TraceRetentionView>('PUT', '/logs/retention', payload)
    const res = await api<TraceRetentionView>('POST', '/logs/retention/run', {})
    syncForm(res)
    mark()
    toast.success(`清理完成：清空快照 ${fmtInt(res.lastPreviewsCleared)} 条，删除过期日志 ${fmtInt(res.lastLogsDeleted)} 条`)
    emit('cleaned')
  } finally {
    running.value = false
  }
}
</script>

<template>
  <el-dialog
    append-to-body
    :model-value="modelValue"
    title="Trace 日志留存与自动清理"
    :before-close="beforeClose"
    width="560px"
    @close="emit('update:modelValue', false)"
  >
    <LoadError v-if="loadError" what="留存设置" :message="loadError" :loading="loading" @retry="load" />
    <div v-else v-loading="loading" class="retention-body">
      <div v-if="view" class="stat-cards">
        <div class="stat-card">
          <span class="stat-lbl"><PhDatabase :size="13" />当前 Trace 总数</span>
          <b class="num">{{ fmtInt(view.totalLogs) }} 条</b>
        </div>
        <div class="stat-card">
          <span class="stat-lbl">含请求体快照</span>
          <b class="num">{{ fmtInt(view.logsWithPreview) }} 条</b>
        </div>
        <div class="stat-card">
          <span class="stat-lbl">最早记录时间</span>
          <el-tooltip v-if="view.oldestLogAt" :content="fmtTime(view.oldestLogAt)">
            <b class="num">{{ fmtAgo(view.oldestLogAt) }}</b>
          </el-tooltip>
          <b v-else class="muted">暂无</b>
        </div>
      </div>

      <el-form label-width="112px" class="retention-form" @submit.prevent>
        <el-form-item label="定时自动清理">
          <el-switch v-model="form.autoCleanupEnabled" aria-label="定时自动清理" />
          <span class="switch-text">{{ form.autoCleanupEnabled ? '每小时检查一次' : '已关闭，只能手动清理' }}</span>
        </el-form-item>

        <el-form-item label="一级 · 请求快照">
          <div class="tier-row">
            <el-switch v-model="form.limitPreview" aria-label="限制请求快照保留时间" />
            <template v-if="form.limitPreview">
              <span class="tier-text">保留</span>
              <el-input-number v-model="form.previewDays" :min="1" :max="3650" size="small" aria-label="请求快照保留天数" />
              <span class="tier-text">天</span>
            </template>
            <span v-else class="switch-text">永久保留</span>
          </div>
          <div v-if="daysError" class="form-hint err" role="alert">{{ daysError }}</div>
          <div v-else class="form-hint">到期后只清空请求和响应正文，用量和费用记录保留。</div>
        </el-form-item>

        <el-form-item label="二级 · 完整日志">
          <div class="tier-row">
            <el-switch v-model="form.limitLogs" aria-label="限制完整日志保留时间" />
            <template v-if="form.limitLogs">
              <span class="tier-text">保留</span>
              <el-input-number v-model="form.logDays" :min="1" :max="3650" size="small" aria-label="完整日志保留天数" />
              <span class="tier-text">天</span>
            </template>
            <span v-else class="switch-text">永久保留</span>
          </div>
          <div class="form-hint">到期后整条 Trace 会被删除，统计里也查不到。</div>
        </el-form-item>
      </el-form>

      <div v-if="view?.lastCleanupAt" class="last-run">
        <PhClockCounterClockwise :size="14" />
        <span>
          上次清理：{{ fmtTime(view.lastCleanupAt) }} · 清空快照 <b class="num">{{ fmtInt(view.lastPreviewsCleared) }}</b> 条 · 删除过期日志 <b class="num">{{ fmtInt(view.lastLogsDeleted) }}</b> 条
        </span>
      </div>
    </div>

    <template #footer>
      <div class="dialog-foot">
        <el-button :loading="running" :disabled="saving || loading || !!loadError || !!daysError || (!form.limitPreview && !form.limitLogs)" @click="runNow">
          <PhBroom v-if="!running" :size="14" />立即清理
        </el-button>
        <div class="foot-right">
          <el-button @click="emit('update:modelValue', false)">取消</el-button>
          <el-button type="primary" :loading="saving" :disabled="running || loading || !!loadError || !!daysError" @click="save">保存</el-button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.form-hint.err {
  color: var(--err-text);
}
.retention-body {
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.stat-cards {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
}
.stat-card {
  padding: 10px 12px;
  border-radius: var(--r-lg);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.stat-lbl {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  color: var(--text-tertiary);
}
.stat-card b {
  font-size: 15px;
  font-weight: 600;
  color: var(--text-primary);
}
.stat-card b.muted {
  color: var(--text-tertiary);
  font-weight: 400;
}
.retention-form {
  margin-top: 2px;
}
.tier-row {
  display: flex;
  align-items: center;
  gap: 8px;
}
.tier-text,
.switch-text {
  font-size: 13px;
  color: var(--text-secondary);
}
.switch-text {
  margin-left: 8px;
}
.last-run {
  display: flex;
  align-items: center;
  gap: 7px;
  padding: 9px 12px;
  border-radius: var(--r-md);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
  font-size: 12px;
  color: var(--text-secondary);
}
.dialog-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  width: 100%;
  gap: 12px;
}
.foot-right {
  display: inline-flex;
  gap: 8px;
}
</style>
