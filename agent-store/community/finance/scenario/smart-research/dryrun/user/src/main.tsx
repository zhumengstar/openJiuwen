// pdfjs-dist 6.2 依赖 TC39 stage-3 的 Map.prototype.getOrInsertComputed / Math.sumPrecise（2025 才进
// V8 ~Chrome133/Node24）。主库 pdf.mjs 在主线程调这两个：getOrInsertComputed 用于 OCG 配置缓存
// (渲染含图层的 PDF)，sumPrecise 用于字体 metric 精确求和。旧浏览器缺这俩 → "is not a function"。
// 仅在缺失时打补丁，零回归。worker 是独立 global，需在 PDFViewer.tsx 里单独给 worker 源码拼前缀补。
if (typeof (Math as any).sumPrecise !== 'function') {
  (Math as any).sumPrecise = function (arr: number[]): number {
    let s = 0;
    for (let i = 0; i < arr.length; i++) s += arr[i];
    return s;
  };
}
if (typeof (Map.prototype as any).getOrInsertComputed !== 'function') {
  (Map.prototype as any).getOrInsertComputed = function <K, V>(this: Map<K, V>, key: K, factory: () => V): V {
    if (this.has(key)) return this.get(key) as V;
    const value = factory();
    this.set(key, value);
    return value;
  };
}

import React from 'react';
import ReactDOM from 'react-dom/client';
import { HashRouter } from 'react-router-dom';
import { ConfigProvider } from 'antd';
import zhCN from 'antd/locale/zh_CN';
import dayjs from 'dayjs';
import 'dayjs/locale/zh-cn';
import App from './App';
import { fetchPlatformCaps } from './services/platformCaps';
import './index.css';

dayjs.locale('zh-cn');

// 账9 单源下发：启动即拉平台契约常量（fire-and-forget，静默失败=前端镜像兜底值）
fetchPlatformCaps();

ReactDOM.createRoot(document.getElementById('root')!).render(
  <React.StrictMode>
    <ConfigProvider
      locale={zhCN}
      theme={{
        token: {
          // FRC UI 优化 2026-10-08：与 design-tokens.ts SEM 同源
          colorPrimary: '#176B75',
          colorSuccess: '#2F7D4F',
          colorWarning: '#8A5A08',
          colorError: '#B42318',
          colorText: '#202A30',
          colorTextSecondary: '#59636A',
          colorBorder: '#DFE4E1',
          borderRadius: 8,
        },
      }}
    >
      <HashRouter>
        <App />
      </HashRouter>
    </ConfigProvider>
  </React.StrictMode>,
);
