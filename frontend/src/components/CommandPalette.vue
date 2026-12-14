<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch, type Component } from 'vue'
import { useRouter } from 'vue-router'
import {
  PhBell, PhChartLineUp, PhClipboardText, PhGridFour, PhListMagnifyingGlass, PhFlask, PhPlugs, PhCurrencyDollar, PhUsers, PhKey, PhBookOpenText, PhPlus, PhMagnifyingGlass, PhFunnel, PhShieldWarning,
  PhSun, PhMoon, PhDesktop,
} from '@phosphor-icons/vue'
import { gateway } from '../health'
import { setTheme, themePreference } from '../theme'

/** 全局命令面板（⌘K / Ctrl+K）：跳转页面、快速新建、按 Trace ID 打开。 */
interface Command { id: string; label: string; group: string; icon: Component; keywords: string; run: () => void; hint?: string }

const open = defineModel<boolean>({ default: false })
const router = useRouter()
const query = ref('')
const active = ref(0)
const input = ref<HTMLInputElement>()

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i
const go = (path: string, q: Record<string, string> = {}) => () => router.push({ path, query: q })

const base: Command[] = [
  { id: 'stats', label: '监控统计', group: '跳转', icon: PhChartLineUp, keywords: 'stats dashboard 看板 监控', run: go('/stats'), hint: '/stats' },
  { id: 'logs', label: '请求 Trace', group: '跳转', icon: PhListMagnifyingGlass, keywords: 'logs trace 日志 请求', run: go('/logs'), hint: '/logs' },
  { id: 'playground', label: '模型调试', group: '跳转', icon: PhFlask, keywords: 'playground debug chat test cache 模型 调试 对话 缓存', run: go('/playground'), hint: '/playground' },
  { id: 'alerts', label: '告警通知', group: '跳转', icon: PhBell, keywords: 'alerts webhook feishu slack discord 告警 通知 飞书', run: go('/alerts'), hint: '/alerts' },
  { id: 'ops', label: '审计与备份', group: '跳转', icon: PhClipboardText, keywords: 'audit ops backup export import 审计 日志 备份 导出 导入', run: go('/ops'), hint: '/ops' },
  { id: 'channels', label: '渠道', group: '跳转', icon: PhPlugs, keywords: 'channels 渠道 上游', run: go('/channels'), hint: '/channels' },
  { id: 'models', label: '模型', group: '跳转', icon: PhCurrencyDollar, keywords: 'models price alias 价格 模型 别名 目录', run: go('/models'), hint: '/models' },
  { id: 'matrix', label: '容灾矩阵', group: '跳转', icon: PhGridFour, keywords: 'matrix resilience single point 容灾 矩阵 单点 覆盖', run: go('/matrix'), hint: '/matrix' },
  { id: 'breaker', label: '熔断策略', group: '跳转', icon: PhShieldWarning, keywords: 'breaker circuit 熔断 降级 规则', run: go('/breaker'), hint: '/breaker' },
  { id: 'keys', label: 'API Key', group: '跳转', icon: PhKey, keywords: 'keys api key 密钥', run: go('/keys'), hint: '/keys' },
  { id: 'users', label: '用户', group: '跳转', icon: PhUsers, keywords: 'users 用户 充值', run: go('/users'), hint: '/users' },
  { id: 'guide', label: '接入指南', group: '跳转', icon: PhBookOpenText, keywords: 'guide docs sdk curl claude codex cursor 接入 指南 文档 示例', run: go('/guide'), hint: '/guide' },
  { id: 'new-channel', label: '新增渠道', group: '新建', icon: PhPlus, keywords: 'new channel 新建 渠道', run: go('/channels', { action: 'new' }) },
  { id: 'new-key', label: '新建密钥', group: '新建', icon: PhPlus, keywords: 'new key 新建 密钥', run: go('/keys', { action: 'new' }) },
  { id: 'new-user', label: '新增用户', group: '新建', icon: PhPlus, keywords: 'new user 新建 用户', run: go('/users', { action: 'new' }) },
  { id: 'new-breaker-rule', label: '新增熔断规则', group: '新建', icon: PhPlus, keywords: 'new breaker rule 新建 熔断 规则', run: go('/breaker', { action: 'new' }) },
  { id: 'new-model', label: '新增模型', group: '新建', icon: PhPlus, keywords: 'new price model alias 新建 价格 模型 别名', run: go('/models', { action: 'new' }) },
  { id: 'errors', label: '近 24 小时失败请求（非 200）', group: '常用查询', icon: PhFunnel, keywords: 'error 失败 报错', run: go('/logs', { status: 'error' }) },
  { id: 'limited', label: '被限流的请求', group: '常用查询', icon: PhFunnel, keywords: '429 限流 rate', run: go('/logs', { status: '429', range: '7d' }) },
  { id: 'broken', label: '查看当前熔断中的渠道', group: '常用查询', icon: PhShieldWarning, keywords: 'breaker 熔断 渠道', run: go('/channels') },
  { id: 'theme-light', label: '切换浅色模式', group: '外观', icon: PhSun, keywords: 'theme light 浅色 亮色 主题 外观', run: () => setTheme('light') },
  { id: 'theme-dark', label: '切换深色模式', group: '外观', icon: PhMoon, keywords: 'theme dark 深色 暗黑 主题 外观', run: () => setTheme('dark') },
  { id: 'theme-system', label: '跟随系统外观', group: '外观', icon: PhDesktop, keywords: 'theme system auto 系统 自动 主题 外观', run: () => setTheme('system') },
]

const isActiveTheme = (id: string) =>
  (id === 'theme-light' && themePreference.value === 'light')
  || (id === 'theme-dark' && themePreference.value === 'dark')
  || (id === 'theme-system' && themePreference.value === 'system')

const commands = computed<Command[]>(() => {
  const q = query.value.trim()
  const list: Command[] = []
  if (UUID.test(q)) {
    list.push({ id: 'trace', label: `打开 Trace ${q.slice(0, 8)}…`, group: 'Trace', icon: PhMagnifyingGlass, keywords: '',
      run: go('/logs', { traceId: q }) })
  }
  const needle = q.toLowerCase()
  return [...list, ...base.filter((c) => !needle || c.label.toLowerCase().includes(needle) || c.keywords.includes(needle))]
})

watch(query, () => { active.value = 0 })
watch(open, async (v) => {
  if (!v) return
  query.value = ''
  active.value = 0
  await nextTick()
  input.value?.focus()
})

function run(c: Command | undefined) {
  if (!c) return
  open.value = false
  c.run()
}

function onInputKey(e: KeyboardEvent) {
  const n = commands.value.length
  if (e.key === 'ArrowDown') { e.preventDefault(); active.value = (active.value + 1) % Math.max(n, 1) }
  if (e.key === 'ArrowUp') { e.preventDefault(); active.value = (active.value - 1 + n) % Math.max(n, 1) }
  if (e.key === 'Enter') { e.preventDefault(); run(commands.value[active.value]) }
  if (e.key === 'Escape') open.value = false
}

function onGlobalKey(e: KeyboardEvent) {
  if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') {
    e.preventDefault()
    open.value = !open.value
  }
}
onMounted(() => window.addEventListener('keydown', onGlobalKey))
onBeforeUnmount(() => window.removeEventListener('keydown', onGlobalKey))

const groupStart = (i: number) => i === 0 || commands.value[i - 1].group !== commands.value[i].group
</script>

<template>
  <Teleport to="body">
    <transition name="palette">
      <div v-if="open" class="palette-overlay" @mousedown.self="open = false">
        <div class="palette" role="dialog" aria-label="命令面板">
          <div class="search">
            <PhMagnifyingGlass :size="18" />
            <input ref="input" v-model="query" placeholder="搜索页面、操作，或粘贴 Trace ID" aria-label="命令"
              @keydown="onInputKey" />
            <kbd>Esc</kbd>
          </div>
          <ul class="list" role="listbox">
            <template v-for="(c, i) in commands" :key="c.id">
              <li v-if="groupStart(i)" class="group">{{ c.group }}</li>
              <li role="option" :aria-selected="i === active" class="item" :class="{ active: i === active }"
                @mouseenter="active = i" @click="run(c)">
                <component :is="c.icon" :size="17" />
                <span>{{ c.label }}</span>
                <span v-if="c.id === 'broken' && gateway.brokenChannels" class="count num">{{ gateway.brokenChannels }} 个</span>
                <span v-if="i === active" class="go">跳转<kbd>↵</kbd></span>
                <span v-else-if="isActiveTheme(c.id)" class="hint">当前</span>
                <span v-else-if="c.hint" class="hint mono">{{ c.hint }}</span>
              </li>
            </template>
            <li v-if="!commands.length" class="empty">没有匹配的命令</li>
          </ul>
          <footer>
            <kbd>↑</kbd><kbd>↓</kbd>导航<kbd>↵</kbd>执行<kbd>Esc</kbd>关闭
            <span class="tip">粘贴 UUID 自动识别为 Trace ID</span>
          </footer>
        </div>
      </div>
    </transition>
  </Teleport>
</template>

<style scoped>
.palette-overlay {
  position: fixed;
  inset: 0;
  z-index: 3000;
  display: flex;
  justify-content: center;
  align-items: flex-start;
  padding-top: 10vh;
  background: var(--backdrop-scrim);
}
.palette {
  width: min(580px, calc(100vw - 32px));
  max-height: 72vh;
  border-radius: var(--r-modal);
  background: var(--surface-overlay);
  border: 1px solid var(--border-default);
  box-shadow: var(--shadow-overlay);
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.search {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 14px 18px;
  border-bottom: 1px solid var(--border-subtle);
  color: var(--text-tertiary);
}
.search input {
  flex: 1;
  border: 0;
  outline: 0;
  background: none;
  font-family: inherit;
  font-size: 14px;
  color: var(--text-primary);
}
.search input::placeholder { color: var(--text-tertiary); }
.list { list-style: none; margin: 0; padding: 6px 8px; overflow: auto; }
.group {
  font-size: 12px;
  font-weight: 500;
  color: var(--text-tertiary);
  padding: 10px 10px 4px;
}
.item {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 9px 12px;
  border-radius: var(--r-md);
  cursor: pointer;
  font-size: 14px;
  font-weight: 400;
  color: var(--text-secondary);
  transition: background-color 80ms var(--ease-standard), color 80ms var(--ease-standard);
}
.item svg { color: var(--text-tertiary); }
.item.active {
  background: var(--surface-recessed);
  color: var(--text-primary);
  font-weight: 600;
}
.item.active svg { color: var(--text-primary); }
.hint { margin-left: auto; font-size: 12px; font-weight: 400; color: var(--text-tertiary); }
.go {
  margin-left: auto;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  font-weight: 500;
  color: var(--text-secondary);
}
.count {
  margin-left: auto;
  font-size: 11px;
  font-weight: 500;
  padding: 2px 7px;
  border-radius: var(--r-sm);
  color: var(--warn-text);
  background: var(--warn-bg);
}
.count + .go, .count + .hint { margin-left: 8px; }
.empty { padding: 20px; text-align: center; color: var(--text-tertiary); font-size: 13px; }
footer {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 10px 16px;
  border-top: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  font-size: 12px;
  color: var(--text-tertiary);
}
footer kbd + kbd { margin-left: -2px; }
footer kbd:not(:first-child):not(kbd + kbd) { margin-left: 10px; }
.tip { margin-left: auto; }
.palette-enter-active {
  transition: opacity 180ms var(--ease-enter);
}
.palette-leave-active {
  transition: opacity 120ms var(--ease-exit);
}
.palette-enter-active .palette {
  transition: opacity 180ms var(--ease-enter), transform 180ms var(--ease-enter);
}
.palette-leave-active .palette {
  transition: opacity 120ms var(--ease-exit), transform 120ms var(--ease-exit);
}
.palette-enter-from {
  opacity: 0;
}
.palette-enter-from .palette {
  opacity: 0;
  transform: translate3d(0, -10px, 0) scale(0.97);
}
.palette-leave-to {
  opacity: 0;
}
.palette-leave-to .palette {
  opacity: 0;
  transform: scale(0.98);
}
</style>
