// 首屏渲染前同步主题，避免闪白；单独成文件是为了让 CSP 禁止一切内联脚本
(() => {
  try {
    const saved = localStorage.getItem('llmgw-theme')
    const dark = saved === 'dark' || (saved !== 'light' && window.matchMedia('(prefers-color-scheme: dark)').matches)
    const root = document.documentElement
    root.classList.toggle('dark', dark)
    // 手动选过就按用户的；没选过时，中等宽度默认收起，把地方留给表格
    const sidebar = localStorage.getItem('llmgw-sidebar-collapsed')
    if (sidebar === '1' || (sidebar === null && window.matchMedia('(min-width: 768px) and (max-width: 1279px)').matches)) {
      root.classList.add('sidebar-collapsed')
    }
  } catch {}
})()
