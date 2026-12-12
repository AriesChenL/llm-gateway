import { computed, ref, toValue, watch, type MaybeRefOrGetter } from 'vue'

export const CLIENT_PAGE_SIZES = [10, 20, 50, 100]

/**
 * 轻量客户端分页：对全量列表做切片；切换页长回到第 1 页，数据删减或筛选缩小导致页码越界时自动校正。
 */
export function useClientPagination<T>(source: MaybeRefOrGetter<T[]>, defaultSize = 20) {
  const page = ref(1)
  const pageSize = ref(defaultSize)

  const total = computed(() => toValue(source).length)
  const totalPages = computed(() => Math.max(1, Math.ceil(total.value / Math.max(1, pageSize.value))))

  const pagedRows = computed(() => {
    const list = toValue(source)
    const cur = Math.min(page.value, Math.max(1, Math.ceil(list.length / Math.max(1, pageSize.value))))
    const start = (cur - 1) * pageSize.value
    return list.slice(start, start + pageSize.value)
  })

  watch(pageSize, () => {
    page.value = 1
  })

  watch(totalPages, (max) => {
    if (page.value > max) page.value = max
  })

  function resetPage() {
    page.value = 1
  }

  return {
    page,
    pageSize,
    total,
    pagedRows,
    resetPage,
    pageSizes: CLIENT_PAGE_SIZES,
  }
}
