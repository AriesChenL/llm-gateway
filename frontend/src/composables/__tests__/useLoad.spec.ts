import { describe, expect, it, vi } from 'vitest'

vi.mock('../../notify', () => ({ toast: { error: vi.fn() } }))

import { ApiError } from '../../api'
import { toast } from '../../notify'
import { useLoad } from '../useLoad'

describe('useLoad', () => {
  it('keeps "failed" apart from "empty", and keeps old rows when a refresh fails', async () => {
    let rows: number[] = []
    let next: () => Promise<number[]> = async () => { throw new ApiError('连不上网关') }
    const { loadError, loaded, loading, load } = useLoad(async () => {
      const res = await next()
      return () => { rows = res }
    }, () => rows.length > 0)

    await load()
    expect([loadError.value, loaded.value, loading.value]).toEqual(['连不上网关', false, false])
    expect(toast.error).not.toHaveBeenCalled()

    next = async () => [1]
    await load()
    expect([loadError.value, loaded.value, rows]).toEqual(['', true, [1]])

    next = async () => { throw new ApiError('boom') }
    await load()
    expect([loadError.value, rows]).toEqual(['', [1]])
    expect(toast.error).toHaveBeenCalledWith('boom')
  })

  it('ignores an older response that arrives after a newer one', async () => {
    let shown = ''
    const resolvers: ((v: string) => void)[] = []
    const { load } = useLoad(async () => {
      const res = await new Promise<string>((r) => resolvers.push(r))
      return () => { shown = res }
    }, () => false)
    const first = load()
    const second = load()
    resolvers[1]('new')
    await second
    resolvers[0]('old')
    await first
    expect(shown).toBe('new')
  })
})
