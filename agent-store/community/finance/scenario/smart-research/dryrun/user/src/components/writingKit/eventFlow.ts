import { EVENT_TYPE_LABELS } from '@/hooks/useExplainability';
import type { ExplainabilityEvent } from '@/hooks/useExplainability';
import type { QuickActionGroup } from '@/types';

/**
 * 右栏能力页签事件分区（event_log eventType 白名单）。
 *
 * 5 页签拆分后 QA gate 事件流独立成「质检」页签：QA 三类事件只进 QaCard，
 * 思维链/仲裁只进 ExplainabilityCard，未知类型只进 ExplainabilityCard 的
 * 「其他事件」组——严格分区防跨卡重复渲染（doubt-driven 审查 Finding 2 修正）。
 *
 * 分区常量：QaCard/badge 计算共用，避免两处漂移。
 */
export const QA_EVENT_TYPES = ['QA_CHAPTER_GATE', 'QA_REPORT_GATE', 'QA_RULE_OUTCOME', 'QA_OPTIMIZE', 'QA_DISMISS'];
export const NON_QA_EVENT_TYPES = ['ARBITRATION_CONFLICT', 'THOUGHT_STAGE'];

/** 质检批次聚批间隔——仅用于「无 runId 的旧事件」兜底：run_id 列上线前落库的事件没有
 * 批次标识，只能靠时间簇近似；相邻间隔超过该值视为不同次。新事件全部带 runId，
 * 按 runId 精确分组，不参与时间簇（见 partitionQaBatches）。 */
export const QA_BATCH_GAP_MS = 2 * 60_000;

/** 真质检事件类型（批次主体）：章级门/报告级门/规则钻取。仅含其余类型（QA_OPTIMIZE/
 *  QA_DISMISS 回执）的组=回执孤组——一键修正/忽略回执常自带新 runId（或不带 runId 走
 *  时间簇兜底独立成组），不构成一次新质检，归位到前序真质检批（见 partitionQaBatches）。 */
export const REAL_QA_EVENT_TYPES = new Set(['QA_CHAPTER_GATE', 'QA_REPORT_GATE', 'QA_RULE_OUTCOME']);

export interface QaBatch {
  /** 批次序号（按时间升序编号：最早一次质检=质检1） */
  seq: number;
  /** 批次时间（批内最早事件 createdAt，用于标题展示） */
  time?: string;
  /** 批内命名组（按 types 顺序，组空不渲染） */
  groups: EventGroup[];
  /** 批内事件数 */
  count: number;
}

/** 解析 createdAt 为毫秒时间戳；格式不定（DB 字符串/ISO），解析失败按 0（不参与间隔比较）。
 *  结构最小签名（只读 createdAt）——nextStepActions 跨流比较 RatingEventView 同用
 *  （spec《接下来行合并》v3 §2.1：单源解析防两处漂移）。 */
export function createdAtMs(e: { createdAt?: string }): number {
  if (!e.createdAt) return 0;
  const t = new Date(e.createdAt.replace(' ', 'T')).getTime();
  return Number.isNaN(t) ? 0 : t;
}

/**
 * 按「质检批次」分区 QA 事件（纯函数）：把不同时间的多次质检结果分开，每次质检一组，
 * 组内再按 eventType（章级/报告级/规则判定）分组。
 *
 * 批次判定=runId 精确分组（本次核心）：同一 runId 的事件必然同属一次手动质检——不管两次
 * 质检间隔多近（即使 1 秒内连发两次）也各成一批，不再依赖时间猜测。旧事件（run_id 列
 * 上线前落库，无 runId）退化为时间簇兜底：相邻间隔 ≤ QA_BATCH_GAP_MS 归同批。
 * QA_REPORT_GATE 每批恰一条，天然是该次质检的锚点。
 *
 * 回执孤批归位：仅含回执（QA_OPTIMIZE/QA_DISMISS，无 gate/钻取）的组并入时间上前序的
 * 真质检批——一键修正复检回执自带新 runId 被单独编号成「质检N」是 live「内容很少的
 * 质检2」乱象根因（它只是前一次质检的优化回执）；归位后 seq 只数真质检批，回执在其所属
 * 质检卡内平铺（spec C1「QA_OPTIMIZE/QA_DISMISS 回执仍平铺下方」）。
 *
 * @param events 全量事件（hook 读回未过滤）
 * @param types  本卡负责展示的 QA 类型（QaCard 传 QA_EVENT_TYPES）
 * @returns batches 按时间升序编号、渲染时已倒序（最新质检在前）；visibleCount 用于空态/页脚计数
 */export function partitionQaBatches(
  events: ExplainabilityEvent[],
  types: string[],
): { batches: QaBatch[]; visibleCount: number } {
  const mine = events
    .filter((e) => e.eventType && types.includes(e.eventType))
    .slice()
    .sort((a, b) => createdAtMs(a) - createdAtMs(b));
  const raw: ExplainabilityEvent[][] = [];
  for (const e of mine) {
    const batch = raw[raw.length - 1];
    const last = batch?.[batch.length - 1];
    // 主判定：同 runId → 同一批（精确，不设时间上限）。兜底：两侧都无 runId 的旧事件 → 时间簇。
    const sameRun = !!e.runId && last?.runId === e.runId;
    const gap = last ? createdAtMs(e) - createdAtMs(last) : QA_BATCH_GAP_MS + 1;
    const legacyCluster = last && !e.runId && !last.runId && gap >= 0 && gap <= QA_BATCH_GAP_MS;
    if (batch && (sameRun || legacyCluster)) batch.push(e);
    else raw.push([e]);
  }
  // 回执孤批归位：仅含回执（无 gate/钻取）的组并入时间上前序的真质检批（组本身按时间升序
  // 遍历，回执事件晚于该批全部事件，append 保序；无前序真批的回执孤组保留独立——legacy 边缘）。
  const merged: ExplainabilityEvent[][] = [];
  for (const group of raw) {
    const real = group.some((e) => REAL_QA_EVENT_TYPES.has(e.eventType ?? ''));
    if (!real && merged.length > 0) merged[merged.length - 1].push(...group);
    else merged.push(group);
  }
  const batches = merged
    .map<QaBatch>((items, i) => ({
      seq: i + 1,
      time: items.map((e) => e.createdAt).find(Boolean),
      groups: types
        .map<EventGroup>((type) => ({
          type,
          label: EVENT_TYPE_LABELS[type] || type,
          items: items.filter((e) => e.eventType === type),
        }))
        .filter((g) => g.items.length > 0),
      count: items.length,
    }))
    .reverse(); // 最新一次质检在前
  return { batches, visibleCount: mine.length };
}

export interface EventGroup {
  type: string;
  label: string;
  items: ExplainabilityEvent[];
}

export interface EventPartition {
  /** 命名组（按 types 顺序，组空不渲染；组内倒序=最新在前） */
  groups: EventGroup[];
  /** 「其他事件」：eventType 非空 且 不在 types 且 不在 reserveTypes（showOthers 时才收集） */
  other: ExplainabilityEvent[];
  /** 本卡可见事件总数（groups items 和 + other 长度）——空态判定与页脚计数用 */
  visibleCount: number;
}

/**
 * 按白名单分区事件（纯函数，可单测）。
 *
 * @param events 全量事件（hook 读回未过滤）
 * @param types  命名组白名单（本卡负责展示的类型）
 * @param opts.showOthers   是否渲染「其他事件」组（未匹配任何已知归属的类型）
 * @param opts.reserveTypes 归属其他页签的类型——本卡不展示，也不进其他组（防重复）
 */
export function partitionEvents(
  events: ExplainabilityEvent[],
  types: string[],
  opts: { showOthers?: boolean; reserveTypes?: string[] } = {},
): EventPartition {
  const reserve = opts.reserveTypes ?? [];
  const groups = types
    .map((type) => ({
      type,
      label: EVENT_TYPE_LABELS[type] || type,
      items: events.filter((e) => e.eventType === type).reverse(),
    }))
    .filter((g) => g.items.length > 0);
  const other = opts.showOthers
    ? events.filter((e) => e.eventType && !types.includes(e.eventType) && !reserve.includes(e.eventType))
    : [];
  const groupCount = groups.reduce((n, g) => n + g.items.length, 0);
  return { groups, other, visibleCount: groupCount + other.length };
}

// ── rules[] 判定明细聚合（spec：质检透明化与免输入操作 2026-10-08 PR-B）──
// 数据源=QA_CHAPTER_GATE / QA_REPORT_GATE 事件 artifact 的 rules[]（通过也留痕——
// 章级每章一条含全章规则，报告级一条含跨章规则；QA_RULE_OUTCOME 钻取事件 artifact 是
// 单对象无 rules[]，不参与本聚合，批次内走原命名组渲染兜底）。

/** QA gate artifact rules[] 元素（后端 EventJson.jsonRuleOutcome / jsonRuleOutcomeSkipped 产出）。
 * PR-A 契约：全条带 category（六分类键，QaCatalog 单源）；⊘ 行 skipped:true + skipReason 且
 * <b>passed 键不出</b>（判定未执行≠false，防 falsy 落 ✗）；severity 词表 fatal/warning/hint。 */
export interface RuleOutcomeEntry {
  type?: string;
  section?: string;
  sectionTitle?: string;
  /** 判定结果；⊘ 未适用行不出该键 */
  passed?: boolean;
  desc?: string;
  value?: string;
  severity?: string;
  fired?: boolean;
  suggestion?: string;
  findingId?: string;
  /** 会话内已忽略（QA_DISMISS）：规则仍被查、rules[] 留痕但标注 */
  dismissed?: boolean;
  /** 六分类键（structure_completeness 等；旧事件可能缺省） */
  category?: string;
  /** ⊘ 未适用显式行（后端跳过分支造行） */
  skipped?: boolean;
  skipReason?: string;
}

/** 解析 artifact JSON 的 rules 明细；非 QA gate / 旧事件 / 解析失败 → null（回退原详情文本）。 */
export function parseRules(artifact?: string): RuleOutcomeEntry[] | null {
  if (!artifact) return null;
  try {
    const obj = JSON.parse(artifact);
    if (Array.isArray(obj?.rules) && obj.rules.length > 0) return obj.rules as RuleOutcomeEntry[];
    return null;
  } catch {
    return null;
  }
}

/** 单条规则四态：✓通过 / ⚠注意（非致命失败：severity warning/hint）/ ✗失败（致命或无 severity）/
 * ⊘未适用。⊘ 优先判（spec OQ4 拍板：skipped=true 不落入 passed falsy 的 ✗ 误判）。 */
export type RuleState = 'passed' | 'warned' | 'failed' | 'skipped';

export function ruleState(r: RuleOutcomeEntry): RuleState {
  if (r.skipped === true) return 'skipped';
  if (r.passed === true) return 'passed';
  if (r.severity === 'warning' || r.severity === 'hint') return 'warned';
  return 'failed';
}

/** 批次四态计数（GitHub Checks 式头部徽标数据源）+ 覆盖分类数（distinct category 键）。
 * 口径：每条 rules[] 行一票（含 ⊘ 显式行、含已忽略行——检查结果本身不因用户忽略而改判，
 * 防「静默全绿」假象）；categories 供「覆盖 X 类」。 */
export interface RuleTallies {
  passed: number;
  warned: number;
  failed: number;
  skipped: number;
  /** 覆盖的分类数（distinct category；旧事件无 category 不计） */
  categories: number;
}

export function rulesTallies(rules: RuleOutcomeEntry[]): RuleTallies {
  const t: RuleTallies = { passed: 0, warned: 0, failed: 0, skipped: 0, categories: 0 };
  const cats = new Set<string>();
  for (const r of rules) {
    t[ruleState(r)] += 1;
    if (r.category) cats.add(r.category);
  }
  t.categories = cats.size;
  return t;
}

/** 分类分组（批次展开视图）：key=六分类键（''=旧事件无 category 兜底桶「未分类」）；
 * name=目录端点下发的中文名（后端单源，前端零硬编码）；counts=组内四态计数；
 * items 非通过行（✗/⚠/⊘）置前、通过行殿后（组内失败一眼可见）。 */
export interface RuleCategoryGroup {
  key: string;
  name: string;
  counts: { passed: number; warned: number; failed: number; skipped: number };
  items: RuleOutcomeEntry[];
}

/**
 * rules[] 按六分类分组（纯函数）。排序=失败类置顶：有 ✗ 的组最先，次 ⚠，次 ⊘，纯 ✓ 殿后；
 * 同级按目录声明序（catalog 传目录端点 categories 的 key/name，提供顺序+中文名），
 * 无目录（拉取失败/旧版后端）退化为首次出现序 + 键原文作名——分组结构不依赖目录可用性。
 */
export function groupRulesByCategory(
  rules: RuleOutcomeEntry[],
  catalog?: Array<{ key: string; name: string }>,
): RuleCategoryGroup[] {
  const order = new Map<string, number>();
  const names = new Map<string, string>();
  (catalog ?? []).forEach((c, i) => {
    order.set(c.key, i);
    names.set(c.key, c.name);
  });
  const groups = new Map<string, RuleCategoryGroup>();
  for (const r of rules) {
    const key = r.category ?? '';
    let g = groups.get(key);
    if (!g) {
      g = {
        key,
        name: names.get(key) || key || '未分类',
        counts: { passed: 0, warned: 0, failed: 0, skipped: 0 },
        items: [],
      };
      groups.set(key, g);
    }
    g.counts[ruleState(r)] += 1;
    g.items.push(r);
  }
  const list = [...groups.values()];
  for (const g of list) {
    // 非通过行置前（sort 稳定，同类保持原序），通过行殿后
    g.items.sort((a, b) => (ruleState(a) === 'passed' ? 1 : 0) - (ruleState(b) === 'passed' ? 1 : 0));
  }
  const rank = (g: RuleCategoryGroup) =>
    g.counts.failed > 0 ? 0 : g.counts.warned > 0 ? 1 : g.counts.skipped > 0 ? 2 : 3;
  const catIdx = (g: RuleCategoryGroup) => (g.key && order.has(g.key) ? order.get(g.key)! : 99);
  // sort 稳定：同级同目录位次保持首次出现序（无目录时的退化序由此而来）
  list.sort((a, b) => rank(a) - rank(b) || catIdx(a) - catIdx(b));
  return list;
}

// ── 面板三层分节（2026-10-09 拍板①：固定 章级/规则判定/报告级 三层，防同一 finding
//    在「六分类组 + 规则判定平铺」两套结构各出现一次；纯函数可单测，零正则——只解析
//    结构化 artifact JSON，不碰气泡文本）──

/** QA_RULE_OUTCOME 钻取事件 artifact（单对象，无 rules[]——parseRules 对它返回 null）。
 * 后端契约（ReportQaRunner.buildRuleOutcomeEvents / ReportAgentFactory 三处构造点）：
 * generic 链 5 键含 findingId；EDD 链 4 键无 findingId；layer=三层归属
 * （QaCatalog.layerOf 单源，2026-10-09 二轮拍板；legacy 事件缺省走 layerByRuleType 反查）。 */
export interface RuleOutcomeArtifact {
  chapterId?: string;
  sectionId?: string;
  ruleType?: string;
  severity?: string;
  findingId?: string;
  layer?: string;
}

/** 解析钻取事件 artifact；gate artifact（含 rules[]）/非 JSON/无键 → null。 */
export function parseOutcomeArtifact(artifact?: string): RuleOutcomeArtifact | null {
  if (!artifact) return null;
  try {
    const obj = JSON.parse(artifact);
    if (obj && !Array.isArray(obj.rules) && (obj.ruleType || obj.findingId)) {
      return obj as RuleOutcomeArtifact;
    }
    return null;
  } catch {
    return null;
  }
}

/** 去重锚键：`ruleType|section`（跨链可靠——gate rules[] 行与钻取 artifact 同源同值）。 */
function anchorKey(ruleType?: string, section?: string): string {
  return (ruleType ?? '') + '|' + (section ?? '');
}

/** 批内去重锚集：QA_RULE_OUTCOME 的 findingId（generic 链直供）∪ ruleType|section
 * 结构锚（EDD 链 4 键 artifact 无 findingId 的跨链补全）。gate 清单命中锚的行跳过
 * ——同一 finding 只在规则判定层出现一次。 */
export function outcomeAnchors(events: ExplainabilityEvent[]): Set<string> {
  const s = new Set<string>();
  for (const e of events) {
    if (e.eventType !== 'QA_RULE_OUTCOME') continue;
    const a = parseOutcomeArtifact(e.artifact);
    if (!a) continue;
    if (a.findingId) s.add(a.findingId);
    s.add(anchorKey(a.ruleType, a.sectionId));
  }
  return s;
}

/** 批内 gate rules[] 行索引：findingId 与 ruleType|section 双键 → 行。规则判定层行
 * 反查 category 小签/sectionTitle/建议——钻取 artifact 本身无 category（六分类
 * 后端单源在 gate rules[] 行）。 */
export function rulesByFindingId(events: ExplainabilityEvent[]): Map<string, RuleOutcomeEntry> {
  const m = new Map<string, RuleOutcomeEntry>();
  for (const e of events) {
    if (e.eventType !== 'QA_CHAPTER_GATE' && e.eventType !== 'QA_REPORT_GATE') continue;
    for (const r of parseRules(e.artifact) ?? []) {
      if (r.findingId) m.set(r.findingId, r);
      m.set(anchorKey(r.type, r.section), r);
    }
  }
  return m;
}

/** gate rules[] 行按锚去重：命中 outcome 的行不再出现在章级/报告级展开清单（规则
 * 判定层唯一呈现）；⊘/dismissed（后端跳过钻取事件，锚集必不含）保留。 */
export function dedupeAgainstOutcomes(rules: RuleOutcomeEntry[], anchors: Set<string>): RuleOutcomeEntry[] {
  return rules.filter((r) => {
    if (r.skipped || r.dismissed) return true;
    if (r.findingId && anchors.has(r.findingId)) return false;
    return !anchors.has(anchorKey(r.type, r.section));
  });
}

/** 规则判定层渲染行（QA_RULE_OUTCOME × gate 行索引）：标题/小签/建议来自 gate 行
 * 结构化字段反查，缺省退化事件自身字段（legacy 优雅降级——desc 退 event.basis/evidence）。
 * title=栏位标题（gate sectionTitle 优先）、typeLabel=规则名——镜像 RuleRow 双段式，
 * 防 basis 复合串（ruleType 栏位：依据）与 evidence 行内自我复述。 */
export interface OutcomeRow {
  title: string;
  /** 规则名次级标注（gate.type / artifact.ruleType 反查；与 title 相同时不渲染） */
  typeLabel?: string;
  /** failed=✗ / warning|hint=⚠（事件 status 透传） */
  status: string;
  desc: string;
  /** 六分类键（gate 行反查；无索引命中=旧版后端，小签缺省不渲染） */
  category?: string;
  /** 三层归属（artifact.layer 后端单源 → layerByRuleType[ruleType] 目录反查 →
   *  chapter_level 兜底=镜像后端 layerOf 未知口径；面板按此分节 章级/报告级/语义通读） */
  layer: string;
  findingId?: string;
  dismissed?: boolean;
  /** 章锚（artifact.chapterId，与 ReportPanel 章节锚同命名空间 chapter_chN）——generic 链
   *  5 键 artifact 才有；行级 📍 定位按钮据此跳转正文所在章，EDD 链 4 键无此键则不渲染。 */
  chapterId?: string;
}

export function outcomeRows(
  events: ExplainabilityEvent[],
  byId: Map<string, RuleOutcomeEntry>,
  layerByRuleType?: Record<string, string>,
): OutcomeRow[] {
  const rows: OutcomeRow[] = [];
  for (const e of events) {
    if (e.eventType !== 'QA_RULE_OUTCOME') continue;
    const a = parseOutcomeArtifact(e.artifact);
    const gate = (a && (byId.get(a.findingId ?? '') ?? byId.get(anchorKey(a.ruleType, a.sectionId)))) || undefined;
    const title = gate?.sectionTitle || e.basis || a?.ruleType || gate?.type || '规则判定';
    const typeLabel = gate?.type || a?.ruleType;
    const desc = e.evidence || gate?.desc || e.basis || '';
    const ruleType = a?.ruleType || gate?.type;
    rows.push({
      title,
      typeLabel: typeLabel && typeLabel !== title ? typeLabel : undefined,
      status: e.status || (a?.severity === 'warning' || a?.severity === 'hint' ? 'warning' : 'failed'),
      desc: gate?.suggestion ? `${desc}（建议：${gate.suggestion}）` : desc,
      category: gate?.category,
      layer: a?.layer || (ruleType ? layerByRuleType?.[ruleType] : undefined) || 'chapter_level',
      findingId: a?.findingId ?? gate?.findingId,
      dismissed: gate?.dismissed,
      chapterId: a?.chapterId,
    });
  }
  return rows;
}

/** 分类小签中文名：目录单源注入，缺省键原文；无分类返回 ''（调用方不渲染小签）。 */
export function categoryLabel(category: string | undefined, catalog?: Array<{ key: string; name: string }>): string {
  if (!category) return '';
  return catalog?.find((c) => c.key === category)?.name ?? category;
}

/** 面板行内操作话术（P1 spec 2026-10-12 §6，跨栈契约——改话术两侧扫）：
 *  - 必须用 F-id 形态，禁「第n项」——面板行序 ≠ 优化清单序，序号跨栈错位=静默改错章；
 *    F-id 是内容指纹（QualityFinding.fingerprint），在 WriteChapterTool.resolveRefs 非序号
 *    形态直接透传，无清单快照也不会错位。
 *  - fix「一键修正 F-xxx」命中 LeadDeepAgentRunner 确定性路由（F- 形态扩展，断点⑧同修）；
 *    dismiss「忽略 F-xxx」走既有 LLM 语义路由 → quality_dismiss（与聊天动线忽略按钮同通道）。
 *  - 生成清单走既有话术「优化」（QuickActionBuilder.qaResultActions 同款，不在此函数职责内）。 */
export function findingActionMessage(action: 'fix' | 'dismiss', findingId: string): string {
  return action === 'fix' ? `一键修正 ${findingId}` : `忽略 ${findingId}`;
}

// ── 状态级动线收敛（spec《接下来行合并》v3 §2.7，2026-10-14 拍板⑧）──
// 正文状态级按钮收敛进「接下来」行：前端白名单过滤（ChatContainer quickActionFilter +
// useIdleSuggestions pendingGroupFilter 同用本函数），后端 QuickActionBuilder 挂载零改动、
// 通用页零波及、删过滤表即回滚。实例级动作（fix_/fill_/detail_/dismiss_ 前缀带 findingId
// + confirm_all）曾按本条保留正文——后经《操作收编》决策点②推翻（P3⑤ 撤退进面板，见下节）；
// adopt_/rewrite_now 仍在正文（链 B 意见确认 Modal 指纹与面板批执行不同源）。

/** 状态级动线 id 白名单（⚠ 跨栈契约：与后端 QuickActionBuilder 七组构造点一一对应——
 *  qaResultActions=[gen_list,recheck] / optimizeDoneActions=[recheck,re_rate] /
 *  ratingResultActions=[gen_rewrite_plan,re_rate] / reportDoneActions=[qa_entry(,rate_entry)] /
 *  rewriteDoneActions=[re_rate] / optimizationCenterActions=[open_opt_center]。
 *  双向锁测试：本侧 quickActionFilter.test「集合锁」+ 后端 QuickActionBuilderTest
 *  「状态级id清单锁」——任一侧增删状态级 id，两侧测试都要跟着改。
 *  fail-open：只滤已知状态级 id，未知 id 一律保留（后端新增动线最坏=两套并存，不误杀）。 */
export const STATEFUL_QUICK_ACTION_IDS = new Set([
  'gen_list', 'recheck', 're_rate', 'gen_rewrite_plan', 'qa_entry', 'rate_entry', 'open_opt_center',
]);

/** 滤掉状态级动作（纯函数零副作用）：组内按白名单过滤 actions，滤后空组整组丢弃
 *  （空组渲染出来是无按钮的空壳气泡）。入参数组与组对象均不修改。 */
export function dropStatefulQuickActions(groups: QuickActionGroup[]): QuickActionGroup[] {
  return groups
    .map((g) => ({ ...g, actions: g.actions.filter((a) => !STATEFUL_QUICK_ACTION_IDS.has(a.id)) }))
    .filter((g) => g.actions.length > 0);
}

// ── 消息尾逐项操作按钮撤退（spec《操作收编》决策点②，2026-10-15 P3⑤）──
// 「Phase 3 优化中心面板补单点粒度后，真按钮进面板、消息尾组撤退（消息级挂载的短命根源
// 一并消除）」——optimize_list 组逐项按钮四类承接面（P3① 已交付）：fix_=面板行级「⚡ 修正」
// F-id 直发单批预览；fill_=③类行 Input 给值；detail_=行内直接展示 failMsg/建议/教学句；
// dismiss_=行级「🙈 忽略」；confirm_all=面板勾选批执行。rewrite_now（B 链定向重写）不在
// 撤退面——意见确认 Modal 载荷走消息级指纹，面板链 B 批执行语义不同源。
// 实现走前端渲染过滤（拍板⑧同款）：后端 QuickActionBuilder 构造与话术契约零改动
// （QuickActionBuilderTest 18 用例+路由判定锁不动），播报表格「怎么处理」列话术兜打字，
// 删过滤即回摆。⚠ 通用页（AgentChatView 不传 filter）维持现状=既有边界非本片引入。

/** optimize_list 逐项按钮 id 前缀（⚠ 跨栈契约：后端 optimizeListActions 构造点
 *  fix_/fill_/detail_/dismiss_ + 组尾 confirm_all——改动两侧同步）。 */
export const ITEM_QUICK_ACTION_PREFIXES = ['fix_', 'fill_', 'detail_', 'dismiss_'] as const;

/** 逐项操作按钮判定（前缀命中或批级 confirm_all）——quickActionFilter 消费。 */
export function isItemQuickAction(id: string): boolean {
  return id === 'confirm_all'
    || ITEM_QUICK_ACTION_PREFIXES.some((p) => id.startsWith(p));
}

/** 写作视图消息尾动线统一判定（拍板⑧状态级 + P3⑤ 项级同源 + 2026-10-15 镜像 chip 去重）：
 *  ChatContainer quickActionFilter 谓词与 useIdleSuggestions pendingGroupFilter 组级过滤共用——
 *  渲染层与联想抑制所见一致（组滤空=无可见动线=联想照常弹，不留「无按钮也无联想」空档）。
 *
 *  rewrite_now 一并滤除（用户拍板「不要显示无用的气泡」）：S2《猜你想问与接下来行全链状态联动》
 *  （#42 P6）起，接下来行已有持久镜像 chip「按意见定向重写」（REWRITE_PLAN_CREATED>REWRITE_EXECUTED
 *  派生，刷新不失），正文再挂一颗同语义按钮=重复的无用气泡。滤除只影响渲染——组仍在 store，
 *  意见清单指纹（RP-xxx action.message）由 WritingAgentView case 'rewriteNow' 从 messages 原表捞取，
 *  零损失。原「组级抑制面 ≠ 正文渲染面」的特例分歧至此消除，两面完全同判定。 */
export function writingViewQuickActionFilter(id: string): boolean {
  return !STATEFUL_QUICK_ACTION_IDS.has(id) && !isItemQuickAction(id) && id !== 'rewrite_now';
}

/** 组级形态（pendingGroupFilter 消费）：逐动作套用 writingViewQuickActionFilter，滤后空组整组丢弃
 *  （与渲染面同判定——rewrite_now 已在谓词内，无需特例）。 */
export function dropWritingViewQuickActions(groups: QuickActionGroup[]): QuickActionGroup[] {
  return groups
    .map((g) => ({ ...g, actions: g.actions.filter((a) => writingViewQuickActionFilter(a.id)) }))
    .filter((g) => g.actions.length > 0);
}

// ── 已处理 finding 摘要提取（spec《猜你想问消费处理状态》S4，2026-10-15）──
// 闲时联想「猜了又猜已处理问题」根修：联想端点 body 增 handled 字段（后端 SuggestionController
// 规则 7——已修正/已忽略的问题勿再推荐同主题问句）。单一事实源=事件流 artifact：QA_OPTIMIZE
// 的 appliedItems（逐项「F-xxx kind 章/节 detail」账本）+ QA_DISMISS 的 findingIds（F-id 裸键，
// 加「已忽略 」前缀对齐账本语感）。≤5 条喂 LLM（系统词免 token 膨胀），最新事件优先。

/** appliedItems/findingIds 条目里的 F-id 形态（去重键——同一 finding 在两类回执都出现时只收一次）。 */
const FID_RE = /F-[0-9A-Za-z]+/;

/** 从质检事件流提取已处理 finding 显示摘要（纯函数）：按事件时间降序（最新回执优先）遍历
 *  QA_OPTIMIZE/QA_DISMISS，artifact JSON 解析失败跳过（历史行可能非法 JSON——轻量兜底不炸），
 *  F-id 去重、至多 5 条。入参零副作用。 */
export function extractHandledTopics(events: ExplainabilityEvent[]): string[] {
  const receipts = events
    .filter((e) => e.eventType === 'QA_OPTIMIZE' || e.eventType === 'QA_DISMISS')
    .sort((a, b) => createdAtMs(b) - createdAtMs(a));
  const seen = new Set<string>();
  const out: string[] = [];
  for (const e of receipts) {
    if (!e.artifact) continue;
    let items: string[] = [];
    try {
      const a = JSON.parse(e.artifact) as { appliedItems?: unknown; findingIds?: unknown };
      const raw = e.eventType === 'QA_OPTIMIZE' ? a.appliedItems : a.findingIds;
      if (Array.isArray(raw)) {
        items = raw.filter((x): x is string => typeof x === 'string' && x.trim().length > 0)
          .map((x) => (e.eventType === 'QA_DISMISS' ? `已忽略 ${x.trim()}` : x.trim()));
      }
    } catch { /* 历史行非法 JSON：跳过该事件，不炸整条联想链 */ }
    for (const it of items) {
      const key = it.match(FID_RE)?.[0] ?? it;
      if (seen.has(key)) continue;
      seen.add(key);
      out.push(it);
      if (out.length >= 5) return out;
    }
  }
  return out;
}

// ── 组内动作消息提取（S3 镜像执行词，2026-10-15 P2-①）──

/** 组内动作消息提取（S3 镜像执行词，接下来行 chip 复用组内现成话术）：同 anchor 新事件
 *  替换旧组（types.ts QuickActionGroup 契约）——遍历序后写覆盖=取最新组。返回 undefined=
 *  组不在场（渲染态刷新即失），调用方自备回退词。DeepAgent 无记忆纪律：组 message 是
 *  唯一转录材料，镜像 chip 发送词与正文/面板按钮同源（防手打话术丢指纹）。 */
export function latestGroupMessage(messages: Array<{ quickActions?: QuickActionGroup[] }>,
                                   anchor: string, actionId: string): string | undefined {
  let msg: string | undefined;
  for (const m of messages) {
    for (const g of m.quickActions ?? []) {
      if (g.anchor === anchor) {
        const a = g.actions.find((x) => x.id === actionId);
        if (a?.message) msg = a.message;
      }
    }
  }
  return msg;
}
