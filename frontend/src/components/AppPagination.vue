<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { PhCaretLeft, PhCaretRight, PhDotsThree, PhCaretDoubleLeft, PhCaretDoubleRight } from '@phosphor-icons/vue'
import { fmtInt } from '../api'

type PageSlot = number | 'prev-5' | 'next-5'

/** 全站统一分页底栏：纯白细边底栏 + 炭黑/反色高对比激活页码 + 13px 清晰字号。 */
const props = withDefaults(defineProps<{
  page: number
  pageSize: number
  total: number
  pageSizes?: number[]
  loading?: boolean
  compact?: boolean
  hideOnSinglePage?: boolean
  showSizeChanger?: boolean
  showJumper?: boolean
}>(), {
  pageSizes: () => [20, 50, 100],
  loading: false,
  compact: false,
  hideOnSinglePage: false,
  showSizeChanger: true,
  showJumper: true,
})

const emit = defineEmits<{
  'update:page': [page: number]
  'update:pageSize': [size: number]
  change: [page: number]
  'size-change': [size: number]
}>()

const totalPages = computed(() => Math.max(1, Math.ceil(props.total / Math.max(1, props.pageSize))))
const safePage = computed(() => Math.min(Math.max(1, Math.trunc(props.page || 1)), totalPages.value))
const isSinglePage = computed(() => totalPages.value <= 1)
const visible = computed(() => props.total > 0 && !(props.hideOnSinglePage && isSinglePage.value))

const minPageSize = computed(() => (props.pageSizes.length ? Math.min(...props.pageSizes) : props.pageSize))
const hasSizeChanger = computed(() =>
  props.showSizeChanger && props.pageSizes.length > 0 && (!isSinglePage.value || props.total > minPageSize.value))
const hasPager = computed(() => !isSinglePage.value)
const hasJumper = computed(() => props.showJumper && totalPages.value > 7)
const hasControls = computed(() => hasSizeChanger.value || hasPager.value)

const rangeStart = computed(() => (props.total === 0 ? 0 : (safePage.value - 1) * props.pageSize + 1))
const rangeEnd = computed(() => Math.min(safePage.value * props.pageSize, props.total))

/** 固定最多 7 槽位页码折叠：首尾页常驻，两侧超长折叠为快退/快进 5 页。 */
const slots = computed<PageSlot[]>(() => {
  const n = totalPages.value
  const cur = safePage.value
  if (n <= 7) return Array.from({ length: n }, (_, i) => i + 1)
  if (cur <= 4) return [1, 2, 3, 4, 5, 'next-5', n]
  if (cur >= n - 3) return [1, 'prev-5', n - 4, n - 3, n - 2, n - 1, n]
  return [1, 'prev-5', cur - 1, cur, cur + 1, 'next-5', n]
})

const jumpText = ref(String(safePage.value))
watch(safePage, (v) => { jumpText.value = String(v) })

function go(target: number) {
  if (props.loading) return
  const clamped = Math.min(Math.max(1, Math.trunc(target)), totalPages.value)
  jumpText.value = String(clamped)
  if (clamped === props.page) return
  emit('update:page', clamped)
  emit('change', clamped)
}

function onSizeSelect(next: number) {
  if (props.loading || next === props.pageSize) return
  emit('update:pageSize', next)
  emit('size-change', next)
}

function submitJump() {
  const raw = jumpText.value.trim()
  if (!/^\d+$/.test(raw)) {
    jumpText.value = String(safePage.value)
    return
  }
  go(Number.parseInt(raw, 10))
}

function onJumpBlur() {
  const raw = jumpText.value.trim()
  const parsed = Number.parseInt(raw, 10)
  if (!/^\d+$/.test(raw) || !Number.isFinite(parsed) || parsed < 1 || parsed > totalPages.value) {
    jumpText.value = String(safePage.value)
  }
}
</script>

<template>
  <nav
    v-if="visible"
    class="app-pagination"
    :class="{ 'is-loading': loading, 'is-compact': compact, 'is-single': isSinglePage }"
    aria-label="分页导航"
  >
    <div class="summary-wrap">
      <span v-if="isSinglePage" class="summary">
        共 <b class="num">{{ fmtInt(total) }}</b> 条
      </span>
      <template v-else>
        <span class="summary summary-full">
          第 <b class="num">{{ fmtInt(rangeStart) }}–{{ fmtInt(rangeEnd) }}</b> 条 · 共 <b class="num">{{ fmtInt(total) }}</b> 条
        </span>
        <span class="summary summary-compact">
          共 <b class="num">{{ fmtInt(total) }}</b> 条
        </span>
      </template>
    </div>

    <div v-if="hasControls" class="controls">
      <div v-if="hasSizeChanger" class="size-group">
        <el-select
          :model-value="pageSize"
          size="small"
          class="size-select"
          popper-class="app-pagination-popper"
          :disabled="loading"
          aria-label="每页条数"
          @update:model-value="onSizeSelect"
        >
          <el-option v-for="s in pageSizes" :key="s" :value="s" :label="`${s} 条/页`" />
        </el-select>
      </div>

      <span v-if="hasSizeChanger && hasPager" class="divider" aria-hidden="true" />

      <div v-if="hasPager" class="pager-group">
        <button
          type="button"
          class="pg-btn nav-btn"
          :disabled="loading || safePage <= 1"
          aria-label="上一页"
          title="上一页"
          @click="go(safePage - 1)"
        >
          <PhCaretLeft :size="14" />
        </button>

        <div class="slots">
          <template v-for="slot in slots" :key="slot">
            <button
              v-if="typeof slot === 'number'"
              type="button"
              class="pg-btn num"
              :class="{ 'is-active': slot === safePage }"
              :aria-current="slot === safePage ? 'page' : undefined"
              :disabled="loading"
              @click="go(slot)"
            >
              {{ slot }}
            </button>
            <button
              v-else
              type="button"
              class="pg-btn ellipsis-btn"
              :disabled="loading"
              :title="slot === 'prev-5' ? '向前 5 页' : '向后 5 页'"
              :aria-label="slot === 'prev-5' ? '向前 5 页' : '向后 5 页'"
              @click="go(slot === 'prev-5' ? safePage - 5 : safePage + 5)"
            >
              <PhDotsThree :size="14" class="icon-dots" />
              <PhCaretDoubleLeft v-if="slot === 'prev-5'" :size="14" class="icon-jump" />
              <PhCaretDoubleRight v-else :size="14" class="icon-jump" />
            </button>
          </template>
        </div>

        <span class="compact-indicator num" aria-live="polite">
          <b>{{ safePage }}</b>
          <span class="slash">/ {{ totalPages }}</span>
        </span>

        <button
          type="button"
          class="pg-btn nav-btn"
          :disabled="loading || safePage >= totalPages"
          aria-label="下一页"
          title="下一页"
          @click="go(safePage + 1)"
        >
          <PhCaretRight :size="14" />
        </button>
      </div>

      <span v-if="hasPager && hasJumper" class="divider" aria-hidden="true" />

      <label v-if="hasJumper" class="jumper-group">
        <span>跳至</span>
        <input
          v-model="jumpText"
          type="text"
          inputmode="numeric"
          class="jump-input num"
          :disabled="loading"
          aria-label="跳转页码"
          @keydown.enter.prevent="submitJump"
          @blur="onJumpBlur"
        />
        <span>页</span>
      </label>
    </div>
  </nav>
</template>

<style scoped>
.app-pagination {
  container: pagination / inline-size;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  min-height: 52px;
  padding: 12px 20px;
  box-sizing: border-box;
  background: var(--surface-card);
  border-top: 1px solid var(--border-subtle);
  transition: opacity 140ms var(--ease-quick);
}

.app-pagination.is-loading {
  opacity: 0.55;
  pointer-events: none;
}

.summary {
  font-size: 13px;
  font-weight: 400;
  color: var(--text-tertiary);
  white-space: nowrap;
}

.summary b {
  color: var(--text-primary);
  font-weight: 500;
}

.summary-compact {
  display: none;
}

.controls {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
}

.divider {
  width: 1px;
  height: 16px;
  flex: none;
  background: var(--border-subtle);
}

.size-select {
  width: 102px;
}

.size-select :deep(.el-select__wrapper) {
  min-height: 30px;
  height: 30px;
  padding: 0 8px;
  border-radius: 8px;
  font-size: 13px;
  background: var(--surface-input);
  box-shadow: 0 0 0 1px var(--border-default) inset;
  transition: background-color 120ms var(--ease-quick), box-shadow 120ms var(--ease-quick);
}

.size-select :deep(.el-select__wrapper:hover) {
  box-shadow: 0 0 0 1px var(--border-strong) inset;
}

.size-select :deep(.el-select__wrapper.is-focused) {
  box-shadow: 0 0 0 1px var(--border-strong) inset, var(--accent-ring);
}

.size-select :deep(.el-select__selected-item) {
  font-family: var(--font-mono);
  font-variant-numeric: tabular-nums;
  font-size: 13px;
  color: var(--text-secondary);
}

.pager-group {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.slots {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.pg-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 30px;
  height: 30px;
  padding: 0 8px;
  box-sizing: border-box;
  border-radius: 8px;
  border: 1px solid transparent;
  background: transparent;
  box-shadow: none;
  color: var(--text-secondary);
  font-family: var(--font-mono);
  font-variant-numeric: tabular-nums;
  font-size: 13px;
  font-weight: 500;
  line-height: 1;
  cursor: pointer;
  user-select: none;
  transition: background-color 140ms var(--ease-standard),
              border-color 140ms var(--ease-standard),
              color 140ms var(--ease-standard),
              transform var(--dur-instant) var(--ease-standard);
}

.nav-btn,
.ellipsis-btn {
  width: 30px;
  padding: 0;
}

.pg-btn:not(:disabled):not(.is-active):hover {
  background: var(--surface-recessed);
  border-color: transparent;
  color: var(--text-primary);
}

.pg-btn:not(:disabled):active {
  transform: scale(0.95);
}

.pg-btn.is-active {
  background: var(--primary-bg);
  border-color: var(--primary-bg);
  color: var(--primary-ink);
  font-weight: 500;
  box-shadow: none;
}

.pg-btn:disabled {
  background: transparent;
  border-color: transparent;
  color: var(--text-disabled);
  opacity: 0.45;
  cursor: not-allowed;
}

.pg-btn:focus-visible {
  outline: none;
  box-shadow: var(--accent-ring);
}

.ellipsis-btn {
  position: relative;
  color: var(--text-tertiary);
}

.ellipsis-btn .icon-dots,
.ellipsis-btn .icon-jump {
  position: absolute;
  inset: 0;
  margin: auto;
  transition: opacity 120ms var(--ease-standard), transform 120ms var(--ease-standard);
}

.ellipsis-btn .icon-dots {
  opacity: 1;
  transform: scale(1);
}

.ellipsis-btn .icon-jump {
  opacity: 0;
  transform: scale(0.85);
  color: var(--text-primary);
}

.ellipsis-btn:not(:disabled):hover .icon-dots,
.ellipsis-btn:not(:disabled):focus-visible .icon-dots {
  opacity: 0;
  transform: scale(0.85);
}

.ellipsis-btn:not(:disabled):hover .icon-jump,
.ellipsis-btn:not(:disabled):focus-visible .icon-jump {
  opacity: 1;
  transform: scale(1);
}

.compact-indicator {
  display: none;
  align-items: center;
  gap: 4px;
  padding: 0 8px;
  font-size: 13px;
  white-space: nowrap;
}

.compact-indicator b {
  color: var(--text-primary);
  font-weight: 500;
}

.compact-indicator .slash {
  color: var(--text-tertiary);
}

.jumper-group {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  color: var(--text-tertiary);
  white-space: nowrap;
}

.jump-input {
  width: 48px;
  height: 30px;
  padding: 0 6px;
  box-sizing: border-box;
  border-radius: 8px;
  border: 1px solid var(--border-default);
  background: var(--surface-input);
  color: var(--text-primary);
  font-family: var(--font-mono);
  font-variant-numeric: tabular-nums;
  font-size: 13px;
  text-align: center;
  transition: background-color 120ms var(--ease-quick), border-color 120ms var(--ease-quick), box-shadow 120ms var(--ease-quick);
}

.jump-input:hover:not(:disabled) {
  border-color: var(--border-strong);
}

.jump-input:focus,
.jump-input:focus-visible {
  outline: none;
  border-color: var(--border-strong);
  box-shadow: var(--accent-ring);
}

/* 紧凑态（prop 或自身可用宽度 < 768px，侧栏占去的宽度也算在内） */
.app-pagination.is-compact .summary-full {
  display: none;
}
.app-pagination.is-compact .summary-compact {
  display: inline;
}
.app-pagination.is-compact .size-group,
.app-pagination.is-compact .jumper-group,
.app-pagination.is-compact .divider,
.app-pagination.is-compact .slots,
.app-pagination.is-compact.is-single .controls {
  display: none;
}
.app-pagination.is-compact .compact-indicator {
  display: inline-flex;
}

@container pagination (max-width: 767px) {
  .summary-full {
    display: none;
  }
  .summary-compact {
    display: inline;
  }
  .size-group,
  .jumper-group,
  .divider,
  .slots,
  .app-pagination.is-single .controls {
    display: none;
  }
  .compact-indicator {
    display: inline-flex;
  }
}

@media (max-width: 479px) {
  .app-pagination {
    flex-wrap: wrap;
    justify-content: center;
    gap: 8px 16px;
  }
}
</style>
