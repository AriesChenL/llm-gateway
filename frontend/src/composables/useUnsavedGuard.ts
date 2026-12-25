import { nextTick, onBeforeUnmount, onMounted, watch } from 'vue'
import { onBeforeRouteLeave } from 'vue-router'
import { confirmDiscard } from '../notify'

/**
 * 表单弹窗：填过内容后点遮罩、按 Esc 或点右上角关闭时先问一声，没改过就直接关。
 * 底部「取消」是明确的放弃，不再追问。
 */
export function useUnsavedGuard(open: () => boolean, state: () => unknown) {
  let saved = ''
  const snapshot = () => JSON.stringify(state())
  /** 记下「没改过」的样子；弹窗打开、表单填好初始值后自动记一次。 */
  const mark = () => { saved = snapshot() }
  watch(open, (v) => { if (v) nextTick().then(() => nextTick(mark)) })

  async function canLeave() {
    return snapshot() === saved || confirmDiscard().then(() => true, () => false)
  }

  /** 直接用作 el-dialog 的 before-close。 */
  const beforeClose = async (done: () => void) => { if (await canLeave()) done() }

  return { mark, canLeave, beforeClose }
}

/** 整页表单：有未保存的修改时，切换页面和关闭标签页都先问一声。 */
export function useLeaveGuard(dirty: () => boolean, ask = confirmDiscard) {
  onBeforeRouteLeave(() => !dirty() || ask().then(() => true, () => false))
  const onUnload = (e: BeforeUnloadEvent) => { if (dirty()) e.preventDefault() }
  onMounted(() => window.addEventListener('beforeunload', onUnload))
  onBeforeUnmount(() => window.removeEventListener('beforeunload', onUnload))
}
