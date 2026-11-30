import './jsdomSetup';
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { render, cleanup } from '@testing-library/react';
import Markdown from '@/components/Markdown';

/**
 * 窄容器长表格卡片化（2026-10-19 用户实录「这个页面要优化下 显示太差了 挤在一个格子里」）。
 *
 * 背景：工作区右栏「对话」页签内容区只有 ~500px，优化清单六列表每列分到 ~80px，
 * 中文一格 4-5 字竖成条。2026-10-16 的「长表格逐行折叠」只治行被撑高，治不了列被挤窄。
 *
 * 分工：JS 侧只负责「结构」——chat 表格外套 .md-table-wrap + 给每个数据格挂表头字段名
 * （td 的 data-label）；「窄了就变卡片」是 index.css 的 @container 职责。
 * jsdom 不做布局，所以这里验不到「真的变卡片了」，只锁 JS 结构 + CSS 契约（用例⑥）——
 * 真实宽度效果须浏览器/生产复验。
 *
 * 2026-10-26 列数闸：卡片化（@container）原本与列数无关 ⇒ 三列质检表（`| # | 级 | 问题 |`）、
 * 四列评分表（`| 维度 | 轴 | 得分 | 依据 |`）在窄栏也被折成堆叠块，一条发现从 1 行膨胀成
 * 3 个带标题的块（用户实录「版面太密」）。现只对 ≥5 列的表挂 .md-wide（用例⑦）。
 *
 * 运行：npm run test:md-stack
 */
test.afterEach(cleanup);

const HEAD = '| 项 | 级 | 类型 | F-id | 问题·建议 | 怎么处理 |\n|---|---|---|---|---|---|';
const HEAD_COLS = ['项', '级', '类型', 'F-id', '问题·建议', '怎么处理'];
const LONG_CELL = '数字精修：回复"一键修正 第n项"由我查权威源，高置信即定点替换（修正值须为数值形态；跨章主体不同只改指认章），查不到我再与你确认。';

/** 质检播报表形态（ReportQaRunner.appendSeverityRows）：3 列，头两列 1-2 字。 */
const QA_TABLE = '| # | 级 | 问题 |\n|---|---|---|\n| 1 | 🟡 | 第1章占位符残留 |';

/** 评分表形态（CheckReportRatingTool.formatResultMarkdown）：4 列，头两列 1-2 字。 */
const RATING_TABLE = '| 维度 | 轴 | 得分 | 依据 |\n|---|---|---|---|\n| 合规遵从 | 质量 | 62 | 台账对账一致 |';

/** 长表：9 数据行 + 长单元格（超表级闸 + 行级闸）。 */
const longTable = (rows = 9) =>
  `${HEAD}\n` +
  Array.from({ length: rows }, (_, i) =>
    `| 第${i + 1}项 | WARNING | 数字精修 | F-${i} | 跨章数字矛盾：营业收入（2024）第1章「26.5亿元」 vs 第2章「28.1亿元」 | ${LONG_CELL} |`
  ).join('\n');

/** 短表：2 行 + 短单元格（不触任何折叠闸）。 */
const SHORT_TABLE = '| 维度 | 得分 | 依据 |\n|---|---|---|\n| 数据准确性 | 82 | 台账对账一致 |\n| 逻辑一致性 | 74 | 推导链完整 |';

const tdLabels = (c: HTMLElement) =>
  Array.from(c.querySelectorAll('td')).map((td) => td.getAttribute('data-label'));

test('① 长表（chat）：外套 .md-table-wrap，每个数据格挂表头字段名且按列序对齐', () => {
  const { container } = render(<Markdown content={longTable()} />);
  assert.equal(container.querySelectorAll('.md-table-wrap').length, 1, '恰好一层卡片化容器');
  const labels = tdLabels(container);
  assert.equal(labels.length, 54, '9 行 × 6 列');
  assert.deepEqual(labels.slice(0, 6), HEAD_COLS, '首行字段名对齐表头');
  assert.deepEqual(labels.slice(48), HEAD_COLS, '末行字段名对齐表头');
});

test('② 表头单元格不挂 data-label（只有数据格才有）', () => {
  const { container } = render(<Markdown content={longTable()} />);
  const ths = Array.from(container.querySelectorAll('th'));
  assert.equal(ths.length, 6, '六列表头在场');
  for (const th of ths) assert.equal(th.getAttribute('data-label'), null, 'th 无 data-label：' + th.textContent);
});

test('③ 短表（不触折叠闸）同样卡片化——字段名注入与折叠闸解耦', () => {
  const { container, queryByText } = render(<Markdown content={SHORT_TABLE} />);
  assert.equal(queryByText('▸ 展开'), null, '短表不折');
  assert.equal(container.querySelectorAll('.md-table-wrap').length, 1, '短表仍套卡片化容器');
  assert.deepEqual(tdLabels(container), ['维度', '得分', '依据', '维度', '得分', '依据'], '短表数据格同样挂字段名');
});

test('④ report variant 零改动：不套壳、不注入 label', () => {
  const { container } = render(<Markdown content={longTable()} variant="report" />);
  assert.equal(container.querySelectorAll('.md-table-wrap').length, 0, 'report 不套卡片化容器');
  assert.deepEqual(tdLabels(container), Array(54).fill(null), 'report 数据格无 data-label');
});

test('⑤ 折叠行：首列同时有限高裁切容器与 data-label（两机制共存不打架）', () => {
  const { container, getAllByText } = render(<Markdown content={longTable()} />);
  assert.equal(getAllByText('▸ 展开').length, 9, '9 个长行仍折');
  const firstCell = container.querySelector('tbody tr td') as HTMLElement;
  assert.ok(firstCell, '首行首列在场');
  assert.equal(firstCell.getAttribute('data-label'), '项', '折叠行的首列仍挂字段名');
  assert.ok(firstCell.querySelector('.md-clamp'), '首列裁切容器仍在');
});

test('⑥ CSS 契约锁：index.css 仍消费 .md-table-wrap / .md-wide / @container / data-label', () => {
  const css = readFileSync('src/index.css', 'utf8');
  assert.ok(css.includes('.md-table-wrap'), '容器类在场');
  assert.ok(
    /\.md-table-wrap\s*\{[^}]*container-type:\s*inline-size/.test(css),
    '容器查询生效前提：.md-table-wrap 上声明 container-type: inline-size'
  );
  assert.ok(/@container\s*\(max-width:\s*640px\)/.test(css), '窄容器查询在场');
  assert.ok(css.includes('content: attr(data-label)'), '字段名由 data-label 渲染');
  assert.ok(/\.md-table-wrap\s+\.md-wide\s+thead\s*\{[^}]*display:\s*none/.test(css), '窄态表头行让位');
  // 列数闸（2026-10-26）：卡片规则一律挂在 .md-wide 下。断言「不存在不限 .md-wide 的
  // .md-table-wrap table / .md-table-wrap td 规则」——否则窄键表又被折成堆叠块。
  assert.ok(
    !/\.md-table-wrap\s+table\s*\{/.test(css),
    '卡片规则必须限定 .md-wide（不得对 .md-table-wrap 下所有表生效）'
  );
  assert.ok(
    !/\.md-table-wrap\s+td\s*\{/.test(css),
    '单元格卡片规则必须限定 .md-wide'
  );
  // 「字段名：值」同行（2026-10-26）：两列栅格 + 标签带分隔冒号，替代原 ::before{display:block}
  assert.ok(
    /\.md-table-wrap\s+\.md-wide\s+td\s*\{[^}]*display:\s*grid/.test(css),
    '卡片态字段名与值同行（两列栅格）'
  );
  assert.ok(css.includes('content: attr(data-label) "："'), '字段名带分隔冒号');
  // 卡片态折叠（2026-10-26 改）：2026-10-19 曾把控件 display:none!important 藏掉 + 解除裁切，
  // 理由是「卡片态每格自成一行、不存在行被撑高」——但那只对**短**卡片成立，六列清单的长列
  // （「问题·建议」「怎么处理」）在卡片态是全量展开的，一张卡顶半屏。现在卡片态照常折叠。
  assert.ok(
    !/\.md-table-wrap\s+\.md-wide\s+\.md-row-toggle\s*\{[^}]*display:\s*none/.test(css),
    '卡片态不得再隐藏折叠控件（长列在卡片态也要能收起）'
  );
  assert.ok(
    !/\.md-table-wrap\s+\.md-wide\s+td\s*>\s*div\s*\{[^}]*max-height:\s*none/.test(css),
    '卡片态不得再解除限高裁切'
  );
  assert.ok(
    /\.md-table-wrap\s+\.md-wide\s+\.md-row-toggle\s*\{[^}]*grid-column:\s*1\s*\/\s*-1/.test(css),
    '卡片态展开控件横跨整行'
  );
  // 折叠态裁切（2026-10-26）：.md-clamp = 2 行 + 省略号，替掉 44px 硬切（半截字）。
  // **只在卡片态**（@container 内）——表格态整行不裁：窄列如 F-id 一旦裁掉，指纹就读不到了。
  assert.ok(
    /@container[^{]*\{[\s\S]*\.md-table-wrap\s+\.md-wide\s+\.md-clamp\s*\{[^}]*-webkit-line-clamp:\s*2/.test(css),
    '卡片态裁切走 line-clamp（干净省略号，非半截字）'
  );
  assert.ok(
    /\.md-table-wrap\s+\.md-wide\s+\.md-clamp\s*\{[^}]*display:\s*-webkit-box/.test(css),
    'line-clamp 前提：display: -webkit-box'
  );
  assert.ok(
    !/^\.md-clamp\s*\{/m.test(css),
    '裁切不得有顶层规则（表格态必须不裁）'
  );
  // 控件/行光标只在卡片态成立（2026-10-26）：表格态点了没有任何变化 ⇒ 顶层隐掉控件、光标 default；
  // 卡片态再放出来。质检 3 列表永不卡片化 ⇒ 那条「▸ 展开」永远不会出现（用户实录「没啥用」）。
  assert.ok(
    /\.md-table-wrap\s+\.md-row-toggle\s*\{[^}]*display:\s*none/.test(css),
    '表格态必须隐掉展开控件（点了没有变化的控件不该出现）'
  );
  assert.ok(
    /\.md-table-wrap\s+\.md-foldable\s*\{[^}]*cursor:\s*default/.test(css),
    '表格态折叠行光标 default（看着可点、点了没反应是不对的）'
  );
  assert.ok(
    /@container[^{]*\{[\s\S]*\.md-table-wrap\s+\.md-wide\s+\.md-row-toggle\s*\{[^}]*display:\s*inline-block/.test(css),
    '卡片态放出展开控件'
  );
  assert.ok(
    /@container[^{]*\{[\s\S]*\.md-table-wrap\s+\.md-wide\s+\.md-foldable\s*\{[^}]*cursor:\s*pointer/.test(css),
    '卡片态整行可点（光标 pointer）'
  );
});

test('⑦ 列数闸：≥5 列才挂 .md-wide（窄键表在窄栏保持表格 = 一条一行）', () => {
  // 六列优化清单（卡片化的原始病象）→ 带 .md-wide
  const wide = render(<Markdown content={longTable()} />);
  assert.ok(wide.container.querySelector('table.md-wide'), '六列清单带 .md-wide');
  cleanup();
  // 三列质检播报表（| # | 级 | 问题 |）→ 不带
  const qa = render(<Markdown content={QA_TABLE} />);
  assert.equal(qa.container.querySelector('table.md-wide'), null, '3 列质检表不带 .md-wide');
  assert.equal(qa.container.querySelectorAll('.md-table-wrap').length, 1, '仍套壳：结构与卡片化解耦');
  assert.deepEqual(tdLabels(qa.container), ['#', '级', '问题'], '窄键表仍注入字段名（宽栏/降级可用）');
  cleanup();
  // 四列评分表（| 维度 | 轴 | 得分 | 依据 |）→ 不带
  const rate = render(<Markdown content={RATING_TABLE} />);
  assert.equal(rate.container.querySelector('table.md-wide'), null, '4 列评分表不带 .md-wide');
});
