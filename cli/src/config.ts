import { chmodSync, existsSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { homedir } from 'node:os'
import { dirname, join } from 'node:path'

export interface CliConfig {
  url: string
  token: string
}

export function configPath(env: NodeJS.ProcessEnv = process.env): string {
  const custom = env.LLMGW_CONFIG?.trim()
  if (custom) return custom
  return join(homedir(), '.llmgw', 'config.json')
}

export function normalizeBaseUrl(raw: string): string {
  let u = raw.trim().replace(/\/+$/, '')
  if (u.endsWith('/admin')) {
    u = u.slice(0, -'/admin'.length)
  }
  return u
}

export function loadStoredConfig(env: NodeJS.ProcessEnv = process.env): Partial<CliConfig> {
  const file = configPath(env)
  if (!existsSync(file)) return {}
  try {
    const parsed = JSON.parse(readFileSync(file, 'utf8'))
    if (parsed && typeof parsed === 'object') {
      return {
        url: typeof parsed.url === 'string' ? parsed.url : undefined,
        token: typeof parsed.token === 'string' ? parsed.token : undefined,
      }
    }
  } catch {
    // 损坏的配置按空处理，交由后续校验提示重新登录
  }
  return {}
}

export function saveStoredConfig(cfg: CliConfig, env: NodeJS.ProcessEnv = process.env): string {
  const file = configPath(env)
  const dir = dirname(file)
  mkdirSync(dir, { recursive: true, mode: 0o700 })
  const payload = JSON.stringify({ url: normalizeBaseUrl(cfg.url), token: cfg.token.trim() }, null, 2) + '\n'
  writeFileSync(file, payload, { encoding: 'utf8', mode: 0o600 })
  try {
    chmodSync(file, 0o600)
  } catch {
    // Windows 或特殊文件系统忽略 chmod 错误
  }
  return file
}

export function clearStoredConfig(env: NodeJS.ProcessEnv = process.env): boolean {
  const file = configPath(env)
  if (!existsSync(file)) return false
  rmSync(file, { force: true })
  return true
}

/**
 * 解析最终生效的网关地址与管理令牌：命令行参数 > 环境变量 > ~/.llmgw/config.json。
 * 令牌只发往与它一起配置的地址：只改 `--url` 而不同时给出令牌时，不会把已保存的令牌发给新地址。
 */
export function resolveAuth(
  flagUrl?: string,
  flagToken?: string,
  env: NodeJS.ProcessEnv = process.env,
): CliConfig | null {
  const stored = loadStoredConfig(env)
  const envUrl = env.LLMGW_URL?.trim() || ''
  const storedUrl = stored.url?.trim() || ''
  const rawUrl = flagUrl?.trim() || envUrl || storedUrl
  if (!rawUrl) return null
  const url = normalizeBaseUrl(rawUrl)
  const boundTo = (owner: string) => owner !== '' && normalizeBaseUrl(owner) === url
  const envToken = boundTo(envUrl || storedUrl || rawUrl) ? env.LLMGW_TOKEN?.trim() : ''
  const storedToken = boundTo(storedUrl) ? stored.token?.trim() : ''
  const token = flagToken?.trim() || envToken || storedToken || ''
  return token ? { url, token } : null
}
