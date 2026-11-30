import { useState } from 'react';
import { Routes, Route, useNavigate, useLocation } from 'react-router-dom';
import { ProLayout } from '@ant-design/pro-components';
import { Button } from 'antd';
import {
  EyeOutlined, RobotOutlined, SettingOutlined,
  LogoutOutlined, BuildOutlined,
} from '@ant-design/icons';
import { injectDesignTokens } from './design-tokens';
import ErrorBoundary from './components/ErrorBoundary';
import RequireAuth from './components/RequireAuth';
import { logout } from './services/auth';

import Overview from './pages/Overview';
import AgentBuilder from './pages/agentBuilder';
import AgentBuilderHub from './pages/AgentBuilderHub';
import SessionList from './pages/SessionList';
import SystemSettings from './pages/SystemSettings';

injectDesignTokens();

/** admin 登录页已废弃 → 统一用 user 端登录页。直接访问 /login 整页跳转过去。 */
function RedirectToUserLogin() {
  if (typeof window !== 'undefined') window.location.href = '/user/#/login';
  return null;
}

// 自定义标题组件
const TitleWithSubtitle = () => (
  <div style={{ display: 'flex', flexDirection: 'column', lineHeight: 1.3 }}>
    <div style={{ fontSize: 18, fontWeight: 600 }}>金融研调报告工具 · 管理后台</div>
    <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginTop: 2 }}>系统管理员 · Powered by openJiuwen</div>
  </div>
);

const MENU = [
  { path: '/overview', name: '概览', icon: <EyeOutlined /> },
  { path: '/agents', name: '智能体创建', icon: <RobotOutlined /> },
  { path: '/agent-builder', name: '资源管理', icon: <BuildOutlined /> },
  { path: '/settings', name: '系统设置', icon: <SettingOutlined /> },
];

/** 受保护的管理后台布局（ProLayout + 路由），RequireAuth 包裹。 */
function AdminLayout() {
  const nav = useNavigate();
  const loc = useLocation();
  const [collapsed, setCollapsed] = useState(false);

  return (
    <ProLayout
      title={false}
      logo={false}
      layout="mix"
      collapsed={collapsed}
      onCollapse={setCollapsed}
      location={{ pathname: loc.pathname }}
      menu={{ request: async () => MENU }}
      menuItemRender={(item, dom) => (
        <div onClick={() => item.path && nav(item.path)}>{dom}</div>
      )}
      fixSiderbar
      fixedHeader
      contentStyle={{ padding: 24, background: 'var(--sem-bg-page)' }}
      headerContentRender={() => (
        <div style={{ display: 'flex', alignItems: 'center', height: '100%', justifyContent: 'space-between', width: '100%' }}>
          <TitleWithSubtitle />
          {/* FRC UI A01/A07/A08：右上姓名文字移除，保留退出按钮（主题入口本期暂缓） */}
          <Button type="text" icon={<LogoutOutlined />} onClick={logout} title="退出登录">退出</Button>
        </div>
      )}
    >
      <Routes>
        <Route path="/" element={<ErrorBoundary><Overview /></ErrorBoundary>} />
        <Route path="/overview" element={<ErrorBoundary><Overview /></ErrorBoundary>} />
        <Route path="/agents" element={<ErrorBoundary><AgentBuilder /></ErrorBoundary>} />
        <Route path="/sessions" element={<ErrorBoundary><SessionList /></ErrorBoundary>} />
        <Route path="/settings" element={<ErrorBoundary><SystemSettings /></ErrorBoundary>} />
        <Route path="/agent-builder" element={<ErrorBoundary><AgentBuilderHub /></ErrorBoundary>} />
      </Routes>
    </ProLayout>
  );
}

export default function App() {
  return (
    <Routes>
      {/* admin 登录页已废弃，统一用 user 端登录页（/user/#/login） */}
      <Route path="/login" element={<RedirectToUserLogin />} />
      <Route path="/*" element={<RequireAuth><AdminLayout /></RequireAuth>} />
    </Routes>
  );
}