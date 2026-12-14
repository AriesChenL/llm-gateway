import { createApp } from 'vue'
import ElementPlus from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/dist/index.css'
import 'element-plus/theme-chalk/dark/css-vars.css'
import '@fontsource-variable/geist'
import '@fontsource-variable/geist-mono'
import './styles/theme.css'
import './theme'
import App from './App.vue'
import router from './router'

const app = createApp(App).use(router).use(ElementPlus, { locale: zhCn })

// 等待首个路由（含鉴权守卫与重定向）解析就绪后再挂载，避免首帧闪现空壳与空标题
void router.isReady().then(() => {
  app.mount('#app')
})

// ElMessageBox 取消时会以 'cancel'/'close' reject；api() 的错误已经弹过提示，这里都不再报未处理异常
window.addEventListener('unhandledrejection', (e) => {
  if (e.reason === 'cancel' || e.reason === 'close' || e.reason instanceof Error) e.preventDefault()
})
