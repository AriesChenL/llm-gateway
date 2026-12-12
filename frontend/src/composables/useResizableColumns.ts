import { computed, nextTick, onBeforeUnmount, reactive, ref } from 'vue'

interface ColumnLike {
  id?: string
  columnKey?: string
  property?: string
  label?: string
  resizable?: boolean
  fixed?: boolean | string
}

const PREFIX = 'llmgw-table-cols:'
const MIN_WIDTH = 48
const MAX_WIDTH = 1600
const HANDLE_HIT_PX = 12

function loadWidths(storageKey: string): Record<string, number> {
  try {
    const raw = localStorage.getItem(storageKey)
    if (!raw) return {}
    const parsed = JSON.parse(raw) as Record<string, unknown>
    if (!parsed || typeof parsed !== 'object') return {}
    const out: Record<string, number> = {}
    for (const [k, v] of Object.entries(parsed)) {
      if (typeof v === 'number' && Number.isFinite(v) && v >= MIN_WIDTH && v <= MAX_WIDTH) {
        out[k] = Math.round(v)
      }
    }
    return out
  } catch {
    return {}
  }
}

/**
 * 全站表格 60fps 实时拖拽列宽 + 持久化：
 * - 未拖拽过的列返回 undefined，由 Element Plus 按 min-width 比例弹性分配宽度；
 * - 捕获阶段接管表头右侧 12px 手柄热区 mousedown，通过 rAF 逐帧实时更新响应式列宽，
 *   让表头与表体随鼠标丝滑同步伸缩（不再使用松手才生效的延迟虚线）；
 * - 松手落盘至 localStorage；双击表头右侧手柄区重置该列回弹性自适应宽度。
 */
export function useResizableColumns(tableId: string) {
  const storageKey = `${PREFIX}${tableId}`
  const widths = reactive<Record<string, number>>(loadWidths(storageKey))
  const activeColKey = ref<string | null>(null)
  const keyByColId = new Map<string, string>()

  let stopActiveDrag: (() => void) | null = null
  let lastHoveredTh: HTMLElement | null = null

  function clearHoveredCursor() {
    if (lastHoveredTh) {
      lastHoveredTh.style.cursor = ''
      lastHoveredTh = null
    }
  }

  /** 列宽变化后同步表头与表体的横向滚动偏移，避免横向滚动状态下拖拽产生 1 帧错位。 */
  function syncHeaderScroll(tableEl: HTMLElement | null) {
    if (!tableEl) return
    nextTick(() => {
      const headerWrap = tableEl.querySelector('.el-table__header-wrapper') as HTMLElement | null
      const bodyWrap = tableEl.querySelector('.el-table__body-wrapper .el-scrollbar__wrap') as HTMLElement | null
      if (headerWrap && bodyWrap && headerWrap.scrollLeft !== bodyWrap.scrollLeft) {
        headerWrap.scrollLeft = bodyWrap.scrollLeft
      }
    })
  }

  function persist() {
    try {
      if (Object.keys(widths).length === 0) localStorage.removeItem(storageKey)
      else localStorage.setItem(storageKey, JSON.stringify(widths))
    } catch {
      // 隐私模式或存储受限时忽略持久化异常
    }
  }

  const resolveKey = (col: ColumnLike) => col.columnKey || col.property || col.label || ''
  const clampWidth = (w: number) => Math.min(MAX_WIDTH, Math.max(MIN_WIDTH, Math.round(w)))

  function colWidth(key: string): number | undefined {
    return widths[key]
  }

  function findResizableTh(target: EventTarget | null): HTMLElement | null {
    const th = (target as HTMLElement | null)?.closest?.('th.el-table__cell.is-resizable-col') as HTMLElement | null
    if (!th || th.classList.contains('el-table-fixed-column--right') || !th.nextElementSibling) return null
    return th
  }

  function findColKeyFromTh(th: HTMLElement): string | null {
    const colId = Array.from(th.classList).find((c) => keyByColId.has(c))
    return colId ? (keyByColId.get(colId) ?? null) : null
  }

  function headerCellClass({ column }: { column: ColumnLike }): string {
    const key = resolveKey(column)
    if (column.id && key) keyByColId.set(column.id, key)
    const classes: string[] = []
    if (column.resizable !== false && column.fixed !== 'right' && column.fixed !== true) {
      classes.push('is-resizable-col')
    }
    if (key && widths[key] !== undefined) {
      classes.push('is-resized-col')
    }
    if (key && activeColKey.value === key) {
      classes.push('is-resizing-col')
    }
    return classes.join(' ')
  }

  /** 判定指针是否命中当前表头单元格右侧可见拖拽热区（排除被固定操作列或滚动视口遮挡的手柄）。 */
  function isHandleHit(th: HTMLElement, clientX: number, hitPx = HANDLE_HIT_PX): boolean {
    const rect = th.getBoundingClientRect()
    if (rect.width <= hitPx || rect.right - clientX > hitPx || clientX > rect.right + 1) return false
    const headerWrap = th.closest('.el-table__header-wrapper')
    if (headerWrap) {
      const wrapRect = headerWrap.getBoundingClientRect()
      if (rect.right < wrapRect.left + 2 || rect.right > wrapRect.right + 2) return false
    }
    const fixedRight = th.parentElement?.querySelector('th.el-table-fixed-column--right.is-first-column') as HTMLElement | null
    return !(fixedRight && rect.right > fixedRight.getBoundingClientRect().left + 2)
  }

  /** 悬停表头右侧 12px 热区时切换为 col-resize 光标，提升手柄命中手感。 */
  function onHeaderMouseMove(e: MouseEvent) {
    if (activeColKey.value) return
    const th = findResizableTh(e.target)
    if (!th) {
      clearHoveredCursor()
      return
    }
    if (lastHoveredTh && lastHoveredTh !== th) lastHoveredTh.style.cursor = ''
    if (isHandleHit(th, e.clientX)) {
      th.style.cursor = 'col-resize'
      lastHoveredTh = th
    } else {
      th.style.cursor = ''
      if (lastHoveredTh === th) lastHoveredTh = null
    }
  }

  /** 捕获阶段拦截 Element Plus 延迟虚线拖拽，启用逐帧实时跟手改列宽。 */
  function onHeaderMouseDown(e: MouseEvent) {
    if (e.button !== 0) return
    const th = findResizableTh(e.target)
    if (!th || !isHandleHit(th, e.clientX)) return

    const key = findColKeyFromTh(th)
    if (!key) return

    e.preventDefault()
    e.stopPropagation()

    stopActiveDrag?.()
    clearHoveredCursor()

    const tableEl = th.closest('.el-table') as HTMLElement | null
    const startX = e.clientX
    const startWidth = th.getBoundingClientRect().width
    let pendingWidth: number | null = null
    let rafId = 0

    const prevCursor = document.body.style.cursor
    const prevUserSelect = document.body.style.userSelect
    document.body.style.cursor = 'col-resize'
    document.body.style.userSelect = 'none'
    activeColKey.value = key

    const flushWidth = () => {
      rafId = 0
      if (pendingWidth != null) {
        widths[key] = pendingWidth
        pendingWidth = null
        syncHeaderScroll(tableEl)
      }
    }

    const onMove = (ev: MouseEvent) => {
      pendingWidth = clampWidth(startWidth + (ev.clientX - startX))
      if (!rafId) rafId = requestAnimationFrame(flushWidth)
    }

    const cleanup = (commit: boolean) => {
      window.removeEventListener('mousemove', onMove)
      window.removeEventListener('mouseup', onUp)
      window.removeEventListener('blur', onBlur)
      if (rafId) {
        cancelAnimationFrame(rafId)
        rafId = 0
      }
      if (commit && pendingWidth != null) {
        widths[key] = pendingWidth
        pendingWidth = null
        syncHeaderScroll(tableEl)
      }
      document.body.style.cursor = prevCursor === 'col-resize' ? '' : prevCursor
      document.body.style.userSelect = prevUserSelect
      th.style.cursor = ''
      activeColKey.value = null
      stopActiveDrag = null
      if (commit && widths[key] !== undefined) persist()
    }

    const onUp = () => cleanup(true)
    const onBlur = () => cleanup(true)

    stopActiveDrag = () => cleanup(false)
    window.addEventListener('mousemove', onMove)
    window.addEventListener('mouseup', onUp)
    window.addEventListener('blur', onBlur)
  }

  /** 兜底回调（若有非捕获路径触发原生拖拽仍可落盘）。 */
  function onHeaderDragend(newWidth: number, _oldWidth: number, column: ColumnLike) {
    const key = resolveKey(column)
    if (!key) return
    widths[key] = clampWidth(newWidth)
    persist()
  }

  /** 双击表头右侧拖拽手柄区重置该列为弹性自适应宽度。 */
  function onHeaderDblClick(e: MouseEvent) {
    const th = findResizableTh(e.target)
    if (!th || !isHandleHit(th, e.clientX, HANDLE_HIT_PX + 2)) return
    const key = findColKeyFromTh(th)
    if (key && widths[key] !== undefined) {
      delete widths[key]
      persist()
      syncHeaderScroll(th.closest('.el-table') as HTMLElement | null)
    }
  }

  function resetAll() {
    for (const k of Object.keys(widths)) delete widths[k]
    persist()
  }

  onBeforeUnmount(() => {
    stopActiveDrag?.()
    clearHoveredCursor()
  })

  const hasCustomWidths = computed(() => Object.keys(widths).length > 0)

  return {
    colWidth,
    headerCellClass,
    onHeaderMouseMove,
    onHeaderMouseDown,
    onHeaderDragend,
    onHeaderDblClick,
    resetAll,
    hasCustomWidths,
  }
}
