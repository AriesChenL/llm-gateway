import type { Component } from 'vue'
import {
  PhBell,
  PhBookOpenText,
  PhChartLineUp,
  PhChatsCircle,
  PhClipboardText,
  PhFlask,
  PhGitBranch,
  PhGridFour,
  PhKey,
  PhListMagnifyingGlass,
  PhRocketLaunch,
  PhShieldWarning,
  PhStack,
  PhTerminalWindow,
  PhTreeStructure,
  PhUsers,
} from '@phosphor-icons/vue'

export interface NavItem {
  id: string
  path: string
  label: string
  icon: Component
  badge?: boolean
  keywords: string
}

export interface NavGroup {
  label: string
  items: readonly NavItem[]
}

/**
 * 全站导航的唯一定义：观测（看）、路由（配上游）、访问（发给谁用）、工具（调试和接入）。
 * 侧边栏（App.vue）与命令面板（CommandPalette.vue）共用此定义，确保文案与图标 100% 同步。
 */
export const NAV_GROUPS: readonly NavGroup[] = [
  {
    label: '观测',
    items: [
      { id: 'stats', path: '/stats', label: '监控统计', icon: PhChartLineUp, keywords: 'stats dashboard 看板 监控' },
      { id: 'logs', path: '/logs', label: '请求 Trace', icon: PhListMagnifyingGlass, keywords: 'logs trace 日志 请求' },
      { id: 'sessions', path: '/sessions', label: '会话回溯', icon: PhChatsCircle, keywords: 'sessions react agent replay header 会话 回溯 对话 归类' },
      { id: 'alerts', path: '/alerts', label: '告警通知', icon: PhBell, keywords: 'alerts webhook feishu slack discord 告警 通知 飞书' },
      { id: 'ops', path: '/ops', label: '审计与备份', icon: PhClipboardText, keywords: 'audit ops backup export import 审计 日志 备份 导出 导入' },
    ],
  },
  {
    label: '路由',
    items: [
      { id: 'channels', path: '/channels', label: '渠道', icon: PhTreeStructure, badge: true, keywords: 'channels 渠道 上游' },
      { id: 'models', path: '/models', label: '模型', icon: PhStack, keywords: 'models price alias 价格 模型 别名 目录' },
      { id: 'fallbacks', path: '/fallbacks', label: '降级路径', icon: PhGitBranch, keywords: 'fallback route chain custom refusal empty 降级 路径 容灾 拒答 空响应' },
      { id: 'matrix', path: '/matrix', label: '容灾矩阵', icon: PhGridFour, keywords: 'matrix resilience single point 容灾 矩阵 单点 覆盖' },
      { id: 'breaker', path: '/breaker', label: '熔断策略', icon: PhShieldWarning, keywords: 'breaker circuit 熔断 降级 规则' },
    ],
  },
  {
    label: '访问',
    items: [
      { id: 'keys', path: '/keys', label: 'API Key', icon: PhKey, keywords: 'keys api key 密钥' },
      { id: 'tokens', path: '/tokens', label: 'Agent 令牌', icon: PhTerminalWindow, keywords: 'cli agent token admin scope llmgw 令牌 运维 授权' },
      { id: 'users', path: '/users', label: '用户', icon: PhUsers, keywords: 'users 用户 充值' },
    ],
  },
  {
    label: '工具',
    items: [
      { id: 'playground', path: '/playground', label: '模型调试', icon: PhFlask, keywords: 'playground debug chat test cache 模型 调试 对话 缓存' },
      { id: 'setup', path: '/setup', label: '快速开始', icon: PhRocketLaunch, keywords: 'setup quickstart wizard 快速开始 向导 首次 配置' },
      { id: 'guide', path: '/guide', label: '接入指南', icon: PhBookOpenText, keywords: 'guide docs sdk curl claude codex cursor 接入 指南 文档 示例' },
    ],
  },
]

export const NAV_ITEMS: readonly NavItem[] = NAV_GROUPS.flatMap((group) => group.items)
