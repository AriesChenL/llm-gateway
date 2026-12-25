import { describe, expect, it } from 'vitest'
import { ref } from 'vue'
import { useClientSort } from '../useClientSort'

describe('useClientSort', () => {
  it('sorts the whole list, keeps blanks last both ways, and restores the original order', () => {
    const rows = ref([{ v: 2 }, { v: null }, { v: 10 }, { v: 1 }])
    const { sorted, onSortChange } = useClientSort<{ v: number | null }>(rows, { v: (r) => r.v })
    const values = () => sorted.value.map((r) => r.v)
    onSortChange({ prop: 'v', order: 'ascending' })
    expect(values()).toEqual([1, 2, 10, null])
    onSortChange({ prop: 'v', order: 'descending' })
    expect(values()).toEqual([10, 2, 1, null])
    onSortChange({ prop: null, order: null })
    expect(values()).toEqual([2, null, 10, 1])
  })
})
