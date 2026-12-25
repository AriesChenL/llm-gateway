import { ElMessageBox, ElNotification } from 'element-plus'

const showing = new Map<string, { close: () => void }>()

/** 操作反馈：成功 3 秒后消失，失败一直留着直到手动关闭或切换页面；同一句话只留一条。 */
function show(type: 'success' | 'error' | 'warning', message: string) {
  showing.get(message)?.close()
  showing.set(message, ElNotification({
    message, type, position: 'bottom-right', offset: 24, // 右下角不会盖住筛选栏和操作按钮
    showClose: true,
    duration: type === 'success' ? 3000 : type === 'warning' ? 6000 : 0, customClass: `toast-${type}`,
    onClose: () => showing.delete(message),
  }))
}

/** 切换页面后，上一页的提示不再有用 */
export const clearToasts = () => [...showing.values()].forEach((t) => t.close())

export const toast = {
  success: (message: string) => show('success', message),
  error: (message: string) => show('error', message),
  warning: (message: string) => show('warning', message),
}

const ask = (title: string, message: string, confirmButtonText: string, cancelButtonText: string, destructive: boolean) =>
  ElMessageBox.confirm(message, title, {
    confirmButtonText, cancelButtonText,
    customClass: destructive ? 'danger' : '',
    confirmButtonClass: destructive ? 'el-button--danger' : '',
    autofocus: false, // 焦点留在对话框本身，按回车不会误触发
  })

/** 撤不回来的操作：标题写明对象，正文写后果，按钮写清楚会做什么。 */
export const confirmDanger = (title: string, message: string, confirmText: string) => ask(title, message, confirmText, '取消', true)

/** 可以改回来、但会立刻产生影响的操作。 */
export const confirmAction = (title: string, message: string, confirmText: string) => ask(title, message, confirmText, '取消', false)

export const confirmDiscard = () => ask('放弃未保存的修改？', '离开后，刚才填写的内容不会保留。', '放弃修改', '继续编辑', true)
