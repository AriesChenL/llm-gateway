import { reactive } from 'vue'
import { api } from './api'

interface Item { id: number; name: string }
interface KeyItem { id: number; name: string | null; keyPrefix: string; userId: number }

/** 用户、渠道、Key、模型的名称表：下拉框和「ID 显示成名称」都用它。全局共享，按需刷新。 */
const state = reactive({
  users: [] as Item[],
  channels: [] as Item[],
  keys: [] as KeyItem[],
  models: [] as string[],
  loaded: false,
})

let pending: Promise<void> | null = null

export function useLookups() {
  function refresh() {
    pending = api<typeof state>('GET', '/lookups').then((l) => {
      Object.assign(state, l, { loaded: true })
    }).finally(() => {
      pending = null
    })
    return pending
  }

  function ensure() {
    return state.loaded ? Promise.resolve() : (pending ?? refresh())
  }

  const userName = (id: number | null | undefined) =>
    id == null ? '-' : id === 0 ? '模型调试台' : state.users.find((u) => u.id === id)?.name ?? `#${id}`
  const channelName = (id: number | null | undefined) =>
    id == null ? '-' : state.channels.find((c) => c.id === id)?.name ?? `#${id}（已删除）`
  const keyLabel = (id: number | null | undefined) => {
    if (id == null) return '-'
    if (id === 0) return 'Admin Playground'
    const k = state.keys.find((x) => x.id === id)
    return k ? (k.name || `${k.keyPrefix}…`) : `#${id}`
  }

  return { lookups: state, refresh, ensure, userName, channelName, keyLabel }
}
