import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import path from 'node:path';

// IVR 溯源 API（chunks/source-pdf）上游：env 覆盖，缺省本机兜底（宿主 IP 不入仓，IP 不入仓纪律 2026-10）
const ivrApiTarget = process.env.IVR_API_TARGET ?? 'http://127.0.0.1:8002';

// 用户前端 React 应用。部署到 lead-agent static/user/（访问 /user/）。
// 开发期 dev server 代理 /api 到 lead-agent(8080)。
export default defineConfig({
  plugins: [react()],
  base: '/user/', // 部署子路径：static/user/ → 访问 /user/
  resolve: {
    alias: {
      '@': path.resolve(__dirname, 'src'),
      // 碎片目录(dryrun/<agent>/),被宿主编译加载。@fragments → dryrun/
      '@fragments': path.resolve(__dirname, '..'),
    },
  },
  server: {
    host: '0.0.0.0',
    port: 5174,
    // 碎片在 user/ 的兄弟目录,超出 vite 默认 fs.allow(workspace root=user/),必须放开父目录否则 dev 403、HMR 失效
    fs: { allow: [path.resolve(__dirname, '..')] },
    proxy: {
      // 资产配置方案提取（碎片 SchemeExtractDrawer）：上传/提取/写库直连子 Agent 后端（:18094）。
      // vite 代理按声明顺序首个前缀命中即生效——必须排在 /api 通配之前。
      // 生产由 nginx 同规则路由到子 Agent 坑位。
      '/api/documents': { target: 'http://localhost:18094', changeOrigin: true },
      '/api/extract': { target: 'http://localhost:18094', changeOrigin: true },
      '/api/schemes': { target: 'http://localhost:18094', changeOrigin: true },
      '/api/rules': { target: 'http://localhost:18094', changeOrigin: true }, // 方案库读/改/删（抽屉编辑）
      '/api': { target: 'http://localhost:8080', changeOrigin: true },
      // 精要报告溯源：chunk 查询 + PDF 同源代理走 prospectus-summary 后端（:8000）
      // 生产由 nginx /api/ → :8000 路由，dev 需单独指向本地 prospectus 后端
      '/api/v1/chunks': { target: 'http://localhost:8000', changeOrigin: true },
      '/api/v1/documents': { target: 'http://localhost:8000', changeOrigin: true },
      // 投价报告溯源（Bug H 第二层）：cid 端点 + source-pdf 走 IVR OJW 宿主（:8002，env IVR_API_TARGET），
      // 更具体前缀覆盖上方 /api → :8080 通配。生产由 nginx 同样路由到 :8002。
      '/api/investment-value-report/chunks': { target: ivrApiTarget, changeOrigin: true },
      '/api/investment-value-report/tasks': { target: ivrApiTarget, changeOrigin: true },
    },
  },
  build: {
    outDir: 'dist',
  },
});
