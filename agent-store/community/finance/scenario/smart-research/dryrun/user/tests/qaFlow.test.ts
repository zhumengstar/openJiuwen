/**
 * 质检透明化 rules[] 聚合纯函数回归测试（node --test 版，经 esbuild bundle 后执行）——
 * spec：doc/plans/质检透明化与免输入操作-spec-2026-10-08.md PR-B B1。
 *
 * 锁六件事：
 *   ① parseRules：gate artifact rules[] 解析 / 非 gate（单对象钻取事件）/ 空值 → null 回退；
 *   ② ⊘ falsy 陷阱（PR-A 契约红绿锚）：skipped 行 passed 键不出 → ruleState=skipped 不落 ✗；
 *   ③ ruleState 四态：✓通过 / ⚠注意（severity warning/hint 的非通过）/ ✗失败（fatal/无 severity）/ ⊘；
 *   ④ rulesTallies：四态计数每行一票（含已忽略行——检查结果不因用户忽略改判，防静默全绿）
 *      + 覆盖分类数=distinct category；
 *   ⑤ groupRulesByCategory：六分类分组、失败类置顶（✗>⚠>⊘>纯✓）、同级目录声明序、
 *      组内非通过行置前、目录中文名注入、无目录退化（键原文+首次出现序）、旧事件无
 *      category → 「未分类」兜底桶；
 *   ⑥ dismissed 行保留在 items（组内可见「已忽略」标注）且按原判定态计数。
 * 运行：npm run test:qa-flow（esbuild bundle → node --test）
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import { parseRules, ruleState, rulesTallies, groupRulesByCategory } from '@/components/writingKit/eventFlow';
import type { RuleOutcomeEntry } from '@/components/writingKit/eventFlow';

/** PR-A 后端契约真源形态（EventJson.jsonRuleOutcome/jsonRuleOutcomeSkipped）。 */
function gateArtifact(rules: RuleOutcomeEntry[]): string {
  return JSON.stringify({ basis: '章级质检', checksRun: rules.length, rules });
}

function rule(o: Partial<RuleOutcomeEntry>): RuleOutcomeEntry {
  return o;
}

test('① parseRules：gate rules[] 解析；单对象钻取/无 artifact/非 JSON/空 rules → null', () => {
  const rules = [rule({ type: 'source_traceable', passed: true, category: 'traceability' })];
  assert.deepEqual(parseRules(gateArtifact(rules))?.length, 1);
  // QA_RULE_OUTCOME 钻取事件 artifact=单对象（chapterId/sectionId/ruleType/severity），无 rules[]
  assert.equal(parseRules('{"chapterId":"ch4","sectionId":"9.1.2","ruleType":"enum_check","severity":"fatal"}'), null);
  assert.equal(parseRules(undefined), null);
  assert.equal(parseRules('not-json'), null);
  assert.equal(parseRules('{"rules":[]}'), null);
});

test('② ⊘ falsy 陷阱：skipped 行无 passed 键 → ⊘ 不落 ✗（PR-A 契约）', () => {
  const skipped: RuleOutcomeEntry = {
    type: 'source_traceable', section: 'ch2', sectionTitle: '第二章 营收分析',
    skipped: true, skipReason: '未执行（本会话无 web 溯源记录，不判引用可溯性）', category: 'traceability',
  };
  assert.equal('passed' in skipped, false, '契约前置：⊘ 行 passed 键不出');
  assert.equal(ruleState(skipped), 'skipped');
  // 聚合口径同样不误判
  const t = rulesTallies([skipped]);
  assert.equal(t.skipped, 1);
  assert.equal(t.failed, 0);
});

test('③ ruleState 四态：✓ / ⚠(warning/hint) / ✗(fatal/无 severity) / ⊘', () => {
  assert.equal(ruleState(rule({ passed: true })), 'passed');
  assert.equal(ruleState(rule({ passed: false, severity: 'warning' })), 'warned');
  assert.equal(ruleState(rule({ passed: false, severity: 'hint' })), 'warned');
  assert.equal(ruleState(rule({ passed: false, severity: 'fatal' })), 'failed');
  assert.equal(ruleState(rule({ passed: false })), 'failed', 'generic 链无 severity 的失败=✗');
  assert.equal(ruleState(rule({ skipped: true })), 'skipped', '⊘ 优先于一切');
});

test('④ rulesTallies：每行一票（含已忽略行）+ 覆盖分类数 distinct', () => {
  const rows: RuleOutcomeEntry[] = [
    rule({ type: 'completeness_check', passed: true, category: 'structure_completeness' }),
    rule({ type: 'source_traceable', passed: true, category: 'traceability' }),
    rule({ type: 'source_traceable', skipped: true, skipReason: 'x', category: 'traceability' }),
    rule({ type: 'enum_check', passed: false, severity: 'warning', category: 'business_rule' }),
    rule({ type: 'cross_chapter_number', passed: false, category: 'numeric_consistency' }),
    // 已忽略的失败行：仍按 ✗ 计（检查结果不改判，防静默全绿）
    rule({ type: 'not_contradict', passed: false, dismissed: true, category: 'semantic_consistency' }),
    // 旧事件无 category：计数进四态、不进覆盖分类数
    rule({ type: 'legacy_rule', passed: true }),
  ];
  const t = rulesTallies(rows);
  assert.equal(t.passed, 3);
  assert.equal(t.warned, 1);
  assert.equal(t.failed, 2);
  assert.equal(t.skipped, 1);
  assert.equal(t.categories, 5, 'distinct category（legacy 无 category 不计）');
});

const CATALOG = [
  { key: 'structure_completeness', name: '结构完整性' },
  { key: 'placeholder_compliance', name: '占位合规' },
  { key: 'traceability', name: '来源可溯' },
  { key: 'numeric_consistency', name: '数字一致性' },
  { key: 'semantic_consistency', name: '语义一致性' },
  { key: 'business_rule', name: '业务专项规则' },
];

test('⑤ groupRulesByCategory：失败类置顶+目录序+组内非通过置前+中文名注入', () => {
  const rows: RuleOutcomeEntry[] = [
    // 目录序在前但纯通过 → 殿后
    rule({ type: 'completeness_check', passed: true, category: 'structure_completeness' }),
    rule({ type: 'placeholder_residue', passed: true, category: 'placeholder_compliance' }),
    // 纯 ⊘ 组（traceability）排在 ⚠ 组（business_rule）后、纯 ✓ 组前
    rule({ type: 'source_traceable', skipped: true, skipReason: '未执行（无溯源记录）', category: 'traceability' }),
    // ⚠ 组
    rule({ type: 'enum_check', passed: true, category: 'business_rule' }),
    rule({ type: 'suspicious_combo', passed: false, severity: 'warning', category: 'business_rule' }),
    // ✗ 组置顶（目录序最末也置顶）
    rule({ type: 'cross_chapter_number', passed: true, category: 'numeric_consistency' }),
    rule({ type: 'cross_chapter_number', passed: false, category: 'numeric_consistency' }),
  ];
  const groups = groupRulesByCategory(rows, CATALOG);
  assert.deepEqual(groups.map((g) => g.key), [
    'numeric_consistency',        // ✗1 置顶
    'business_rule',              // ⚠1 次之
    'traceability',               // 纯 ⊘ 再次
    'structure_completeness',     // 纯 ✓ 按目录序殿后
    'placeholder_compliance',
  ]);
  assert.equal(groups[0].name, '数字一致性', '目录中文名注入');
  // 组内非通过行置前、通过行殿后（sort 稳定保持原相对序）
  assert.equal(groups[0].items[0].passed, false);
  assert.equal(groups[0].items[1].passed, true);
  // 组内计数
  assert.deepEqual(groups[0].counts, { passed: 1, warned: 0, failed: 1, skipped: 0 });
});

test('⑤b 无目录退化：键原文作名+首次出现序；无 category → 「未分类」兜底桶', () => {
  const rows: RuleOutcomeEntry[] = [
    rule({ type: 'a', passed: true, category: 'business_rule' }),
    rule({ type: 'b', passed: false, category: 'traceability' }),
    rule({ type: 'legacy', passed: true }),
  ];
  const groups = groupRulesByCategory(rows);
  // ✗ 组（traceability 键原文）置顶，业务专项纯 ✓ 殿后，未分类桶在纯 ✓ 之前？——同为纯 ✓ 级，
  // 无目录时按首次出现序：business_rule 先出现 → 未分类桶最后
  assert.deepEqual(groups.map((g) => g.key), ['traceability', 'business_rule', '']);
  assert.equal(groups[0].name, 'traceability', '无目录=键原文作名');
  assert.equal(groups[2].name, '未分类', '无 category 兜底桶名');
});

test('⑥ dismissed 行保留在组内 items 且按原判定态计数（已忽略≠消失）', () => {
  const rows: RuleOutcomeEntry[] = [
    rule({ type: 'not_contradict', passed: false, dismissed: true, findingId: 'F-0000000d0001', category: 'semantic_consistency' }),
    rule({ type: 'global_consistency', passed: true, category: 'semantic_consistency' }),
  ];
  const groups = groupRulesByCategory(rows, CATALOG);
  assert.equal(groups.length, 1);
  assert.equal(groups[0].counts.failed, 1, '已忽略失败仍计 ✗');
  assert.equal(groups[0].items.length, 2, '已忽略行保留在 items（前端标注「已忽略」）');
  assert.equal(groups[0].items[0].dismissed, true, '非通过行置前：dismissed 失败行在通过行前');
});

// ── 面板三层分节纯函数（2026-10-09 拍板①：固定三层防同一 finding 双结构复现）──
// 运行同前：npm run test:qa-flow

import { parseOutcomeArtifact, outcomeAnchors, rulesByFindingId, dedupeAgainstOutcomes, outcomeRows, categoryLabel, partitionQaBatches, QA_EVENT_TYPES, findingActionMessage } from '@/components/writingKit/eventFlow';
import type { ExplainabilityEvent } from '@/hooks/useExplainability';

/** QA_RULE_OUTCOME 钻取事件（generic 链 5 键含 findingId / EDD 链 4 键，EventJson 契约；
 * layer=三层归属键（新后端 additive；legacy 事件缺省）；chapterId=章锚（P1 📍 定位数据源）。 */
function outcomeEvent(o: { ruleType: string; sectionId: string; severity: string; findingId?: string; basis?: string; evidence?: string; status?: string; layer?: string; chapterId?: string }): ExplainabilityEvent {
  return {
    correlationId: o.sectionId + '/' + o.ruleType, eventType: 'QA_RULE_OUTCOME', runId: 'r1',
    status: o.status ?? (o.severity === 'warning' || o.severity === 'hint' ? 'warning' : 'failed'),
    level: 'display', basis: o.basis ?? (o.ruleType + ' ' + o.sectionId + '：失败依据'),
    createdAt: '2026-10-09 10:00:00',
    evidence: o.evidence,
    artifact: JSON.stringify({
      chapterId: o.chapterId ?? 'ch1', sectionId: o.sectionId, ruleType: o.ruleType, severity: o.severity,
      ...(o.findingId ? { findingId: o.findingId } : {}),
      ...(o.layer ? { layer: o.layer } : {}),
    }),
  } as ExplainabilityEvent;
}

function gateEvent(rules: RuleOutcomeEntry[], type = 'QA_REPORT_GATE'): ExplainabilityEvent {
  return {
    correlationId: 'c1', eventType: type, runId: 'r1', status: 'failed', level: 'display',
    basis: '报告级检查', createdAt: '2026-10-09 10:00:30',
    artifact: JSON.stringify({ basis: '报告级质检', rules }),
  } as ExplainabilityEvent;
}

test('⑦ parseOutcomeArtifact：钻取单对象解析；gate rules[]/非 JSON/空 → null', () => {
  const a = parseOutcomeArtifact('{"chapterId":"ch4","sectionId":"9.1.2","ruleType":"enum_check","severity":"fatal"}');
  assert.equal(a?.ruleType, 'enum_check');
  assert.equal(a?.findingId, undefined, 'EDD 4 键 artifact 无 findingId');
  assert.equal(parseOutcomeArtifact(gateArtifact([rule({ type: 'x', passed: true })])), null, 'gate artifact（含 rules[]）不是钻取对象');
  assert.equal(parseOutcomeArtifact('not-json'), null);
  assert.equal(parseOutcomeArtifact(undefined), null);
  const g = parseOutcomeArtifact('{"chapterId":"ch1","sectionId":"9.4","ruleType":"narrative_conflict","severity":"fatal","findingId":"F-0000000d0001"}');
  assert.equal(g?.findingId, 'F-0000000d0001', 'generic 链 5 键含 findingId');
  const l = parseOutcomeArtifact('{"chapterId":"ch2","sectionId":"report","ruleType":"cross_chapter_number","severity":"fatal","layer":"report_level"}');
  assert.equal(l?.layer, 'report_level', 'layer=三层归属键（QaCatalog.layerOf 后端单源）');
});

test('⑧ outcomeAnchors：findingId ∪ ruleType|section 双锚（EDD 4 键 artifact 跨链补全）', () => {
  const events = [
    outcomeEvent({ ruleType: 'cross_chapter_number', sectionId: 'report', severity: 'fatal', findingId: 'F-0000000d0001' }),
    outcomeEvent({ ruleType: 'enum_check', sectionId: '4.8', severity: 'fatal' }),
  ];
  const s = outcomeAnchors(events);
  assert.ok(s.has('F-0000000d0001'), 'findingId 锚（generic 链）');
  assert.ok(s.has('cross_chapter_number|report'), '结构锚');
  assert.ok(s.has('enum_check|4.8'), 'EDD 无 findingId 走结构锚');
  assert.equal(s.size, 3);
  assert.equal(outcomeAnchors([gateEvent([])]).size, 0, '非钻取事件不产锚');
});

test('⑨ rulesByFindingId：gate 行双键索引；dedupeAgainstOutcomes：命中行跳过/⊘ dismissed 保留', () => {
  const fatalRow = rule({ type: 'cross_chapter_number', section: 'report', sectionTitle: '报告级', passed: false, desc: 'ch2 20.83% vs ch8 45.60%', severity: 'fatal', findingId: 'F-0000000d0001', category: 'numeric_consistency' });
  const events = [
    gateEvent([
      fatalRow,
      rule({ type: 'global_consistency', section: 'report', passed: false, desc: '叙述不一致', severity: 'warning', findingId: 'F-aaaabbbbcccc', category: 'semantic_consistency' }),
      rule({ type: 'duplicate_paragraph', section: 'report', passed: true, desc: '章间无重复', category: 'semantic_consistency' }),
      rule({ type: 'source_traceable', section: 'ch1', skipped: true, skipReason: '未执行', category: 'traceability' }),
      rule({ type: 'not_contradict', section: 'ch2', passed: false, dismissed: true, findingId: 'F-ddddeeeeffff', category: 'semantic_consistency' }),
    ]),
  ];
  const byId = rulesByFindingId(events);
  assert.equal(byId.get('F-0000000d0001')?.category, 'numeric_consistency', 'findingId 键命中');
  assert.equal(byId.get('enum_check|4.8')?.type ?? byId.get('cross_chapter_number|report')?.type, 'cross_chapter_number', '结构键命中');
  // 无 findingId 的 gate 行也进结构索引（EDD 链）
  const eddEvents = [gateEvent([rule({ type: 'enum_check', section: '4.8', passed: false, desc: 'x', severity: 'fatal', category: 'business_rule' })], 'QA_CHAPTER_GATE')];
  assert.equal(rulesByFindingId(eddEvents).get('enum_check|4.8')?.desc, 'x');

  const anchors = outcomeAnchors([
    outcomeEvent({ ruleType: 'cross_chapter_number', sectionId: 'report', severity: 'fatal', findingId: 'F-0000000d0001' }),
    outcomeEvent({ ruleType: 'global_consistency', sectionId: 'report', severity: 'warning', findingId: 'F-aaaabbbbcccc' }),
  ]);
  const deduped = dedupeAgainstOutcomes(parseRules(events[0].artifact) ?? [], anchors);
  assert.deepEqual(deduped.map((r) => r.type), ['duplicate_paragraph', 'source_traceable', 'not_contradict'],
    '命中 outcome 的两行跳过（规则判定层唯一）；通过/⊘/dismissed 保留');
  assert.equal(deduped.find((r) => r.type === 'not_contradict')?.dismissed, true);
});

test('⑩ outcomeRows：gate 行反查小签/建议；无索引 legacy 退化 basis/evidence', () => {
  const gate = gateEvent([
    rule({ type: 'cross_chapter_number', section: 'report', sectionTitle: '报告级', passed: false, desc: 'ch2 20.83% vs ch8 45.60%', severity: 'fatal', findingId: 'F-0000000d0001', category: 'numeric_consistency', suggestion: '对齐两章口径' }),
  ]);
  const byId = rulesByFindingId([gate]);
  const rows = outcomeRows([
    gate,
    outcomeEvent({ ruleType: 'cross_chapter_number', sectionId: 'report', severity: 'fatal', findingId: 'F-0000000d0001', evidence: '数字冲突依据', basis: 'cross_chapter_number 报告级：ch2 20.83% vs ch8 45.60%' }),
    outcomeEvent({ ruleType: 'legacy_drill', sectionId: 'ch9', severity: 'fatal', basis: '旧版钻取', evidence: '旧版依据' }),
  ], byId);
  assert.equal(rows.length, 2, 'gate 事件不进规则判定行');
  const [rich, legacy] = rows;
  assert.equal(rich.title, '报告级', '标题=gate sectionTitle 结构化反查（镜像 RuleRow 双段式，防 basis 复合串行内自我复述）');
  assert.equal(rich.typeLabel, 'cross_chapter_number', '规则名次级标注');
  assert.equal(rich.category, 'numeric_consistency', '小签 category 从 gate 行反查');
  assert.equal(rich.findingId, 'F-0000000d0001');
  assert.ok(rich.desc.includes('数字冲突依据') && rich.desc.includes('（建议：对齐两章口径）'), 'desc=事件 evidence + gate 建议');
  assert.equal(rich.status, 'failed');
  assert.equal(legacy.category, undefined, '无索引行无小签');
  assert.equal(legacy.desc, '旧版依据', 'legacy desc 退 evidence');
  assert.equal(legacy.title, '旧版钻取', 'legacy title 退 basis');
  assert.equal(legacy.typeLabel, 'legacy_drill', 'legacy 规则名退 artifact.ruleType');
});

test('⑪ categoryLabel：目录中文名注入/缺省键原文/无分类空串', () => {
  assert.equal(categoryLabel('numeric_consistency', CATALOG), '数字一致性');
  assert.equal(categoryLabel('unknown_key', CATALOG), 'unknown_key', '缺省键原文');
  assert.equal(categoryLabel(undefined, CATALOG), '', '无分类不渲染小签');
});

test('⑫ outcomeRows 归层：artifact.layer 单源 → layerByRuleType 反查 → 章级兜底（镜像后端 layerOf）', () => {
  const rows = outcomeRows([
    outcomeEvent({ ruleType: 'cross_chapter_number', sectionId: 'report', severity: 'fatal', findingId: 'F-1', layer: 'report_level' }),
    // D1 挪层后镜像端点 layerByRuleType：global_consistency 归报告级（层=范围×对照锚点）
    outcomeEvent({ ruleType: 'global_consistency', sectionId: 'report', severity: 'warning' }),
    // 语义层=通读审查独撑（holistic_review 反查 semantic_judge）
    outcomeEvent({ ruleType: 'holistic_review', sectionId: 'report', severity: 'warning' }),
    outcomeEvent({ ruleType: 'metric_loser_value', sectionId: 'ch2', severity: 'warning' }),
    outcomeEvent({ ruleType: 'scene_custom_layer_rule', sectionId: 'ch3', severity: 'fatal' }),
  ], new Map(), {
    cross_chapter_number: 'report_level',
    global_consistency: 'report_level',
    holistic_review: 'semantic_judge',
    metric_loser_value: 'report_level',
  });
  assert.equal(rows[0].layer, 'report_level', 'artifact.layer 后端单源优先');
  assert.equal(rows[1].layer, 'report_level', 'legacy 无 layer → 目录 layerByRuleType 反查（D1 挪层后 global_consistency 归报告级）');
  assert.equal(rows[2].layer, 'semantic_judge', '通读审查独撑语义通读层（反查）');
  assert.equal(rows[3].layer, 'report_level', '非目录复核类型（取材败值复核）→ 端点全量映射归报告级');
  assert.equal(rows[4].layer, 'chapter_level', '未知 ruleType 兜底章级（镜像后端 layerOf 未知口径）');
  // 无目录（可解释性卡/拉取失败）：artifact.layer 仍生效，其余兜底章级
  const bare = outcomeRows([
    outcomeEvent({ ruleType: 'cross_chapter_number', sectionId: 'report', severity: 'fatal', layer: 'report_level' }),
    outcomeEvent({ ruleType: 'global_consistency', sectionId: 'report', severity: 'warning' }),
  ], new Map());
  assert.equal(bare[0].layer, 'report_level', 'artifact.layer 不依赖目录');
  assert.equal(bare[1].layer, 'chapter_level', '无目录且无 layer 兜底章级');
});

test('⑬ partitionQaBatches 回执孤批归位：仅回执的 runId 组并入前序真质检批（不顶「质检N」头衔）；无前序真批保留独立', () => {
  const ev = (o: { eventType: string; runId?: string; createdAt: string; basis: string; artifact?: string }): ExplainabilityEvent =>
    o as ExplainabilityEvent;
  // live 2026-10-09 真实形态：09:21 手动质检（r1：章门+报告门+钻取）→ 09:28 一键修正回执自带新 runId r2
  const events = [
    ev({ eventType: 'QA_CHAPTER_GATE', runId: 'r1', createdAt: '2026-10-09 09:21:38', basis: 'ch1 通过', artifact: gateArtifact([rule({ type: 'completeness_check', passed: true })]) }),
    ev({ eventType: 'QA_REPORT_GATE', runId: 'r1', createdAt: '2026-10-09 09:21:39', basis: '报告级检查', artifact: gateArtifact([rule({ type: 'global_consistency', passed: true })]) }),
    ev({ eventType: 'QA_RULE_OUTCOME', runId: 'r1', createdAt: '2026-10-09 09:21:40', basis: '钻取行', artifact: JSON.stringify({ ruleType: 'global_consistency', severity: 'warning' }) }),
    ev({ eventType: 'QA_OPTIMIZE', runId: 'r2', createdAt: '2026-10-09 09:28:39', basis: '执行 1 项修正，复检收敛' }),
  ];
  const { batches, visibleCount } = partitionQaBatches(events, QA_EVENT_TYPES);
  assert.equal(visibleCount, 4);
  assert.equal(batches.length, 1, '回执孤批归位后仅 1 批（不再出现「内容很少的质检2」）');
  assert.equal(batches[0].seq, 1);
  assert.equal(batches[0].count, 4, '回执并入真质检批计数');
  assert.equal(batches[0].time, '2026-10-09 09:21:38', '批时间=真质检最早事件（append 保序）');
  const receiptGroup = batches[0].groups.find((g) => g.type === 'QA_OPTIMIZE');
  assert.ok(receiptGroup && receiptGroup.items.length === 1, '回执在其所属质检卡内平铺');
  // 两次真质检 + 其间为前一次质检的回执孤组 → 各归各位：seq 只数真批，回执归前序批
  const two = partitionQaBatches([
    ev({ eventType: 'QA_CHAPTER_GATE', runId: 'r1', createdAt: '2026-10-09 09:00:00', basis: '质检A', artifact: gateArtifact([rule({ type: 'completeness_check', passed: true })]) }),
    ev({ eventType: 'QA_OPTIMIZE', runId: 'r9', createdAt: '2026-10-09 09:10:00', basis: 'A 的修正回执' }),
    ev({ eventType: 'QA_CHAPTER_GATE', runId: 'r3', createdAt: '2026-10-09 09:20:00', basis: '质检B', artifact: gateArtifact([rule({ type: 'completeness_check', passed: true })]) }),
    ev({ eventType: 'QA_OPTIMIZE', runId: 'r8', createdAt: '2026-10-09 09:30:00', basis: 'B 的修正回执' }),
  ], QA_EVENT_TYPES);
  assert.equal(two.batches.length, 2, '两次真质检两批');
  assert.equal(two.batches[1].seq, 1, '倒序渲染：旧批在后');
  assert.ok(two.batches[1].groups.some((g) => g.type === 'QA_OPTIMIZE'), 'A 的回执归 A 批');
  assert.ok(two.batches[0].groups.some((g) => g.type === 'QA_OPTIMIZE'), 'B 的回执归 B 批');
  // 无前序真质检批的回执孤组（legacy 边缘）保留独立
  const solo = partitionQaBatches([ev({ eventType: 'QA_OPTIMIZE', runId: 'r2', createdAt: '2026-10-09 09:28:39', basis: '孤立回执' })], QA_EVENT_TYPES);
  assert.equal(solo.batches.length, 1);
  assert.equal(solo.batches[0].seq, 1);
});

test('⑭ chapterId 章锚投影（P1 📍 定位数据源）+ findingActionMessage 行内操作话术（跨栈契约）', () => {
  // artifact.chapterId → OutcomeRow.chapterId：与 ReportPanel 章锚同命名空间（chapter_chN），
  // 行级 📍 按钮据此跳正文所在章；legacy 无章锚行不猜（按钮不渲染）
  const legacyNoAnchor = {
    correlationId: 'ch9/legacy_drill', eventType: 'QA_RULE_OUTCOME', runId: 'r1', status: 'failed',
    level: 'display', basis: '旧版钻取', createdAt: '2026-10-09 10:00:00',
    artifact: JSON.stringify({ ruleType: 'legacy_drill', sectionId: 'ch9', severity: 'fatal' }),
  } as ExplainabilityEvent;
  const rows = outcomeRows([
    outcomeEvent({ ruleType: 'enum_check', sectionId: '4.8', severity: 'fatal', findingId: 'F-0000000d0001', chapterId: 'chapter_ch2' }),
    legacyNoAnchor,
  ], new Map());
  assert.equal(rows[0].chapterId, 'chapter_ch2', 'generic 链 5 键 artifact.chapterId 投影到行');
  assert.equal(rows[1].chapterId, undefined, 'legacy 无章锚行 chapterId=undefined（📍 不渲染）');
  // 话术必须 F-id 形态：面板行序 ≠ 优化清单序，「第n项」跨栈错位=静默改错章；F-id 在
  // resolveRefs 非序号形态直接透传。fix 命中 LeadDeepAgentRunner 确定性路由（F- 形态扩展，
  // LeadDeepAgentRunnerOptimizeRouteTest 词法锁）；dismiss 走既有 LLM 语义路由（与聊天动线忽略按钮同通道）
  assert.equal(findingActionMessage('fix', 'F-0000000d0001'), '一键修正 F-0000000d0001');
  assert.equal(findingActionMessage('dismiss', 'F-0000000d0001'), '忽略 F-0000000d0001');
});
