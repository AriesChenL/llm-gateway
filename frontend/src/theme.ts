import { ref } from 'vue'

/** 跟随系统浅色 / 深色：给 html 加减 dark 类，Element Plus 的深色变量和 theme.css 都认这个类。图表读 isDark。 */
const media = window.matchMedia('(prefers-color-scheme: dark)')

export const isDark = ref(media.matches)

function apply() {
  isDark.value = media.matches
  document.documentElement.classList.toggle('dark', media.matches)
}

apply()
media.addEventListener('change', apply)
