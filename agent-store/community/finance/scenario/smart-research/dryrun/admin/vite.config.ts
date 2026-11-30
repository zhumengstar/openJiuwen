import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import path from 'node:path';

// 契约 C16：前端管理后台。开发期 dev server 代理到 lead-agent(8080)。
// 演示走 SSH 隧道时，远端 8080 转发到本地 8080，故 proxy 指向 localhost:8080。
export default defineConfig({
  plugins: [react()],
  resolve: {
    alias: { '@': path.resolve(__dirname, 'src') },
  },
  server: {
    host: '0.0.0.0',
    port: 5173,
    proxy: {
      // lead-agent 统一网关 + 管理后端 API
      '/api': { target: 'http://localhost:8080', changeOrigin: true },
      '/registry': { target: 'http://localhost:8080', changeOrigin: true },
      '/admin': { target: 'http://localhost:8080', changeOrigin: true },
    },
  },
});
