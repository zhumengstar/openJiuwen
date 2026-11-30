import './jsdomSetup';
import test from 'node:test';
import assert from 'node:assert/strict';
import { render, waitFor, act, cleanup, fireEvent, screen } from '@testing-library/react';
import React from 'react';
import QaCard from '@/components/writingKit/QaCard';
import { __setRequestGet } from '@/services/request';
import type { Thread } from '@/types';

/**
 * 质检页签组件层测试（jsdom 真挂载 + request mock）——
 * spec：doc/plans/质检透明化与免输入操作-spec-2026-10-08.md PR-B B2 +
 * 三层定名对齐（2026-10-09 FRC 对外定名；2026-10-12 层名统一：第三层「语义研判」→「语义通读」）。
 *
 * 锁四件事：
 *   ① 目录拉取成功 → 顶部入口渲染「本场景支撑 N 项检查 · X 类 · 生成期自动 Y 项」
 *      （N=全部层 items 之和，Y=write_rail 层条数——后端 QaCatalogController 单源下发，
 *      前端零硬编码层表/分类表）；
 *   ② 目录拉取失败/旧版后端 → 入口不渲染（loaded=false 降级，页签回退原视图）。
 *   ③ 批次卡三层分节（章级 N 章·M 项 / 报告级 X 项 / 语义通读 J 项，层节默认收起、
 *      点标题行展开）：钻取行按 layer 归层（artifact.layer 单源 → layerByRuleType 反查 →
 *      章级兜底三条路径各一行覆盖）；报告级 gate 事件（总门）并入报告级节；同一 finding
 *      唯一呈现；⊘ 行保留。
 *   ④ 目录入口点击 → antd Modal 全目录按层分组：层名/副标题/层内计数/检查项中文名/
 *      一句话说明/六分类小签逐项可见（Modal portal 渲染在 document.body，须 screen
 *      全局断言）。
 *   ⑤ 回执孤批归位（live「质检2 内容很少」根修）：一键修正回执自带新 runId → 归位到
 *      前序真质检批平铺，不顶「质检2」头衔；+ 语义通读层零问题占位「N 项检查全部通过」
 *      （语义检查全过无钻取行时第三层不凭空消失——三层永远可见）。
 *   ⑥ 语义层有已忽略项（dismissed gate 行、后端不发钻取事件）→ 占位行如实计数并指向
 *      报告级总门展开清单（不谎报「全部通过」）。
 *   ⑦ P1 行内操作：行 ⚡修正/🙈忽略/📍定位按钮与回调；无 findingId 行只给 📍；门控=无回调
 *      无按钮；生成清单顶按钮；连点闩。
 *   ⑧ 行级机制小签（Phase A D2/T5）：仅 LLM 研判行显示「LLM 研判」（确定性不标——OQ-2
 *      拍板降噪）；目录 Modal 条目小签同口径；目录缺席（旧版后端）不渲染。
 *      fixture 已按 D1 挪层重排：global_consistency 归报告级、语义层=通读审查独撑。
 * 运行：npm run test:qa-ui（esbuild bundle → node --test）
 */
test.afterEach(() => {
  cleanup();
  __setRequestGet(null);
});

const CATALOG_PAYLOAD = {
  agentId: 'report_x',
  layers: [
    {
      key: 'chapter_level', name: '章级', subtitle: '第一层·章级质检',
      items: [
        { ruleType: 'completeness_check', name: '章节完整性', desc: '每章正文齐全且字数达标', category: 'structure_completeness', categoryName: '结构完整性', mechanism: 'deterministic' },
        { ruleType: 'enum_check', name: '枚举校验', desc: '取值须在声明选项内', category: 'business_rule', categoryName: '业务专项规则', mechanism: 'deterministic' },
      ],
    },
    {
      key: 'report_level', name: '报告级', subtitle: '第二层·报告级质检',
      items: [
        { ruleType: 'cross_chapter_number', name: '跨章数字对账', desc: '同指标跨章数值一致', category: 'numeric_consistency', categoryName: '数字一致性', mechanism: 'deterministic' },
        // D1 挪层：global_consistency 语义层→报告级（层=范围×对照锚点，机制另轴=LLM）
        { ruleType: 'global_consistency', name: '栏位叙述一致性', desc: '叙述段与栏位值语义一致', category: 'semantic_consistency', categoryName: '语义一致性', mechanism: 'llm_judge' },
      ],
    },
    {
      key: 'semantic_judge', name: '语义通读', subtitle: '第三层·语义通读',
      items: [
        { ruleType: 'holistic_review', name: '通读审查', desc: '全篇通读开放审查', category: 'semantic_consistency', categoryName: '语义一致性', mechanism: 'llm_judge' },
      ],
    },
    {
      key: 'write_rail', name: '生成期自动', subtitle: '写回时自动检查，不属质检批次',
      items: [
        { ruleType: 'rail_too_short', name: '正文过短', desc: '写回时正文过短', category: 'structure_completeness', categoryName: '结构完整性', mechanism: 'deterministic' },
      ],
    },
  ],
  categories: [
    { key: 'structure_completeness', name: '结构完整性' },
    { key: 'numeric_consistency', name: '数字一致性' },
    { key: 'semantic_consistency', name: '语义一致性' },
    { key: 'business_rule', name: '业务专项规则' },
  ],
  layerByRuleType: {
    completeness_check: 'chapter_level', enum_check: 'chapter_level',
    cross_chapter_number: 'report_level', global_consistency: 'report_level',
    holistic_review: 'semantic_judge', rail_too_short: 'write_rail',
    metric_loser_value: 'report_level',
  },
  mechanismByRuleType: {
    completeness_check: 'deterministic', enum_check: 'deterministic',
    cross_chapter_number: 'deterministic', global_consistency: 'llm_judge',
    holistic_review: 'llm_judge', rail_too_short: 'deterministic',
    metric_loser_value: 'deterministic',
  },
  mechanismNames: { deterministic: '确定性', llm_judge: 'LLM 研判' },
  layerIntents: {
    chapter_level: '对照章节 skill 要求逐章反查',
    report_level: '通篇对应性与一致性（数据/叙述/来源/矛盾）',
    semantic_judge: '模型通读·通用惯例与开放发现',
    write_rail: '写回时自动检查',
  },
};

const THREAD: Thread = { id: 't_qa_entry', agent_type: 'demo_agent_001', ticket_no: 'X', title: '' } as Thread;

/** 全六类目录（层视图主分组；批次夹具覆盖六类中 4 类 + write_rail 占位——「覆盖4类」徽标锚；
 *  Phase A D1 挪层后形态：global_consistency 归报告级（带 LLM 机制）、语义层=通读审查独撑）。 */
const FULL_CATALOG = {
  agentId: 'report_x',
  layers: [
    {
      key: 'chapter_level', name: '章级', subtitle: '第一层·章级质检',
      items: [
        { ruleType: 'completeness_check', name: '章节完整性', desc: '每章正文齐全', category: 'structure_completeness', categoryName: '结构完整性', mechanism: 'deterministic' },
        { ruleType: 'source_traceable', name: '引用可溯性', desc: '引用链接逐条溯源', category: 'traceability', categoryName: '来源可溯', mechanism: 'deterministic' },
        { ruleType: 'enum_check', name: '枚举校验', desc: '取值须在声明选项内', category: 'business_rule', categoryName: '业务专项规则', mechanism: 'deterministic' },
      ],
    },
    {
      key: 'report_level', name: '报告级', subtitle: '第二层·报告级质检',
      items: [
        { ruleType: 'cross_chapter_number', name: '跨章数字对账', desc: '同指标跨章数值一致', category: 'numeric_consistency', categoryName: '数字一致性', mechanism: 'deterministic' },
        { ruleType: 'body_source_reconcile', name: '正文与台账对账', desc: '正文字段值与台账数据一致', category: 'numeric_consistency', categoryName: '数字一致性', mechanism: 'deterministic' },
        // D1 挪层四项之一：全局一致性语义检查——层归报告级、机制仍是 LLM（两轴正交活例证）
        { ruleType: 'global_consistency', name: '栏位叙述一致性', desc: '叙述段与栏位值语义一致', category: 'semantic_consistency', categoryName: '语义一致性', mechanism: 'llm_judge' },
      ],
    },
    {
      key: 'semantic_judge', name: '语义通读', subtitle: '第三层·语义通读',
      items: [
        { ruleType: 'holistic_review', name: '通读审查', desc: '全篇通读开放审查：术语称谓统一', category: 'semantic_consistency', categoryName: '语义一致性', mechanism: 'llm_judge' },
      ],
    },
    {
      key: 'write_rail', name: '生成期自动', subtitle: '写回时自动检查，不属质检批次',
      items: [
        { ruleType: 'rail_placeholder_residue', name: '占位残留（写回）', desc: '写回时命中占位符', category: 'placeholder_compliance', categoryName: '占位合规', mechanism: 'deterministic' },
      ],
    },
  ],
  categories: [
    { key: 'structure_completeness', name: '结构完整性' },
    { key: 'placeholder_compliance', name: '占位合规' },
    { key: 'traceability', name: '来源可溯' },
    { key: 'numeric_consistency', name: '数字一致性' },
    { key: 'semantic_consistency', name: '语义一致性' },
    { key: 'business_rule', name: '业务专项规则' },
  ],
  layerByRuleType: {
    completeness_check: 'chapter_level', source_traceable: 'chapter_level', enum_check: 'chapter_level',
    cross_chapter_number: 'report_level', body_source_reconcile: 'report_level',
    // D1 挪层四项全录（镜像端点 layerByRuleType 全量映射）
    global_consistency: 'report_level', cross_chapter_contradiction: 'report_level',
    consistency_note_required: 'report_level', topic_source_consistency: 'report_level',
    holistic_review: 'semantic_judge',
    rail_placeholder_residue: 'write_rail',
    metric_loser_value: 'report_level',
  },
  mechanismByRuleType: {
    completeness_check: 'deterministic', source_traceable: 'deterministic', enum_check: 'deterministic',
    cross_chapter_number: 'deterministic', body_source_reconcile: 'deterministic',
    global_consistency: 'llm_judge', cross_chapter_contradiction: 'llm_judge',
    consistency_note_required: 'llm_judge', holistic_review: 'llm_judge',
    topic_source_consistency: 'deterministic',
    rail_placeholder_residue: 'deterministic', metric_loser_value: 'deterministic',
  },
  mechanismNames: { deterministic: '确定性', llm_judge: 'LLM 研判' },
};

test('① 目录就绪 → 入口渲染 N 项检查·X 类·生成期自动 Y 项（N=层 items 之和，Y=write_rail 层条数）', async () => {
  __setRequestGet(async (url: string) => {
    if (url.startsWith('/api/qa-catalog')) return { data: CATALOG_PAYLOAD };
    if (url.startsWith('/api/event-log/')) return { data: { enabled: true, total: 0, counts: {}, events: [] } };
    throw new Error('unexpected url: ' + url);
  });
  const { container } = render(<QaCard thread={THREAD} />);
  await waitFor(() =>
    assert.ok(container.textContent?.includes('本场景支撑 6 项检查 · 4 类 · 生成期自动 1 项'),
      '入口文案应含目录聚合数（挪层后 2+2+1+1=6），实际：' + container.textContent));
});

test('② 目录拉取失败 → 入口不渲染（降级为原视图）', async () => {
  // 真实失败路径=getOrFallback 吞错回落空对象（404/网络异常同归宿）→ layers 空 → loaded=false
  __setRequestGet(async (url: string) => {
    if (url.startsWith('/api/event-log/')) return { data: { enabled: true, total: 0, counts: {}, events: [] } };
    return { data: {} };
  });
  const { container } = render(<QaCard thread={THREAD} />);
  await act(async () => { await new Promise((r) => setTimeout(r, 50)); });
  assert.ok(!container.textContent?.includes('本场景支撑'), '目录失败不得渲染入口');
});

/** 单批事件（同 runId，三层分节 2026-10-09 二轮拍板）：章级 gate（含 ⊘ 显式行）+ 报告级
 * gate（总门，fatal/warning/通过各一）+ 4 条 QA_RULE_OUTCOME 钻取（归层三路径各覆盖：
 * artifact.layer 单源 / layerByRuleType 反查 / 未知兜底章级）+ 1 条 QA_OPTIMIZE 回执（平铺层）。 */
function batchEvents() {
  return [
    {
      correlationId: 'c1', eventType: 'QA_CHAPTER_GATE', runId: 'r1', status: 'passed', level: 'display',
      basis: 'ch1 检查 4 项（通过 2 · ⊘ 未适用 2）', createdAt: '2026-10-08 15:02:00',
      artifact: JSON.stringify({
        basis: '章级质检', checksRun: 4,
        rules: [
          { type: 'completeness_check', section: 'ch1', sectionTitle: '第二章 营收分析', passed: true, desc: '每章正文齐全', category: 'structure_completeness' },
          { type: 'source_traceable', section: 'ch1', sectionTitle: '第二章 营收分析', skipped: true, skipReason: '未执行（本会话无 web 溯源记录，不判引用可溯性）', category: 'traceability' },
        ],
      }),
    },
    {
      correlationId: 'c2', eventType: 'QA_REPORT_GATE', runId: 'r1', status: 'failed', level: 'display',
      basis: '报告级检查', createdAt: '2026-10-08 15:02:30',
      artifact: JSON.stringify({
        basis: '报告级质检',
        rules: [
          { type: 'cross_chapter_number', section: 'report', sectionTitle: '报告级', passed: false, desc: 'ch2 20.83% vs ch8 45.60%', severity: 'fatal', findingId: 'F-0000000d0001', category: 'numeric_consistency', suggestion: '对齐两章口径' },
          { type: 'global_consistency', section: 'report', sectionTitle: '报告级', passed: false, desc: '叙述与栏位不一致', severity: 'warning', category: 'semantic_consistency' },
          { type: 'duplicate_paragraph', section: 'report', sectionTitle: '报告级', passed: true, desc: '章间无重复', category: 'semantic_consistency' },
        ],
      }),
    },
    {
      // 归层路径①：artifact.layer 后端单源（新后端钻取事件 additive 键）
      correlationId: 'c3', eventType: 'QA_RULE_OUTCOME', runId: 'r1', status: 'failed', level: 'display',
      basis: 'cross_chapter_number 报告级：ch2 20.83% vs ch8 45.60%', evidence: 'ch2 20.83% vs ch8 45.60%',
      createdAt: '2026-10-08 15:02:40',
      artifact: JSON.stringify({ chapterId: 'ch2', sectionId: 'report', ruleType: 'cross_chapter_number', severity: 'fatal', findingId: 'F-0000000d0001', layer: 'report_level' }),
    },
    {
      // 归层路径②（D1 挪层后）：legacy 无 layer → layerByRuleType 反查——global_consistency
      // 挪层归报告级（层=范围×对照锚点）；机制另轴=llm_judge → 行带「LLM 研判」小签
      correlationId: 'c4', eventType: 'QA_RULE_OUTCOME', runId: 'r1', status: 'warning', level: 'display',
      basis: 'global_consistency 报告级：叙述与栏位不一致', evidence: '叙述与栏位不一致',
      createdAt: '2026-10-08 15:02:45',
      artifact: JSON.stringify({ chapterId: 'ch2', sectionId: 'report', ruleType: 'global_consistency', severity: 'warning' }),
    },
    {
      // 语义通读层独撑行（D1 挪层后语义层=通读审查）：legacy 无 layer → 反查 semantic_judge
      correlationId: 'c8', eventType: 'QA_RULE_OUTCOME', runId: 'r1', status: 'warning', level: 'display',
      basis: 'holistic_review 语义通读：前文称借款人后文称客户', evidence: '称谓不统一',
      createdAt: '2026-10-08 15:02:47',
      artifact: JSON.stringify({ chapterId: 'ch3', sectionId: 'report', ruleType: 'holistic_review', severity: 'warning' }),
    },
    {
      // 归层路径②（非目录复核类型）：取材败值复核无 layer 无目录条目 → 端点 layerByRuleType 全量映射归报告级
      correlationId: 'c6', eventType: 'QA_RULE_OUTCOME', runId: 'r1', status: 'warning', level: 'display',
      basis: 'metric_loser_value 报告级：2023 营收取材败值复核', evidence: '胜值 387.60 万元（来源：第四章 表4-2）',
      createdAt: '2026-10-08 15:02:50',
      artifact: JSON.stringify({ chapterId: 'ch2', sectionId: 'ch2', ruleType: 'metric_loser_value', severity: 'warning' }),
    },
    {
      // 归层路径③：未知 ruleType 无 layer → 兜底章级（镜像后端 layerOf 未知口径）
      correlationId: 'c7', eventType: 'QA_RULE_OUTCOME', runId: 'r1', status: 'failed', level: 'display',
      basis: 'scene_custom_layer_rule ch3：场景自定义规则失败', evidence: '场景规则依据',
      createdAt: '2026-10-08 15:02:55',
      artifact: JSON.stringify({ chapterId: 'ch3', sectionId: 'ch3', ruleType: 'scene_custom_layer_rule', severity: 'fatal' }),
    },
    {
      correlationId: 'c5', eventType: 'QA_OPTIMIZE', runId: 'r1', status: 'passed', level: 'display',
      basis: '优化完成：第1项 数字精修 已写回', createdAt: '2026-10-08 15:03:00',
      artifact: JSON.stringify({ kind: 'NARRATIVE', accepted: ['F-0000000d0001'] }),
    },
  ];
}

test('③ 批次卡三层分节（FRC 对外定名）：层节默认收起点开；章级 1 章·1 项/报告级 3 项/语义通读 1 项（D1 挪层后）；归层三路径；总门并入报告级；问题唯一呈现；⊘ 行保留；机制小签仅 LLM 行', async () => {
  __setRequestGet(async (url: string) => {
    if (url.startsWith('/api/qa-catalog')) return { data: FULL_CATALOG };
    if (url.startsWith('/api/event-log/')) {
      return { data: { enabled: true, total: 7, counts: {}, events: batchEvents() } };
    }
    throw new Error('unexpected url: ' + url);
  });
  const { container } = render(<QaCard thread={THREAD} />);
  await waitFor(() => assert.ok(container.textContent?.includes('质检1'), '批次卡应渲染'));
  // 头部四态徽标按全量 gate rules[] 计算（钻取/回执事件不参与）：✓2 ⚠1 ✗1 ⊘1 · 覆盖4类
  assert.ok(container.textContent?.includes('✓2'), '✓ 计数：' + container.textContent?.slice(0, 300));
  assert.ok(container.textContent?.includes('⚠1'), '⚠ 计数');
  assert.ok(container.textContent?.includes('✗1'), '✗ 计数');
  assert.ok(container.textContent?.includes('⊘1'), '⊘ 计数');
  assert.ok(container.textContent?.includes('覆盖4类'), '覆盖分类数（structure/traceability/numeric/semantic）');
  // 三层分节标题可见（层骨架：层名+计数与该层行数同源；层名走目录 layerNames 单源）
  assert.ok(container.textContent?.includes('章级 1 章 · 1 项'), '章级层标题（1 章覆盖 + 1 条章级钻取行兜底路径③）');
  assert.ok(container.textContent?.includes('报告级 3 项'), '报告级层标题（cross_chapter_number 路径① + global_consistency 路径②挪层 + metric_loser_value 路径②）');
  assert.ok(container.textContent?.includes('语义通读 1 项'), '语义通读层标题（holistic_review 通读审查独撑）');
  assert.ok(!container.textContent?.includes('规则判定 '), '旧「规则判定」平铺节退场（行按层归桶）');
  // 层节默认收起：展开批次卡先只看层骨架，层内行一律不可见
  assert.ok(!container.textContent?.includes('报告级检查'), '默认收起：报告级总门行不可见');
  assert.ok(!container.textContent?.includes('ch2 20.83%'), '默认收起：报告级钻取行不可见');
  assert.ok(!container.textContent?.includes('场景规则依据'), '默认收起：章级钻取行不可见');
  // QA_OPTIMIZE 回执平铺下方（不进三层、不随层节折叠）
  assert.ok(container.textContent?.includes('优化完成：第1项 数字精修 已写回'), '优化回执平铺可见');
  // 点层标题行展开：章级（gate 行 + 未知规则兜底行）
  fireEvent.click(screen.getByTestId('layer-chapter'));
  await act(async () => { await new Promise((r) => setTimeout(r, 20)); });
  assert.ok(container.textContent?.includes('ch1 检查 4 项（通过 2 · ⊘ 未适用 2）'), '章级 gate 行展开后可见');
  assert.ok(container.textContent?.includes('场景规则依据'), '未知 ruleType 行兜底章级（路径③）');
  // 点层标题行展开：报告级（钻取行 + 总门殿后）
  fireEvent.click(screen.getByTestId('layer-report'));
  await act(async () => { await new Promise((r) => setTimeout(r, 20)); });
  assert.ok(container.textContent?.includes('报告级检查'), '总门 gate 事件行并入报告级节');
  // 行级机制小签（Phase A D2）：报告级三行中仅 global_consistency（LLM 研判）带小签——
  // cross_chapter_number/metric_loser_value 确定性不标（OQ-2 降噪拍板）
  assert.equal(container.querySelectorAll('[data-testid="mechanism-tag"]').length, 1,
    '报告级层恰 1 个机制小签（LLM 行）：' + container.textContent?.slice(0, 300));
  assert.ok(container.textContent?.includes('LLM 研判'), '机制小签文本（mechanismNames 单源下发）');
  // 跨章问题文本只出现一次（其所属层唯一呈现；gate 展开清单按锚去重）
  const times = container.textContent?.split('ch2 20.83% vs ch8 45.60%').length ?? 0;
  assert.equal(times - 1, 1, '跨章数字冲突全文恰出现 1 次，实际 ' + (times - 1));
  // 行带分类小签（目录中文名从 gate 行反查）+ findingId 透出；规则名走次级标注
  assert.ok(container.textContent?.includes('数字一致性'), '小签：数字一致性');
  assert.ok(container.textContent?.includes('cross_chapter_number'), '规则名次级标注可见');
  assert.ok(container.textContent?.includes('F-0000000d0001'), 'findingId 透出（供「忽略 F-xxx」引用）');
  assert.ok(container.textContent?.includes('（建议：对齐两章口径）'), 'gate 行 suggestion 反查进 desc');
  // 归层路径②非目录类型：败值复核行在报告级节可见（basis 退化呈现）
  assert.ok(container.textContent?.includes('胜值 387.60 万元'), '败值复核行（layerByRuleType 全量映射）');
  // 点层标题行展开：语义通读（通读审查独撑；global_consistency 挪层后小签「语义一致性」
  // 随行落在报告级层，语义层行=holistic_review）
  fireEvent.click(screen.getByTestId('layer-semantic'));
  await act(async () => { await new Promise((r) => setTimeout(r, 20)); });
  assert.ok(container.textContent?.includes('称谓不统一'), '语义层通读审查行在位');
  assert.equal(container.querySelectorAll('[data-testid="mechanism-tag"]').length, 2,
    '报告级+语义层各 1 个机制小签（两条 LLM 行）');
  // ⊘ 行保留在章级 gate 展开清单内（后端不发钻取事件，去重不误删）：点击章级事件行展开
  fireEvent.click(screen.getByText('ch1 检查 4 项（通过 2 · ⊘ 未适用 2）'));
  await act(async () => { await new Promise((r) => setTimeout(r, 20)); });
  assert.ok(container.textContent?.includes('未执行（本会话无 web 溯源记录，不判引用可溯性）'), '章级展开后 ⊘ 显式行可见（skipReason）');
  assert.ok(container.textContent?.includes('每章正文齐全'), '章级展开后通过行保留');
});

test('④ 目录入口点击 → Modal 全目录按层分组：层名/副标题/层内计数/检查项名/说明/六分类小签/机制小签逐项可见', async () => {
  __setRequestGet(async (url: string) => {
    if (url.startsWith('/api/qa-catalog')) return { data: FULL_CATALOG };
    if (url.startsWith('/api/event-log/')) return { data: { enabled: true, total: 0, counts: {}, events: [] } };
    throw new Error('unexpected url: ' + url);
  });
  const { container } = render(<QaCard thread={THREAD} />);
  await waitFor(() =>
    assert.ok(container.textContent?.includes('本场景支撑 8 项检查 · 6 类 · 生成期自动 1 项'), '入口先就绪'));
  // 点击入口 → Modal（portal 渲染在 document.body，container 外）
  fireEvent.click(screen.getByText('本场景支撑 8 项检查 · 6 类 · 生成期自动 1 项'));
  await waitFor(() => assert.ok(screen.getByText('检查项目录'), 'Modal 标题应渲染'));
  // 四层名（FRC 对外定名，后端 LAYER_NAMES 单源下发）
  assert.ok(screen.getByText('章级'), '层名：章级');
  assert.ok(screen.getByText('报告级'), '层名：报告级');
  assert.ok(screen.getByText('语义通读'), '层名：语义通读');
  assert.ok(screen.getByText('生成期自动'), '层名：生成期自动');
  // 层副标题（第一/二/三层序 + 写回自动声明）
  assert.ok(screen.getByText('第一层·章级质检'), '副标题：第一层·章级质检');
  assert.ok(screen.getByText('第二层·报告级质检'), '副标题：第二层·报告级质检');
  assert.ok(screen.getByText('第三层·语义通读'), '副标题：第三层·语义通读');
  assert.ok(screen.getByText('写回时自动检查，不属质检批次'), '副标题：写回时自动检查，不属质检批次');
  // 层内计数行（章级 3 / 报告级 3（D1 挪层 +global_consistency）/ 语义通读与生成期各 1）
  assert.equal(screen.getAllByText('3 项').length, 2, '章级+报告级各 3 项（挪层后报告级 3）');
  assert.equal(screen.getAllByText('1 项').length, 2, '语义通读+生成期各 1 项');
  // 检查项中文名 + 一句话说明
  assert.ok(screen.getByText('跨章数字对账'), '检查项中文名');
  assert.ok(screen.getByText('同指标跨章数值一致'), '一句话说明');
  // 六分类小签（categoryName Tag；数字一致性两项=跨章数字对账+正文与台账对账）
  assert.equal(screen.getAllByText('数字一致性').length, 2, '六分类小签走 categoryName');
  assert.ok(screen.getByText('业务专项规则'), '小签：业务专项规则');
  // 机制小签（Phase A D2）：仅 LLM 研判条目带 Tag（global_consistency+holistic_review
  // 恰两条；确定性条目不标——OQ-2 降噪拍板）
  assert.equal(screen.getAllByText('LLM 研判').length, 2, '机制小签恰两条 LLM 条目（mechanismNames 单源）');
});

test('⑤ 回执孤批归位 + 语义通读层零问题占位：一键修正回执自带新 runId 不再顶「质检2」；语义检查全过无钻取行 → 「N 项检查全部通过」占位', async () => {
  __setRequestGet(async (url: string) => {
    if (url.startsWith('/api/qa-catalog')) return { data: FULL_CATALOG };
    if (url.startsWith('/api/event-log/')) {
      return { data: { enabled: true, total: 3, counts: {}, events: [
        {
          correlationId: 's1', eventType: 'QA_CHAPTER_GATE', runId: 'r9', status: 'passed', level: 'display',
          basis: 'ch1 检查 1 项全部通过', createdAt: '2026-10-09 09:21:38',
          artifact: JSON.stringify({ basis: '章级质检', rules: [
            { type: 'completeness_check', section: 'ch1', sectionTitle: '第二章 营收分析', passed: true, desc: '每章正文齐全', category: 'structure_completeness' },
          ]}),
        },
        {
          correlationId: 's2', eventType: 'QA_REPORT_GATE', runId: 'r9', status: 'passed', level: 'display',
          basis: '报告级检查', createdAt: '2026-10-09 09:21:39',
          artifact: JSON.stringify({ basis: '报告级质检', rules: [
            { type: 'cross_chapter_number', section: 'report', sectionTitle: '报告级', passed: true, desc: '章间一致', category: 'numeric_consistency' },
            { type: 'body_source_reconcile', section: 'report', sectionTitle: '报告级', passed: true, desc: '正文与工单一致', category: 'numeric_consistency' },
            // D1 挪层后语义层占位由通读审查独撑（global_consistency 已挪报告级）
            { type: 'holistic_review', section: 'report', sectionTitle: '报告级', passed: true, desc: '通读全篇一致', category: 'semantic_consistency' },
          ]}),
        },
        {
          // 一键修正回执自带新 runId（live 2026-10-09 真实形态：09:28 复检收敛）
          correlationId: 's3', eventType: 'QA_OPTIMIZE', runId: 'r10', status: 'passed', level: 'display',
          basis: '执行 1 项修正，复检收敛', createdAt: '2026-10-09 09:28:39',
          artifact: JSON.stringify({ kind: 'NARRATIVE', accepted: [] }),
        },
      ] } };
    }
    throw new Error('unexpected url: ' + url);
  });
  const { container } = render(<QaCard thread={THREAD} />);
  await waitFor(() => assert.ok(container.textContent?.includes('质检1'), '真质检批渲染'));
  // 回执孤批归位：不再出现「质检2」，回执行并入质检1卡内平铺
  assert.ok(!container.textContent?.includes('质检2'), '回执孤批不顶「质检2」头衔：' + container.textContent?.slice(0, 200));
  assert.ok(container.textContent?.includes('执行 1 项修正，复检收敛'), '回执行在其所属质检卡内平铺');
  // 语义通读层零问题占位（Fix B 后升级为可折叠层节，testId=layer-semantic）：
  // 语义检查（holistic_review 通读审查）跑了且全过、无钻取行 → 第三层恒显「N 项检查全部通过」
  assert.ok(container.textContent?.includes('语义通读 1 项检查全部通过'),
    '语义层占位行（三层永远可见）：' + container.textContent?.slice(0, 300));
  // 占位层节可点开（点开看判官 ✓ 行明细——2026-10-10 用户拍板「点开具体看详情」）
  assert.ok(screen.getByTestId('layer-semantic'), '语义层节恒显（可折叠层节形态）');
  fireEvent.click(screen.getByTestId('layer-semantic'));
  await act(async () => { await new Promise((r) => setTimeout(r, 20)); });
  assert.ok(container.textContent?.includes('通读全篇一致'), '占位层节点开：通读审查 ✓ 行明细可见');
  // 占位层节点开：通读审查 gate 行（RuleRow）同样带「LLM 研判」机制小签
  assert.ok(container.textContent?.includes('LLM 研判'), 'RuleRow 机制小签（holistic_review=llm_judge）');
});

test('⑥ 语义层有已忽略项（dismissed 无钻取事件）→ 占位行如实计数指向报告级总门，不谎报全部通过', async () => {
  __setRequestGet(async (url: string) => {
    if (url.startsWith('/api/qa-catalog')) return { data: FULL_CATALOG };
    if (url.startsWith('/api/event-log/')) {
      return { data: { enabled: true, total: 1, counts: {}, events: [
        {
          correlationId: 'd1', eventType: 'QA_REPORT_GATE', runId: 'r11', status: 'warning', level: 'display',
          basis: '报告级检查', createdAt: '2026-10-09 10:00:00',
          artifact: JSON.stringify({ basis: '报告级质检', rules: [
            // D1 挪层后语义层已忽略行=通读审查（holistic_review 独撑语义层）
            { type: 'holistic_review', section: 'report', sectionTitle: '报告级', passed: false, severity: 'warning', dismissed: true, desc: '称谓不统一', findingId: 'F-77aabb', category: 'semantic_consistency' },
          ]}),
        },
      ] } };
    }
    throw new Error('unexpected url: ' + url);
  });
  const { container } = render(<QaCard thread={THREAD} />);
  await waitFor(() => assert.ok(container.textContent?.includes('质检1'), '批次卡应渲染'));
  assert.ok(container.textContent?.includes('项注意/已忽略'),
    '占位层节如实计数（1 项已忽略、无钻取行——明细点开层节/报告级总门可见）：' + container.textContent?.slice(0, 300));
  assert.ok(!container.textContent?.includes('项检查全部通过'), '有已忽略项不得谎报全部通过');
});

test('⑦ P1 行内操作：行 ⚡修正/🙈忽略/📍定位按钮与回调；无 findingId 行只给 📍；门控=无回调无按钮；生成清单顶按钮；连点闩', async () => {
  const sent: string[] = [];
  __setRequestGet(async (url: string) => {
    if (url.startsWith('/api/qa-catalog')) return { data: FULL_CATALOG };
    if (url.startsWith('/api/event-log/')) return { data: { enabled: true, total: 7, counts: {}, events: batchEvents() } };
    throw new Error('unexpected url: ' + url);
  });
  // 📍 跳转锚（ReportPanel 章节锚同命名空间 chapter_chN）：注入 ch2 锚 → scrollIntoView 分支
  const anchorCh2 = document.createElement('div');
  anchorCh2.id = 'ch2';
  document.body.appendChild(anchorCh2);
  let scrolled = 0;
  const origScroll = Element.prototype.scrollIntoView;
  Element.prototype.scrollIntoView = () => { scrolled += 1; };
  const { container } = render(<QaCard thread={THREAD} onFindingAction={(t) => sent.push(t)} />);
  await waitFor(() => assert.ok(container.textContent?.includes('质检1'), '批次卡应渲染'));
  // 顶部「⚡ 生成优化清单」按钮（onFindingAction 在位）：点击发送既有话术「优化」
  assert.ok(screen.getByTestId('qa-genlist-btn'), 'onFindingAction 在位 → 生成清单顶按钮出现');
  fireEvent.click(screen.getByTestId('qa-genlist-btn'));
  assert.deepEqual(sent, ['优化'], '生成清单按钮发送既有话术「优化」（QuickActionBuilder.qaResultActions 同款）');
  // 展开报告级层 → generic 链 findingId 行（cross_chapter_number F-0000000d0001）渲染 ⚡修正+🙈忽略
  fireEvent.click(screen.getByTestId('layer-report'));
  await act(async () => { await new Promise((r) => setTimeout(r, 20)); });
  assert.ok(screen.getByTestId('qa-fix-F-0000000d0001'), 'generic 链 findingId 行 → ⚡ 修正按钮');
  assert.ok(screen.getByTestId('qa-dismiss-F-0000000d0001'), 'generic 链 findingId 行 → 🙈 忽略按钮');
  // ⚡ 点击 → 回调「一键修正 F-…」（确定性路由 F- 形态，词法锁在 LeadDeepAgentRunnerOptimizeRouteTest）
  fireEvent.click(screen.getByTestId('qa-fix-F-0000000d0001'));
  assert.equal(sent.at(-1), '一键修正 F-0000000d0001', '⚡ 发送确定性路由话术');
  // 连点闩：同轮再次点击同一按钮不双发（sent 计数不变）
  fireEvent.click(screen.getByTestId('qa-fix-F-0000000d0001'));
  assert.equal(sent.filter((t) => t.includes('一键修正 F-')).length, 1, '同轮连点闩：⚡ 只发一次');
  // 🙈 点击 → 回调「忽略 F-…」（QA_DISMISS 通道，与聊天动线忽略按钮同话术）
  fireEvent.click(screen.getByTestId('qa-dismiss-F-0000000d0001'));
  assert.equal(sent.at(-1), '忽略 F-0000000d0001', '🙈 发送忽略话术');
  // 📍：有 chapterId 的行（含无 findingId 的 metric_loser_value 行）都渲染定位按钮
  const jumps = container.querySelectorAll('[data-testid^="qa-jump-"]');
  assert.ok(jumps.length >= 2, '报告级层有 chapterId 的行都给 📍（含无 findingId 行），实际 ' + jumps.length);
  // 报告级层两行同章 ch2（cross_chapter_number + metric_loser_value）→ 取第一个点击
  fireEvent.click(screen.getAllByTestId('qa-jump-ch2')[0]);
  assert.equal(scrolled, 1, '📍 点击 → scrollIntoView 跳转章锚（命中注入的 ch2）');
  // 门控：无 onFindingAction（可解释性卡复用本组件）→ 无任何行内按钮 + 无生成清单顶按钮
  Element.prototype.scrollIntoView = origScroll;
  cleanup();
  __setRequestGet(async (url: string) => {
    if (url.startsWith('/api/qa-catalog')) return { data: FULL_CATALOG };
    if (url.startsWith('/api/event-log/')) return { data: { enabled: true, total: 7, counts: {}, events: batchEvents() } };
    throw new Error('unexpected url: ' + url);
  });
  const bare = render(<QaCard thread={THREAD} />);
  await waitFor(() => assert.ok(bare.container.textContent?.includes('质检1'), '无回调批次卡应渲染'));
  assert.ok(!bare.container.querySelector('[data-testid^="qa-fix-"]'), '无回调 → 无 ⚡ 修正按钮');
  assert.ok(!bare.container.querySelector('[data-testid^="qa-dismiss-"]'), '无回调 → 无 🙈 忽略按钮');
  assert.ok(!bare.container.querySelector('[data-testid^="qa-jump-"]'), '无回调 → 无 📍 定位按钮');
  assert.ok(!bare.container.querySelector('[data-testid="qa-genlist-btn"]'), '无回调 → 无生成清单顶按钮');
  cleanup();
  anchorCh2.remove();
});

/** 旧版后端目录（无机制键——Phase A T5 之前的 payload 形态）：条目无 mechanism、端点无
 *  mechanismByRuleType/mechanismNames → 行级/Modal 机制小签一律不渲染（additive 契约）。 */
function legacyCatalogPayload() {
  const clone = JSON.parse(JSON.stringify(FULL_CATALOG)) as {
    layers: Array<{ items: Array<Record<string, unknown>> }>;
    mechanismByRuleType?: unknown; mechanismNames?: unknown;
  };
  clone.layers.forEach((l) => l.items.forEach((it) => { delete it.mechanism; }));
  delete clone.mechanismByRuleType;
  delete clone.mechanismNames;
  return clone;
}

test('⑧ 机制小签降级（旧版后端无机制键）→ LLM 行照常渲染但小签不出现（additive 契约）', async () => {
  __setRequestGet(async (url: string) => {
    if (url.startsWith('/api/qa-catalog')) return { data: legacyCatalogPayload() };
    if (url.startsWith('/api/event-log/')) {
      return { data: { enabled: true, total: 7, counts: {}, events: batchEvents() } };
    }
    throw new Error('unexpected url: ' + url);
  });
  const { container } = render(<QaCard thread={THREAD} />);
  await waitFor(() => assert.ok(container.textContent?.includes('质检1'), '批次卡应渲染'));
  fireEvent.click(screen.getByTestId('layer-report'));
  await act(async () => { await new Promise((r) => setTimeout(r, 20)); });
  assert.ok(container.textContent?.includes('global_consistency'), '挪层 LLM 行照常渲染（归层不受影响）');
  assert.equal(container.querySelectorAll('[data-testid="mechanism-tag"]').length, 0,
    '无机制键 → 报告级 LLM 行不带小签（mechanismByRuleType 空映射兜底）');
  fireEvent.click(screen.getByTestId('layer-semantic'));
  await act(async () => { await new Promise((r) => setTimeout(r, 20)); });
  assert.ok(container.textContent?.includes('称谓不统一'), '语义层通读审查行照常渲染');
  assert.equal(container.querySelectorAll('[data-testid="mechanism-tag"]').length, 0,
    '语义层通读审查行同样不带小签（旧版后端降级=纯展示不变）');
});
