/**
 * 推导图精选视图选链纯逻辑（零运行时依赖，供 node --test 直测）。
 *
 * 口径（!536 复盘修正，2026-09-16 富文本会话空图事故）：
 * 原「失败链全部上图豁免上限」把 ADVISORY 失败链（写作引导偏离——红色区不渲染、归琥珀
 * 折叠区）也算失败：爆炸会话 52 条 advisory 失败塞满豁免 → 各章代表链全被 cap 挤出 →
 * 红区分流剔掉 advisory 后图内 0 条链（结论卡「0 条证据链综合得出」空图）。
 * 修正：**豁免只给真红链（硬门失败）**；引导级（advisory）失败链不参与精选占位（其账目恒走
 * 折叠区全量，scopeChains 口径，与 !508「恒精选视图/账目恒全量」一致）。
 * EDD 无引导级 severity 值 → 本修正对 EDD 零 diff。
 *
 * 红墙复发回归（2026-09-20 示例科技真会话）：账1 !612 把规则 severity 统一改合法值 "hint"
 * （旧值 "ADVISORY" 非 Severity 枚举已废），本模块豁免判定曾仍只匹配 'ADVISORY' → 40 条
 * hint 失败链全渲染红色+计入「失败 N」。教训=跨栈字面量变更必须双侧 grep（有回归锁）。
 */
import type { ExplainabilityChain } from '@/hooks/useExplainabilityGraph';

/** 规则严重度是否引导级（写作引导约束→琥珀折叠区；大小写不敏感，缺失=false=硬门口径）。
 *  词表两代值都认：现值="hint"（账1 !612 合法枚举），旧值 "ADVISORY" 兼容保留——
 *  兜在途旧图/回滚 zip 形态，宁可多归琥珀不可假红。 */
const ADVISORY_VALUES = new Set(['HINT', 'ADVISORY']);
export const isAdvisoryRule = (c: ExplainabilityChain): boolean =>
  ADVISORY_VALUES.has(String(c.rule?.severity ?? '').toUpperCase());

/** 引导级失败链：fired && 未过 && 引导约束——红区不渲染，折叠区琥珀账目专属。 */
export const isAdvisoryFail = (c: ExplainabilityChain): boolean =>
  c.fired && !c.passed && isAdvisoryRule(c);

/**
 * 「通过代表」信息量优先（2026-09-16 用户反馈：精选视图章章都是「字数在要求区间」——
 * 合成规则把章级 min_total_words 挂首段，原「章内首条通过链」恒被字数链霸屏）。
 * 内容性排序：要点覆盖 > 来源标注 > 引用密度 > 禁语规避 > 字数类。
 * 未知型（EDD 的 field_equals/llm_judge 等）恒 0 分 → 严格 > 择优即稳定保持原序首条 = EDD 零 diff。
 */
const REP_PRIORITY: Record<string, number> = {
  key_points: 5, source_annotation: 4, citation_density: 3, forbidden: 2,
  min_total_words: 1, word_count: 1,
};

/** 精选 ≤cap 条：真红链全部上图（豁免上限，冲突可见）→ 报告级链 → 每章一条「最内容化」通过代表。
 *  跨章问句去重（2026-09-16 二改）：主会话八章通过的常只有引用密度一型，纯按型择优=八章
 *  同款问句照样无聊——同候选池内「问句未出现过」加 100 上位（不同章的要点链渲染不同要点名，
 *  天然不撞；撞的只会是 generic 问句→轮转到次优型）。红链问句先占池（图内同屏不重复）。
 *  EDD 链 ddChainQuestion 恒 undefined → 键恒=型分 → 行为与改前逐位一致（零 diff）。
 *  oneRepPerChapter（DD「一章一个发动点」，用户 2026-09-16 三改拍板）：该章有红=红占本章槽
 *  （失败优先），通过代表不再同屏补位；无红才出一列代表。EDD 不传=「红豁免+补足」旧形态不变。 */
export interface PickOpts { oneRepPerChapter?: boolean }
export function pickKeyChains(chains: ExplainabilityChain[], cap = 10, opts?: PickOpts): ExplainabilityChain[] {
  // 防御（2026-10-27 客户侧白屏事故）：后端 graph 序列化退化时 `graph` 是 `{}`，
  // 调用方传进来的 chains 可能是 undefined（不是空数组）——原 `for (const c of chains)`
  // 直接 TypeError: chains is not iterable → React 渲染期抛错 → 整页白屏。
  // 收敛为「无可选链」，交由调用方走空态；本函数不抛错。
  if (!Array.isArray(chains)) return [];
  const byChapter = new Map<string, ExplainabilityChain[]>();
  for (const c of chains) {
    if (!byChapter.has(c.chapterId)) byChapter.set(c.chapterId, []);
    byChapter.get(c.chapterId)!.push(c);
  }
  const failed = chains.filter((c) => c.fired && !c.passed && !isAdvisoryFail(c));
  const reportLevel = chains.filter((c) => c.fired
    && (c.rule?.type === 'cross_chapter_not' || c.rule?.type === 'completeness_check'));
  const usedQ = new Set<string>();
  for (const c of failed) {
    const q = ddChainQuestion(c);
    if (q) usedQ.add(q);
  }
  const reps: ExplainabilityChain[] = [];
  for (const [, list] of byChapter) {
    if (opts?.oneRepPerChapter) {
      const red = list.find((c) => c.fired && !c.passed && !isAdvisoryFail(c));
      if (red) { if (!reps.includes(red)) reps.push(red); continue; }
    }
    const cands = list.filter((c) => c.fired && c.passed
      && c.rule?.type !== 'cross_chapter_not' && c.rule?.type !== 'completeness_check');
    let best: ExplainabilityChain | undefined;
    let bestKey = -1;
    for (const c of cands) {
      const s = REP_PRIORITY[String(c.rule?.type ?? '')] ?? 0;
      const q = ddChainQuestion(c);
      const key = q === undefined ? s : s + (usedQ.has(q) ? 0 : 100);
      if (key > bestKey) { bestKey = key; best = c; }
    }
    if (best) {
      const q = ddChainQuestion(best);
      if (q) usedQ.add(q);
      if (!reps.includes(best)) reps.push(best);
    }
  }
  const seen = new Set<string>();
  const out: ExplainabilityChain[] = [];
  if (opts?.oneRepPerChapter) {
    // reps 已=「每章一槽（红优先/否则代表）」，红不再头部追加；报告级（DD 现无此类）在后补足
    for (const c of [...reps, ...reportLevel]) {
      if (out.length >= cap) break;
      if (seen.has(c.id)) continue;
      seen.add(c.id);
      out.push(c);
    }
    return out;
  }
  for (const c of failed) {
    if (seen.has(c.id)) continue;
    seen.add(c.id);
    out.push(c);
  }
  for (const c of [...reportLevel, ...reps]) {
    if (out.length >= cap) break;
    if (seen.has(c.id)) continue;
    seen.add(c.id);
    out.push(c);
  }
  return out;
}

/**
 * DD 发动点「实例化问句」（2026-09-16 用户反馈二：静态「字数在要求区间？」看不出这条链
 * 具体查什么——接收方无收获）。问句直接带规则实例的真数字/真内容：章下限、段区间、
 * 密度阈值、要点前 2 项、最短禁语词，判定步骤再给实测值——问与答同屏一目了然。
 * 非 DD 六型 / 参数缺失 → undefined，调用方回退既有静态映射（EDD 零碰）。
 */
const num = (v: unknown): number | undefined => {
  if (typeof v === 'number') return Number.isFinite(v) ? v : undefined;
  const s = String(v ?? '').trim();
  if (!s) return undefined; // 空/缺失不产生 Number('')=0 的假阈值
  const n = Number(s);
  return Number.isFinite(n) ? n : undefined;
};
const fmt = (n: number): string => String(Number(n.toFixed(2))); // 1→"1"（min 常给 1.0 形态）
const clip = (s: unknown, n: number): string => {
  const t = String(s ?? '').trim();
  return t.length > n ? `${t.slice(0, n)}…` : t;
};

export function ddChainQuestion(c: ExplainabilityChain): string | undefined {
  const r = (c.rule ?? {}) as Record<string, unknown>;
  switch (String(r.type ?? '')) {
    case 'source_annotation': return '每处数据都标了来源？';
    case 'min_total_words': {
      const min = num(r.min);
      return min === undefined || min <= 0 ? undefined : `全章正文写到 ${fmt(min)} 字起线？`;
    }
    case 'word_count': {
      const min = num(r.min); const max = num(r.max);
      return min === undefined || max === undefined || min <= 0 || max <= 0
        ? undefined : `本段篇幅在 ${fmt(min)}–${fmt(max)} 字区间内？`;
    }
    case 'citation_density': {
      const d = num(r.min_density);
      return d === undefined || d <= 0 ? undefined : `每千字至少 ${fmt(d)} 条引用来源？`;
    }
    case 'key_points': {
      const kps = Array.isArray(r.key_points) ? (r.key_points as unknown[]) : [];
      if (!kps.length) return undefined;
      if (kps.length === 1) return `「${clip(kps[0], 6)}」这项要点写到了？`;
      return `「${clip(kps[0], 6)}」「${clip(kps[1], 6)}」等共${kps.length}项要点写到了？`;
    }
    case 'forbidden': {
      const list = Array.isArray(r.forbidden) ? (r.forbidden as unknown[]) : [];
      if (!list.length) return undefined;
      // 最短项=真禁语词（最长项常是「禁止杜撰…」整句条款说明，进不了门面问句）
      const shortest = String(list.reduce((a, b) => (String(b).length < String(a).length ? b : a)));
      if (list.length === 1) return `「${clip(shortest, 6)}」这条禁用表述避开了？`;
      return `「${clip(shortest, 6)}」等共${list.length}项禁用表述避开了？`;
    }
    default: return undefined;
  }
}

/**
 * EDD 展示层「实例化问句」（2026-09-21 用户走查：§4.8/§8.2/§9.2 三处齐念「选项合法？」
 * ——哪个栏位、合法集合多大，接收方看不出来）。与 DD !567 同法：问句直接带链上真实数据
 * （sectionTitle=schema 真小节名，allowed=规则码表）。
 * <p><b>只进链脚渲染（chainQuestion 回退链），绝不喂 pickKeyChains 去重键</b>——
 * 选链的问句轮转是 DD 侧机制，EDD 行为必须逐位不变（有零 diff 回归锁测试）。
 * 枚举项数只数标签项：纯数字裸码（"0"/"1010" 等，A2 为 bank 字典未覆盖值加的兜底通行项）
 * 不是读者语言里的「选项」，计入即虚报数量；无节题/无 allowed 参数 → 降级或 undefined，
 * 宁可不实例化，不可编数。
 */
export function eddChainQuestion(c: ExplainabilityChain): string | undefined {
  const r = (c.rule ?? {}) as Record<string, unknown>;
  if (String(r.type ?? '') !== 'enum_check') return undefined;
  const title = String(c.sectionTitle ?? '').trim();
  if (!title) return undefined;
  const t = clip(title, 10);
  const allowed = Array.isArray(r.allowed) ? (r.allowed as unknown[]) : [];
  const labelCount = allowed.filter((a) => !/^\d+$/.test(String(a).trim())).length;
  return labelCount > 0 ? `「${t}」取值在 ${labelCount} 个合法选项内？` : `「${t}」取值在合法选项内？`;
}

/** DD 规则六型（发动点门面行门控用；EDD 的 field_equals/llm_judge 等不在内=零 diff）。 */
const DD_FACING_TYPES = new Set([
  'source_annotation', 'min_total_words', 'word_count', 'citation_density', 'key_points', 'forbidden',
]);

/**
 * DD 发动点「内容门面行」（2026-09-16 用户反馈三：光有核对问句还不够，要一眼看到
 * 「这一章准备写什么内容、查了什么来支撑」）。取链上真实数据拼一句话：
 * 拟写「<节题>」·查<N>源 —— 节题=chain.sectionTitle（schema 真小节名），
 * N=输入节点 v 里「N 条来源」检索池计数（正则取，取不到只留节题不编数）。
 * 非 DD 型 / 无节题 → undefined（调用方不渲染该行，EDD 零 diff）。
 */
export function ddContentHeadline(c: ExplainabilityChain): string | undefined {
  const t = String((c.rule as Record<string, unknown> | undefined)?.type ?? '');
  if (!DD_FACING_TYPES.has(t)) return undefined;
  const title = String(c.sectionTitle ?? '').trim();
  if (!title || /^段\d+$/.test(title)) return undefined; // 合成占位节题无信息量
  const inV = String((c.nodes ?? []).find((n) => n.layer === 0)?.v ?? '');
  const m = /(\d+)\s*条(?:本章)?来源/.exec(inV);
  return m ? `拟写「${clip(title, 8)}」·查${m[1]}源` : `拟写「${clip(title, 8)}」`;
}

/** DD 规则卡面「中文参数副行」（替换 renderRule 英文 token 串展示；全量参数仍在详情面板）。 */
export function ddRuleFaceCn(rule: Record<string, unknown> | undefined): string | undefined {
  const r = rule ?? {};
  switch (String(r.type ?? '')) {
    case 'source_annotation': return '每段标来源';
    case 'min_total_words': { const min = num(r.min); return min && min > 0 ? `全章≥${fmt(min)}字` : undefined; }
    case 'word_count': { const min = num(r.min); const max = num(r.max); return min && max && min > 0 && max > 0 ? `${fmt(min)}–${fmt(max)}字/段` : undefined; }
    case 'citation_density': { const d = num(r.min_density); return d && d > 0 ? `≥${fmt(d)}条/千字` : undefined; }
    case 'key_points': { const n = Array.isArray(r.key_points) ? r.key_points.length : 0; return n ? `要点${n}项` : undefined; }
    case 'forbidden': { const n = Array.isArray(r.forbidden) ? r.forbidden.length : 0; return n ? `禁语${n}项` : undefined; }
    default: return undefined;
  }
}

// ═══ 账4（2026-09-19）：DD 展示文案动态化纯函数组——消除 ch5/§5.4/第六七八章硬编码，
// 全部按结论节点 k/detail 与 chapters[].dependsOn 真值派生（EDD 分支不接，字面量零 diff）。

const CN_DIGITS = ['零', '一', '二', '三', '四', '五', '六', '七', '八', '九'];

/** 章号 → 中文数字（1-99 全覆盖；非正整数/越界回退阿拉伯数字原样）。 */
export function ddChapterCn(n: number): string {
  if (!Number.isInteger(n) || n <= 0 || n > 99) return String(n);
  if (n < 10) return CN_DIGITS[n];
  if (n === 10) return '十';
  const tens = Math.floor(n / 10);
  const ones = n % 10;
  const t = tens === 1 ? '十' : `${CN_DIGITS[tens]}十`;
  return ones === 0 ? t : `${t}${CN_DIGITS[ones]}`;
}

const SUMMARY_CH_RE = /^(第[一二三四五六七八九十百]+章)/;

/** 汇总章短标签：从结论节点 k 提「第N章」前缀；无前缀回全文；空回「汇总章」。 */
export function ddSummaryShortOf(k: string | null | undefined): string {
  const s = String(k ?? '').trim();
  if (!s) return '汇总章';
  const m = SUMMARY_CH_RE.exec(s);
  return m ? m[1] : s;
}

/** 结论行未读到正文时的中性口径（账4：替代「未读到§5.4/§9.4正文」场景硬编码）。 */
export const DD_CONCLUSION_UNREAD = '未读到结论章正文（非结论不存在）';

/** meta 行结论口径（DD 分支）：rebuilt=「结论取自<k>（<detail 首段>）」，detail 首段剥
 *  （综合判断）尾缀（=回退块段题）；detail 无 · 分段（非 analyzer rebuilt 格式的 prose）
 *  不硬塞括注只留 k；unrecorded/空 → 中性「未读到结论章正文」。 */
export function ddConclusionMetaLine(
  concl: { basedOn: 'rebuilt' | 'unrecorded'; node: { k: string; detail: string } } | null | undefined,
): string {
  if (!concl || concl.basedOn !== 'rebuilt') return DD_CONCLUSION_UNREAD;
  const k = String(concl.node?.k ?? '').trim();
  if (!k) return DD_CONCLUSION_UNREAD;
  const detail = String(concl.node?.detail ?? '');
  const first = detail.includes('·')
    ? detail.split('·')[0].trim().replace(/（综合判断）$/, '').trim()
    : '';
  return first ? `结论取自${k}（${first}）` : `结论取自${k}`;
}

/** 并列区区头：按实际章号（中文数字）+汇总章短标签动态拼装；空章组退化 Modal 简短形态。 */
export function ddSideRegionHead(chNums: number[], summaryShort: string | null | undefined): string {
  const short = ddSummaryShortOf(summaryShort);
  const tail = `为递进/收尾章，证据独立成章（各章自汇总），不画线汇入${short}结论`;
  if (!chNums.length) return `并列区：递进/收尾章，证据独立成章（各章自汇总），不画线汇入${short}结论`;
  return `并列区：${chNums.map((n) => `第${ddChapterCn(n)}章`).join('、')}${tail}`;
}

/** 依赖章 id 列表 → 压缩标签（ch1-4 连续段压缩、非连续顿号、去重排序）；空 → ''（调用方退 undefined）。 */
export function ddDepRangeLabel(ids: string[]): string {
  const uniq = [...new Set(ids.map((s) => String(s ?? '').trim()))].filter(Boolean)
    .sort((a, b) => a.localeCompare(b, undefined, { numeric: true }));
  if (!uniq.length) return '';
  const ns: number[] = [];
  for (const s of uniq) {
    const m = /^ch(\d+)$/.exec(s);
    if (!m) return uniq.join('、'); // 非 chN 形态不硬压，逐项列出
    ns.push(Number(m[1]));
  }
  const parts: string[] = [];
  let i = 0;
  while (i < ns.length) {
    let j = i;
    while (j + 1 < ns.length && ns[j + 1] === ns[j] + 1) j++;
    parts.push(i === j ? `ch${ns[i]}` : `ch${ns[i]}-${ns[j]}`);
    i = j + 1;
  }
  return parts.join('、');
}

// ═══ 契约修复（2026-09-20）：结论节点「次证据」动态识别——后端已场景参数化
// （DerivationSpec.conclusionSecondaryLabel：EDD 默认「尽调情况原文」/ DD 传「结论栏位原文」，
// analyzer 把整章兜底正文挂在该键下），前端曾硬编码匹配「尽调情况原文」字面量 → DD 的
// 次证据落通用键值行裸奔。同根因=跨栈字面量单边收口；此处改为按结构识别不匹配字面量。

const CONCL_META_KEYS = new Set(['fired', 'passed', 'skipped']);

/** 结论节点次证据条目（非「结论分点」、非判定元键的非空字符串值）；无/非结论形态 → undefined。
 *  调用方（NodeDetail）仅在 role==='结论' 时传入，通用证据行排除该键、专门块按键名做标签。 */
export function conclSecondaryEntry(
  evidence: Record<string, unknown> | null | undefined,
): [string, string] | undefined {
  if (!evidence) return undefined;
  const e = Object.entries(evidence).find(
    ([k, v]) => k !== '结论分点' && !CONCL_META_KEYS.has(k) && typeof v === 'string' && v !== '',
  );
  return e ? [e[0], e[1] as string] : undefined;
}
