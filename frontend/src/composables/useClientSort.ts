import { computed, ref, type Ref } from 'vue'

type SortValue = string | number | null | undefined

/** 前端数据表的表头排序：先排完整个数组再分页；点第三次恢复原来的顺序，空值始终排最后。 */
export function useClientSort<T>(rows: Ref<readonly T[]>, getters: Record<string, (row: T) => SortValue>) {
  const sort = ref<{ prop: string; order: 'ascending' | 'descending' | null }>({ prop: '', order: null })
  /** 直接用作 el-table 的 sort-change；列上写 sortable="custom" 和 prop */
  const onSortChange = (e: { prop: string | null; order: 'ascending' | 'descending' | null }) => {
    sort.value = { prop: e.prop ?? '', order: e.order }
  }
  const sorted = computed<T[]>(() => {
    const { prop, order } = sort.value
    const get = getters[prop]
    if (!order || !get) return [...rows.value]
    const sign = order === 'ascending' ? 1 : -1
    return [...rows.value].sort((a, b) => {
      const x = get(a), y = get(b)
      if (x == null || y == null) return x == null ? (y == null ? 0 : 1) : -1
      return sign * (typeof x === 'string' ? x.localeCompare(String(y), 'zh') : x - Number(y))
    })
  })
  return { sorted, onSortChange }
}
