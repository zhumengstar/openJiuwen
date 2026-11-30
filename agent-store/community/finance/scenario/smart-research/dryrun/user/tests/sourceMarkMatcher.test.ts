/**
 * sourceMarkMatcher 回归测试（node --test 版，经 esbuild bundle 后执行）——
 * 2026-09-16 尽调会话 demo_tenant_021 实证形态锁：
 *   ① 工具名+URL 长注记（>120 字）越界裸漏 → 300 上限纳入匹配管道角标化；
 *   ② 「[来源：同上]」指代新形态 → 继承上一有效角标/紧邻合并/无前序剥离；
 *   ③ ≤120 常规命中与相邻同源合并零回归。
 * 运行：npm run test:matcher（esbuild bundle → node --test）
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import { buildSourceMarkMatchInline } from '@/components/writingKit/sourceMarkMatcher';
import type { CitationItem } from '@/components/trace/contract';

const U = 'https://www.example-vendor-a.com/article/7538123456789';
const U2 = 'https://finance.finance.example.com.cn/roll/2026-08-01/doc-xabcdefg.shtml';
function item(citeId: string, link: string, domain: string): CitationItem {
  return {
    citeId, source: 'web', sourceName: domain, snippet: link,
    link, domain, title: '页面标题',
  } as CitationItem;
}
const pool = [item('web:aaa', U, 'example-vendor-a.com'), item('web:bbb', U2, 'finance.finance.example.com.cn')];
const match = buildSourceMarkMatchInline(pool);

test('形态①:工具名+插入语+URL 超120字注记 → URL 命中池角标化(整段标记区间)', () => {
  // 真实复现 r2 会话 134 字越界形态:URL(~46)+工具名+长中文插入语 → 旧 120 上限整条不识别裸漏
  const label = `示例检索工具 检索结果，链接 ${U}，${'详细摘要内容补充'.repeat(8)}`;
  assert.ok(label.length > 120, `标签应越旧上限: ${label.length}`);
  const text = `报道显示营收增长。[来源：${label}]`;
  const ranges = match(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:aaa');
  assert.equal(ranges[0].hide, undefined);
});

test('形态①短版:工具名+URL 常规注记角标化(上限放宽零副作用)', () => {
  const text = `根据报道[来源：示例检索工具 检索结果，链接 ${U}]增长。`;
  const ranges = match(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:aaa');
});

test('形态②:「同上」继承上一个有效角标 citeId', () => {
  const text = `营收[来源：${U}]增长，利润[来源：同上]持平。`;
  const ranges = match(text);
  assert.equal(ranges.length, 2);
  assert.equal(ranges[0].citeId, 'web:aaa');
  assert.equal(ranges[1].citeId, 'web:aaa');
  assert.equal(ranges[1].hide, undefined);
});

test('形态②:「同上」紧邻同源注记合并为一个角标(区间扩展不新增)', () => {
  const text = `营收[来源：${U}][来源：同上]增长。`;
  const ranges = match(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:aaa');
  const marker = `[来源：${U}][来源：同上]`;
  assert.equal(text.slice(ranges[0].start, ranges[0].end), marker);
});

test('形态②:文本开头即「同上」无前序 → hide 剥离不产生空角标', () => {
  const text = `[来源：同上]该企业无公开数据。`;
  const ranges = match(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, '');
  assert.equal(ranges[0].hide, true);
});

test('形态②:「同前」变体+前序为无命中剥离时仍无前可继 → hide', () => {
  const text = `营收[来源：不存在来源名称xyzabc]，利润[来源：同前]。`;
  const ranges = match(text);
  assert.equal(ranges.length, 2);
  assert.ok(ranges.every((r) => r.hide === true));
});

test('形态②:「同上」跨不同来源后指向最近有效角标(命中后继承前一条)', () => {
  const text = `a[来源：${U}]b[来源：${U2}]c[来源：同上]d。`;
  const ranges = match(text);
  assert.equal(ranges.length, 3);
  assert.equal(ranges[2].citeId, 'web:bbb');
});

test('回归:≤120 常规命中+相邻同源合并(旧行为零漂移)', () => {
  const text = `x[来源：${U}][来源：示例平台]y[来源：示例评级机构公告]z。`;
  const ranges = match(text);
  assert.equal(ranges.length, 2); // 两注记同源合并 + 示例评级机构无池内条 → hide
  assert.equal(ranges[0].citeId, 'web:aaa');
  assert.equal(ranges[1].hide, true);
});

test('回归:注记外裸 URL 命中池角标化、未命中保留原文(无 range)', () => {
  const text = `详见 ${U} 与 https://example.org/nope 两处。`;
  const ranges = match(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:aaa');
});

test('回归:pool 为空整体返回空数组(不抛)', () => {
  assert.deepEqual(buildSourceMarkMatchInline([])('任意[来源：x]文本'), []);
});

// ── 2026-09-16 用户实测报障修复:ch5 角标 hover「第二章 · 网页溯源」──

test('形态③:跨章指代伪来源「[来源：第二章]」不匹配池直接剥离(不出角标)', () => {
  // 根因:45 分上下文弱信号把纯章指代匹配到含「第二章」字样的检索记录 → 错配角标
  const text = `综合前述分析[来源：第二章]，风险可控。`;
  const ranges = match(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].hide, true);
  assert.equal(ranges[0].citeId, '');
});

test('形态③:跨章指代变体(参见/详见/第三部分/第10章)全剥离', () => {
  for (const label of ['参见第三章', '详见第二章', '第10章', '第三部分']) {
    const ranges = match(`结论[来源：${label}]成立。`);
    assert.equal(ranges.length, 1, label);
    assert.equal(ranges[0].hide, true, label);
  }
});

test('形态③:正常注记含「第X章」字样但不以章指代开头 → 不误伤', () => {
  // 词典命中在前:含站名+章名混排的正常来源注记仍角标化
  const text = `据示例财经报道[来源：示例财经第二章专题，${U2}]有分析。`;
  const ranges = match(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:bbb');
  assert.equal(ranges[0].hide, undefined);
});

test('hover标签:注记「页面标题+URL」形态 hover=页面标题(链接预览)', () => {
  const text = `根据[来源：企业尽职调查关注点2026实用参考，${U}]报道增长。`;
  const ranges = match(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].label, '企业尽职调查关注点2026实用参考');
});

test('hover标签:工具名残留注记 hover=命中记录站名(域名反查中文名优先)', () => {
  const text = `数据显示[来源：示例检索工具 检索结果，链接 ${U}]。`;
  const ranges = match(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:aaa');
  assert.equal(ranges[0].label, '示例平台'); // example-vendor-a.com 反查别名词典
});

test('hover标签:无URL词典命中注记(如示例平台) hover=记录站名而非注记原文', () => {
  const it = item('web:ccc', 'https://www.example-vendor-a.com/company/1', 'example-vendor-a.com');
  const m2 = buildSourceMarkMatchInline([it]);
  const ranges = m2('工商信息[来源：示例平台]显示。');
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:ccc');
  assert.equal(ranges[0].label, '示例平台');
});

test('hover标签:「同上」继承角标 hover=同源记录站名(非「同上」字样)', () => {
  const text = `营收[来源：${U}]增长，利润[来源：同上]持平。`;
  const ranges = match(text);
  assert.equal(ranges.length, 2);
  assert.equal(ranges[1].citeId, 'web:aaa');
  assert.equal(ranges[1].label, '示例平台');
});

test('hover标签:裸URL命中角标 hover=中文站名(与注记路径一致化)', () => {
  const text = `详见 ${U} 报道。`;
  const ranges = match(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].label, '示例平台');
});

// ── 2026-09-16 真会话 49 形态重放修复:尽调站名词典扩容 + 文档名前缀规则 ──

test('词典扩容:「示例平台工商信息」含站名子串 → 别名词典域名命中(ch2实证形态)', () => {
  const it = item('web:dd1', 'https://www.example-vendor-b.com/x/1', 'example-vendor-b.com');
  it.title = '示例科技股份有限公司 - 最新中标项目 - 示例平台';
  const m2 = buildSourceMarkMatchInline([it]);
  const ranges = m2('工商信息[来源：示例平台工商信息]如下。');
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:dd1');
  assert.equal(ranges[0].hide, undefined);
});

test('词典扩容:「示例搜索公告」→ 别名词典域名命中', () => {
  const it = item('web:dd2', 'https://disc.static.example-exchange.com/disc/x.pdf', 'disc.static.example-exchange.com');
  const m2 = buildSourceMarkMatchInline([it]);
  const ranges = m2('公告[来源：示例搜索公告]显示。');
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:dd2');
});

test('3b前缀:法规名+条款号(标签前缀≥10字命中标题) → 角标化(ch7实证形态)', () => {
  const it = item('web:dd3', 'https://www.banklaw-demo.cn/law', 'www.banklaw-demo.cn');
  it.title = '中华人民共和国商业银行法';
  const m2 = buildSourceMarkMatchInline([it]);
  const ranges = m2('依据[来源：中华人民共和国商业银行法第四十四条]办理。');
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:dd3');
});

test('3b前缀:标题带编者前缀(「（示例市）2025年高新区…」)仍命中(示例统计公报形态)', () => {
  const it = item('web:dd4', 'https://example-stat.gov.cn/x', 'example-stat.gov.cn');
  it.title = '（示例市）2025年高新区（示例区）国民经济和社会发展统计公报';
  const m2 = buildSourceMarkMatchInline([it]);
  const ranges = m2('数据见[来源：2025年高新区（示例区）统计公报]。');
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:dd4');
});

test('3b前缀:短标签(<10字)不触发前缀规则,无其他信号仍hide(防误伤)', () => {
  const it = item('web:dd5', 'https://www.example-vendor-b.com/x/2', 'example-vendor-b.com');
  it.title = '示例科技股份有限公司 - 最新中标项目 - 示例平台';
  const m2 = buildSourceMarkMatchInline([it]);
  const ranges = m2('项目[来源：示例平台中标]情况。'); // 含「示例平台」→ 别名词典域名命中80
  assert.equal(ranges[0].citeId, 'web:dd5');
  const it2 = item('web:dd6', 'https://example.com/a', 'example.com');
  it2.title = '与标签毫无字面重叠的一篇普通网页文章标题';
  const m3 = buildSourceMarkMatchInline([it2]);
  const r2 = m3('详见[来源：某某某某某某某某]内容。'); // 8字<10不触发前缀,title不含标签
  assert.equal(r2[0].hide, true);
});

/* ─── 2026-09-17 ZWSP 注记保护回归（remarkGfm autolink 吞注记 URL 根修） ─── */
import { protectSourceMarkUrls } from '@/components/writingKit/sourceMarkMatcher';
const ZW = String.fromCharCode(0x200b);
const strip = (s: string) => s.split(ZW).join('');

test('P1 protect:注记内 URL 注入 ZWSP,注记外裸链/普通正文零触碰', () => {
  const raw = `营收增长。[来源：示例平台, ${U}]另见裸链 ${U2} 与正文 https://example.com/path。`;
  const out = protectSourceMarkUrls(raw);
  assert.ok(out.includes(`https:${ZW}//`), '注记内应已注入');
  assert.equal(out.length - raw.length, 2, '注记内 scheme 1 处 + www. 1 处 = 2 个 ZWSP');
  assert.ok(out.includes(U2), '注记外裸链原样');
  assert.equal(protectSourceMarkUrls('无注记正文'), '无注记正文');
});

test('P2 protect 幂等:二次保护不重复注入', () => {
  const raw = `[来源：示例财经, ${U}]`;
  assert.equal(protectSourceMarkUrls(protectSourceMarkUrls(raw)), protectSourceMarkUrls(raw));
});

test('P3 端到端:protect 后文本(matchInline 收到含 ZWSP 渲染文本)仍 95 精确命中', () => {
  const rendered = strip ? null : null; // 占位防 lint
  const text = protectSourceMarkUrls(`公司成立于2011年[来源：示例平台, ${U}]，注册地杭州。`);
  assert.ok(text.includes(`https:${ZW}//`), '前提:含 ZWSP');
  const ranges = match(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:aaa');
  void rendered;
});

test('P4 端到端:hover 标题不带 ZWSP 也不夹 URL 残渣', () => {
  const it = item('web:ee1', U, 'example-vendor-a.com');
  const m2 = buildSourceMarkMatchInline([it]);
  const text = protectSourceMarkUrls(`[来源：示例平台公司快讯, ${U}]`);
  const ranges = m2(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:ee1');
});

test('P5 无 URL 跨章注记零触碰(回归:[来源：第一章 1.3.2]保持 hide 剥离)', () => {
  const text = protectSourceMarkUrls('如[来源：第一章 1.3.2]所述。');
  assert.equal(text, '如[来源：第一章 1.3.2]所述。');
  const ranges = match(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].hide, true);
});

/* ─── 2026-09-18 www. 二次 autolink 吞注记回归（产线 45 裸漏实证,全为 www 形态） ─── */
const UW = 'https://www.example-vendor-b.com/hhb/sg_3500039/';

test('P6 protect:www. 形态注记内 URL 双打断(scheme+www),文本节点完整', () => {
  const out = protectSourceMarkUrls(`[来源：示例平台, ${UW}]。企业统一社会信用代码为000000********0000。`);
  assert.ok(out.includes(`https:${ZW}//www${ZW}.example-vendor-b.com`), 'scheme 与 www. 都应被打断');
  assert.ok(out.includes(']。企业统一'), '注记尾巴与后续正文保持原位');
});

test('P7 端到端:www 形态含 ZWSP 渲染文本仍命中池(示例平台 别名/域)', () => {
  const it = item('web:ff1', UW, 'www.example-vendor-b.com');
  const m2 = buildSourceMarkMatchInline([it]);
  const text = protectSourceMarkUrls(`担任董事长兼总经理[来源：示例平台, ${UW}]。`);
  const ranges = m2(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:ff1');
});

test('P8 protect:markdown 链接 [x](url) 紧贴注记不被误伤', () => {
  const raw = `[企业官网](https://www.example-vendor-c.com/home)[来源：示例平台, ${UW}]`;
  const out = protectSourceMarkUrls(raw);
  assert.ok(out.includes('(https://www.example-vendor-c.com/home)'), 'markdown 链接 URL 原样(可点)');
  assert.ok(out.includes(`https:${ZW}//www${ZW}.example-vendor-b.com`), '注记内 URL 仍被打断');
});

test('P9 protect:正文裸链紧贴注记一并保护(防 autolink 从裸链起连注记撕)', () => {
  const raw = `企业官网为http://www.example-vendor-c.com[来源：示例平台, ${UW}]。`;
  const out = protectSourceMarkUrls(raw);
  assert.ok(out.includes('http:​//www​.example-vendor-c.com'.split('​').join(ZW)), '裸链 scheme+www 均被打断');
  assert.ok(out.includes(`https:${ZW}//www${ZW}.example-vendor-b.com`), '注记内 URL 打断');
});

/* ─── 2026-09-18 email 规则补口(17 形态穷举终验的产物) ─── */
test('P10 protect:注记内 email 被 GFM email 规则成链,须打断@前边界', () => {
  const raw = `[来源：示例平台, user@example-vendor-b.com]。后续正文。`;
  const out = protectSourceMarkUrls(raw);
  assert.ok(out.includes('user' + ZW + '@example-vendor-b.com'), '@ 前应注入');
  assert.equal(protectSourceMarkUrls(protectSourceMarkUrls(raw)), out, '幂等');
  const it = item('web:gg1', 'https://www.example-vendor-b.com/hhb/sg_3500039/', 'www.example-vendor-b.com');
  const m2 = buildSourceMarkMatchInline([it]);
  const ranges = m2(out);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:gg1');
});

/* ─── 2026-09-17 示例家电公司 1.3.2 超长 URL 注记上限放宽(300→800)───
 * 实测注记「示例家电集团2024年半年度报告， https://www.example.com.cn/...2024年度报告.PDF.coredownload.inline.pdf」
 * label 共 339 字符(URL 百分号编码 323 字+前缀 16) > 旧 300 上限 → SOURCE_MARK_RE 整条不识别 →
 * protect 也不注入 ZWSP → remarkGfm autolink 撕碎 URL → 前端两个正则全找不到 → 原文裸显无角标。
 * 这是上限 40→120→300 第三次被打穿(均是 URL 写进注记形态),一次到位 800 并补换行排除防未闭合吞正文。 */
const U_LONG = 'https://www.example.com.cn/content/dam/example-aem/%E6%8A%95%E8%B5%84%E8%80%85%E5%85%B3%E7%B3%BB/%E6%8A%95%E8%B5%84%E8%80%85%E5%85%B3%E7%B3%BB%E6%96%87%E4%BB%B6%E6%80%BB%E8%A7%88/2024%E6%96%87%E4%BB%B6/%E7%A4%BA%E4%BE%8B%E5%AE%B6%E7%94%B5%E9%9B%86%E5%9B%A2-2024%E5%B9%B4%E5%8D%8A%E5%B9%B4%E5%BA%A6%E6%8A%A5%E5%91%8A.PDF.coredownload.inline.pdf';
const EXAMPLE_LABEL = `示例家电集团2024年半年度报告， ${U_LONG}`;

test('形态④:超长 URL 注记(实测 339 字)整体识别并 URL 精确命中池 → 角标覆盖整段注记', () => {
  assert.ok(EXAMPLE_LABEL.length > 300, `标签应越旧上限: ${EXAMPLE_LABEL.length}`);
  const it = item('web:m1', U_LONG, 'www.example.com.cn');
  const m2 = buildSourceMarkMatchInline([it]);
  const ranges = m2(`资产负债结构稳健[来源：${EXAMPLE_LABEL}]。`);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:m1');
  assert.equal(ranges[0].hide, undefined);
  // 关键:range 覆盖整段注记(从 [来源： 起),而不是只有 URL 段(BARE_URL 兜底形态)
  assert.ok(ranges[0].start < 12, 'range 应从注记开头起始');
  assert.ok(ranges[0].end > ranges[0].start + 300, 'range 应覆盖超长注记整体');
});

test('形态④:超长注记 hover=页面标题(「示例家电集团2024年半年度报告」,链接预览语义)', () => {
  const it = item('web:m1', U_LONG, 'www.example.com.cn');
  const m2 = buildSourceMarkMatchInline([it]);
  const ranges = m2(`[来源：${EXAMPLE_LABEL}]`);
  assert.equal(ranges[0].label, '示例家电集团2024年半年度报告');
});

test('形态④ protect:超长注记内 URL 仍注入 ZWSP(scheme+www 双断,防 autolink 撕碎)', () => {
  const out = protectSourceMarkUrls(`[来源：${EXAMPLE_LABEL}]`);
  assert.ok(out.includes(`https:${ZW}//www${ZW}.example.com.cn`), '超长注记内 URL 应被打断');
});

test('形态④端到端:protect 后(含 ZWSP)超长注记仍 95 精确命中池', () => {
  const it = item('web:m1', U_LONG, 'www.example.com.cn');
  const m2 = buildSourceMarkMatchInline([it]);
  const text = protectSourceMarkUrls(`资产负债[来源：${EXAMPLE_LABEL}]稳健。`);
  assert.ok(text.includes(`https:${ZW}//www${ZW}.example.com.cn`), '前提:已注入 ZWSP');
  const ranges = m2(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:m1');
});

test('形态⑤:超 800 仍不整体识别——注记内 URL 走裸链规则角标化(上限边界诚实)', () => {
  const long = `${'长'.repeat(780)} ${U}`;
  assert.ok(long.length > 800, `标签应越 800 上限: ${long.length}`);
  const ranges = match(`正文[来源：${long}]后文`);
  assert.ok(ranges.length >= 1 && ranges[0].citeId === 'web:aaa', '内部 URL 应经裸链规则命中池');
});

test('形态⑥:缺闭括号注记跨行时换行排除防吞正文(上限放大后安全网)', () => {
  const text = `报告[来源：未闭合\n增长率见表1 ${U}]，后续。`;
  const ranges = match(text);
  // 有换行排除:SOURCE_MARK_RE 不跨行匹配,只有 BARE_URL 命中 → 首 range 应从 https:// 起
  assert.equal(text.slice(ranges[0].start, ranges[0].start + 8), 'https://',
    '跨行注记不应从行1[来源：整段吞正文');
});

// ---- 账9 单源下发通道:运行时改写注记宽度上限(默认镜像=SDK SourceAnnotationCaps 800) ----
import { setSourceAnnotationMax } from '@/components/writingKit/sourceMarkMatcher';

test('账9:setSourceAnnotationMax 下调后超限注记不整条识别(裸链兜底),protect 孤儿头兜底断链', () => {
  const long = `${'长'.repeat(320)} ${U}`; // body 367 字:>100 且 ≤800
  const text = `正文[来源：${long}]后文`;
  try {
    setSourceAnnotationMax(100);
    const down = match(text);
    assert.ok(!down.some(r => text.slice(r.start, r.end) === `[来源：${long}]`),
      '上限 100 时整条注记不应被识别(仅裸链规则可命中内部 URL)');
    // 2026-09-28 孤儿头兜底:超限注记头虽不整条识别,protect 仍把孤儿头→行尾区段内
    // URL 断链——不断链时 autolink 撕碎文本节点,裸链兜底角标在真实渲染里也救不回
    // (与「不识别」是两层:识别面诚实收窄,防级联面恒全覆盖)。
    const out = protectSourceMarkUrls(text);
    assert.ok(out.includes(`https:${ZW}//`), '孤儿头行内 URL 应被打断(断级联)');
  } finally {
    setSourceAnnotationMax(800);
  }
  const restored = match(text);
  assert.ok(restored.some(r => r.citeId === 'web:aaa' && text.slice(r.start, r.end) === `[来源：${long}]`),
    '恢复 800 后注记重新进入匹配管道(测试间状态复位)');
});

test('账9:setSourceAnnotationMax 上调后新上限注记进匹配管道(下发通道双向)', () => {
  const long = `${'长'.repeat(805)} ${U}`; // body 852 字:>800 默认,≤1000 上调值
  const text = `正文[来源：${long}]后文`;
  try {
    setSourceAnnotationMax(1000);
    const ranges = match(text);
    assert.ok(ranges.some(r => text.slice(r.start, r.end) === `[来源：${long}]`),
      '上调到 1000 后整条注记应被识别角标化');
  } finally {
    setSourceAnnotationMax(800);
  }
  assert.ok(!match(text).some(r => text.slice(r.start, r.end) === `[来源：${long}]`),
    '恢复 800 后回到边界诚实形态(裸链兜底)');
});

/* ─── 2026-09-23 溯源渲染根治:注记形态与后端 SourceTraceGate.ANNOTATION_RE 对齐 ───
 * 根因:后端认 `[` `〔` `（` `(` + 数据/资料前缀;前端 SOURCE_MARK_RE 只认 `[`/`〔` →
 * 写手输出圆括号注记(示例会话 ch2「（来源：示例平台A，编号…）」实证)后端达标、前端裸显。
 * 修复:三正则扩形态逐字符对齐后端。 */

test('R1 圆括号全角:（来源：X）含URL → 95 精确命中角标', () => {
  const text = `根据公开工商信息（来源：示例平台A，${U}），公司经营范围涵盖。`;
  const ranges = match(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:aaa');
  assert.equal(ranges[0].hide, undefined);
  assert.equal(text.slice(ranges[0].start, ranges[0].end), `（来源：示例平台A，${U}）`);
});

test('R2 圆括号半角:(来源:X)含URL → 命中', () => {
  const text = `据工商信息(来源:${U})披露。`;
  const ranges = match(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:aaa');
});

test('R3 数据前缀:〔数据来源：X〕含URL → 整条注记识别命中(非裸链兜底)', () => {
  const text = `行业规模〔数据来源：${U}〕持续扩大。`;
  const ranges = match(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:aaa');
  assert.equal(text.slice(ranges[0].start, ranges[0].end), `〔数据来源：${U}〕`,
    '区间应覆盖整条注记(而非仅裸链 URL 段)');
});

test('R4 资料前缀:[资料来源：X] 词典命中(示例平台) → 角标', () => {
  const it = item('web:r4', 'https://www.example-vendor-a.com/company/9', 'example-vendor-a.com');
  const m2 = buildSourceMarkMatchInline([it]);
  const ranges = m2('工商信息[资料来源：示例平台]显示。');
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:r4');
});

test('R5 圆括号无命中:（来源：不存在来源名称xyzabc）→ hide 静默剥离(与方括号一致)', () => {
  const text = `营收（来源：不存在来源名称xyzabc）持续。`;
  const ranges = match(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].hide, true);
});

test('R6 混合括号防跨配:跨族闭括号([来源：X）)不再提前闭合,中间正文不被吞进标签', () => {
  const text = `甲[来源：无此来源甲）正文仍存[来源：${U}]乙。`;
  const ranges = match(text);
  // 2026-09-28 家族配对语义更新:[〔 族闭括号只认 ]〕——首个注记在 ） 处不再闭合
  // (旧版提前闭合 hide 有吞尾风险,与示例通信A会话提前闭合同机制);新语义:头整体不匹配
  // 保持原文(宁裸显不吞正文),protect 孤儿头兜底断其后 URL 防级联(见形态⑦组)。
  assert.equal(ranges.length, 1,
    JSON.stringify(ranges.map(r => text.slice(r.start, r.end))));
  // 命中区间必须不含中间正文(贪婪跨配会把中间正文吞进标签)
  for (const r of ranges) {
    const seg = text.slice(r.start, r.end);
    assert.ok(!seg.includes('正文仍存'), `区间不应吞中间正文: ${seg.slice(0, 30)}`);
  }
  assert.ok(ranges.some(r => r.citeId === 'web:aaa'), '第二个注记应命中池');
});

test('R7 protect 圆括号:（来源：X, URL）内 URL 注入 ZWSP(autolink 防护覆盖圆括号形态)', () => {
  const raw = `数据（来源：示例平台, ${U}）显示。`;
  const out = protectSourceMarkUrls(raw);
  assert.ok(out.includes(`https:${ZW}//`), '圆括号注记内 scheme 应被打断');
  assert.ok(out.includes(`www${ZW}.`), '圆括号注记内 www. 应被打断');
});

test('R8 端到端:protect 后(含 ZWSP)圆括号注记仍 95 精确命中池', () => {
  const text = protectSourceMarkUrls(`公司成立于2011年（来源：示例平台, ${U}），注册地杭州。`);
  assert.ok(text.includes(`https:${ZW}//`), '前提:已注入 ZWSP');
  const ranges = match(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:aaa');
});

test('R9 正文普通圆括号句(无冒号)不误匹配:「（来源见附录三）」原样零 range', () => {
  const text = `详细说明（来源见附录三）与（资料见附表）。`;
  const ranges = match(text);
  assert.equal(ranges.length, 0, '无冒号圆括号句不应被识别为注记');
});

/* ─── 2026-09-23 池空/失败占位角标(用户定案「点不开的溯源」):
 * 正文绝无「[提示：]」类文字;pool 空/失败时注记渲染成占位角标而非裸显。
 * 修复:buildSourceMarkMatchInline 增 placeholderWhenPoolEmpty 模式 ─── */
const PH = buildSourceMarkMatchInline([], { placeholderWhenPoolEmpty: true });

test('PH1 pool空+flag:（来源：X）注记 → placeholder 占位角标(不裸显不hide)', () => {
  const text = `根据公开工商信息（来源：示例平台A，企业信用档案编号00000000），经营范围涵盖。`;
  const ranges = PH(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, '');
  assert.equal(ranges[0].placeholder, true);
  assert.equal(ranges[0].hide, undefined);
  assert.equal(text.slice(ranges[0].start, ranges[0].end), '（来源：示例平台A，企业信用档案编号00000000）');
});

test('PH2 pool空+flag:URL 注记 → 外链角标(label=URL 前段去尾逗号;2026-10-08 优于占位)', () => {
  const ranges = PH(`数据（来源：示例平台, ${U}）显示。`);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].href, U, 'URL 自包含不依赖池,池空也给可点链接(不裸显不占位)');
  assert.equal(ranges[0].label, '示例平台');
});

test('PH3 pool空+flag:跨章指代伪来源 → hide(不制造假角标)', () => {
  const ranges = PH('综合前述分析[来源：第二章]，风险可控。');
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].hide, true);
  assert.equal(ranges[0].placeholder, undefined);
});

test('PH4 pool空+flag:同上无前序 → hide', () => {
  const ranges = PH('[来源：同上]该企业无公开数据。');
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].hide, true);
});

test('PH5 默认(无flag)pool空 → return [](既有行为零回归)', () => {
  assert.deepEqual(buildSourceMarkMatchInline([])('任意[来源：x]文本'), []);
});

test('PH6 池非空+flag:正常匹配(flag 不影响非空池)', () => {
  const ranges = buildSourceMarkMatchInline(pool, { placeholderWhenPoolEmpty: true })(`营收[来源：${U}]增长。`);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:aaa');
  assert.equal(ranges[0].placeholder, undefined);
});

/* ─── 2026-09-28 示例通信A会话 demo_tenant_012 提前闭合根修(形态⑦/级联):
 * 标签含成对全角/半角括号(「（制造业）」「（2026年第6期）」「_(disambiguation)」)的注记在
 * 旧正则下于内层 ） 处提前闭合——头被消费(hide),`, url]` 尾巴裸漏且落在 protect 覆盖之外;
 * 裸尾巴 URL 起 remarkGfm autolink 连吞 126~183 字无空白正文+下一条注记头(级联:下一条
 * 本来完好的注记整条裸漏,4 章 5 处提前闭合引发 9 处用户可见泄漏)。
 * 修复三件套:①LABEL_UNIT 平衡成对括号前置消化;②闭括号与开括号家族配对(跨族不闭合);
 * ③protect 孤儿头兜底(区间重写)。 ─── */
const FZ = 'https://www.example.gov.cn/statistics/standard-classification.htm';
const WIKI = 'https://example-wiki.org/wiki/ExampleVendorA_(disambiguation)';

test('形态⑦:标签含成对全角括号「（2026年第6期）」→ 整条识别,闭合落真 ] 不提前', () => {
  const it = item('web:hw1', FZ, 'www.example.gov.cn');
  const m2 = buildSourceMarkMatchInline([it]);
  const mark = `[来源：示例统计手册（2026年第6期）, ${FZ}]`;
  const text = `签约项目${mark}落地。`;
  const ranges = m2(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:hw1');
  assert.equal(ranges[0].hide, undefined);
  assert.equal(text.slice(ranges[0].start, ranges[0].end), mark,
    '区间应覆盖整条注记(旧正则在内层 ） 提前闭合,尾巴 `, url]` 裸漏)');
});

test('形态⑦:URL 内半角成对括号 _(disambiguation) 经平衡单元消化 → 95 精确命中', () => {
  const it = item('web:hw2', WIKI, 'example-wiki.org');
  const m2 = buildSourceMarkMatchInline([it]);
  const text = `命名歧义页[来源：示例百科 示例通信A消歧义页, ${WIKI}]说明。`;
  const ranges = m2(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:hw2');
});

test('形态⑦:未配对开括号注记 [来源：A（B, url] 回溯普通路径吞到 ] —— 旧口径保持', () => {
  // 开括号无配对 ）:平衡单元失败 → plain 允许开括号继续吞到家族闭括号——与旧版行为一致
  const text = `分类[来源：国民经济行业分类（GB/T 4754-2017, ${U}]明确。`;
  const ranges = match(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:aaa');
  assert.equal(text.slice(ranges[0].start, ranges[0].end),
    `[来源：国民经济行业分类（GB/T 4754-2017, ${U}]`);
});

test('形态⑦:嵌套开括号 X（注（内）外 回溯次级平衡对 → 整条吞到 ] (旧版在内层 ） 提前闭合)', () => {
  const text = `说明[来源：文件（注（内）外, ${U}]完成。`;
  const ranges = match(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:aaa');
  assert.equal(text.slice(ranges[0].start, ranges[0].end), `[来源：文件（注（内）外, ${U}]`);
});

test('形态⑦:跨族闭括号残缺头不再提前闭合——头保持原文不吞正文,后续完好注记正常角标', () => {
  // [来源：X）(方括号开、全角圆括号闭)=不合法形态:两正则均不匹配 → 头保持原文
  // (宁裸显不吞正文),protect 孤儿头兜底断其后 URL 防级联(见下方 protect 组)
  const text = `甲[来源：残缺注记）中间正文${U}乙[来源：完好注记, ${U2}]丙。`;
  const ranges = match(text);
  for (const r of ranges) {
    const seg = text.slice(r.start, r.end);
    assert.ok(!seg.includes('中间正文'), `区间不应吞中间正文: ${seg.slice(0, 30)}`);
  }
  assert.ok(ranges.some(r => r.citeId === 'web:bbb' && text.slice(r.start, r.end) === `[来源：完好注记, ${U2}]`),
    '完好注记应整条命中');
});

test('形态⑦ protect:成对括号注记整条覆盖(旧 protect 在内层 ） 截断,尾巴 URL 裸奔成级联起点)', () => {
  const raw = `产业协同[来源：示例统计手册（2026年第6期）, ${FZ}]落地。`;
  const out = protectSourceMarkUrls(raw);
  assert.ok(out.includes(`https:${ZW}//www${ZW}.example.gov.cn`), '整条注记(含括号段)内 URL 应被打断');
  assert.equal(protectSourceMarkUrls(out), out, '幂等');
});

test('形态⑦ protect:孤儿头兜底——两正则都不匹配的残缺头,头→行尾整段断链防级联', () => {
  // 旧 protect 对残缺头后内容零覆盖:头后裸 URL 起 autolink 无空白连吞正文到下一条
  // 注记头,把本来完好的注记撕碎(示例通信A会话 126~183 字级联实证)。新:孤儿头→行尾
  // (行内截到下一条整条注记前)整段断链,下一条完好注记自身仍被 protect 覆盖。
  const raw = `甲[来源：残缺注记）中间正文无空白${U}乙[来源：完好注记, ${U2}]丙。`;
  const out = protectSourceMarkUrls(raw);
  assert.ok(out.includes(`https:${ZW}//www${ZW}.example-vendor-a.com`), '孤儿头行内 URL 应被打断(断级联)');
  assert.ok(out.includes(`https:${ZW}//finance.finance.example.com.cn`), '下一条完好注记 URL 仍被 protect 覆盖(U2 无 www,仅 scheme 断点)');
  assert.ok(out.includes('中间正文无空白'), '正文非 URL 文本不动');
  assert.equal(protectSourceMarkUrls(out), out, '幂等');
});

test('形态⑦ protect:残缺头行内无 URL 时零触碰(兜底只在有断链需要时生效)', () => {
  const raw = `如[来源：残缺注记）所述,正文无链接。`;
  assert.equal(protectSourceMarkUrls(raw), raw);
});

/* ─── 2026-09-28 全量会话扫描(76 会话/509 章/8475 注记)唯一真泄漏根修(形态⑧/包裹壳):
 * demo_tenant_009 ch2 模型产出嵌套包裹注记「（数据来源：[来源：A, u1]、[来源：B, u2]、
 * [来源：C, u3]）」——外层头因标签含 ] 在普通类截断+闭括号族对不上分隔顿号而整体不匹配,
 * 内层注记各自角标后,外层「（数据来源：」+分隔顿号+「）」以明文残留正文(区间剥离后
 * 缝合伪影恰为「（数据来源：、、」,fleet 扫描 lh=1 即此形态)。
 * 修复=包裹头剥壳:主循环未覆盖的头,向后走「已产出区间+纯分隔符」到同族闭括号,全程
 * 无其它裸内容才认定壳,头/分隔/尾括号逐段 hide(内层角标保留,用户可见=纯角标序列)。 ─── */

test('形态⑧:嵌套包裹注记外层壳剥离——内层角标保留,「（数据来源：」头与「）」尾不再裸显', () => {
  // 真实形态(demo_tenant_009 ch2 股东表下方,内层注记顿号分隔)
  const mark = `（数据来源：[来源：示例财经门户A, ${U}]、[来源：示例财经门户B, ${U2}]）`;
  const text = `示例高管持股0.34%。\n\n${mark}\n\n**股权穿透路径**。`;
  const ranges = match(text);
  // 内层两条注记各自整条命中池
  assert.ok(ranges.some(r => r.citeId === 'web:aaa' && text.slice(r.start, r.end) === `[来源：示例财经门户A, ${U}]`),
    '内层注记1应整条命中');
  assert.ok(ranges.some(r => r.citeId === 'web:bbb' && text.slice(r.start, r.end) === `[来源：示例财经门户B, ${U2}]`),
    '内层注记2应整条命中');
  // 外层壳(头+顿号+尾括号)逐段 hide
  const headStart = text.indexOf('（数据来源：');
  const hides = ranges.filter(r => r.hide);
  assert.ok(hides.some(r => r.start === headStart && r.end === headStart + '（数据来源：'.length),
    '包裹头应有独立 hide 区间(修复前裸显)');
  assert.ok(hides.some(r => text.slice(r.start, r.end) === '）'), '尾括号应 hide');
  assert.ok(hides.some(r => text.slice(r.start, r.end) === '、'), '分隔顿号应 hide');
  // fleet 判据:扣区间后 leftover 零注记头
  const mask = new Array(text.length).fill(true);
  for (const r of ranges) for (let i = r.start; i < r.end; i++) mask[i] = false;
  const leftover = text.split('').filter((_, i) => mask[i]).join('');
  assert.ok(!/[\[〔（(]\s*(?:数据|资料)?来源\s*[:：]/.test(leftover), 'leftover 零注记头(fleet lh=0)');
});

test('形态⑧:protect 后(内层 URL 含 ZWSP)剥壳仍成立——offset 与渲染文本同串对齐', () => {
  const mark = `（数据来源：[来源：示例财经门户A, ${U}]、[来源：示例财经门户B, ${U2}]）`;
  const text = `示例高管持股0.34%。\n\n${mark}\n\n**股权穿透路径**。`;
  const prot = protectSourceMarkUrls(text);
  const ranges = match(prot);
  const mask = new Array(prot.length).fill(true);
  for (const r of ranges) for (let i = r.start; i < r.end; i++) mask[i] = false;
  const leftover = prot.split('').filter((_, i) => mask[i]).join('');
  assert.ok(!/[\[〔（(]\s*(?:数据|资料)?来源\s*[:：]/.test(leftover), 'protect 后 leftover 仍零注记头');
});

test('形态⑧:三条内层注记(实证原形)+空壳「（数据来源：）」整段剥离(正文绝无提示文字)', () => {
  const mark = `（数据来源：[来源：示例财经门户A, ${U}]、[来源：示例财经门户B, ${U2}]、[来源：示例财经, ${U2}]）`;
  const text = `前文。\n\n${mark}\n\n（数据来源：）\n\n后文。`;
  const ranges = match(text);
  assert.equal(ranges.filter(r => r.citeId).length, 3, '三条内层注记各自角标');
  const mask = new Array(text.length).fill(true);
  for (const r of ranges) for (let i = r.start; i < r.end; i++) mask[i] = false;
  const leftover = text.split('').filter((_, i) => mask[i]).join('');
  assert.ok(!/[\[〔（(]\s*(?:数据|资料)?来源\s*[:：]/.test(leftover), 'leftover 零注记头');
  assert.ok(!leftover.includes('、、'), '分隔顿号不应成对残留');
});

test('形态⑧:头后有裸内容(非纯壳)不误剥——「（数据来源：参考[1]）」正文保持原文', () => {
  // 「参考」不在任何区间:非包裹壳,放弃剥壳(宁裸显不吞正文,与孤儿头兜底同一纪律)
  const text = `正文。（数据来源：参考[1]）结尾。`;
  const ranges = match(text);
  const ck = text.indexOf('参考');
  assert.ok(!ranges.some(r => r.start <= ck && ck < r.end), '裸内容不应被吞');
});

/* ─── 评分规则2 通用域词剔除(2026-09-28 fleet 扫描待修项收口):标签「www.example-vendor-a.com」
 * 出词 www/com(≥3 字过线)命中池内任意含 com 域名 → 80 分错配到无关记录(角标 hover
 * 显示错误来源)。剔除通用域/协议词后,域名主体词(example-vendor-a)仍合法命中——
 * 「www.example-vendor-a.com」vs example-vendor-a.com 记录靠 example-vendor-a 词不受伤。 ─── */

test('评分2:通用域词不再错配——「www.example-vendor-a.com」标签不命中 finance.finance.example.com.cn 记录', () => {
  // 池内无对应记录:旧规则 com 词 80 分错配到无关记录(任意含 com 域名);修复后无信号 → hide(宁剥勿错配)
  const m2 = buildSourceMarkMatchInline([item('web:other', U2, 'finance.finance.example.com.cn')]);
  const ranges = m2(`架构[来源：www.example-vendor-a.com]说明。`);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].hide, true, '通用词 www/com 不得作为 80 分信号错配到无关记录');
});

test('评分2:域名主体词仍命中——「www.example-vendor-a.com」标签靠 example-vendor-a 词 80 分命中 example-vendor-a.com 记录', () => {
  const ranges = match(`报道[来源：www.example-vendor-a.com]增长。`);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:aaa');
  assert.equal(ranges[0].hide, undefined);
});

/* ─── 2026-10-08 外链降级 + 成对方括号(客户报障「下载件有角标、前端没链接」治本):
 * 注记自带 URL 但池未命中/池空 → 外链角标(href,点击开原文),与导出件
 * ReportSourceAppendix 的 URL 角标同语义;KB 材料注记(材料 kb-xxx/[KB],含带 URL)
 * 不降级维持隐藏(「只管 web 搜索的」口径)。标签单元补成对方括号:KB/行情注记
 * 内嵌「[KB]」「[行情]」不再在内层 ] 提前闭合留尾巴。 ─── */

test('外链降级:池未命中但注记自带 URL → href 外链角标(不 hide)', () => {
  const ranges = match(`营收[来源：示例财经媒体A, https://news.example.com/2026/0824/1009520.shtml]增长。`);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].hide, undefined);
  assert.equal(ranges[0].href, 'https://news.example.com/2026/0824/1009520.shtml');
  assert.equal(ranges[0].label, '示例财经媒体A');
});

test('外链降级:池命中优先走溯源卡(href 不出场)', () => {
  const ranges = match(`营收[来源：页面标题, ${U}]增长。`);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'web:aaa');
  assert.equal(ranges[0].href, undefined);
});

test('外链降级:「同上」继承上一个外链角标(无池可继时)', () => {
  const ranges = match(`甲[来源：示例财经媒体A, https://news.example.com/a]高，乙[来源：同上]稳。`);
  assert.equal(ranges.length, 2);
  assert.equal(ranges[0].href, 'https://news.example.com/a');
  assert.equal(ranges[1].href, 'https://news.example.com/a');
  assert.equal(ranges[1].hide, undefined);
});

test('外链降级:池空 + placeholder 模式,URL 注记 → 外链角标(优于占位灰胶囊)', () => {
  const m2 = buildSourceMarkMatchInline([], { placeholderWhenPoolEmpty: true });
  const ranges = m2(`营收[来源：示例财富网, https://finance.example.com/a/x]增长，声誉[来源：示例平台A]良好。`);
  assert.equal(ranges.length, 2);
  assert.equal(ranges[0].href, 'https://finance.example.com/a/x');
  assert.equal(ranges[0].placeholder, undefined);
  // 无 URL 注记仍走占位角标(2026-09-23 用户定案语义零漂移)
  assert.equal(ranges[1].placeholder, true);
  assert.equal(ranges[1].href, undefined);
});

test('外链降级:KB 材料注记(材料 kb:demo_xxx,含带 URL 形态)不降级,维持隐藏', () => {
  const ranges = match(`甲[来源：材料 kb:demo_001]乙[来源：材料kb:demo_002, https://www.example.org/x]丙。`);
  assert.equal(ranges.length, 2);
  assert.equal(ranges[0].hide, true);
  assert.equal(ranges[1].hide, true);
  assert.equal(ranges[1].href, undefined);
});

test('方括号对:信贷 KB 注记内嵌「[KB]」整条消化不留尾巴(2026-10-08 与后端同步)', () => {
  const text = `乙[来源：04-24 检索到 [KB] 示例信贷机构信贷产品大全资料整合分析]。`;
  const ranges = match(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].hide, true);
  // 区间覆盖整条注记(含内层 [KB] 对),尾巴零残留
  assert.equal(
    text.slice(ranges[0].start, ranges[0].end),
    '[来源：04-24 检索到 [KB] 示例信贷机构信贷产品大全资料整合分析]',
  );
});

test('方括号对:行情注记内嵌多对「[DEMO000]…[行情]」整条消化', () => {
  const text = `丁[来源：04-24 检索到 [DEMO000]...[第277页]...[第277页]个记录, [行情] 行情]。`;
  const ranges = match(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].hide, true);
  assert.equal(
    text.slice(ranges[0].start, ranges[0].end),
    '[来源：04-24 检索到 [DEMO000]...[第277页]...[第277页]个记录, [行情] 行情]',
  );
});

test('方括号对回归:相邻两条注记不被跨吞(平衡单元只认一层成对)', () => {
  const text = `甲[来源：${U}]正文[来源：页面标题, ${U2}]乙。`;
  const ranges = match(text);
  assert.equal(ranges.length, 2);
  assert.equal(ranges[0].citeId, 'web:aaa');
  assert.equal(ranges[1].citeId, 'web:bbb');
});

/* ─── 跨章指代伪来源:一律静默剥离(2026-10-14 回退 10-08「可点滚章」——正文出现
 * 「…敏感第五章。」式悬空链接观感差,用户拍板改回不显示;导出件 ReportSourceAppendix
 * 同语义剥离,教学层 prompt-config 同步删禁)。 ─── */

test('跨章互引注记一律隐藏(带章题形态同剥)', () => {
  const ranges = match(`风险详见[来源：前序章节第三章]与[来源：第一章 客户基本情况分析]。`);
  assert.equal(ranges.length, 2);
  assert.equal(ranges[0].hide, true);
  assert.equal(ranges[1].hide, true);
});

test('章不存在(第九章)同样隐藏——本就无章可链', () => {
  const ranges = match(`甲[来源：前述第九章]乙。`);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].hide, true);
});

test('中文数字章号形态(十一/二十/两)覆盖:均识别为跨章指代并隐藏', () => {
  const ranges = match(`甲[来源：第十一章]乙[来源：第二十章]丙[来源：第二章]。`);
  assert.equal(ranges.length, 3);
  for (const r of ranges) assert.equal(r.hide, true);
});

test('池空 + placeholder 模式:章互引仍隐藏(占位角标只给真来源注记)', () => {
  const m2 = buildSourceMarkMatchInline([], { placeholderWhenPoolEmpty: true });
  const ranges = m2(`详见[来源：第三章]，另见[来源：示例平台A]。`);
  assert.equal(ranges.length, 2);
  assert.equal(ranges[0].hide, true);
  assert.equal(ranges[1].placeholder, true);
});

/* ─── 2026-10-10 KB 材料注记 cid 直配:写手引用 KB 检索材料时按教学指令带上
 * 材料标注的 ｜kb:cid(prompt-config citation_rules 铁律),标签含 cid → 按citeId
 * 精确命中池内 kb 记录(100 分,优先于材料名前缀 55 分模糊——同材料多 chunk 记录
 * 模糊匹配取落库最早条是碰运气,cid 是检索标注自带的确定性标识)。
 * 背景:示例生物医药公司投价会话 demo_tenant_028 实证写手注记 90% 为描述性
 * [来源：招股书第五节](无 cid 无 URL)→ 前端全通道不命中静默剥离 → 「章里溯源
 * 不显示」根因之一;KB 材料行自带可寻址标注,教学层+直配层双向补齐。 ─── */

const KB_DOC = '示例市示例生物医药公司招股说明书（示例稿）';
function kbItem(citeId: string, docName: string): CitationItem {
  return {
    citeId, source: 'kb', sourceName: docName, snippet: '重组人血清白蛋白……',
    link: '', domain: '', title: docName,
  } as CitationItem;
}
const kbPool = [
  kbItem('kb:demo_001', KB_DOC), kbItem('kb:demo_002', KB_DOC), kbItem('kb:demo_003', KB_DOC),
  item('web:aaa', U, 'example-vendor-a.com'),
];
const kbMatch = buildSourceMarkMatchInline(kbPool);

test('KB直配:标签带 ｜kb:demo_001 → citeId=kb:demo_001 精确角标(非模糊碰运气)', () => {
  const text = `毛利率分别为66.12%[来源：${KB_DOC}｜kb:demo_001]。`;
  const ranges = kbMatch(text);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].citeId, 'kb:demo_001');
  assert.equal(ranges[0].hide, undefined);
});

test('KB直配:同材料不同 chunk cid 各自命中(demo_001/demo_002 不串)', () => {
  const text = `产能数据[来源：${KB_DOC}｜kb:demo_002]与工艺数据[来源：${KB_DOC}｜kb:demo_003]。`;
  const ranges = kbMatch(text);
  assert.equal(ranges.length, 2);
  assert.equal(ranges[0].citeId, 'kb:demo_002');
  assert.equal(ranges[1].citeId, 'kb:demo_003');
});

test('KB直配:hover 标签剥掉 ｜kb:cid 尾巴只显示材料名', () => {
  const text = `毛利率66.12%[来源：${KB_DOC}｜kb:demo_001]。`;
  const ranges = kbMatch(text);
  assert.equal(ranges.length, 1);
  assert.ok(!/kb[:：]/.test(ranges[0].label || ''), `label 不应含 cid 残留: ${ranges[0].label}`);
});

test('KB直配:cid 不在池内(kb:999) → 不误标,回落模糊通道(此池无命中则隐藏)', () => {
  const text = `某数据[来源：${KB_DOC}｜kb:999]。`;
  const ranges = kbMatch(text);
  assert.equal(ranges.length, 1);
  if (ranges[0].citeId) {
    // 3b 文档名前缀(≥10字)可能命中池内同材料记录——允许,但绝不能错配 web 记录
    assert.ok(ranges[0].citeId.startsWith('kb:'), `cid 未命中时应回落 kb 模糊或隐藏, got ${ranges[0].citeId}`);
  } else {
    assert.equal(ranges[0].hide, true);
  }
});

test('KB直配:半角竖线 |kb:demo_001 与全角冒号 kb：demo_001 同认', () => {
  const text = `甲[来源：${KB_DOC}|kb:demo_001]乙[来源：${KB_DOC}｜kb：demo_001]。`;
  const ranges = kbMatch(text);
  assert.equal(ranges.length, 2);
  assert.equal(ranges[0].citeId, 'kb:demo_001');
  assert.equal(ranges[1].citeId, 'kb:demo_001');
});

test('KB直配:纯描述性注记(招股书第五节,无 cid)行为零漂移(维持隐藏)', () => {
  const text = `毛利率66.12%[来源：招股书第五节]。`;
  const ranges = kbMatch(text);
  assert.equal(ranges.length, 1);
  // 现状语义:无 cid 无 URL,本池(kb 池 title=材料名,不含「招股书第五节」串)不命中 → hide
  assert.equal(ranges[0].hide, true);
});
