import vue from '@vitejs/plugin-vue'
import { defineConfig } from 'vite'

export default defineConfig({
  plugins: [vue()],
  server: {
    proxy: { '/admin': process.env.GATEWAY_URL ?? 'http://localhost:8080' },
  },
})
