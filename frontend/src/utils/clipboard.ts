import { toast } from '../notify'

export interface CopyOptions {
  successMessage?: string
  errorMessage?: string
}

/**
 * 统一剪贴板复制工具：优先使用现代 Clipboard API，
 * 在非 HTTPS 局域网或权限受限环境下自动降级为隐藏 textarea + execCommand('copy')。
 */
export async function copyToClipboard(text: string, options: CopyOptions = {}): Promise<boolean> {
  const { successMessage = '已复制', errorMessage = '复制失败，请手动复制' } = options

  try {
    if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text)
      if (successMessage) toast.success(successMessage)
      return true
    }
  } catch {
    // 非安全上下文（HTTP 局域网）或浏览器拒权时自动走降级通道
  }

  let ok: boolean
  try {
    const ta = document.createElement('textarea')
    ta.value = text
    ta.setAttribute('readonly', '')
    ta.style.position = 'fixed'
    ta.style.top = '-9999px'
    ta.style.opacity = '0'
    document.body.appendChild(ta)
    ta.select()
    ok = document.execCommand('copy')
    document.body.removeChild(ta)
  } catch {
    ok = false
  }
  if (ok) {
    if (successMessage) toast.success(successMessage)
    return true
  }
  if (errorMessage) toast.error(errorMessage)
  return false
}

/** 快捷复制文本并在成功时弹出提示（全站统一走非 HTTPS 降级保护）。 */
export function copyText(text: string, what = '已复制'): Promise<boolean> {
  return copyToClipboard(text, { successMessage: what })
}
