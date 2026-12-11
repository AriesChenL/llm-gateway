<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch, type Component } from 'vue'
import { useRouter } from 'vue-router'
import {
  PhChartLineUp, PhListMagnifyingGlass, PhPlugs, PhCurrencyDollar, PhUsers, PhKey, PhPlus, PhMagnifyingGlass,
} from '@phosphor-icons/vue'

/** 全局命令面板（⌘K / Ctrl+K）：跳转页面、快速新建、按 Trace ID 打开。 */
interface Command { id: string; label: string; group: string; icon: Component; keywords: string; run: () => void }

const open = defineModel<boolean>({ default: false })
const router = useRouter()
const query = ref('')
const active = ref(0)
const input = ref<HTMLInputElement>()

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i
const go = (path: string, q: Record<string, string> = {}) => () => router.push({ path, query: q })

const base: Command[] = [
  { id: 'stats', label: '监控统计', group: '跳转', icon: PhChartLineUp, keywords: 'stats dashboard 看板 监控', run: go('/stats') },
  { id: 'logs', label: '请求 Trace', group: '跳转', icon: PhListMagnifyingGlass, keywords: 'logs trace 日志 请求', run: go('/logs') },
  { id: 'channels', label: '渠道', group: '跳转', icon: PhPlugs, keywords: 'channels 渠道 上游', run: go('/channels') },
  { id: 'models', label: '模型', group: '跳转', icon: PhCurrencyDollar, keywords: 'models price alias 价格 模型 别名 目录', run: go('/models') },
  { id: 'keys', label: 'API Key', group: '跳转', icon: PhKey, keywords: 'keys api key 密钥', run: go('/keys') },
  { id: 'users', label: '用户', group: '跳转', icon: PhUsers, keywords: 'users 用户 充值', run: go('/users') },
  { id: 'new-channel', label: '新增渠道', group: '新建', icon: PhPlus, keywords: 'new channel 新建 渠道', run: go('/channels', { action: 'new' }) },
  { id: 'new-key', label: '新建密钥', group: '新建', icon: PhPlus, keywords: 'new key 新建 密钥', run: go('/keys', { action: 'new' }) },
  { id: 'new-user', label: '新增用户', group: '新建', icon: PhPlus, keywords: 'new user 新建 用户', run: go('/users', { action: 'new' }) },
  { id: 'new-model', label: '新增模型', group: '新建', icon: PhPlus, keywords: 'new price model alias 新建 价格 模型 别名', run: go('/models', { action: 'new' }) },
  { id: 'errors', label: '最近 24 小时的失败请求', group: '常用查询', icon: PhListMagnifyingGlass, keywords: 'error 失败 报错', run: go('/logs', { status: 'error' }) },
  { id: 'limited', label: '被限流的请求', group: '常用查询', icon: PhListMagnifyingGlass, keywords: '429 限流 rate', run: go('/logs', { status: '429', range: '7d' }) },
]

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
        <div class="palette glass" role="dialog" aria-label="命令面板">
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
                <kbd v-if="i === active">↵</kbd>
              </li>
            </template>
            <li v-if="!commands.length" class="empty">没有匹配的命令</li>
          </ul>
        </div>
      </div>
    </transition>
  </Teleport>
</template>

<style scoped>
.palette-overlay {
  position: fixed; inset: 0; z-index: 3000; display: flex; justify-content: center; align-items: flex-start; padding-top: 14vh;
  background: var(--overlay); -webkit-backdrop-filter: blur(6px); backdrop-filter: blur(6px);
}
.palette { width: min(560px, calc(100vw - 32px)); max-height: 60vh; border-radius: 20px; display: flex; flex-direction: column; overflow: hidden;
  background: var(--glass-bg-strong); }
.search { display: flex; align-items: center; gap: 10px; padding: 14px 16px; border-bottom: 1px solid var(--glass-hairline); color: var(--ink-3); }
.search input { flex: 1; border: 0; outline: 0; background: none; font: inherit; font-size: 15px; color: var(--ink); }
.list { list-style: none; margin: 0; padding: 6px; overflow: auto; }
.group { font-size: 11.5px; color: var(--ink-3); padding: 10px 10px 4px; }
.item { display: flex; align-items: center; gap: 10px; padding: 9px 10px; border-radius: 10px; cursor: pointer; font-size: 14px; color: var(--ink-2); }
.item.active { background: color-mix(in srgb, var(--accent) 12%, transparent); color: var(--ink); }
.item kbd { margin-left: auto; }
.empty { padding: 18px; text-align: center; color: var(--ink-3); font-size: 13px; }
kbd { font-family: var(--font-mono); font-size: 11px; padding: 2px 6px; border-radius: 6px; color: var(--ink-3);
  border: 1px solid var(--glass-hairline); background: color-mix(in srgb, var(--ink) 4%, transparent); }
.palette-enter-active, .palette-leave-active { transition: opacity 0.18s ease; }
.palette-enter-active .palette, .palette-leave-active .palette { transition: transform 0.25s var(--ease-spring); }
.palette-enter-from, .palette-leave-to { opacity: 0; }
.palette-enter-from .palette { transform: translateY(-8px) scale(0.98); }
</style>
