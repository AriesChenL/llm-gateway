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

/** 应用主题到 html.dark；手动切换时加 1 帧无过渡保护类，避免多块玻璃面板异步闪烁。 */
function apply(disableTransition = false) {
  const dark = resolveDark(themePreference.value)
  const root = document.documentElement
  if (disableTransition) {
    root.classList.add('theme-switching')
    isDark.value = dark
    root.classList.toggle('dark', dark)
    void root.offsetWidth
    requestAnimationFrame(() => root.classList.remove('theme-switching'))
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
  setTheme(isDark.value ? 'light' : 'dark')
}

apply(false)
media.addEventListener('change', () => {
  if (themePreference.value === 'system') apply(true)
})
