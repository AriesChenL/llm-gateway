// 首屏渲染前同步主题，避免闪白；单独成文件是为了让 CSP 禁止一切内联脚本
(() => {
  try {
    const saved = localStorage.getItem('llmgw-theme')
    const dark = saved === 'dark' || (saved !== 'light' && window.matchMedia('(prefers-color-scheme: dark)').matches)
    const root = document.documentElement
    root.classList.toggle('dark', dark)
    if (localStorage.getItem('llmgw-sidebar-collapsed') === '1') {
      root.classList.add('sidebar-collapsed')
    }
  } catch {}
})()
