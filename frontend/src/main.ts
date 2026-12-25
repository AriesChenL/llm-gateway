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
import { ApiError, reportError } from './api'

const app = createApp(App).use(router).use(ElementPlus, { locale: zhCn })

// 没有被页面处理的接口错误统一在这里弹出，保证失败不会悄无声息
app.config.errorHandler = (e) => {
  reportError(e)
  if (e instanceof ApiError || e === 'cancel' || e === 'close') return
  console.error(e)
}

// 等待首个路由（含鉴权守卫与重定向）解析就绪后再挂载，避免首帧闪现空壳与空标题
void router.isReady().then(() => {
  app.mount('#app')
})

// ElMessageBox 取消时会以 'cancel'/'close' reject，不算异常
window.addEventListener('unhandledrejection', (e) => {
  reportError(e.reason)
  if (e.reason === 'cancel' || e.reason === 'close' || e.reason instanceof ApiError) e.preventDefault()
})
