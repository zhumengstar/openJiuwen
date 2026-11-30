import { useMemo, useState, useRef, useEffect, useCallback } from 'react';
import { MessageOutlined, FileSearchOutlined, NodeIndexOutlined, TrophyOutlined, SafetyCertificateOutlined, LoadingOutlined, DownOutlined } from '@ant-design/icons';
import { Dropdown, message } from 'antd';
import type { ReactNode } from 'react';
import type { AgentViewProps, WritingManifest, WritingBubbleProps, WritingChapter, ReportFormat } from '@/fragment-contract';
import { DEFAULT_SPLIT_RATIO } from '@/fragment-contract';
import type { Message } from '@/types';
import ChatContainer from '@/components/ChatContainer';
import Markdown from '@/components/Markdown';
import ReportPanel, { type Chapter, type SelectionQuote } from '@/components/ReportPanel';
import { TraceFocusContext } from '@/components/trace/TraceFocusContext';
import CitedReportBody from '@/components/writingKit/CitedReportBody';
import TraceTabBadge from '@/components/writingKit/TraceTabBadge';
import WritingChapterBubble, { type WritingChapterBubbleProps } from '@/components/writingKit/WritingChapterBubble';
import ExplainabilityCard from '@/components/writingKit/ExplainabilityCard';
import RatingCard from '@/components/writingKit/RatingCard';
import QaCard from '@/components/writingKit/QaCard';
import QaTabBadge, { qaTabState } from '@/components/writingKit/QaTabBadge';
import ThinkingBubble from '@/components/writingKit/ThinkingBubble';
import RetrievalProcessCard from '@/components/writingKit/RetrievalProcessCard';
import { QA_EVENT_TYPES, dropWritingViewQuickActions, extractHandledTopics, latestGroupMessage, writingViewQuickActionFilter } from '@/components/writingKit/eventFlow';
import { progressDonePhases } from '@/components/writingKit/streamPhaseRules';
import { useExplainability } from '@/hooks/useExplainability';
import { useIdleSuggestions } from '@/hooks/useIdleSuggestions';
import { useRatingResult } from '@/hooks/useRatingResult';
import { nextStepActions, rewritePlanFresh, type NextStepActionKey } from '@/hooks/nextStepActions';
import NextStepRow from '@/components/NextStepRow';
import { useOptimizationCenterStore } from '@/store/optimizationCenterStore';
import { getReportStatus } from '@/services/reportControl';
import { request, getOrFallback } from '@/services/request';
import DefaultBubble from '@/components/DefaultBubble';

/**
 * 报告写作三栏视图 — 框架级 view='writing' 默认实现。
 *
 * 所有报告写作智能体声明 view:'writing' + writing 配置后,框架自动套用本组件,
 * 无需碎片自实现 AgentView。三栏布局是框架固定能力:
 *   - 中栏「报告结果」:标题栏 + PDF下载 + 章节大纲 rail + 正文
 *   - 右栏「工作区」:标题栏 + 写作配置按钮 + 对话/溯源/思维链三卡片(框架固定标题,内容碎片提供)
 * 碎片只声明"剩下的":章节定义(writing.chapters)、气泡渲染器(writing.renderers)、
 * 三卡片内容(writing.cards)、PDF导出(writing.export)。
 *
 * 章节消息收集逻辑(phase→chapter_chN 归组、progress 子 phase、chapter_outline_chN 解析、allChaptersDone 判定)
 * 是框架级,phase 契约 chapter_chN / progress_chN / chapter_outline_chN / result 统一,碎片不参与。
 */
export interface WritingAgentViewProps extends AgentViewProps {
  /** 碎片声明的写作呈现配置(view='writing' 时由 MainView 传入)。 */
  writing: WritingManifest;
  /** M3 写作模型卡（工作区顶条；MainView 传入，undefined 不渲染）。选中即改会话覆盖，下一章生效。 */
  modelBar?: ReactNode;
  /** 公司库选择器（工作区顶条；MainView 传入，2026-10 公司库·会话级隔离）：
   *  未绑定会话选库随首条携带它的消息绑定，已绑定🔒禁换（换公司=新开对话）。 */
  kbBar?: ReactNode;
}

/** 将 chapter phase 规范化到 chapter_chN(防御性兜底)。
 *   - chapter_ch5 → 原值
 *   - chapter_5 / chapter5 → chapter_ch5(缺 ch 前缀)
 *   - chapter(无后缀) → null,由调用方按顺序填入下一个空槽
 * 其余未知 phase 原样返回,追加到末尾展示。 */
function normalizeChapterPhase(phase: string): string | null {
  let m = phase.match(/^chapter_ch(\d+)$/);
  if (m) return `chapter_ch${m[1]}`;
  m = phase.match(/^chapter_?(\d+)$/);
  if (m) return `chapter_ch${m[1]}`;
  if (phase === 'chapter') return null;
  return phase;
}

/** 解析子节标题,推断层级。优先 JSON;否则从编号前缀推断;无编号则按章节号编号(chNum.1, chNum.2...)。 */
function parseSubSectionsWithLevel(chNum: string, content: string): { text: string; level: number }[] {
  if (!content?.trim()) return [];
  if (content.trim().startsWith('[')) {
    try {
      const arr = JSON.parse(content);
      if (Array.isArray(arr)) return arr.filter((s: any) => s.text?.trim());
    } catch { /* fallback */ }
  }
  const lines = content.split('\n').filter((s: string) => s.trim());
  return lines.map((line, i) => {
    const m = line.match(/^(\d+(?:\.\d+)*)\s+/);
    if (m) {
      const level = m[1].split('.').length - 1;
      return { text: line.trim(), level: Math.max(0, level) };
    }
    return { text: `${chNum}.${i + 1} ${line.trim()}`, level: 0 };
  });
}

/** 根据 progress 子 phase 生成状态栏标题。label 由 chapterDefs 映射。 */
function progressTitle(chapterDefs: { id: string; label: string }[], msg: Message, allDone?: boolean) {
  const phase = msg.phase;
  if (!phase) return '状态更新';
  const isStopped = msg.stopped;
  const isDone = allDone || msg.phase_event === 'done' || (msg.content || '').includes('已完成');
  // 待重写优先于完成：后端 status=stale 时发 chapter_chN/progress_chN phase_event=stale
  // （语义=上一轮内容、本轮还没轮到），与中栏 rail 的灰「待重写」同口径（2026-10-12）。
  const suffix = isStopped ? ' 写作已终止' : msg.stale === true ? ' 待重写' : isDone ? ' ✓ 已完成' : ' 撰写中';
  if (phase === 'progress') {
    return '回复';
  }
  if (phase.startsWith('progress_ch')) {
    const ch = phase.replace('progress_', '');
    const chapterKey = `chapter_${ch}`;
    const def = chapterDefs.find((c) => c.id === chapterKey);
    const label = def?.label || ch;
    const num = ch.replace(/^ch/, '');
    return `ch${num} ${label}${suffix}`;
  }
  if (phase.startsWith('progress_')) {
    if (phase.includes('retrieve')) return '检索数据';
    if (phase.includes('assemble')) return '组装报告';
  }
  return '状态更新';
}

/** 右栏工作区卡片键（5 页签：对话/溯源/可解释性/质检/评分）。 */
type CardKey = 'chat' | 'trace' | 'explainability' | 'qa' | 'rating';

/** dialogue 气泡：长消息折叠（历史默认收起，最新/streaming 的展开）。iMessage 风灰底 + 整体 Markdown 渲染。
 *
 *  ⚠ 必须是**模块级**组件（2026-10-13 报障修复）：此前它定义在 WritingAgentView 函数体内，
 *  父组件每渲染一次就产生一个新的组件类型 → React 视为不同类型 → 卸载重建 → 本地 expanded 态被重置。
 *  写作期间父组件每帧都渲染（SSE ~50ms 一次 flush），于是「点展开」下一帧就弹回、表现为点了没反应。
 *  提到模块级后类型恒定，展开态跨渲染保持。 */
const FOLD_LINES = 5;      // 超 5 行收起
const FOLD_CHARS = 200;    // 或超 200 字收起
function DialogueBubble({ msg, isLatest }: { msg: Message; isLatest: boolean }) {
  const content = msg.content || '';
  const lineCount = content.split('\n').length;
  const isLong = lineCount > FOLD_LINES || content.length > FOLD_CHARS;
  // 默认：长且非最新/streaming → 收起；其余展开
  const [expanded, setExpanded] = useState(!isLong || isLatest || !!msg.streaming);
  return (
    <div style={{ marginBottom: 8, display: 'flex', justifyContent: 'flex-start' }}>
      <div style={{
        maxWidth: '80%', padding: '7px 12px', fontSize: 14, lineHeight: 1.4,
        wordBreak: 'break-word', background: 'var(--sem-divider)', color: 'var(--sem-text-strong)',
        borderRadius: '18px 18px 18px 4px',
        // 收起时限高 + 渐隐：仅长消息收起态生效
        ...(expanded ? {} : { maxHeight: 96, overflow: 'hidden', position: 'relative' }),
      }}>
        <Markdown content={content} variant="chat" />
        {msg.streaming && <LoadingOutlined style={{ marginLeft: 6, fontSize: 12 }} />}
        {isLong && !msg.streaming && (
          <div
            onClick={() => setExpanded((v) => !v)}
            style={{
              cursor: 'pointer', fontSize: 12, color: 'var(--sem-primary)', marginTop: 2,
              textAlign: 'left', userSelect: 'none',
              // 收起态：盖在底部渐变蒙层上（iMessage 同款折叠提示）
              ...(expanded ? {} : {
                position: 'absolute', left: 0, right: 0, bottom: 0,
                padding: '12px 12px 4px', textAlign: 'center',
                background: 'linear-gradient(to bottom, rgba(224,224,224,0), rgba(224,224,224,1) 70%)',
              }),
            }}
          >
            {expanded ? '收起' : '展开'}
          </div>
        )}
      </div>
    </div>
  );
}

export default function WritingAgentView({ writing, messages, send, isStreaming, uploadFile, stop, agent, thread, onOpenConfig, modelBar, kbBar }: WritingAgentViewProps) {
  const ratio = DEFAULT_SPLIT_RATIO;
  const [exporting, setExporting] = useState(false);
  const [activeCard, setActiveCard] = useState<CardKey>('chat');
  // 切卡触发 event-log 重新拉取（badge 同步会话中途新写的 QA 事件；EDD「质检一下」场景）
  const [explainRefresh, setExplainRefresh] = useState(0);
  // 溯源 badge 计数刷新：切溯源页签/正文角标跳转/生成结束自增 → TraceTabBadge 重拉
  //（badge 常驻页签条只拉一次会滞留旧值；与溯源卡共用 useWritingCitations 8s TTL 缓存,同窗口免重复请求）
  const [traceRefresh, setTraceRefresh] = useState(0);
  // P0a（spec 2026-10-12）质检中标志：点击常驻质检入口置位，isStreaming 联动出 spinner；
  // 流结束（下方跳变 effect）清位。发送与 isStreaming=true 之间的一帧空窗显示旧态，可接受。
  const [qaRequested, setQaRequested] = useState(false);
  // P1（spec 2026-10-12 §6）质检行内操作轮标志：面板 ⚡/🙈/生成清单按钮发出即置位，
  // 操作轮结束（下方跳变 effect）清位并重拉质检账本（回执/QA_OPTIMIZE 事件已落库后可见）。
  const [qaActionPending, setQaActionPending] = useState(false);
  // 正文角标 → 溯源页签定位:openTrace 切卡 + 记录 focusCiteId(TracePanel 展开分组+滚动+高亮)
  const [focusCiteId, setFocusCiteId] = useState<string | null>(null);
  const openTrace = (citeId: string) => {
    setFocusCiteId(citeId);
    setTraceRefresh((n) => n + 1); // 跳溯源页签同刷新 badge 计数(与页签 onClick 同口径)
    setActiveCard('trace');
  };
  // 生成结束(isStreaming true→false)→ 溯源 badge 计数对齐:生成期 citations 增量落库,
  // 常驻 badge 实例不重拉会停在挂载时点旧值;结束后刷一次(8s TTL 内则直读缓存免请求)
  const prevStreamingRef = useRef(false);
  // v3《接下来行合并》§2.5 流结束沿 tick：自增触发 useRatingResult 重查（评分/修订/优化
  // 轮跑完重读终态，「接下来」行随之推进；QaCard refreshKey 同惯例）
  const [streamEndTick, setStreamEndTick] = useState(0);
  // F3（v5 §3.3）自由写作轮结束刷新：propose_outline / confirm_outline 各占一轮对话，
  // 章节骨架只在该轮结束后才可能变化——递增 tick 触发 rail 重取，否则要等整页刷新才更新。
  const [outlineTick, setOutlineTick] = useState(0);
  useEffect(() => {
    const was = prevStreamingRef.current;
    prevStreamingRef.current = isStreaming;
    if (was && !isStreaming) {
      setTraceRefresh((n) => n + 1);
      setOutlineTick((n) => n + 1);
      setStreamEndTick((n) => n + 1); // 评分账本重查（useRatingResult refreshKey）
      setQaRequested(false); // 质检轮结束 → 徽标退出 spinner 态
      setQaActionPending(false); // 行操作轮结束 → 清 pending
      // 质检/行操作轮结束 → 新批次或回执事件已落库：重拉可解释性账本，让徽标/质检卡即时
      // 转新态（用户点击时已停在 qa 页签，切页签刷新通道不会再触发——不补拉则停在旧态
      // 直至手动切页）
      if (qaRequested || qaActionPending) setExplainRefresh((n) => n + 1);
    }
  }, [isStreaming, qaRequested, qaActionPending]);
  // scrollTick：dialogue 回复完后递增→ChatContainer 强制滚底把进度气泡拉回视野
  // （与 IvrAgentView 同款：用户问问题时焦点在对话气泡，回答完 2s 后自动回到章节进度）
  const [scrollTick, setScrollTick] = useState(0);
  const prevDialogueStreamingRef = useRef(false);  // 上一帧最后一条 dialogue 的 streaming 态，检测 true→false 跳变
  const prevProgressLenRef = useRef(0);  // 上一帧最新 progress 气泡 content 长度，检测增长追底

  // ── 章节热更新（2026-09-08）：章节列表运行时从 lead 现取最新已发布定义的 template.sections——
  // 管理面重新发布后刷新页面即生效，不再依赖部署期重生成碎片；碎片 manifest.chapters 仅作兜底。
  // id 规约 chapter_ch{N} 与 SSE phase 同源（后端 GET /api/report-outline/{agentId}）。
  // 数据带 key 存储：切换会话那一帧（effect 重跑前）不会把上一个 agent 的章节误用到当前会话。
  const agentKey = agent?.agentId ?? '';
  // F2（v5 §3.3）：自由写作的章节在 confirm_outline 冻结后才确定 → report-outline 必须带会话 id
  // 才能返回该会话的 L3/L2 章节。存量场景（def 有静态 sections）后端忽略该参数，行为不变。
  const sessionId = thread?.id ?? '';
  const [liveState, setLiveState] = useState<{
    key: string;
    chapters: WritingChapter[];
    outlineStatus?: 'draft' | 'frozen';
    /** 自由写作报告主题（L2 researchOverview.subject）——中栏标题用它，
     *  不用会话标题（会话标题是用户原话，可能是「深入浅出的研究一下[X]，并总结发现。」这类模板句）。 */
    subject?: string;
  } | null>(null);

  // W1.5-FixD 扩搜按钮预填：点击「扩大搜索」只把请求填进聊天输入框（不执行），
  // 用户补充主题后发送——DeepAgent 对话为唯一处理入口（修历史会话 404/入口碎片化）。
  const [expandPrefill, setExpandPrefill] = useState<{ text: string; ts: number } | null>(null);
  const prefillExpandRequest = useCallback(
    (text: string) => setExpandPrefill({ text, ts: Date.now() }), []);

  // 选中引用预填（2026-09-27）：中栏正文选段 →【章 · 节号】"选文" 填进聊天输入框（不发送），
  // 光标停在后面，用户补一句修改要求发送——走既有对话→意图路由→search_report/revise_section 链，后端零改动。
  // 定位三形态（2026-09-27 用户实测补：跨节选段只记起点，DeepAgent 猜错另一节）：
  //   同节        【第2章 公司分析 · 1.3.3】
  //   同章跨节    【第2章 公司分析 · 1.3.3~1.3.4】
  //   跨章        【第2章 公司分析 · 2.4】～【第3章 风险提示 · 3.1】
  const [citePrefill, setCitePrefill] = useState<{ text: string; ts: number } | null>(null);
  const handleSelectionQuote = useCallback((q: SelectionQuote) => {
    const secStart = q.sectionNo ? ` · ${q.sectionNo}` : '';
    let loc: string;
    if (q.chapterEndTitle) {
      const secEnd = q.sectionEnd ? ` · ${q.sectionEnd}` : '';
      loc = `【${q.chapterTitle}${secStart}】～【${q.chapterEndTitle}${secEnd}】`;
    } else if (q.sectionEnd && q.sectionEnd !== q.sectionNo) {
      loc = `【${q.chapterTitle}${secStart}~${q.sectionEnd}】`;
    } else {
      loc = `【${q.chapterTitle}${secStart}】`;
    }
    setCitePrefill({ text: `${loc}"${q.text}"\n`, ts: Date.now() });
  }, []);
  // 两个预填源共用 ChatContainer.prefillRequest（按 ts 取最新；扩搜按钮已隐藏，常态只有选段源）
  const chatPrefill = (expandPrefill?.ts ?? 0) >= (citePrefill?.ts ?? 0) ? expandPrefill : citePrefill;

  // 在途写作探针=control/status（断流兜底场景 daemon 保底写作中 isStreaming 假性归零，防
  // 误触发闲时联想）。hook 本体挂到下方「接下来」行推导之后（exclude/stage 依赖 nextStep）。
  const checkWritingInProgress = useCallback(async () => {
    const st = await getReportStatus(sessionId);
    return st?.controlState === 'RUNNING' || st?.controlState === 'PAUSED';
  }, [sessionId]);
  useEffect(() => {
    if (!agentKey) {
      setLiveState(null);
      return;
    }
    let alive = true;
    getOrFallback<{ agentId?: string; chapters?: WritingChapter[]; outlineStatus?: 'draft' | 'frozen'; subject?: string }>(
      `/api/report-outline/${encodeURIComponent(agentKey)}`
        + (sessionId ? `?sessionId=${encodeURIComponent(sessionId)}` : ''),
      {},
    ).then((d) => {
      const chs = (d.chapters ?? []).filter((c) => !!c && typeof c.id === 'string' && typeof c.label === 'string');
      if (alive && chs.length > 0) setLiveState({ key: agentKey, chapters: chs, outlineStatus: d.outlineStatus, subject: d.subject });
    });
    return () => { alive = false; };
  }, [agentKey, sessionId, outlineTick]);

  // 骨架在对话里被 propose_outline 改写后，rail 必须跟着刷新——否则用户看到的是**挂载那一刻**
  // 的旧骨架（2026-10-09 用户实测「对不上」：rail 显示 6 章，对话里已经在往 3 章缩）。
  // outlineTick 此前声明了却从未被 set 过，上面那个 effect 等于只在挂载/换会话时跑一次。
  // 触发口径：非流式时消息条数一变就刷（一轮回复结束 = propose_outline 已落库）；
  // 流式期间不刷——半成品骨架没意义，且会高频打接口。
  const outlineSyncArmed = useRef(false);
  useEffect(() => {
    if (!outlineSyncArmed.current) { outlineSyncArmed.current = true; return; }   // 跳过挂载那次（上面已取）
    if (isStreaming) return;
    setOutlineTick((t) => t + 1);
  }, [messages.length, isStreaming]);

  // 写作期刷新（2026-10-10）：报告名与大纲徽标都要在**写作期间**就位，不能等轮结束。
  // ① 存量报告名：report_subject 由 start_report 受理时落库，落在本轮写作期间；
  // ② 大纲徽标：!855 的刷新挂在「轮结束」，而确认与写作在**同一轮**（confirm_outline 后
  //    立刻开写）→ 写作全程徽标都停在「待确认」（用户实测：已经在写第三章了，徽标还是待确认）。
  // 触发口径：任一首个写作期消息出现即刷一次。用「出现」而非「条数变化」：这些消息按 phase
  // 幂等 upsert，条数不一定变；且不依赖 isStreaming。没启动过报告的会话不触发，逐字不变。
  //
  // ⚠ 2026-10-12 用户实测**仍未锁定**（会话已在写、左栏徽标还是「待确认」）。两个叠加原因：
  //   ① 判据太窄——只认 chapter_ch*/chapter_outline_*，而开写后**先到的是 retrieval_ch0（检索卡）
  //      与 progress_chN（撰写中卡片）**，章节相位要等 poll 才出现；这个窗口里判据不成立。
  //   ② 一次性 useRef 守卫——首次触发若赶上接口回包仍是 draft（或回包失败被 getOrFallback
  //      吞成 {} → 章节为空 → 不 setLiveState），就再没有第二次机会。
  //   修法：判据放宽到**整个写作家族**（与 useStreamAccumulator 的 WRITING_FAMILY 同源 + retrieval），
  //   并改用**本地即时判定**——「写作已发起 ⟺ 大纲已冻结」是流程不变式（confirm_outline 先冻结
  //   再开写），徽标不必等接口回包（接口仍照常重取，供章节/报告名/小节等权威数据）。
  const writingStarted = messages.some((m) => typeof m.phase === 'string'
    && (m.phase.startsWith('progress') || m.phase.startsWith('chapter') || m.phase.startsWith('retrieval')));
  const subjectSyncArmed = useRef(false);
  useEffect(() => {
    if (!writingStarted || subjectSyncArmed.current) return;
    subjectSyncArmed.current = true;
    setOutlineTick((t) => t + 1);
  }, [writingStarted]);

  // 侧栏「重命名」改了报告名（2026-10-10）：侧栏显示的是 report_subject，改它只更新了会话缓存；
  // 中栏报告名走 report-outline 的 subject（还带自由写作 L2 回落），两条数据源不同 →
  // 这里按会话缓存的 report_subject 变化再刷一次，让中栏跟上侧栏（否则要等下一轮对话结束才同步）。
  // 挂载那次也刷一次，无害（上面那个 effect 本来就会取）。
  const threadReportSubject = thread?.report_subject ?? null;
  useEffect(() => {
    setOutlineTick((t) => t + 1);
  }, [threadReportSubject]);

  const chapterDefs = (liveState && liveState.key === agentKey) ? liveState.chapters : writing.chapters;
  const chapterOrder = useMemo(() => chapterDefs.map((c) => c.id), [chapterDefs]);
  const labelOf = (phase: string | null | undefined): string => {
    if (!phase) return '';
    return chapterDefs.find((c) => c.id === phase)?.label || phase;
  };

  const progressBubble = writing.renderers?.progress;
  const chapterBubble = writing.renderers?.chapter;
  const resultBubble = writing.renderers?.result;
  const TraceCard = writing.cards?.trace;
  // 碎片定制卡优先：声明 cards.explainability/rating/qa 用碎片卡，否则用框架内置真数据卡
  const CustomExplainabilityCard = writing.cards?.explainability;
  const CustomRatingCard = writing.cards?.rating;
  const CustomQaCard = writing.cards?.qa;
  // 正文渲染:碎片显式 renderBody 优先(如 EDD 值匹配回填);未声明但声明了溯源卡
  // (cards.trace)的碎片——即编排自动碎片——缺省用 CitedReportBody,正文 [来源：X]
  // 注记角标化,点击经 TraceFocusContext 跳溯源页签定位。两者皆无则纯 Markdown,零变化。
  const RenderBody = writing.renderBody ?? (writing.cards?.trace ? CitedReportBody : undefined);
  const exportFilename = writing.export?.filename ?? '报告.pdf';
  // 剥掉已知扩展名得到基础名，按所选格式拼回（如 '投价报告.pdf' → '投价报告.docx'）
  const exportBase = exportFilename.replace(/\.(pdf|docx|md)$/i, '');
  const exportEndpoint = writing.export?.endpoint ?? '/api/report/{tid}/export';
  const exportFormats: ReportFormat[] = writing.export?.formats ?? ['pdf', 'docx', 'md'];

  /** 从响应头 Content-Disposition 取文件名（兼容 RFC 5987 的 filename*=UTF-8'' 与普通 filename=）。 */
  const filenameFromHeader = (cd?: string): string | null => {
    if (!cd) return null;
    const star = /filename\*=UTF-8''([^;]+)/i.exec(cd);
    if (star) {
      try { return decodeURIComponent(star[1].trim()); } catch { return null; }
    }
    const plain = /filename="?([^";]+)"?/i.exec(cd);
    return plain ? plain[1].trim() : null;
  };

  // 可解释性 badge：事件总数（页签右上角小计数；与 ExplainabilityCard 各自请求 event-log，幂等只读）
  // refreshKey：切到质检/可解释性页签时自增 → 重新拉取（EDD「质检一下」会话中途写事件需同步刷新）
  const explainability = useExplainability(thread?.id, thread?.agent_type ?? undefined, explainRefresh);
  // badge 分区：质检页签 = QA 白名单事件数（随 QA_EVENT_TYPES 常量走，新增 QA 事件类型免改此处）；
  // 可解释性 = 总数 − QA（每项 ?? 0 防 counts 稀疏 map 出 NaN）
  const qaCount = QA_EVENT_TYPES.reduce((sum, t) => sum + (explainability.counts?.[t] ?? 0), 0);
  const nonQaCount = (explainability.total ?? 0) - qaCount;
  // P0a 质检徽标三态：未质检灰签 / 质检中 spinner / 已质检最新批次最差态计数（判据与风险带单源，
  // 见 QaTabBadge）。替换原「qaCount>0 才渲染」计数——从未质检与无徽标从此可辨（MINOR9）。
  const qaTabBadge = qaTabState(explainability.events, qaRequested && isStreaming);

  // ── 「接下来」行派生（spec《接下来行合并》v3 §2.1/§2.5）──
  // 评分账本读回：refreshKey=streamEndTick——流结束沿重查（评分/修订/优化轮跑完 events/result
  // 已落库，行随之推进；rated=result!=null，hook 已把后端空占位归一 null）。
  const rating = useRatingResult(thread?.id, thread?.agent_type ?? undefined, streamEndTick);
  // 优化中心入口可用（§2.1 optCenterAvailable）：消息流存在 anchor=optimization_center 组
  //（quickActions 渲染态，刷新即失——与今日正文按钮同寿命，挂未决#6）；agentId=最新组组级值
  // ?? thread.agent_type ?? null（QuickActions.tsx:81 面板同惯例）。
  let optCenterAvailable = false;
  let optimizeListAvailable = false;
  let optCenterGroupAgentId: string | null = null;
  for (const m of messages) {
    for (const g of m.quickActions || []) {
      if (g.anchor === 'optimization_center') { optCenterAvailable = true; optCenterGroupAgentId = g.agentId ?? null; }
      // S3（P2-①）：optimize_list 组在场=清单已生成待确认——行 9 主行动变体「执行优化清单」
      //（渲染态，刷新即失；执行词复用组内 confirm_all message，case 'execList'）
      if (g.anchor === 'optimize_list') { optimizeListAvailable = true; }
    }
  }
  // 动作状态机（生成隔离拍板②：全由现成信号派生，LLM 永不生成动作）——10 行状态表覆盖
  // 质检→优化→复检→评分→修订→复评全生命周期，stage 随行派生供问句引导。
  const nextStep = nextStepActions({
    writingStarted,
    isStreaming,
    qa: qaTabBadge,
    qaEvents: explainability.events,
    rating: { enabled: rating.ratingEnabled, rated: rating.result != null, events: rating.events },
    optCenterAvailable,
    rewritePlanAvailable: rewritePlanFresh(rating.events), // S2 镜像 chip 门控（#42 P6，持久事件派生刷新不失）
    optimizeListAvailable, // S3 行 9 主行动变体（P2-①，optimize_list 组在场渲染态）
  });
  // 闲时联想（问句组，spec 2026-10-13 + v3 §2.4 三参扩展）：流结束且无未消费动线气泡时
  // 出 ≤3 条候选问句，与动作 chips 同行渲染（NextStepRow）；excludeActions/stage fetch 时
  // 快照进 body（后端规则 5 防复述+规则 6 阶段引导）；pendingGroupFilter=dropWritingViewQuickActions
  //（拍板⑧状态级+P3⑤ 项级同源过滤——与 ChatContainer 渲染所见一致，组滤空=联想照常弹）
  //——§2.7 收敛后状态级组不再抑制问句。sendWithClear 统一换给 ChatContainer.onSend：任何
  // 手动发送（打字/chip/动线按钮/面板行操作）即清场。
  const {
    suggestions: idleSuggestions, loading: idleLoading, dismissed: idleDismissed,
    onDismiss: onIdleDismiss, sendSuggestion, sendWithClear,
  } = useIdleSuggestions({
    threadId: sessionId, messages, isStreaming, send, checkWritingInProgress,
    excludeActions: nextStep.actions.map((a) => a.label),
    stage: nextStep.stage,
    // S4《猜你想问消费处理状态》：已处理 finding 摘要（QA_OPTIMIZE/QA_DISMISS 事件 artifact
    // 单一事实源提取）快照进 body.handled——后端规则 7 勿再推荐同主题问句，根修「猜了又猜」
    handled: extractHandledTopics(explainability.events),
    pendingGroupFilter: dropWritingViewQuickActions,
  });
  // qa 动作执行体（v3「接下来」行 qa chip，经 handleNextAction 调用）：
  // 发「质检一下」留在对话页看播报（#37 用户拍板不自动切质检页签，页签徽标仍按事件流转，
  // 想看再手动点）——LLM 语义路由触发 CheckReportQualityTool，四场景通，服务端零改动。
  const runQa = () => {
    setQaRequested(true);
    setExplainRefresh((n) => n + 1);
    sendWithClear('质检一下'); // 手动发送=清场联想行（清场三时机①，spec 2026-10-13）
  };
  // P3③ 页签 ⚡/🙈 停用（spec《操作收编》决策点③「停用不删」）：QaCard 不传 onFindingAction
  // → EventFlowCard 行内操作按钮组整组不渲染（:50-52 既有设计），📍定位保留；单点操作收编
  // 进优化中心面板（P3① 行级 ⚡/🙈，F-id 直发）。API 全链保留可回摆（P6 桥接同款哲学）——
  // 恢复=重传 sendFindingAction 回调（原实现见本提交父代 :431-439）。

  // 「接下来」行动作执行映射（spec v3 §2.3——发送词≠文案契约：触发词锚在发送词上，chip 文案
  // 可自由；动作 chip 点击不走 hasDraft 分流=明确执行意图直发）。isStreaming 守卫兜底
  //（sendFindingAction 同款 warning；常态不可达——流式期间 NextStepRow 整行已隐藏）。
  const handleNextAction = (key: NextStepActionKey) => {
    if (isStreaming) {
      message.warning('正在处理上一条指令，请稍候');
      return;
    }
    switch (key) {
      case 'qa':
        runQa(); // 复用既有执行体原样（发送+账本刷新；#37 不切页签，留在对话页）
        break;
      case 'optimize':
        sendWithClear('按质检结果优化'); // QualityOptimizeTool 阶段1，确认制清单零修改
        break;
      case 'execList': {
        // S3 清单确认期执行（P2-①）：复用 optimize_list 组 confirm_all 的 action.message——
        //「一键修正 第1项、…」全序号形态命中确定性路由 executeDeterministicOptimize（序号经
        // 清单快照 resolveRefs 重放，与正文/面板同源零新执行体）。chip 出现条件=组在场正常
        // 必有 message；回退走常规优化（重新生成清单）防御数据不一致。
        const msg = latestGroupMessage(messages, 'optimize_list', 'confirm_all');
        sendWithClear(msg || '按质检结果优化');
        break;
      }
      case 'rate':
      case 'reRate':
        sendWithClear('评一下分'); // 复评=重跑评分；正文已变自动 QA_REFRESHED 过闸 #755
        break;
      case 'reQa':
        sendWithClear('质检一下'); // 真身门重跑 quality_findings，旧 optimize 信号随新真质检批过期
        break;
      case 'revise':
        sendWithClear('按评分建议生成修改意见'); // QuickActionBuilder:159 锚逐字（spec v3 修正）
        break;
      case 'rewriteNow': {
        // S2 镜像 chip（#42 P6）：发送词优先复用会话内 rewrite_plan 组 action.message——
        // 意见序号+planFp 指纹是 DeepAgent 唯一转录材料（CreateRewritePlanTool:209），与正文
        // 按钮同执行动线。同 anchor 新组替换旧组：遍历序后写覆盖=取最新组。组退场（渲染态
        // 刷新即失）回退模板话术——LLM 语义路由可从历史播报转录指纹；捞不到则 start_report
        // planFp 对版门拒绝（fail-safe：错执行比不执行糟，指纹门有意为之）。
        let planMsg: string | undefined;
        for (const m of messages) {
          for (const g of m.quickActions ?? []) {
            if (g.anchor === 'rewrite_plan') {
              const a = g.actions.find((x) => x.id === 'rewrite_now');
              if (a?.message) planMsg = a.message;
            }
          }
        }
        sendWithClear(planMsg || '按重写意见定向重写');
        break;
      }
      case 'ratingTab':
        setActiveCard('rating'); // 纯前端导航，不发消息
        break;
      case 'optCenter':
        // 纯前端只读面板，不发消息（QuickActions.tsx:82-91 同款）
        useOptimizationCenterStore.getState().openPanel(optCenterGroupAgentId ?? thread?.agent_type ?? null);
        break;
      case 'export':
        handleExport(exportFormats[0]); // 复用既有导出处理器，不发消息
        break;
    }
  };

  // 卡片显隐谓词（per-key 显式 map——此前是嵌套三元链，新增卡片易走错分支；TS 也无无穷举检查）。
  // hideUndeclaredCards(默认 false) 为 true 时按谓词过滤，false/未声明 → 全部卡片恒显示。
  //   trace ← cards.trace；explainability ← writing.explainability 或 cards.explainability；
  //   qa ← writing.qa 或 cards.qa；rating ← writing.rating 或 cards.rating。
  //   运行时兜底 manifest(MainView) 按能力勾选置开关（思维链并入可解释性、质检跟 quality_gate、评分跟 rating）。
  const CARD_VISIBLE: Record<CardKey, (w: WritingManifest) => boolean> = {
    chat: () => true,
    trace: (w) => !!w.cards?.trace,
    explainability: (w) => !!w.explainability || !!w.cards?.explainability,
    qa: (w) => !!w.qa || !!w.cards?.qa,
    rating: (w) => !!w.rating || !!w.cards?.rating,
  };
  const WORKSPACE_CARDS = ([
    { key: 'chat' as const, label: '对话', icon: <MessageOutlined /> },
    { key: 'trace' as const, label: '溯源', icon: <FileSearchOutlined /> },
    // 思维链并入可解释性：页签由 thought 改名，内容=思维链/仲裁冲突事件流（event_log 真数据）
    { key: 'explainability' as const, label: '可解释性', icon: <NodeIndexOutlined /> },
    // 质检独立页签：QA gate 事件流（章级/报告级/规则判定），从可解释性拆出（QaCard 接 event_log）
    { key: 'qa' as const, label: '质检', icon: <SafetyCertificateOutlined /> },
    { key: 'rating' as const, label: '评分', icon: <TrophyOutlined /> },
  ] as const).filter((c) => c.key === 'chat'
    || !writing.hideUndeclaredCards
    || CARD_VISIBLE[c.key](writing));

  // 标题栏公共样式:与 Sidebar 用户信息容器高度对齐(顶部三栏一条线)
  const COLUMN_HEADER_STYLE: React.CSSProperties = {
    height: 64, boxSizing: 'border-box', padding: '0 16px',
    borderBottom: '1px solid var(--sem-divider)',
    display: 'flex', alignItems: 'center', justifyContent: 'space-between',
    flexShrink: 0, background: 'var(--sem-band-bg)',
  };

  // 报告导出（中栏标题栏下拉按钮，支持 Word/PDF/Markdown 三种格式）
  const handleExport = async (format: ReportFormat) => {
    if (!thread?.id || exporting) return;
    setExporting(true);
    try {
      let endpoint = exportEndpoint.replace('{tid}', thread.id);
      // 旧碎片自定义端点(如 /export-pdf)保持原路径；新默认端点 /export 走 ?format= 参数
      if (!endpoint.endsWith('/export-pdf')) {
        endpoint += (endpoint.includes('?') ? '&' : '?') + 'format=' + format;
      }
      // ⚠️ 导出必须单独放宽超时：axios 实例默认 timeout=15000，而导出要跑 Pandoc + PDF 渲染，
      // 大报告（几十章）轻松超 15s——超时后前端原本只 console.error，界面无任何提示，
      // 用户会以为「点了没反应」。120s 是有界兜底（不用 0=不超时，那会让请求挂住一直转圈）。
      const resp = await request.post(endpoint, null, { responseType: 'blob', timeout: 120000 });
      // 文件名**以服务端 Content-Disposition 为准**：后端按报告名生成（report_subject → 会话标题 →
      // 场景名）并做了文件名安全化。⚠️ 必须显式设 a.download——blob URL 不会带上响应头，
      // 不设浏览器就拿不到服务端给的名字。原实现写死碎片配置的 exportFilename（=智能体名
      // 「尽调报告智能体.pdf」），与报告名无关，用户实测下载出来就是智能体名。
      // 回落（取不到响应头时）：报告名（report-outline 的 subject，自由写作 L2 回落也在里面）
      // → 会话缓存里的报告名 → 碎片配置名。
      const serverName = filenameFromHeader(
        (resp.headers as unknown as Record<string, string> | undefined)?.['content-disposition']);
      const liveSubject = liveState?.key === agentKey ? liveState.subject : undefined;
      const base = (serverName || liveSubject || thread.report_subject || exportBase)
        .replace(/\.(pdf|docx|md)$/i, '');
      const url = URL.createObjectURL(resp.data);
      const a = document.createElement('a');
      a.href = url;
      const ext = format === 'docx' ? 'docx' : format === 'md' ? 'md' : 'pdf';
      a.download = `${base}.${ext}`;
      a.click();
      URL.revokeObjectURL(url);
    } catch (e) {
      console.error('Report export failed', e);
      // 不再静默：超时/失败要给用户可见反馈（原实现只打 console，界面无提示=像没反应）
      message.error('导出失败，请稍后重试');
    } finally {
      setExporting(false);
    }
  };

  // 按 phase 收集所有 chapter 消息,用于左栏分章展示。
  // 兜底:非标准 phase 先规范化到 chapter_chN,裸 chapter 按消息顺序填入下一个空槽。
  const chapterMap = new Map<string, Message>();
  let bareFallbackIdx = 0;
  for (const m of messages) {
    if (m.role !== 'assistant' || !m.phase?.startsWith('chapter')) continue;
    if (m.phase?.startsWith('chapter_outline_')) continue; // 子节标题,不进 chapterMap
    const canonical = normalizeChapterPhase(m.phase);
    if (canonical === null) {
      while (bareFallbackIdx < chapterOrder.length && chapterMap.has(chapterOrder[bareFallbackIdx])) {
        bareFallbackIdx++;
      }
      if (bareFallbackIdx < chapterOrder.length) {
        chapterMap.set(chapterOrder[bareFallbackIdx], m);
        bareFallbackIdx++;
      } else {
        chapterMap.set(m.phase, m);
      }
    } else if (canonical === m.phase) {
      chapterMap.set(m.phase, m);
    } else {
      chapterMap.set(canonical, m);
    }
  }

  // 章节完成判据:内容非空且【非流式撰写中】(后端 chapter done 才发 phase_event=done→streaming=false;
  // phase_event 不落库,刷新后 DB 消息无 streaming 字段=undefined,靠 content 非空恢复完成态)。
  // 不能只看 content 非空——流式期间正文逐 token 增长,会提前打勾(test111 并行写作时尤为明显)。
  // 2026-10-12 修：判据抽到 streamPhaseRules.progressDonePhases 并补上【排除本轮待重写(stale)】——
  // 重写轮发起瞬间所有章都有上一轮正文且非流式 → 旧判据让 allChaptersDone=true → 每个章气泡
  // 显示「✓ 已完成」，等各章真正开写才变回转圈（报障：发起写作的瞬间还在检索就打勾）。
  const progressDone = progressDonePhases(messages);
  // 子节标题:从 chapter_outline_chN 消息收集,含层级信息
  const subSectionsMap = new Map<string, { text: string; level: number }[]>();
  for (const m of messages) {
    if (m.phase?.startsWith('chapter_outline_ch')) {
      const ch = m.phase.replace(/^chapter_outline_ch/, '');
      const n = ch.replace(/^ch/, '');
      const parsed = parseSubSectionsWithLevel(n, m.content || '');
      if (parsed.length > 0) subSectionsMap.set('chapter_ch' + ch, parsed);
    }
  }
  // 待确认态（L2 草案）没有 chapter_outline_chN —— 那个相位只在开写后才产生，此前 rail 上
  // 一个小节都看不到（2026-10-09 用户实测「没有子章节」）。此时小节来自 report-outline 的
  // subs 字段。**开写后以消息为准**（它含 backfillOutlineTitles 校准过的真实标题），故只补缺。
  for (const c of chapterDefs) {
    if (subSectionsMap.has(c.id)) continue;
    const subs = c.subs;
    if (Array.isArray(subs) && subs.length > 0) {
      const n = c.id.replace(/^chapter_ch/, '');
      const parsed = parseSubSectionsWithLevel(n, subs.join('\n'));
      if (parsed.length > 0) subSectionsMap.set(c.id, parsed);
    }
  }

  // 所有章节都 done 时,progress 消息也视为完成
  const allChaptersDone = chapterOrder.length > 0 && chapterOrder.every((phase) => progressDone.has(phase));
  const chapterMsgs: { phase: string; message: Message | null }[] = chapterOrder.map((phase) => ({
    phase,
    message: chapterMap.get(phase) || null,
  }));
  const knownPhases = new Set(chapterOrder);
  for (const [phase, message] of chapterMap) {
    if (!knownPhases.has(phase)) {
      chapterMsgs.push({ phase, message });
    }
  }

  const chapters: Chapter[] = useMemo(
    () =>
      chapterMsgs.map(({ phase, message }) => ({
        id: phase,
        label: labelOf(phase),
        content: message?.content || '',
        streaming: message ? (!!message.streaming && !progressDone.has(phase)) : false,
        // stale(重写轮"待重写")：该章是上一轮完成、本轮还没轮到——不显示绿✓。
        // 消息级 stale 标记由 MainView 消费 chapter_chN phase_event=stale 打上（不碰正文内容），
        // 该章真正开写时内容更新自动清除。
        stale: message?.stale === true,
        // done 判据收紧：必须有正文内容(content 非空)且非 streaming，或显式 progressDone。
        // stale(待重写)优先短路——它是上一轮内容，无论 progressDone 是否含本 phase 都不算本轮完成。
        // 检索/大纲阶段的空占位 chapter_chN(content 空、streaming 占位)不算 done——
        // 避免重写时旧正文残留或占位 streaming=false 误判打勾。
        done: message ? ((message.stale === true) ? false
          : ((!!(message.content || '').trim() && !message.streaming) || progressDone.has(phase))) : false,
      })),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [chapterMsgs, progressDone]
  );

  // 当前激活的章节:按 chapterOrder 顺序查找最后一个仍在 streaming 的章节
  const activeChapter = chapters.find((c) => c.streaming) || null;
  const activeChapterPhase = activeChapter?.id || null;

  // 右栏消息:章节正文进左栏报告区;空占位 assistant 消息跳过;progress* 保留自然位置
  // 裸 phase==='progress'(通用检索/写作/组装三步提示,标题"回复")与具体 progress_chN/章节状态卡重复,过滤掉
  // phase==='result'("报告已生成完成"文字气泡)不展示——完成态信号由 result 的 phase_event=done 驱动,
  // 不依赖这条气泡渲染;DeepAgent 写完会另发 dialogue 人话通知。保留 result phase 的 done 信号(不过滤 phase_event)。
  const chatMsgs: Message[] = [];
  for (const m of messages) {
    if (m.phase?.startsWith('chapter')) continue;
    if (m.phase === 'progress') continue;
    if (m.phase === 'result') continue;
    // !591 物理整合：检索卡片流不独立成卡，嵌入对应章节的 progress 气泡展开体（见 renderMessage）
    // 例外：retrieval_ch0=公共检索（2026-09-23 回转⑧拍板）——无 progress_ch0 气泡可嵌，独立成卡
    if (m.phase?.startsWith('retrieval') && m.phase !== 'retrieval_ch0') continue;
    if (m.role === 'assistant' && m.phase == null && !(m.content || '').trim()) continue;
    chatMsgs.push(m);
  }
  // 最新一条 progress 气泡引用:只有它默认展开,历史 progress 气泡收起
  let latestProgressMsg: Message | null = null;
  for (const m of chatMsgs) {
    if (m.phase?.startsWith('progress')) latestProgressMsg = m;
  }
  // 最新一条 dialogue 引用：默认展开，历史长 dialogue 默认收起（折叠）
  let latestDialogueMsg: Message | null = null;
  for (const m of chatMsgs) {
    if (m.phase === 'dialogue') latestDialogueMsg = m;
  }

  // 动态滚底：dialogue 回复刚流完（streaming true→false）→ 过 2 秒把进度气泡拉回视野。
  // 不依赖 phase_event=done：对话回答场景后端不发 dialogue done（仅 result 发），见 MainView onDone 注释。
  // 回答完自动回到章节进度，有先后节奏不抢位置（用户问问题时别把进度卡顶走）。
  const lastDialogue = [...messages].reverse().find((m) => m.phase === 'dialogue');
  const lastDialogueStreaming = !!lastDialogue?.streaming;
  useEffect(() => {
    const wasStreaming = prevDialogueStreamingRef.current;
    prevDialogueStreamingRef.current = lastDialogueStreaming;
    // streaming true→false 跳变 = 回复刚流完，2s 后滚底把章节进度拉回视野
    if (wasStreaming && !lastDialogueStreaming) {
      const timer = setTimeout(() => setScrollTick((t) => t + 1), 2000);
      return () => clearTimeout(timer);
    }
  }, [lastDialogueStreaming]);

  // 章节进展气泡(progress_chN)内容增长时强制滚底：写作中"撰写中/已完成N字"持续更新，
  // 让用户始终看到最新进度。防抖 600ms：高频 token 增量不逐次抖动，停顿后滚一次到底。
  const latestProgressContent = latestProgressMsg?.content || '';
  useEffect(() => {
    const len = latestProgressContent.length;
    if (len > prevProgressLenRef.current) {
      prevProgressLenRef.current = len;
      const timer = setTimeout(() => setScrollTick((t) => t + 1), 600);
      return () => clearTimeout(timer);
    }
    prevProgressLenRef.current = len;
  }, [latestProgressContent]);

  // !591 物理整合：该章检索卡片消息（retrieval_chN 每章一条，重写轮后写覆盖）+
  // 每章最新一条 progress_chN（卡片只挂最新气泡，历史轮气泡不重复挂）
  const retrievalByChapter = useMemo(() => {
    const map = new Map<string, Message>();
    for (const m of messages) {
      const mt = m.phase?.match(/^retrieval_ch(\d+)$/);
      if (mt) map.set(mt[1], m);
    }
    return map;
  }, [messages]);
  const lastProgressByPhase = useMemo(() => {
    const map = new Map<string, Message>();
    for (const m of messages) {
      if (m.role === 'assistant' && m.phase && /^progress_ch\d+$/.test(m.phase)) map.set(m.phase, m);
    }
    return map;
  }, [messages]);

  const renderMessage = (msg: Message) => {
    if (msg.role === 'user') return (
      <div style={{ marginBottom: 8, display: 'flex', justifyContent: 'flex-end' }}>
        <div style={{ maxWidth: '80%', padding: '7px 12px', borderRadius: '18px 18px 4px 18px', background: 'var(--sem-primary-tint)', color: 'var(--sem-text-strong)', fontSize: 14, lineHeight: 1.4, whiteSpace: 'pre-wrap', wordBreak: 'break-word' }}>
          {msg.content}
        </div>
      </div>
    );
    // dialogue（DeepAgent 人话回复）：整体 Markdown 渲染，历史长消息折叠（最新/streaming 展开）
    if (msg.phase === 'dialogue') {
      return <DialogueBubble msg={msg} isLatest={msg === latestDialogueMsg} />;
    }
    // 思考气泡（批3 step3）：写作等待期流式展示上游 reasoning_content 原文（折叠、不落库）。
    // 通用能力直接走框架层，不经碎片渲染器调度——新发布智能体免碎片即得（用户 2026-09-10 拍板）。
    if (msg.phase === 'thinking') {
      return <ThinkingBubble msg={msg} />;
    }
    // 检索卡片流（MR-A → !591 物理整合）：不独立渲染，作为 extra 嵌入对应章节 progress 气泡
    // （retrieval 分支已随 chatMsgs 过滤移除；standalone 渲染仅存于非写作视图兜底，不在本组件）
    // 公共检索卡片（2026-09-23 回转⑧拍板）：retrieval_ch0 独立成卡（无章气泡可嵌），
    // 渲染在章节 progress 气泡序列中（受理/公共检索期即出现，用户不再干等）
    if (msg.phase === 'retrieval_ch0') {
      return <RetrievalProcessCard msg={msg} onExpandRequest={prefillExpandRequest} />;
    }
    if (msg.phase?.startsWith('progress')) {
      const Bubble = (progressBubble || DefaultBubble) as React.ComponentType<WritingBubbleProps>;
      // 该章检索卡片组只挂本章最新一条 progress 气泡（历史轮气泡不重复挂）
      const chNum = msg.phase.match(/progress_ch(\d+)/)?.[1];
      const retrievalMsg = chNum ? retrievalByChapter.get(chNum) : undefined;
      const isLastForPhase = chNum ? lastProgressByPhase.get('progress_ch' + chNum) === msg : true;
      const extra = chNum && isLastForPhase && retrievalMsg
        ? <RetrievalProcessCard msg={retrievalMsg} embedded onExpandRequest={prefillExpandRequest} />
        : undefined;
      return <Bubble msg={msg} title={progressTitle(chapterDefs, msg, allChaptersDone)} allDone={allChaptersDone} latest={msg === latestProgressMsg} extra={extra} />;
    }
    if (msg.phase?.startsWith('chapter')) {
      // 碎片自带 chapter 渲染器优先；未声明时用框架级 WritingChapterBubble（溯源角标化），
      // messages/thread 透传供 CitedReportBody 提取溯源池——中右两栏同口径。
      const Bubble = (chapterBubble || WritingChapterBubble) as React.ComponentType<WritingChapterBubbleProps>;
      return <Bubble msg={msg} messages={messages} thread={thread} />;
    }
    if (msg.phase?.startsWith('result')) {
      const Bubble = resultBubble || DefaultBubble;
      return <Bubble msg={msg} />;
    }
    const Bubble = resultBubble || DefaultBubble;
    return <Bubble msg={msg} />;
  };

  return (
    <TraceFocusContext.Provider value={{ openTrace, focusCiteId }}>
    <div style={{ position: 'relative', display: 'flex', height: '100%', overflow: 'hidden' }}>
      {/* 中栏:报告结果(暖白底衬出报告纸面卡,FRC UI 2026-10-08) */}
      <div style={{
        flex: `0 0 ${ratio}%`, minWidth: 360,
        borderRight: '1px solid var(--sem-divider)',
        display: 'flex', flexDirection: 'column', background: 'var(--sem-bg-page)',
      }}>
        <div style={COLUMN_HEADER_STYLE}>
          <span style={{ fontSize: 14, fontWeight: 600, color: 'var(--sem-text-strong)' }}>报告结果</span>
          {allChaptersDone && thread?.id && (
            <Dropdown
              trigger={['click']}
              disabled={exporting}
              menu={{
                items: exportFormats.map((f) => ({
                  key: f,
                  label: f === 'docx' ? 'Word 文档' : f === 'md' ? 'Markdown' : 'PDF 文档',
                })),
                onClick: ({ key }) => handleExport(key as ReportFormat),
              }}
            >
              <button
                disabled={exporting}
                style={{
                  padding: '4px 12px', fontSize: 12,
                  border: '1px solid var(--sem-primary)', borderRadius: 4,
                  background: exporting ? 'var(--sem-primary-soft)' : 'var(--sem-primary)',
                  color: '#fff', cursor: exporting ? 'wait' : 'pointer',
                }}
              >
                {exporting ? '导出中…' : '下载'}
                <DownOutlined style={{ fontSize: 10, marginLeft: 4 }} />
              </button>
            </Dropdown>
          )}
        </div>
        <div style={{ flex: 1, overflow: 'hidden' }}>
          <ReportPanel
            chapterDefs={chapterDefs}
            chapters={chapters}
            activeChapterId={activeChapterPhase || ''}
            agent={agent?.displayName}
            subSections={subSectionsMap}
            renderBody={RenderBody}
            renderBodyMessages={messages}
            renderBodyThread={thread}
            onSelectionQuote={handleSelectionQuote}
            outlineStatus={writingStarted ? 'frozen' : (liveState?.key === agentKey ? liveState.outlineStatus : undefined)}
            reportSubject={liveState?.key === agentKey ? liveState.subject : undefined}
          />
        </div>
      </div>

      {/* 右栏:工作区 */}
      <div style={{ flex: 1, minWidth: 0, display: 'flex', flexDirection: 'column' }}>
        <div style={COLUMN_HEADER_STYLE}>
          <span style={{ fontSize: 14, fontWeight: 600, color: 'var(--sem-text-strong)' }}>工作区</span>
          {/* 常驻质检入口长在输入框上方「接下来」行（v3 状态机 qa chip，执行体 handleNextAction）；
              完成卡质检按钮保留=加法跳转同一动作 */}
          {onOpenConfig && (
            <button
              onClick={onOpenConfig}
              style={{
                padding: '4px 12px', fontSize: 12,
                border: '1px solid var(--sem-primary)', borderRadius: 4,
                background: 'var(--sem-primary)', color: '#fff', cursor: 'pointer',
              }}
            >
              写作配置
            </button>
          )}
        </div>

        {/* 卡片选择器(FRC UI 2026-10-08:五个标签完整横排一行,选中态浅青底+深青下划线) */}
        <div style={{
          flexShrink: 0,
          display: 'flex', gap: 0, flexWrap: 'nowrap',
          borderBottom: '1px solid var(--sem-divider)',
          background: 'var(--sem-band-bg)',
        }}>
          {WORKSPACE_CARDS.map((card) => {
            const isActive = activeCard === card.key;
            // 切到质检/可解释性页签时自增 refreshKey → useExplainability 重新拉取
            //（EDD「质检一下」在会话中途写 QA 事件，不刷新则 badge/内容与真实账本脱节）；
            // 溯源页签同理自增 traceRefresh → 溯源 badge 重拉(与溯源卡共用 8s TTL 缓存)
            const onClick = () => {
              if (card.key === 'qa' || card.key === 'explainability') setExplainRefresh((n) => n + 1);
              if (card.key === 'trace') setTraceRefresh((n) => n + 1);
              setActiveCard(card.key);
            };
            return (
              <button
                key={card.key}
                onClick={onClick}
                style={{
                  flex: '1 1 0', minWidth: 0,
                  display: 'flex', alignItems: 'center', justifyContent: 'center', gap: 4,
                  padding: '10px 4px',
                  fontSize: 12.5, fontWeight: isActive ? 600 : 400,
                  whiteSpace: 'nowrap',
                  color: isActive ? 'var(--sem-primary)' : 'var(--sem-text-secondary)',
                  background: isActive ? 'var(--sem-primary-tint)' : 'transparent',
                  border: 'none',
                  borderBottom: isActive ? '2px solid var(--sem-primary)' : '2px solid transparent',
                  cursor: 'pointer',
                  transition: 'all 0.2s ease',
                }}
              >
                {card.icon}
                <span style={{ overflow: 'hidden', textOverflow: 'ellipsis' }}>{card.label}</span>
                {/* 溯源 badge:池总条数。仅碎片声明真溯源卡(cards.trace)时挂载——占位 fallback
                    无数据可数,也不给无溯源能力场景新增 citations 请求面 */}
                {card.key === 'trace' && TraceCard && (
                  <TraceTabBadge messages={messages} thread={thread} active={isActive} refreshKey={traceRefresh} />
                )}
                {/* 质检徽标三态（P0a）：未质检灰签/质检中 spinner/已质检最差态计数——恒渲染，
                    不再 qaCount>0 门控（MINOR9：从未质检与无徽标不可辨） */}
                {card.key === 'qa' && <QaTabBadge state={qaTabBadge} />}
                {card.key === 'explainability' && nonQaCount > 0 && (
                  <span style={{
                    fontSize: 10.5, lineHeight: '16px', padding: '0 5px', borderRadius: 8,
                    background: isActive ? 'var(--sem-primary)' : 'var(--sem-border)', color: isActive ? '#fff' : 'var(--sem-text-secondary)',
                  }}>{nonQaCount}</span>
                )}
              </button>
            );
          })}
        </div>

        {/* 卡片内容 */}
        <div style={{ flex: 1, overflow: 'hidden', display: 'flex', flexDirection: 'column' }}>
          {activeCard === 'chat' && (
            <ChatContainer
              messages={chatMsgs}
              onSend={sendWithClear}
              isStreaming={isStreaming}
              onStop={stop}
              onUpload={uploadFile ? (f, onProgress) => uploadFile(f, onProgress).then(() => {}) : undefined}
              renderMessage={renderMessage}
              scrollTick={scrollTick}
              renderInputExtra={modelBar || kbBar ? () => <>{kbBar}{modelBar}</> : undefined}
              renderAboveInput={(ctx) => (
                // 「接下来」行（v3 合并单行）：动作 chips（状态机算出，onAction 直发执行）+
                // 问句 chips（LLM 联想，onPick 按输入框草稿分流——空=直发/有草稿=追加预填）
                <NextStepRow
                  actions={nextStep.actions}
                  suggestions={idleSuggestions}
                  loading={idleLoading}
                  dismissed={idleDismissed}
                  isStreaming={isStreaming}
                  onAction={handleNextAction}
                  onPick={(text) => (ctx.hasDraft ? ctx.appendDraft(text) : sendSuggestion(text))}
                  onDismiss={onIdleDismiss}
                />
              )}
              prefillRequest={chatPrefill}
              quickActionFilter={writingViewQuickActionFilter}
            />
          )}
          {activeCard === 'trace' && (
            TraceCard ? (
              <TraceCard messages={messages} thread={thread} focusCiteId={focusCiteId} />
            ) : (
              <div style={{ flex: 1, display: 'flex', alignItems: 'center', justifyContent: 'center', color: 'var(--sem-text-tertiary)', fontSize: 13 }}>
                <div style={{ textAlign: 'center' }}>
                  <FileSearchOutlined style={{ fontSize: 32, marginBottom: 12, display: 'block' }} />
                  <div>报告生成后可溯源</div>
                </div>
              </div>
            )
          )}
          {activeCard === 'explainability' && (
            CustomExplainabilityCard ? (
              <CustomExplainabilityCard messages={messages} thread={thread} />
            ) : (
              /* defaultView：推导图不支持的场景（derivationSupported=false）默认「过程事件」；
                 用户手动切换（Segmented）永远优先。碎片定制卡（CustomExplainabilityCard）自行处理。 */
              <ExplainabilityCard thread={thread} defaultView={writing.explainabilityDefaultView} />
            )
          )}
          {activeCard === 'rating' && (
            CustomRatingCard ? (
              <CustomRatingCard messages={messages} thread={thread} />
            ) : (
              <RatingCard thread={thread} />
            )
          )}
          {activeCard === 'qa' && (
            CustomQaCard ? (
              <CustomQaCard messages={messages} thread={thread} />
            ) : (
              <QaCard thread={thread} refreshKey={explainRefresh} />
            )
          )}
        </div>
      </div>
    </div>
    </TraceFocusContext.Provider>
  );
}
