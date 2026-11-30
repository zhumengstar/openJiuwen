import { create } from 'zustand';

/**
 * 优化中心面板全局开关态（C7-T7.2）。
 *
 * 动线按钮 mode=panel（anchor=optimization_center）点击写这里，
 * MainView 挂载的 <OptimizationCenterPanel/> 读取并取数——避免把回调逐层钻透
 * ChatContainer/两视图（QuickActionsRow → 面板）三层 props。
 * sessionId 不入本 store：面板渲染时现取 useConversationStore.currentThreadId，
 * 防 store 间循环导入且天然跟随当前会话。
 */
interface OptimizationCenterState {
  open: boolean;
  /** 组级 agentId（后端 sink 处 def 权威注入；能力路由会话前端 thread 未必绑 agent） */
  agentId: string | null;
  openPanel: (agentId: string | null) => void;
  closePanel: () => void;
  /**
   * C7-T7.3 批执行通道：MainView 注册「本视图会话发送」（sendConversation 同款路径）。
   * 不新增 REST 执行通道——执行沿用既有对话确认通道（spec 边界），面板只组话术。
   * null=未注册（欢迎页/未挂载视图），面板执行如实提示而非静默丢弃。
   */
  sender: ((text: string) => void) | null;
  registerSender: (fn: ((text: string) => void) | null) => void;
  /**
   * 本面板最近发出的批号 + 所属会话（回执比对锚：入账 batchTag 一致=确证；不一致/缺=转录丢失
   * 可感知降级）。带 sessionId 钉（评审收编#5）：切会话后旧批号不得跟到新会话比对出假提示。
   */
  lastSentBatchTag: { tag: string; sessionId: string } | null;
  setLastSentBatchTag: (tag: string, sessionId: string) => void;
}

export const useOptimizationCenterStore = create<OptimizationCenterState>((set) => ({
  open: false,
  agentId: null,
  openPanel: (agentId) => set({ open: true, agentId: agentId ?? null }),
  closePanel: () => set({ open: false }),
  sender: null,
  registerSender: (fn) => set({ sender: fn }),
  lastSentBatchTag: null,
  setLastSentBatchTag: (tag, sessionId) => set({ lastSentBatchTag: { tag, sessionId } }),
}));
