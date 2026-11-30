import { useEffect } from 'react';
import { Outlet } from 'react-router-dom';
import { Spin } from 'antd';
import Sidebar from '../components/Sidebar';
import OptimizationCenterPanel from '../components/OptimizationCenterPanel';
import { useAppStore } from '../store/appStore';
import { useConversationStore } from '../store/conversationStore';

/**
 * 应用布局 — 左侧公共侧栏（固定不重载）+ 右侧视图 Outlet。
 * 核心：右侧视图切换时左侧不卸载，消除"整页跳转"生硬感。
 * 挂载时若 session 存在但数据未加载（刷新场景），重新加载 roles/agents/threads。
 */
export default function AppLayout() {
  const { session, loaded, initAppData } = useAppStore();
  const { initThreads } = useConversationStore();

  useEffect(() => {
    if (session && !loaded) {
      initAppData();
      initThreads();
    }
  }, [session, loaded]);

  if (session && !loaded) {
    return <div style={{ display: 'flex', height: '100vh', alignItems: 'center', justifyContent: 'center' }}><Spin size="large" /></div>;
  }

  return (
    <div style={{ display: 'flex', height: '100vh', background: 'var(--sem-divider)' }}>
      <Sidebar />
      {/* overflow:hidden:不让 Outlet 整体滚动(MainView 内部各栏自己滚);
          minWidth:0 让 flex 子项正确收缩(split 右栏不撑破屏幕) */}
      <div style={{ flex: 1, overflow: 'hidden', minWidth: 0 }}>
        <Outlet />
      </div>
      {/* 优化中心面板（T7.2）：全局单点挂载——动线按钮（panel 模式）经 store 开关，
          MainView 三条 return 分支（碎片/writing/默认）共享同一实例，Modal 关闭时零渲染成本 */}
      <OptimizationCenterPanel />
    </div>
  );
}
