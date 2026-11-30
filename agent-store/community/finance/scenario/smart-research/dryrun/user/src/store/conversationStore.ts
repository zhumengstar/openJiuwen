import { create } from 'zustand';
import { persist, createJSONStorage } from 'zustand/middleware';
import type { Thread, Message, QuickActionGroup, AgentEvent } from '../types';
import {
  listConversations,
  getConversation,
  updateConversation,
  deleteConversation,
  genThreadId,
} from '../services/conversations';
import { useAppStore } from './appStore';

interface ConvState {
  threads: Record<string, Thread>;  // cache 单一数据源（移植自 shared.js _threadsCache）
  loaded: boolean;
  currentThreadId: string | null;
  // 动线按钮 pending 区（渲染态不落库不持久化）：会话 tid → 未消费按钮组。
  // 2026-09-12 从 MainView 的 useRef 迁入 store——按钮消失根因：useReportRecovery 的
  // 5s 轮询/终态 refreshThread 把 messages 整表换成 DB 消息（按钮纯渲染态被冲掉），
  // 而 pending 区只在 MainView 的 3 个 onDone 路径重挂，轮询路径重挂不到 → 按钮"出现即消失"。
  // 迁入 store 后 loadThreadMessages 替换消息后统一非消费式重挂，所有刷新路径全覆盖。
  pendingQuickActions: Record<string, QuickActionGroup[]>;
  // Agent 自定义 SSE 命名事件（2026-10 M3 A2A 碎片）：线程级累计列表，经 AgentViewProps.events
  // 透传给碎片（interaction_pending 确认卡 / report_charts 图表 / stage_* 进度等）。
  // 渲染态不落库不持久化（refreshThread 只换 messages 不触这里）；刷新即清——
  // 恢复走重发（子 Agent pending 分支对新消息必回卡），与 quickActions 同一语义。
  agentEvents: Record<string, AgentEvent[]>;

  initThreads: () => Promise<void>;
  loadThreadMessages: (id: string) => Promise<Thread | null>;
  refreshThread: (id: string) => Promise<Thread | null>;  // = loadThreadMessages
  createThread: () => Thread;                                  // 仅 cache，首条消息经后端 ensureConversation 落库
  getThread: (id: string) => Thread | null;
  upsertThread: (t: Thread) => void;                           // cache 写 + 异步 PUT 后端
  /** 只改本地 cache、**不** PUT 后端：用于后端经 SSE 推送的即时字段（如 report_subject）——
   *  后端已落库，再 PUT 一次是多余且可能用旧值覆盖。 */
  patchThreadLocal: (id: string, patch: Partial<Thread>) => void;
  appendMessage: (id: string, role: Message['role'], content: string, agent?: string | null, isAction?: boolean) => void;  // 仅 cache（isAction=动线按钮发出的⚡消息标记，仅渲染态）
  /** 收到 quick_actions 事件：stash 进 pending 区 + 挂到最新 assistant 气泡（同 anchor 替换） */
  applyQuickActions: (tid: string, group: QuickActionGroup) => void;
  /** 把 pending 区按钮组重挂到最新 assistant 气泡（非消费式——可重复调用，幂等） */
  reattachQuickActions: (tid: string) => void;
  /** 用户发出新消息（含按钮点击）→ 清除本会话全部未消费按钮组（Bot Framework suggested actions 语义） */
  clearQuickActions: (tid: string) => void;
  /** 追加 Agent 自定义命名事件（chat.ts onAgentEvent → 碎片 events 管道；每线程截断保最近 N 条防膨胀） */
  appendAgentEvent: (tid: string, event: string, data: any) => void;
  /** 按 phase 累积/替换 token（重订阅 SSE 消费用，与 useStreamAccumulator 同语义但独立于 MainView）。
   *  phase_event=replace 时整段替换该 phase 消息 content；否则追加尾部。
   *  无该 phase 消息则新建一条 assistant 消息。 */
  appendPhaseToken: (id: string, phase: string, delta: string, phaseEvent?: string | null, agent?: string | null) => void;
  softDelete: (id: string) => void;
  restore: (id: string) => void;
  renameThread: (id: string, title: string) => void;
  togglePin: (id: string) => void;
  setCurrentThread: (id: string | null) => void;
  listThreads: () => Thread[];                                 // 排除软删除，按 created_at desc
}

/** 把按钮组合并挂到该会话最新 assistant 气泡下（同 anchor 替换；无 assistant 消息则不挂）。
 *  纯函数：返回新 threads 对象（无可挂目标时原样返回引用，避免无谓渲染）。 */
function attachGroupsToLatestAssistant(
  threads: Record<string, Thread>,
  tid: string,
  groups: QuickActionGroup[],
): Record<string, Thread> {
  const t = threads[tid];
  if (!t) return threads;
  const msgs = [...(t.messages || [])];
  for (let i = msgs.length - 1; i >= 0; i--) {
    if (msgs[i].role === 'assistant') {
      const merged = [...(msgs[i].quickActions || [])];
      for (const g of groups) {
        const pi = merged.findIndex((x) => x.anchor === g.anchor);
        if (pi >= 0) merged[pi] = g; else merged.push(g);
      }
      msgs[i] = { ...msgs[i], quickActions: merged };
      return { ...threads, [tid]: { ...t, messages: msgs } };
    }
  }
  return threads;
}

export const useConversationStore = create<ConvState>()(
  persist(
    (set, get) => ({
  threads: {},
  loaded: false,
  currentThreadId: null,
  pendingQuickActions: {},
  agentEvents: {},

  initThreads: async () => {
    const session = useAppStore.getState().session;
    if (!session) return;
    const list = await listConversations(session.id || session.username);
    const map: Record<string, Thread> = {};
    for (const t of list) map[t.id] = t;
    set({ threads: map, loaded: true });
  },

  loadThreadMessages: async (id) => {
    const t = await getConversation(id);
    if (t) {
      set((s) => {
        const cur = s.threads[id];
        // 保留 SSE 正在流式写入的 dialogue 消息的 streaming 态——poll 每 5s refreshThread 拉回 DB
        // （dialogue 无 streaming 字段=undefined），会覆盖 store 里 SSE 写的 streaming=true。
        // 覆盖后下一轮 token 误判旧气泡已停→新建重复气泡。修复：DB dialogue 若 store 里有
        // 同 content 对应的 streaming 态，保留 store 的 streaming 字段。
        if (cur && t.messages && cur.messages) {
          t.messages = t.messages.map((dbMsg) => {
            if (dbMsg.role === 'assistant' && dbMsg.phase === 'dialogue') {
              const storeMatch = (cur.messages || []).find(
                (sm) => sm.role === 'assistant' && sm.phase === 'dialogue'
                  && (sm.content === dbMsg.content || sm.content?.startsWith(dbMsg.content || ''))
              );
              if (storeMatch && storeMatch.streaming === true) {
                return { ...dbMsg, streaming: true };
              }
            }
            return dbMsg;
          });
        }
        return { threads: { ...s.threads, [id]: t } };
      });
      // 刷新把 messages 整表换成 DB 消息后，重挂 pending 区按钮组（非消费式：
      // useReportRecovery 每 5s 轮询/终态都会走这里——若消费式，第二轮刷新按钮又没了）。
      // 按钮组保持到用户下一次发言（clearQuickActions），与 Bot Framework suggested actions 语义一致。
      get().reattachQuickActions(id);
      return t;
    }
    return null;
  },

  refreshThread: (id) => get().loadThreadMessages(id),

  applyQuickActions: (tid, group) => {
    if (!group || !group.anchor || !Array.isArray(group.actions)) return;
    set((s) => {
      // stash（同 anchor 替换：后端同 anchor 重发=刷新按钮组）
      const list = [...(s.pendingQuickActions[tid] || [])];
      const i = list.findIndex((g) => g.anchor === group.anchor);
      if (i >= 0) list[i] = group; else list.push(group);
      const threads = attachGroupsToLatestAssistant(s.threads, tid, [group]);
      return { pendingQuickActions: { ...s.pendingQuickActions, [tid]: list }, threads };
    });
  },

  reattachQuickActions: (tid) => {
    const groups = get().pendingQuickActions[tid];
    if (!groups || groups.length === 0) return;
    set((s) => ({ threads: attachGroupsToLatestAssistant(s.threads, tid, groups) }));
  },

  clearQuickActions: (tid) => {
    set((s) => {
      const t = s.threads[tid];
      if (!t) return { pendingQuickActions: { ...s.pendingQuickActions, [tid]: [] } };
      const pending = { ...s.pendingQuickActions, [tid]: [] };
      if (!(t.messages || []).some((m) => m.quickActions)) return { pendingQuickActions: pending };
      const next = (t.messages || []).map((m) => (m.quickActions ? { ...m, quickActions: undefined } : m));
      return { pendingQuickActions: pending, threads: { ...s.threads, [tid]: { ...t, messages: next } } };
    });
  },

  appendAgentEvent: (tid, event, data) => {
    set((s) => {
      const list = [...(s.agentEvents[tid] || []), { event, data, ts: Date.now() }];
      // 截断保最近 200 条：单轮报告事件量 ~30（图表/阶段/确认卡），200 覆盖多轮会话尾部
      const capped = list.length > 200 ? list.slice(list.length - 200) : list;
      return { agentEvents: { ...s.agentEvents, [tid]: capped } };
    });
  },

  createThread: () => {
    const t: Thread = {
      id: genThreadId(),
      messages: [],
      agent_name: null,
      agent_type: null,
      created_at: Date.now(),
      title: null,
      pinned: false,
    };
    set((s) => ({ threads: { ...s.threads, [t.id]: t } }));
    return t;
  },

  getThread: (id) => get().threads[id] || null,

  upsertThread: (t) => {
    set((s) => ({ threads: { ...s.threads, [t.id]: t } }));
    // 异步 PUT 后端（title/pinned/agentType/agentName/reportSubject）
    updateConversation(t.id, {
      title: t.title,
      pinned: t.pinned,
      agentType: t.agent_type,
      agentName: t.agent_name,
      // 报告名（2026-10-10）：侧栏「重命名」在已有报告名的会话上改的是它。
      // undefined 被 JSON.stringify 丢掉 → 没报告名的会话不会误清后端值。
      reportSubject: t.report_subject,
    });
  },

  // 只改本地 cache、不 PUT 后端（SSE 推送的即时字段：后端已落库，再 PUT 是多余且可能覆盖）。
  patchThreadLocal: (id, patch) => {
    const t = get().threads[id];
    if (!t) return;
    set((s) => ({ threads: { ...s.threads, [id]: { ...t, ...patch } } }));
  },

  appendMessage: (id, role, content, agent, isAction) => {
    const t = get().threads[id];
    if (!t) return;
    const msg: Message = { role, content, agent: agent ?? null, ts: Date.now(), ...(isAction ? { isAction: true } : {}) };
    set((s) => ({
      threads: { ...s.threads, [id]: { ...t, messages: [...(t.messages || []), msg] } },
    }));
  },

  appendPhaseToken: (id, phase, delta, phaseEvent, agent) => {
    const t = get().threads[id];
    if (!t) return;
    const replace = phaseEvent === 'replace';
    set((s) => {
      const th = s.threads[id];
      if (!th) return s;
      let msgs = [...(th.messages || [])];
      // 找最后一条同 phase 的 assistant 消息
      let idx = -1;
      for (let i = msgs.length - 1; i >= 0; i--) {
        if (msgs[i].role === 'assistant' && msgs[i].phase === phase) { idx = i; break; }
      }
      // dialogue phase 一问一答：若最后一条 dialogue 已完成（非 streaming，含 undefined 态），
      // 新建消息不追加（否则多条追问回复会堆进一个气泡，失去一问一答对话感）。
      // DB 落库的 dialogue 无 streaming 字段（refresh 后为 undefined），=== false 会漏判，
      // 故用 !== true（任何非"正在流式"都视为已完成→新建）。
      const newMsgForDialogue = phase === 'dialogue' && idx >= 0
        && msgs[idx].streaming !== true;
      if (idx >= 0 && !newMsgForDialogue) {
        const m = msgs[idx];
        const nextContent = replace ? delta : (m.content || '') + delta;
        msgs[idx] = {
          ...m,
          content: nextContent,
          streaming: phaseEvent !== 'done',
          ...(phaseEvent ? { phase_event: phaseEvent } : {}),
        };
      } else {
        msgs.push({
          role: 'assistant',
          content: replace ? delta : delta,
          agent: agent ?? null,
          ts: Date.now(),
          streaming: phaseEvent !== 'done',
          phase,
          ...(phaseEvent ? { phase_event: phaseEvent } : {}),
        });
      }
      return { threads: { ...s.threads, [id]: { ...th, messages: msgs } } };
    });
  },

  softDelete: (id) => {
    const t = get().threads[id];
    if (!t) return;
    set((s) => ({ threads: { ...s.threads, [id]: { ...t, _deleted_at: Date.now() } } }));
    deleteConversation(id);
  },

  restore: (id) => {
    const t = get().threads[id];
    if (!t) return;
    const { _deleted_at, ...rest } = t;
    set((s) => ({ threads: { ...s.threads, [id]: rest } }));
    updateConversation(id, { deleted: false });
  },

  renameThread: (id, title) => {
    const t = get().threads[id];
    if (!t) return;
    // 侧栏显示的是报告名（report_subject 优先）→ 重命名改的就是**你看到的那个名字**：
    // 有报告名就改报告名（后端 update 白名单 reportSubject，与 set_report_title 同语义=覆盖写），
    // 否则改会话标题。不同时写两个字段——避免「改了会话标题但显示没变」的错觉。
    get().upsertThread(t.report_subject ? { ...t, report_subject: title } : { ...t, title });
  },

  togglePin: (id) => {
    const t = get().threads[id];
    if (!t) return;
    get().upsertThread({ ...t, pinned: !t.pinned });
  },

  setCurrentThread: (id) => set({ currentThreadId: id }),

  listThreads: () => {
    const all = Object.values(get().threads).filter((t) => !t._deleted_at);
    return all.sort((a, b) => (b.created_at || 0) - (a.created_at || 0));
  },
    }),
    {
      name: 'smart-research-conv',
      storage: createJSONStorage(() => localStorage),
      // 只持久化 currentThreadId：刷新后保持在当前会话（避免回欢迎页）。
      // threads/loaded 不持久化——刷新后由 initThreads + loadThreadMessages 从后端重拉（缓存会过期）。
      partialize: (s) => ({ currentThreadId: s.currentThreadId }) as Partial<ConvState>,
    }
  )
);
