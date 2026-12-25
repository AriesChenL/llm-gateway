/**
 * 安全轻量化 Markdown 渲染器（零外部依赖）：
 * 先对全部原文执行 HTML 转义杜绝 XSS，再渲染标题、列表、引用、粗体/斜体/删除线、
 * 行内代码、安全链接与围栏代码块（同时兼容流式输出中尚未闭合的代码块与半截标记）。
 *
 * 性能与安全保障：
 * - 单一 `isBlockStart` 判定 + 段落首行无条件推进，数学上杜绝任何输入触发死循环；
 * - 全部行内正则均带前置字符快速跳过与线性匹配约束，杜绝未闭合标记引发的二次回溯。
 */

const HTML_ESCAPE_RE = /[&<>"']/g
const HTML_ESCAPE_MAP: Record<string, string> = {
  '&': '&amp;',
  '<': '&lt;',
  '>': '&gt;',
  '"': '&quot;',
  "'": '&#39;',
}

const MAX_INLINE_LEN = 16_000
const FENCE_OPEN_RE = /^ {0,3}(`{3,})([^\n`]*)$/
const HR_RE = /^\s*(?:---|\*\*\*|___)\s*$/
const HEADING_RE = /^(#{1,4})\s+(.*)$/
const QUOTE_RE = /^>\s?/
const UL_RE = /^\s*[-*+]\s+/
const OL_RE = /^\s*\d+\.\s+/

export function escapeHtml(raw: string): string {
  if (!raw || !/[&<>"']/.test(raw)) return raw
  return raw.replace(HTML_ESCAPE_RE, (ch) => HTML_ESCAPE_MAP[ch])
}

function isClosingFence(line: string, fenceLen: number): boolean {
  const trimmed = line.trim()
  if (trimmed.length < fenceLen) return false
  for (let idx = 0; idx < trimmed.length; idx++) {
    if (trimmed.charCodeAt(idx) !== 96) return false // '`'
  }
  return true
}

function isBlockStart(line: string): boolean {
  return (
    FENCE_OPEN_RE.test(line)
    || HR_RE.test(line)
    || HEADING_RE.test(line)
    || QUOTE_RE.test(line)
    || UL_RE.test(line)
    || OL_RE.test(line)
  )
}

function renderInline(raw: string): string {
  if (!raw) return ''
  if (raw.length > MAX_INLINE_LEN) return escapeHtml(raw)

  // 先抽出行内代码避免其内部星号/下划线/链接被二次解析
  let codeSpans: string[] | null = null
  let text = raw
  if (text.includes('`')) {
    codeSpans = []
    text = text.replace(/`([^`\n]+)`/g, (_, code: string) => {
      const idx = codeSpans!.length
      codeSpans!.push(`<code class="md-inline-code mono">${escapeHtml(code)}</code>`)
      return `\u0000CODE${idx}\u0000`
    })
  }

  text = escapeHtml(text)

  // 安全链接：仅允许 http:// 与 https://；label 禁用嵌套 `[` 杜绝未闭合方括号的 O(L²) 回溯
  if (text.includes('](')) {
    text = text.replace(/\[([^\]\[\n]+)]\((https?:\/\/[^\s)]+)\)/g, (_, label: string, url: string) => {
      return `<a class="md-link" href="${url}" target="_blank" rel="noopener noreferrer">${label}</a>`
    })
  }

  // 粗体、斜体、删除线（前置字符判定避免无效正则扫描）
  if (text.includes('*')) {
    text = text.replace(/\*\*([^*\n]+)\*\*/g, '<strong>$1</strong>')
    text = text.replace(/(?<!\*)\*([^*\n]+)\*(?!\*)/g, '<em>$1</em>')
  }
  if (text.includes('__')) {
    text = text.replace(/__([^_\n]+)__/g, '<strong>$1</strong>')
  }
  if (text.includes('~~')) {
    text = text.replace(/~~([^~\n]+)~~/g, '<del>$1</del>')
  }

  // 还原行内代码占位
  if (codeSpans && codeSpans.length > 0) {
    text = text.replace(/\u0000CODE(\d+)\u0000/g, (_, i: string) => codeSpans![Number(i)] ?? '')
  }
  return text
}

export function renderMarkdown(source: string): string {
  if (!source) return ''
  const lines = source.includes('\r') ? source.replace(/\r\n?/g, '\n').split('\n') : source.split('\n')
  const out: string[] = []
  let i = 0

  while (i < lines.length) {
    const line = lines[i]

    // 围栏代码块（兼容 3+ 反引号、任意 info string 与流式尚未闭合的块）
    const fence = line.match(FENCE_OPEN_RE)
    if (fence) {
      const fenceLen = fence[1].length
      const infoToken = fence[2].trim().split(/\s+/)[0] ?? ''
      const lang = infoToken ? escapeHtml(infoToken.slice(0, 24).toUpperCase()) : 'CODE'
      const codeLines: string[] = []
      i++
      while (i < lines.length && !isClosingFence(lines[i], fenceLen)) {
        codeLines.push(lines[i])
        i++
      }
      if (i < lines.length && isClosingFence(lines[i], fenceLen)) i++
      out.push(
        `<div class="md-code-wrap"><div class="md-code-head mono">${lang}</div><pre class="md-pre"><code class="mono">${escapeHtml(codeLines.join('\n'))}</code></pre></div>`,
      )
      continue
    }

    // 空行跳过
    if (!line.trim()) {
      i++
      continue
    }

    // 分隔线
    if (HR_RE.test(line)) {
      out.push('<hr class="md-hr" />')
      i++
      continue
    }

    // 标题 h1 ~ h4（兼容流式半截 "## " 避免落空死循环）
    const heading = line.match(HEADING_RE)
    if (heading) {
      const level = heading[1].length
      const content = heading[2].trim()
      out.push(
        `<h${level} class="md-h md-h${level}">${content ? renderInline(content) : '&nbsp;'}</h${level}>`,
      )
      i++
      continue
    }

    // 引用块
    if (QUOTE_RE.test(line)) {
      const quoteLines: string[] = []
      while (i < lines.length && QUOTE_RE.test(lines[i])) {
        quoteLines.push(lines[i].replace(QUOTE_RE, ''))
        i++
      }
      out.push(`<blockquote class="md-quote">${quoteLines.map(renderInline).join('<br />')}</blockquote>`)
      continue
    }

    // 无序列表
    if (UL_RE.test(line)) {
      const items: string[] = []
      while (i < lines.length && UL_RE.test(lines[i])) {
        items.push(`<li>${renderInline(lines[i].replace(UL_RE, ''))}</li>`)
        i++
      }
      out.push(`<ul class="md-list">${items.join('')}</ul>`)
      continue
    }

    // 有序列表
    if (OL_RE.test(line)) {
      const items: string[] = []
      while (i < lines.length && OL_RE.test(lines[i])) {
        items.push(`<li>${renderInline(lines[i].replace(OL_RE, ''))}</li>`)
        i++
      }
      out.push(`<ol class="md-list md-olist">${items.join('')}</ol>`)
      continue
    }

    // 普通段落：首行无条件推进确保每轮外层循环严格单调递增
    const paraLines: string[] = [line]
    i++
    while (i < lines.length && lines[i].trim() !== '' && !isBlockStart(lines[i])) {
      paraLines.push(lines[i])
      i++
    }
    out.push(`<p class="md-p">${paraLines.map(renderInline).join('<br />')}</p>`)
  }

  return out.join('')
}
