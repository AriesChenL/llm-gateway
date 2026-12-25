<script setup lang="ts">
import { computed, nextTick, ref, watch, type Component } from 'vue'
import { useSlidingIndicator } from '../composables/useSlidingIndicator'

export type SegmentedValue = string | number

export interface SegmentedOption {
  value: SegmentedValue
  label: string
  icon?: Component
  disabled?: boolean
  title?: string
}

const props = withDefaults(defineProps<{
  modelValue: SegmentedValue
  options: readonly SegmentedOption[]
  size?: 'sm' | 'md'
  disabled?: boolean
  ariaLabel?: string
}>(), {
  size: 'md',
  disabled: false,
  ariaLabel: undefined,
})

const emit = defineEmits<{
  'update:modelValue': [value: any]
  change: [value: any]
}>()

const containerRef = ref<HTMLElement | null>(null)
const buttonRefs = ref<HTMLButtonElement[]>([])

const activeKey = computed(() => props.modelValue)
const labelsSignature = computed(() => props.options.map((o) => `${o.value}:${o.label}`).join('|'))

const { style: thumbStyle, ready, visible, update } = useSlidingIndicator({
  container: containerRef,
  activeKey,
  activeSelector: '.seg-option.is-active',
  axis: 'x',
})

/** 选项比容器宽时可横向滚动，选中项始终滚进可见区。 */
watch(activeKey, () => nextTick(() => {
  const box = containerRef.value
  const el = box?.querySelector<HTMLElement>('.seg-option.is-active')
  if (!box || !el || box.scrollWidth <= box.clientWidth) return
  if (el.offsetLeft < box.scrollLeft) box.scrollLeft = el.offsetLeft - 3
  else if (el.offsetLeft + el.offsetWidth > box.scrollLeft + box.clientWidth) {
    box.scrollLeft = el.offsetLeft + el.offsetWidth - box.clientWidth + 3
  }
}), { immediate: true })

watch(labelsSignature, () => {
  nextTick(update)
})

function isOptionDisabled(opt: SegmentedOption): boolean {
  return Boolean(props.disabled || opt.disabled)
}

function selectOption(opt: SegmentedOption) {
  if (isOptionDisabled(opt) || opt.value === props.modelValue) return
  emit('update:modelValue', opt.value)
  emit('change', opt.value)
}

function moveFocus(currentIdx: number, step: number) {
  const list = props.options
  if (!list.length || props.disabled) return
  for (let i = 1; i <= list.length; i++) {
    const nextIdx = (currentIdx + step * i + list.length) % list.length
    const candidate = list[nextIdx]
    if (!isOptionDisabled(candidate)) {
      selectOption(candidate)
      buttonRefs.value[nextIdx]?.focus()
      return
    }
  }
}

function onKeydown(e: KeyboardEvent, idx: number) {
  if (props.disabled) return
  if (e.key === 'ArrowRight' || e.key === 'ArrowDown') {
    e.preventDefault()
    moveFocus(idx, 1)
  } else if (e.key === 'ArrowLeft' || e.key === 'ArrowUp') {
    e.preventDefault()
    moveFocus(idx, -1)
  } else if (e.key === 'Home') {
    e.preventDefault()
    const first = props.options.findIndex((o) => !isOptionDisabled(o))
    if (first >= 0) {
      selectOption(props.options[first])
      buttonRefs.value[first]?.focus()
    }
  } else if (e.key === 'End') {
    e.preventDefault()
    for (let i = props.options.length - 1; i >= 0; i--) {
      if (!isOptionDisabled(props.options[i])) {
        selectOption(props.options[i])
        buttonRefs.value[i]?.focus()
        break
      }
    }
  }
}

defineExpose({ update })
</script>

<template>
  <div
    ref="containerRef"
    class="seg-control"
    :class="[`seg--${size}`, { 'is-disabled': disabled }]"
    role="radiogroup"
    :aria-label="ariaLabel"
    :aria-disabled="disabled || undefined"
  >
    <span
      v-show="visible"
      class="seg-thumb"
      :class="{ 'is-ready': ready }"
      :style="thumbStyle"
      aria-hidden="true"
    />
    <button
      v-for="(opt, idx) in options"
      :key="String(opt.value)"
      ref="buttonRefs"
      type="button"
      role="radio"
      class="seg-option"
      :class="{
        'is-active': opt.value === modelValue,
        'is-disabled': isOptionDisabled(opt),
      }"
      :aria-checked="opt.value === modelValue"
      :disabled="isOptionDisabled(opt)"
      :tabindex="opt.value === modelValue && !isOptionDisabled(opt) ? 0 : -1"
      :title="opt.title"
      @click="selectOption(opt)"
      @keydown="onKeydown($event, idx)"
    >
      <slot name="option" :option="opt" :active="opt.value === modelValue">
        <component
          :is="opt.icon"
          v-if="opt.icon"
          :size="size === 'sm' ? 13 : 14"
          class="seg-icon"
          aria-hidden="true"
        />
        <span class="seg-label">{{ opt.label }}</span>
      </slot>
    </button>
  </div>
</template>

<style scoped>
.seg-control {
  position: relative;
  display: inline-flex;
  align-items: center;
  flex-wrap: nowrap;
  gap: 2px;
  height: 36px;
  padding: 3px;
  box-sizing: border-box;
  border-radius: var(--r-md);
  background: var(--surface-recessed);
  border: 1px solid var(--border-subtle);
  max-width: 100%;
  overflow-x: auto;
  scrollbar-width: none;
  vertical-align: middle;
}

.seg-control.seg--sm {
  height: 30px;
  padding: 2px;
  border-radius: 8px;
}

.seg-thumb {
  position: absolute;
  top: 3px;
  bottom: 3px;
  left: 0;
  border-radius: calc(var(--r-md) - 3px);
  background: var(--surface-card);
  border: 1px solid var(--border-subtle);
  box-shadow: var(--shadow-control);
  box-sizing: border-box;
  pointer-events: none;
  z-index: 0;
  will-change: transform, width;
}

.seg-control.seg--sm .seg-thumb {
  top: 2px;
  bottom: 2px;
  border-radius: 6px;
}

.seg-thumb.is-ready {
  transition: transform var(--dur-base) var(--ease-standard),
              width var(--dur-base) var(--ease-standard);
}

.seg-option {
  position: relative;
  z-index: 1;
  flex: none;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  height: 100%;
  padding: 0 12px;
  border: 0;
  border-radius: calc(var(--r-md) - 3px);
  background: transparent;
  color: var(--text-tertiary);
  font-family: inherit;
  font-size: 13px;
  font-weight: 400;
  line-height: 18px;
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
  cursor: pointer;
  user-select: none;
  transition: color 140ms var(--ease-standard);
}

.seg-control.seg--sm .seg-option {
  padding: 0 10px;
  font-size: 12px;
  line-height: 16px;
  border-radius: 6px;
}

.seg-option:hover:not(:disabled):not(.is-active) {
  color: var(--text-primary);
}

.seg-option.is-active {
  color: var(--text-primary);
  font-weight: 500;
}

.seg-option:disabled:not(.is-active) {
  color: var(--text-disabled);
  opacity: 0.56;
  cursor: not-allowed;
}

.seg-option:disabled.is-active {
  color: var(--text-primary);
  opacity: 1;
  cursor: default;
}

.seg-option:focus-visible {
  outline: none;
  box-shadow: var(--accent-ring);
}

.seg-icon {
  flex: none;
}

.seg-label {
  display: inline-flex;
  align-items: center;
}
</style>
