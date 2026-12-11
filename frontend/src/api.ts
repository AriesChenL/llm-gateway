import { ElMessage } from 'element-plus'
import router from './router'

const TOKEN_KEY = 'gateway-admin-token'

export const adminToken = {
  get: () => localStorage.getItem(TOKEN_KEY) ?? '',
  set: (t: string) => localStorage.setItem(TOKEN_KEY, t),
  clear: () => localStorage.removeItem(TOKEN_KEY),
}

/** Calls /admin{path}. Shows the server's error message and rethrows on failure. */
export async function api<T = any>(method: string, path: string, body?: unknown): Promise<T> {
  const res = await fetch('/admin' + path, {
    method,
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${adminToken.get()}` },
    body: body === undefined ? undefined : JSON.stringify(body),
  })
  if (res.status === 401) {
    adminToken.clear()
    ElMessage.error('管理员 token 无效，请重新登录')
    router.push('/login')
    throw new Error('管理员 token 无效')
  }
  const text = await res.text()
  const data = text ? JSON.parse(text) : null
  if (!res.ok) {
    const msg = data?.error ?? `请求失败（${res.status}）`
    ElMessage.error(msg)
    throw new Error(msg)
  }
  return data as T
}

export const fmtTime = (iso: string) => new Date(iso).toLocaleString('zh-CN', { hour12: false })
export const fmtUsd = (v: number | string) => '$' + Number(v).toFixed(6).replace(/\.?0+$/, '')
export const fmtInt = (v: number | string | null) => (v == null ? '-' : Number(v).toLocaleString('en-US'))
