import { useState, useEffect, useRef } from 'react';
import { useConversationStore } from '../store/conversationStore';
import { getReportStatus, getReportEta, type ReportStatus, type ReportEta } from '../services/reportControl';
import { resubscribeStream } from '../services/chat';
import { getSession } from '../services/auth';

/**
 * §10.6 断线恢复。
 *
 * 痛点：刷新/SSE 断后，后台编排任务仍可能在写，
 * 但前端 SSE 已死 → 进行中章误显示已完成或消失，且无后台进行中提示（前端半天没反应）。
 *
 * 恢复策略（SSE 重订阅为主 + 轮询兜底）：
 *   - SSE 不活跃（!isStreaming）且有报告章节内容时，轮询 control/status：
 *     · RUNNING/PAUSED → 启动 SSE 重订阅流（GET /api/report/{sessionId}/stream），
 *       实时收 chapter_chN/progress_chN 增量（500ms 粒度，远优于纯轮询）；
 *       同时保留慢轮询（POLL_INTERVAL_MS）作兜底：拉新落库章 + 探测终态。
 *     · COMPLETED/CANCELLED → 最终 refreshThread 落定 + 退出恢复
 *     · 404（无编排器）→ 退出恢复（纯历史会话或已清理）
 *
 * 设计取舍：段落级 sink 直推的实时性降级为 500ms 粒度（旧 sink 绑死断连 emitter），
 * 但已完成章 + 仍在写 + 完成收尾完整恢复。SSE 重订阅失败/网络抖动时静默回退纯轮询。
 */
export interface ReportRecovery {
  controlState: string;   // RUNNING / PAUSED
  progress: string;      // 进度文本
  failedCount: number;
  eta: ReportEta | null;  // §10.5 ETA 估算（章剩余/报告剩余区段文案）
}

const POLL_INTERVAL_MS = 5_000;

// 单飞：同 threadId 全局只允许一条活跃重订阅流。并发 poller 各自从游标 0 全量重放
//（多标签页/组件重挂载各开一条），会造成事件重复膨胀 + 每 500ms 多路写 store = 渲染风暴。
// 新流开启前 abort 旧流，流结束自摘。
const activeResub = new Map<string, AbortController>();

export function useReportRecovery(
  threadId: string | null | undefined,
  isStreaming: boolean,
  hasChapterContent: boolean,
): ReportRecovery | null {
  const [recovery, setRecovery] = useState<ReportRecovery | null>(null);
  const refreshThread = useConversationStore((s) => s.refreshThread);
  const appendPhaseToken = useConversationStore((s) => s.appendPhaseToken);
  // 断线期间到达的动线按钮组（2026-10-15）：与主链 MainView 同一条 store 写入路径
  const applyQuickActions = useConversationStore((s) => s.applyQuickActions);
  // 用 ref 持有最新 store 方法，避免 effect 依赖频繁重建
  const refreshRef = useRef(refreshThread);
  refreshRef.current = refreshThread;
  const appendRef = useRef(appendPhaseToken);
  appendRef.current = appendPhaseToken;
  const applyRef = useRef(applyQuickActions);
  applyRef.current = applyQuickActions;
  // hasChapterContent 用 ref：刷新后 resubscribe 收到 chapter token 会让它 false→true，
  // 若放进 effect 依赖会重跑→abort 正在进行的重订阅流（ping 失败、对话接续不上）。
  // 只在首次判断（是否进入恢复），后续变化不重启 effect。
  const hasChapterRef = useRef(hasChapterContent);
  hasChapterRef.current = hasChapterContent;

  useEffect(() => {
    // SSE 活跃时由流驱动，不重订阅；无报告章节内容不重订阅（纯聊天会话）
    if (!threadId || isStreaming || !hasChapterRef.current) {
      setRecovery(null);
      return;
    }
    let active = true;
    let timer: ReturnType<typeof setTimeout> | null = null;
    let abortCtrl: AbortController | null = null;
    let sseStarted = false;

    const startResubscribe = () => {
      if (sseStarted || !active) return;
      sseStarted = true;
      abortCtrl = new AbortController();
      // 单飞：收口同会话旧连接（effect 重跑漏 abort 的残留流），新流自登记
      const prev = activeResub.get(threadId);
      if (prev && prev !== abortCtrl) prev.abort();
      activeResub.set(threadId, abortCtrl);
      const session = getSession();
      resubscribeStream(
        threadId,
        session,
        (delta, phase, phaseEvent) => {
          if (!phase) return;
          // token 增量按 phase 累积/替换（chapter_chN 章正文 / progress_chN 进度）
          appendRef.current(threadId, phase, delta, phaseEvent, null);
        },
        () => {
          // SSE 流结束（编排器终态收流 / 网络断）：最终拉一次落定
          if (!active) return;
          refreshRef.current(threadId).catch(() => {});
        },
        (group) => {
          // 断线期间到达的动线按钮组：与主链同路径落 store（stash pending + 挂最新 assistant
          // 气泡，同 anchor 替换、幂等）。漏掉这步=后端已推到新 emitter 但前端静默丢弃，
          // 表现为「网络抖一下，质检/评分完成后气泡不出现」。
          if (!active) return;
          applyRef.current(threadId, group);
        },
        abortCtrl.signal,
      ).catch(() => { /* 重订阅失败静默，轮询兜底 */ }).finally(() => {
        if (activeResub.get(threadId) === abortCtrl) activeResub.delete(threadId);
      });
    };

    const poll = async () => {
      const status: ReportStatus | null = await getReportStatus(threadId);
      if (!active) return;
      if (!status) {
        // 404/异常：无在跑的编排器，退出恢复
        setRecovery(null);
        return;
      }
      const state = status.controlState;
      if (state === 'RUNNING' || state === 'PAUSED') {
        // ETA 估算（§10.5 有数可期，与 status 并行查询）
        const eta = await getReportEta(threadId);
        if (!active) return;
        setRecovery({
          controlState: state,
          progress: status.progress,
          failedCount: status.failedCount,
          eta,
        });
        // 启动 SSE 重订阅（仅一次），实时收增量
        startResubscribe();
        // 慢轮询兜底：拉新落库章 + 探测终态（SSE 断时仍能推进）
        refreshRef.current(threadId).catch(() => { /* 轮询容错，下轮再拉 */ });
        timer = setTimeout(poll, POLL_INTERVAL_MS);
      } else if (state === 'COMPLETED' || state === 'CANCELLED') {
        // 终态：最终拉一次落定，退出恢复
        setRecovery(null);
        refreshRef.current(threadId).catch(() => {});
      } else {
        // 其它态（未知/异常）：保守继续轮询探活
        timer = setTimeout(poll, POLL_INTERVAL_MS);
      }
    };
    poll();
    return () => {
      active = false;
      if (timer) clearTimeout(timer);
      if (abortCtrl) abortCtrl.abort();
    };
  // 依赖只留 threadId + isStreaming：hasChapterContent 用 ref，避免刷新后 resubscribe 收到
  // chapter token 使其 false→true 触发重跑→abort 正在进行的重订阅流（ping 失败、对话接续不上）。
  }, [threadId, isStreaming]);
  // eslint-disable-next-line react-hooks/exhaustive-deps

  return recovery;
}
