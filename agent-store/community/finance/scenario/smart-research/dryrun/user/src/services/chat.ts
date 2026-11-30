import type { Session } from '../types';
import { clearSession } from './auth';

/**
 * 流式对话（POST /api/chat/stream，SSE）。
 * 移植自 shared.js streamChat L946-1018 + parseSseBlock L1007-1018（完整 event 字段解析）。
 *
 * 8 种 SSE 事件（+1 泛化透传）：
 *   - token            → onToken(text, fullText, phase, phaseEvent)
 *   - done             → onDone(data)
 *   - error            → onError(msg)，提前结束
 *   - interaction_pending → 提供 onAgentEvent 时透传完整载荷（M3 HITL 确认卡）；
 *                          未提供时退回 MVP 行为：onToken 追加 [需确认]
 *   - quick_actions    → onQuickActions({anchor, actions})（动线按钮组，qa-rating-quick-actions-spec §2；
 *                        旧前端无此监听则静默忽略——SSE 命名事件只分发给显式监听者，向后兼容）
 *   - chapter_section  → onSection(...)（按节正文，同上向后兼容）
 *   - chapter_write_check → onWriteCheck({chapter, message})（P0 写回门禁 rail 播报，
 *                        质检写回门禁rail与闭环收口-spec-2026-09-25 T2；旧前端静默忽略）
 *   - report_subject   → onReportSubject(subject)（报告名定/改名即时生效，2026-10-13：
 *                        中栏标题无需刷新页面即可跟上；旧前端静默忽略）
 *   - 其余命名事件     → onAgentEvent(name, data)（M3 泛化透传：lead 对子 Agent 自定义 type
 *                        事件以 event:{type} + 完整 payload 转发，如 report_charts / stage_* / system_notice；
 *                        未提供回调则静默忽略，向后兼容）
 */
export async function streamChat(
  conversationId: string,
  message: string,
  agentType: string | null,
  session: Session | null,
  onToken: (token: string, fullText: string, phase: string | null, phaseEvent: string | null) => void,
  onDone: (data: any) => void,
  onError: (msg: string) => void,
  onStarted?: (agentId: string, agentName: string) => void,
  onSmallTalk?: (agentName: string) => void,
  onQuickActions?: (group: { anchor: string; actions: any[]; agentId?: string | null }) => void,
  signal?: AbortSignal,
  modelConfigId?: string | null,
  onSection?: (sectionId: string, text: string, signal: string, chapter: number) => void,
  onWriteCheck?: (data: { chapter: number; message: string }) => void,
  selectedKbNames?: string[] | null,
  onReportSubject?: (subject: string) => void,
  onAgentEvent?: (event: string, data: any) => void,
): Promise<void> {
  let resp: Response;
  try {
    resp = await fetch('/api/chat/stream?sections=1', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'text/event-stream',
        Authorization: session?.token ? `Bearer ${session.token}` : '',
      },
      signal,
      body: JSON.stringify({
        sessionId: conversationId,
        userId: session?.id || session?.username || 'anonymous',
        role: session?.roleId || null,
        tenantId: (session as any)?.tenantId || null,
        message,
        agentType: agentType || null,
        modelConfigId: modelConfigId || null,  // 写作模型卡选择：随首条消息建会话时落库，
                                               // 新会话全文写作也能吃用户切换的写作模型（2026-09-13）
        selectedKbNames: selectedKbNames && selectedKbNames.length > 0 ? selectedKbNames : null,
                                                 // 统一知识库多选（2026-10-09）：KB 路由名数组（"user:库名"/
                                                 // 平台裸库名混选）随首条携带它的消息绑定会话（后端逐个校验
                                                 // fill-if-empty，已绑即锁 D2）；null=不绑定（仅智能体自带库）
        sections: 1,  // 按节渲染能力协商（2026-09-22）：正文走 chapter_section 命名事件（带节号）
      }),
    });
  } catch (e: any) {
    if (e.name === 'AbortError') return;
    onError(e.message || String(e));
    return;
  }
  if (resp.status === 401) {
    clearSession();
    if (!location.hash.includes('/login')) location.hash = '#/login';
    onError('未登录或会话已过期');
    return;
  }
  if (!resp.ok || !resp.body) {
    const text = await resp.text().catch(() => '');
    onError(text || `HTTP ${resp.status}`);
    return;
  }

  const reader = resp.body.getReader();
  const decoder = new TextDecoder('utf-8');
  let buffer = '';
  let assistantText = '';
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      let idx;
      while ((idx = buffer.indexOf('\n\n')) !== -1) {
        const block = buffer.slice(0, idx);
        buffer = buffer.slice(idx + 2);
        const ev = parseSseBlock(block);
        if (!ev) continue;
        if (ev.event === 'token' && ev.data && ev.data.text != null) {
          assistantText += ev.data.text;
          onToken(ev.data.text, assistantText, ev.data.phase || null, ev.data.phase_event || null);
        } else if (ev.event === 'started' && ev.data && 'agentId' in ev.data) {
          // 后端路由到 agent 后首个事件：前端标记旧气泡 roundClosed + 更新 thread.agent_type 切两栏布局。
          // agentId 可能为空串（新会话未绑定），仍触发 onStarted 做 roundClosed 标记，agent_type 更新由回调内判断。
          onStarted?.(ev.data.agentId || '', ev.data.agentName || '');
        } else if (ev.event === 'smalltalk' && ev.data) {
          // 未命中业务智能体：默认助手闲聊，前端切欢迎页气泡模式（不切两栏）
          onSmallTalk?.(ev.data.agentName || '默认助手');
        } else if (ev.event === 'quick_actions' && ev.data && ev.data.anchor) {
          // 动线按钮组（质检/评分/清单/意见/报告完成入口）；载荷结构由后端 QuickActionBuilder 下发
          onQuickActions?.(ev.data);
        } else if (ev.event === 'chapter_section' && ev.data && ev.data.sectionId != null) {
          // 按节正文（2026-09-22 按节渲染协议）：带节号的 delta/set/reset，前端按节定位插入。
          // 旧前端无此监听则静默忽略——SSE 命名事件只分发给显式监听者，向后兼容。
          onSection?.(String(ev.data.sectionId), String(ev.data.text ?? ''),
                      String(ev.data.signal ?? 'delta'), Number(ev.data.chapter) || 0);
        } else if (ev.event === 'chapter_write_check' && ev.data && ev.data.message != null) {
          // P0 写回门禁 rail 播报（2026-09-25）：章写回自动检查 finding（{chapter, message}）；
          // 干净章零播报不刷屏。旧前端无此监听则静默忽略——SSE 命名事件只分发给显式监听者。
          onWriteCheck?.({ chapter: Number(ev.data.chapter) || 0, message: String(ev.data.message) });
        } else if (ev.event === 'report_subject' && ev.data && ev.data.subject != null) {
          // 报告名定/改名即时生效（2026-10-13）：中栏标题立刻刷新（无需刷新页面）。
          // 旧前端无此监听则静默忽略——SSE 命名事件只分发给显式监听者。
          onReportSubject?.(String(ev.data.subject));
        } else if (ev.event === 'done') {
          onDone(ev.data || {});
        } else if (ev.event === 'error') {
          onError((ev.data && ev.data.message) || '流式错误');
          return;
        } else if (ev.event === 'interaction_pending') {
          // M3 HITL：提供 onAgentEvent 时透传完整载荷（确认卡渲染所需 interactionId/kind/
          // expected_revision/payload）；未提供时保持 MVP 行为（追加 [需确认] 提示文本）。
          if (onAgentEvent) {
            onAgentEvent('interaction_pending', ev.data);
          } else {
            assistantText += '\n[需确认]';
            onToken('\n[需确认]', assistantText, null, null);
          }
        } else if (ev.event !== 'ping') {
          // M3 泛化透传：白名单外命名事件（lead 对子 Agent 自定义 type 以 event:{type} 转发，
          // 如 report_charts/stage_started/system_notice/memory_context）。无回调静默忽略。
          onAgentEvent?.(ev.event, ev.data);
        }
      }
    }
  } catch (e: any) {
    // AbortError (标准) 或 TypeError: BodyStreamBuffer was aborted (Chrome 等浏览器实现)
    // 均为前端主动中止流(切配置弹窗/停止按钮),不应触发错误回调
    if (e.name === 'AbortError' || (e instanceof TypeError && /aborted/i.test(e.message || ''))) return;
    onError(e.message || String(e));
  }
}

/**
 * 断线重订阅：GET /api/report/{sessionId}/stream —— 挂到进行中编排器的流（§10.6）。
 * 与 streamChat 的区别：不发消息、不开新轮次，只消费既有编排器的 500ms diff 推送。
 * onToken 收到 chapter_chN/progress_chN/progress 事件的 token（phase+phase_event）。
 *
 * onQuickActions 收 quick_actions 命名事件（动线按钮组，2026-10-15 补）：断线期间后端**仍会**把
 * 事件推到新 emitter——OrchestratorController 的 quickActionSink 与 chapterContentSink 同款动态
 * 解析 resubscribeEmitters（§10.6 方案A），不存在"后端不发"的问题。此前本函数只认 token/ping/
 * done/error，quick_actions 落进 else 被静默丢弃 → 网络抖动后质检/评分/优化气泡不出现。
 */
export async function resubscribeStream(
  sessionId: string,
  session: Session | null,
  onToken: (delta: string, phase: string | null, phaseEvent: string | null) => void,
  onDone: () => void,
  onQuickActions?: (group: { anchor: string; actions: any[]; agentId?: string | null }) => void,
  signal?: AbortSignal,
): Promise<void> {
  let resp: Response;
  try {
    resp = await fetch(`/api/report/${encodeURIComponent(sessionId)}/stream`, {
      headers: {
        Accept: 'text/event-stream',
        Authorization: session?.token ? `Bearer ${session.token}` : '',
      },
      signal,
    });
  } catch (e: any) {
    if (e.name === 'AbortError') return;
    return;  // 重订阅失败静默（!206 轮询兜底）
  }
  if (!resp.ok || !resp.body) return;  // 404=无编排器，静默回退轮询

  const reader = resp.body.getReader();
  const decoder = new TextDecoder('utf-8');
  let buffer = '';
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      let idx;
      while ((idx = buffer.indexOf('\n\n')) !== -1) {
        const block = buffer.slice(0, idx);
        buffer = buffer.slice(idx + 2);
        const ev = parseSseBlock(block);
        if (!ev) continue;
        if (ev.event === 'token' && ev.data && ev.data.text != null) {
          onToken(ev.data.text, ev.data.phase || null, ev.data.phase_event || null);
        } else if (ev.event === 'quick_actions' && ev.data && ev.data.anchor) {
          // 动线按钮组（判定与主链 streamChat 同款）：断线期间后端照发，必须重放给 store
          onQuickActions?.(ev.data);
        } else if (ev.event === 'ping') {
          // 心跳，忽略
        } else if (ev.event === 'done') {
          onDone();
          return;
        } else if (ev.event === 'error') {
          return;  // 重订阅端点报告无编排器/已终态，静默回退
        }
      }
    }
    onDone();
  } catch (e: any) {
    if (e.name === 'AbortError') return;
    // 读流异常（网络断）静默，!206 轮询兜底
  }
}

/** 解析一个 SSE 事件块（event:xxx\ndata:{...}，支持多行 data）。移植自 shared.js parseSseBlock。 */
function parseSseBlock(block: string): { event: string; data: any } | null {
  let event = 'message';
  const dataLines: string[] = [];
  for (const line of block.split('\n')) {
    if (line.startsWith('event:')) event = line.slice(6).trim();
    else if (line.startsWith('data:')) dataLines.push(line.slice(5));
  }
  if (!dataLines.length) return null;
  const dataStr = dataLines.join('\n').trim();
  try {
    return { event, data: JSON.parse(dataStr) };
  } catch {
    return { event, data: dataStr };
  }
}
