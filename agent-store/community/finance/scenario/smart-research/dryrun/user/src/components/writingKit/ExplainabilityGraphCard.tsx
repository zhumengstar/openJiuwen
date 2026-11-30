import { useMemo, useState, type KeyboardEvent } from 'react';
import { Button, Empty, Modal, Tag } from 'antd';
import { ReloadOutlined, DownOutlined, RightOutlined, ZoomInOutlined } from '@ant-design/icons';
import type { Thread } from '@/types';
import {
  useExplainabilityGraph,
  type ExplainabilityChain,
  type ExplainabilityConclusion,
  type ExplainabilityGraph,
  type ExplainabilityNode,
  type LlmsJudgeFinding,
} from '@/hooks/useExplainabilityGraph';
import { pickKeyChains, isAdvisoryFail, ddChainQuestion, eddChainQuestion, ddRuleFaceCn, ddContentHeadline, conclSecondaryEntry,
  ddChapterCn, ddConclusionMetaLine, ddSideRegionHead, ddSummaryShortOf, ddDepRangeLabel, DD_CONCLUSION_UNREAD } from './graphSelection';
import { buildDepBus, DEP_COLOR, type DepBus } from './graphDepEdges';
import GraphRiskBand from './GraphRiskBand';

/**
 * EDD 事后反查可解释性推导卡（「推导图」页签默认视图）。
 *
 * 布局 = 汇聚漏斗「结论置顶 + 链向上汇入」（用户 2026-09-15 定稿，原型
 * dryrun/docs/edd-derivation-funnel-mockup.html；spec 见 tasks/edd-explainability-funnel-port/plan.md）：
 * 结论紧凑卡置顶，每条链一根竖线在下方，曲线向上汇入结论（「多链合成一论」不再读成「结论往下散开」）。
 * 失败链整链红色、默认展开 4 步（产出→评估→规则→输入，反向追根）；通过链默认收起为竖线 +
 * 「＋ 判定通过 ▾」徽章（＋=可展开，旁注判定结果，不用点开也知道过了）。
 * 节点 = 后端真实规则执行产物（含中间证据）；后端 graph JSON 契约零变更。
 *
 * 交互模型（用户 2026-09-15 拍板，Codex BLOCKER 修复）：右栏缩略图 = 静态示意（!504 viewBox 等比
 * fit + 包装层点击任意处放大），图内零 onClick/tabIndex；展开/收回/看详情全部在放大 Modal 内——
 * GraphSvg `interactive` 旗标区分双实例；Modal destroyOnClose 卸载 FunnelCanvas → open 态随卸载
 * 重置默认（失败链展开、其余收起），与右栏静态默认态天然一致。
 *
 * 展示口径（沿用 wave-2 定稿）：
 *   · 默认「精选关键链」≤10 条：失败链**全部**上图（豁免上限，>10 失败也不藏——冲突可见）→
 *     报告级跨章/完整性链 → 每章 1 条代表。章选择器已删（漏斗形态下逐章下钻无增量——用户
 *     2026-09-15 拍板），>10 条通过链未展示由 meta「另有 N 条通过未展示」如实披露。
 *   · 未触发/栏位跳过链不进漏斗（示例平台护栏①），由折叠区两行 + meta 计数承接 → 收起徽章只有
 *     通过/失败两态，无「未触发」变体。
 *   · 计数对账：折叠/计数以选择器作用域全量链（scopeChains）为准，图内展示只是子集（评审 M2）；
 *     结论卡综合句 N=图内链数，全量口径看 meta 行（title 免责）。
 *   · 全中文化：RULE_CN/RULE_QUESTION/origin chip，全部取自 graph JSON，后端零改动。
 *   · 判定证据披露（护栏④）：大图内点击芯片看详情（读取栏位/规则参数/判定证据/产出）。
 *
 * 诚实性三重标注（产物重建，非实时记录）：
 *   ① meta 计数（含「另有 N 条通过未展示」+ §9.4 取值尾段）② 判定产出节点 origin=judgment_unrecorded
 *   虚线 + 「判定过程未留痕」回退短标（旧缓存 JSON 无 origin 字段不崩） ③ honestNotes 清单。
 */

// ---- 汇聚漏斗几何常量（原型口径 edd-derivation-funnel-mockup.html；逻辑像素，fit 态由 viewBox 等比缩放） ----
const COL_MAX = 138;         // 链列宽上限（原型 .chain 138px）
const COL_GAP = 14;          // 列间距（原型 gap 14px）
const PAD_X = 24;            // 画布左右留白
const CANVAS_MIN_W = 640;    // 画布最小宽：少链（n=1-2）时兜底，保证结论卡在位且单链居中
const CANVAS_TARGET_W = 960; // 列宽收缩基准：n 列时 w=min(138,(960-gap*(n-1))/n)；失败链豁免精选可 >10 列，防溢出（spec D8③）
const CARD_TOP = 14;         // 结论卡 top
const CONVERGE_H = 84;       // 汇聚区高（漏斗剪影+曲线所在，原型 .converge 84px）
const EDGE = '#8a94a6';      // 通过链汇聚曲线灰
const EDGE_W = 1.6;
const FAIL_COLOR = '#cf1322';
const PASS_COLOR = '#389e0d';
const UNRECORDED_COLOR = '#c0a24a';
/** 步骤芯片角色配色（视觉规格：输入蓝 / 规则橙 / 评估紫 / 产出绿），按 node.layer 取。 */
const STEP_COLOR: Record<number, string> = { 0: '#1c7ed6', 1: '#e8590c', 2: '#5b6ee8', 3: '#1f9d6b' };
/** 步骤芯片浅底（原型 --bg-in/rule/eval/out）。 */
const STEP_BG: Record<number, string> = { 0: 'var(--sem-primary-soft)', 1: '#fff4ec', 2: '#f0f2ff', 3: '#eefaf4' };
/** 步骤芯片 tag 人话（原型口径）：layer → 标签。 */
const STEP_TAG: Record<number, string> = {
  0: '输入 · 工单原始值',
  1: '规则 · 检查了什么',
  2: '评估 · 判定结果',
  3: '产出 · 报告里写的值',
};
/** 收起徽章文案（D5：nofire 不进漏斗，只有 通过/失败 两态）。 */
const BADGE_TEXT = { pass: '判定通过', fail: '判定失败' } as const;

// ---- DD（尽调）场景常量：并列区（ch6-8 递进/收尾章，证据独立成章不汇入结论） ----
/** 并列区画布宽（rail 缩略态 viewBox 基准，等比 fit；原型=横排三章 par-group flex:1 1 0）。 */
const SIDE_W = 452;
/** Modal 大图并列区单章宽（横排 3 章，mini 卡顶边与左侧主结论卡齐高——用户 2026-09-16 对照原型纠偏：
 *  此前误做成右栏纵向堆叠窄列）。SVG 交互态用固定 px，超出视口走 Modal body 横向滚动（主漏斗同口径）。 */
const SIDE_COL_W = 204;
const SIDE_GAP = 12;
const SIDE_PAD = 10;
/** DD 输入节点步骤 tag（输入=检索来源，非工单原始值）。 */
const STEP_TAG_DD: Record<number, string> = {
  0: '输入 · 检索来源',
  1: STEP_TAG[1],
  2: STEP_TAG[2],
  3: STEP_TAG[3],
};
/** DD origin 语义覆写在 ORIGIN_CN 声明之后（见下）。 */

/** 角色配色（视觉规格：val 蓝 / rule 橙 / eval 紫 / out 绿 / final 蓝边；nofire 灰）。 */
const CLS_COLOR: Record<string, string> = {
  val: '#1c7ed6',
  rule: '#e8590c',
  eval: '#5b6ee8',
  out: '#1f9d6b',
  final: '#5b6ee8',
};
const NOFIRE_COLOR = '#b7c0d8';

/**
 * origin 来源语义 → 中文标签 + 颜色（能力②：输入/产出卡面标值从哪来，接收者不再误判「不一致 bug」）。
 * 取值与后端 DerivationAnalyzer origin 约定一一对应；旧缓存 JSON 无 origin 字段 → 不渲染 chip。
 */
const ORIGIN_CN: Record<string, { label: string; color: string }> = {
  db_raw: { label: '工单库码值', color: '#1c7ed6' },
  db_normalized: { label: '工单库值', color: '#4c6ef5' },
  cross_chapter: { label: '跨章统计', color: '#7048c8' },
  report_final: { label: '报告正文终值', color: '#1f9d6b' },
  db_value: { label: '工单拉取值', color: '#1f9d6b' },
  eval_conclusion: { label: '评估结论', color: '#e8590c' },
  judgment_unrecorded: { label: '判定产物·未留痕', color: '#c0a24a' },
};

/** DD origin 语义覆写：输入节点值=检索来源（非工单库），其余沿用 EDD 语义。 */
const ORIGIN_CN_DD: Record<string, { label: string; color: string }> = {
  ...ORIGIN_CN,
  db_normalized: { label: '检索来源', color: '#1c7ed6' },
};

/** 规则 type → 中文名（读自 skill.schema 语义；展示层只读映射，不改后端产物）。 */
const RULE_CN: Record<string, string> = {
  cross_chapter_not: '跨章互斥校验',
  completeness_check: '完整性校验',
  enum_check: '枚举校验',
  required_if: '条件必填',
  required_if_any: '任一必填',
  required_if_other_field: '他栏条件必填',
  required_if_other: '他栏条件必填',
  field_consistency: '字段一致性',
  not_contradict: '互斥矛盾',
  suspicious_combo: '可疑组合',
  date_not_before: '日期下限校验',
  date_not_before_field: '日期比对校验',
  expiry_calc: '有效期计算',
  expiry_by_age: '按龄有效期',
  multi_select_allowed: '多选允许',
  not_template_only: '非模板占位',
  marriage_age_check: '结婚年龄校验',
  aml_ref_check: 'AML命中校验',
  skip_section_if: '跳段条件',
  consistency_note_required: '矛盾注明校验',
  // DD（尽调）内存合成规则五类 + 章字数（评估对象=检索来源写作的章正文段）
  word_count: '字数达标',
  citation_density: '引用密度',
  key_points: '要点覆盖',
  source_annotation: '来源标注',
  forbidden: '禁语规避',
  min_total_words: '章字数达标',
};

/**
 * 规则 type → 接收者视角的「检查问题」（列头用）。
 * 规则名（AML命中校验/可疑组合…）是开发行话，接收者读不懂；列头改成这条链在回答的问题，
 * 前缀 §节号 锚定到报告位置，如「§6.24 引用特征与命中一致？」。
 */
const RULE_QUESTION: Record<string, string> = {
  aml_ref_check: '引用特征与命中一致？',
  not_template_only: '正文实写非占位符？',
  completeness_check: '各章栏位齐全？',
  suspicious_combo: '无可疑组合？',
  enum_check: '选项合法？',
  cross_chapter_not: '跨章禁选一致？',
  marriage_age_check: '婚龄达标？',
  field_consistency: '前后表述一致？',
  not_contradict: '无矛盾？',
  consistency_note_required: '矛盾已注明？',
  required_if: '必填已填？',
  required_if_any: '必填已填？',
  // DD（尽调）
  word_count: '字数在要求区间？',
  citation_density: '引用密度达标？',
  key_points: '要点覆盖齐全？',
  source_annotation: '来源已标注？',
  forbidden: '无禁语？',
  min_total_words: '全章字数达标？',
};

/**
 * 判定证据键 → 人话标签（对抗评审 #3B：actual/matched/unparsable 是执行器行话，
 * 复核岗读不懂；未收录键原样透出键名，不瞎编）。
 */
const RULE_EVIDENCE_CN: Record<string, string> = {
  actual: '实际值', refValue: '引用值', thisValue: '本栏值', condValue: '条件值', whenValue: '条件值',
  whenActual: '条件实际值', condActual: '条件实际值', matched: '命中', unchecked: '未核项',
  unparsable: '无法解析内容', age: '判定年龄', ageAtIssue: '签发时年龄', issueAge: '签发时年龄',
  birth: '出生日期', permanent: '永久有效', translated: '码值译文', tokenResults: '分词结果',
  refField: '引用栏位', thisField: '本栏位', field: '栏位', skipReason: '跳过原因', result: '判定结果',
  compare: '比对', diffDays: '相差天数', within30d: '30天内', min: '年龄下限', max: '年龄上限',
  multiSelect: '多选拆分', templateOnly: '纯模板占位', chapterNonEmptyCounts: '各章非空栏位数',
  hitCodes: '工单命中R码', valueCodes: '正文引用R码', hits: '命中特征', amlField: 'AML栏位',
  state: '校验状态', purposeIn: '在名单内', extracted: '抽取内容', extract: '抽取内容',
  // DD（尽调）规则证据键
  wordCount: '字数', sourceCount: '来源标注数', annotationCount: '来源标注数',
  density: '引用密度（条/千字）', threshold: '阈值', covered: '已覆盖要点',
  missing: '缺失要点', total: '要点总数', scanned: '扫描禁语数', section: '段落',
};

/** 长文本截成最多 maxLines 行（每行 maxCharsPerLine 字符），末行以 … 收尾。 */
function truncateLines(s: string | undefined, maxCharsPerLine: number, maxLines: number): string[] {
  const t = (s ?? '').replace(/\s+/g, ' ').trim();
  if (!t) return ['（空）'];
  const out: string[] = [];
  for (let i = 0; i < t.length && out.length < maxLines; i += maxCharsPerLine) {
    out.push(t.slice(i, i + maxCharsPerLine));
  }
  if (t.length > maxCharsPerLine * maxLines && out.length > 0) {
    const last = out[out.length - 1];
    out[out.length - 1] = last.slice(0, Math.max(1, last.length - 1)) + '…';
  }
  return out;
}

/** 截断单行（行内文案用）。 */
function truncate1(s: string | undefined, n: number): string {
  const t = (s ?? '').replace(/\s+/g, ' ').trim();
  if (!t) return '';
  return t.length > n ? t.slice(0, n - 1) + '…' : t;
}

/** 8 位连续日期人化：19960601 → 1996-06-01（长数字串内部不误切）。 */
function humanizeDates(s: string): string {
  return s.replace(/(^|[^0-9])(\d{4})(\d{2})(\d{2})(?=[^0-9]|$)/g, (_m, p, y, mo, d) => `${p}${y}-${mo}-${d}`);
}

/** 「已更新 HH:mm」新鲜度标注。 */
function fmtTime(ts: number): string {
  const d = new Date(ts);
  return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`;
}

// ---- 汇聚漏斗布局（纯函数：chains + 展开态 → 坐标；渲染只消费坐标，spec D1b/D3） ----

/** 链脚问题（这条链在回答什么，接收者语言——与旧列头胶囊同源）。
 *  DD 六型先走实例化问句（!567：带真数字/真内容，如「全章正文写到 1500 字起线？」）；
 *  EDD enum_check 走实例化问句（2026-09-21 用户走查：三处齐念「选项合法？」看不出查哪个栏位，
 *  现带真实节题+选项数，如「「资金来源」取值在 9 个合法选项内？」）。
 *  其余非 DD/EDD 实例化型/缺参回退静态映射。 */
function chainQuestion(c: ExplainabilityChain): string {
  const type = String(c.rule?.type ?? '');
  return ddChainQuestion(c) ?? eddChainQuestion(c) ?? RULE_QUESTION[type] ?? RULE_CN[type] ?? '该栏位校验是否通过？';
}

/** 展开态步骤芯片的布局坐标 + 预折行文本（渲染不再排版，D4：truncateLines 字符折行）。 */
interface StepPlaced {
  node: ExplainabilityNode;
  x: number;
  y: number;
  w: number;
  h: number;
  vLines: string[];        // 主值折行（产出→评估→规则→输入 反向追根，只布局存在的节点，2-3 步链合法）
  subLine?: string;        // 规则节点辅行（英文类型+面上参数，等宽小字；全量参数在点击详情）
  failed: boolean;         // 评估节点判定失败（红边红点）
  passed: boolean;
}

/** 单链列：收起=竖线+徽章；展开=▴收起+步骤芯片；脚=问题+§+失败徽章。 */
interface FunnelCol {
  id: string;
  chapterId: string;                   // 章 id（账3 依赖汇流排按章 id 定位列 cx；与 chain.chapterId 同命名空间）
  failed: boolean;
  fatal: boolean;
  x: number;
  w: number;
  cx: number;
  open: boolean;                       // 默认态=失败链展开；Modal 内被 openIds 覆写（D3）
  top: number;                         // 列顶 = 汇聚区底
  lineTop: number;
  lineBottom: number;                  // 收起竖线 span（随列拉伸到地面线，原型 min-height+stretch）
  badgeX: number;
  badgeY: number;                      // 收起徽章中心
  steps: StepPlaced[];
  arrows: number[];                    // 步骤间 ▲ 的 y（原型 .step-arrow 字形，非贝塞尔）
  footTop: number;                     // 链脚 top（全列钉同一地面线=最高列底，原型 margin-top:auto）
  head: string | undefined;            // DD 内容门面行「拟写「节题」·查N源」（EDD=undefined 不占行）
  qLines: string[];
  sec: string;
  question: string;
}

interface FunnelCard {
  x: number;
  y: number;
  w: number;
  h: number;
  title: string;
  headLines: string[];       // §9.4 首句（2 行预算：70 字头句不省略号截断——Codex #12；E2E C1 完整句）
  summary: string;           // 综合句：N=图内链数（通过+失败），M=图内失败数（SC6 修正口径=原型）
  failCount: number;
  placeholder: boolean;      // conclusion=null：虚线占位卡（D8①）
  node: ExplainabilityNode | null;  // 大图内点卡→NodeDetail 看分点全文（Q1 拍板去向，复用既有 selected）
}

interface FunnelLayout {
  width: number;
  height: number;
  card: FunnelCard;
  funnelPoly: string;        // 漏斗剪影 polygon points（空串=不画，n=0 空态）
  convergeBottom: number;
  cols: FunnelCol[];
  curves: { d: string; failed: boolean }[];
  dep: DepBus | null;        // 章间依赖汇流排（账3）：null=不渲染（EDD/无依赖数据，图零 diff）
  empty: boolean;            // firedChains=0：空态提示（D8②）
}

/** 汇聚曲线：链列顶 → 结论卡底（向上），markerEnd 箭头指入结论。ex 由调用方沿卡底均布。 */
function convergePath(sx: number, ex: number, yBottom: number, yTop: number): string {
  return `M${sx},${yBottom} C${sx},${yBottom - 16} ${ex},${yTop + 14} ${ex},${yTop}`;
}

/**
 * 汇聚漏斗布局：结论紧凑卡置顶 → 汇聚区（漏斗剪影+每链曲线）→ 链列 → 链脚（同一地面线）。
 * 宽度 = 内容驱动：w = max(PAD_X*2 + n*列宽 + (n-1)*gap, 640)（旧泳道 212n+58 口径留 31% 死白
 * 拉低 fit 缩放比，弃——Codex #6）；列宽 = min(138, (960-gap*(n-1))/n)，失败链豁免精选上限
 * 可 >10 列，防溢出（spec D8③）。单链/少链居中（startX 均分余白，本实现自带，非继承 fanOut 特例）。
 */
/** 布局选项：EDD 全缺省零变化；DD 传 verticalLines/noFunnelPoly/summarySuffix/placeholder 组。 */
interface FunnelOpts {
  /** 汇聚线=垂直并列竖线（x 不扇开不交叉，用户 2026-09-16 拍板「一条条画出来就行」） */
  verticalLines?: boolean;
  /** 不画漏斗剪影（DD 汇总区为平行竖线形态） */
  noFunnelPoly?: boolean;
  /** 结论综合句后缀（DD：ch1-4 素材章链 + 本章链） */
  summarySuffix?: string;
  /** 占位结论卡标题（DD 未读到 §5.4 正文时） */
  placeholderTitle?: string;
  /** 占位结论卡首句（配套 placeholderTitle） */
  placeholderHead?: string;
  /** 章间依赖边（账3，DD 主区：ch1-4→ch5；拍板 ch6-8 数据下发不画线）。缺省=不渲染该层。 */
  depEdges?: { from: string; to: string }[];
}

function layoutFunnel(
  chains: ExplainabilityChain[],
  conclusion: ExplainabilityConclusion | null,
  openIds: Record<string, boolean> = {},
  opts: FunnelOpts = {},
): FunnelLayout {
  const n = chains.length;
  const colW = n === 0 ? COL_MAX : Math.min(COL_MAX, Math.floor((CANVAS_TARGET_W - COL_GAP * (n - 1)) / n));
  const contentW = n * colW + Math.max(0, n - 1) * COL_GAP;
  const width = Math.max(PAD_X * 2 + contentW, CANVAS_MIN_W);
  const startX = Math.round((width - contentW) / 2);

  // 结论紧凑卡（Q1 拍板 2026-09-15：首句+需复核徽章+综合句；分点全文走 NodeDetail，不塞卡面）
  const failedCount = chains.filter((c) => c.fired && !c.passed).length;
  const failNote = failedCount > 0 ? `，${failedCount} 条未通过` : '';
  const summary = opts.summarySuffix
    ? `本结论由 ${n} 条证据链综合得出（${opts.summarySuffix}）${failNote}`
    : `本结论由 ${n} 条证据链综合得出${failNote}`;
  const cardW = Math.min(560, width - PAD_X * 2 - 32);
  const headPer = Math.max(16, Math.floor((cardW - 24) / 11)); // 10.5px 中文 ≈ 11px/字
  const card: FunnelCard = conclusion
    ? {
        x: Math.round((width - cardW) / 2), y: CARD_TOP, w: cardW,
        h: 30 + truncateLines(humanizeDates(conclusion.node.v || conclusion.node.k), headPer, 2).length * 15 + 24,
        title: conclusion.node.k,
        headLines: truncateLines(humanizeDates(conclusion.node.v || conclusion.node.k), headPer, 2),
        summary, failCount: failedCount, placeholder: false, node: conclusion.node,
      }
    : {
        x: Math.round((width - cardW) / 2), y: CARD_TOP, w: cardW, h: 46,
        title: opts.placeholderTitle ?? '§9.4 反调结论',
        headLines: [opts.placeholderHead ?? '未读到 §9.4 正文（非结论不存在）'],
        summary, failCount: failedCount, placeholder: true, node: null,
      };
  const cardBottom = card.y + card.h;
  const convergeBottom = cardBottom + CONVERGE_H;

  // 第一遍：每列展开体与脚高（draftColumns 与 DD 并列区共用）；第二遍钉脚
  const drafts = draftColumns(chains, openIds, convergeBottom, colW, startX);
  const maxColH = drafts.length === 0 ? 0 : Math.max(...drafts.map((d) => d.bodyH + d.footH));
  const cols: FunnelCol[] = pinColumns(drafts, convergeBottom, colW);

  // 章间依赖汇流排（账3）：地面线下方 垂直短桩+水平母线+目标章竖桩向上箭头（不交叉拍板）。
  // depEdges 缺省（EDD/旧缓存）→ null → 层不渲染，图与历史零 diff。
  const groundY = convergeBottom + maxColH;
  const dep = buildDepBus(
    opts.depEdges,
    cols.map((c) => ({ chapterId: c.chapterId, cx: c.cx })),
    groundY,
  );

  // 汇聚曲线：EDD=沿卡底均布 fan（旧口径零变化）；DD=垂直并列竖线（x 不扇开不交叉——用户拍板，
  // 落点 clamp 在卡宽内：列在卡宽范围内恒为一条直线，仅最外列在卡边界处轻微内收）
  const curves = cols.map((c, i) => {
    if (opts.verticalLines) {
      const tL = card.x + 10;
      const tR = card.x + card.w - 10;
      const tx = Math.max(tL, Math.min(tR, c.cx));
      return {
        failed: c.failed,
        d: `M${c.cx},${convergeBottom - 2} L${c.cx},${cardBottom + 12} Q${c.cx},${cardBottom + 2} ${tx},${cardBottom + 2}`,
      };
    }
    const ex = card.x + 14 + ((card.w - 28) * (i + 1)) / (n + 1);
    return { failed: c.failed, d: convergePath(c.cx, ex, convergeBottom - 2, cardBottom + 2) };
  });

  return {
    width,
    height: n === 0 ? convergeBottom + 34 : convergeBottom + maxColH + 14 + (dep?.extraH ?? 0),
    card,
    funnelPoly: n === 0 || opts.noFunnelPoly
      ? ''
      : `${card.x + 60},${cardBottom + 2} ${card.x + card.w - 60},${cardBottom + 2} ${width - 8},${convergeBottom} ${8},${convergeBottom}`,
    convergeBottom,
    cols,
    curves,
    dep,
    empty: n === 0,
  };
}

/** 列草稿：展开体步骤布局 + 脚高（layoutFunnel 与 DD 并列区 SideGroup 共用；topY=列顶画布绝对坐标基线）。 */
function draftColumns(
  chains: ExplainabilityChain[],
  openIds: Record<string, boolean>,
  topY: number,
  colW: number,
  startX: number,
) {
  return chains.map((c, i) => {
    const failed = !!(c.fired && !c.passed);
    const fatal = String(c.rule?.severity ?? '').toUpperCase() === 'FATAL';
    const x = startX + i * (colW + COL_GAP);
    const open = openIds[c.id] ?? failed; // 默认态：失败链展开、通过链收起（spec D3）
    const qPer = Math.max(8, Math.floor((colW - 8) / 10.5));
    const qLines = truncateLines(chainQuestion(c), qPer, 2);
    // 内容门面行（用户 2026-09-16 三改：先说清「拟写什么/查了什么」，再给核对问句）
    const head = truncate1(ddContentHeadline(c), Math.max(9, Math.floor((colW - 4) / 9.5))) || undefined;
    const footH = (failed ? 39 : 20) + qLines.length * 14 + (head ? 13 : 0);
    const steps: StepPlaced[] = [];
    const arrows: number[] = [];
    let cursor = topY + 26;       // ▴收起(18) + 间距(8)
    if (open) {
      const vPer = Math.max(6, Math.floor((colW - 18) / 10.5));
      let si = 0;
      for (const layer of [3, 2, 1, 0]) {
        const node = c.nodes.find((nd) => nd.layer === layer);
        if (!node) continue;
        const vLines = truncateLines(humanizeDates(node.v || node.k), vPer, 3);
        const subLine = layer === 1 && node.sub
          ? truncate1([node.sub[0], node.sub[1]].filter(Boolean).join(' '), 20)
          : undefined;
        const st = evalStatus(node);
        const h = 24 + vLines.length * 13 + (subLine ? 12 : 0) + 12;
        const y = cursor + (si > 0 ? 16 : 0); // 步骤间距 16（▲ 所在）
        if (si > 0) arrows.push(y - 5);
        steps.push({ node, x, y, w: colW, h, vLines, subLine, failed: st === false, passed: st === true });
        cursor = y + h;
        si += 1;
      }
    } else {
      cursor = topY + 36; // 收起态最小可视体（竖线不至于太短）
    }
    return { c, failed, fatal, x, open, qLines, head, footH, steps, arrows, bodyH: cursor - topY };
  });
}

/** 第二遍：钉脚（单一地面线=最高列底，原型基线对齐）+ 竖线 span + 徽章位（layoutFunnel 与 DD 并列区共用）。 */
function pinColumns(
  drafts: ReturnType<typeof draftColumns>,
  topY: number,
  colW: number,
): FunnelCol[] {
  const maxColH = drafts.length === 0 ? 0 : Math.max(...drafts.map((d) => d.bodyH + d.footH));
  return drafts.map((d) => {
    const footTop = topY + maxColH - d.footH;
    return {
      id: d.c.id, chapterId: d.c.chapterId, failed: d.failed, fatal: d.fatal,
      x: d.x, w: colW, cx: d.x + colW / 2, open: d.open,
      top: topY,
      lineTop: topY, lineBottom: footTop - 4,
      badgeX: d.x + colW / 2, badgeY: Math.round((topY + footTop - 4) / 2),
      steps: d.steps, arrows: d.arrows,
      footTop, qLines: d.qLines, head: d.head, sec: `§${d.c.sectionId}`, question: chainQuestion(d.c),
    };
  });
}

function roleOf(node: ExplainabilityNode): string {
  const cls = node.cls || '';
  if (cls.includes('final')) return '结论';
  if (cls.includes('eval')) return '评估';
  if (cls.includes('rule')) return '规则';
  if (cls.includes('out')) return '产出';
  return '输入';
}

function isNofire(node: ExplainabilityNode): boolean {
  return (node.cls || '').includes('nofire');
}
function isUnrecorded(node: ExplainabilityNode): boolean {
  return (node.cls || '').includes('unrecorded');
}

/** 评估节点状态：true=通过 / false=失败 / null=未触发。 */
function evalStatus(node: ExplainabilityNode): boolean | null {
  if (!(node.cls || '').includes('eval')) return null;
  if (isNofire(node)) return null;
  const p = node.evidence?.passed;
  return p === true ? true : p === false ? false : null;
}

function fmtEvidenceValue(v: unknown): string {
  if (v == null) return '';
  if (typeof v === 'string') {
    const s = humanizeDates(v);
    return s.length > 120 ? s.slice(0, 120) + '…' : s;
  }
  if (typeof v === 'boolean') return v ? '是' : '否';
  if (typeof v === 'number') return String(v);
  if (Array.isArray(v)) return v.map(fmtEvidenceValue).join('、');
  try {
    const o = v as Record<string, unknown>;
    const entries = Object.entries(o);
    if (entries.length > 0 && entries.length <= 12) {
      return entries.map(([k2, v2]) => `${RULE_EVIDENCE_CN[k2] ?? k2}=${fmtEvidenceValue(v2)}`).join(' · ');
    }
    return humanizeDates(JSON.stringify(v));
  } catch { return String(v); }
}

/** 点击节点后的详情面板（读取栏位 / 规则参数 / 判定证据 / 产出来源）。 */
function NodeDetail({ node, onClose }: { node: ExplainabilityNode; onClose: () => void }) {
  const role = roleOf(node);
  const color = isNofire(node) ? NOFIRE_COLOR : isUnrecorded(node) ? UNRECORDED_COLOR : (CLS_COLOR[role] ?? 'var(--sem-text-secondary)');
  const status = evalStatus(node);
  const evidence = node.evidence || {};
  // 结论总分式：分点详版单独成块渲染（不挤压、不截断），通用证据行排除之
  const conclPoints = role === '结论' && Array.isArray(evidence['结论分点'])
    ? (evidence['结论分点'] as unknown[]).map(String) : null;
  // 结论次证据键已场景参数化（EDD「尽调情况原文」/DD「结论栏位原文」）——按结构动态识别
  // 不匹配字面量（graphSelection.conclSecondaryEntry，2026-09-20 契约修复）
  const secondary = role === '结论' ? conclSecondaryEntry(evidence) : undefined;
  // 保留 skipReason / result（未触发原因、判定结果），排除冗余元键与结论专用键
  const evRows = Object.entries(evidence).filter(
    ([k]) => !['fired', 'passed', 'skipped', '结论分点', '尽调情况原文'].includes(k) && k !== secondary?.[0],
  );
  return (
    <div style={{ borderTop: '1px solid var(--sem-divider)', background: '#fff', padding: '10px 14px', fontSize: 12, lineHeight: 1.7 }}>
      <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 6 }}>
        <span style={{ color, fontWeight: 600, fontSize: 12.5 }}>{role}</span>
        {node.tag ? <span style={{ color: 'var(--sem-text-secondary)', fontSize: 11 }}>{node.tag}</span> : null}
        {status !== null ? (
          <Tag color={status ? 'green' : 'red'} style={{ marginRight: 0 }}>{status ? '判定通过' : '判定失败'}</Tag>
        ) : null}
        <span style={{ flex: 1 }} />
        <span onClick={onClose} style={{ cursor: 'pointer', color: 'var(--sem-text-tertiary)', fontSize: 12 }}>✕</span>
      </div>
      <div style={{ color: 'var(--sem-text-strong)', wordBreak: 'break-all' }}>{node.v || '（空）'}</div>
      {node.detail ? <div style={{ color: 'var(--sem-text-secondary)', fontSize: 11.5, marginTop: 2 }}>{node.detail}</div> : null}
      {/* 规则节点：面上灰字只放阈值参数，全量英文类型+参数在此兜全（!477「详情可见」不回退） */}
      {node.sub && node.sub.length > 0 ? (
        <div style={{ marginTop: 4, color: '#8a93a3', fontSize: 11, fontFamily: 'ui-monospace, Consolas, monospace', wordBreak: 'break-all' }}>
          {node.sub[0]}{node.sub[2] ? ` ${node.sub[2]}` : ''}
        </div>
      ) : null}
      {/* 结论节点总分式：上面=整体一句话，点击此处=详细结论逐条分点（全文不截断） */}
      {conclPoints && conclPoints.length > 0 ? (
        <div style={{ marginTop: 6, background: '#f7f8ff', border: '1px solid #e3e7ff', borderRadius: 6, padding: '6px 10px' }}>
          <div style={{ color: '#5b6ee8', fontWeight: 600, fontSize: 11.5, marginBottom: 3 }}>详细结论（共 {conclPoints.length} 点）</div>
          {conclPoints.map((p, i) => (
            <div key={i} style={{ display: 'flex', gap: 6, color: 'var(--sem-text-strong)' }}>
              <span style={{ color: '#5b6ee8', flexShrink: 0 }}>{i + 1}.</span>
              <span style={{ wordBreak: 'break-all' }}>{p}</span>
            </div>
          ))}
          {secondary ? (
            <div style={{ marginTop: 4, color: 'var(--sem-text-secondary)' }}>
              <span style={{ color: 'var(--sem-text-secondary)' }}>{secondary[0] === '尽调情况原文' ? '9.2 尽调情况原文' : secondary[0]}：</span>
              {secondary[1]}
            </div>
          ) : null}
        </div>
      ) : null}
      {node.fields && node.fields.length > 0 ? (
        <div style={{ color: 'var(--sem-text-secondary)', marginTop: 4 }}>
          <span style={{ color: 'var(--sem-text-secondary)' }}>读取栏位：</span>{node.fields.join('、')}
        </div>
      ) : null}
      {/* 来源行（能力②）+ 未记录解释块（能力③：点开即理解虚线框是诚实性标注，不是数据缺失） */}
      {node.origin && ORIGIN_CN[node.origin] ? (
        <div style={{ color: 'var(--sem-text-secondary)', marginTop: 4 }}>
          <span style={{ color: 'var(--sem-text-secondary)' }}>来源：</span>
          <span style={{ color: ORIGIN_CN[node.origin].color, fontWeight: 600 }}>{ORIGIN_CN[node.origin].label}</span>
        </div>
      ) : null}
      {node.origin === 'judgment_unrecorded' ? (
        <div style={{ marginTop: 6, background: '#fffbe6', border: '1px solid #ffe58f', borderRadius: 6, padding: '5px 8px', fontSize: 11, lineHeight: 1.6, color: '#8a6d1a' }}>
          未记录 ≠ 缺失：该栏位报告终值由 LLM 按规则判定生成，重拉工单库只能拿到原始码值，判定文本不可重放——虚线框为诚实性标注，非数据缺失。
        </div>
      ) : null}
      {evRows.length > 0 ? (
        <div style={{ marginTop: 6, background: '#fafafa', borderRadius: 6, padding: '6px 8px', color: 'var(--sem-text-secondary)', fontSize: 11.5 }}>
          {evRows.map(([k, v]) => (
            <div key={k} style={{ wordBreak: 'break-all' }}>
              <span style={{ color: 'var(--sem-text-secondary)' }}>{RULE_EVIDENCE_CN[k] ?? k}：</span>{fmtEvidenceValue(v)}
            </div>
          ))}
        </div>
      ) : null}
    </div>
  );
}

/**
 * 步骤芯片（展开态）：人话 tag + 主值折行 + 规则辅行 + 底部 origin 短标（D10）+ 状态点。
 * origin 放底部独立行而非 tag 行尾——138px 列 tag 行零余量，会溢进邻列（Codex #8）；
 * 完整 origin 解释仍在 NodeDetail（护栏④）。
 */
function StepChip({ s, selected, interactive, onSelect, stepTagMap, originMap }: {
  s: StepPlaced;
  selected: boolean;
  interactive: boolean;
  onSelect?: (n: ExplainabilityNode) => void;
  /** 步骤名映射（DD layer-0=「输入 · 检索来源」；缺省=EDD STEP_TAG） */
  stepTagMap?: Record<number, string>;
  /** origin 中文名映射（DD db_normalized=「检索来源」；缺省=EDD ORIGIN_CN） */
  originMap?: Record<string, { label: string; color: string }>;
}) {
  const n = s.node;
  const color = STEP_COLOR[n.layer] ?? 'var(--sem-text-secondary)';
  const border = s.failed ? FAIL_COLOR : color;
  const bg = s.failed ? '#fff1f0' : STEP_BG[n.layer] ?? '#fff';
  const tagMap = stepTagMap ?? STEP_TAG;
  const ocn = originMap ?? ORIGIN_CN;
  const oc = n.origin ? ocn[n.origin] : undefined;
  return (
    <g
      transform={`translate(${s.x},${s.y})`}
      onClick={interactive ? () => onSelect?.(n) : undefined}
      onKeyDown={interactive ? (e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); onSelect?.(n); } } : undefined}
      tabIndex={interactive ? 0 : undefined}
      role={interactive ? 'button' : undefined}
      aria-label={`${tagMap[n.layer] ?? '步骤'}${s.failed ? '（失败）' : s.passed ? '（通过）' : ''}：${truncate1(n.v || n.k, 20)}`}
      style={interactive ? { cursor: 'pointer', outline: 'none' } : undefined}
    >
      <rect width={s.w} height={s.h} rx={8} fill={bg}
        stroke={selected ? '#1d2129' : border} strokeWidth={selected ? 2 : 1.2}
        strokeDasharray={isUnrecorded(n) ? '5 3' : undefined} />
      <text x={8} y={14} fontSize={9} fontWeight={600} fill={s.failed ? FAIL_COLOR : color}>{tagMap[n.layer] ?? ''}</text>
      {s.vLines.map((ln, i) => (
        <text key={i} x={8} y={29 + i * 13} fontSize={10.5} fill="#333">{ln}</text>
      ))}
      {s.subLine ? (
        <text x={8} y={29 + s.vLines.length * 13} fontSize={8.5} fill="#8a93a3" fontFamily="ui-monospace, Consolas, monospace">{s.subLine}</text>
      ) : null}
      {s.passed ? <circle cx={s.w - 10} cy={9} r={3.5} fill={PASS_COLOR} /> : null}
      {s.failed ? <circle cx={s.w - 10} cy={9} r={3.5} fill={FAIL_COLOR} /> : null}
      {/* 来源短标/未留痕回退（Codex #9）：旧缓存 JSON 无 origin 字段 → 回落小字，渲染不崩 */}
      {oc ? <text x={8} y={s.h - 5} fontSize={8.5} fill={oc.color}>{oc.label}</text>
        : isUnrecorded(n) ? (
          <text x={s.w - 8} y={s.h - 5} fontSize={8.5} fill={UNRECORDED_COLOR} textAnchor="end">判定过程未留痕</text>
        ) : null}
    </g>
  );
}

/**
 * 链列渲染体（GraphSvg 主区与 DD SideGroupSvg 并列区共用）：收起=竖线+徽章 /
 * 展开=▴收起+步骤芯片+▲；脚=问题+§+失败徽章（全列钉同一地面线）。
 * canvasH 用于失败链左红标拉伸（主区=layout.height；并列区=SideGroupLayout.height）。
 */
function ChainCols({ cols, canvasH, interactive, selectedId, onSelect, onToggleChain, stepTagMap, originMap, footSuffix }: {
  cols: FunnelCol[];
  canvasH: number;
  interactive: boolean;
  selectedId?: string;
  onSelect?: (n: ExplainabilityNode) => void;
  onToggleChain?: (id: string, next: boolean) => void;
  stepTagMap?: Record<number, string>;
  originMap?: Record<string, { label: string; color: string }>;
  /** 链脚 §后追加的灰色小注（DD 并列区「· 不汇入第五章」——原型 .chain-foot .sec::after；EDD 不传=零 diff）。 */
  footSuffix?: string;
}) {
  const chainKey = (e: KeyboardEvent<SVGGElement>, fn: () => void) => {
    if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); fn(); }
  };
  return (
    <>
      {cols.map((c) => (
        <g key={c.id}>
          {/* 失败链左红标（原型 .fail-chain border-left；冲突可见） */}
          {c.failed ? (
            <rect x={c.x - 5} y={c.top} width={3} height={canvasH - c.top - 12} rx={1.5} fill={FAIL_COLOR} opacity={0.85} />
          ) : null}
          {c.open ? (
            <>
              {/* ▴ 收起（点击收回为竖线；原型定稿可反复切换） */}
              <g
                onClick={interactive ? () => onToggleChain?.(c.id, false) : undefined}
                onKeyDown={interactive ? (e) => chainKey(e, () => onToggleChain?.(c.id, false)) : undefined}
                tabIndex={interactive ? 0 : undefined}
                role={interactive ? 'button' : undefined}
                aria-label={`收起链：${c.question}`}
                style={interactive ? { cursor: 'pointer', outline: 'none' } : undefined}
              >
                <rect x={c.cx - 27} y={c.top} width={54} height={18} rx={9} fill="#fff" stroke="#dfe4f0" />
                <text x={c.cx} y={c.top + 12.5} fontSize={9} fill="#8a94a6" textAnchor="middle">▴ 收起</text>
              </g>
              {c.steps.map((s) => (
                <StepChip key={s.node.id} s={s} selected={selectedId === s.node.id} interactive={interactive}
                  onSelect={onSelect} stepTagMap={stepTagMap} originMap={originMap} />
              ))}
              {c.arrows.map((y, i) => (
                <text key={`ar-${i}`} x={c.cx} y={y} fontSize={9} fill="#b9c2d2" textAnchor="middle">▲</text>
              ))}
            </>
          ) : (
            <g
              onClick={interactive ? () => onToggleChain?.(c.id, true) : undefined}
              onKeyDown={interactive ? (e) => chainKey(e, () => onToggleChain?.(c.id, true)) : undefined}
              tabIndex={interactive ? 0 : undefined}
              role={interactive ? 'button' : undefined}
              aria-label={`展开链：${c.question}（${c.failed ? BADGE_TEXT.fail : BADGE_TEXT.pass}）`}
              style={interactive ? { cursor: 'pointer', outline: 'none' } : undefined}
            >
              {/* 收起竖线：状态色（失败实红、通过半透绿），随列拉伸到地面线（原型 min-height+stretch） */}
              <rect x={c.cx - 4} y={c.lineTop} width={8} height={Math.max(8, c.lineBottom - c.lineTop)} rx={4}
                fill={c.failed ? FAIL_COLOR : PASS_COLOR} opacity={c.failed ? 1 : 0.55} />
              {/* 收起徽章：＋=可展开保留，旁注判定结果（不用点开也知道过了），▾ 提示展开（原型定稿） */}
              <rect x={c.badgeX - 47} y={c.badgeY - 9} width={94} height={18} rx={9} fill="#fff"
                stroke={c.failed ? '#f5c2c2' : '#d3e8cc'} />
              <text x={c.badgeX} y={c.badgeY + 3.5} fontSize={9.5} fontWeight={600} textAnchor="middle"
                fill={c.failed ? FAIL_COLOR : PASS_COLOR}>
                <tspan fill="#8a94a6" fontWeight={400}>＋ </tspan>
                {c.failed ? BADGE_TEXT.fail : BADGE_TEXT.pass}
                <tspan fill="#8a94a6" fontWeight={400} fontSize={8.5}> ▾</tspan>
              </text>
            </g>
          )}
          {/* 链脚：内容门面行（DD「拟写什么·查几源」EDD 无此行零位移）+ 问句 + §（+失败徽章）——钉同一地面线 */}
          {c.head ? (
            <text x={c.cx} y={c.footTop + 9} fontSize={9.5} fontWeight={500} fill="#3d4a63" textAnchor="middle">{c.head}</text>
          ) : null}
          {c.qLines.map((ln, i) => (
            <text key={`q-${i}`} x={c.cx} y={c.footTop + (c.head ? 13 : 0) + 11 + i * 14} fontSize={11} fontWeight={600}
              fill={c.failed ? FAIL_COLOR : '#1d2129'} textAnchor="middle">{ln}</text>
          ))}
          <text x={c.cx} y={c.footTop + (c.head ? 13 : 0) + 12 + c.qLines.length * 14} fontSize={9.5} fill="#8a94a6" textAnchor="middle">{c.sec}{footSuffix ? <tspan fontSize={9}>{` ${footSuffix}`}</tspan> : null}</text>
          {c.failed ? (
            <>
              <rect x={c.cx - 31} y={c.footTop + (c.head ? 13 : 0) + 19 + c.qLines.length * 14} width={62} height={16} rx={8}
                fill="#fff1f0" stroke="#f5c2c2" />
              <text x={c.cx} y={c.footTop + (c.head ? 13 : 0) + 30.5 + c.qLines.length * 14} fontSize={9.5} fontWeight={600}
                fill={FAIL_COLOR} textAnchor="middle">{c.fatal ? '✗ 致命失败' : '✗ 失败'}</text>
            </>
          ) : null}
        </g>
      ))}
    </>
  );
}

/**
 * SVG 渲染体（右栏内嵌与放大弹窗共用，能力⑨抽离子组件）。
 * 布局 = 汇聚漏斗：结论紧凑卡置顶 → 漏斗剪影+每链曲线向上汇入 → 链列（收起=竖线+徽章 /
 * 展开=▴收起+步骤芯片）→ 链脚（问题+§+失败徽章，全列钉同一地面线）。
 * interactive=false：右栏缩略态纯静态示意（!504 包装负责点击放大），不挂任何 onClick/tabIndex——
 * 本组件被双实例挂载，handler 会漏进 fit 实例与包装层双触发（Codex BLOCKER #3）。
 * interactive=true：大图内点竖线/徽章展开、点「▴ 收起」收回、点芯片/结论卡看详情（D3/D9）。
 * idPrefix 用于 marker id 命名空间隔离（右栏与 Modal 同时挂载多份 SVG 时防 id 冲突）。
 * stepTagMap/originMap：DD 场景文案映射（STEP_TAG_DD/ORIGIN_CN_DD），EDD 缺省零变化。
 */
function GraphSvg({ layout, idPrefix, fit, interactive = false, selectedId, onSelect, onToggleChain, stepTagMap, originMap }: {
  layout: FunnelLayout;
  idPrefix: string;
  /** fit=true：viewBox 等比缩放填满容器（右栏缩略态，无滚动条）；false=固定像素（放大 Modal 可滚动看细节）。 */
  fit?: boolean;
  /** 大图交互开关：缩略实例恒 false（静态示意），Modal 实例 true。 */
  interactive?: boolean;
  selectedId?: string;
  onSelect?: (n: ExplainabilityNode) => void;
  onToggleChain?: (id: string, next: boolean) => void;
  stepTagMap?: Record<number, string>;
  originMap?: Record<string, { label: string; color: string }>;
}) {
  const { card, cols, curves } = layout;
  const dep = layout.dep;
  const chainKey = (e: KeyboardEvent<SVGGElement>, fn: () => void) => {
    if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); fn(); }
  };
  return (
    <svg
      width={fit ? '100%' : layout.width}
      height={fit ? '100%' : layout.height}
      viewBox={fit ? `0 0 ${layout.width} ${layout.height}` : undefined}
      preserveAspectRatio="xMidYMid meet"
      style={fit
        ? { display: 'block', width: '100%', height: '100%', background: '#fcfcfe', borderRadius: 8 }
        : { display: 'block', minWidth: layout.width, background: '#fcfcfe', borderRadius: 8 }}
    >
      <defs>
        <marker id={`${idPrefix}-arr`} viewBox="0 0 10 10" refX="9" refY="5" markerWidth="8" markerHeight="8" orient="auto-start-reverse">
          <path d="M0,0 L10,5 L0,10 Z" fill={EDGE} />
        </marker>
        {/* 失败链红色箭头变体（D9）：marker id 同走 idPrefix 命名空间防双实例冲突 */}
        <marker id={`${idPrefix}-arr-fail`} viewBox="0 0 10 10" refX="9" refY="5" markerWidth="8" markerHeight="8" orient="auto-start-reverse">
          <path d="M0,0 L10,5 L0,10 Z" fill={FAIL_COLOR} />
        </marker>
        {/* 章间依赖箭头（账3）：蓝=声明拓扑语义，与证据流灰区分 */}
        <marker id={`${idPrefix}-dep-arr`} viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
          <path d="M0,0 L10,5 L0,10 Z" fill={DEP_COLOR} />
        </marker>
      </defs>

      {/* 漏斗剪影（评估紫 5%）：上窄下宽——「多链汇入一论」的空间隐喻（SC5） */}
      {layout.funnelPoly ? <polygon points={layout.funnelPoly} fill="#5b6ee8" fillOpacity={0.05} /> : null}

      {/* 汇聚曲线：链列顶 → 结论卡底，箭头向上指入结论（证据流方向）；失败红粗、通过灰细 */}
      {curves.map((cv, i) => (
        <path key={`cv-${i}`} d={cv.d} fill="none"
          stroke={cv.failed ? FAIL_COLOR : EDGE} strokeWidth={cv.failed ? 2 : EDGE_W}
          markerEnd={`url(#${idPrefix}-${cv.failed ? 'arr-fail' : 'arr'})`} />
      ))}

      {/* 汇聚区提示 pill（原型 .converge-hint）：白底盖在曲线上方，避免与曲线视觉打架 */}
      {!layout.empty ? (
        <g>
          <rect x={layout.width / 2 - 52} y={card.y + card.h + 8} width={104} height={16} rx={8} fill="#fff" stroke="#eef0f6" />
          <text x={layout.width / 2} y={card.y + card.h + 19.5} fontSize={9} fill="#b9c2d2" textAnchor="middle">证据向上汇入结论</text>
        </g>
      ) : null}

      {/* 结论紧凑卡（Q1 拍板：首句+需复核徽章+综合句；大图内点卡→NodeDetail 看分点全文） */}
      <g
        onClick={interactive && card.node ? () => onSelect?.(card.node!) : undefined}
        onKeyDown={interactive && card.node ? (e) => chainKey(e, () => onSelect?.(card.node!)) : undefined}
        tabIndex={interactive && card.node ? 0 : undefined}
        role={interactive && card.node ? 'button' : undefined}
        aria-label={card.node ? `详细结论：${truncate1(card.headLines.join(''), 24)}` : card.title}
        style={interactive && card.node ? { cursor: 'pointer', outline: 'none' } : undefined}
      >
        {/* N 口径免责（Codex #5）：综合句 N=图内链数，全量口径在 meta 行 */}
        <title>N 为当前图内链数（关键链筛选后）；全量口径见下方统计行</title>
        <rect x={card.x} y={card.y} width={card.w} height={card.h} rx={10}
          fill={card.placeholder ? '#fff' : '#eef2ff'}
          stroke={card.placeholder ? '#dfe4f0' : '#c9d4ff'} strokeWidth={1.2}
          strokeDasharray={card.placeholder ? '5 3' : undefined} />
        <text x={card.x + 12} y={card.y + 18} fontSize={12} fontWeight={700} fill="#5b6ee8">{card.title}</text>
        {card.failCount > 0 ? (
          <>
            <rect x={card.x + card.w - 130} y={card.y + 8} width={118} height={16} rx={8} fill="#fff7e6" stroke="#ffd591" />
            <text x={card.x + card.w - 71} y={card.y + 19.5} fontSize={9.5} fontWeight={600} fill="#d48806" textAnchor="middle">需复核 · {card.failCount} 条链未通过</text>
          </>
        ) : null}
        {card.headLines.map((ln, i) => (
          <text key={i} x={card.x + 12} y={card.y + 36 + i * 15} fontSize={11} fontWeight={600} fill="#1d2129">{ln}</text>
        ))}
        {card.placeholder ? null : (
          <>
            <text x={card.x + 12} y={card.y + card.h - 8} fontSize={10} fontWeight={600}
              fill={card.failCount > 0 ? FAIL_COLOR : PASS_COLOR}>✓ {card.summary}</text>
            {interactive && card.node ? (
              <text x={card.x + card.w - 12} y={card.y + card.h - 8} fontSize={9} fill="#9aa1ad" textAnchor="end">点击看详细结论分点</text>
            ) : null}
          </>
        )}
      </g>

      {/* 空态（D8②）：firedChains=0（全部未触发/栏位跳过）——漏斗无可汇聚，提示看折叠区 */}
      {layout.empty ? (
        <text x={layout.width / 2} y={layout.convergeBottom + 20} fontSize={11.5} fill="#9aa1ad" textAnchor="middle">
          无参与推导的判定链（全部未触发/栏位跳过，见下方折叠区）
        </text>
      ) : null}

      {/* 链列：收起=竖线+徽章；展开=▴收起+步骤芯片+▲；脚=问题+§+失败徽章（通过链省去防重复）
          ——渲染体抽为 ChainCols 与 DD 并列区共用 */}
      <ChainCols cols={cols} canvasH={layout.height} interactive={interactive} selectedId={selectedId}
        onSelect={onSelect} onToggleChain={onToggleChain} stepTagMap={stepTagMap} originMap={originMap} />

      {/* 章间依赖汇流排（账3）：地面线下方——依赖章垂直短桩并列下探 + 水平母线 + 目标章竖桩向上
          箭头（不交叉拍板「一条条画出来」）。虚线蓝=声明拓扑（schema depends_on_chapters），区别
          实线灰证据流；EDD/无依赖数据 dep=null 整层不渲染=图与历史零 diff。 */}
      {dep ? (
        <g>
          {dep.paths.map((p, i) => (
            <path key={`dep-${i}`} d={p.d} fill="none" stroke={DEP_COLOR} strokeWidth={1.4}
              strokeDasharray={p.arrow ? undefined : '4 3'}
              markerEnd={p.arrow ? `url(#${idPrefix}-dep-arr)` : undefined} />
          ))}
          {dep.labels.map((lb, i) => (
            <text key={`depl-${i}`} x={lb.x} y={lb.y} fontSize={10} fontWeight={600}
              fill={DEP_COLOR} textAnchor="middle">{lb.text}</text>
          ))}
        </g>
      ) : null}
    </svg>
  );
}

/**
 * 大图画布（Modal 专用）：open 态 owner（spec D3）——自己算漏斗布局（展开态高度只影响 Modal，
 * 缩略图用主组件的默认态布局，双实例互不干扰——Codex BLOCKER #2）；Modal destroyOnClose 卸载
 * 本组件 → open 态随卸载重置默认（失败链展开、其余收起）。
 */
function FunnelCanvas({ chains, conclusion, selectedId, onSelect, idPrefix, opts, stepTagMap, originMap }: {
  chains: ExplainabilityChain[];
  conclusion: ExplainabilityConclusion | null;
  selectedId?: string;
  onSelect: (n: ExplainabilityNode) => void;
  idPrefix: string;
  /** 布局选项（DD 主区传 verticalLines/noFunnelPoly/summarySuffix/placeholder 组；EDD 缺省零变化） */
  opts?: FunnelOpts;
  stepTagMap?: Record<number, string>;
  originMap?: Record<string, { label: string; color: string }>;
}) {
  const [openIds, setOpenIds] = useState<Record<string, boolean>>({});
  const layout = useMemo(
    () => layoutFunnel(chains, conclusion, openIds, opts),
    [chains, conclusion, openIds, opts],
  );
  return (
    <GraphSvg
      layout={layout}
      idPrefix={idPrefix}
      interactive
      selectedId={selectedId}
      onSelect={onSelect}
      onToggleChain={(id, next) => setOpenIds((p) => ({ ...p, [id]: next }))}
      stepTagMap={stepTagMap}
      originMap={originMap}
    />
  );
}

// ════════════════════════════════════════════════════════════════
//  DD 并列区（ch6/7/8 递进/收尾章）：每章自汇总迷你结论卡 + 该章链行，
//  每链一根「向上短箭头」入本卡（mockup .par-link：与左区汇聚线同语言，
//  链行基线与左区链行同一水平线——用户 2026-09-16 对照原型二次纠偏：
//  初版误读「卡与链不画线」把箭头丢了，实为不汇入 ch5 结论、但汇入各章自卡）。
//  复用 draftColumns/pinColumns/ChainCols——拓扑不同（各章独立短箭头，不跨区），链行渲染同一套。
// ════════════════════════════════════════════════════════════════

/** DD 并列区单章布局结果。 */
interface SideGroupLayout {
  width: number;
  height: number;
  card: { x: number; y: number; w: number; h: number; titleLines: string[]; headLines: string[]; placeholder: boolean };
  cols: FunnelCol[];
  arrows: { x: number; from: number; to: number; failed: boolean }[];
}

/**
 * DD 并列区单章布局：迷你结论卡置顶（章名·自汇总折 1-2 行 + 一句话章结论）→ 向上箭头 →
 * 该章链行（nowrap 单行，与拍板③同口径；列宽自适应均分，收窄时保 96px 下限，整组居中）。
 * conclText=首条触发链产出节点值截断（不硬编样例文案，诚实性拍板）；null → 虚线占位卡。
 * bodyFloorY=链行基线下限（左区 funnel convergeBottom）：箭头随之拉长，右区链行与左区同一水平线
 * （mockup .par-link draw() 校准语义）；卡片折行数变化时自动取 max(卡底+18, floor)。
 */
function layoutSideGroup(
  chains: ExplainabilityChain[],
  title: string,
  conclText: string | null,
  openIds: Record<string, boolean>,
  width: number,
  bodyFloorY?: number,
): SideGroupLayout {
  const k = chains.length;
  const innerW = width - SIDE_PAD * 2;
  const colW = k === 0 ? COL_MAX
    : Math.max(96, Math.min(COL_MAX, Math.floor((innerW - (k - 1) * COL_GAP) / k)));
  const headPer = Math.max(14, Math.floor((innerW - 20) / 10.5));
  // 标题同样折行（单行 <text> 会横向溢出卡框压到邻章——Modal 204px 卡宽实锤）
  const titleLines = truncateLines(title, headPer, 2);
  const headLines = conclText ? truncateLines(humanizeDates(conclText), headPer, 2) : ['本章无评估链产出'];
  const card = {
    x: SIDE_PAD, y: CARD_TOP, w: innerW,
    h: 24 + titleLines.length * 13 + headLines.length * 14,
    titleLines, headLines, placeholder: !conclText,
  };
  const bodyTop = Math.max(card.y + card.h + 18, bodyFloorY ?? 0);
  const contentW = k === 0 ? 0 : k * colW + (k - 1) * COL_GAP;
  const startX = SIDE_PAD + Math.max(0, Math.floor((innerW - contentW) / 2)); // 列组居中（箭头垂直不歪）
  const drafts = draftColumns(chains, openIds, bodyTop, colW, startX);
  const maxColH = drafts.length === 0 ? 0 : Math.max(...drafts.map((d) => d.bodyH + d.footH));
  const cols = pinColumns(drafts, bodyTop, colW);
  const arrows = cols.map((c) => ({
    x: c.cx, from: bodyTop - 4, to: card.y + card.h + 3, failed: c.failed,
  }));
  return {
    width,
    height: k === 0 ? bodyTop + 30 : bodyTop + maxColH + 14,
    card, cols, arrows,
  };
}

/** 并列章迷你卡一句话结论：首条触发链的产出（layer-3）节点值截断（~44 字），无链 → null 占位。
 *  剥 ** 粗体星号（正文 markdown 残留直显成脏字符，用户 2026-09-16 目检纠偏）。 */
function deriveSideConcl(chains: ExplainabilityChain[]): string | null {
  const src = chains.find((c) => c.fired) ?? chains[0];
  const v = src?.nodes.find((n) => n.layer === 3)?.v?.replace(/\*\*/g, '')?.trim();
  return v ? truncate1(v, 44) : null;
}

/**
 * DD 并列区单章 SVG：迷你结论卡 + 向上短箭头（每链一根，汇入本卡=各章自汇总，
 * 不跨区汇入 ch5——线语言同左区，拓扑语义诚实区分）+ 链列（ChainCols 复用）。
 * rail 缩略态 interactive=false（点击外层包装开大图）；Modal 内 interactive=true。
 */
function SideGroupSvg({ layout, idPrefix, interactive = false, selectedId, onSelect, onToggleChain }: {
  layout: SideGroupLayout;
  idPrefix: string;
  interactive?: boolean;
  selectedId?: string;
  onSelect?: (n: ExplainabilityNode) => void;
  onToggleChain?: (id: string, next: boolean) => void;
}) {
  return (
    <svg
      width={interactive ? layout.width : '100%'}
      height={interactive ? layout.height : '100%'}
      viewBox={`0 0 ${layout.width} ${layout.height}`}
      preserveAspectRatio="xMidYMid meet"
      style={interactive
        ? { display: 'block', minWidth: layout.width, background: '#fcfcfe', borderRadius: 8 }
        : { display: 'block', width: '100%', height: '100%', background: '#fcfcfe', borderRadius: 8 }}
    >
      <defs>
        <marker id={`${idPrefix}-arr`} viewBox="0 0 10 10" refX="9" refY="5" markerWidth="8" markerHeight="8" orient="auto-start-reverse">
          <path d="M0,0 L10,5 L0,10 Z" fill={EDGE} />
        </marker>
        <marker id={`${idPrefix}-arr-fail`} viewBox="0 0 10 10" refX="9" refY="5" markerWidth="8" markerHeight="8" orient="auto-start-reverse">
          <path d="M0,0 L10,5 L0,10 Z" fill={FAIL_COLOR} />
        </marker>
      </defs>
      {/* 向上箭头（mockup .par-link）：链列顶 → 自卡底，与左区汇聚曲线同语言同配色（失败红粗） */}
      {layout.arrows.map((a, i) => (
        <path key={`ln-${i}`} d={`M${a.x},${a.from} L${a.x},${a.to}`} fill="none"
          stroke={a.failed ? FAIL_COLOR : EDGE} strokeWidth={a.failed ? 2 : EDGE_W}
          markerEnd={`url(#${idPrefix}-${a.failed ? 'arr-fail' : 'arr'})`} />
      ))}
      {/* 迷你自汇总卡（浅蓝变体弱于主结论金卡，唯一汇入 ch5 的语义仍在主卡——拍板⑤） */}
      <g>
        <rect x={layout.card.x} y={layout.card.y} width={layout.card.w} height={layout.card.h} rx={8}
          fill={layout.card.placeholder ? '#fff' : '#f6f8ff'}
          stroke={layout.card.placeholder ? '#dfe4f0' : '#d6dcf5'} strokeWidth={1.1}
          strokeDasharray={layout.card.placeholder ? '5 3' : undefined} />
        {layout.card.titleLines.map((ln, i) => (
          <text key={`t-${i}`} x={layout.card.x + 10} y={layout.card.y + 15 + i * 13}
            fontSize={10.5} fontWeight={700} fill="#5b6ee8">{ln}</text>
        ))}
        {layout.card.headLines.map((ln, i) => (
          <text key={i} x={layout.card.x + 10}
            y={layout.card.y + 15 + layout.card.titleLines.length * 13 + 4 + i * 14}
            fontSize={10} fill="#333">{ln}</text>
        ))}
      </g>
      <ChainCols cols={layout.cols} canvasH={layout.height} interactive={interactive} selectedId={selectedId}
        onSelect={onSelect} onToggleChain={onToggleChain} stepTagMap={STEP_TAG_DD} originMap={ORIGIN_CN_DD}
        footSuffix="· 不汇入结论" />
    </svg>
  );
}

/**
 * DD 并列区单章画布（Modal 专用，交互态）：own openIds（与主漏斗互不干扰，同 FunnelCanvas D3）；
 * Modal destroyOnClose 卸载 → 展开态随卸载重置默认。
 */
function SideGroupCanvas({ chains, title, conclText, width, bodyFloorY, selectedId, onSelect, idPrefix }: {
  chains: ExplainabilityChain[];
  title: string;
  conclText: string | null;
  width: number;
  /** 链行基线下限=左区 funnel convergeBottom（右区链行与左区链行同一水平线，箭头自动拉长对齐） */
  bodyFloorY?: number;
  selectedId?: string;
  onSelect: (n: ExplainabilityNode) => void;
  idPrefix: string;
}) {
  const [openIds, setOpenIds] = useState<Record<string, boolean>>({});
  const layout = useMemo(
    () => layoutSideGroup(chains, title, conclText, openIds, width, bodyFloorY),
    [chains, title, conclText, openIds, width, bodyFloorY],
  );
  return (
    <SideGroupSvg
      layout={layout}
      idPrefix={idPrefix}
      interactive
      selectedId={selectedId}
      onSelect={onSelect}
      onToggleChain={(id, next) => setOpenIds((p) => ({ ...p, [id]: next }))}
    />
  );
}

/**
 * 读法说明（对抗评审 M4：接收者不懂图语言，看不出"结论怎么推出来的"；图上常驻直答）。
 * 教漏斗读法（D6：文案按原型改写，不在 E2E 白名单）+ 大图交互提示 + 未留痕虚线的一句解释。
 * dd=true：DD 两区读法（左汇总=垂直竖线汇入汇总章结论；右并列=各章自汇总不汇入）——
 * 账4：章名/并列章号按结论节点 k 与 ddSideGroups 真值动态拼装，消除第五章硬编码。
 */
function ReadGuide({ dd = false, summaryLabel = '', sideChapters = [] as number[] }: {
  dd?: boolean; summaryLabel?: string; sideChapters?: number[];
}) {
  if (dd) {
    const short = ddSummaryShortOf(summaryLabel);
    const sidePart = sideChapters.length
      ? `${sideChapters.map((n) => `第${ddChapterCn(n)}章`).join('、')}`
      : '其余章';
    return (
      <div style={{ padding: '2px 14px 0', fontSize: 10.5, color: '#9aa1ad', lineHeight: 1.65 }}>
        <div>读法：左区=汇总——每条链 <b>输入（检索来源）→规则→评估→产出</b> 垂直向上汇入顶部「{summaryLabel || short}」结论；右区=并列——{sidePart}证据独立成章（各章自汇总小卡），不汇入{short}结论。</div>
        <div>红 ✗＝失败链（最左，最重要，不分区）· 绿线「＋ 判定通过 ▾」＝已通过链 · 输入节点=该章实际引用的检索来源。</div>
        <div>点击图任意处放大：大图内点竖线/徽章展开 4 步、点「▴ 收起」收回，点芯片看判定证据。</div>
      </div>
    );
  }
  return (
    <div style={{ padding: '2px 14px 0', fontSize: 10.5, color: '#9aa1ad', lineHeight: 1.65 }}>
      <div>读法：从下往上——每条链 <b>输入→规则→评估→产出</b>，向上汇入顶部结论（多条证据链合成一个结论）。</div>
      <div>红 ✗＝失败链（最左，最重要）· 绿线「＋ 判定通过 ▾」＝已通过链 · 黄虚线＝AI 判定产物（终值可信、过程不可重放）。</div>
      <div>点击图任意处放大：大图内点竖线/徽章展开 4 步、点「▴ 收起」收回，点芯片看判定证据。</div>
    </div>
  );
}

/** 图例（只保留漏斗实际绘制的状态装饰；nofire 不进漏斗故无「未触发」项——D5）。 */
function Legend() {
  const items: { label: string; color: string; dashed?: boolean }[] = [
    { label: '失败', color: FAIL_COLOR },
    { label: '通过', color: PASS_COLOR },
    { label: '判定过程未留痕', color: UNRECORDED_COLOR, dashed: true },
    { label: '需复核', color: '#d48806' },
  ];
  return (
    <div style={{ display: 'flex', flexWrap: 'wrap', gap: '4px 10px', padding: '0 14px 6px', fontSize: 10.5, color: 'var(--sem-text-secondary)' }}>
      {items.map((it) => (
        <span key={it.label} style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
          <span
            style={{
              width: 10, height: 10, borderRadius: 2.5, display: 'inline-block',
              background: '#fff', border: `1.5px solid ${it.color}`,
              borderStyle: it.dashed ? 'dashed' : 'solid',
            }}
          />
          {it.label}
        </span>
      ))}
    </div>
  );
}

/** 诚实标注块（产物重建边界）：默认折叠成一行（标题+条数+代码标签），展开看明细。 */
function HonestNotes({ graph }: { graph: ExplainabilityGraph }) {
  const [open, setOpen] = useState(false);
  // llm_judge_done 与「LLM 语义发现」折叠行重复，展示层剔除
  const notes = (graph.honestNotes ?? []).filter((hn) => hn.code !== 'llm_judge_done');
  if (notes.length === 0) return null;
  const colorOf = (code: string) =>
    code === 'rebuilt' ? '#1c7ed6' : code === 'unrecorded' ? '#c0a24a' : code === 'llm_judge' ? '#e8590c'
      : code === 'llm_judge_done' ? '#389e0d'
      : code === 'field_fetch_degraded' ? '#c0a24a' /* 输入残缺=琥珀（判定语义未变只是喂料不全，非红） */ : 'var(--sem-text-secondary)';
  return (
    <div style={{ borderTop: '1px solid #f2f3f7', background: '#fff', padding: '5px 14px' }}>
      <div
        onClick={() => setOpen((v) => !v)}
        role="button"
        tabIndex={0}
        aria-expanded={open}
        onKeyDown={(e) => {
          if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); setOpen((v) => !v); }
        }}
        style={{
          display: 'flex', alignItems: 'center', gap: 8, cursor: 'pointer',
          fontSize: 11.5, color: 'var(--sem-text-secondary)', userSelect: 'none',
        }}
      >
        {open ? <DownOutlined style={{ fontSize: 10 }} /> : <RightOutlined style={{ fontSize: 10 }} />}
        <span style={{ fontWeight: 600, color: 'var(--sem-text-secondary)' }}>诚实标注</span>
        <span style={{ color: 'var(--sem-text-tertiary)' }}>· {notes.length} 条</span>
        <span style={{ flex: 1 }} />
        {!open && notes.map((hn, i) => (
          <span key={hn.code + i} style={{ color: colorOf(hn.code), fontSize: 10.5, flexShrink: 0 }}>{hn.label}</span>
        ))}
      </div>
      {open && (
        <div style={{ padding: '4px 0 2px', fontSize: 11, color: 'var(--sem-text-secondary)', lineHeight: 1.6 }}>
          {notes.map((hn, i) => (
            <div key={hn.code + i} style={{ display: 'flex', gap: 6 }}>
              <span style={{ color: colorOf(hn.code), flexShrink: 0, fontWeight: 600 }}>·{hn.label}</span>
              <span>
                {hn.desc}
                {hn.fields && hn.fields.length > 0 ? `（${hn.fields.join('、')}）` : ''}
                {hn.rules && hn.rules.length > 0 ? `（${hn.rules.length} 条）` : ''}
              </span>
            </div>
          ))}
        </div>
      )}
    </div>
  );
}

/** verdict 徽标配色（conflict_unnoted 红 = 缺陷 / conflict_noted 橙 = 合规注明 / consistent 绿 / no_data·skipped 灰）。 */
function verdictStyle(verdict: string): { color: string; bg: string; label: string } {
  switch (verdict) {
    case 'conflict_unnoted': return { color: '#cf1322', bg: '#fff1f0', label: '矛盾未注明' };
    case 'conflict_noted': return { color: '#d48806', bg: '#fffbe6', label: '矛盾已注明' };
    case 'consistent': return { color: '#389e0d', bg: '#f6ffed', label: '一致' };
    case 'no_data': return { color: '#8c8c8c', bg: '#f5f5f5', label: '无数据' };
    default: return { color: '#8c8c8c', bg: '#f5f5f5', label: '未判定' };
  }
}

/** LLM 语义发现区块：默认折叠成一行（标题+条数+判定汇总），展开看判定明细。真实判定产物，与诚实标注区分。 */
function LlmsJudgeSection({ findings }: { findings: LlmsJudgeFinding[] | undefined }) {
  const [open, setOpen] = useState(false);
  if (!findings || findings.length === 0) return null;
  const byVerdict = new Map<string, number>();
  for (const f of findings) byVerdict.set(f.verdict, (byVerdict.get(f.verdict) ?? 0) + 1);
  return (
    <div style={{ borderTop: '1px solid #f2f3f7', background: '#fafbfc', padding: '5px 14px' }}>
      <div
        onClick={() => setOpen((v) => !v)}
        role="button"
        tabIndex={0}
        aria-expanded={open}
        onKeyDown={(e) => {
          if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); setOpen((v) => !v); }
        }}
        style={{
          display: 'flex', alignItems: 'center', gap: 8, cursor: 'pointer',
          fontSize: 11.5, color: 'var(--sem-text-secondary)', userSelect: 'none',
        }}
      >
        {open ? <DownOutlined style={{ fontSize: 10 }} /> : <RightOutlined style={{ fontSize: 10 }} />}
        <span style={{ fontWeight: 600, color: 'var(--sem-text-secondary)' }}>LLM 语义发现</span>
        <span style={{ color: 'var(--sem-text-tertiary)' }}>· {findings.length} 条</span>
        <span style={{ flex: 1 }} />
        {!open && [...byVerdict.entries()].map(([v, n]) => {
          const vs = verdictStyle(v);
          return (
            <span key={v} style={{ color: vs.color, fontSize: 10.5, flexShrink: 0 }}>
              {vs.label} ×{n}
            </span>
          );
        })}
      </div>
      {open && (
        <div style={{ padding: '4px 0 2px' }}>
          {findings.map((f, i) => {
            const vs = verdictStyle(f.verdict);
            return (
              <div
                key={f.sectionId + f.ruleType + i}
                style={{ display: 'flex', alignItems: 'flex-start', gap: 8, padding: '4px 0', fontSize: 11.5, lineHeight: 1.6 }}
              >
                <span
                  style={{
                    flexShrink: 0, padding: '0 7px', borderRadius: 8, fontSize: 10.5,
                    color: vs.color, background: vs.bg, border: `1px solid ${vs.color}`,
                  }}
                >
                  {vs.label}
                </span>
                <span style={{ flexShrink: 0, color: '#1c7ed6', fontWeight: 600 }}>{f.sectionId}</span>
                <span style={{ flex: 1, color: 'var(--sem-text-secondary)', wordBreak: 'break-all' }}>
                  {f.basis || '（无说明）'}
                </span>
                {f.confidence > 0 ? (
                  <span style={{ flexShrink: 0, color: 'var(--sem-text-secondary)', fontSize: 10.5 }}>conf={f.confidence.toFixed(2)}</span>
                ) : null}
              </div>
            );
          })}
        </div>
      )}
    </div>
  );
}

/**
 * 首拉骨架屏：按推导图自己的视觉语言占位（结论卡 + 漏斗剪影 + 竖线列轮廓 + 地面线），
 * 静态不闪动（prefers-reduced-motion 天然安全）；反查可能触发后端 LLM 补跑，文案如实预告耗时。
 */
function GraphSkeleton({ hint }: { hint?: string }) {
  // 与真图同构（漏斗形态）：结论卡 → 漏斗剪影（上窄下宽）→ 竖线列（收起态）→ 地面线
  return (
    <div
      aria-busy="true"
      aria-label="正在反查推导图"
      style={{ flex: 1, minHeight: 0, padding: '10px 14px', overflow: 'hidden' }}
    >
      {/* viewBox+preserveAspectRatio=none：polygon points 只收用户坐标不收 %（收 % 浏览器
          每次渲染骨架屏都报 SVG 解析 error，Console 清洁纪律），视觉与旧 % 布局等比不变 */}
      <svg viewBox="0 0 1000 560" preserveAspectRatio="none" width="100%" height={560} style={{ display: 'block', background: '#fcfcfe', borderRadius: 8 }}>
        <rect x="30%" y={16} width="40%" height={64} rx={10} fill="#eef2ff" fillOpacity={0.8} />
        <polygon points="350,84 650,84 960,180 40,180" fill="#5b6ee8" fillOpacity={0.05} />
        {[16, 32, 48, 64, 80].map((p) => (
          <rect
            key={p} x={`${p}%`} y={200} width={8} height={250} rx={4}
            fill="#fff" stroke="#dfe4f0" strokeDasharray="4 3"
          />
        ))}
        <line x1="4%" y1={480} x2="96%" y2={480} stroke="#f0f1f6" strokeWidth={2} />
      </svg>
      {hint ? <div style={{ marginTop: 8, fontSize: 11.5, color: '#9aa1ad' }}>{hint}</div> : null}
    </div>
  );
}

/**
 * 节点中文化：不改后端产物，展示层替换文案。
 *   规则节点 v → 中文规则名 + 灰色辅行（type / 阈值参数）——用户 2026-09-15 定按原型三行卡面
 *   「结婚年龄校验 / marriage_age_check / male_min=22 female_min=20」，以能读清楚为准；
 *   field/this_field/ref_ 前缀/allowed 等结构键与 §章节 tag 冗余不上面，全量参数收进点击详情；
 *   输入节点 tag → 「§8.11 是否有现金业务」（章·节中文）；产出节点 tag → §8.11
 */
function decorateChain(chain: ExplainabilityChain, chLabel: string): ExplainabilityChain {
  const type = String(chain.rule?.type ?? '');
  const cn = RULE_CN[type] ?? type;
  const secTag = `§${chain.sectionId}`;
  const secTagCn = chain.sectionTitle ? `§${chain.sectionId} ${truncate1(chain.sectionTitle, 8)}` : secTag;
  const nodes = chain.nodes.map((n) => {
    if (n.layer === 1) {
      // 后端 ruleV = renderRule 全文「type key=value …」；剥掉 type 前缀得参数串，
      // 面上参数行只留阈值/判定值类键（结构键与 tag 冗余），全量留 sub[1] 供详情面板
      const raw = (n.v || '').trim();
      const paramsFull = type && raw.startsWith(type) ? raw.slice(type.length).trim() : raw;
      const faceParams = paramsFull.split(/\s+/)
        .filter((tok) => tok && !/^(field|this_field|ref_|allowed)/.test(tok))
        .join(' ');
      // DD 六型副行换中文参数（!567：min=200 max=400 → 200–400字/段），英文原串仍在 sub[2] 详情面板
      const ddFace = ddRuleFaceCn(chain.rule as Record<string, unknown> | undefined);
      // 固定下标语义：sub[0]=英文类型 sub[1]=面上阈值参数(可空) sub[2]=全量参数(详情用)——不得 filter 压缩
      return { ...n, v: cn, tag: '', sub: [type, ddFace ?? faceParams, paramsFull] };
    }
    if (n.layer === 0) {
      // DD 检索来源输入：v 形如「1=115 条来源…」/「1=3 条本章来源（另有 1 条会话共享池…）…」
      // ——field 键=章号与值语义重复，剥「N=」前缀（正则锁「数字=数字 条[本章]来源」形态，
      // §11#7 分章新文案同剥；EDD「栏位=值」输入不受碰）
      const v = /^\d+=\d+ 条(?:本章)?来源/.test(n.v ?? '') ? (n.v as string).replace(/^\d+=/, '') : n.v;
      return { ...n, v, tag: secTagCn };
    }
    if (n.layer === 3) return { ...n, tag: secTag };
    return n;
  });
  return { ...chain, nodes };
}

// 精选选链逻辑已抽至 graphSelection.ts（纯模块可测）；!536 复盘修正：引导级失败链
// （severity=hint，旧值 ADVISORY 已废）不吃「失败豁免」（红区不渲染它们，账目恒走
// 折叠区全量口径）——详见该文件头注释。

export default function ExplainabilityGraphCard({
  thread,
  refreshKey,
}: {
  thread: Thread | null;
  refreshKey?: number;
}) {
  const [manualKey, setManualKey] = useState(0);
  const { loading, hasFetched, graph, error, ticketNo, refreshedAt, scenario } = useExplainabilityGraph(thread, manualKey + (refreshKey ?? 0));
  // DD 场景（后端 resp.scenario='dd'）：两区布局（左汇总 ch1-5 + 右并列 ch6-8）+ DD 文案映射
  const isDd = scenario === 'dd';
  // 折叠区四态各自展开（guard=条件未触发 / skip=栏位跳过 / adv=写作引导偏离[仅DD，advisory 失败链]）
  const [foldOpen, setFoldOpen] = useState<{ guard: boolean; skip: boolean; adv: boolean }>({ guard: false, skip: false, adv: false });
  const [selected, setSelected] = useState<ExplainabilityNode | null>(null);
  const [zoom, setZoom] = useState(false);   // 能力⑨：放大 lightbox（portal 逃出右栏 overflow:hidden）

  const chapterTitleMap = useMemo(() => {
    const m = new Map<string, string>();
    (graph?.chapters ?? []).forEach((c) => m.set(c.chapterId, `ch${c.chNum} ${c.title}`));
    return m;
  }, [graph]);

  /** 全量机械评估链（未截断）——计数/折叠/对账口径全用它（评审 M2/#3A：默认视图拿
   *  截断集计全量数，折叠行恒 0 条是谎报）；漏斗图只是其展示子集。
   *  `Array.isArray` 兜底（2026-10-27 客户侧白屏事故）：后端序列化退化时 graph 是 `{}`，
   *  `graph.chains` 为 undefined —— 原写法 `graph ? graph.chains : []` 把 undefined 漏给下游
   *  `pickKeyChains` → `for...of` 抛 TypeError → 整页白屏。hook 已拦一道（isUsableGraph），
   *  这里再兜一道：即便 SWR 缓存/旧数据带进坏图，也只落「零链」空态，不崩。 */
  const scopeChains = useMemo(
    () => (Array.isArray(graph?.chains) ? graph.chains : []),
    [graph],
  );

  /** 图内链：精选 ≤10（失败豁免上限）；章选择器已删（漏斗形态下逐章下钻无增量——用户
   *  2026-09-15 拍板），>10 条通过链未展示由 meta「另有 N 条通过未展示」如实披露。 */
  const visibleChains = useMemo(
    () => pickKeyChains(scopeChains, isDd ? 12 : 10, isDd ? { oneRepPerChapter: true } : undefined),
    // DD：一章一个发动点（有红=红占槽，否则一条信息量择优代表）；EDD：8 章代表+失败豁免旧形态
    [scopeChains, isDd],
  );

  const decorate = (c: ExplainabilityChain) => decorateChain(c, chapterTitleMap.get(c.chapterId) ?? c.skillName);

  /** 折叠区三态拆分（评审 #3C）：empty_field/unparsable=「栏位跳过」（值为空/无法解析的静默
   *  跳过，不是"规则未触发"），其余未触发=「条件未满足」——两类文案各自如实。
   *  DD 复盘（2026-09-16 演示爆炸）：引导级（severity=hint）失败链（写作引导偏离）单独计数，不计红色「失败」——
   *  红色失败只对应运行时硬门（min_total_words=质检页签同口径），引导约束未达是琥珀账目不是缺陷。 */
  const { guardChains, skipChains, scopeStats } = useMemo(() => {
    const guard: ExplainabilityChain[] = [];
    const skip: ExplainabilityChain[] = [];
    let firedPassed = 0;
    let firedFailed = 0;
    let advFailed = 0;
    for (const c of scopeChains) {
      if (c.fired) {
        if (c.passed) firedPassed++;
        else if (isAdvisoryFail(c)) advFailed++;
        else firedFailed++;
        continue;
      }
      const code = String(c.nodes.find((n) => (n.cls ?? '').includes('eval'))?.evidence?.skipped ?? '');
      (code === 'empty_field' || code === 'unparsable' ? skip : guard).push(c);
    }
    return { guardChains: guard, skipChains: skip, scopeStats: { firedPassed, firedFailed, advFailed } };
  }, [scopeChains]);

  /** 状态分组 + 节点中文化（只含图内链）：失败置顶（冲突可见）→ 通过；
   *  引导级失败链（hint）不进红区，全部归折叠区「写作引导偏离」账目（含被精选截断的，按 scopeChains 全量收）。 */
  const { failChains, passChains, advFailChains } = useMemo(() => {
    const fail: ExplainabilityChain[] = [];
    const pass: ExplainabilityChain[] = [];
    const adv = new Set<ExplainabilityChain>();
    for (const c of scopeChains) {
      if (isAdvisoryFail(c)) adv.add(c);
    }
    for (const c of visibleChains) {
      if (!c.fired) continue;
      if (adv.has(c)) continue;
      (c.passed ? pass : fail).push(decorate(c));
    }
    return { failChains: fail, passChains: pass, advFailChains: [...adv].map(decorate) };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [scopeChains, visibleChains, chapterTitleMap]);

  // DD 分区（拍板①②）：主区=失败链（不分区，置顶靠左）+ ch≤5 通过链；并列区=ch≥6 通过链按章分组
  const mainChains = useMemo(
    () => (isDd ? passChains.filter((c) => c.chNum <= 5) : passChains),
    [isDd, passChains],
  );
  const ddSideGroups = useMemo(() => {
    if (!isDd) return [] as { chNum: number; title: string; chains: ExplainabilityChain[] }[];
    const m = new Map<number, ExplainabilityChain[]>();
    for (const c of passChains) {
      if (c.chNum >= 6) {
        if (!m.has(c.chNum)) m.set(c.chNum, []);
        m.get(c.chNum)!.push(c);
      }
    }
    return [...m.entries()]
      .sort((a, b) => a[0] - b[0])
      .map(([chNum, chains]) => ({
        chNum,
        title: (chapterTitleMap.get(`ch${chNum}`) ?? `ch${chNum}`).replace(/^ch\d+\s*/, ''),
        chains,
      }));
  }, [isDd, passChains, chapterTitleMap]);

  /** 漏斗只画真实判定链（失败在前 → 通过），未触发/栏位跳过折叠（D5）。
      layout = 默认态（openIds 空 → 失败链展开、通过收起）：缩略图与 aspectRatio 专用，
      不随 Modal 内交互变化——双实例各算各的布局（D3，Codex BLOCKER #2）。 */
  const firedChains = useMemo(() => [...failChains, ...mainChains], [failChains, mainChains]);

  // 章间依赖边（账3 + 10-14 推导图补齐三场景共用下发）：后端 chapters[].dependsOn——DD=schema
  // depends_on_chapters → chapterId；IVR=def dependsOn+静态表兜底；FREE=L3 depsOf（过滤 retrieve）。
  // DD 拍板：只画左区目标边（目标章 chNum≤5）；ch6-8 并列区数据下发但不画线。IVR/FREE 无并列
  // 分区，目标边全量收。无数据=[] → opts 不带 depEdges → 布局层 dep=null → 层不渲染
  //（EDD 与无声明 def 全零 diff）。
  const ddDepEdges = useMemo(() => {
    const out: { from: string; to: string }[] = [];
    for (const ch of graph?.chapters ?? []) {
      if (isDd && ch.chNum > 5) continue;
      for (const dep of ch.dependsOn ?? []) out.push({ from: dep, to: ch.chapterId });
    }
    return out;
  }, [isDd, graph]);
  // DD 主区选项（垂直并列竖线 + 无剪影 + 综合句/占位标题按拍板；memo 对象恒定防重复布局）；
  // IVR/FREE 只带 depEdges（漏斗形态/文案映射维持各场景默认）
  // 账4：占位卡标题/占位首句/综合句章链范围全动态——结论节点 k（analyzer 双分支恒=spec.conclusionLabel，
  // 即 schema chapter_name）与 ddDepEdges 真值派生，消除 ch5/§5.4 硬编码（5 章/8 章 def 通吃）
  const ddSummaryLabel = String(graph?.conclusion?.node?.k ?? '').trim();
  const ddDepLabel = ddDepRangeLabel(ddDepEdges.map((e) => e.from));
  const ddMainOpts = useMemo<FunnelOpts>(() => (isDd ? {
    verticalLines: true,
    noFunnelPoly: true,
    summarySuffix: ddDepLabel ? `${ddDepLabel} 素材章链 + 本章链` : undefined,
    placeholderTitle: ddSummaryLabel || '报告结论',
    placeholderHead: DD_CONCLUSION_UNREAD,
    depEdges: ddDepEdges.length > 0 ? ddDepEdges : undefined,
  } : (ddDepEdges.length > 0 ? { depEdges: ddDepEdges } : {})), [isDd, ddDepEdges, ddDepLabel, ddSummaryLabel]);
  const layout = useMemo(
    () => layoutFunnel(firedChains, graph?.conclusion ?? null, {}, ddMainOpts),
    [firedChains, graph, ddMainOpts],
  );

  // 风险带（A 档 §2.3 + B 档章行 §2.5）：先于一切早退渲染——带子描述的是报告整体风险
  // （规则/质检/评分三路），不依赖图可用（图拉取失败/零链时带子仍在，诚实信号不随图消失）；
  // meta 与章名表由本卡已拉的 graph 传入零重复请求（B 档章签标题=graph.chapters，章门 basis
  // 是「章级质检[chN]：…」总结句非章标题，只进 tooltip）；手动重查信号同享（manualKey 变更
  // 联动带子重拉质检事件）。
  const riskBand = (
    <GraphRiskBand
      thread={thread}
      graphMeta={graph?.meta ?? null}
      chapters={graph?.chapters ?? undefined}
      refreshKey={manualKey + (refreshKey ?? 0)}
    />
  );
  // 各早退态（骨架/错误/无票/零链）收敛为 earlyBody，统一带风险带出（早退≠风险信息也消失）
  const earlyBody =
    (loading && !graph) || (!hasFetched && !graph)
      ? <GraphSkeleton hint="反查中…首次访问会补跑语义判定，可能需要约 30 秒" />
      : error && !graph ? (
        <div style={{ flex: 1, display: 'flex', alignItems: 'center', justifyContent: 'center', padding: 16 }}>
          <Empty
            image={Empty.PRESENTED_IMAGE_SIMPLE}
            description={
              <div>
                <div>事后反查不可用</div>
                <div style={{ fontSize: 11, color: 'var(--sem-text-secondary)', marginTop: 4 }}>{error}</div>
                <div style={{ fontSize: 11, color: 'var(--sem-text-tertiary)', marginTop: 2 }}>可切到「过程事件」页签查看质检/思维链事件流</div>
                <Button size="small" style={{ marginTop: 10 }} onClick={() => setManualKey((k) => k + 1)}>重试</Button>
              </div>
            }
          />
        </div>
      )
      : !ticketNo ? (
        <div style={{ flex: 1, display: 'flex', alignItems: 'center', justifyContent: 'center', padding: 16 }}>
          <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="未识别到工单号，无法反查" />
        </div>
      )
      : !graph || scopeChains.length === 0 ? (
        <div style={{ flex: 1, display: 'flex', alignItems: 'center', justifyContent: 'center', padding: 16 }}>
          <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="本章无机械评估规则（语义层规则由 LLM-Judge，不产推导链）" />
        </div>
      )
      : null;
  if (earlyBody) {
    return (
      <div style={{ display: 'flex', flexDirection: 'column', flex: 1, minHeight: 0 }}>
        {riskBand}
        {earlyBody}
      </div>
    );
  }
  // TS 收窄锚：earlyBody 末分支已兜住 graph=null/零链（此处运行时不可达）——
  // 原早退 return 对后续代码的收窄效果由本行承接
  if (!graph) return null;

  const conclusion = graph.conclusion;
  const toggleSelect = (n: ExplainabilityNode) => setSelected(selected?.id === n.id ? null : n);
  // 通过链里被"精选上限"截断、未上图的条数（披露用；失败链豁免上限恒 0 隐藏）
  const hiddenPassed = Math.max(0, scopeStats.firedPassed - passChains.length);

  /** 折叠区一行（标题行可展开明细）：未触发/栏位跳过/写作引导偏离三态共用。 */
  const renderFold = (
    key: 'guard' | 'skip' | 'adv', list: ExplainabilityChain[], title: string, badge: string, badgeColor: string,
  ) => {
    if (list.length === 0) return null;
    const open = foldOpen[key];
    const toggle = () => setFoldOpen((v) => ({ ...v, [key]: !v[key] }));
    return (
      <div style={{ marginTop: 6 }}>
        <div
          onClick={toggle}
          role="button"
          tabIndex={0}
          aria-expanded={open}
          onKeyDown={(e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); toggle(); } }}
          style={{
            display: 'flex', alignItems: 'center', gap: 6, cursor: 'pointer',
            padding: '6px 8px', color: '#8a94a6', fontSize: 11.5, borderRadius: 6,
            background: '#f7f8fb', border: '1px dashed #dfe4f0',
          }}
        >
          {open ? <DownOutlined style={{ fontSize: 10 }} /> : <RightOutlined style={{ fontSize: 10 }} />}
          <span>{title}</span>
          <span style={{ flex: 1 }} />
        </div>
        {open && (
          <div style={{ marginTop: 4 }}>
            {list.map((c) => {
              const evalNode = c.nodes.find((n) => (n.cls ?? '').includes('eval'));
              // skipReason=未触发/跳过语义；引导级失败链无 skipReason，回退评估节点判定文案
              const reason = String(evalNode?.evidence?.skipReason ?? evalNode?.v ?? '');
              const cn = RULE_CN[String(c.rule?.type ?? '')] ?? String(c.rule?.type ?? '');
              return (
                <div
                  key={c.id}
                  style={{
                    display: 'flex', gap: 8, alignItems: 'center', padding: '5px 8px',
                    fontSize: 11.5, color: 'var(--sem-text-secondary)', background: '#fafbfc',
                    borderBottom: '1px dashed #eef0f6',
                  }}
                >
                  <span style={{ color: badgeColor, flexShrink: 0 }}>{badge}</span>
                  <span style={{ color: 'var(--sem-text-secondary)', flexShrink: 0 }}>{chapterTitleMap.get(c.chapterId) ?? c.skillName}</span>
                  <span style={{ color: 'var(--sem-text-secondary)', flexShrink: 0 }}>§{c.sectionId} {truncate1(c.sectionTitle, 8)}</span>
                  <span style={{ color: '#7048c8', flexShrink: 0 }}>{cn}</span>
                  <span style={{ flex: 1 }} />
                  <span style={{ color: 'var(--sem-text-tertiary)', fontSize: 11 }} title={reason}>{truncate1(reason, 26)}</span>
                </div>
              );
            })}
          </div>
        )}
      </div>
    );
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', flex: 1, minHeight: 0 }}>
      {riskBand}
      {/* 头部：新鲜度 + 刷新（章选择器已删：漏斗恒为精选视图；loading 期间按钮转圈，全程可见反馈） */}
      <div style={{ display: 'flex', alignItems: 'center', gap: 6, padding: '8px 14px 2px' }}>
        {loading
          ? <span style={{ fontSize: 11, color: '#9aa1ad', flex: 1 }}>反查中…</span>
          : refreshedAt
            ? <span style={{ fontSize: 11, color: '#b7c0d8', flex: 1 }} title="上次成功反查时间">已更新 {fmtTime(refreshedAt)}</span>
            : <span style={{ flex: 1 }} />}
        <Button
          size="small"
          type="text"
          aria-label="放大推导图"
          title="放大查看"
          icon={<ZoomInOutlined />}
          onClick={() => setZoom(true)}
          style={{ flexShrink: 0, color: 'var(--sem-text-secondary)' }}
        />
        <Button
          size="small"
          type="text"
          aria-label="重新反查推导图"
          title="重新反查"
          icon={<ReloadOutlined />}
          loading={loading}
          onClick={() => setManualKey((k) => k + 1)}
          style={{ flexShrink: 0, color: 'var(--sem-text-secondary)' }}
        />
      </div>
      {/* 降级横幅：后台刷新失败时保留旧图，如实告知数据时点（不整卡砸成错误页） */}
      {error && graph ? (
        <div
          role="alert"
          style={{
            display: 'flex', alignItems: 'center', gap: 8, margin: '4px 14px 0', padding: '4px 10px',
            background: '#fff7e6', border: '1px solid #ffd591', borderRadius: 6, fontSize: 11.5, color: '#ad6800',
          }}
        >
          <span style={{ flex: 1, minWidth: 0 }}>
            刷新失败：{truncate1(error, 34)}，当前展示{refreshedAt ? ` ${fmtTime(refreshedAt)} ` : '上次 '}的结果
          </span>
          <Button type="link" size="small" onClick={() => setManualKey((k) => k + 1)} style={{ padding: 0, height: 'auto', color: '#ad6800' }}>重试</Button>
        </div>
      ) : null}
      {/* meta 对账行（wave-2 评审 M2）：共X=通过+失败+未触发+栏位跳过 在选择器范围内自洽；
          图内数是其子集，"另有 N 条通过未展示"如实披露（旧版拿截断集计数=谎报 0） */}
      <div
        title="计数为当前视图范围内全部机械评估链；图内默认「关键链（精选）」最多 10 条代表（失败链豁免上限全部上图），未展示的通过链切「全部章」可见"
        style={{ padding: '2px 14px 0', fontSize: 10.5, color: '#9aa1ad' }}
      >
        共 {scopeChains.length} 条机械评估：通过 {scopeStats.firedPassed} ·
        <span style={scopeStats.firedFailed ? { color: FAIL_COLOR, fontWeight: 600 } : undefined}
          title={isDd ? '红色失败=运行时质检硬门未过；写作引导类约束未达见下方「写作引导偏离」账目' : undefined}> 失败 {scopeStats.firedFailed}</span>
        {scopeStats.advFailed > 0 ? <span style={{ color: '#c07f2a' }}>{' · '}写作引导偏离 {scopeStats.advFailed}</span> : null}
        {' · '}未触发 {guardChains.length} · 栏位跳过 {skipChains.length}
        {' · '}图内 {isDd ? firedChains.length + ddSideGroups.reduce((s, g) => s + g.chains.length, 0) : firedChains.length} 条{hiddenPassed > 0 ? `（另有 ${hiddenPassed} 条通过未展示）` : ''}
        {' · '}{isDd
          ? ddConclusionMetaLine(conclusion)
          : (conclusion?.basedOn === 'rebuilt'
              ? `结论取自报告正文${graph.meta?.conclusionSource ? '·' + graph.meta.conclusionSource : '§9.4'}`
              : '未读到§9.4正文（非结论不存在）')}
      </div>
      <ReadGuide dd={isDd} summaryLabel={ddSummaryLabel} sideChapters={ddSideGroups.map((g) => g.chNum)} />
      <Legend />
      {/* 漏斗图（结论置顶，曲线向上汇聚=多链合成一论；viewBox 等比缩至右栏宽度，无滚动条）
          交互模型（用户拍板）：缩略图 = 静态示意（interactive=false，图内零 handler/tabIndex），
          点击任意处开大图，展开/收回/详情都在大图内 */}
      <div style={{ flex: 1, minHeight: 0, overflow: 'auto', padding: '2px 6px 6px' }}>
        <div
          onClick={() => setZoom(true)}
          onKeyDown={(e) => {
            if (e.key === 'Enter' || e.key === ' ') {
              e.preventDefault();
              setZoom(true);
            }
          }}
          role="button"
          tabIndex={0}
          title="点击任意处放大，在大图中互动查看"
          style={{ cursor: 'zoom-in', width: '100%', aspectRatio: `${layout.width} / ${layout.height}` }}
        >
          <GraphSvg layout={layout} idPrefix="main" fit
            stepTagMap={isDd ? STEP_TAG_DD : undefined} originMap={isDd ? ORIGIN_CN_DD : undefined} />
        </div>
        {/* DD 并列区（rail 缩略态，原型=横排三章）：每章自汇总迷你卡+链列并排一行（viewBox 等比 fit），
            静态示意同主图（点击放大互动）；区头注在底部 */}
        {isDd && ddSideGroups.length > 0 ? (
          <div style={{ marginTop: 10, display: 'flex', flexDirection: 'column', gap: 6 }}>
            <div style={{ display: 'flex', flexDirection: 'row', gap: 8, alignItems: 'stretch' }}>
              {ddSideGroups.map((g) => {
                const gl = layoutSideGroup(g.chains, `${g.title} · 自汇总`, deriveSideConcl(g.chains), {}, SIDE_W);
                return (
                  <div
                    key={g.chNum}
                    onClick={() => setZoom(true)}
                    onKeyDown={(e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); setZoom(true); } }}
                    role="button"
                    tabIndex={0}
                    title="点击任意处放大，在大图中互动查看"
                    style={{ cursor: 'zoom-in', flex: '1 1 0', minWidth: 0, aspectRatio: `${gl.width} / ${gl.height}` }}
                  >
                    <SideGroupSvg layout={gl} idPrefix={`rail-${g.chNum}`} />
                  </div>
                );
              })}
            </div>
            <div style={{ fontSize: 10.5, color: '#9aa1ad', padding: '0 4px' }}>
              {ddSideRegionHead(ddSideGroups.map((g) => g.chNum), ddSummaryShortOf(conclusion?.node?.k))}
            </div>
          </div>
        ) : null}
        {/* 折叠区三行（示例平台护栏①：不参与生成的规则不占主图；评审 #3C：三态拆开，文案各自如实；
            2026-09-16 复盘：写作引导偏离=advisory 失败链账目，琥珀不红、不汇入结论判定） */}
        {renderFold('guard', guardChains,
          `未触发 ${guardChains.length} 条（校验条件未满足，未参与内容生成）`, '未触发', '#b7c0d8')}
        {renderFold('skip', skipChains,
          `栏位跳过 ${skipChains.length} 条（栏位值为空/无法解析，静默跳过 ≠ 规则未触发）`, '跳过', '#c0a24a')}
        {renderFold('adv', advFailChains,
          `写作引导偏离 ${advFailChains.length} 条（字数区间/要点覆盖/来源标注/引用密度/禁语为写作引导约束，非质检硬门——不判红、不汇入结论，点击展开明细）`, '⚠', '#c07f2a')}
      </div>
      {/* 详情面板 */}
      {selected ? <NodeDetail node={selected} onClose={() => setSelected(null)} /> : null}
      {/* 放大 lightbox（能力⑨）：Modal portal 逃出右栏 overflow:hidden；整图 + 节点详情同弹窗，
          ✕/遮罩/ESC 均可关闭。destroyOnClose 卸载 FunnelCanvas → open 态随卸载重置默认
          （失败链展开、其余收起，D3——antd Modal 默认保活子树，必须显式销毁，Codex BLOCKER #1）；
          顺带清 selected，防关后右栏详情面板残留 stale 节点（Codex #15） */}
      <Modal
        open={zoom}
        onCancel={() => { setZoom(false); setSelected(null); }}
        footer={null}
        centered
        destroyOnClose
        width="min(92vw, 1480px)"
        title="推导图（放大）"
        styles={{ body: { overflow: 'auto', maxHeight: 'calc(90vh - 55px)', padding: 12 } }}
      >
        <ReadGuide dd={isDd} summaryLabel={ddSummaryLabel} sideChapters={ddSideGroups.map((g) => g.chNum)} />
        {isDd ? (
          <div style={{ display: 'flex', gap: 14, alignItems: 'flex-start' }}>
            {/* 左区不随 flex 压缩（SVG 定宽 794px 量级——曾被 basis 55% 挤到 ~638px 溢出压右区，
                用户目检「内容重叠」根因）；整行超出 Modal body 宽度走横向滚动（主漏斗同口径） */}
            <div style={{ flex: '0 0 auto' }}>
              <FunnelCanvas
                chains={firedChains}
                conclusion={graph?.conclusion ?? null}
                selectedId={selected?.id}
                onSelect={toggleSelect}
                idPrefix="zoom"
                opts={ddMainOpts}
                stepTagMap={STEP_TAG_DD}
                originMap={ORIGIN_CN_DD}
              />
            </div>
            {/* DD 并列区（Modal 交互态，原型=横排）：三章并排各列「迷你自汇总卡置顶+向上箭头+链在下」，
                卡行顶边与左区主结论卡同高（同 CARD_TOP=14），链行基线对齐左区 convergeBottom
                （mockup .par-link draw() 校准语义）；每章独立 SideGroupCanvas（own openIds，D3 同款隔离） */}
            <div style={{ flex: '0 0 auto', display: 'flex', flexDirection: 'column', gap: 6 }}>
              <div style={{ display: 'flex', flexDirection: 'row', gap: SIDE_GAP, alignItems: 'flex-start' }}>
                {ddSideGroups.map((g) => (
                  <SideGroupCanvas
                    key={g.chNum}
                    chains={g.chains}
                    title={`${g.title} · 自汇总`}
                    conclText={deriveSideConcl(g.chains)}
                    width={SIDE_COL_W}
                    bodyFloorY={layout.convergeBottom}
                    selectedId={selected?.id}
                    onSelect={toggleSelect}
                    idPrefix={`side-${g.chNum}`}
                  />
                ))}
              </div>
              <div style={{ fontSize: 10.5, color: '#9aa1ad', lineHeight: 1.6, width: '100%' }}>
                {ddSideRegionHead([], ddSummaryShortOf(conclusion?.node?.k))}
              </div>
            </div>
          </div>
        ) : (
          <FunnelCanvas
            chains={firedChains}
            conclusion={graph?.conclusion ?? null}
            selectedId={selected?.id}
            onSelect={toggleSelect}
            idPrefix="zoom"
          />
        )}
        {selected ? <NodeDetail node={selected} onClose={() => setSelected(null)} /> : null}
      </Modal>
      <HonestNotes graph={graph} />
      <LlmsJudgeSection findings={graph.llmFindings} />
    </div>
  );
}
