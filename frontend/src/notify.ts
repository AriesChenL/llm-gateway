import { ElMessageBox, ElNotification } from 'element-plus'

/** 操作反馈：右上角玻璃胶囊，成功 3 秒、失败 5 秒自动消失，都可以手动关闭。 */
function show(type: 'success' | 'error' | 'warning', message: string) {
  ElNotification({
    message, type, position: 'top-right', offset: 148, // 让出顶栏与页头右上角的操作按钮
    showClose: true,
    duration: type === 'success' ? 3000 : 5000, customClass: `toast-${type}`,
  })
}

export const toast = {
  success: (message: string) => show('success', message),
  error: (message: string) => show('error', message),
  warning: (message: string) => show('warning', message),
}

/** 危险操作确认：标题写明对象，正文写影响范围；默认聚焦「取消」，防止误按回车。 */
export function confirmDanger(title: string, message: string, confirmText = '确认删除') {
  return ElMessageBox.confirm(message, title, {
    type: 'error', customClass: 'danger', confirmButtonText: confirmText, cancelButtonText: '取消',
    confirmButtonClass: 'el-button--danger', autofocus: false,
  })
}
