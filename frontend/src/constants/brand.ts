/**
 * LLM Gateway 全站品牌标识与浏览器标签页标题单一事实来源。
 * 供 App.vue、LoginView.vue、router.ts 统一引用，避免品牌主名与副称各处分裂。
 */

export const APP_NAME = 'LLM Gateway'
export const APP_SUBTITLE = '控制台'
export const APP_FULL_TITLE = `${APP_NAME} ${APP_SUBTITLE}`

/** 根据路由 meta.title 生成浏览器标签页标题；缺省时回退到完整品牌标题。 */
export function formatPageTitle(title?: string): string {
  const clean = title?.trim()
  return clean ? `${clean} · ${APP_NAME}` : APP_FULL_TITLE
}
