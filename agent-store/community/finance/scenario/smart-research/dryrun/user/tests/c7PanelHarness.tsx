import { createRoot } from 'react-dom/client';
import OptimizationCenterPanel from '../src/components/OptimizationCenterPanel';
import { useConversationStore } from '../src/store/conversationStore';
import { useOptimizationCenterStore } from '../src/store/optimizationCenterStore';

/**
 * C7-T7.6 优化中心面板无头真 DOM 挂具（不进生产构建：tsconfig include 无 tests/，
 * 由 tasks/suggestion-line-c1c7/e2e/test_c7_panel_headless.py 用 esbuild 现包现跑）。
 *
 * 装配纪律：面板取数依赖三件外部态——conversationStore.currentThreadId（sessionId）、
 * optimizationCenterStore.agentId（组级下发）、sender（MainView 注册的会话发送通道）。
 * 挂具用真实 store 注入这三件、捕获 sender 调用，页面只渲面板本体；
 * /api/optimization-center 由 playwright route mock。断言的是真组件渲染与真交互
 * （采纳预填勾选/代查话术 send/全选限可自动项/预览话术），零手写替身。
 */
declare global {
  interface Window { __c7sent: string[]; __c7reopen: () => void }
}

window.__c7sent = [];

useConversationStore.setState({ currentThreadId: 't-c7-head' });
const st = useOptimizationCenterStore.getState();
st.registerSender((text: string) => { window.__c7sent.push(text); });
st.openPanel('demo_agent_001');
// 批发送后面板自关（doSend→closePanel）；真 DOM 断言「未勾选项留存」需重开复取（mock 恒返同清单）
window.__c7reopen = () => useOptimizationCenterStore.getState().openPanel('demo_agent_001');

createRoot(document.getElementById('root')!).render(<OptimizationCenterPanel />);
