import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert, Button, Checkbox, Empty, Input, Modal, Space, Spin, Tag, Typography, message } from 'antd';
import { ReloadOutlined } from '@ant-design/icons';
import { request } from '../services/request';
import { useConversationStore } from '../store/conversationStore';
import { useOptimizationCenterStore } from '../store/optimizationCenterStore';

/**
 * 优化中心面板（C7-T7.2 只读视图 + T7.3 链 A 批执行 + T7.4 链 B 定向重写批，实施方案 §四.2/§六 S3-S4）。
 *
 * 数据源=GET /api/optimization-center（T7.1 聚合 API，只读零新存储）：
 * chainA=阶段1 快照投影的四态可批表（勾选/填值/批执行）/ chainB=最近评分修改意见
 * （T7.4 长出勾选+「按重写意见 … 定向重写」话术；planFp 清单指纹必带，lastExecuted=本计划执行回执）/
 * chainA.lastOptimize=QA_OPTIMIZE 最新批回执（T7.3 逐项账本）。
 *
 * <b>执行通道纪律（spec §四.2 定案）</b>：批执行<b>不造新通道</b>——勾选组合成会话话术
 * 「…确认 F-x F-y，4.8 改成「…」…（批号OB-…）」经 MainView 注册的 sender 走既有 SSE 发送，
 * 服务端仍按 quality_optimize 阶段2 全有-or-无边界①校验执行（预览层展示话术全文=用户确认
 * 载荷而非仅确认意图）。③类未填值不可勾（边界①前端位）。T7.5 源数据项（ADVISORY）长出
 * 「🔎 代查」只读通道与候选值采纳：代查话术走同一 sender（agent 调 refresh_fact_evidence），
 * 候选值采纳=预填值+勾选项——<b>无值仍不可勾</b>，有值即人裁决（执行面升格覆盖通道留账，
 * 系统绝不自动写回源）。
 * B 链同纪律：话术只载<b>序号+清单指纹 RP-…+批号 OB-…</b>，意见原文由服务端按指纹回读
 * REWRITE_PLAN_CREATED artifact（防 LLM 转述漂移）；WHOLE（全篇级）项服务端整次拒收，
 * 前端位=不可勾如实呈；执行后系统只挂「⭐ 复评一下」气泡不自动复评（边界③）。
 *
 * 批号=前端生成 `OB-<13位毫秒>-<8位小写hex>`，LLM 原样转录进 batch_tag（服务端严格词法
 * 校验，词法外宁丢关联）；转录丢失=可感知降级——播报回显实际入账批号，本面板 lastOptimize
 * 区块做本地比对提示。呈现纪律与后端对齐：「不可读」与「真为零」分开呈；STALE 只提示。
 */

/** SuggestionRecord 契约（后端 record 序列化，读侧透传） */
interface SuggestionView {
  source: string;
  basis: string;
  target: { kind: string; ref: string | null };
  action: string;
  text: string;
  rationale: string | null;
  impact: string | null;
  exec: string;
}

/** 代查候选视图（C7-T7.5，OptimizationCenterProjection.projectCandidates 契约）：
 *  suggestedValue=null=仅证据无机器可判候选；channels 三态如实（OK/EMPTY/UNAVAILABLE）。 */
interface FactCandidate {
  findingId: string;
  sectionId: string | null;
  query: string | null;
  suggestedValue: string | null;
  urls: string[];
  channels: Array<{ name: string; status: string; detail?: string }> | null;
  createdAt?: string | null;
}

interface ChainAItem {
  findingId: string;
  chapterId: string | null;
  sectionId: string | null;
  severity: string | null;
  failMsg: string | null;
  intent: string;
  batchable: boolean;
  overrideValue: string | null;
  /** Phase 3 忽略台账命中（投影查 SessionDismissalLedger）：灰化+撤操作位 */
  dismissed?: boolean;
  suggestion: SuggestionView;
  candidate?: FactCandidate | null;
}

/** QA_OPTIMIZE 最新批回执投影（OptimizationCenterProjection.projectOptimizeReceipt 契约） */
interface OptimizeReceipt {
  present: boolean;
  runId?: string;
  createdAt?: string;
  status?: string;
  converged?: boolean;
  batchTag?: string | null;
  items?: string[];
  /** Phase 3 已修正台账键：applied 项 findingId 前缀抽取（行打「已修正」标的单一事实源） */
  executedFindingIds?: string[];
  parseFailed?: boolean;
  note?: string;
}

interface FactCounts { fatal: number; warning: number; hint: number; fatalCompliance: number }

/** REWRITE_EXECUTED 回执投影（projectExecutedReceipt 契约：runId 钉本计划，计划再生成脱钩重批） */
interface ExecutedReceipt {
  present: boolean;
  createdAt?: string | null;
  batchTag?: string | null;
}

interface ChainB {
  eventsAvailable: boolean;
  present: boolean;
  planRunId?: string;
  planCreatedAt?: string;
  /** 清单指纹（写侧 planFpOf 同源推导 RP-<runId前8位小写>；话术必带，缺/不符=服务端整次诚实拒绝） */
  planFp?: string;
  /** 本计划执行回执（T7.4：已执行呈示 + 面板批号比对锚） */
  lastExecuted?: ExecutedReceipt;
  items: SuggestionView[];
  parseFailed?: boolean;
  note?: string;
}

interface OcView {
  sessionId: string;
  agentId: string;
  optimizationEnabled: boolean;
  chainA: {
    items: ChainAItem[];
    skippedUnmappable: number;
    checklistPending: boolean;
    ticketNo?: string | null;
    snapshotAgeMs?: number | null;
    batchExecutable: boolean;
    reason?: string | null;
    optimizeEventsAvailable: boolean;
    lastOptimize: OptimizeReceipt;
    /** 代查候选面（C7-T7.5）：事件流不可读≠真无候选；dirty=artifact 脏跳过计数（fail-visible） */
    candidateEventsAvailable?: boolean;
    candidateDirty?: number;
    factsAvailable: boolean;
    facts: FactCounts;
  };
  chainB: ChainB;
  groundFreshness: {
    state: 'FRESH' | 'STALE' | 'EMPTY';
    policy: string;
    eventsAvailable: boolean;
    groundAppliedAt: string | null;
    lastChapterEditAtMs: number | null;
    precision: string;
    note: string;
  };
}

const SEV_COLOR: Record<string, string> = { FATAL: 'red', WARNING: 'orange', HINT: 'blue' };
const INTENT_LABEL: Record<string, { text: string; color: string }> = {
  NARRATIVE_REWRITE: { text: '✅ 可直接批', color: 'green' },
  JUDGED_OVERRIDE: { text: '✏️ 给值后可批', color: 'gold' },
  ADVISORY: { text: '🔒 需源数据修复/代查', color: 'default' },
};

const cardStyle: React.CSSProperties = {
  border: '1px solid var(--sem-divider)', borderRadius: 8, padding: '10px 12px', marginBottom: 12,
};

/** 批号词法与 QualityOptimizeTool.parseBatchTag 双侧锁：OB-<13位毫秒>-<4~8位小写hex>（此处恒 8 位）。 */
function newBatchTag(): string {
  let hex = '';
  while (hex.length < 8) hex += Math.floor(Math.random() * 256).toString(16).padStart(2, '0');
  return `OB-${Date.now()}-${hex.slice(0, 8)}`;
}

function SuggestionRow({ s }: { s: SuggestionView }) {
  return (
    <div style={{ padding: '6px 0', borderBottom: '1px dashed var(--sem-divider)' }}>
      <div style={{ fontSize: 13 }}>{s.text}</div>
      <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginTop: 2 }}>
        {s.source} · {s.basis}{s.target?.ref ? ` · ${s.target.kind}=${s.target.ref}` : ''}
        {s.impact ? ` · 提升:${s.impact}` : ''}
      </div>
    </div>
  );
}

export default function OptimizationCenterPanel() {
  const open = useOptimizationCenterStore((s) => s.open);
  const agentId = useOptimizationCenterStore((s) => s.agentId);
  const closePanel = useOptimizationCenterStore((s) => s.closePanel);
  const lastSentBatchTag = useOptimizationCenterStore((s) => s.lastSentBatchTag);
  const sessionId = useConversationStore((s) => s.currentThreadId);

  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [view, setView] = useState<OcView | null>(null);
  // T7.3/T7.4 操作区状态（随每次 load 重置——清单换了旧勾选/旧值不得残留）
  const [checked, setChecked] = useState<Record<string, boolean>>({});
  const [values, setValues] = useState<Record<string, string>>({});
  // B 链勾选键=items 下标（序号=下标+1，与服务端按 artifact 序读回同一序位口径）
  const [checkedB, setCheckedB] = useState<Record<number, boolean>>({});
  // T7.5：已发过代查请求的项（防连点重复发话术；load 换清单即重置）
  const [refreshSent, setRefreshSent] = useState<Record<string, boolean>>({});
  const [preview, setPreview] = useState<{ chain: 'A' | 'B'; text: string; tag: string; ids: string[] } | null>(null);
  // 评审收编#4：预览 Modal「确认并发送」同 tick 双击可两次触发 doSend（preview 尚未清）——重入闩
  const sendingRef = useRef(false);

  const load = useCallback(async () => {
    if (!sessionId || !agentId) return;
    setLoading(true);
    setError(null);
    try {
      const { data } = await request.get<OcView>('/api/optimization-center', {
        params: { sessionId, agentId },
      });
      setView(data);
      setChecked({});
      setValues({});
      setCheckedB({});
      setRefreshSent({});
      setPreview(null);
    } catch (e: any) {
      setError(e?.response?.data?.error || e?.message || '加载失败');
    } finally {
      setLoading(false);
    }
  }, [sessionId, agentId]);

  useEffect(() => {
    if (open) void load();
  }, [open, load]);

  const gf = view?.groundFreshness;
  const aItems = view?.chainA.items ?? [];
  const receipt = view?.chainA.lastOptimize ?? null;
  /** Phase 3 已修正台账键（最新批回执）：行打标+批勾选排除共用 */
  const executedIds = new Set(receipt?.executedFindingIds ?? []);
  const valueOf = (it: ChainAItem) => (values[it.findingId] ?? '').trim();
  /** 台账语义判据：已忽略（dismiss 投影）/已修正（回执 findingId）——行灰化+撤操作位+不进批。 */
  const isGone = (it: ChainAItem) => !!it.dismissed || executedIds.has(it.findingId);
  /** 可勾集（边界①前端位）：叙述段恒可；③类与 T7.5 代查采纳后的源数据项均限「人给值非空」——
   *  无值不可勾（ADVISORY 勾了也没值可执行），有值=人裁决（执行面 RewritePlanner 升格覆盖通道）。 */
  const isEligible = (it: ChainAItem) =>
    it.intent === 'NARRATIVE_REWRITE'
    || ((it.intent === 'JUDGED_OVERRIDE' || it.intent === 'ADVISORY') && valueOf(it) !== '');
  const eligibleIds = aItems.filter((it) => isEligible(it) && !isGone(it)).map((it) => it.findingId);
  // 发送时二次过滤：勾过又把值清掉的项不再入选（防「勾了没值」进 payload 触服务端全批拒）
  const selectedIds = aItems.filter((it) => checked[it.findingId] && isEligible(it) && !isGone(it)).map((it) => it.findingId);

  const buildPayload = (ids: string[]) => {
    const sel = aItems.filter((it) => ids.includes(it.findingId));
    // 值必随话术走（T7.5 扩 ADVISORY 采纳值：过滤条件与 isEligible 同式，防「勾了值没带上」服务端按缺值拒）
    const valueParts = sel
      .filter((it) => it.intent !== 'NARRATIVE_REWRITE' && it.sectionId && valueOf(it) !== '')
      .map((it) => `${it.sectionId} 改成「${valueOf(it)}」`);
    const tag = newBatchTag();
    const ticketPart = view?.chainA.ticketNo
      ? `工单号 ${view.chainA.ticketNo}，` : '工单号请从本会话上下文取，';
    const text = `批量执行优化：${ticketPart}确认 ${ids.join(' ')}`
      + (valueParts.length ? `，${valueParts.join('；')}` : '')
      + `（批号${tag}）`;
    return { chain: 'A' as const, text, tag, ids };
  };

  // ── T7.4 B 链：定向重写批 ──
  const bItems = view?.chainB.items ?? [];
  /** B 链可勾集=章级可定向项（CHAPTER）。WHOLE 等全篇级项前端位不可勾如实呈
   *  （服务端 G1 整次拒收，宁前置显形勿让用户发出去吃整批拒）。 */
  const bEligible = (s: SuggestionView) => s.target?.kind === 'CHAPTER';
  const bEligibleIdx = bItems.map((s, i) => i).filter((i) => bEligible(bItems[i]));
  // 发送时二次过滤（A 链同纪律）：勾过后清单刷新致失格的项不再入选
  const selectedBIdx = bItems.map((_, i) => i).filter((i) => !!checkedB[i] && bEligible(bItems[i]));
  /** 指纹缺失=旧后端未带 planFp（话术必带、服务端必验）——批执行不可用如实呈，不发空指纹话术。 */
  const bFpReady = !!view?.chainB.planFp;

  /** B 链话术：1-based 序号（与服务端按 artifact 序位回读同口径）+ 清单指纹 RP- + 批号 OB-。
   *  意见原文与章名一律不进话术——服务端按指纹回读 REWRITE_PLAN_CREATED 注入（G1 防转述漂移）。 */
  const buildPayloadB = () => {
    const ords = selectedBIdx.map((i) => i + 1);
    const tag = newBatchTag();
    const text = `按重写意见 ${ords.join('、')} 定向重写`
      + `（意见清单${view?.chainB.planFp ?? ''}）（批号${tag}）`;
    return { chain: 'B' as const, text, tag, ids: ords.map(String) };
  };

  /** 预览确认→发送：重入闩+会话一致性/通道存在两道 guard，话术经 MainView 注册的会话通道出。 */
  const doSend = () => {
    if (!preview || !view || sendingRef.current) return;
    const st = useOptimizationCenterStore.getState();
    if (!sessionId || sessionId !== view.sessionId) {
      message.warning('当前会话与清单所属会话不一致——请关闭面板，从当前会话的动线按钮重新进入');
      return;
    }
    if (!st.sender) {
      message.warning('当前页面视图未挂载对话发送通道，无法发送；请回到对话视图后重试');
      return;
    }
    sendingRef.current = true;
    try {
      st.setLastSentBatchTag(preview.tag, view.sessionId);  // 批号钉会话（收编#5）
      st.sender(preview.text);
    } finally {
      sendingRef.current = false;
    }
    setPreview(null);
    st.closePanel();
  };

  /** T7.5 代查（只读）：话术发进对话由 agent 调 refresh_fact_evidence 执行——面板不直连工具，
   *  与批执行同一 sender 通道（spec §四.2「点击翻译成同一份入参」的代查面）。完成后点「刷新」看候选。 */
  const refreshFact = (it: ChainAItem) => {
    if (!view || refreshSent[it.findingId]) return;
    const st = useOptimizationCenterStore.getState();
    if (!sessionId || sessionId !== view.sessionId) {
      message.warning('当前会话与清单所属会话不一致——请关闭面板，从当前会话的动线按钮重新进入');
      return;
    }
    if (!st.sender) {
      message.warning('当前页面视图未挂载对话发送通道，无法发送；请回到对话视图后重试');
      return;
    }
    st.sender(`代查 ${it.findingId}（栏位 ${it.sectionId ?? it.chapterId ?? ''}）`);
    setRefreshSent({ ...refreshSent, [it.findingId]: true });
  };
  /** 采纳候选值=预填+勾（不直发）：执行仍走「执行已选项」预览确认——采纳≠写回，人批才算（边界②）。 */
  const adoptCandidate = (it: ChainAItem, value: string) => {
    setValues({ ...values, [it.findingId]: value });
    setChecked({ ...checked, [it.findingId]: true });
  };

  /** Phase 3 单点忽略（直发，与消息级 dismiss_ 按钮同款免预览语义；「忽略 F-xxx」为
   *  受理话术=quality_dismiss 通道，record 键=findingId 与投影 dismissed 同源）。
   *  guard 三段与 refreshFact 同款（会话一致性+通道存在，取 st 一次窄化 sender）。 */
  const dismissOne = (it: ChainAItem) => {
    if (!view) return;
    const st = useOptimizationCenterStore.getState();
    if (!sessionId || sessionId !== view.sessionId) {
      message.warning('当前会话与清单所属会话不一致——请关闭面板，从当前会话的动线按钮重新进入');
      return;
    }
    if (!st.sender) {
      message.warning('当前页面视图未挂载对话发送通道，无法发送；请回到对话视图后重试');
      return;
    }
    st.sender(`忽略 ${it.findingId}`);
    message.success(`已发送忽略 ${it.findingId}——刷新后该项标「已忽略」`);
  };

  // 回执比对仅对「本面板在本会话发出的批」有意义（收编#5：跨会话不拿旧批号比出新会话假提示）
  const sentHere = !!lastSentBatchTag && lastSentBatchTag.sessionId === view?.sessionId;

  return (
    <>
      <Modal
        title={<span>🧾 优化中心 <Typography.Text type="secondary" style={{ fontSize: 12, fontWeight: 400 }}>
          链A 质检批 · 链B 定向重写批（复评气泡手点，不自动复评） · {sessionId ?? '无会话'}
        </Typography.Text></span>}
        open={open}
        onCancel={closePanel}
        width={760}
        footer={[
          <Button key="refresh" icon={<ReloadOutlined />} onClick={() => void load()} loading={loading}>刷新</Button>,
          <Button key="close" type="primary" onClick={closePanel}>关闭</Button>,
        ]}
      >
        {!sessionId || !agentId ? (
          <Alert type="warning" showIcon
            message="缺少会话或岗位上下文"
            description={agentId ? '请先打开一个会话。' : '本入口需从动线按钮进入（后端随按钮下发 agentId）；直接刷新页面后按钮已失效。'} />
        ) : loading && !view ? (
          <div style={{ textAlign: 'center', padding: 40 }}><Spin /></div>
        ) : error ? (
          <Alert type="error" showIcon message="优化中心加载失败" description={error}
            action={<Button size="small" onClick={() => void load()}>重试</Button>} />
        ) : !view ? (
          <Empty description="暂无数据" />
        ) : (
          <div>
            {!view.optimizationEnabled && (
              <Alert type="info" showIcon style={{ marginBottom: 12 }}
                message="本岗位未启用质检/评分能力" description="清单为空属预期；优化入口需 def 勾选 quality_gate 或 rating。" />
            )}

            {/* P1 事实底座新鲜度（warn 档只提示，附录C 不做面：不自动重检/不拒评） */}
            {gf && (
              <div style={cardStyle}>
                <Typography.Text strong style={{ fontSize: 13 }}>评分事实底座新鲜度</Typography.Text>
                <Tag style={{ marginLeft: 8 }} color={gf.state === 'FRESH' ? 'green' : gf.state === 'STALE' ? 'orange' : 'default'}>{gf.state}</Tag>
                <Tag>policy={gf.policy}</Tag>
                {gf.state === 'STALE' && (
                  <Alert type="warning" showIcon style={{ marginTop: 8 }}
                    message="评分后正文可能又改过——分数与优化意见的依据或已过期"
                    description="此为提示不自动重检（warn 档）；如需最新依据可重新评分。" />
                )}
                {gf.state === 'EMPTY' && (
                  <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginTop: 4 }}>尚未有已应用的评分事实底座（未评分或底座缺失），谈不上新旧。</div>
                )}
                {!gf.eventsAvailable && (
                  <div style={{ fontSize: 12, color: 'var(--sem-warning)', marginTop: 4 }}>⚠ 评分事件流不可读——新鲜度按保守分支呈 STALE，非确证过期。</div>
                )}
                <div style={{ fontSize: 11, color: 'var(--sem-text-tertiary)', marginTop: 4 }}>精度 {gf.precision}（会话级粗判；章级指纹在 backlog）</div>
              </div>
            )}

            {/* 链 A：质检优化清单（T7.3 长出操作区） */}
            <div style={cardStyle}>
              <Typography.Text strong style={{ fontSize: 13 }}>质检优化清单（链 A）</Typography.Text>
              {/* 收编#7：Tag 以本地实际可勾集为准（含已填值③类）——服务端 batchExecutable
                  只数叙述段，拿它显形会「③类已填值已可批却仍显待补参」的假指示 */}
              {view.chainA.checklistPending
                ? <Tag style={{ marginLeft: 8 }} color={eligibleIds.length > 0 ? 'green' : 'gold'}>
                    {eligibleIds.length > 0
                      ? `可批执行（${view.chainA.ticketNo ?? ''}，${Math.round((view.chainA.snapshotAgeMs ?? 0) / 1000)}s 前，当前 ${eligibleIds.length} 项可勾）`
                      : '批执行待补参'}
                  </Tag>
                : <Tag style={{ marginLeft: 8 }}>无待确认清单</Tag>}
              {!view.chainA.checklistPending && view.chainA.reason && (
                <Alert type="info" showIcon style={{ marginTop: 8 }} message={view.chainA.reason} />
              )}
              {view.chainA.items.length === 0 && view.chainA.checklistPending && (
                <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginTop: 8 }}>快照在但无可投影条目。</div>
              )}
              {aItems.map((it) => {
                const label = INTENT_LABEL[it.intent] ?? { text: it.intent, color: 'default' };
                const eligible = isEligible(it);
                // Phase 3 台账语义：已忽略（dismiss 台账）/已修正（最新批回执 executedFindingIds）
                // 行灰化+撤操作位+不进批勾选（发出去也是服务端拒绝，宁前置显形）。
                const executed = executedIds.has(it.findingId);
                const gone = !!it.dismissed || executed;
                return (
                  <div key={it.findingId} style={{ padding: '8px 0', borderBottom: '1px dashed var(--sem-divider)', opacity: gone ? 0.55 : 1 }}>
                    <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
                      <Checkbox
                        disabled={!eligible || gone}
                        checked={!!checked[it.findingId]}
                        onChange={(e) => setChecked({ ...checked, [it.findingId]: e.target.checked })}
                      />
                      {it.severity && <Tag color={SEV_COLOR[it.severity] ?? 'default'}>{it.severity}</Tag>}
                      <Tag color={label.color}>{label.text}</Tag>
                      {it.dismissed && <Tag>🙈 已忽略</Tag>}
                      {executed && <Tag color="green">✅ 已修正</Tag>}
                      {/* F-xxx 定位跳转（finding-jump T8）：chapterId 与 ReportPanel 章锚
                          <section id={chapter.id}>（chapter_chN）同命名空间，先收面板再滚动；
                          锚未渲染（报告页签未开/章未生成）时 message 如实提示不静默。 */}
                      {it.chapterId ? (
                        <Typography.Text type="secondary" style={{ fontSize: 12, cursor: 'pointer' }}
                          onClick={() => {
                            const el = document.getElementById(it.chapterId!);
                            useOptimizationCenterStore.getState().closePanel();
                            if (el) {
                              el.scrollIntoView({ behavior: 'smooth', block: 'start' });
                            } else {
                              message.info(`章节正文未渲染（${it.chapterId}）——请先打开报告页签再定位`);
                            }
                          }}
                          title="定位到章节正文">
                          📍 {it.sectionId ?? it.chapterId}
                        </Typography.Text>
                      ) : (
                        <Typography.Text type="secondary" style={{ fontSize: 12 }}>{it.sectionId ?? '报告级'}</Typography.Text>
                      )}
                      <span style={{ flex: 1 }} />
                      {/* Phase 3 行级单点操作（真按钮进面板——消息尾 fix_ 组撤退的承接面）：
                          修正=单项批执行同通道（buildPayload 单 id 走预览确认）；忽略=直发受理话术
                          「忽略 F-xxx」（与消息级 dismiss_ 按钮同款免预览语义）。 */}
                      {!gone && (
                        <Space size={4}>
                          {eligible && (
                            <Button size="small" type="primary" ghost
                              onClick={() => setPreview(buildPayload([it.findingId]))}>⚡ 修正</Button>
                          )}
                          <Button size="small" ghost onClick={() => dismissOne(it)}>🙈 忽略</Button>
                        </Space>
                      )}
                    </div>
                    {(it.intent === 'JUDGED_OVERRIDE' || (it.intent === 'ADVISORY' && !!it.candidate)) && (
                      <Input
                        size="small" style={{ width: 300, marginTop: 6 }}
                        disabled={gone}
                        value={values[it.findingId] ?? ''}
                        placeholder={it.intent === 'JUDGED_OVERRIDE'
                          ? `${it.sectionId ?? ''} 修正值（如 9）其他）——填后方可勾`
                          : `${it.sectionId ?? ''} 人裁决值（采纳候选或对照证据自填）——有值方可勾`}
                        onChange={(e) => {
                          const v = e.target.value;
                          setValues({ ...values, [it.findingId]: v });
                          // 收编#11：值清空即同步撤勾——防「勾着但发送时被二次过滤剔除」的视觉残留
                          if (!v.trim() && checked[it.findingId]) {
                            setChecked({ ...checked, [it.findingId]: false });
                          }
                        }}
                      />
                    )}
                    <div style={{ fontSize: 13, marginTop: 4, marginLeft: 24 }}>{it.suggestion.text}</div>
                    {it.failMsg && <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginTop: 2, marginLeft: 24 }}>{it.failMsg}</div>}
                    {it.intent === 'ADVISORY' && (
                      <div style={{ marginLeft: 24, marginTop: 4 }}>
                        {it.candidate ? (
                          <div style={{
                            fontSize: 12, background: 'var(--sem-band-bg)', border: '1px solid var(--sem-divider)',
                            borderRadius: 6, padding: '6px 8px',
                          }}>
                            <div style={{ color: 'var(--sem-text-secondary)' }}>
                              🔎 代查证据（{it.candidate.createdAt ?? '时间未落'}）
                              {it.candidate.query ? ` · 检索词「${it.candidate.query}」` : ''}
                            </div>
                            {(it.candidate.channels ?? []).map((c) => (
                              <div key={c.name} style={{
                                color: c.status === 'OK' ? 'var(--sem-success-deep)'
                                  : c.status === 'EMPTY' ? 'var(--sem-text-tertiary)' : 'var(--sem-warning)',
                              }}>
                                · {c.name}: {c.status}{c.detail ? ` — ${c.detail}` : ''}
                              </div>
                            ))}
                            {it.candidate.suggestedValue ? (
                              <Space style={{ marginTop: 4 }} size={6} wrap>
                                <Typography.Text strong style={{ fontSize: 12 }}>
                                  候选值「{it.candidate.suggestedValue}」
                                </Typography.Text>
                                <Button size="small" type="primary" ghost
                                  disabled={valueOf(it) === it.candidate.suggestedValue && !!checked[it.findingId]}
                                  onClick={() => adoptCandidate(it, it.candidate!.suggestedValue!)}>
                                  采纳（预填并勾选）
                                </Button>
                                <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                                  采纳后仍需「执行已选项」预览确认；系统不自动写回源
                                </Typography.Text>
                              </Space>
                            ) : (
                              <div style={{ color: 'var(--sem-text-tertiary)', marginTop: 2 }}>
                                无机器可判候选值（仅证据）——可在上方填写你对照证据裁决的值后再批。
                              </div>
                            )}
                            {(it.candidate.urls ?? []).slice(0, 5).map((u) => (
                              <div key={u}>
                                <a href={u} target="_blank" rel="noreferrer" style={{ fontSize: 12 }}>{u}</a>
                              </div>
                            ))}
                          </div>
                        ) : (
                          <div style={{ fontSize: 12, color: 'var(--sem-text-tertiary)' }}>
                            不可勾选：真修复点在源数据（修复后重新质检；或先代查取候选证据）。
                          </div>
                        )}
                        <Space style={{ marginTop: 4 }} size={6} wrap>
                          <Button size="small" disabled={!!refreshSent[it.findingId]}
                            onClick={() => refreshFact(it)}>🔎 代查（只读）</Button>
                          {refreshSent[it.findingId] && (
                            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                              已发代查请求——等对话播报完成后点右上「刷新」查看候选值。
                            </Typography.Text>
                          )}
                        </Space>
                      </div>
                    )}
                  </div>
                );
              })}
              {view.chainA.skippedUnmappable > 0 && (
                <div style={{ fontSize: 12, color: 'var(--sem-warning)', marginTop: 6 }}>
                  ⚠ {view.chainA.skippedUnmappable} 条无法诚实投影已跳过（如建议文本缺失），不静默。
                </div>
              )}
              {/* T7.5 候选账本如实面：不可读≠真无（同 optimizeEventsAvailable 口径纪律） */}
              {view.chainA.candidateEventsAvailable === false && (
                <div style={{ fontSize: 12, color: 'var(--sem-warning)', marginTop: 4 }}>
                  ⚠ 代查候选账本不可读（事件库未配置或查询失败）——各条「无候选」呈象≠「未代查过」。
                </div>
              )}
              {(view.chainA.candidateDirty ?? 0) > 0 && (
                <div style={{ fontSize: 12, color: 'var(--sem-warning)', marginTop: 4 }}>
                  ⚠ {view.chainA.candidateDirty} 条候选账本不可解析已跳过（不静默，可查 rating_event 原文）。
                </div>
              )}

              {/* 底栏操作（锁②面）：全选限可自动项；一键完成可自动项=全选+预览，不越过预览直发 */}
              {view.chainA.checklistPending && aItems.length > 0 && (
                <div style={{ display: 'flex', gap: 8, alignItems: 'center', marginTop: 10, flexWrap: 'wrap' }}>
                  <Checkbox
                    disabled={eligibleIds.length === 0}
                    checked={eligibleIds.length > 0 && eligibleIds.every((id) => checked[id])}
                    indeterminate={selectedIds.length > 0 && selectedIds.length < eligibleIds.length}
                    onChange={(e) => setChecked(e.target.checked
                      ? Object.fromEntries(eligibleIds.map((id) => [id, true])) : {})}
                  >
                    全选（限可自动项）
                  </Checkbox>
                  <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                    已勾 {selectedIds.length} 项{eligibleIds.length === 0 ? '——③类栏位填入修正值后方可批' : ''}
                  </Typography.Text>
                  <span style={{ flex: 1 }} />
                  <Button size="small" disabled={selectedIds.length === 0}
                    onClick={() => setPreview(buildPayload(selectedIds))}>执行已选项</Button>
                  <Button size="small" type="primary" disabled={eligibleIds.length === 0}
                    onClick={() => setPreview(buildPayload(eligibleIds))}>一键完成可自动项</Button>
                </div>
              )}

              {/* 批执行回执（event_log QA_OPTIMIZE 最新批，逐项账本只读呈）。Strict 读回（收编#1）
                  后「不可读」真实覆盖未配置+查询异常两因，note 由后端原样呈（收编#12）不前端猜因。 */}
              {!view.chainA.optimizeEventsAvailable ? (
                <div style={{ fontSize: 12, color: 'var(--sem-warning)', marginTop: 8 }}>
                  ⚠ {receipt?.note ?? '批执行回执不可读（未配置或查询异常）——无法断言有无回执，非「无回执」。'}
                </div>
              ) : !receipt || !receipt.present ? (
                <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginTop: 8 }}>{receipt?.note}</div>
              ) : (
                <div style={{ marginTop: 8, padding: '6px 10px', background: 'var(--sem-band-bg)', borderRadius: 6 }}>
                  <Tag color={receipt.converged ? 'green' : 'orange'}>{receipt.converged ? '复检收敛' : '需人工复核'}</Tag>
                  <Tag color={receipt.batchTag ? 'geekblue' : 'default'}>{receipt.batchTag ?? '旧批（无批号聚合键）'}</Tag>
                  <Typography.Text type="secondary" style={{ fontSize: 11 }}>{receipt.createdAt} · {receipt.runId}</Typography.Text>
                  {(receipt.items?.length ?? 0) > 0 && (
                    <ul style={{ margin: '4px 0 0', paddingLeft: 18, fontSize: 12, color: 'var(--sem-text-secondary)' }}>
                      {receipt.items!.map((s, i) => <li key={i}>{s}</li>)}
                    </ul>
                  )}
                  {receipt.parseFailed && (
                    <div style={{ fontSize: 12, color: 'var(--sem-warning)', marginTop: 4 }}>{receipt.note}</div>
                  )}
                  {sentHere && receipt.batchTag === lastSentBatchTag!.tag && (
                    <div style={{ fontSize: 12, color: 'var(--sem-success)', marginTop: 4 }}>✓ 面板批号 {lastSentBatchTag!.tag} 已入账回执。</div>
                  )}
                  {sentHere && receipt.batchTag !== lastSentBatchTag!.tag && !receipt.parseFailed && (
                    <div style={{ fontSize: 12, color: 'var(--sem-warning)', marginTop: 4 }}>
                      面板最近发出批号 {lastSentBatchTag!.tag}，最新入账批为 {receipt.batchTag ?? '（无批号/旧形状）'}
                      ——刚发出的批可能回执尚未落账（点「刷新」再核），也可能批号转录丢失
                      （执行不受影响，批次内容以对话播报为准）。
                    </div>
                  )}
                </div>
              )}

              <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginTop: 8 }}>
                {view.chainA.factsAvailable
                  ? <>未修事实：🔴 致命 {view.chainA.facts.fatal}（合规 {view.chainA.facts.fatalCompliance}）· 🟠 警告 {view.chainA.facts.warning} · 🔵 提示 {view.chainA.facts.hint}（quality_findings 最新批口径）</>
                  : '⚠ 质检事实不可读（DB 未配置或查询失败）——「无计数可给」非「无违规」。'}
              </div>
            </div>

            {/* 链 B：评分优化意见（T7.4 长出勾选→定向重写话术；只传序号+指纹，原文服务端按指纹回读） */}
            <div style={cardStyle}>
              <Typography.Text strong style={{ fontSize: 13 }}>评分优化意见（链 B）</Typography.Text>
              {view.chainB.present && (
                <Typography.Text type="secondary" style={{ fontSize: 12, marginLeft: 8 }}>
                  {view.chainB.planRunId} · {view.chainB.planCreatedAt}
                  {view.chainB.planFp ? ` · 清单 ${view.chainB.planFp}` : ''}
                </Typography.Text>
              )}
              {!view.chainB.present && <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginTop: 6 }}>{view.chainB.note}</div>}
              {view.chainB.parseFailed && (
                <Alert type="warning" showIcon style={{ marginTop: 8 }} message="意见计划解析失败——不静默当空清单" />
              )}
              {view.chainB.present && !bFpReady && (
                <div style={{ fontSize: 12, color: 'var(--sem-warning)', marginTop: 4 }}>
                  ⚠ 清单指纹缺失（旧版后端未下发 planFp）——批执行不可用，勿发空指纹话术。
                </div>
              )}
              {bItems.map((s, i) => (
                <div key={i} style={{ display: 'flex', gap: 6, alignItems: 'flex-start', borderBottom: '1px dashed var(--sem-divider)' }}>
                  <Checkbox
                    style={{ marginTop: 9 }}
                    disabled={!bEligible(s) || !bFpReady}
                    checked={!!checkedB[i]}
                    onChange={(e) => setCheckedB({ ...checkedB, [i]: e.target.checked })}
                  />
                  <Typography.Text type="secondary" style={{ fontSize: 12, marginTop: 8, width: 24 }}>#{i + 1}</Typography.Text>
                  <div style={{ flex: 1 }}>
                    <SuggestionRow s={s} />
                    {!bEligible(s) && (
                      <div style={{ fontSize: 12, color: 'var(--sem-text-tertiary)', paddingBottom: 6 }}>
                        全篇级意见不可勾批执行（服务端整次拒收）——如需落实请在对话里按普通重写通道说明。
                      </div>
                    )}
                  </div>
                </div>
              ))}
              {view.chainB.present && bItems.length > 0 && (
                <div style={{ display: 'flex', gap: 8, alignItems: 'center', marginTop: 10, flexWrap: 'wrap' }}>
                  <Checkbox
                    disabled={bEligibleIdx.length === 0 || !bFpReady}
                    checked={bEligibleIdx.length > 0 && bEligibleIdx.every((i) => !!checkedB[i])}
                    indeterminate={selectedBIdx.length > 0 && selectedBIdx.length < bEligibleIdx.length}
                    onChange={(e) => setCheckedB(e.target.checked
                      ? Object.fromEntries(bEligibleIdx.map((i) => [i, true])) : {})}
                  >
                    全选（限章级可定向项）
                  </Checkbox>
                  <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                    已勾 {selectedBIdx.length} 项{bEligibleIdx.length === 0 ? '——本计划无章级可定向项' : ''}
                  </Typography.Text>
                  <span style={{ flex: 1 }} />
                  <Button size="small" type="primary" disabled={selectedBIdx.length === 0 || !bFpReady}
                    onClick={() => setPreview(buildPayloadB())}>执行已选项（定向重写）</Button>
                </div>
              )}
              {/* 本计划执行回执（runId 钉计划=再生成脱钩重批）；面板批号比对锚与 A 链同纪律 */}
              {view.chainB.present && view.chainB.lastExecuted && (
                view.chainB.lastExecuted.present ? (
                  <div style={{ marginTop: 8, padding: '6px 10px', background: 'var(--sem-band-bg)', borderRadius: 6 }}>
                    <Tag color="green">本计划已执行过</Tag>
                    <Typography.Text type="secondary" style={{ fontSize: 11 }}>
                      {view.chainB.lastExecuted.createdAt ?? '执行时点未知'} ·{' '}
                      {view.chainB.lastExecuted.batchTag ?? '（无批号——旧对话路径或转录丢失）'}
                    </Typography.Text>
                    <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginTop: 4 }}>
                      再勾再发=按本计划重跑一次定向重写（可重跑）；若要反映最新评分意见，先重新「按评分建议生成修改意见」再对新计划批。
                    </div>
                    {sentHere && view.chainB.lastExecuted.batchTag === lastSentBatchTag!.tag && (
                      <div style={{ fontSize: 12, color: 'var(--sem-success)', marginTop: 4 }}>✓ 面板批号 {lastSentBatchTag!.tag} 已入账执行回执。</div>
                    )}
                    {sentHere && view.chainB.lastExecuted.batchTag !== lastSentBatchTag!.tag && (
                      <div style={{ fontSize: 12, color: 'var(--sem-warning)', marginTop: 4 }}>
                        面板最近发出批号 {lastSentBatchTag!.tag}，本计划最新入账执行为
                        {view.chainB.lastExecuted.batchTag ?? '（无批号）'}——刚发出的批可能回执尚未落账（点「刷新」再核），
                        也可能最近发的是链 A 批（其回执在链 A 区块单呈）。
                      </div>
                    )}
                  </div>
                ) : (
                  <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginTop: 8 }}>
                    本计划尚无执行回执——勾选后即可批执行；完成后系统挂「⭐ 复评一下」气泡（不自动复评）。
                  </div>
                )
              )}
            </div>

            <div style={{ fontSize: 11, color: 'var(--sem-text-tertiary)' }}>
              执行沿用既有对话确认通道，不新增免确认路径；预览确认后才发送，服务端全有-or-无校验兜底。
            </div>
          </div>
        )}
      </Modal>

      {/* 预览确认层（spec §六 S4）：列将执行项+预期效果+将要发送话术全文——用户确认的是载荷 */}
      <Modal
        title="批执行预览（发送前最后确认）"
        open={!!preview}
        onOk={doSend}
        okText="确认并发送到对话"
        onCancel={() => setPreview(null)}
        width={640}
      >
        {preview && (
          <div>
            <div style={{ fontSize: 13, marginBottom: 8 }}>
              将执行 <b>{preview.ids.length}</b> 项（{preview.chain === 'A' ? '链 A 质检优化批' : '链 B 定向重写批'}）：
            </div>
            <ul style={{ margin: 0, paddingLeft: 20, fontSize: 13 }}>
              {preview.chain === 'A'
                ? aItems.filter((it) => preview.ids.includes(it.findingId)).map((it) => (
                    <li key={it.findingId} style={{ marginBottom: 4 }}>
                      <Tag color={SEV_COLOR[it.severity ?? ''] ?? 'default'}>{it.severity ?? '?'}</Tag>
                      {it.sectionId ?? it.chapterId ?? '报告级'} · {INTENT_LABEL[it.intent]?.text ?? it.intent}
                      {it.intent === 'JUDGED_OVERRIDE' && <span style={{ color: 'var(--sem-text-secondary)' }}> → 「{valueOf(it)}」</span>}
                    </li>
                  ))
                : preview.ids.map((n) => {
                    const s = bItems[Number(n) - 1];
                    return (
                      <li key={n} style={{ marginBottom: 4 }}>
                        <Tag>#{n}</Tag>
                        {s ? <>{s.target?.ref ? `第 ${s.target.ref} 章 · ` : ''}{s.text}</> : '（清单已变化，序号失配——取消后刷新重选）'}
                      </li>
                    );
                  })}
            </ul>
            <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', margin: '10px 0' }}>
              {preview.chain === 'A'
                ? <>预期效果：作为你的对话消息发出，助手按 quality_optimize 阶段2 执行正文手术并复检收敛；
                    任一项校验不过则整批拒绝（全有-or-无，不会部分静默执行）。批号用于回执聚合，转录丢失不影响执行。</>
                : <>预期效果：作为你的对话消息发出，助手把<b>序号+清单指纹+批号原样转录</b>进 start_report 定向重写参数，
                    服务端按指纹回读意见原文注入重写提示（同章去重合并执行），<b>不自动复评</b>——完成后挂「⭐ 复评一下」气泡由你决定；
                    序号越界/指纹不符/含全篇级项则整次诚实拒绝（全有-or-无）。批号用于执行回执聚合，转录丢失不影响执行。</>}
            </div>
            <div style={{ fontSize: 13 }}>将要发送的话术全文：</div>
            <pre style={{ background: 'var(--sem-band-bg)', padding: 10, borderRadius: 6, fontSize: 12, whiteSpace: 'pre-wrap', marginTop: 4 }}>
              {preview.text}
            </pre>
          </div>
        )}
      </Modal>
    </>
  );
}
