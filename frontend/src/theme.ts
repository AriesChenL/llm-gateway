import { ref } from 'vue'

/** 用户外观偏好：浅色、深色或跟随系统。 */
export type ThemePreference = 'light' | 'dark' | 'system'

const STORAGE_KEY = 'llmgw-theme'
const media = window.matchMedia('(prefers-color-scheme: dark)')

function readSaved(): ThemePreference {
  try {
    const v = localStorage.getItem(STORAGE_KEY)
    if (v === 'light' || v === 'dark') return v
  } catch {
    // 隐私模式或禁用存储时回退到跟随系统
  }
  return 'system'
}

const resolveDark = (pref: ThemePreference) => (pref === 'system' ? media.matches : pref === 'dark')

export const themePreference = ref<ThemePreference>(readSaved())
export const isDark = ref<boolean>(resolveDark(themePreference.value))

let transitionTimer: ReturnType<typeof setTimeout> | undefined

/** 应用主题到 html.dark；切换时短时挂载 .theme-transition（220ms 后移除）实现宏观表层柔切。 */
function apply(animate = false) {
  const dark = resolveDark(themePreference.value)
  const root = document.documentElement
  if (animate) {
    if (transitionTimer !== undefined) clearTimeout(transitionTimer)
    root.classList.add('theme-transition')
    isDark.value = dark
    root.classList.toggle('dark', dark)
    transitionTimer = setTimeout(() => {
      root.classList.remove('theme-transition')
      transitionTimer = undefined
    }, 220)
    return
  }
  isDark.value = dark
  root.classList.toggle('dark', dark)
}

export function setTheme(mode: ThemePreference) {
  themePreference.value = mode
  try {
    if (mode === 'system') localStorage.removeItem(STORAGE_KEY)
    else localStorage.setItem(STORAGE_KEY, mode)
  } catch {
    // 忽略存储异常，仍切换内存与 DOM 主题
  }
  apply(true)
}

export function toggleTheme() {
  const next = isDark.value ? 'light' : 'dark'
  // 切到和系统一致时恢复跟随系统，之后系统日夜切换仍会生效
  setTheme((next === 'dark') === media.matches ? 'system' : next)
}

apply(false)
media.addEventListener('change', () => {
  if (themePreference.value === 'system') apply(true)
})
