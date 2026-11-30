import { create } from 'zustand';
import type { Session, Role, Agent } from '../types';
import { getSession, setSession, clearSession, switchRole as switchRoleAuth } from '../services/auth';
import { fetchAgents } from '../services/resources';
import { useConversationStore } from './conversationStore';

interface AppState {
  session: Session | null;
  roles: Role[];
  agents: Agent[];          // 当前岗位可见智能体（admin 看全部）
  loaded: boolean;          // initAppData 是否完成
  switching: boolean;       // 切换岗位中（UI 显 loading）
  initAppData: () => Promise<void>;
  setSessionState: (s: Session) => void;
  switchRole: (newRoleId: string) => Promise<void>;
  logout: () => void;
  currentRole: () => Role | null;
  isAdmin: () => boolean;
}

export const useAppStore = create<AppState>((set, get) => ({
  session: getSession(),
  roles: [],
  agents: [],
  loaded: false,
  switching: false,

/** 登录后加载智能体（不区分岗位——所有用户看全部智能体）。 */
  initAppData: async () => {
    const session = get().session;
    if (!session) return;
    const agents = (await fetchAgents()).filter(a => (a as any).status !== 'offline');
    set({ agents, loaded: true });
  },

  setSessionState: (s) => {
    setSession(s);
    set({ session: s });
  },

  /** 切换活动岗位：调后端 switch-role 重签 token → 更新 session → 重载 agents + 会话列表。
   *  roles/currentRole/agents 靠 zustand 响应式自动刷新 Sidebar/MainView/ResourcesPage。 */
  switchRole: async (newRoleId) => {
    set({ switching: true });
    try {
      const session = await switchRoleAuth(newRoleId);  // auth 已 setSession 到 localStorage
      set({ session });                                   // 同步到 store（roleId/token 变）
      await get().initAppData();                          // 重载 roles + agents(newRoleId)
      await useConversationStore.getState().initThreads(); // 重载会话列表
    } finally {
      set({ switching: false });
    }
  },

  logout: () => {
    clearSession();
    set({ session: null, roles: [], agents: [], loaded: false, switching: false });
    location.hash = '#/login';
  },

  /** 当前岗位（从 session.roleId 取）。 */
  currentRole: () => {
    const { session, roles } = get();
    if (!session?.roleId) return null;
    return roles.find((r) => r.id === session.roleId) || null;
  },

  isAdmin: () => get().currentRole()?.id === 'admin',
}));
