import { createContext, useContext, useEffect, useRef, useState } from 'react';
import { NodeIndexOutlined } from '@ant-design/icons';
import { message } from 'antd';
import type { ReactNode } from 'react';
import type { Thread } from '@/types';
import { useExplainability } from '@/hooks/useExplainability';
import type { ExplainabilityEvent } from '@/hooks/useExplainability';
import { parseRules, partitionEvents, partitionQaBatches, ruleState, rulesTallies,
  parseOutcomeArtifact, outcomeAnchors, rulesByFindingId, dedupeAgainstOutcomes, outcomeRows, categoryLabel,
  findingActionMessage } from './eventFlow';
import type { EventGroup, OutcomeRow, QaBatch, RuleOutcomeEntry, RuleState } from './eventFlow';
import { FONT, TAG_STYLE, COUNT_CHIP_STYLE } from '@/design-tokens';

/**
 * 事件流卡（右栏工作区页签内容，框架固定布局，接 event_log 真数据）——QaCard /
 * ExplainabilityCard 的共享实现。
 *
 * 展示创作者工作过程（非模型 CoT）：数据源=管线真实事件（质检 gate / 仲裁冲突 /
 * 思维链阶段），按事件类型分组 + 判定依据表（decision_basis 契约：basis/reasonCode/
 * evidence/level）。display=用户可见结论，audit=审计留痕。
 *
 * 严格事件分区（防跨卡重复渲染）：本卡只渲染 types 白名单内的命名组；showOthers 时
 * 才渲染「其他事件」组（eventType 非空 且 不在 types 且 不在 reserveTypes——reserveTypes
 * 归属其他页签，如 QA 事件归质检页签，可解释性卡绝不展示）。空态判定按本卡可见事件数
 * （visibleCount），非全局事件数——EDD 只有 QA 事件时，可解释性卡天然空态。
 */

function levelStyle(level?: string): { color: string; label: string } {
  if (level === 'display') return { color: 'var(--sem-warning)', label: '可见' };
  if (level === 'audit') return { color: 'var(--sem-text-tertiary)', label: '审计' };
  return { color: 'var(--sem-text-tertiary)', label: level || '' };
}

function statusIcon(status?: string) {
  if (status === 'passed') return <span style={{ color: 'var(--sem-success-deep)' }}>✓</span>;
  if (status === 'failed') return <span style={{ color: 'var(--sem-error)' }}>✗</span>;
  return null;
}

/** QA gate artifact rules[] 元素与解析/聚合已上提 eventFlow.ts（质检透明化 PR-B：
 *  四态/分类/⊘ 显式行共用单源；本文件只保留渲染）。 */

/** 四态图标（批次徽标/分类组/单条行共用口径——ruleState 单源）。 */
const RULE_STATE_ICON: Record<RuleState, { icon: string; color: string }> = {
  passed: { icon: '✓', color: 'var(--sem-success-deep)' },
  warned: { icon: '⚠', color: 'var(--sem-warning)' },
  failed: { icon: '✗', color: 'var(--sem-error)' },
  skipped: { icon: '⊘', color: 'var(--sem-text-tertiary)' },
};

/** 行内操作上下文（P1 spec 2026-10-12 §6）：EventFlowCard 在 onFindingAction 在位时提供，
 *  RuleRow/OutcomeRowView 消费——零 prop 钻透（EventRow/RuleChecklist/BatchCard 不感知）。
 *  无 provider 值（可解释性卡复用本组件时不传 onFindingAction）→ 按钮整组不渲染，纯展示不变。 */
interface FindingActionContextValue {
  /** 发送行操作话术（含连点闩：同键本轮已发即忽略，防双发） */
  sendAction: (key: string, text: string) => void;
  /** 本轮已发键（按钮置灰） */
  isSent: (key: string) => boolean;
}
const FindingActionContext = createContext<FindingActionContextValue | null>(null);

/** 行内小按钮（⚡ 修正 / 🙈 忽略 / 📍 定位，P1）：小字形、title 即语义，操作右置不与标题挤位
 *  （与 0a 机制小签共存——小签左、操作右不撞位）。stopPropagation 防冒泡触发外层可点行
 *  （EventRow 展开/LayerSection 折叠）翻转。 */
function RowIconButton({ label, title, onClick, disabled, testId }: {
  label: string; title: string; onClick: () => void; disabled?: boolean; testId?: string;
}) {
  return (
    <button
      data-testid={testId}
      title={title}
      disabled={disabled}
      onClick={(e) => { e.stopPropagation(); onClick(); }}
      style={{
        border: '1px solid var(--sem-divider)', borderRadius: 4,
        background: disabled ? 'var(--sem-band-bg)' : '#fff',
        fontSize: FONT.meta, lineHeight: '18px', padding: '0 4px', flexShrink: 0,
        color: disabled ? 'var(--sem-text-tertiary)' : 'var(--sem-text-secondary)',
        cursor: disabled ? 'not-allowed' : 'pointer',
      }}
    >
      {label}
    </button>
  );
}

/** 📍 定位到问题所在章（chapterId 与 ReportPanel 章锚同命名空间 chapter_chN；溯源角标 T8 /
 *  优化中心 📍 同款）：锚未渲染 → message.info 如实提示，不猜不静默。 */
function jumpToChapter(chapterId: string) {
  const el = document.getElementById(chapterId);
  if (el) {
    el.scrollIntoView({ behavior: 'smooth', block: 'start' });
  } else {
    message.info(`章节正文未渲染（${chapterId}）——请先打开报告页签再定位`);
  }
}

/** 单条规则判定行（四态）：态图标 + 栏位标题 + 规则说明 + 当前值 + 建议；⊘ 行显示
 * skipReason（未执行≠失败）；已忽略行带标注（dismissed≠消失，防静默全绿）；非通过行
 * 透出 findingId（供「忽略 F-xxx」免输入操作引用）。
 * P1 行内操作（2026-10-12 §6）：右侧 ⚡修正/🙈忽略——仅 generic 链行带 findingId（EDD 4 键
 * artifact 无，天然无按钮）；⊘/已忽略/通过行不给操作（已忽略=历史事实保留；通过=无可操作问题）。
 * ⚡ 需先有优化清单（30 分钟 TTL），无清单时服务端回执指路「优化」——面板顶部同步给生成入口。 */
function RuleRow({ r, catalog }: { r: RuleOutcomeEntry; catalog?: QaCatalogView }) {
  const s = RULE_STATE_ICON[ruleState(r)];
  const act = useContext(FindingActionContext);
  const fid = r.findingId;
  const actionable = !!act && !!fid && !r.dismissed && !r.skipped && ruleState(r) !== 'passed';
  return (
    <div style={{ display: 'flex', gap: 6, padding: '3px 0', alignItems: 'flex-start' }}>
      <span style={{ color: s.color, lineHeight: 1.6, flexShrink: 0 }}>{s.icon}</span>
      <span style={{ flex: 1, minWidth: 0 }}>
        <span style={{ fontWeight: 600 }}>{r.sectionTitle || r.section || r.type}</span>
        {r.type && (r.sectionTitle || r.section) ? (
          <span style={{ color: 'var(--sem-text-secondary)', marginLeft: 4 }}>{r.type}</span>
        ) : null}
        <MechanismTag ruleType={r.type} catalog={catalog} />
        {r.dismissed ? (
          <span style={{ ...TAG_STYLE, color: 'var(--sem-text-tertiary)', marginLeft: 6 }}>已忽略</span>
        ) : null}
        <div style={{ color: 'var(--sem-text-secondary)', wordBreak: 'break-all' }}>
          {r.skipped ? r.skipReason : r.desc}
          {!r.skipped && r.value != null && r.value !== '' ? `（当前值：${r.value}）` : ''}
          {r.suggestion ? `（建议：${r.suggestion}）` : ''}
        </div>
        {r.findingId && ruleState(r) !== 'passed' ? (
          <div style={{ fontSize: FONT.meta, color: 'var(--sem-text-tertiary)' }}>{r.findingId}</div>
        ) : null}
      </span>
      {actionable && act && fid ? (
        <span style={{ display: 'flex', gap: 2, flexShrink: 0, paddingTop: 2 }}>
          <RowIconButton
            label="⚡" title="一键修正（需先生成优化清单）" testId={`qa-fix-${fid}`}
            disabled={act.isSent(`fix:${fid}`)}
            onClick={() => act.sendAction(`fix:${fid}`, findingActionMessage('fix', fid))}
          />
          <RowIconButton
            label="🙈" title="忽略该项（本会话不再播报）" testId={`qa-dismiss-${fid}`}
            disabled={act.isSent(`dismiss:${fid}`)}
            onClick={() => act.sendAction(`dismiss:${fid}`, findingActionMessage('dismiss', fid))}
          />
        </span>
      ) : null}
    </div>
  );
}

/** 单条规则判定清单（展开区）：四态行——「查了什么规则、看到什么值」。 */
function RuleChecklist({ rules, catalog }: { rules: RuleOutcomeEntry[]; catalog?: QaCatalogView }) {
  return (
    <div>
      {rules.map((r, i) => (
        <RuleRow key={i} r={r} catalog={catalog} />
      ))}
    </div>
  );
}

/** 单事件行：可展开看判定依据（QA gate 逐条规则清单 / evidence / artifact 全文）。
 * anchors 在位时 gate 清单先按 outcome 锚去重（面板三层：同一 finding 只在规则判定层
 * 出现一次；⊘/dismissed 后端不发钻取事件，必保留）。 */
function EventRow({ e, anchors, catalog }: { e: ExplainabilityEvent; anchors?: Set<string>; catalog?: QaCatalogView }) {
  const [open, setOpen] = useState(false);
  const parsed = parseRules(e.artifact);
  const rules = parsed && anchors ? dedupeAgainstOutcomes(parsed, anchors) : parsed;
  const detail = e.evidence || e.artifact || '';
  const expandable = (rules && rules.length > 0) || detail;
  return (
    <div style={{ borderBottom: '1px solid var(--sem-divider)', padding: '6px 0' }}>
      <div
        onClick={() => expandable && setOpen((v) => !v)}
        style={{ display: 'flex', alignItems: 'baseline', gap: 8, cursor: expandable ? 'pointer' : 'default' }}
      >
        {statusIcon(e.status)}
        <span style={{ fontSize: FONT.strong, flex: 1, lineHeight: 1.6 }}>{e.basis || '（无摘要）'}</span>
        <span style={{ fontSize: FONT.meta, color: levelStyle(e.level).color, flexShrink: 0 }}>{levelStyle(e.level).label}</span>
        {e.createdAt && <span style={{ fontSize: FONT.meta, color: 'var(--sem-text-tertiary)', flexShrink: 0 }}>{e.createdAt}</span>}
      </div>
      {open && (
        <div style={{ fontSize: FONT.body, color: 'var(--sem-text-secondary)', background: 'var(--sem-band-bg)', borderRadius: 6, padding: '6px 8px', marginTop: 4, lineHeight: 1.6 }}>
          {rules && rules.length > 0 ? <RuleChecklist rules={rules} catalog={catalog} /> : null}
          {!rules && detail ? (
            <div style={{ whiteSpace: 'pre-wrap', wordBreak: 'break-all' }}>{detail}</div>
          ) : null}
        </div>
      )}
    </div>
  );
}

const EMPTY_DIV_STYLE = { flex: 1, display: 'flex', alignItems: 'center', justifyContent: 'center', color: 'var(--sem-text-tertiary)', fontSize: FONT.title } as const;
// COUNT_CHIP_STYLE 上提 design-tokens（计数 chip 单源：本卡组标题/层节/批头共用）

/** 命名组块：组标题（label + 计数）+ 事件行列表。正常模式/批次模式组内共用。 */
function GroupBlock({ g }: { g: EventGroup }) {
  return (
    <div>
      <div style={{ fontSize: FONT.strong, fontWeight: 600, marginBottom: 4, display: 'flex', alignItems: 'center', gap: 6 }}>
        {g.label}
        <span style={COUNT_CHIP_STYLE}>{g.items.length}</span>
      </div>
      {g.items.map((e, i) => <EventRow key={e.eventKey || i} e={e} />)}
    </div>
  );
}

/** 规则判定层行（三层唯一问题呈现位）：✗/⚠ 图标 + 栏位标题（gate sectionTitle 反查）
 * + 规则名次级标注 + 分类小签（目录中文名单源注入，无分类/旧事件不渲染）+ 机制小签
 * （Phase A D2：仅 LLM 研判行显示——报告级挪层后 3 项 LLM 无标识会被误当确定性结论
 * 照修）+ 依据/建议 + findingId 小字（供「忽略 F-xxx」引用）。标题/依据分列防 basis
 * 复合串行内自我复述。P1 行内操作：⚡修正/🙈忽略（仅 generic 链行带 findingId 且未
 * 忽略）+ 📍定位（artifact chapterId 在位时跳正文章锚——EDD 4 键 artifact 无此键则不渲染）。 */
function OutcomeRowView({ r, catalog }: { r: OutcomeRow; catalog?: QaCatalogView }) {
  const warn = r.status === 'warning' || r.status === 'hint';
  const label = categoryLabel(r.category, catalog?.categories);
  const act = useContext(FindingActionContext);
  const fid = r.findingId;
  const chapterAnchor = r.chapterId;
  const actionable = !!act && !!fid && !r.dismissed;
  return (
    <div style={{ display: 'flex', gap: 6, padding: '3px 0', alignItems: 'flex-start' }}>
      <span style={{ color: warn ? 'var(--sem-warning)' : 'var(--sem-error)', lineHeight: 1.6, flexShrink: 0 }}>{warn ? '⚠' : '✗'}</span>
      <span style={{ flex: 1, minWidth: 0 }}>
        <span style={{ fontWeight: 600 }}>{r.title}</span>
        {r.typeLabel ? (
          <span style={{ color: 'var(--sem-text-secondary)', marginLeft: 4 }}>{r.typeLabel}</span>
        ) : null}
        {label ? (
          <span style={{ ...TAG_STYLE, marginLeft: 6 }}>{label}</span>
        ) : null}
        <MechanismTag ruleType={r.typeLabel} catalog={catalog} />
        {r.dismissed ? (
          <span style={{ ...TAG_STYLE, color: 'var(--sem-text-tertiary)', marginLeft: 6 }}>已忽略</span>
        ) : null}
        <div style={{ color: 'var(--sem-text-secondary)', wordBreak: 'break-all' }}>{r.desc}</div>
        {r.findingId ? (
          <div style={{ fontSize: FONT.meta, color: 'var(--sem-text-tertiary)' }}>{r.findingId}</div>
        ) : null}
      </span>
      {(actionable || chapterAnchor) && (
        <span style={{ display: 'flex', gap: 2, flexShrink: 0, paddingTop: 2 }}>
          {actionable && act && fid ? (
            <>
              <RowIconButton
                label="⚡" title="一键修正（需先生成优化清单）" testId={`qa-fix-${fid}`}
                disabled={act.isSent(`fix:${fid}`)}
                onClick={() => act.sendAction(`fix:${fid}`, findingActionMessage('fix', fid))}
              />
              <RowIconButton
                label="🙈" title="忽略该项（本会话不再播报）" testId={`qa-dismiss-${fid}`}
                disabled={act.isSent(`dismiss:${fid}`)}
                onClick={() => act.sendAction(`dismiss:${fid}`, findingActionMessage('dismiss', fid))}
              />
            </>
          ) : null}
          {chapterAnchor ? (
            <RowIconButton
              label="📍" title="定位到所在章节" testId={`qa-jump-${chapterAnchor}`}
              onClick={() => jumpToChapter(chapterAnchor)}
            />
          ) : null}
        </span>
      )}
    </div>
  );
}

/** 检查项目录视图（QaCard 经 useQaCatalog 下发，三层分节与分类小签的数据源）。
 *  categories=六分类中文名（批次小签单源）；layerByRuleType=legacy 钻取行归层反查
 *  （artifact.layer 缺席时按 ruleType 查）；layerNames=层对外定名（分节标题单源）；
 *  mechanismByRuleType/mechanismNames=行级机制小签（Phase A D2/T5——层与机制两轴
 *  正交，仅 LLM 研判条目显示小签）。缺省（可解释性卡/目录拉取失败）标题退镜像
 *  字面量、归层退 artifact.layer→章级兜底、机制小签不渲染。 */
export interface QaCatalogView {
  categories: Array<{ key: string; name: string }>;
  layerByRuleType: Record<string, string>;
  layerNames: Record<string, string>;
  mechanismByRuleType?: Record<string, string>;
  mechanismNames?: Record<string, string>;
}

/** 行级机制小签（Phase A D2/T5，OQ-2 拍板降噪：仅 LLM 研判条目显示——其余确定性
 *  不标；挪层后报告级 3 项 LLM 无标识会被用户误当确定性结论照修，小签即为此风险
 *  承载）。机制名目录单源（mechanismNames），缺省（旧版后端/目录拉取失败）不渲染。 */
function MechanismTag({ ruleType, catalog }: { ruleType?: string; catalog?: QaCatalogView }) {
  const mech = ruleType ? catalog?.mechanismByRuleType?.[ruleType] : undefined;
  const label = mech ? catalog?.mechanismNames?.[mech] : undefined;
  if (mech !== 'llm_judge' || !label) return null;
  return (
    <span
      data-testid="mechanism-tag"
      title="本项由模型研判给出，非确定性比对——修正前建议人工复核"
      style={{ ...TAG_STYLE, marginLeft: 6 }}
    >
      {label}
    </span>
  );
}

/** 层定名兜底（镜像后端 QaCatalog.LAYER_NAMES——目录端点缺席时的分节标题；单源在后端）。 */
const LAYER_NAME_FALLBACK: Record<string, string> = {
  chapter_level: '章级',
  report_level: '报告级',
  semantic_judge: '语义通读',
  write_rail: '生成期自动',
};

/** 三层分节小节头（2026-10-09 二轮拍板：对齐 FRC 对外定名 章级/报告级/语义通读——
 * 钻取行按 layer 归层入节，标题数字与该层行数同源，对齐播报文本层标题口径）。
 * 层节默认收起：展开批次卡先只看层骨架（层名+计数+右侧三角），点标题行/三角再展开
 * 该层行——与批次卡同款折叠交互（整行可点，▲/▼ 靠右）。 */
function LayerSection({ title, count, testId, children }: { title: string; count?: number; testId?: string; children: ReactNode }) {
  const [open, setOpen] = useState(false);
  return (
    <div style={{ marginTop: 12 }}>
      <div
        data-testid={testId}
        onClick={() => setOpen((v) => !v)}
        style={{ fontSize: FONT.strong, fontWeight: 600, padding: '2px 0', display: 'flex', alignItems: 'center', gap: 6, cursor: 'pointer' }}
      >
        {title}
        {count != null && count > 0 ? <span style={COUNT_CHIP_STYLE}>{count}</span> : null}
        <span style={{ fontSize: FONT.badge, color: 'var(--sem-text-tertiary)', marginLeft: 'auto' }}>{open ? '▲' : '▼'}</span>
      </div>
      {open && children}
    </div>
  );
}

/**
 * 单次质检批次卡（业内对标 示例平台A/示例平台B trace 列表、示例平台C Actions workflow run 列表：
 * 每次运行一张折叠卡，头部只放摘要徽标，点击展开详情）。默认折叠，避免多次质检全部铺开。
 *
 * 质检透明化 PR-B：头部四态徽标 `✓N ⚠N ✗N ⊘N · 覆盖X类`——聚合自批内全部 gate 事件
 * rules[]（章级每章一条 + 报告级一条；⊘ 聚合自后端显式行）。
 *
 * 面板三层分节（2026-10-09 二轮拍板，对齐 FRC 对外定名 notes/23「三层质检：章级·报告级·
 * 语义通读」）：展开体固定 章级 N 章（·M 项）/ 报告级 X 项 / 语义通读 J 项 三节，层节默认
 * 收起（点标题行/右侧三角展开该层行）——钻取行按
 * layer 归层（artifact.layer 后端单源 → layerByRuleType 反查 → 章级兜底），章级问题行并入
 * 章级节、报告级 gate 事件（总门）并入报告级节；行带分类小签（目录中文名单源）；gate 展开
 * 清单按批内 outcome 锚（findingId ∪ ruleType|section）去重，同一 finding 只在其所属层出现
 * 一次；⊘/已忽略行后端不发钻取事件必保留在 gate 清单。徽标仍按全量 rules[] 计算（展示去重
 * 不改判）。QA_OPTIMIZE/QA_DISMISS 回执平铺下方；整批无 rules 无 outcome（legacy 数据）→
 * 退化回原命名组渲染（desc 退 event.basis/evidence）。语义通读层零钻取行时整层恒显为可
 * 折叠层节（Fix B 后端通过留痕进 rules[] → gate 行明细逐条可见——「N 项检查全部通过」
 * 不再只是置灰占位，点开看每判官 ✓ 行；三层永远可见+可钻取，防干净报告第三层凭空消失；
 * 章级/报告级节本就必有 gate 行）。三层节标题带类别构成概览「N 项 · 类别名+类别别名」
 * （2026-10-10 用户拍板——类别=该层渲染行 category 聚合去重，中文名目录单源）。
 */
function BatchCard({ b, catalog, defaultOpen }: { b: QaBatch; catalog?: QaCatalogView; defaultOpen?: boolean }) {
  const [open, setOpen] = useState(!!defaultOpen);
  const all = b.groups.flatMap((g) => g.items);
  const allRules = all.flatMap((e) => parseRules(e.artifact) ?? []);
  const tallies = allRules.length > 0 ? rulesTallies(allRules) : null;
  const anchors = outcomeAnchors(all);
  const outcomes = outcomeRows(all, rulesByFindingId(all), catalog?.layerByRuleType);
  const layerName = (key: string) => catalog?.layerNames?.[key] ?? LAYER_NAME_FALLBACK[key] ?? key;
  // 钻取行三层归桶（chapter_level 含栏位规则等章内确定性；write_rail 不产钻取事件）
  const chapterRows = outcomes.filter((r) => r.layer === 'chapter_level');
  const reportRows = outcomes.filter((r) => r.layer === 'report_level');
  const semanticRows = outcomes.filter((r) => r.layer === 'semantic_judge');
  // 语义通读层零问题占位（三层永远可见——live「为啥没看到语义研判」根修）：语义检查在
  // 报告级门 rules[] 里跑了且全过、无钻取行时，第三层不该凭空消失。gate 全量按目录
  // layerByRuleType 归层统计：全过亮「N 项检查全部通过」；有非通过/已忽略但无钻取行
  // （dismissed 后端不发钻取事件）如实计数并指向总体质检结论展开清单。目录缺席（可解释性
  // 卡/拉取失败）无归层依据 → 不渲染。
  const semanticRules = allRules.filter((r) => (r.type && catalog?.layerByRuleType?.[r.type]) === 'semantic_judge');
  const semanticAttention = semanticRules.filter((r) => ruleState(r) !== 'passed' || r.dismissed).length;
  // 三层头部类别构成概览（2026-10-10 用户拍板「N 项 *类+*类」）：与层项数同源——类别直接
  // 从该层渲染行 category 聚合去重（钻取行 category=gate 行反查；语义层含通过行全量），
  // 中文名查目录（缺省键原文——零硬编码兜底）。
  const catTag = (rows: Array<{ category?: string }>) => {
    const cats: string[] = [];
    for (const r of rows) if (r.category && !cats.includes(r.category)) cats.push(r.category);
    const names = cats.map((k) => categoryLabel(k, catalog?.categories)).filter(Boolean);
    return names.length > 0 ? ` · ${names.join('+')}` : '';
  };
  const layered = !!tallies || outcomes.length > 0;
  const byType = (t: string) => b.groups.find((g) => g.type === t)?.items ?? [];
  const chapterEvents = byType('QA_CHAPTER_GATE');
  const reportEvents = byType('QA_REPORT_GATE');
  const plainGroups = b.groups
    .filter((g) => !layered || (g.type !== 'QA_CHAPTER_GATE' && g.type !== 'QA_REPORT_GATE' && g.type !== 'QA_RULE_OUTCOME'))
    .map((g) => ({ ...g, items: g.items.filter((e) => !parseRules(e.artifact)) }))
    .filter((g) => g.items.length > 0);
  const failCount = all.filter((e) => e.status === 'failed').length;
  const chapterCount = b.groups.find((g) => g.type === 'QA_CHAPTER_GATE')?.items.length ?? 0;
  const reportCount = b.groups.find((g) => g.type === 'QA_REPORT_GATE')?.items.length ?? 0;
  const lead = tallies
    ? (tallies.failed > 0 ? '✗' : tallies.warned > 0 ? '⚠' : '✓')
    : (failCount > 0 ? '✗' : '✓');
  const leadColor = lead === '✗' ? 'var(--sem-error)' : lead === '⚠' ? 'var(--sem-warning)' : 'var(--sem-success-deep)';
  return (
    <div style={{ marginBottom: 12, border: '1px solid var(--sem-divider)', borderRadius: 8, overflow: 'hidden' }}>
      <div
        onClick={() => setOpen((v) => !v)}
        style={{
          cursor: 'pointer', padding: '7px 10px', display: 'flex', alignItems: 'center', gap: 8,
          background: open ? 'var(--sem-band-bg)' : '#fff',
        }}
      >
        <span style={{ fontSize: FONT.strong, flexShrink: 0, lineHeight: 1, color: leadColor }}>{lead}</span>
        <span style={{ fontWeight: 600, fontSize: FONT.strong }}>质检{b.seq}</span>
        {b.time ? <span style={{ fontSize: FONT.meta, color: 'var(--sem-text-secondary)', fontWeight: 400 }}>{b.time}</span> : null}
        <span style={{ marginLeft: 'auto', display: 'flex', gap: 4, alignItems: 'center', fontWeight: 400 }}>
          {tallies && (
            <span style={{ fontSize: FONT.meta }}>
              <span style={{ color: 'var(--sem-success-deep)' }}>✓{tallies.passed}</span>
              <span style={{ color: 'var(--sem-warning)' }}> ⚠{tallies.warned}</span>
              <span style={{ color: 'var(--sem-error)' }}> ✗{tallies.failed}</span>
              <span style={{ color: 'var(--sem-text-tertiary)' }}> ⊘{tallies.skipped}</span>
              <span style={{ color: 'var(--sem-text-tertiary)' }}> · 覆盖{tallies.categories}类</span>
            </span>
          )}
          {chapterCount > 0 && (
            <span style={COUNT_CHIP_STYLE}>
              章级 {chapterCount}
            </span>
          )}
          {reportCount > 0 && (
            <span style={COUNT_CHIP_STYLE}>
              报告级 {reportCount}
            </span>
          )}
          {!tallies && failCount > 0 && <span style={{ fontSize: FONT.meta, color: 'var(--sem-error)' }}>失败 {failCount}</span>}
          <span style={{ fontSize: FONT.badge, color: 'var(--sem-text-tertiary)', marginLeft: 2 }}>{open ? '▲' : '▼'}</span>
        </span>
      </div>
      {open && (
        <div style={{ padding: '0 10px 8px', borderTop: '1px solid var(--sem-divider)' }}>
          {layered && (
            <>
              {(chapterEvents.length > 0 || chapterRows.length > 0) && (
                <LayerSection
                  testId="layer-chapter"
                  title={chapterEvents.length > 0
                    ? `${layerName('chapter_level')} ${chapterEvents.length} 章${chapterRows.length > 0 ? ` · ${chapterRows.length} 项` : ''}${chapterRows.length > 0 ? catTag(chapterRows) : ''}`
                    : `${layerName('chapter_level')} ${chapterRows.length} 项${catTag(chapterRows)}`}
                >
                  {chapterEvents.map((e, i) => <EventRow key={e.eventKey || i} e={e} anchors={anchors} catalog={catalog} />)}
                  {chapterRows.map((r, i) => <OutcomeRowView key={'o' + i} r={r} catalog={catalog} />)}
                </LayerSection>
              )}
              {(reportRows.length > 0 || reportEvents.length > 0) && (
                <LayerSection
                  testId="layer-report"
                  title={reportRows.length > 0
                    ? `${layerName('report_level')} ${reportRows.length} 项${catTag(reportRows)}`
                    : layerName('report_level')}
                  count={reportRows.length > 0 ? reportRows.length : undefined}
                >
                  {reportRows.map((r, i) => <OutcomeRowView key={i} r={r} catalog={catalog} />)}
                  {/* 报告级 gate 事件（总门判定+提示）并入报告级节殿后 */}
                  {reportEvents.map((e, i) => <EventRow key={e.eventKey || i} e={e} anchors={anchors} catalog={catalog} />)}
                </LayerSection>
              )}
              {(semanticRows.length > 0 || semanticRules.length > 0) && (
                <LayerSection
                  testId="layer-semantic"
                  title={semanticRows.length > 0
                    ? `${layerName('semantic_judge')} ${semanticRows.length} 项${catTag(semanticRows)}`
                    : semanticRules.length > 0
                      ? `${layerName('semantic_judge')} ${semanticRules.length} 项检查${semanticAttention > 0 ? `（${semanticAttention} 项注意/已忽略）` : '全部通过'}${catTag(semanticRules.filter((r) => ruleState(r) !== 'passed'))}`
                      : layerName('semantic_judge')}
                  count={semanticRows.length > 0 ? semanticRows.length : semanticRules.length}
                >
                  {semanticRows.map((r, i) => <OutcomeRowView key={i} r={r} catalog={catalog} />)}
                  {/* 语义 gate 行明细（含 ✓ 通过行——Fix B 后端留痕进 rules[]；点开层节逐条可见） */}
                  {semanticRows.length === 0 && semanticRules.map((r, i) => <RuleRow key={'s' + i} r={r} catalog={catalog} />)}
                </LayerSection>
              )}
            </>
          )}
          {plainGroups.map((g) => (
            <div key={g.type} style={{ marginTop: 8 }}>
              <GroupBlock g={g} />
            </div>
          ))}
        </div>
      )}
    </div>
  );
}

export interface EventFlowCardProps {
  thread: Thread | null;
  /** 命名组白名单（顺序即分组渲染顺序；组空不渲染） */
  types: string[];
  /** true=渲染「其他事件」组（eventType 非空 且 不在 types 且 不在 reserveTypes） */
  showOthers?: boolean;
  /** 归属其他页签的类型（本卡绝不展示，也不进其他组） */
  reserveTypes?: string[];
  /** true=按质检批次分组（同 runId=一批；批内三层分节 章级/报告级/语义通读——钻取行按 layer
   *  归层，报告级 gate 事件总门并入报告级节）。质检页签用 */
  groupByBatch?: boolean;
  /** 切到本卡时自增 → 重新拉取事件（会话中途重跑质检需同步刷新；与 WritingAgentView explainRefresh 联动） */
  refreshKey?: number;
  /** 检查项目录视图（QaCard 经 useQaCatalog 下发）——三层分节（层定名/legacy 归层反查）
   *  与批次分类小签的中文名单源；缺省（可解释性卡/目录拉取失败）退镜像兜底字面量 */
  catalog?: QaCatalogView;
  /** 行内操作回调（P1 spec 2026-10-12 §6）：面板行 ⚡修正/🙈忽略 与顶部「⚡ 生成优化清单」
   *  按钮经会话通道发送话术（与手打等价，零免确认新路径）；返回 false=本轮未接受（如写作流
   *  进行中），连点闩不记录、用户可稍后重试。缺省（可解释性卡复用本组件）= 纯展示无按钮。
   *  话术跨栈契约见 eventFlow.findingActionMessage。 */
  onFindingAction?: (text: string) => boolean | void;
  /** 空态图标（缺省 NodeIndexOutlined） */
  emptyIcon?: ReactNode;
  /** 空态主文案（本卡可见事件为 0 时） */
  emptyTitle?: string;
  /** 空态副文案 */
  emptyHint?: string;
}

export default function EventFlowCard({
  thread, types, showOthers, reserveTypes,
  emptyIcon, emptyTitle, emptyHint, groupByBatch, refreshKey, catalog, onFindingAction,
}: EventFlowCardProps) {
  const { enabled, loading, events } = useExplainability(thread?.id, thread?.agent_type ?? undefined, refreshKey);
  // 连点闩（P1）：`action:findingId` 键防同轮双发（ref 同步判重——setState 异步挡不住同帧双击）；
  // refreshKey 变化（切页签/操作轮结束触发重拉，回执已可见）复位——此后重发是合法操作。
  const sentRef = useRef<Set<string>>(new Set());
  const [sentActions, setSentActions] = useState<Set<string>>(new Set());
  useEffect(() => {
    sentRef.current = new Set();
    setSentActions(new Set());
  }, [refreshKey]);
  const sendAction = (key: string, text: string) => {
    if (sentRef.current.has(key)) return;
    // 闩只在回调接受时记录（onFindingAction 返回 false=被拒，如写作流进行中）——否则按钮
    // 被拒后本轮回不来（refreshKey 不 bump 则不释放），用户须等流结束重试
    if (onFindingAction?.(text) === false) return;
    sentRef.current.add(key);
    setSentActions(new Set(sentRef.current));
  };
  const isSent = (key: string) => sentActions.has(key);
  const actionCtx = onFindingAction ? { sendAction, isSent } : null;
  const qaBatches = groupByBatch ? partitionQaBatches(events, types) : null;
  const partition = qaBatches
    ? { groups: [] as EventGroup[], other: [] as ExplainabilityEvent[], visibleCount: qaBatches.visibleCount }
    : partitionEvents(events, types, { showOthers, reserveTypes });
  if (loading && events.length === 0) {
    return <div style={EMPTY_DIV_STYLE}><div>事件加载中…</div></div>;
  }
  if (!enabled) {
    return (
      <div style={EMPTY_DIV_STYLE}>
        <div style={{ textAlign: 'center' }}>
          <NodeIndexOutlined style={{ fontSize: 32, marginBottom: 12, display: 'block' }} />
          <div>事件日志未启用</div>
          <div style={{ fontSize: FONT.meta, color: 'var(--sem-text-tertiary)', marginTop: 4 }}>服务端需配置平台库存储（REPORT_DB_*）后记录质检/仲裁事件</div>
        </div>
      </div>
    );
  }
  if (partition.visibleCount === 0) {
    return (
      <div style={EMPTY_DIV_STYLE}>
        <div style={{ textAlign: 'center' }}>
          {emptyIcon ?? <NodeIndexOutlined style={{ fontSize: 32, marginBottom: 12, display: 'block' }} />}
          <div>{emptyTitle ?? '暂无可解释性事件'}</div>
          <div style={{ fontSize: FONT.meta, color: 'var(--sem-text-tertiary)', marginTop: 4 }}>{emptyHint ?? ''}</div>
        </div>
      </div>
    );
  }
  if (qaBatches) {
    return (
      <FindingActionContext.Provider value={actionCtx}>
        <div style={{ flex: 1, overflow: 'auto', padding: '10px 16px 16px' }}>
          {onFindingAction && (
            <div style={{ marginBottom: 12, display: 'flex', alignItems: 'center', gap: 8 }}>
              {/* 生成清单入口（P1 首次使用疏通）：发既有话术「优化」——QuickActionBuilder.qaResultActions
                  同款跨栈字面量；行内 ⚡ 需清单快照（30 分钟 TTL）在位才执行，无清单时服务端回执指路。 */}
              <button
                data-testid="qa-genlist-btn"
                onClick={() => sendAction('genlist', '优化')}
                disabled={isSent('genlist')}
                style={{
                  border: '1px solid var(--sem-divider)', borderRadius: 4,
                  background: isSent('genlist') ? 'var(--sem-band-bg)' : '#fff',
                  fontSize: FONT.body, padding: '3px 10px', flexShrink: 0,
                  color: isSent('genlist') ? 'var(--sem-text-tertiary)' : 'var(--sem-text-strong)',
                  cursor: isSent('genlist') ? 'not-allowed' : 'pointer',
                }}
              >
                ⚡ 生成优化清单
              </button>
              <span style={{ fontSize: FONT.meta, color: 'var(--sem-text-tertiary)' }}>
                行内「⚡」修正前需先生成清单（30 分钟内有效）；「🙈」忽略无需清单
              </span>
            </div>
          )}
          {qaBatches.batches.map((b, i) => (
            <BatchCard key={b.seq} b={b} catalog={catalog} defaultOpen={i === 0} />
          ))}
          <div style={{ fontSize: FONT.meta, color: 'var(--sem-text-tertiary)', marginTop: 4 }}>共 {partition.visibleCount} 条事件</div>
        </div>
      </FindingActionContext.Provider>
    );
  }
  return (
    <FindingActionContext.Provider value={actionCtx}>
      <div style={{ flex: 1, overflow: 'auto', padding: '10px 16px 16px' }}>
        {partition.groups.map((g) => (
          <div key={g.type} style={{ marginBottom: 12 }}>
            <GroupBlock g={g} />
          </div>
        ))}
        {partition.other.length > 0 && (
          <div style={{ marginBottom: 12 }}>
            <div style={{ fontSize: FONT.strong, fontWeight: 600, marginBottom: 4 }}>其他事件</div>
            {partition.other.map((e, i) => <EventRow key={e.eventKey || i} e={e} />)}
          </div>
        )}
        <div style={{ fontSize: FONT.meta, color: 'var(--sem-text-tertiary)', marginTop: 4 }}>共 {partition.visibleCount} 条事件</div>
      </div>
    </FindingActionContext.Provider>
  );
}
