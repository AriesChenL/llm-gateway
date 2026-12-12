import {
  computed,
  nextTick,
  onBeforeUnmount,
  onMounted,
  ref,
  watch,
  type ComputedRef,
  type CSSProperties,
  type Ref,
} from 'vue'

export interface SlidingIndicatorOptions {
  container: Ref<HTMLElement | null | undefined>
  activeKey: Ref<string | number | boolean | null | undefined> | ComputedRef<string | number | boolean | null | undefined>
  /** 定位激活元素的 CSS 选择器，默认 '.is-active, .active, [aria-selected="true"]'。 */
  activeSelector?: string
  /** 滑动主轴：横向胶囊/下划线用 'x'，侧栏导航用 'y'。 */
  axis?: 'x' | 'y'
  /** 可选左右微缩像素，默认 0。 */
  insetX?: number
}

/**
 * 通用 GPU 滑动指示器：
 * - 基于 offsetLeft / offsetTop / offsetWidth / offsetHeight 累加，彻底免疫 el-dialog 缩放动画期间的测量偏差；
 * - 首帧定位前 ready = false（无过渡），绘制落位后下一帧才开启滑动过渡，避免首次打开从 0 飞入；
 * - 自动绑定 ResizeObserver 与 document.fonts.ready，在窗口缩放、侧栏收展、数字标签变宽时实时贴合。
 */
export function useSlidingIndicator(options: SlidingIndicatorOptions): {
  style: ComputedRef<CSSProperties>
  ready: Ref<boolean>
  visible: Ref<boolean>
  update: () => void
} {
  const activeSelector = options.activeSelector ?? '.is-active, .active, [aria-selected="true"]'
  const axis = options.axis ?? 'x'
  const insetX = options.insetX ?? 0

  const posX = ref(0)
  const posY = ref(0)
  const width = ref(0)
  const height = ref(0)
  const visible = ref(false)
  const ready = ref(false)

  let resizeObserver: ResizeObserver | null = null
  let observedContainer: HTMLElement | null = null
  let observedActive: HTMLElement | null = null
  let raf1 = 0
  let raf2 = 0
  let unmounted = false

  function cancelReadyRafs() {
    if (raf1) {
      cancelAnimationFrame(raf1)
      raf1 = 0
    }
    if (raf2) {
      cancelAnimationFrame(raf2)
      raf2 = 0
    }
  }

  function scheduleReady() {
    if (ready.value || raf1) return
    raf1 = requestAnimationFrame(() => {
      raf1 = 0
      raf2 = requestAnimationFrame(() => {
        raf2 = 0
        if (!unmounted && visible.value) {
          ready.value = true
        }
      })
    })
  }

  function syncObservedActive(activeEl: HTMLElement | null) {
    if (!resizeObserver || observedActive === activeEl) return
    if (observedActive && observedActive !== observedContainer) {
      resizeObserver.unobserve(observedActive)
    }
    observedActive = activeEl
    if (observedActive && observedActive !== observedContainer) {
      resizeObserver.observe(observedActive)
    }
  }

  /** 计算激活元素相对容器的未缩放布局偏移（避免 getBoundingClientRect 在弹窗 scale 动画中失真）。 */
  function measureOffset(containerEl: HTMLElement, targetEl: HTMLElement): { x: number; y: number } {
    let x = 0
    let y = 0
    let cur: HTMLElement | null = targetEl

    while (cur && cur !== containerEl) {
      x += cur.offsetLeft
      y += cur.offsetTop
      const parent = cur.offsetParent as HTMLElement | null
      if (!parent) break
      if (parent !== containerEl && !containerEl.contains(parent)) {
        x -= containerEl.offsetLeft
        y -= containerEl.offsetTop
        break
      }
      cur = parent
    }
    return { x, y }
  }

  function update() {
    if (unmounted) return
    const containerEl = options.container.value
    if (!containerEl) {
      visible.value = false
      syncObservedActive(null)
      return
    }
    const activeEl = containerEl.querySelector<HTMLElement>(activeSelector)
    if (!activeEl) {
      visible.value = false
      syncObservedActive(null)
      return
    }

    syncObservedActive(activeEl)
    const w = activeEl.offsetWidth
    const h = activeEl.offsetHeight
    if (w <= 0 || h <= 0) {
      visible.value = false
      return
    }

    const { x, y } = measureOffset(containerEl, activeEl)
    posX.value = x
    posY.value = y
    width.value = w
    height.value = h
    visible.value = true
    scheduleReady()
  }

  function detachObserver() {
    if (resizeObserver) {
      resizeObserver.disconnect()
      resizeObserver = null
    }
    observedContainer = null
    observedActive = null
  }

  function attachObserver(containerEl: HTMLElement | null | undefined) {
    detachObserver()
    if (!containerEl || typeof ResizeObserver === 'undefined') return
    observedContainer = containerEl
    resizeObserver = new ResizeObserver(() => {
      update()
    })
    resizeObserver.observe(containerEl)
  }

  watch(
    () => options.container.value,
    (el) => {
      cancelReadyRafs()
      ready.value = false
      attachObserver(el)
      if (el) {
        nextTick(update)
      } else {
        visible.value = false
      }
    },
    { flush: 'post' },
  )

  watch(
    options.activeKey,
    () => {
      nextTick(update)
    },
    { flush: 'post' },
  )

  onMounted(() => {
    attachObserver(options.container.value)
    nextTick(update)
    document.fonts?.ready.then(() => {
      if (!unmounted) update()
    })
  })

  onBeforeUnmount(() => {
    unmounted = true
    cancelReadyRafs()
    detachObserver()
  })

  const style = computed<CSSProperties>(() => {
    if (!visible.value) {
      return { opacity: 0 }
    }
    if (axis === 'y') {
      return {
        transform: `translate3d(${posX.value + insetX}px, ${posY.value}px, 0)`,
        width: `${Math.max(0, width.value - insetX * 2)}px`,
        height: `${height.value}px`,
        opacity: 1,
      }
    }
    return {
      transform: `translate3d(${posX.value + insetX}px, 0, 0)`,
      width: `${Math.max(0, width.value - insetX * 2)}px`,
      opacity: 1,
    }
  })

  return { style, ready, visible, update }
}
