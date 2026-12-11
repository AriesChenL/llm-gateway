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

createApp(App).use(router).use(ElementPlus, { locale: zhCn }).mount('#app')

// ElMessageBox 取消时会以 'cancel'/'close' reject；api() 的错误已经弹过提示，这里都不再报未处理异常
window.addEventListener('unhandledrejection', (e) => {
  if (e.reason === 'cancel' || e.reason === 'close' || e.reason instanceof Error) e.preventDefault()
})
