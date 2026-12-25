import { ref } from 'vue'
import { ApiError, reportError } from '../api'

/**
 * 页面数据加载：区分「加载中、失败、真的没有」三种状态。
 * 还没有任何数据时失败，由页面显示失败原因；已经有旧数据时保留旧数据，只弹提示。
 * task 可以返回一个写入函数，只有最后一次请求的结果会写入，避免连续切换筛选时旧结果盖住新结果。
 */
export function useLoad<A extends unknown[]>(
  task: (...args: A) => Promise<void | (() => void)>,
  hasData: () => boolean,
) {
  const loading = ref(true)
  const loadError = ref('')
  /** 至少成功加载过一次；在这之前汇总数字应显示「-」而不是 0。 */
  const loaded = ref(false)
  let latest = 0

  async function load(...args: A) {
    const run = ++latest
    loading.value = true
    try {
      const commit = await task(...args)
      if (run !== latest) return
      commit?.()
      loadError.value = ''
      loaded.value = true
    } catch (e) {
      if (!(e instanceof ApiError)) throw e
      if (run !== latest) return
      if (hasData()) reportError(e)
      else loadError.value = e.message
    } finally {
      if (run === latest) loading.value = false
    }
  }

  return { loading, loadError, loaded, load }
}
