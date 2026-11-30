import { fileURLToPath, URL } from 'node:url'
import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// 支持 /cp/ 子路径；dev 端口 25173；代理到后端 28030
// 28010 落入 Windows 动态排除范围 27927-28026（Hyper-V 保留），改 28030
export default defineConfig({
  base: '/cp/',
  plugins: [vue()],
  resolve: {
    alias: { '@': fileURLToPath(new URL('./src', import.meta.url)) }
  },
  server: {
    port: 25173,
    host: '0.0.0.0',
    proxy: {
      '/api': { target: 'http://127.0.0.1:28030', changeOrigin: true },
      '/auth': { target: 'http://127.0.0.1:28030', changeOrigin: true }
    }
  }
})
