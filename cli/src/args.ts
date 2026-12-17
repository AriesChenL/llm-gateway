export interface ParsedArgs {
  positionals: string[]
  flags: Record<string, string | boolean>
}

const BOOLEAN_FLAGS = new Set([
  'json',
  'pretty',
  'help',
  'h',
  'version',
  'v',
  'dry-run',
  'enable',
  'disable',
  'enabled',
  'disabled',
  'on-empty',
  'on-refusal',
  'no-sanitize',
])

/** 零依赖命令行参数解析器：支持 --key val、--key=val、布尔开关与位置参数。 */
export function parseArgs(argv: string[]): ParsedArgs {
  const positionals: string[] = []
  const flags: Record<string, string | boolean> = {}

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i]
    if (arg === '--') {
      positionals.push(...argv.slice(i + 1))
      break
    }
    if (arg === '-h') {
      flags.help = true
      continue
    }
    if (arg === '-v') {
      flags.version = true
      continue
    }
    if (arg.startsWith('--')) {
      const body = arg.slice(2)
      const eq = body.indexOf('=')
      if (eq >= 0) {
        const key = body.slice(0, eq)
        const val = body.slice(eq + 1)
        flags[key] = val === 'true' ? true : val === 'false' ? false : val
        continue
      }
      if (BOOLEAN_FLAGS.has(body)) {
        flags[body] = true
        continue
      }
      const next = argv[i + 1]
      if (next !== undefined && !next.startsWith('--')) {
        flags[body] = next
        i++
      } else {
        flags[body] = true
      }
      continue
    }
    positionals.push(arg)
  }

  return { positionals, flags }
}

export function strFlag(flags: Record<string, string | boolean>, name: string): string | undefined {
  const v = flags[name]
  return typeof v === 'string' && v.trim() !== '' ? v.trim() : undefined
}

export function intFlag(flags: Record<string, string | boolean>, name: string): number | undefined {
  const raw = strFlag(flags, name)
  if (raw == null) return undefined
  const n = Number(raw)
  if (!Number.isInteger(n)) {
    throw new UsageError(`参数 --${name} 必须是整数，收到：${raw}`)
  }
  return n
}

export function numFlag(flags: Record<string, string | boolean>, name: string): number | undefined {
  const raw = strFlag(flags, name)
  if (raw == null) return undefined
  const n = Number(raw)
  if (!Number.isFinite(n)) {
    throw new UsageError(`参数 --${name} 必须是合法数字，收到：${raw}`)
  }
  return n
}

export function boolFlag(flags: Record<string, string | boolean>, name: string): boolean {
  return flags[name] === true
}

export class UsageError extends Error {
  readonly exitCode = 2
  constructor(message: string) {
    super(message)
    this.name = 'UsageError'
  }
}

export class AuthError extends Error {
  readonly exitCode = 3
  readonly status: number
  readonly code: string
  constructor(message: string, status = 401, code = 'auth_error') {
    super(message)
    this.name = 'AuthError'
    this.status = status
    this.code = code
  }
}

export class ApiError extends Error {
  readonly exitCode: number
  readonly status: number
  readonly code: string
  readonly body?: unknown
  constructor(status: number, code: string, message: string, body?: unknown) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.code = code
    this.body = body
    this.exitCode = status === 401 || status === 403 ? 3 : 1
  }
}
