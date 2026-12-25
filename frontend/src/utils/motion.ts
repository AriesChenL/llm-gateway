/** 系统开启「减少动态效果」时，脚本触发的滚动和图表动画也要停用（CSS 管不到它们）。 */
export const prefersReducedMotion = () => window.matchMedia('(prefers-reduced-motion: reduce)').matches

export const scrollBehavior = (): ScrollBehavior => (prefersReducedMotion() ? 'auto' : 'smooth')
