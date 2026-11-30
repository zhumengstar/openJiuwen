/**
 * 推导图风险带聚合（纯函数，node --test 可测）——spec: doc/plans/推导图风险带-spec-2026-10-01.md。
 *
 * 三段信号：① 规则判定（graph.meta.ruleFired/Passed/Failed，DerivationAnalyzer 已算好）；
 * ② 最近一次质检批次（runId 精确分组=partitionQaBatches 同语义；本模块内聚实现——
 *    eventFlow value-import useExplainability→services/request(axios+antd) 会毒化 node bundle，
 *    批次语义对齐不抄 UI 分区）；③ 评分（headline/gate/最低维 + 落后于最近质检降琥珀）。
 *
 * 诚实优先：ruleFired=0=「未触发」不冒充通过；零 QA=「未质检」不呈沉默全绿
 * （全绿假象解剖：章门全 passed + RULE_OUTCOME 全 warning——gate 过≠无风险）；
 * 不发明评分阈值（色只认 gate 与时效）。hint 计数不进色阶（章行 tooltip 披露）。
 * B 档章行（2026-10-04 拍板）：QA 按章归位=correlationId 显式分桶（ch{N}/报告级），
 * 不落链列（字数/占位符类 finding 不属于任何链，落链=冒充链判定，C 档边界）。
 */
export type RiskLevel = 'red' | 'amber' | 'green' | 'muted';

export interface GraphRiskMeta {
  ruleFired?: number | null;
  rulePassed?: number | null;
  ruleFailed?: number | null;
}

export interface RiskRatingDim { name?: string; key?: string; normalized?: number | null; }

export interface RiskRatingLike {
  headline?: number | null;
  gate?: string | null;
  dimensions?: RiskRatingDim[] | null;
}

/** event_log 事件行最小结构（ExplainabilityEvent 的结构子集，避免 hooks→axios 依赖链） */
export interface RiskQaEvent {
  eventType?: string;
  /** QA_CHAPTER_GATE/QA_RULE_OUTCOME: passed|failed；QA_RULE_OUTCOME: status=severity（warning/fatal/hint） */
  status?: string;
  runId?: string;
  createdAt?: string;
  /**
   * 章归因（B 档章行）：章门="ch{N}"、规则判定="{chapterId}/{ruleType}"、报告门="report"——
   * 两套写入方同形（ReportQaRunner:584 / ReportAgentFactory:2133）；basis=章标题/摘要文案。
   */
  correlationId?: string;
  basis?: string;
}

export interface GraphRiskInput {
  meta?: GraphRiskMeta | null;
  qaEvents: RiskQaEvent[];
  /** 事件日志未落库（enabled=false 且零事件）=「不可知」，≠「还没跑」——qa 段如实降灰 */
  qaDisabled?: boolean;
  ratingResult?: RiskRatingLike | null;
  /** rating_event 行（时效判断用；缺省跳过时效护栏） */
  ratingEvents?: Array<{ createdAt?: string }>;
  /** 评分能力未勾选（ratingEnabled=false）→ 灰「未启用评分」，≠ 灰「未评分」（后者=已启用未跑） */
  ratingDisabled?: boolean;
}

export interface RiskSegment {
  key: 'rules' | 'qa' | 'rating';
  level: RiskLevel;
  label: string;
}

/** B 档章行：最新质检批次按 correlationId=ch{N} 归章（章门+该章规则判定最差态）。 */
export interface ChapterRiskRow {
  chNum: number;
  /** 章门事件 basis=该章质检摘要句（tooltip 用；**不是章标题**——DD 形如「章级质检[ch1]：无致命失败…」，章名由卡片 graph.chapters 传入渲染层） */
  gateSummary?: string;
  level: RiskLevel;
  /** RULE_OUTCOME warning 计数（本章） */
  warn: number;
  /** 章门 failed + RULE_OUTCOME fatal/failed 计数 */
  fail: number;
  /** hint 计数（不进色阶，仅 tooltip 披露） */
  hint: number;
}

/** B 档报告级行：报告门 + 跨章/未识别章归因的规则判定（不强行映射到任何章）。 */
export interface ReportRiskRow {
  level: RiskLevel;
  warn: number;
  fail: number;
  hint: number;
}

export interface GraphRiskSummary {
  /** 恒序 [rules, qa, rating] */
  segments: RiskSegment[];
  /** 聚合色=最差段（red > amber > green > muted；未质检恒琥珀主导） */
  level: RiskLevel;
  /** 任一 QA gate 事件存在（诚实横幅判定：false=未质检） */
  qaRan: boolean;
  /** B 档章行（chNum 升序；最新批次内被检到的章才出现——定向质检缺章不伪造灰行） */
  chapters: ChapterRiskRow[];
  /** B 档报告级行（无报告级事件=null） */
  report: ReportRiskRow | null;
}

const QA_TYPES = new Set(['QA_CHAPTER_GATE', 'QA_REPORT_GATE', 'QA_RULE_OUTCOME']);
const ORDER: Record<RiskLevel, number> = { muted: 0, green: 1, amber: 2, red: 3 };

/** createdAt（DB 字符串/ISO）→ 毫秒；解析失败按 0（不参与比较，partitionQaBatches 同口径）。 */
function ts(s?: string): number {
  if (!s) return 0;
  const t = new Date(s.replace(' ', 'T')).getTime();
  return Number.isNaN(t) ? 0 : t;
}

/**
 * 最近一次质检批次的事件集：runId 精确分组取 max(createdAt) 最新组；
 * 全无 runId 的旧事件（run_id 列上线前落库）退时间簇兜底——自尾部回溯，相邻 >2min 断批
 * （与 eventFlow.partitionQaBatches 的 QA_BATCH_GAP_MS 同语义，内聚实现防依赖链）。
 */
export function latestQaBatch(events: RiskQaEvent[]): RiskQaEvent[] {
  const qa = events.filter((e) => e.eventType && QA_TYPES.has(e.eventType));
  if (qa.length === 0) return [];
  const withRun = qa.filter((e) => e.runId);
  if (withRun.length > 0) {
    const maxTsByRun = new Map<string, number>();
    for (const e of withRun) {
      const t = ts(e.createdAt);
      maxTsByRun.set(e.runId!, Math.max(maxTsByRun.get(e.runId!) ?? -1, t));
    }
    let bestKey = '';
    let bestTs = -1;
    for (const [k, t] of maxTsByRun) {
      if (t > bestTs) { bestTs = t; bestKey = k; }
    }
    return withRun.filter((e) => e.runId === bestKey);
  }
  const sorted = [...qa].sort((a, b) => ts(a.createdAt) - ts(b.createdAt));
  const out = [sorted[sorted.length - 1]];
  for (let i = sorted.length - 2; i >= 0; i--) {
    if (ts(out[0].createdAt) - ts(sorted[i].createdAt) <= 2 * 60_000) out.unshift(sorted[i]);
    else break;
  }
  return out;
}

/** ① 规则段：meta 缺失=灰；failed>0=红；fired>0=绿（N/N 通过）；fired=0=琥珀「未触发」（EDD 常态，无判定证据不冒充通过）。 */
function rulesSegment(meta?: GraphRiskMeta | null): RiskSegment {
  const noData = !meta
    || (meta.ruleFired == null && meta.rulePassed == null && meta.ruleFailed == null);
  if (noData) return { key: 'rules', level: 'muted', label: '无规则数据' };
  const fired = meta!.ruleFired ?? 0;
  const failed = meta!.ruleFailed ?? 0;
  const passed = meta!.rulePassed ?? Math.max(0, fired - failed);
  if (failed > 0) return { key: 'rules', level: 'red', label: `规则判定 ${failed} 失败` };
  if (fired > 0) return { key: 'rules', level: 'green', label: `规则判定 ${passed}/${fired} 通过` };
  return { key: 'rules', level: 'amber', label: '规则未触发' };
}

/**
 * ② 质检段（最新批次）：gate failed 或 RULE_OUTCOME fatal → 红；warning>0 → 琥珀；
 * 全过 → 绿；零 QA 事件 → 琥珀「未质检」（诚实横幅——取代沉默的全绿假象）；
 * 事件日志未落库（qaDisabled）→ 灰「事件日志未启用」——「不可知」不冒充「还没跑」。
 */
export function qaSegment(batch: RiskQaEvent[], qaDisabled?: boolean): RiskSegment {
  if (batch.length === 0) {
    return qaDisabled
      ? { key: 'qa', level: 'muted', label: '事件日志未启用' }
      : { key: 'qa', level: 'amber', label: '未质检，暂无判定数据' };
  }
  const gateFailed = batch.filter((e) =>
    (e.eventType === 'QA_CHAPTER_GATE' || e.eventType === 'QA_REPORT_GATE') && e.status === 'failed').length;
  const fatal = batch.filter((e) => e.eventType === 'QA_RULE_OUTCOME' && e.status === 'fatal').length;
  const warn = batch.filter((e) => e.eventType === 'QA_RULE_OUTCOME' && e.status === 'warning').length;
  if (gateFailed > 0 || fatal > 0) {
    const parts: string[] = [];
    if (gateFailed > 0) parts.push(`${gateFailed} 项失败`);
    if (fatal > 0) parts.push(`${fatal} 项致命`);
    return { key: 'qa', level: 'red', label: `最近质检：${parts.join('，')}` };
  }
  if (warn > 0) return { key: 'qa', level: 'amber', label: `最近质检：${warn} 项警告` };
  return { key: 'qa', level: 'green', label: '最近质检：通过' };
}

/**
 * ③ 评分段：gate=FAIL 红 / PASS 绿；最低维（normalized 最小值）如实展示；
 * 时效护栏——评分事件落后于最近质检（rTs < latestQaTs）→ 降琥珀 +「早于最近质检」追注
 * （评分描述的是旧版报告状态；ratingEvents 缺省跳过护栏不误降）。
 */
function ratingSegment(
  result: RiskRatingLike | null | undefined,
  ratingEvents: Array<{ createdAt?: string }> | undefined,
  latestQaTs: number,
  ratingDisabled?: boolean,
): RiskSegment {
  if (ratingDisabled) return { key: 'rating', level: 'muted', label: '未启用评分' };
  if (!result || (result.headline == null && result.gate == null)) {
    return { key: 'rating', level: 'muted', label: '未评分' };
  }
  const dims = (result.dimensions ?? []).filter((d): d is RiskRatingDim & { normalized: number } =>
    typeof d.normalized === 'number');
  let minPart = '';
  if (dims.length > 0) {
    const min = dims.reduce((a, b) => (a.normalized <= b.normalized ? a : b));
    minPart = ` · 最低维 ${min.name ?? min.key ?? '?'} ${min.normalized}`;
  }
  const gate = result.gate ?? '?';
  let level: RiskLevel = gate.toUpperCase() === 'FAIL' ? 'red' : 'green';
  let staleNote = '';
  const rTs = ratingEvents?.length
    ? ratingEvents.reduce((m, e) => Math.max(m, ts(e.createdAt)), 0)
    : 0;
  if (latestQaTs > 0 && rTs > 0 && rTs < latestQaTs) {
    level = 'amber';
    staleNote = '（早于最近质检）';
  }
  return { key: 'rating', level, label: `评分 ${result.headline ?? '?'} · 门 ${gate}${minPart}${staleNote}` };
}

/** 章归因解析：章门 correlationId 直判；规则判定剥 /ruleType 后缀再判（chapterId 不含 /）。 */
const CH_RE = /^ch(\d+)$/;

/**
 * B 档章行（最新批次）：QA_CHAPTER_GATE/QA_RULE_OUTCOME 按 correlationId=ch{N} 归章，
 * 章色=章门与本章规则判定最差（fail>0 红 / warn>0 琥珀 / 否则绿——被检即有判定，不灰）；
 * 报告门与未识别章归因（跨章/报告级 finding）→ report 行——spec 标注的映射歧义显式分桶，
 * 不强行落到任何章（不冒充链判定=C 档边界）。hint 只计数不进色阶（spec §2.2）。
 */
function chapterRows(batch: RiskQaEvent[]): { rows: ChapterRiskRow[]; report: ReportRiskRow | null } {
  const byCh = new Map<number, ChapterRiskRow>();
  // 报告级累加器（const——闭包内赋值会被 tsc CFA 收窄成 never；空否在返回时判定）
  const rep: ReportRiskRow = { level: 'green', warn: 0, fail: 0, hint: 0 };
  for (const e of batch) {
    if (e.eventType === 'QA_REPORT_GATE') {
      if (e.status === 'failed') rep.fail++;
      continue;
    }
    if (e.eventType !== 'QA_CHAPTER_GATE' && e.eventType !== 'QA_RULE_OUTCOME') continue;
    const cid = (e.correlationId ?? '').trim();
    const chPart = e.eventType === 'QA_RULE_OUTCOME' ? cid.split('/')[0] : cid;
    const m = CH_RE.exec(chPart);
    if (!m) {
      // 章归因不可识别的规则判定（跨章/报告级）→ 报告桶；章门无 correlationId 的旧事件不计（带子聚合段仍计）
      if (e.eventType === 'QA_RULE_OUTCOME') {
        if (e.status === 'warning') rep.warn++;
        else if (e.status === 'hint') rep.hint++;
        else rep.fail++;
      }
      continue;
    }
    const chNum = Number(m[1]);
    let row = byCh.get(chNum);
    if (!row) {
      row = { chNum, level: 'green', warn: 0, fail: 0, hint: 0 };
      byCh.set(chNum, row);
    }
    if (e.eventType === 'QA_CHAPTER_GATE') {
      if (!row.gateSummary && e.basis) row.gateSummary = e.basis;
      if (e.status === 'failed') row.fail++;
    } else if (e.status === 'warning') row.warn++;
    else if (e.status === 'hint') row.hint++;
    else row.fail++;
  }
  const lev = (r: { fail: number; warn: number }): RiskLevel =>
    r.fail > 0 ? 'red' : r.warn > 0 ? 'amber' : 'green';
  for (const row of byCh.values()) row.level = lev(row);
  const rows = [...byCh.values()].sort((a, b) => a.chNum - b.chNum);
  const report: ReportRiskRow | null =
    rep.fail + rep.warn + rep.hint > 0 ? { ...rep, level: lev(rep) } : null;
  return { rows, report };
}

/** 三段聚合（纯函数）：qaRan=任一 QA gate 事件存在；chapters/report=同一最新批次的章级下钻。 */
export function aggregateGraphRisk(input: GraphRiskInput): GraphRiskSummary {
  const qaAll = input.qaEvents.filter((e) => e.eventType && QA_TYPES.has(e.eventType));
  const batch = latestQaBatch(input.qaEvents);
  const latestQaTs = qaAll.reduce((m, e) => Math.max(m, ts(e.createdAt)), 0);
  const segments: RiskSegment[] = [
    rulesSegment(input.meta),
    qaSegment(batch, input.qaDisabled),
    ratingSegment(input.ratingResult, input.ratingEvents, latestQaTs, input.ratingDisabled),
  ];
  const level = segments.reduce<RiskLevel>(
    (m, s) => (ORDER[s.level] > ORDER[m] ? s.level : m), 'muted');
  const ch = chapterRows(batch);
  return { segments, level, qaRan: qaAll.length > 0, chapters: ch.rows, report: ch.report };
}
