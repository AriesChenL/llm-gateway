import { describe, expect, it } from 'vitest'
import {
  PhBell,
  PhChatsCircle,
  PhClipboardText,
  PhGitBranch,
  PhGridFour,
  PhStack,
  PhTerminalWindow,
  PhTreeStructure,
} from '@phosphor-icons/vue'
import { APP_FULL_TITLE, APP_NAME, APP_SUBTITLE, formatPageTitle } from '../brand'
import { NAV_GROUPS, NAV_ITEMS } from '../navigation'

describe('brand constants & page title formatting', () => {
  it('exposes unified brand naming', () => {
    expect(APP_NAME).toBe('LLM Gateway')
    expect(APP_SUBTITLE).toBe('控制台')
    expect(APP_FULL_TITLE).toBe('LLM Gateway 控制台')
  })

  it('formats route titles and falls back to full title when empty', () => {
    expect(formatPageTitle('登录')).toBe('登录 · LLM Gateway')
    expect(formatPageTitle('监控统计')).toBe('监控统计 · LLM Gateway')
    expect(formatPageTitle('请求 Trace')).toBe('请求 Trace · LLM Gateway')
    expect(formatPageTitle('容灾矩阵')).toBe('容灾矩阵 · LLM Gateway')
    expect(formatPageTitle('  告警通知  ')).toBe('告警通知 · LLM Gateway')
    expect(formatPageTitle(undefined)).toBe('LLM Gateway 控制台')
    expect(formatPageTitle('')).toBe('LLM Gateway 控制台')
    expect(formatPageTitle('   ')).toBe('LLM Gateway 控制台')
  })
})

describe('navigation single source of truth', () => {
  it('defines 4 groups and 16 unique routes with consistent icons', () => {
    expect(NAV_GROUPS.map((g) => g.label)).toEqual(['观测', '路由', '访问', '工具'])
    expect(NAV_ITEMS).toHaveLength(16)
    expect(new Set(NAV_ITEMS.map((item) => item.path)).size).toBe(16)
    expect(new Set(NAV_ITEMS.map((item) => item.id)).size).toBe(16)

    const byPath = Object.fromEntries(NAV_ITEMS.map((item) => [item.path, item]))
    expect(byPath['/sessions']?.icon).toBe(PhChatsCircle)
    expect(byPath['/alerts']?.icon).toBe(PhBell)
    expect(byPath['/ops']?.icon).toBe(PhClipboardText)
    expect(byPath['/channels']?.icon).toBe(PhTreeStructure)
    expect(byPath['/channels']?.badge).toBe(true)
    expect(byPath['/models']?.icon).toBe(PhStack)
    expect(byPath['/fallbacks']?.icon).toBe(PhGitBranch)
    expect(byPath['/matrix']?.icon).toBe(PhGridFour)
    expect(byPath['/tokens']?.icon).toBe(PhTerminalWindow)
  })
})
