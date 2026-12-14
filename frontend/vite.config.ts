import path from 'node:path'
import vue from '@vitejs/plugin-vue'
import type { Plugin } from 'vite'
import { defineConfig } from 'vitest/config'

const PHOSPHOR_DIR = path.resolve(import.meta.dirname, 'node_modules/@phosphor-icons/vue/dist/icons')
const PHOSPHOR_IMPORT = /import\s*\{([^}]+)}\s*from\s*['"]@phosphor-icons\/vue['"]/g

/**
 * 将 `@phosphor-icons/vue` 的具名导入改写为按单图标文件导入，
 * 避免开发模式下 Vite 预构建整套 1500+ 图标（7MB+ JS），大幅加快刷新速度。
 */
function phosphorTreeShake(): Plugin {
  return {
    name: 'phosphor-icon-direct-import',
    enforce: 'pre',
    transform(code, id) {
      if (id.includes('node_modules') || !code.includes('@phosphor-icons/vue')) return null
      let changed = false
      const transformed = code.replace(PHOSPHOR_IMPORT, (_, specifiers: string) => {
        const lines = specifiers
          .split(',')
          .map((s) => s.trim())
          .filter(Boolean)
          .map((spec) => {
            const [raw, alias] = spec.split(/\s+as\s+/)
            const name = raw.trim()
            const local = (alias ?? name).trim()
            const file = path.join(PHOSPHOR_DIR, `${name}.vue.mjs`).replaceAll('\\', '/')
            return `import ${local} from '${file}'`
          })
        if (!lines.length) return _
        changed = true
        return lines.join('\n')
      })
      return changed ? { code: transformed, map: null } : null
    },
  }
}

export default defineConfig({
  plugins: [phosphorTreeShake(), vue()],
  optimizeDeps: {
    exclude: ['@phosphor-icons/vue'],
    include: [
      'echarts/core',
      'echarts/renderers',
      'echarts/charts',
      'echarts/components',
      'vue-echarts',
    ],
  },
  server: {
    proxy: { '/admin': process.env.GATEWAY_URL ?? 'http://localhost:8080' },
  },
  test: {
    environment: 'jsdom',
    include: ['src/**/*.spec.ts'],
    clearMocks: true,
    restoreMocks: true,
  },
})
