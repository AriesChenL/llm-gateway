<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch, type Component } from 'vue'
import { useRouter } from 'vue-router'
import {
  PhPlus,
  PhMagnifyingGlass,
  PhFunnel,
  PhShieldWarning,
  PhSun,
  PhMoon,
  PhSidebarSimple,
  PhDesktop,
} from '@phosphor-icons/vue'
import { NAV_GROUPS } from '../constants/navigation'
import { gateway } from '../health'
import { setTheme, themePreference } from '../theme'

/** 全局命令面板（⌘K / Ctrl+K）：跳转页面、快速新建、按 Trace ID 打开。 */
interface Command { id: string; label: string; group: string; icon: Component; keywords: string; run: () => void; hint?: string }

const emit = defineEmits<{ toggleSidebar: [] }>()
const open = defineModel<boolean>({ default: false })
const router = useRouter()
const query = ref('')
const active = ref(0)
const input = ref<HTMLInputElement>()
const list = ref<HTMLElement | null>(null)

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i
const go = (path: string, q: Record<string, string> = {}) => () => router.push({ path, query: q })

const navCommands: Command[] = NAV_GROUPS.flatMap((group) =>
  group.items.map((item) => ({
    id: item.id,
    label: item.label,
    group: '跳转',
    icon: item.icon,
    keywords: item.keywords,
    run: go(item.path),
    hint: item.path,
  })),
)

const base: Command[] = [
  ...navCommands,
  { id: 'new-channel', label: '新建渠道', group: '新建', icon: PhPlus, keywords: 'new channel 新建 渠道', run: go('/channels', { action: 'new' }) },
  { id: 'new-key', label: '新建 API Key', group: '新建', icon: PhPlus, keywords: 'new key 新建 密钥', run: go('/keys', { action: 'new' }) },
  { id: 'new-user', label: '新建用户', group: '新建', icon: PhPlus, keywords: 'new user 新建 用户', run: go('/users', { action: 'new' }) },
  { id: 'new-breaker-rule', label: '新建熔断规则', group: '新建', icon: PhPlus, keywords: 'new breaker rule 新建 熔断 规则', run: go('/breaker', { action: 'new' }) },
  { id: 'new-model', label: '新建模型', group: '新建', icon: PhPlus, keywords: 'new price model alias 新建 价格 模型 别名', run: go('/models', { action: 'new' }) },
  { id: 'errors', label: '近 24 小时失败请求（非 200）', group: '常用查询', icon: PhFunnel, keywords: 'error 失败 报错', run: go('/logs', { status: 'error' }) },
  { id: 'limited', label: '被限流的请求', group: '常用查询', icon: PhFunnel, keywords: '429 限流 rate', run: go('/logs', { status: '429', range: '7d' }) },
  { id: 'broken', label: '查看当前熔断中的渠道', group: '常用查询', icon: PhShieldWarning, keywords: 'breaker 熔断 渠道', run: go('/channels', { state: 'broken' }) },
  { id: 'sidebar', label: '收起或展开侧边栏', group: '外观', icon: PhSidebarSimple, keywords: 'sidebar 侧边栏 折叠 收起 展开', run: () => emit('toggleSidebar') },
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
  const found: Command[] = []
  if (UUID.test(q)) {
    found.push({ id: 'trace', label: `打开 Trace ${q.slice(0, 8)}…`, group: 'Trace', icon: PhMagnifyingGlass, keywords: '',
      run: go('/logs', { traceId: q }) })
  }
  const needle = q.toLowerCase()
  return [...found, ...base.filter((c) => !needle || c.label.toLowerCase().includes(needle) || c.keywords.toLowerCase().includes(needle))]
})

watch(query, () => { active.value = 0 })
// 用方向键选到可见区以外时跟着滚
watch(active, () => nextTick(() => list.value?.querySelector('.item.active')?.scrollIntoView?.({ block: 'nearest' })))
let opener: Element | null = null
watch(open, async (v) => {
  if (!v) {
    if (opener instanceof HTMLElement) opener.focus()
    return
  }
  opener = document.activeElement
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
  // 中文输入法选字时的回车不是执行命令
  if (e.isComposing || e.keyCode === 229) return
  const n = commands.value.length
  if (e.key === 'ArrowDown') { e.preventDefault(); active.value = (active.value + 1) % Math.max(n, 1) }
  if (e.key === 'ArrowUp') { e.preventDefault(); active.value = (active.value - 1 + n) % Math.max(n, 1) }
  if (e.key === 'Enter') { e.preventDefault(); run(commands.value[active.value]) }
}

const IS_MAC = /Mac|iPhone|iPad/.test(navigator.platform)
/** 有弹窗或抽屉开着时不打开面板，免得把没保存的内容盖住 */
const hasModal = () => [...document.querySelectorAll<HTMLElement>('.el-overlay')].some((el) => el.offsetParent !== null || getComputedStyle(el).display !== 'none')

function onGlobalKey(e: KeyboardEvent) {
  if ((IS_MAC ? e.metaKey : e.ctrlKey) && e.key.toLowerCase() === 'k') {
    e.preventDefault()
    if (open.value || !hasModal()) open.value = !open.value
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
        <div class="palette" role="dialog" aria-modal="true" aria-label="搜索" @keydown.esc="open = false" @keydown.tab.prevent>
          <div class="search">
            <PhMagnifyingGlass :size="18" />
            <input ref="input" v-model="query" placeholder="搜索页面、操作，或粘贴 Trace ID" aria-label="搜索页面、操作或 Trace ID"
              role="combobox" aria-expanded="true" aria-controls="palette-list" :aria-activedescendant="commands[active] && `cmd-${commands[active].id}`"
              @keydown="onInputKey" />
            <kbd>Esc</kbd>
          </div>
          <ul id="palette-list" ref="list" class="list" role="listbox">
            <template v-for="(c, i) in commands" :key="c.id">
              <li v-if="groupStart(i)" class="group">{{ c.group }}</li>
              <li :id="`cmd-${c.id}`" role="option" :aria-selected="i === active" class="item" :class="{ active: i === active }"
                @mouseenter="active = i" @click="run(c)">
                <component :is="c.icon" :size="18" />
                <span>{{ c.label }}</span>
                <span v-if="c.id === 'broken' && gateway.brokenChannels" class="count num">{{ gateway.brokenChannels }} 个</span>
                <span v-if="i === active" class="go"><kbd>↵</kbd></span>
                <span v-else-if="isActiveTheme(c.id)" class="hint">当前</span>
                <span v-else-if="c.hint" class="hint mono">{{ c.hint }}</span>
              </li>
            </template>
            <li v-if="!commands.length" class="empty">没有匹配的结果</li>
          </ul>
          <footer>
            <span><kbd>↑</kbd><kbd>↓</kbd>选择</span><span><kbd>↵</kbd>打开</span><span><kbd>Esc</kbd>关闭</span>
            <span class="tip">粘贴 Trace ID 可直接打开</span>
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
.search svg { flex: none; }
.item svg { flex: none; color: var(--text-tertiary); }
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
  font-size: 12px;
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
  gap: 14px;
  padding: 10px 16px;
  border-top: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  font-size: 12px;
  color: var(--text-tertiary);
}
footer > span { display: inline-flex; align-items: center; gap: 4px; white-space: nowrap; }
@media (max-width: 767px) { footer .tip { display: none; } }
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
