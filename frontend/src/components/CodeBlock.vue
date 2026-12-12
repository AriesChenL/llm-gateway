<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { PhCheck, PhCopy } from '@phosphor-icons/vue'
import { copyToClipboard } from '../utils/clipboard'
import { DEFAULT_API_KEY_PLACEHOLDER, type CodeLang } from '../utils/guideSnippets'

/**
 * 统一代码展示块：液态玻璃凹槽底色（亮色浅灰通透、暗色深邃磨砂），
 * 内置零依赖安全语法着墨、未替换密钥占位轻高亮与一键复制反馈。
 *
 * 性能保护：当文本超过安全阈值（20KB / 400 行 / 单行 2,000 字符）或外部开启 `disableHighlight`
 * 时，自动跳过正则分词与 DOM `<span>` 生成，走单文本节点原生 `<pre>` 渲染，避免大负载卡顿。
 */
const props = withDefaults(defineProps<{
  /** 点击「复制」时写入剪贴板的真实完整文本（若传入 getCopyText 则优先按需生成）。 */
  code: string
  /** 可选：用于屏幕展示的文本（例如预览密钥掩码态）；缺省则直接展示 code。 */
  displayCode?: string
  /** 可选：按需生成完整复制文本（用于分页/窗口化大内容避免渲染期提前拼接巨量字符串）。 */
  getCopyText?: () => string
  /** 强制跳过语法高亮，以原生纯文本渲染（适合高频流式更新场景）。 */
  disableHighlight?: boolean
  lang?: CodeLang
  filename?: string
  compact?: boolean
  copyLabel?: string
  copiedToast?: string
  placeholderKey?: string
}>(), {
  lang: 'text',
  filename: '',
  compact: false,
  disableHighlight: false,
  copyLabel: '复制',
  copiedToast: '已复制代码',
  placeholderKey: DEFAULT_API_KEY_PLACEHOLDER,
})

const MAX_HIGHLIGHT_CHARS = 20_000
const MAX_HIGHLIGHT_LINES = 400
const MAX_HIGHLIGHT_LINE_LEN = 2_000

const HTML_ESCAPE_RE = /[&<>"']/g
const HTML_ESCAPE_MAP: Record<string, string> = {
  '&': '&amp;',
  '<': '&lt;',
  '>': '&gt;',
  '"': '&quot;',
  "'": '&#39;',
}

const copied = ref(false)
let resetTimer: ReturnType<typeof setTimeout> | undefined

onBeforeUnmount(() => {
  if (resetTimer) clearTimeout(resetTimer)
})

const LANG_LABELS: Record<CodeLang, string> = {
  bash: 'SHELL',
  python: 'PYTHON',
  typescript: 'TS / NODE',
  toml: 'TOML',
  json: 'JSON',
  text: 'CONFIG',
}

function escapeHtml(s: string): string {
  if (!s || !/[&<>"']/.test(s)) return s
  return s.replace(HTML_ESCAPE_RE, (ch) => HTML_ESCAPE_MAP[ch])
}

/** O(N) 零分配预算校验：超长文本、超多行或超长单行均自动降级纯文本渲染。 */
function exceedsHighlightBudget(source: string): boolean {
  if (source.length > MAX_HIGHLIGHT_CHARS) return true
  let lineCount = 1
  let lineStart = 0
  while (lineStart <= source.length) {
    const nl = source.indexOf('\n', lineStart)
    const lineEnd = nl === -1 ? source.length : nl
    if (lineEnd - lineStart > MAX_HIGHLIGHT_LINE_LEN) return true
    if (nl === -1) break
    lineCount++
    if (lineCount > MAX_HIGHLIGHT_LINES) return true
    lineStart = nl + 1
  }
  return false
}

function nextNonSpaceChar(line: string, from: number): string {
  for (let i = from; i < line.length; i++) {
    const ch = line.charCodeAt(i)
    if (ch !== 32 && ch !== 9) return line[i]
  }
  return ''
}

/** 高亮未替换的占位密钥（sk-your-api-key），支持出现在引号字符串或普通文本中。 */
function renderWithPlaceholder(raw: string, baseClass?: string): string {
  const ph = props.placeholderKey
  if (!ph || !raw.includes(ph)) {
    const escaped = escapeHtml(raw)
    return baseClass ? `<span class="${baseClass}">${escaped}</span>` : escaped
  }
  const parts = raw.split(ph)
  const out: string[] = []
  parts.forEach((part, idx) => {
    if (part) {
      const escaped = escapeHtml(part)
      out.push(baseClass ? `<span class="${baseClass}">${escaped}</span>` : escaped)
    }
    if (idx < parts.length - 1) {
      out.push(`<span class="tok-placeholder">${escapeHtml(ph)}</span>`)
    }
  })
  return out.join('')
}

const KEYWORDS: Record<CodeLang, ReadonlySet<string>> = {
  bash: new Set(['curl', 'export', 'claude', 'codex']),
  python: new Set(['from', 'import', 'as', 'def', 'return', 'True', 'False', 'None', 'print', 'await', 'async']),
  typescript: new Set(['import', 'from', 'const', 'let', 'await', 'async', 'new', 'return', 'true', 'false', 'null', 'typeof']),
  toml: new Set(['true', 'false']),
  json: new Set(['true', 'false', 'null']),
  text: new Set(['GET', 'POST']),
}

const TOKEN_RES = {
  typescript: /("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|\/\/.*$|\b[A-Za-z_][A-Za-z0-9_]*\b|\b\d+(?:\.\d+)?\b)/g,
  bash: /("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|(?<=\s)#.*$|(?:^|(?<=\s))-[A-Za-z-]+\b|\b[A-Za-z_][A-Za-z0-9_]*\b|\b\d+(?:\.\d+)?\b)/g,
  json: /("(?:\\.|[^"\\])*"|\/\/.*$|#.*$|\b(?:true|false|null)\b|-?\b\d+(?:\.\d+)?(?:[eE][+-]?\d+)?\b)/g,
  default: /("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|#.*$|\b[A-Za-z_][A-Za-z0-9_]*\b|\b\d+(?:\.\d+)?\b)/g,
} as const

/**
 * 单遍正则词法着墨：先按行切分处理整行/行尾注释与字符串，避免二次替换污染 HTML 标签。
 */
function highlightLine(line: string, lang: CodeLang): string {
  if (!line) return ''
  if (line.length > MAX_HIGHLIGHT_LINE_LEN) return escapeHtml(line)

  // 整行注释快速通道
  if ((lang === 'bash' || lang === 'python' || lang === 'toml' || lang === 'text' || lang === 'json') && /^\s*#/.test(line)) {
    return renderWithPlaceholder(line, 'tok-comment')
  }
  if ((lang === 'typescript' || lang === 'json') && /^\s*\/\//.test(line)) {
    return renderWithPlaceholder(line, 'tok-comment')
  }

  // TOML 节头：[model_providers.llm_gateway]
  if (lang === 'toml' && /^\s*\[[^\]]+]\s*$/.test(line)) {
    return `<span class="tok-section">${escapeHtml(line)}</span>`
  }

  // 纯文本表单配置行：Key : Value
  if (lang === 'text') {
    const kv = line.match(/^([^:#\n]+?)(:\s*)(.*)$/)
    if (kv) {
      const [, k, sep, val] = kv
      return `<span class="tok-key">${escapeHtml(k)}</span><span class="tok-punct">${escapeHtml(sep)}</span>${renderWithPlaceholder(val, 'tok-string')}`
    }
    return renderWithPlaceholder(line)
  }

  const kwSet = KEYWORDS[lang]
  const tokenRe =
    lang === 'typescript'
      ? TOKEN_RES.typescript
      : lang === 'bash'
        ? TOKEN_RES.bash
        : lang === 'json'
          ? TOKEN_RES.json
          : TOKEN_RES.default

  tokenRe.lastIndex = 0
  let html = ''
  let last = 0
  let match: RegExpExecArray | null
  while ((match = tokenRe.exec(line)) !== null) {
    const idx = match.index
    if (idx > last) {
      html += renderWithPlaceholder(line.slice(last, idx))
    }
    const tok = match[0]
    const end = idx + tok.length
    if (tok.startsWith('#') || tok.startsWith('//')) {
      html += renderWithPlaceholder(tok, 'tok-comment')
    } else if (tok.startsWith('"') || tok.startsWith("'")) {
      const cls = lang === 'json' && nextNonSpaceChar(line, end) === ':' ? 'tok-key' : 'tok-string'
      html += renderWithPlaceholder(tok, cls)
    } else if (lang === 'bash' && tok.startsWith('-')) {
      html += `<span class="tok-flag">${escapeHtml(tok)}</span>`
    } else if (tok.charCodeAt(0) === 45 || (tok.charCodeAt(0) >= 48 && tok.charCodeAt(0) <= 57)) {
      html += `<span class="tok-num">${escapeHtml(tok)}</span>`
    } else if (kwSet.has(tok)) {
      html += `<span class="tok-kw">${escapeHtml(tok)}</span>`
    } else if (lang === 'toml' && nextNonSpaceChar(line, end) === '=') {
      html += `<span class="tok-key">${escapeHtml(tok)}</span>`
    } else {
      html += renderWithPlaceholder(tok)
    }
    last = end
  }
  if (last < line.length) {
    html += renderWithPlaceholder(line.slice(last))
  }
  return html
}

const displaySource = computed(() => props.displayCode ?? props.code)
const usePlainText = computed(() => props.disableHighlight || exceedsHighlightBudget(displaySource.value))
const autoPlainMode = computed(() => !props.disableHighlight && usePlainText.value)

const highlightedHtml = computed(() => {
  if (usePlainText.value) return ''
  const source = displaySource.value
  return source
    .split('\n')
    .map((line) => highlightLine(line, props.lang))
    .join('\n')
})

/** 复制真实完整代码，自动兼容非 HTTPS 局域网环境的降级拷贝。 */
async function onCopy() {
  const fullText = props.getCopyText ? props.getCopyText() : props.code
  const ok = await copyToClipboard(fullText, {
    successMessage: props.copiedToast,
    errorMessage: '复制失败，请手动选中代码复制',
  })
  if (!ok) return
  copied.value = true
  if (resetTimer) clearTimeout(resetTimer)
  resetTimer = setTimeout(() => {
    copied.value = false
  }, 1800)
}
</script>

<template>
  <div class="code-block" :class="{ compact }">
    <div class="code-head">
      <div class="code-meta">
        <span class="lang-tag mono">{{ LANG_LABELS[lang] }}</span>
        <span v-if="filename" class="filename mono" :title="filename">{{ filename }}</span>
        <span
          v-if="autoPlainMode"
          class="plain-tag"
          title="内容超过安全高亮阈值，已自动切换纯文本渲染以保持流畅"
        >纯文本</span>
      </div>
      <button type="button" class="copy-btn" :class="{ copied }" @click="onCopy">
        <PhCheck v-if="copied" :size="13" weight="bold" />
        <PhCopy v-else :size="13" />
        <span>{{ copied ? '已复制' : copyLabel }}</span>
      </button>
    </div>
    <pre class="code-pre"><code v-if="usePlainText" class="mono">{{ displaySource }}</code><code v-else class="mono" v-html="highlightedHtml" /></pre>
  </div>
</template>

<style scoped>
.code-block {
  min-width: 0;
  border-radius: var(--r-md);
  overflow: hidden;
  border: 1px solid var(--border-subtle);
  background: rgba(15, 23, 42, 0.042);
  contain: layout style;
}

:global(html.dark) .code-block {
  border-color: var(--border-default);
  background: rgba(6, 9, 14, 0.78);
}

.code-head {
  height: 36px;
  padding: 0 10px 0 12px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  border-bottom: 1px solid var(--border-subtle);
  background: rgba(15, 23, 42, 0.024);
}

:global(html.dark) .code-head {
  background: rgba(255, 255, 255, 0.028);
}

.code-block.compact .code-head {
  height: 32px;
  padding: 0 8px 0 10px;
}

.code-meta {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.lang-tag {
  flex: none;
  font-size: 10px;
  font-weight: 600;
  letter-spacing: 0.04em;
  padding: 2px 6px;
  border-radius: var(--r-xs);
  color: var(--text-tertiary);
  background: var(--surface-recessed-strong);
  border: 1px solid var(--border-subtle);
}

.filename {
  font-size: 11.5px;
  color: var(--text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.plain-tag {
  flex: none;
  font-size: 10px;
  font-weight: 500;
  padding: 1px 5px;
  border-radius: var(--r-xs);
  color: var(--text-tertiary);
  background: var(--surface-recessed);
  border: 1px solid var(--border-subtle);
}

.copy-btn {
  flex: none;
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 24px;
  padding: 0 9px;
  border-radius: var(--r-sm);
  border: 1px solid var(--border-default);
  background: var(--glass-l2-bg);
  color: var(--text-secondary);
  font: inherit;
  font-size: 11.5px;
  font-weight: 500;
  cursor: pointer;
  transition: background-color 120ms var(--ease-quick), border-color 120ms var(--ease-quick), color 120ms var(--ease-quick);
}

.copy-btn:hover {
  border-color: var(--border-strong);
  color: var(--text-primary);
  background: var(--surface-input-hover);
}

.copy-btn.copied {
  color: var(--ok-text);
  background: var(--ok-bg);
  border-color: var(--ok-border);
}

.code-pre {
  margin: 0;
  padding: 13px 16px;
  overflow-x: auto;
  overscroll-behavior-x: contain;
  font-family: var(--font-mono);
  font-size: 12.5px;
  line-height: 1.65;
  color: var(--text-primary);
  tab-size: 2;
}

.code-block.compact .code-pre {
  padding: 10px 12px;
  font-size: 12px;
  line-height: 1.55;
  max-height: 520px;
  overflow: auto;
  overscroll-behavior: contain;
}

.code-pre code {
  display: block;
  white-space: pre;
  font-family: inherit;
}

/* 轻量语法着墨：浅色与深色双主题均保持高可读性与柔和克制 */
.code-pre :deep(.tok-comment) { color: var(--text-tertiary); font-style: italic; }
.code-pre :deep(.tok-kw) { color: var(--accent); font-weight: 600; }
.code-pre :deep(.tok-flag) { color: #7c3aed; font-weight: 500; }
.code-pre :deep(.tok-section) { color: var(--accent); font-weight: 600; }
.code-pre :deep(.tok-key) { color: #0284c7; font-weight: 500; }
.code-pre :deep(.tok-string) { color: #0c7548; }
.code-pre :deep(.tok-num) { color: #b45309; }
.code-pre :deep(.tok-punct) { color: var(--text-tertiary); }
.code-pre :deep(.tok-placeholder) {
  color: var(--warn-text);
  background: var(--warn-bg);
  border: 1px solid var(--warn-border);
  border-radius: 3px;
  padding: 0 3px;
  font-weight: 600;
}

:global(html.dark) .code-pre :deep(.tok-flag) { color: #c4b5fd; }
:global(html.dark) .code-pre :deep(.tok-key) { color: #7dd3fc; }
:global(html.dark) .code-pre :deep(.tok-string) { color: #34d399; }
:global(html.dark) .code-pre :deep(.tok-num) { color: #fbbf24; }
</style>
