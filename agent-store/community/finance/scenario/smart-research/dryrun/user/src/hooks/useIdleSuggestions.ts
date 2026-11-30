import { useCallback, useEffect, useRef, useState } from 'react';
import { useConversationStore } from '../store/conversationStore';
// @ 别名导入：esbuild 测试打包用 alias:@/services/request=mock 拦截（useWritingCitations 先例）；
// 相对路径会打进真实 axios 实例，测试无法注入 post
import { request } from '@/services/request';
import type { Message, QuickActionGroup } from '../types';
import { shouldFetchIdleSuggestions } from './shouldFetchIdleSuggestions';

/**
 * 闲时联想共享机制层（L2，spec《闲时联想建议通道》§2.3——两视图复用，机制在共享层、
 * 视图只挂载）：内聚触发五条件（§2.1）+ fetch + 轮次去重 + 清场。
 *
 * 触发（全部 AND）：isStreaming 下降沿 ∧ 无未消费 quick_actions 动线气泡（L1 抑制 L2，
 * 内部订阅 conversationStore.pendingQuickActions）∧ 轮次去重 ∧ 会话 ≥2 条 ∧ 无在途写作
 * （异步探针，见 checkWritingInProgress）。
 *
 * 清场三时机：①任何手动发送（sendWithClear——视图把 onSend 换成本包装，动线按钮/面板
 * 行操作自动同语义）②新流开始（isStreaming 上升沿）③✕ 点击（本轮关闭，非永久禁用）。
 *
 * 纯增强：fetch 失败/空结果静默——无行、无报错、无 console 噪声，绝不影响主流程。
 */
export interface UseIdleSuggestionsArgs {
  threadId: string;
  messages: Message[];
  isStreaming: boolean;
  send: (text: string) => Promise<void> | void;
  /** 在途写作探针（写作视图传：control/status RUNNING/PAUSED→true——断流兜底场景
   *  daemon 保底写作中 isStreaming 假性归零，防误触发；无碎片视图不传=恒无在途写作）。 */
  checkWritingInProgress?: () => Promise<boolean>;
  /** v3《接下来行合并》§2.4：已挂动作 chip 文案——fetch 时快照进 body.exclude（后端规则 5
   *  防问句复述动作；生成隔离：动作由前端状态机算出，LLM 只管问句）。ref 持有不发不占，
   *  AgentChatView 旧调用零波及。 */
  excludeActions?: string[];
  /** v3：报告阶段枚举键（后端 STAGE_GUIDANCE 六档白名单）——fetch 时快照进 body.stage，
   *  问句围绕当前报告阶段用户真实关切（根修相关性）。null/undefined=不发。 */
  stage?: string | null;
  /** S4《猜你想问消费处理状态》：已处理 finding 显示摘要（extractHandledTopics 从
   *  QA_OPTIMIZE/QA_DISMISS 事件提取）——fetch 时快照进 body.handled，后端规则 7
   *  勿再推荐同主题问句。空数组=不发（键都缺省时连 body 对象也不发，逐字节现状）。 */
  handled?: string[];
  /** v3：L1 抑制计数过滤——写作视图传 dropStatefulQuickActions（§2.7 收敛后正文已无状态级
   *  按钮，被滤组不再抑制问句）；缺省不过滤=通用页现状。 */
  pendingGroupFilter?: (groups: QuickActionGroup[]) => QuickActionGroup[];
}

export interface IdleSuggestionsApi {
  suggestions: string[];
  loading: boolean;
  dismissed: boolean;
  /** ✕ 本轮关闭 */
  onDismiss: () => void;
  /** 点击候选直发（清场+走既有 send 通道——按钮=消息哲学零新执行通道） */
  sendSuggestion: (text: string) => void;
  /** 包装后的 send：任何手动发送即清场——视图把 ChatContainer.onSend 换成它 */
  sendWithClear: (text: string) => Promise<void> | void;
}

function lastAssistantTs(messages: Message[]): number | null {
  for (let i = messages.length - 1; i >= 0; i--) {
    if (messages[i].role === 'assistant') return messages[i].ts ?? null;
  }
  return null;
}

export function useIdleSuggestions({
  threadId, messages, isStreaming, send, checkWritingInProgress,
  excludeActions, stage, handled, pendingGroupFilter,
}: UseIdleSuggestionsArgs): IdleSuggestionsApi {
  const pendingGroups = useConversationStore((s) => s.pendingQuickActions[threadId]);
  // ref 持有异步依赖的最新值，避免 effect 因它们重建（identity 每渲染都变的回调/数值）
  const pendingGroupFilterRef = useRef(pendingGroupFilter);
  pendingGroupFilterRef.current = pendingGroupFilter;
  // L1 抑制计数经 filter（v3 §2.4）：写作视图传 dropStatefulQuickActions——正文收敛后状态级
  // 组不再抑制问句（滤后 0 组=不抑制，与新渲染面语义一致）；缺省不过滤=通用页现状
  const pendingCount = pendingGroups
    ? (pendingGroupFilterRef.current?.(pendingGroups) ?? pendingGroups).length
    : 0;
  const [suggestions, setSuggestions] = useState<string[]>([]);
  const [loading, setLoading] = useState(false);
  const [dismissed, setDismissed] = useState(false);
  const prevStreamingRef = useRef(false);
  const lastFetchedAiTsRef = useRef<number | null>(null);
  const pendingRef = useRef(pendingCount);
  pendingRef.current = pendingCount;
  const checkWritingRef = useRef(checkWritingInProgress);
  checkWritingRef.current = checkWritingInProgress;
  const sendRef = useRef(send);
  sendRef.current = send;
  // v3 §2.4：excludeActions/stage ref 持有最新值，fetch 时快照进可选 body——仅当任一存在
  // 才发 body 对象（后端 exclusion+stage 协议），否则 undefined（旧调用方逐字节现行为）
  const excludeRef = useRef(excludeActions);
  excludeRef.current = excludeActions;
  const stageRef = useRef(stage);
  stageRef.current = stage;
  // S4：handled 同 ref 持有模式——fetch 时快照，避免 effect 因数组 identity 重建
  const handledRef = useRef(handled);
  handledRef.current = handled;

  useEffect(() => {
    const was = prevStreamingRef.current;
    prevStreamingRef.current = isStreaming;
    // 清场时机②：新流开始（上升沿）——联想行与 ✕ 态一并复位，本轮结束重新评估
    if (!was && isStreaming) {
      setSuggestions([]);
      setDismissed(false);
      setLoading(false);
      return;
    }
    if (!threadId) return;
    const latestAiTs = lastAssistantTs(messages);
    if (!shouldFetchIdleSuggestions({
      wasStreaming: was,
      isStreaming,
      pendingGroups: pendingCount,
      latestAiTs,
      lastFetchedAiTs: lastFetchedAiTsRef.current,
      messageCount: messages.length,
      // 条件 5 的在途写作是异步探针（控制面 status），闸在 fetch 前单独执行——
      // 同步谓词保持纯函数可测，此处恒 false 不参与判定
      writingInProgress: false,
    })) return;
    let cancelled = false;
    (async () => {
      try {
        // 条件 5（异步闸）：断流兜底场景 daemon 仍在写 → 本轮不联想也不标记
        // （不写 lastFetchedAiTs，下一轮流结束重新评估）
        if (checkWritingRef.current && await checkWritingRef.current()) return;
        setLoading(true);
        // v3 §2.4 + S4：ref 快照进可选 body——exclude/handled 非空或 stage 在场才发对象
        // （后端缺省 body 逐字节现行为）；stage null 丢键=退化 exclude-only；
        // handled 空数组丢键=后端规则 7 不追加（键全缺省时整体 undefined 不发 body）。
        // 可选键一律条件展开（不是置 undefined）：置 undefined 只丢线上报文的键（JSON.stringify），
        // JS 侧 own enumerable key 仍在——strict deepEqual / `'k' in body` 都看得见。
        // 2026-10-15 修：S4 加 handled 时写成 `: undefined` 打红 ⑤-2/⑤-3 两例。
        const exclude = excludeRef.current ?? [];
        const stageVal = stageRef.current ?? null;
        const handledVal = handledRef.current ?? [];
        const { data } = await request.post<{ suggestions?: string[] }>(
          `/api/suggestions/${encodeURIComponent(threadId)}`,
          exclude.length > 0 || stageVal || handledVal.length > 0
            ? { exclude,
                ...(stageVal ? { stage: stageVal } : {}),
                ...(handledVal.length > 0 ? { handled: handledVal } : {}) }
            : undefined,
          // 纯增强语义落到传输层：①skipErrorToast——共享 axios 拦截器对非 401/404 会全局
          // message.error，不带标记则 LLM 慢/挂时弹「请求失败: timeout」toast 破坏零感知承诺；
          // ②timeout 单独放宽——后端 LlmClient read 120s，共享实例 15s 会先炸（联想小上下文
          // 正常秒级返回，30s 是 2~3 倍余量）。失败静默由下方 catch 兜底
          { skipErrorToast: true, timeout: 30000 });
        if (cancelled) return;
        // fetch 期间 L1 动线气泡到场 → 弃（L1 抑制 L2；不标记，下一轮重新评估）
        if (pendingRef.current > 0) return;
        setSuggestions(Array.isArray(data?.suggestions) ? data.suggestions.slice(0, 3) : []);
        lastFetchedAiTsRef.current = latestAiTs; // 轮次去重标记（空结果也标记，不重复 fetch）
      } catch {
        // 纯增强：失败静默——无 toast、无 console、无错误 UI（双侧防御哲学）
      } finally {
        if (!cancelled) setLoading(false);
      }
    })();
    return () => { cancelled = true; };
  }, [threadId, isStreaming, messages, pendingCount]);

  const sendWithClear = useCallback((text: string) => {
    // 清场时机①：任何手动发送（动线按钮/面板行操作经 ChatContainer.onSend 同走这里）
    setSuggestions([]);
    setDismissed(false);
    setLoading(false);
    return sendRef.current(text);
  }, []);

  const sendSuggestion = useCallback((text: string) => {
    sendWithClear(text);
  }, [sendWithClear]);

  const onDismiss = useCallback(() => setDismissed(true), []);

  return { suggestions, loading, dismissed, onDismiss, sendSuggestion, sendWithClear };
}
