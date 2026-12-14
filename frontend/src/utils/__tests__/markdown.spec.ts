import { describe, expect, it } from 'vitest'
import { renderMarkdown } from '../markdown'

describe('renderMarkdown', () => {
  it('escapes raw HTML and rejects unsafe javascript: links', () => {
    const html = renderMarkdown('Hello <script>alert(1)</script> [click](javascript:alert(1)) [ok](https://example.com)')
    expect(html).not.toContain('<script>')
    expect(html).toContain('&lt;script&gt;alert(1)&lt;/script&gt;')
    expect(html).not.toContain('href="javascript:')
    expect(html).toContain('<a class="md-link" href="https://example.com" target="_blank" rel="noopener noreferrer">ok</a>')
  })

  it('keeps inline code content unformatted and escaped', () => {
    const html = renderMarkdown('Use `**not_bold** <div>` here and **bold** + *italic* + ~~del~~')
    expect(html).toContain('<code class="md-inline-code mono">**not_bold** &lt;div&gt;</code>')
    expect(html).toContain('<strong>bold</strong>')
    expect(html).toContain('<em>italic</em>')
    expect(html).toContain('<del>del</del>')
  })

  it('renders headings, lists, blockquotes, hr, and unclosed streaming code fences safely', () => {
    const src = [
      '## 标题',
      '',
      '> 引用内容',
      '',
      '- 项目 A',
      '- 项目 B',
      '',
      '---',
      '',
      '```ts',
      'const x = 1 < 2',
    ].join('\n')

    const html = renderMarkdown(src)
    expect(html).toContain('<h2 class="md-h md-h2">标题</h2>')
    expect(html).toContain('<blockquote class="md-quote">引用内容</blockquote>')
    expect(html).toContain('<ul class="md-list"><li>项目 A</li><li>项目 B</li></ul>')
    expect(html).toContain('<hr class="md-hr" />')
    expect(html).toContain('<div class="md-code-head mono">TS</div>')
    expect(html).toContain('const x = 1 &lt; 2')
  })
})
