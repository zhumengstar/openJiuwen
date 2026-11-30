import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// https://vite.dev/config/
// 后端地址配置化：本地开发可通过环境变量 VITE_API_BASE 覆盖，默认指向本地 8080。
const apiBase = process.env.VITE_API_BASE || 'http://127.0.0.1:8080'

export default defineConfig({
  plugins: [react()],
  server: {
    proxy: {
      '/api': apiBase,
      '/uploads': apiBase,
    }
  }
})
