import React from 'react';
import ReactDOM from 'react-dom/client';
import { BrowserRouter } from 'react-router-dom';
import { ConfigProvider } from 'antd';
import zhCN from 'antd/locale/zh_CN';
import dayjs from 'dayjs';
import 'dayjs/locale/zh-cn';
import App from './App';
import './index.css';

dayjs.locale('zh-cn');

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
        components: {
          // FRC UI A01/A07：侧栏导航选中态——青绿文字图标 + 浅青绿底
          Menu: {
            itemSelectedBg: '#EDF3F1',
            itemSelectedColor: '#176B75',
          },
        },
      }}
    >
      <BrowserRouter>
        <App />
      </BrowserRouter>
    </ConfigProvider>
  </React.StrictMode>,
);
