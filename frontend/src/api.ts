import { toast } from './notify'
import router from './router'

const TOKEN_KEY = 'gateway-admin-token'

export const adminToken = {
  get: () => localStorage.getItem(TOKEN_KEY) ?? '',
  set: (t: string) => localStorage.setItem(TOKEN_KEY, t),
  clear: () => localStorage.removeItem(TOKEN_KEY),
}

/** 调用 /admin{path}。失败时弹出服务端返回的错误信息，并继续抛出异常。 */
export async function api<T = any>(method: string, path: string, body?: unknown): Promise<T> {
  const res = await fetch('/admin' + path, {
    method,
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${adminToken.get()}` },
    body: body === undefined ? undefined : JSON.stringify(body),
  })
  if (res.status === 401) {
    adminToken.clear()
    toast.error('管理员 token 无效，请重新登录')
    router.push('/login')
    throw new Error('管理员 token 无效')
  }
  const text = await res.text()
  const data = text ? JSON.parse(text) : null
  if (!res.ok) {
    const msg = data?.error ?? `请求失败（${res.status}）`
    toast.error(msg)
    throw new Error(msg)
  }
  return data as T
}

export const fmtTime = (iso: string) => new Date(iso).toLocaleString('zh-CN', { hour12: false })
export const fmtUsd = (v: number | string) => '$' + Number(v).toFixed(6).replace(/\.?0+$/, '')
export const fmtInt = (v: number | string | null) => (v == null ? '-' : Number(v).toLocaleString('en-US'))

/** 「3 分钟前」这样的相对时间，超过一周显示日期。 */
export function fmtAgo(iso: string | null) {
  if (!iso) return '从未使用'
  const s = (Date.now() - new Date(iso).getTime()) / 1000
  if (s < 60) return '刚刚'
  if (s < 3600) return `${Math.floor(s / 60)} 分钟前`
  if (s < 86400) return `${Math.floor(s / 3600)} 小时前`
  if (s < 7 * 86400) return `${Math.floor(s / 86400)} 天前`
  return new Date(iso).toLocaleDateString('zh-CN')
}

export async function copyText(text: string, what = '已复制') {
  await navigator.clipboard.writeText(text)
  toast.success(what)
}

/** 表格里的短时间：12/11 16:44:40。 */
export const fmtShortTime = (iso: string) => {
  const d = new Date(iso)
  const p = (n: number) => String(n).padStart(2, '0')
  return `${p(d.getMonth() + 1)}/${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`
}
