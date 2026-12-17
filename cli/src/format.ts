import { ApiError, AuthError, UsageError } from './args.js'

export interface CliIo {
  stdout: (text: string) => void
  stderr: (text: string) => void
  isTTY: boolean
  env: NodeJS.ProcessEnv
  fetchImpl?: typeof fetch
  version?: string
}

export interface TableColumn<T> {
  header: string
  value: (row: T) => string | number | boolean | null | undefined
  align?: 'left' | 'right'
}

export function shouldUseJson(flags: Record<string, string | boolean>, io: CliIo): boolean {
  if (flags.json === true) return true
  if (flags.pretty === true) return false
  return !io.isTTY
}

export function printJson(io: CliIo, data: unknown): void {
  io.stdout(JSON.stringify(data, null, 2) + '\n')
}

export function printOutput<T>(
  io: CliIo,
  flags: Record<string, string | boolean>,
  data: T,
  humanRenderer: (data: T) => string,
): void {
  if (shouldUseJson(flags, io)) {
    printJson(io, data)
    return
  }
  const text = humanRenderer(data)
  io.stdout(text.endsWith('\n') ? text : `${text}\n`)
}

/** 计算包含宽字符（中文等）的终端显示宽度，保证表格对齐。 */
function displayWidth(str: string): number {
  let width = 0
  for (const ch of str) {
    const cp = ch.codePointAt(0) ?? 0
    if (
      (cp >= 0x1100 && cp <= 0x115f) ||
      (cp >= 0x2e80 && cp <= 0xa4cf) ||
      (cp >= 0xac00 && cp <= 0xd7a3) ||
      (cp >= 0xf900 && cp <= 0xfaff) ||
      (cp >= 0xfe10 && cp <= 0xfe6f) ||
      (cp >= 0xff00 && cp <= 0xff60) ||
      (cp >= 0xffe0 && cp <= 0xffe6)
    ) {
      width += 2
    } else {
      width += 1
    }
  }
  return width
}

function padCell(str: string, width: number, align: 'left' | 'right'): string {
  const pad = Math.max(0, width - displayWidth(str))
  return align === 'right' ? `${' '.repeat(pad)}${str}` : `${str}${' '.repeat(pad)}`
}

export function formatTable<T>(rows: T[], columns: TableColumn<T>[], emptyText = '(无数据)'): string {
  if (!rows.length) return emptyText
  const matrix = rows.map((row) =>
    columns.map((col) => {
      const v = col.value(row)
      if (v === null || v === undefined || v === '') return '-'
      return String(v)
    }),
  )
  const widths = columns.map((col, idx) => {
    let w = displayWidth(col.header)
    for (const r of matrix) {
      w = Math.max(w, displayWidth(r[idx]))
    }
    return w
  })
  const headerLine = columns.map((col, idx) => padCell(col.header, widths[idx], col.align ?? 'left')).join('  ')
  const sepLine = widths.map((w) => '-'.repeat(w)).join('  ')
  const bodyLines = matrix.map((r) =>
    r.map((cell, idx) => padCell(cell, widths[idx], columns[idx].align ?? 'left')).join('  '),
  )
  return [headerLine, sepLine, ...bodyLines].join('\n')
}

export function formatKeyValues(pairs: Array<[string, string | number | boolean | null | undefined]>): string {
  const labelWidth = pairs.reduce((max, [k]) => Math.max(max, displayWidth(k)), 0)
  return pairs
    .map(([k, v]) => {
      const text = v === null || v === undefined || v === '' ? '-' : String(v)
      return `${padCell(k, labelWidth, 'left')} : ${text}`
    })
    .join('\n')
}

export function formatError(err: unknown, io: CliIo, flags: Record<string, string | boolean>): number {
  let exitCode = 1
  let payload: Record<string, unknown>
  if (err instanceof UsageError) {
    exitCode = err.exitCode
    payload = { error: 'usage_error', message: err.message }
  } else if (err instanceof AuthError) {
    exitCode = err.exitCode
    payload = { error: err.code, status: err.status, message: err.message }
  } else if (err instanceof ApiError) {
    exitCode = err.exitCode
    payload = {
      error: err.code,
      status: err.status,
      message: err.message,
      ...(err.body !== undefined ? { details: err.body } : {}),
    }
  } else if (err instanceof Error) {
    payload = { error: 'internal_error', message: err.message }
  } else {
    payload = { error: 'unknown_error', message: String(err) }
  }

  if (shouldUseJson(flags, io)) {
    io.stderr(JSON.stringify(payload, null, 2) + '\n')
  } else {
    const statusSuffix = typeof payload.status === 'number' && payload.status > 0 ? ` (HTTP ${payload.status})` : ''
    io.stderr(`错误 [${payload.error}]${statusSuffix}: ${payload.message}\n`)
  }
  return exitCode
}

export function formatUsd(v: unknown): string {
  if (typeof v !== 'number' || !Number.isFinite(v)) return '-'
  if (v === 0) return '$0.00'
  if (Math.abs(v) < 0.01) return `$${v.toFixed(6)}`
  return `$${v.toFixed(4)}`
}

export function formatTime(iso: unknown): string {
  if (typeof iso !== 'string' || !iso) return '-'
  return iso.replace('T', ' ').replace(/\.\d+/, '').replace(/Z$/, 'Z')
}

export function truncate(str: unknown, max = 48): string {
  if (typeof str !== 'string' || !str) return '-'
  return str.length <= max ? str : `${str.slice(0, max - 1)}…`
}
