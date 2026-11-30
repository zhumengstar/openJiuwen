import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { execSync } from 'node:child_process'

// R05 §5：应用构建身份（git 短 sha + 构建日期），注入前端供顶栏显示；
// 无 git 环境时降级为 dev，不阻塞构建
function buildVersion() {
  let sha = 'dev'
  try {
    sha = execSync('git rev-parse --short HEAD', { stdio: ['ignore', 'pipe', 'ignore'] }).toString().trim()
  } catch { /* 非 git 检出 */ }
  return `${sha} / ${new Date().toISOString().slice(0, 10)}`
}

// FEAT-05 F1：5180 strictPort，/api 代理 8010
export default defineConfig({
  plugins: [vue()],
  define: { __BUILD_VERSION__: JSON.stringify(buildVersion()) },
  server: {
    port: 5180,
    strictPort: true,
    proxy: {
      '/api': {
        target: process.env.VITE_API_TARGET || 'http://127.0.0.1:8010',
        changeOrigin: true,
      },
    },
  },
})
