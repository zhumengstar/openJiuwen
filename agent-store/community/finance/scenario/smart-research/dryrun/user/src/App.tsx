import { Routes, Route, Navigate } from 'react-router-dom';
import { injectDesignTokens } from './design-tokens';
import ErrorBoundary from './components/ErrorBoundary';
import RequireAuth from './components/RequireAuth';
import AppLayout from './layouts/AppLayout';
import LoginPage from './pages/LoginPage';
import MainView from './components/MainView';
import AgentsPage from './pages/AgentsPage';
import MyModelsPage from './pages/MyModelsPage';

injectDesignTokens();

export default function App() {
  return (
    <Routes>
      <Route path="/login" element={<ErrorBoundary><LoginPage /></ErrorBoundary>} />
      <Route element={<RequireAuth><AppLayout /></RequireAuth>}>
        {/* 根路由 = 聊天主页（MainView：欢迎页+对话流一体，按 currentThreadId 切换） */}
        <Route index element={<ErrorBoundary><MainView /></ErrorBoundary>} />
        <Route path="/chat" element={<ErrorBoundary><MainView /></ErrorBoundary>} />
        <Route path="/agents" element={<ErrorBoundary><AgentsPage /></ErrorBoundary>} />
        <Route path="/models" element={<ErrorBoundary><MyModelsPage /></ErrorBoundary>} />
      </Route>
      <Route path="*" element={<Navigate to="/" replace />} />
    </Routes>
  );
}
