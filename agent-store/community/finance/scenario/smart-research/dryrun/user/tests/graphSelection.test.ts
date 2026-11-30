/**
 * graphSelection 回归测试（node --test 版，经 esbuild bundle 后执行）——
 * 2026-09-16 富文本会话（demo_tenant_027 形态）空图事故锁：
 *   ① 52 条 ADVISORY 失败链不得吃「失败豁免」挤掉各章通过代表（曾致图内 0 链）；
 *   ② 真红（硬门失败）链仍全部上图（豁免语义保留，超 cap 也不藏）；
 *   ③ EDD（无 severity 字段）选链行为零回归。
 * 运行：npm run test:graph（esbuild bundle → node --test）
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import { pickKeyChains, isAdvisoryFail, isAdvisoryRule, ddChainQuestion, ddRuleFaceCn, ddContentHeadline,
  ddChapterCn, ddSummaryShortOf, ddConclusionMetaLine, ddSideRegionHead, ddDepRangeLabel, conclSecondaryEntry,
  eddChainQuestion } from '@/components/writingKit/graphSelection';
import type { ExplainabilityChain } from '@/hooks/useExplainabilityGraph';

function chain(o: {
  id: string; chNum: number; fired: boolean; passed: boolean;
  rule?: Record<string, unknown>; sectionTitle?: string;
}): ExplainabilityChain {
  return {
    id: o.id, chNum: o.chNum, chapterId: `ch${o.chNum}`, skillName: `due-diligence-ch${o.chNum}`,
    sectionId: '1', sectionTitle: o.sectionTitle ?? '段1', rule: o.rule ?? {}, fired: o.fired, passed: o.passed,
    nodes: [], convergesTo: '',
  } as ExplainabilityChain;
}

/** 复现爆炸会话账目：8 章 × (1 通过 + 若干 ADVISORY 失败) + 3 未触发 = fired 104（52 过 + 52 adv 败）。 */
function explosionFixture(): ExplainabilityChain[] {
  const out: ExplainabilityChain[] = [];
  for (let ch = 1; ch <= 8; ch++) {
    out.push(chain({ id: `p${ch}`, chNum: ch, fired: true, passed: true, rule: { type: 'min_total_words' } }));
    for (let k = 0; k < 6; k++) {
      out.push(chain({ id: `a${ch}-${k}`, chNum: ch, fired: true, passed: false, rule: { type: 'key_points', severity: 'ADVISORY' } }));
    }
  }
  for (let k = 0; k < 3; k++) {
    out.push(chain({ id: `n${k}`, chNum: 3, fired: false, passed: false, rule: { type: 'word_count', severity: 'ADVISORY' } }));
  }
  return out;
}

test('爆炸形态:ADVISORY 失败链不吃豁免,各章通过代表仍上图(旧 bug 下 out 只剩 adv→图内 0 链)', () => {
  const picked = pickKeyChains(explosionFixture(), 12);
  assert.ok(picked.length >= 8, `8 章通过代表应全上图,实得 ${picked.length}`);
  assert.ok(picked.every((c) => !isAdvisoryFail(c)), '精选里不得混入 ADVISORY 失败链(红区不渲染,账目走折叠区全量)');
  assert.ok(picked.filter((c) => c.fired && c.passed).length >= 8, '每条都应是真判定的通过链');
});

test('爆炸形态:t_session 同款小账(3硬红+3advisory败)红链上图且在最前', () => {
  const cs = [
    chain({ id: 'h1', chNum: 1, fired: true, passed: false, rule: { type: 'min_total_words' } }),
    chain({ id: 'h4', chNum: 4, fired: true, passed: false, rule: { type: 'min_total_words' } }),
    chain({ id: 'a1', chNum: 1, fired: true, passed: false, rule: { type: 'forbidden', severity: 'advisory' } }),
    chain({ id: 'p5', chNum: 5, fired: true, passed: true, rule: { type: 'citation_density' } }),
  ];
  const picked = pickKeyChains(cs, 12);
  assert.equal(picked[0].id, 'h1', '真红链豁免且置顶(冲突可见)');
  assert.ok(picked.some((c) => c.id === 'p5'), '通过代表不被挤掉');
  assert.ok(!picked.includes(cs[2]), 'advisory 失败不上图(severity 大小写不敏感)');
});

test('红链超 cap 仍全部上图:硬门失败不限量豁免语义保留', () => {
  const cs = Array.from({ length: 14 }, (_, i) =>
    chain({ id: `h${i}`, chNum: (i % 8) + 1, fired: true, passed: false, rule: { type: 'min_total_words' } }));
  const picked = pickKeyChains(cs, 10);
  assert.equal(picked.length, 14, '真红 14 条不得被 cap=10 截断');
});

test('EDD 形态零回归:无 severity 字段时失败=红=豁免,通过代表补足到 cap', () => {
  const cs = [
    chain({ id: 'f1', chNum: 4, fired: true, passed: false, rule: { type: 'field_equals' } }),
    ...Array.from({ length: 9 }, (_, i) => chain({ id: `p${i}`, chNum: (i % 9) + 1, fired: true, passed: true, rule: { type: 'field_equals' } })),
  ];
  const picked = pickKeyChains(cs, 10);
  assert.ok(!isAdvisoryRule(cs[0]), 'EDD 链无 severity → 非 advisory');
  assert.equal(picked[0].id, 'f1');
  assert.equal(picked.length, 10, '1 红 + 9 章代表(去重后)补足 cap');
});

test('未触发链不进精选;全量账目口径由调用方 scopeChains 承担', () => {
  const cs = [
    chain({ id: 'nf', chNum: 1, fired: false, passed: false, rule: { type: 'word_count' } }),
    chain({ id: 'p1', chNum: 1, fired: true, passed: true, rule: { type: 'word_count' } }),
  ];
  const picked = pickKeyChains(cs, 12);
  assert.deepEqual(picked.map((c) => c.id), ['p1']);
});

test('DD代表信息量优先:key_points/来源标注代表上位,章内首位字数链不再霸屏(2026-09-16用户反馈)', () => {
  const cs = [
    chain({ id: 'w1', chNum: 1, fired: true, passed: true, rule: { type: 'min_total_words' } }),
    chain({ id: 'k1', chNum: 1, fired: true, passed: true, rule: { type: 'key_points', severity: 'ADVISORY' } }),
    chain({ id: 's2', chNum: 2, fired: true, passed: true, rule: { type: 'word_count' } }),
    chain({ id: 'a2', chNum: 2, fired: true, passed: true, rule: { type: 'source_annotation', severity: 'ADVISORY' } }),
  ];
  const picked = pickKeyChains(cs, 12);
  assert.ok(picked.some((c) => c.id === 'k1'), 'ch1 代表=key_points（内容性最强）');
  assert.ok(!picked.some((c) => c.id === 'w1'), '有更内容化代表时字数链不占槽');
  assert.ok(picked.some((c) => c.id === 'a2'), 'ch2 代表=source_annotation 优先于 word_count');
  assert.ok(!picked.some((c) => c.id === 's2'));
});

test('章内只有字数链通过时代表仍是它(无米之炊不缺席)', () => {
  const cs = [
    chain({ id: 'w1', chNum: 1, fired: true, passed: true, rule: { type: 'min_total_words' } }),
    chain({ id: 'k1', chNum: 1, fired: true, passed: false, rule: { type: 'key_points', severity: 'ADVISORY' } }),
  ];
  const picked = pickKeyChains(cs, 12);
  assert.ok(picked.some((c) => c.id === 'w1'), 'advisory 失败不可当代表,字数通过链兜底');
});

test('EDD 零diff锁:未知规则类型(field_equals/llm_judge)代表=原序首条通过链', () => {
  const cs = [
    chain({ id: 'e1', chNum: 3, fired: true, passed: true, rule: { type: 'field_equals' } }),
    chain({ id: 'e2', chNum: 3, fired: true, passed: true, rule: { type: 'llm_judge' } }),
  ];
  const picked = pickKeyChains(cs, 10);
  assert.deepEqual(picked.map((c) => c.id), ['e1'], 'EDD 链型全 0 分→稳定取首条=旧行为');
});

// ═══ 红墙复发回归锁（2026-09-20 示例科技真会话）：账1 !612 把合成/声明规则 severity
// 统一改合法值 "hint"（旧值 "ADVISORY" 非 Severity 枚举已废）——前端豁免判定必须两代
// 词表都认，只认旧值 = 40 条 hint 级引导偏离全渲染红色失败链 + 计入「失败 N」+ 占红槽。

test('回归锁:severity=hint(账1 合法词表)失败链必须归琥珀账目,不得进红区', () => {
  assert.equal(isAdvisoryRule(chain({ id: 'h', chNum: 1, fired: true, passed: false, rule: { type: 'word_count', severity: 'hint' } })), true, 'hint=写作引导级');
  assert.equal(isAdvisoryRule(chain({ id: 'h2', chNum: 1, fired: true, passed: false, rule: { type: 'word_count', severity: 'HINT' } })), true, '大小写不敏感');
  assert.equal(isAdvisoryFail(chain({ id: 'h3', chNum: 1, fired: true, passed: false, rule: { type: 'word_count', severity: 'hint' } })), true, 'hint 失败=引导偏离账目');
  assert.equal(isAdvisoryRule(chain({ id: 'f', chNum: 1, fired: true, passed: false, rule: { type: 'min_total_words' } })), false, '硬门(无 severity)仍=红口径');
  assert.equal(isAdvisoryRule(chain({ id: 'w', chNum: 1, fired: true, passed: false, rule: { type: 'citation_density', severity: 'warning' } })), false, 'warning 非引导级');
});

test('回归锁:示例科技形态(8章 word_count:hint 失败+硬门通过)hint 链不占红槽,各章=通过代表', () => {
  const cs: ExplainabilityChain[] = [];
  for (let ch = 1; ch <= 8; ch++) {
    cs.push(chain({ id: `wc${ch}`, chNum: ch, fired: true, passed: false, rule: { type: 'word_count', severity: 'hint', min: 200, max: 400 } }));
    cs.push(chain({ id: `mt${ch}`, chNum: ch, fired: true, passed: true, rule: { type: 'min_total_words', min: 1500 } }));
  }
  const picked = pickKeyChains(cs, 12, { oneRepPerChapter: true });
  assert.equal(picked.length, 8, '8 章各一槽');
  assert.ok(picked.every((c) => !isAdvisoryFail(c)), 'hint 失败链不进图内(红区不渲染)');
  assert.ok(picked.every((c) => c.passed), '各章槽位=通过代表(hint 失败不占槽)');
});


// ---- !567 发动点实例化问句（2026-09-16 用户反馈：静态「字数在要求区间？」类问句看不出这条链查什么，接收方无收获） ----

test('DD问句带实例数字:章字数下限/段区间/密度阈值各自从规则参数取', () => {
  assert.match(ddChainQuestion(chain({ id: 'm', chNum: 5, fired: true, passed: true, rule: { type: 'min_total_words', min: 1500 } })) ?? '', /1500\s*字起线/);
  assert.match(ddChainQuestion(chain({ id: 'w', chNum: 1, fired: true, passed: true, rule: { type: 'word_count', min: '200', max: '400' } })) ?? '', /200\s*[–-]\s*400\s*字/);
  assert.match(ddChainQuestion(chain({ id: 'd', chNum: 2, fired: true, passed: true, rule: { type: 'citation_density', min_density: 1.0 } })) ?? '', /每千字至少\s*1\s*条/);
  assert.equal(ddChainQuestion(chain({ id: 's', chNum: 3, fired: true, passed: true, rule: { type: 'source_annotation' } })), '每处数据都标了来源？');
});

test('DD问句取真实内容:要点前2项+计数、禁语取最短真词+计数(长条款句不当门面)', () => {
  const q = ddChainQuestion(chain({ id: 'k', chNum: 1, fired: true, passed: true, rule: {
    type: 'key_points', key_points: ['注册资本', '成立日期', '经营范围', '注册地址'],
  } })) ?? '';
  assert.ok(q.includes('注册资本') && q.includes('成立日期') && /共\s*4\s*项/.test(q), `要点问句应含前2项+计数: ${q}`);
  assert.ok(!q.includes('经营范围'), '前2项之外的要点不进问句');
  const fq = ddChainQuestion(chain({ id: 'f', chNum: 4, fired: true, passed: true, rule: {
    type: 'forbidden', forbidden: ['禁止杜撰素材未有的数据与事实：正文中的数据与事实必须出自本次检索素材', '信用等级', '授信建议'],
  } })) ?? '';
  assert.ok(fq.includes('「信用等级」'), `禁语问句用最短真词: ${fq}`);
  assert.ok(!fq.includes('禁止杜撰'), '长条款句不得进问句门面');
  assert.match(fq, /等共\s*3\s*项/);
});

test('DD问句缺参兜底:空列表/未知型返回 undefined 走既有静态映射(EDD 零碰)', () => {
  assert.equal(ddChainQuestion(chain({ id: 'x', chNum: 1, fired: true, passed: true, rule: { type: 'key_points', key_points: [] } })), undefined);
  assert.equal(ddChainQuestion(chain({ id: 'y', chNum: 1, fired: true, passed: true, rule: { type: 'field_equals', field: 'MAR_STTN_CD' } })), undefined);
  assert.equal(ddChainQuestion(chain({ id: 'z', chNum: 1, fired: true, passed: true, rule: { type: 'word_count' } })), undefined, '缺 min/max 不出半截问句');
  assert.equal(ddRuleFaceCn({ type: 'min_total_words', min: 3000 }), '全章≥3000字');
  assert.equal(ddRuleFaceCn({ type: 'word_count', min: '200', max: '400' }), '200–400字/段');
  assert.equal(ddRuleFaceCn({ type: 'citation_density', min_density: 2.5 }), '≥2.5条/千字');
  assert.equal(ddRuleFaceCn({ type: 'llm_judge', judgment: 'x' }), undefined, '非 DD 型不出中文参数行');
});

test('跨章问句去重:八章同款引用密度时轮转到禁语/章字数问句,全撞后允许复用(主会话无聊态根治)', () => {
  const cs: ExplainabilityChain[] = [];
  for (let ch = 1; ch <= 8; ch++) {
    cs.push(chain({ id: `c${ch}`, chNum: ch, fired: true, passed: true, rule: { type: 'citation_density', min_density: 1.0 } }));
    cs.push(chain({ id: `f${ch}`, chNum: ch, fired: true, passed: true, rule: { type: 'forbidden', forbidden: ['信用等级', '信用评级', '授信建议'] } }));
    cs.push(chain({ id: `m${ch}`, chNum: ch, fired: true, passed: true, rule: { type: 'min_total_words', min: 1500 } }));
  }
  const picked = pickKeyChains(cs, 12);
  const qs = picked.map((c) => ddChainQuestion(c));
  assert.match(String(qs[0]), /每千字至少 1 条/, 'ch1=最高型引用密度');
  assert.match(String(qs[1]), /禁用表述/, 'ch2 轮转到禁语(同款引用问句已占位)');
  assert.match(String(qs[2]), /1500 字起线/, 'ch3 轮转到章字数');
  assert.match(String(qs[3]), /每千字至少 1 条/, '全撞后允许复用最高型');
  assert.equal(new Set(qs.slice(0, 3)).size, 3, '前三章问句互不相同(观众所见不再同款)');
});

test('红链问句先占池:通过代表不与图内红链问句同屏重复', () => {
  const cs = [
    chain({ id: 'r', chNum: 1, fired: true, passed: false, rule: { type: 'min_total_words', min: 1500 } }),
    chain({ id: 'm', chNum: 1, fired: true, passed: true, rule: { type: 'min_total_words', min: 1500 } }),
    chain({ id: 'c', chNum: 1, fired: true, passed: true, rule: { type: 'citation_density', min_density: 1.0 } }),
  ];
  const picked = pickKeyChains(cs, 10);
  assert.ok(picked.some((x) => x.id === 'r'), '红链上图');
  assert.ok(picked.some((x) => x.id === 'c'), '红已占「1500字起线」问句→代表取引用密度不复读');
  assert.ok(!picked.some((x) => x.id === 'm'));
});

test('一章一个发动点(DD collapse):有红=红占本章槽不补代表;EDD 默认形态红+代表并列不变', () => {
  const cs = [
    chain({ id: 'r1', chNum: 1, fired: true, passed: false, rule: { type: 'min_total_words', min: 1500 } }),
    chain({ id: 'c1', chNum: 1, fired: true, passed: true, rule: { type: 'citation_density', min_density: 1.0 } }),
    chain({ id: 'c2', chNum: 2, fired: true, passed: true, rule: { type: 'citation_density', min_density: 1.0 } }),
    chain({ id: 'a2', chNum: 2, fired: true, passed: false, rule: { type: 'forbidden', severity: 'ADVISORY', forbidden: ['信用等级'] } }),
  ];
  const collapsed = pickKeyChains(cs, 12, { oneRepPerChapter: true });
  assert.deepEqual(collapsed.map((c) => c.id).sort(), ['c2', 'r1'], 'ch1=红占槽(代表c1不补位)、ch2=代表(advisory失败不占槽不判红)');
  const legacy = pickKeyChains(cs, 12);
  assert.deepEqual(legacy.map((c) => c.id).sort(), ['c1', 'c2', 'r1'], '默认(EDD)形态:红豁免+各章代表=旧行为逐位一致');
});

// ---- !569 内容门面行（2026-09-16 用户反馈三：发动点要先说清「准备写什么内容/查了什么来支撑」） ----

test('内容门面行=拟写「真节题」·查N源:N 从输入节点「N 条来源」检索池计数正则取', () => {
  const c = {
    ...chain({ id: 'h', chNum: 1, fired: true, passed: true, rule: { type: 'min_total_words', min: 1500 } }),
    sectionTitle: '企业基本情况',
    nodes: [{ layer: 0, v: '1=65 条来源（会话共享检索池，未分章）：Web 搜索「示例科技有限公司…」' }],
  } as unknown as ExplainabilityChain;
  assert.equal(ddContentHeadline(c), '拟写「企业基本情况」·查65源');
});

test('账3/§11#7分章新文案:「N 条本章来源（另有 M 条会话共享池）」N 仍取到,门面行不断粮', () => {
  const c = {
    ...chain({ id: 'h2', chNum: 5, fired: true, passed: true, rule: { type: 'citation_density', min_density: 1 } }),
    sectionTitle: '客户分类',
    nodes: [{ layer: 0, v: '5=3 条本章来源（另有 1 条会话共享池，未分章）：示例财经网；示例财经' }],
  } as unknown as ExplainabilityChain;
  assert.equal(ddContentHeadline(c), '拟写「客户分类」·查3源');
});

test('内容门面行门控:EDD 型 undefined;无来源计数不编数;合成占位节题「段N」不出行;长节题省略号收口', () => {
  const mk = (over: Record<string, unknown>, rule: Record<string, unknown>) => ({
    ...chain({ id: 'x', chNum: 1, fired: true, passed: true, rule }),
    nodes: [{ layer: 0, v: '2=115 条来源（会话共享检索池…' }],
    ...over,
  }) as unknown as ExplainabilityChain;
  assert.equal(ddContentHeadline(mk({ sectionTitle: '婚姻状况' }, { type: 'field_equals' })), undefined, 'EDD 型零碰');
  const noSrc = {
    ...chain({ id: 'x', chNum: 5, fired: true, passed: true, rule: { type: 'citation_density', min_density: 1 } }),
    sectionTitle: '业务机会', nodes: [],
  } as unknown as ExplainabilityChain;
  assert.equal(ddContentHeadline(noSrc), '拟写「业务机会」', '取不到来源数只留节题,不编造计数');
  assert.equal(ddContentHeadline(mk({ sectionTitle: '段2' }, { type: 'word_count' })), undefined, '合成占位节题无信息量不出行');
  assert.equal(ddContentHeadline(mk({ sectionTitle: '股东结构与实际控制人名单' }, { type: 'key_points' })),
    '拟写「股东结构与实际控…」·查115源', '节题>8字取前8字+省略号收口');
});

// ═══ 账4（2026-09-19）：origin/诚实文案 EDD 口径全参数化——DD 前端纯函数组 ═══

test('ddChapterCn:中文数字 1-10/11-19/20-99/越界回退', () => {
  assert.equal(ddChapterCn(1), '一');
  assert.equal(ddChapterCn(9), '九');
  assert.equal(ddChapterCn(10), '十');
  assert.equal(ddChapterCn(11), '十一');
  assert.equal(ddChapterCn(19), '十九');
  assert.equal(ddChapterCn(20), '二十');
  assert.equal(ddChapterCn(21), '二十一');
  assert.equal(ddChapterCn(99), '九十九');
  assert.equal(ddChapterCn(0), '0', '非正整数回退原样');
  assert.equal(ddChapterCn(100), '100', '超界回退原样');
});

test('ddSummaryShortOf:结论节点 k 提「第N章」短标签;不匹配回全文;空回「汇总章」', () => {
  assert.equal(ddSummaryShortOf('第五章 综合信用风险分析'), '第五章');
  assert.equal(ddSummaryShortOf('第十一章 金融需求分析'), '第十一章');
  assert.equal(ddSummaryShortOf('ch5 综合信用风险分析'), 'ch5 综合信用风险分析', '无「第N章」前缀回全文');
  assert.equal(ddSummaryShortOf(''), '汇总章');
  assert.equal(ddSummaryShortOf(null), '汇总章');
  assert.equal(ddSummaryShortOf(undefined), '汇总章');
});

test('ddConclusionMetaLine:rebuilt 按 k+detail 首段动态拼;detail 缺失只留 k;unrecorded/空中性文案', () => {
  // DD live 形态：k=schema chapter_name、detail=「5.4 客户分类（综合判断）· 点击看…」
  const dd = {
    basedOn: 'rebuilt' as const,
    node: { k: '第五章 综合信用风险分析', detail: '5.4 客户分类（综合判断）· 点击看详细结论分点 · 汇入 24 条已触发校验链' },
  };
  assert.equal(ddConclusionMetaLine(dd), '结论取自第五章 综合信用风险分析（5.4 客户分类）', 'detail 首段剥（综合判断）尾缀');
  assert.equal(
    ddConclusionMetaLine({ basedOn: 'rebuilt', node: { k: '第五章 综合信用风险分析', detail: '报告正文不可用(sessionId 未传或会话无章节消息)' } }),
    '结论取自第五章 综合信用风险分析',
    'detail 无 · 分段时只留 k',
  );
  assert.equal(ddConclusionMetaLine({ basedOn: 'unrecorded', node: { k: '第五章 综合信用风险分析', detail: '' } }),
    '未读到结论章正文（非结论不存在）');
  assert.equal(ddConclusionMetaLine(null), '未读到结论章正文（非结论不存在）');
  // 全串无 EDD 字样（§9/尽调/工单）——账4 验收口径
  for (const line of [ddConclusionMetaLine(dd), ddConclusionMetaLine(null)]) {
    assert.ok(!/§9|尽调|工单/.test(line), `无 EDD 字样：${line}`);
  }
});

test('ddSideRegionHead:区头按实际章号+汇总章短标签动态拼装;空章组退化中性形态', () => {
  assert.equal(
    ddSideRegionHead([6, 7, 8], '第五章 综合信用风险分析'),
    '并列区：第六章、第七章、第八章为递进/收尾章，证据独立成章（各章自汇总），不画线汇入第五章结论',
  );
  assert.equal(
    ddSideRegionHead([6], '第五章 综合信用风险分析'),
    '并列区：第六章为递进/收尾章，证据独立成章（各章自汇总），不画线汇入第五章结论',
  );
  assert.equal(
    ddSideRegionHead([], '第五章 综合信用风险分析'),
    '并列区：递进/收尾章，证据独立成章（各章自汇总），不画线汇入第五章结论',
    'Modal 简短形态（不枚举章号）',
  );
  assert.equal(
    ddSideRegionHead([6, 7, 8], null),
    '并列区：第六章、第七章、第八章为递进/收尾章，证据独立成章（各章自汇总），不画线汇入汇总章结论',
    'k 缺失退「汇总章」',
  );
});

test('ddDepRangeLabel:连续章号压缩 ch1-4;非连续顿号;去重排序;空串', () => {
  assert.equal(ddDepRangeLabel(['ch1', 'ch2', 'ch3', 'ch4']), 'ch1-4');
  assert.equal(ddDepRangeLabel(['ch2', 'ch1', 'ch3', 'ch4']), 'ch1-4', '乱序归位');
  assert.equal(ddDepRangeLabel(['ch1', 'ch1', 'ch3']), 'ch1、ch3', '去重+非连续');
  assert.equal(ddDepRangeLabel(['ch5']), 'ch5');
  assert.equal(ddDepRangeLabel(['ch1', 'ch2', 'ch3', 'ch4', 'ch6']), 'ch1-4、ch6');
  assert.equal(ddDepRangeLabel([]), '', '空=无依赖声明，调用方退 undefined');
  assert.equal(ddDepRangeLabel(['', '  ']), '', '空白剔除');
});

// ═══ 契约修复（2026-09-20）：结论节点次证据按结构动态识别——后端键已场景参数化
// （EDD「尽调情况原文」/ DD「结论栏位原文」，DerivationSpec.conclusionSecondaryLabel），
// 前端曾硬编码匹配旧字面量致 DD 次证据（整章兜底正文）落通用键值行裸奔。

test('conclSecondaryEntry:两代场景键都识别,分点/元键/非字符串不算次证据', () => {
  assert.deepEqual(
    conclSecondaryEntry({ '结论分点': ['a', 'b'], '尽调情况原文': 'EDD 正文' }),
    ['尽调情况原文', 'EDD 正文'], 'EDD 键',
  );
  assert.deepEqual(
    conclSecondaryEntry({ '结论分点': ['a'], '结论栏位原文': 'DD 整章兜底正文' }),
    ['结论栏位原文', 'DD 整章兜底正文'], 'DD 键（曾失配落通用行）',
  );
  assert.equal(conclSecondaryEntry({ '结论分点': ['a'] }), undefined, '只有分点=无次证据');
  assert.equal(conclSecondaryEntry({ '结论分点': ['a'], fired: true, passed: false, skipped: 'x' }), undefined, '判定元键不算');
  assert.equal(conclSecondaryEntry({ '结论分点': ['a'], 空键: '' }), undefined, '空串不算');
  assert.equal(conclSecondaryEntry({ '结论分点': ['a'], 数值键: 42 }), undefined, '非字符串不算');
  assert.equal(conclSecondaryEntry(undefined), undefined);
  assert.equal(conclSecondaryEntry(null), undefined);
});

// ═══ EDD 枚举/条件必填「实例化问句」（2026-09-21 用户走查：§4.8/§8.2 三处光「选项合法？」
// 看不出查的是哪个栏位、合法集合多大——接收方无收获。与 DD !567 同法：问句带链上真实数据，
// 数据取不到则 undefined 回退静态映射（宁可不实例化，不可编造）。

test('EDD枚举问句带真实栏位名与选项数(§4.8形态:9项资金来源码表)', () => {
  const q = eddChainQuestion(chain({ id: 'e48', chNum: 4, fired: true, passed: true, sectionTitle: '资金来源',
    rule: { type: 'enum_check', field: '4.8', allowed: ['1）工资、资金、佣金和其他来自用工或合同工作的报酬', '2）养恤金或退休金的正常收入', '3）经营收入', '4）家庭财富、遗产继承或赠与', '5）诉讼协议、离婚协议所得', '6）彩票中奖所得', '7）住宅物业、古董、艺术品等个人资产出售所得', '8）投资活动所得（房地产、证券、特许权使用费、专利、发明和特许经营权等）', '9）其他'] } }));
  assert.equal(q, '「资金来源」取值在 9 个合法选项内？', `实际: ${q}`);
});

test('EDD枚举问句:选项数=标签项数不含裸码(§8.2形态:9证件+2裸码→报9)', () => {
  const q = eddChainQuestion(chain({ id: 'e82', chNum: 8, fired: true, passed: true, sectionTitle: '身份证件是否难以核实',
    rule: { type: 'enum_check', field: '8.2', allowed: ['港澳居民来往内地通行证', '台湾居民来往大陆通行证', '外国护照', '士兵证', '军官证', '警官证', '户口簿', '港澳居民居住证', '台湾居民居住证', '0', '1'] } }));
  assert.equal(q, '「身份证件是否难以核实」取值在 9 个合法选项内？', `实际: ${q}`);
});

test('EDD枚举问句:无 allowed 参数只点名不报数(不编数)', () => {
  const q = eddChainQuestion(chain({ id: 'e92', chNum: 9, fired: true, passed: true, sectionTitle: '尽调情况',
    rule: { type: 'enum_check', field: '9.2' } }));
  assert.equal(q, '「尽调情况」取值在合法选项内？', `实际: ${q}`);
});

test('EDD实例化兜底:无栏位名/未知型/非目标型→undefined 走静态映射', () => {
  assert.equal(eddChainQuestion(chain({ id: 'a', chNum: 1, fired: true, passed: true, sectionTitle: '',
    rule: { type: 'enum_check', field: '1.5' } })), undefined, '无 sectionTitle 不实例化');
  assert.equal(eddChainQuestion(chain({ id: 'b', chNum: 1, fired: true, passed: true, sectionTitle: '婚姻',
    rule: { type: 'field_equals', field: 'MAR' } })), undefined, '未知型不实例化');
  assert.equal(eddChainQuestion(chain({ id: 'c', chNum: 2, fired: true, passed: true, sectionTitle: '职业',
    rule: { type: 'date_not_before', field: '2.1' } })), undefined, '非目标型不实例化');
});

test('EDD实例化问句不吃 DD 去重通道:ddChainQuestion 对 EDD 型仍恒 undefined(零diff锁)', () => {
  const c = chain({ id: 'd', chNum: 4, fired: true, passed: true, sectionTitle: '资金来源',
    rule: { type: 'enum_check', field: '4.8', allowed: ['a', 'b'] } });
  assert.equal(ddChainQuestion(c), undefined, 'EDD 链必须不进 DD 问句池(选链去重行为不变)');
});

// ── 2026-10-27 客户侧白屏事故回归锁 ──────────────────────────────────────────
// 事故链：混淆后的 SDK 丢掉 record 元数据 ⇒ 后端 Jackson 把 DerivationGraph 序列化成 {}
// （仍回 ok:true）⇒ 前端 graph.chains = undefined ⇒ pickKeyChains 里 `for (const c of chains)`
// 抛 TypeError: chains is not iterable ⇒ React 渲染期抛错 ⇒ 整页白屏（不是空态）。
// 本锁保证：结构退化只落「无可选链」，绝不抛错。
test('白屏事故锁:chains 非数组(undefined/null/对象)恒返回 [] 不抛错', () => {
  const bad = [undefined, null, {}, 0, 'x', true];
  for (const v of bad) {
    const out = pickKeyChains(v as unknown as ExplainabilityChain[]);
    assert.deepEqual(out, [], `入参 ${String(v)} 应得 []，实际 ${JSON.stringify(out)}`);
  }
});

test('白屏事故锁:空数组入参仍走正常空态(零链不是故障)', () => {
  assert.deepEqual(pickKeyChains([]), []);
  assert.deepEqual(pickKeyChains([], 10, { oneRepPerChapter: true }), []);
});
