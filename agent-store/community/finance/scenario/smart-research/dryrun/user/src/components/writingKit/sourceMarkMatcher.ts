import type { InlineCiteRange } from '@/components/trace/CitationMarkdown';
import { parseCiteId, type CitationItem } from '@/components/trace/contract';

/**
 * writing 型正文来源注记 → 溯源条目匹配回填。
 *
 * 信贷/投价等 LLM 写作型场景,写手产出的是 [来源：示例机构评级报告] / （来源：示例信用平台，…）
 * 这类自由文本来源注记(无结构化 [cite:] 标记);溯源记录则由检索侧按 URL 落库(web:{urlHash})。
 * 注记形态前后端对齐(2026-09-23 与 SourceTraceGate.ANNOTATION_RE 逐字符核对):开闭括号
 * 认 方括号/〔〕/全角（ ）/半角() 五种 + `(?:数据|资料)?` 前缀——后端按此口径计数达标,
 * 前端必须同面识别,否则圆括号/数据前缀注记「后端认、前端裸显」。
 * 本匹配器把注记标签与溯源条目做多信号模糊对齐——宁缺毋错标,无命中不产生角标
 * (溯源是信任产品,错跳比不跳更伤):
 *   1. 别名词典:标签含中文站名(示例机构A/示例门户B…)→ item.domain 命中(强信号,
 *      中文品牌 ↔ 域名无字面重叠,如 示例机构A→example-a、示例门户B→example-b,需词典桥接);
 *   2. 英文词:标签里的 ascii 词命中 item.domain(示例财经门户B数据 → example-b.com);
 *   3. 标题:标签整体命中 item.title(后端 payload.title=检索关键词,偶含站名);
 *   4. 记录上下文:同一次检索的多条记录共享同一段原始结果文本,按本记录 link 在
 *      原文中定位 URL 邻近片段,标签命中该片段才算——区分同 query 的 10 条记录,
 *      避免"示例问答社区"标签误定位到 示例财经社区 记录(仅因其摘要里出现过示例问答社区)。
 *
 * 呈现语义(产品定版):命中的注记**整体替换**为角标,相邻同源注记合并为一个角标;
 * 无命中的注记静默剥离——正文只留角标不留注记文本(PDF 导出走后端原文,仍保留注记)。
 * 2026-10-08 补(客户报障「下载件有角标、前端没链接」治本):无命中/池空但注记自带
 * URL(非 KB 材料)时降级为**外链角标**(点击直接开原文,与导出件 ReportSourceAppendix
 * 的 URL 角标同语义);KB 材料注记不降级,维持隐藏(「只管 web 搜索的」口径)。
 * 角标 hover 标签(2026-09-16 用户实测「第二章 · 网页溯源」报障后定版):注记含
 * 真实页面标题+URL 时显示页面标题(链接预览),否则显示命中记录的中文站名/域名;
 * 注记原文为伪来源(第N章)/工具名残留时绝不上 hover——跨章指代注记(CROSS_REF_RE)
 * 不匹配池直接剥离,45 分上下文弱信号不再把它们错配到任意检索记录。标签支持多来源
 * ([来源：示例评级机构A/示例评级机构B/示例评级机构C]),任一部分命中即回填;同分取落库最早条(后端按时间升序返回,
 * 即检索首位结果)。
 */

/** 来源注记标记:[来源：X] / [来源:X] / 〔来源：X〕 / （来源：X）/ (来源:X),
 *  X ≤ 800 字(前后端对齐 SourceTraceGate.ANNOTATION_RE,2026-09-23 补圆括号+数据/资料前缀)
 *  (2026-09-09 放宽 40→120：模型常把 URL 写进注记,如 [来源：示例财经门户A，https://…] 60+ 字,
 *   旧上限直接不匹配、注记+URL 原样漏出正文;
 *   2026-09-16 放宽 120→300：尽调会话实测 [来源：web_search 检索结果，链接 https://…]
 *   形态——URL(~80)+工具名/中文插入语越界 120 → 整条不识别裸漏。放宽后该形态进正常
 *   匹配管道:URL 命中池→角标(工具名随整体替换消失),无命中→静默剥离,呈现语义不变。
 *   2026-09-16 标签字符类补排除 〕(U+3009):原只排〔会让「〔来源：A〕正文[来源：B]」混合括号
 *   贪婪跨配、两标记间正文被吞进标签整段 hide(正文损毁级)——与 Java 侧 Scrubber 同步收紧。
 *   2026-09-17 示例家电公司 1.3.2 实证:上限 40→120→300 第三次被打穿(URL 写进注记形态,
 *   某家电公司年报 PDF 百分号编码 URL 323 字+前缀 16=339 字超 300 → 整条不识别裸显无角标) →
 *   一次到位 800。补换行排除:上限放大后未闭合 [来源： 会跨行吞到下一个 ] 前正文,
 *   protect 正则本就排 \n,两端一致化(跨行注记=不合法形态,宁裸显不吞正文)。
 *   2026-09-28 某尽调会话根修:标签含**成对**全角括号(「（制造业）」
 *   「（2025-2035年）」「（2026年第6期）」)的注记在内层 ） 处被提前闭合——头被消费、
 *   `, url]` 尾巴裸漏且落在 protect 覆盖之外;裸尾巴 URL 起 autolink 连吞 126~183 字
 *   无空白正文+下一条注记的头(级联,下一条完好注记整条裸漏,四章 5 处提前闭合引发 9 处
 *   用户可见泄漏)。修复三件套:①标签单元按「平衡成对括号优先、开括号可入普通类」重写
 *   (见 LABEL_UNIT,未配对开括号由回溯退回普通路径吞到家族闭括号,旧口径保持);②闭括号
 *   与开括号家族配对——[〔 族只认 ]〕、（( 族只认 ）)(跨族混排「[来源：X）」不再闭合,
 *   宁裸显);③protect 补孤儿头兜底(残缺注记头至行尾断链,防其裸 URL autolink 吞后续
 *   注记头)。方向性:前端识别面自此为后端 SourceTraceGate.ANNOTATION_RE 计数口径的超集
 *   ——gate 在提前闭合形态下每注记仍计 1,计数语义不变;「后端认、前端裸显」只发生在
 *   前端更窄时,超集方向安全(Java 侧无需同改)。 */
// ---- 单源：注记宽度上限（前后端五点位同宽的运行时改写通道）----
/** 注记宽度上限：默认值 = SDK `SourceAnnotationCaps.SOURCE_ANNOTATION_MAX`（800）的前端镜像兜底；
 *  运行时由 services/platformCaps.ts 拉取 /api/platform-caps 下发值改写（老 bundle + 新 jar
 *  场景下以服务端为准）。改上限只改 SDK 常量并随 services/platformCaps.ts 镜像同步，禁止在此散改。 */
let SOURCE_ANNOTATION_MAX = 800;

/** 标签单元·基础形(2026-09-28 根修;圆括号族用,方括号族再叠方括号对见 LABEL_UNIT_SQ):
 *  平衡成对圆括号放**前**、普通字符殿后——标签内成对全角/半角括号
 *  (「（制造业）」「（2026年第6期）」「_(disambiguation)」「[KB]」)经平衡单元整体消化,
 *  不再于内层闭括号提前闭合;普通字符类允许开括号（ ( [ 但排除闭括号） ) ],未配对开括号
 *  (「[来源：A（B, url]」)由正则回溯退回普通路径吞到家族闭括号——与旧版口径一致。
 *  平衡单元内部排除两族开闭括号+换行:仅认一层嵌套,嵌套/跨行对=不合法形态(宁裸显不吞
 *  正文)。注意 {1,MAX} 约束的是单元迭代数(普通字符 1 字/迭代),纯字符标签与旧版按字数
 *  等宽,平衡对压缩迭代但不放宽防吞语义(plain/平衡内部均排除 ]〔)。 */
const LABEL_UNIT_PLAIN = String.raw`(?:（[^()（）\]〔〕\n]*）|\([^()（）\]〔〕\n]*\)|[^\]〔〕）)\n])`;
/** 方括号族标签单元(2026-10-08):比 PLAIN 多一对**成对半角方括号**单元——KB/行情注记
 *  (「[来源：04-24 检索到 [KB] …]」)内嵌方括号对,旧口径在内层 ] 提前闭合、尾巴裸漏正文
 *  (与后端 ReportSourceAppendix.LABEL_UNIT 同步)。只给方括号族:圆括号族加方括号对会把
 *  「（数据来源：参考[1]）」这类正文整条吞掉(形态⑧锁定的不吞语义)。 */
const LABEL_UNIT_SQ = String.raw`(?:\[[^\[\]\n]{0,100}\]|` + LABEL_UNIT_PLAIN + String.raw`)`;

const buildSourceMarkRe = (): RegExp =>
  new RegExp(
    String.raw`[\[〔]\s*(?:数据|资料)?来源\s*[:：]\s*((?:${LABEL_UNIT_SQ}){1,${SOURCE_ANNOTATION_MAX}})[\]〕]`
    + String.raw`|[（(]\s*(?:数据|资料)?来源\s*[:：]\s*((?:${LABEL_UNIT_PLAIN}){1,${SOURCE_ANNOTATION_MAX}})[）)]`,
    'g');
const buildProtectMarkRe = (): RegExp =>
  new RegExp(
    String.raw`[\[〔]\s*(?:数据|资料)?来源\s*[:：](?:${LABEL_UNIT_SQ}){1,${SOURCE_ANNOTATION_MAX}}[\]〕]`
    + String.raw`|[（(]\s*(?:数据|资料)?来源\s*[:：](?:${LABEL_UNIT_PLAIN}){1,${SOURCE_ANNOTATION_MAX}}[）)]`,
    'g');
const buildBareUrlBeforeMarkRe = (): RegExp =>
  new RegExp(
    `(https?://[^\\s\\]〔〕)]{1,${SOURCE_ANNOTATION_MAX}}?)([\\[〔（(]\\s*(?:数据|资料)?来源\\s*[:：])`,
    'g');

/** 匹配面：注记识别（matchInline exec 循环活引用，重建后自动生效） */
let SOURCE_MARK_RE = buildSourceMarkRe();
/** 渲染前置保护：整条注记区段内断链（protectSourceMarkUrls） */
let PROTECT_MARK_RE = buildProtectMarkRe();
/** 渲染前置保护：紧贴注记的正文裸链一并保护（protectSourceMarkUrls） */
let BARE_URL_BEFORE_MARK_RE = buildBareUrlBeforeMarkRe();
/** 渲染前置保护:残缺注记头(2026-09-28 某会话级联根修兜底)——只认头不认闭合。
 *  PROTECT/SOURCE 两正则都不匹配的孤儿头(注记跨行/超宽/闭括号家族错配等不合法
 *  形态)若坐视不管,其后裸 URL 起 autolink 连吞无空白正文到下一条注记头,把本来
 *  完好的注记一并撕碎(某会话 126~183 字级联实证)——protectSourceMarkUrls 用它
 *  圈定孤儿头→行尾区段整段断链。静态正则:头形态与宽度上限无关,不随
 *  setSourceAnnotationMax 重建。 */
const ORPHAN_HEAD_RE = /[\[〔（(]\s*(?:数据|资料)?来源\s*[:：]/g;

/** 匹配面兜底:包裹注记头(2026-09-28 全量会话扫描 demo_tenant_009 ch2 唯一真泄漏实证)——
 *  嵌套形态「（数据来源：[来源：A, u1]、[来源：B, u2]）」外层头因标签含 ] 在普通类截断+
 *  闭括号族对不上分隔顿号而整体不匹配(SOURCE_MARK_RE 只认内层),内层注记各自角标后,
 *  外层「（数据来源：」+分隔顿号+「）」以明文残留正文(区间剥离后缝合伪影恰为
 *  「（数据来源：、、」,fleet 扫描 lh=1 即此形态)。头形态与 ORPHAN_HEAD_RE 同源,用途
 *  不同:protect 期孤儿头=断链兜底,匹配期包裹头=剥壳兜底(见 buildSourceMarkMatchInline 尾段)。 */
const WRAPPER_HEAD_RE = /[\[〔（(]\s*(?:数据|资料)?来源\s*[:：]/g;
/** 包裹壳内合法分隔符:顿号/逗号/分号/空白。换行在剥壳行走中单独先判(跨行=不合法
 *  形态,宁裸显不吞正文,与 protect 孤儿头兜底同一纪律)。 */
const WRAPPER_SEPARATOR_RE = /[、，,;；\s]/;

/** 运行时改写注记宽度上限（下发通道）：重建上述三处动态 regex；非正整数忽略。
 *  服务端值经 /api/platform-caps 下发（GET，PUBLIC）；测试用后须复位 800（模块级状态共享）。 */
export function setSourceAnnotationMax(n: number): void {
  if (!Number.isFinite(n) || n < 1) return;
  SOURCE_ANNOTATION_MAX = Math.floor(n);
  SOURCE_MARK_RE = buildSourceMarkRe();
  PROTECT_MARK_RE = buildProtectMarkRe();
  BARE_URL_BEFORE_MARK_RE = buildBareUrlBeforeMarkRe();
}

/** 「同上」系指代(2026-09-16 尽调会话新形态):标签为 同上/同前/同上来源/同前来源 时,
 *  继承同一文本内上一个有效角标注记的 citeId(写作规范中 同上=沿用紧邻上一来源)。 */
const SAME_AS_ABOVE_RE = /^(同上|同前|同上来源|同前来源)$/;

/** 跨章指代伪来源(2026-09-16 尽调 ch5 实证):「[来源：第二章]」「[来源：参见第三章]」
 *  是章节交叉引用伪装成来源注记(writing-spec 明令禁止的形态),绝不匹配溯源池——否则
 *  上下文弱信号(任何网页文本都含「第N章」字样)会把它匹配到任意检索记录(用户实测报障形态)。
 *  命中一律静默剥离(2026-10-14 回退:10-08「可点滚章」两笔 47bc643b/66973e74 撤销——
 *  正文出现「…敏感第五章。」式悬空链接观感差,用户拍板改回不显示,导出面同语义)。
 *  「第X章」后带章题的形态(「第一章 客户基本情况分析」)也认——suffix 放宽到 80 字,
 *  与后端 CROSS_REF 对齐(10-08 示例家电公司 6.1 实测带题形态)。 */
const CROSS_REF_RE = /^(?:前序章节|前述|见|参见|参考|详见)?第([一二三四五六七八九十百0-9两]+)[章节部分](?:[\s·:：、,，\-].{0,80})?$/;

/** 正文裸 URL(不在注记内的独立链接)：命中溯源记录 link → 角标替换；未命中 → 保留原文 */
const BARE_URL_RE = /https?:\/\/[^\s\]〔\]"'<>（），。；！、〕]+/g;

/** URL 归一化比对键：小写 + 去 scheme + 去尾斜杠(路径保留,同域不同链不判等) */
function normalizeUrl(u: string): string {
  return u.trim().toLowerCase().replace(/^https?:\/\//, '').replace(/\/+$/, '');
}

/** 零宽空格（U+200B）：渲染前置注记保护注入的不可见字符（见 protectSourceMarkUrls）。 */
const ZWSP = String.fromCharCode(0x200b);
/** 剥掉文本里的零宽字符——**仅在 URL 提取/hover 标题剥离时用**（产出比对键与展示串，
 *  不参与区间 offset）；区间 offset 计算不过剥——matchInline 收到的 text 与
 *  CitationMarkdown 渲染切片是同一串（含 ZWSP），offset 天然对齐。 */
const stripZw = (s: string): string => s.split(ZWSP).join('');

/**
 * 渲染前置保护（2026-09-17 无头浏览器重放实证）：统一格式铁律定版的注记形态
 * `[来源：示例招聘平台, https://…]` 里的裸 URL 被 remarkGfm autolink 扩展在 markdown
 * 解析期**连 `]` 与后续中文正文一起吞成 <a> 节点**——splitText 拿到的字符串子节点
 * 里不存在完整注记，SOURCE_MARK_RE 永不命中 → 全量裸漏（真实会话实测 136 注记
 * 仅 2 角标）。反斜杠转义（https\:）挡不住 micromark autolink，零宽空格可挡：
 * 只在 `[来源：…]`/`〔来源：…〕` 区段内给 `https:` 后注入 U+200B，autolink 的
 * scheme 匹配失效、文本节点保持完整；ZWSP 不可见不参与渲染，匹配期 URL 提取与
 * hover 标题剥离前先经 stripZw 归一消化。正文裸链、markdown 链接 [x](url)、
 * EDD/IVR 无注记正文零触碰。区间 offset 用含 ZWSP 的原文，天然对齐。
 * 2026-09-28 区间重写+孤儿头兜底(某会话级联根修):三类断链区间一次收集、
 * 排序去重叠后逐段注入——机制与理由见函数内注释。
 */
export function protectSourceMarkUrls(md: string): string {
  if (!md || md.indexOf('来源') === -1) return md;
  const breakUrl = (s: string): string =>
    s
      .replace(/(https?):\/\//gi, (_u, scheme: string) => `${scheme}:${ZWSP}//`)
      // GFM autolink literal 的 www 规则：`www.` 开头无需 scheme 也成链——只断 scheme
      // 挡不住 `https://www.…` 被 www 规则二次吞(2026-09-18 产线 45 裸漏实证,全为 www 形态)
      .replace(/\bwww\./gi, (m) => `www${ZWSP}.`);
  // GFM email 规则：user@x.tld 无需协议头即成 mailto 链——注记内 email 会把文本节点
  // 从中间撕开(15 形态穷举实证);ftp/mailto/tel/裸域名在该渲染库均不触发,已逐项排除
  const protectSpan = (s: string): string =>
    breakUrl(s).replace(/([\w.+\-])@/g, (_m, c: string) => `${c}${ZWSP}@`);

  // 区间重写(2026-09-28):三类断链区间一次性收集后逐段拼装,取代旧版两段链式 replace
  // (旧版第二段在第一段注入 ZWSP 后匹配上下文错位,且对「两正则都不匹配的残缺注记头」
  // 零保护——某客户会话 提前闭合尾巴的裸 URL 正是从这个缝起 autolink
  // 连吞 126~183 字无空白正文+下一条注记头,级联出 9 处用户可见泄漏):
  //   ① 整条注记 span(PROTECT_MARK_RE 命中);
  //   ② 紧贴注记头的正文裸链 URL span(排除 `)` 防毁 markdown 链接 [x](url) 的 URL);
  //   ③ 孤儿头兜底:ORPHAN_HEAD_RE 命中但不落在任何①区间的头——从孤儿头截到行尾,
  //      行内若还有下一条整条注记则截到它为止,整段断链防级联(注记头本身与正文
  //      非 URL 文本不受影响,protectSpan 只动 URL/email)。
  const protectSpans: Array<[number, number]> = [];
  const ranges: Array<[number, number]> = [];
  let m: RegExpExecArray | null;
  PROTECT_MARK_RE.lastIndex = 0;
  while ((m = PROTECT_MARK_RE.exec(md)) !== null) protectSpans.push([m.index, m.index + m[0].length]);
  ranges.push(...protectSpans);
  BARE_URL_BEFORE_MARK_RE.lastIndex = 0;
  while ((m = BARE_URL_BEFORE_MARK_RE.exec(md)) !== null) ranges.push([m.index, m.index + m[1].length]);
  ORPHAN_HEAD_RE.lastIndex = 0;
  while ((m = ORPHAN_HEAD_RE.exec(md)) !== null) {
    const s = m.index;
    if (protectSpans.some(([a, b]) => a <= s && s < b)) continue;
    let e = md.indexOf('\n', s);
    if (e === -1) e = md.length;
    for (const [a] of protectSpans) if (a > s && a < e) { e = a; break; }
    ranges.push([s, e]);
  }
  if (ranges.length === 0) return md;
  ranges.sort((a, b) => a[0] - b[0] || b[1] - a[1]);
  let out = '';
  let pos = 0;
  for (const [a0, b0] of ranges) {
    const a = Math.max(a0, pos);
    const b = Math.max(b0, a);
    if (b <= a) continue;
    out += md.slice(pos, a) + protectSpan(md.slice(a, b));
    pos = b;
  }
  return out + md.slice(pos);
}

/** 提取 URL 域名(去 www.) */
function domainOf(u: string): string {
  const m = u.toLowerCase().match(/^https?:\/\/([^/\s]+)/);
  return m ? m[1].replace(/^www\./, '') : '';
}

/** KB 材料注记 cid 提取:标签内「｜kb:demo_001」/「|kb:demo_001」/「｜kb：demo_001」——KB 检索材料行
 *  自带标注（来源：材料名｜kb:cid）的确定性 chunk 标识,prompt-config citation_rules
 *  教写手引用 KB 材料时照抄入注记(2026-10-10 示例生物医药公司投价会话实证:写手自拟
 *  「[来源：招股书第五节]」描述性注记全通道不命中静默剥离——「章里溯源不显示」根修
 *  =教学层带 cid + 本直配层确定性命中)。 */
const KB_CID_IN_LABEL_RE = /[｜|]\s*kb[:：]\s*([\w-]{1,64})/i;
/** 剥标签尾部的 ｜kb:cid 标识(hover/占位 label 展示层用,只显示材料名更干净)。 */
const KB_CID_TAIL_RE = /[｜|]\s*kb[:：]\s*[\w-]{1,64}\s*$/i;

/** 多来源分隔符:[来源：示例评级机构A/示例评级机构B评级公告] */
const PART_SPLIT_RE = /\s*[/、,，;；]\s*/;

/** 评分规则2 通用词黑名单:顶级域/万用子域/协议/页面词——在任何域名里都出现,作为 80 分
 *  信号会把「www.example-vendor-a.com」标签错配到池内任意含 com 的记录。子域实义词(news/finance)
 *  不剔(news.com 等真实域名主体存在,误伤面大于收益)。example 为脱敏占位域名主体
 *  (example.com/.org/.internal 族)真实域名不含,一并剔除防两侧占位符互撞误配。 */
const GENERIC_DOMAIN_WORDS = new Set(['www', 'com', 'net', 'org', 'gov', 'edu', 'biz', 'info', 'html', 'https', 'http', 'example']);

/** URL 邻近上下文窗口:命中片段向前 200(覆盖 Title 行)+ 向后 500(Content 行) */
const CONTEXT_BEFORE = 200;
const CONTEXT_AFTER = 500;

/**
 * 中文站名/品牌 → 域名关键词(小写子串)。通用财经/媒体站点别名词表,
 * 各场景命中不到时在此扩展(键=标签里会出现的站名,值=域名子串)。
 */
const DOMAIN_ALIASES: Record<string, string[]> = {
  // 门户/综合
  '新浪': ['sina'],
  '示例平台': ['example', 'example.com'],
  '微信': ['weixin.qq', 'mp.weixin'],
  '网易': ['163.com', 'netease'],
  '搜狐': ['sohu'],
  '示例搜索': ['example'],
  '维基百科': ['wikipedia'],
  '知乎': ['zhihu'],
  '今日头条': ['toutiao'],
  '抖音': ['douyin'],
  // 财经媒体
  '第一财经': ['yicai'],
  '证券时报': ['stcn'],
  '财新': ['caixin'],
  '澎湃': ['thepaper'],
  '新华网': ['xinhuanet'],
  '人民网': ['people.com.cn'],
  '东方财富': ['eastmoney'],
  '华尔街见闻': ['wallstreetcn'],
  '财联社': ['cls.cn'],
  '21经济': ['21jingji'],
  '经济观察报': ['eeo.com'],
  '每日经济': ['nbd.com'],
  '中国证券报': ['cs.com.cn'],
  '上海证券报': ['cnstock'],
  '证券日报': ['zqrb'],
  '蓝鲸': ['lanjinger'],
  '界面': ['jiemian'],
  '时代周报': ['time-weekly'],
  '界面新闻': ['jiemian'],
  // 科技媒体
  '亿欧': ['iyiou'],
  '品玩': ['pingwest'],
  '36氪': ['36kr'],
  '虎嗅': ['huxiu'],
  '钛媒体': ['tmtpost'],
  '爱范儿': ['ifanr'],
  '量子位': ['qbitai'],
  '机器之心': ['jiqizhixin'],
  // 评级/数据
  '惠誉': ['fitch'],
  '标普': ['spglobal'],
  '穆迪': ['moodys'],
  '路透': ['reuters'],
  // 社区/行情
  '雪球': ['xueqiu'],
  '富途': ['futu'],
  '东方财富网': ['eastmoney'],
  '摩根': ['jpmorgan', 'morganstanley'],
  // 工商查询
  '企查查': ['qcc.com'],
  '信查查': ['xcc.cn'],
  '天眼查': ['tianyancha'],
  '爱企查': ['aiqicha'],
  // 尽调高频站名(2026-09-16 真会话 49 形态重放实证:[建设通工商信息]/[深交所公告]/[全国股转公司公告]
  // 等纯站名注记因词典缺名整簇 hide,ch2 零角标——用户报障「ch1/2 没有溯源」主因之一)
  '建设通': ['engrid'],
  '深交所': ['szse'],
  '上交所': ['sse.com'],
  '巨潮资讯': ['cninfo'],
  '巨潮': ['cninfo'],
  '全国股转公司': ['neeq'],
  '股转系统': ['neeq'],
  '股转': ['neeq'],
  '水滴信用': ['shuidi'],
  '杭州日报': ['hangzhou.com.cn'],
  '证监会': ['csrc'],
  '破产重整网': ['pccz.court'],
  '人民法院公告网': ['rmfygg'],
};

/** 域名 → 中文站名(反查别名词典;未收录返回空)。角标 hover 用真实来源站名,
 *  不用注记原文——注记原文可能是工具名残留/「同上」/跨章指代(2026-09-16 用户实测
 *  hover 显示「第二章 · 网页溯源」报障),溯源语义上应显示命中的真实来源。 */
function sourceDisplayName(domain: string): string {
  if (!domain) return '';
  for (const [name, kws] of Object.entries(DOMAIN_ALIASES)) {
    if (kws.some((kw) => domain.includes(kw))) return name;
  }
  return '';
}

interface NormalizedItem {
  item: CitationItem;
  domain: string;
  title: string;
  /** 本记录在原始结果文本中的 URL 邻近上下文(小写) */
  context: string;
}

/** 按 link 定位记录在原始文本中的邻近片段;找不到 link 时退化为原文前 500 字(弱信号)。 */
function contextOf(snippetLower: string, link?: string): string {
  if (link) {
    const i = snippetLower.indexOf(link.toLowerCase());
    if (i > -1) {
      return snippetLower.slice(Math.max(0, i - CONTEXT_BEFORE), i + CONTEXT_AFTER);
    }
  }
  return snippetLower.slice(0, CONTEXT_AFTER);
}

/** 单个标签片段 vs 单条记录的匹配分(0 = 无信号)。 */
function scorePart(part: string, it: NormalizedItem): number {
  const p = part.toLowerCase();
  if (p.length < 2) return 0;
  // 0) 片段含 URL(注记内嵌链接,如 [来源：示例财经门户A，https://…] 或全角包裹（https://…）——
  //    2026-09-16 citation_rules 统一格式后必须排除全角 ）〕,否则尾标点并入 URL,
  //    95 精确比对降级为 85 域匹配兜底)：与记录 link 归一化
  //    精确匹配是最强信号;仅同域也算强信号(精确 URL 未落库但来源站点一致)
  const urlInPart = stripZw(part).match(/https?:\/\/[^\s/、,，;；\]〔〕）]+/i);
  if (urlInPart) {
    if (it.item.link && normalizeUrl(it.item.link) === normalizeUrl(urlInPart[0])) return 95;
    const pd = domainOf(urlInPart[0]);
    if (pd && it.domain && (it.domain.includes(pd) || pd.includes(it.domain))) return 85;
  }
  // 1) 别名词典:标签含中文站名 → 域名关键词命中(强)
  for (const [name, kws] of Object.entries(DOMAIN_ALIASES)) {
    if (p.includes(name) && kws.some((kw) => it.domain.includes(kw))) return 80;
  }
  // 2) 标签里的英文词命中域名(≥3 字防误伤,如 "it" 撞 fitchratings)。通用域/协议词
  //    (www/com/net/org/gov/edu/biz/info/html/https/http)在任何域名里都出现,计入会把
  //    「www.example-vendor-a.com」错配到池内任意含 com 的记录(2026-09-28 fleet 扫描待修项)——
  //    剔除后域名主体词(toutiao/example-vendor-a)仍合法命中,「www.toutiao.com」vs toutiao.com 不受伤
  const words = (p.match(/[a-z0-9]{3,}/g) || []).filter((w) => !GENERIC_DOMAIN_WORDS.has(w));
  if (words.some((w) => it.domain.includes(w))) return 80;
  // 3) 标签整体命中标题(纯数字段不参与——年份撞「…2026年半年报」类标题同样是残段噪声)
  if (/[^\d]/.test(p) && it.title && it.title.includes(p)) return 60;
  // 3b) 文档名前缀(2026-09-16 真会话重放实证):法规/公报引用形态——标签=文档名+条款号
  //    ([商业银行流动资金贷款业务管理办法（2025修订）第三条]/[2025年示例高新区统计公报]),
  //    标签整体不在标题里但标签的某段前缀(≥10字)出现在标题中——同一文档,条款级差异或
  //    标题带编者前缀(「（示例市）2025年示例高新区…」)。10 字中文前缀重叠已高度特异,保守不误伤。
  //    无池内同名记录时仍 hide(宁缺毋错标)。
  if (it.title && p.length >= 10) {
    const tn = it.title.toLowerCase().replace(/\s+/g, '');
    const pn = p.replace(/\s+/g, '');
    for (let i = pn.length; i >= 10; i--) {
      if (tn.includes(pn.slice(0, i))) return 55;
    }
  }
  // 4) 标签命中本记录 URL 邻近上下文。纯数字段(年份/日期)与协议残段不是信号——PART_SPLIT
  //    按 / 切碎 URL 后,「2026」「https:」这类残段经本规则 45 分命中**任意**记录(记录 link
  //    本身就含协议头与年份;2026-10-08 实测:「示例财经门户B, http://…/2026/…」被错配到示例财经门户A
  //    记录、KB 材料注记错配到 toutiao——错标比不标更伤,溯源是信任产品),拦掉。
  if (/[^\d]/.test(p) && !/^https?:$/.test(p) && it.context.includes(p)) return 45;
  return 0;
}

/** buildSourceMarkMatchInline 选项 */
export interface BuildSourceMarkMatchInlineOptions {
  /** 池空时不再 return []——扫描注记产出 placeholder 占位角标区间(2026-09-23 用户定案
   *  「点不开的溯源」:正文绝无提示文字,池拉取失败/为空时注记渲染成占位角标而非裸显)。
   *  只影响 pool 空的场景;池非空时该 flag 无效果(正常匹配路径)。 */
  placeholderWhenPoolEmpty?: boolean;
}

/**
 * 构造 CitationMarkdown 的 matchInline 插槽:扫描文本中的 [来源：X] 注记,
 * 命中 → 整体替换为角标(带来源 label 供 hover);未命中 → 静默剥离(hide);
 * 相邻同源注记([来源：A][来源：B] 同条记录)合并为一个角标。
 * 池空 + placeholderWhenPoolEmpty(池拉取失败/仍在加载/空)时,注记不裸显不 hide,
 * 渲染成「点不开的溯源」占位角标(详见 CitationMarkdown/CitationBadge)。
 */
export function buildSourceMarkMatchInline(
  items: CitationItem[],
  opts?: BuildSourceMarkMatchInlineOptions,
): (text: string) => InlineCiteRange[] {
  // 预归一化(小写/上下文切片只做一次);db 源走 EDD 专属值匹配路径,此处排除
  const pool: NormalizedItem[] = items
    .filter((it) => it.source !== 'db' && parseCiteId(it.citeId))
    .map((it) => {
      const snippetLower = (it.snippet || '').toLowerCase();
      return {
        item: it,
        domain: (it.domain || '').toLowerCase(),
        title: (it.title || '').toLowerCase(),
        context: contextOf(snippetLower, it.link),
      };
    });
  /** citeId → hover 来源名(中文站名优先,退化域名;一次构建)。
   *  域名优先取 link 提取(后端 domain 字段偶有污染,实测「示例域名详细地址:」)。 */
  const labelByCiteId = new Map<string, string>();
  for (const it of pool) {
    if (!labelByCiteId.has(it.item.citeId)) {
      const dom = (domainOf(it.item.link || '') || String(it.item.domain || ''))
        .replace(/^www\./, '').toLowerCase();
      labelByCiteId.set(it.item.citeId, sourceDisplayName(dom) || dom || it.item.title || '');
    }
  }
  /** citeId → hover 内容预览(取溯源记录页面标题,≤20 字;用户定版 2026-09-16:
   *  简单点,短标题即可,不铺正文长摘要;无标题退 snippet 首句。与第一行来源名
   *  相互包含时判重复→不显示(hoverPanelOf 收口)。 */
  const previewByCiteId = new Map<string, string>();
  for (const it of pool) {
    if (previewByCiteId.has(it.item.citeId)) continue;
    const t = (it.item.title || '').replace(/\s+/g, ' ').trim()
      || (it.item.snippet || '').replace(/\s+/g, ' ').replace(/〔[^〕]*〕/g, '').trim();
    if (t.length >= 4) previewByCiteId.set(it.item.citeId, t.length > 20 ? t.slice(0, 20) + '…' : t);
  }
  const hoverPreviewOf = (lab: string, citeId: string): string | undefined => {
    const pv = previewByCiteId.get(citeId);
    if (!pv) return undefined;
    const core = pv.replace(/…$/, '');
    if (lab && (lab.includes(core) || core.includes(lab))) return undefined;
    return pv;
  };
  /** hover 标签策略:注记为「真实页面标题 + URL」形态(标题段 ≥4 字且无工具名/检索过程词)
   *  时用页面标题(用户期望的链接预览,2026-09-16 用户实测报障后定版);否则退化为命中
   *  记录的来源站名/域名——注记原文是伪来源(第N章)/工具名残留时绝不原样上 hover。 */
  const hoverLabelOf = (label: string, citeId: string): string => {
    const beforeUrl = stripZw(label).split(/https?:\/\//)[0]
      .replace(KB_CID_TAIL_RE, '').replace(/[,，、]\s*$/, '').trim();
    if (beforeUrl.length >= 4 && !/web[_\-]?\s*(search|搜)|mcp[_\-]?server|接口调用|检索结果|网络搜索|搜索结果/i.test(beforeUrl)) {
      return beforeUrl;
    }
    return labelByCiteId.get(citeId) || '';
  };

  /** KB 材料注记形态(同后端 ReportSourceAppendix.KB_LABEL 口径:「材料 kb-xxx」/「[KB]」/
   *  kb-hex8):KB 溯源走 kb 源,2026-10-08 口径「只管 web 搜索的」——外链降级不处理,
   *  池未命中维持隐藏(导出面同口径整体剥离)。 */
  const KB_LABEL_RE = /[\[［]\s*KB\s*[\]］]|材料\s*kb|kb-[0-9a-fA-F]{8,}/i;

  /** 外链降级(2026-10-08 客户报障治本:「下载件有角标、前端没链接」):注记自带 URL 但池
   *  未命中/池空时,URL 自包含、不依赖池——渲染成点击直接开原文的外链角标,与导出件
   *  (ReportSourceAppendix 对 URL 注记必成角标)对齐,保证「下载有角标 ⇒ 前端必有可点链接」。
   *  KB 材料注记不降级(见 KB_LABEL_RE 注);hover 标签 = URL 前段页面标题,退化域名。 */
  const externalOf = (label: string): { href: string; label: string } | null => {
    const stripped = stripZw(label);
    const um = stripped.match(/https?:\/\/[^\s\]〔〕）]+/i);
    if (!um) return null;
    if (KB_LABEL_RE.test(stripped.split(/https?:\/\//)[0])) return null;
    const lab = hoverLabelOf(label, '');
    return { href: um[0], label: lab || domainOf(um[0]) || um[0] };
  };

  return (text: string): InlineCiteRange[] => {
    const placeholderMode = pool.length === 0 && !!opts?.placeholderWhenPoolEmpty;
    if (pool.length === 0 && !placeholderMode) return [];
    const out: InlineCiteRange[] = [];
    /** 同文本内上一个有效角标的 citeId——「同上」系注记继承目标 */
    let lastCiteId: string | null = null;
    /** 同文本内上一个外链角标(池未命中但注记自带 URL)——「同上」同样继承 */
    let lastExternal: { href: string; label: string } | null = null;
    SOURCE_MARK_RE.lastIndex = 0;
    let m: RegExpExecArray | null;
    while ((m = SOURCE_MARK_RE.exec(text)) !== null) {
      // 双 alternation(方括号族/圆括号族)各带一个捕获组:命中族之外的那组为 undefined
      const label = ((m[1] ?? m[2]) || '').trim();
      if (!label) continue;
      // 「同上」指代:不独立匹配池,直接继承上一个有效角标;前无有效角标 → 按无命中剥离
      if (SAME_AS_ABOVE_RE.test(label)) {
        const saEnd = m.index + m[0].length;
        const saPrev = out.length ? out[out.length - 1] : null;
        if (lastCiteId) {
          if (saPrev && saPrev.citeId === lastCiteId && saPrev.end === m.index) {
            saPrev.end = saEnd; // 紧邻同源合并(与常规注记同一语义)
          } else {
            out.push({ start: m.index, end: saEnd, citeId: lastCiteId, label: labelByCiteId.get(lastCiteId) || '' });
          }
        } else if (lastExternal) {
          if (saPrev && saPrev.href === lastExternal.href && saPrev.end === m.index) {
            saPrev.end = saEnd;
          } else {
            out.push({ start: m.index, end: saEnd, citeId: '', href: lastExternal.href, label: lastExternal.label });
          }
        } else {
          out.push({ start: m.index, end: saEnd, citeId: '', hide: true });
        }
        continue;
      }
      // 跨章指代伪来源(第N章/节/部分):非来源,不匹配池,一律静默剥离
      // (2026-10-14 回退「可点滚章」,见 CROSS_REF_RE 注)
      if (CROSS_REF_RE.test(label)) {
        out.push({ start: m.index, end: m.index + m[0].length, citeId: '', hide: true });
        continue;
      }
      // 池空 + placeholderWhenPoolEmpty:注记渲染成「点不开的溯源」占位角标——
      // 不裸显、不 hide(正文绝无提示文字,2026-09-23 用户定案);label=注记来源名
      // (URL 前段去尾逗号,同 hoverLabelOf 的 beforeUrl 逻辑;无 URL 时保留整段)。
      // 例外(2026-10-08):注记自带 URL 时降级为外链角标(URL 自包含,不依赖池)。
      if (placeholderMode) {
        const ext = externalOf(label);
        if (ext) {
          lastExternal = ext;
          out.push({ start: m.index, end: m.index + m[0].length, citeId: '', href: ext.href, label: ext.label });
        } else {
          out.push({
            start: m.index,
            end: m.index + m[0].length,
            citeId: '',
            placeholder: true,
            label: stripZw(label).split(/https?:\/\//)[0]
              .replace(KB_CID_TAIL_RE, '').replace(/[,，、]\s*$/, '').trim() || label,
          });
        }
        continue;
      }
      let best: CitationItem | null = null;
      let bestScore = 0;
      // label 内嵌完整 URL 优先(PART_SPLIT 含 / 会把 URL 切碎,须在切分前整 URL 提取;
      // 全角 ）〕 排除同 scorePart 0) 注——citation_rules 形态「（url）」不带排除会毁 95 精确命中)
      const urlInLabel = stripZw(label).match(/https?:\/\/[^\s\]〔〕）]+/i);
      if (urlInLabel) {
        const nu = normalizeUrl(urlInLabel[0]);
        for (const it of pool) {
          if (it.item.link && normalizeUrl(it.item.link) === nu) { best = it.item; bestScore = 95; break; }
        }
        if (!best) {
          const pd = domainOf(urlInLabel[0]);
          if (pd) {
            for (const it of pool) {
              if (it.domain && (it.domain.includes(pd) || pd.includes(it.domain))) { best = it.item; bestScore = 85; break; }
            }
          }
        }
      }
      // KB 材料注记 cid 直配(2026-10-10):标签带 ｜kb:cid → 按 citeId 精确命中池内 kb 记录,
      // 100 分优先于 URL(95)与材料名前缀(55)——同材料多 chunk 记录的模糊匹配取落库最早条
      // 会串 cid(实测 kb:demo_002 注记被配到 kb:demo_001 记录),cid 是检索标注自带的确定性标识;
      // cid 不在池内则回落下方模糊通道(不误标)。URL 精确命中(95)后被直配覆盖:cid 是
      // KB 材料语义,材料行 URL 只是原始出处,角标应点开材料本身。
      const kbCid = KB_CID_IN_LABEL_RE.exec(stripZw(label));
      if (kbCid) {
        const direct = pool.find((it) => it.item.citeId === `kb:${kbCid[1]}`);
        if (direct && bestScore < 100) {
          best = direct.item;
          bestScore = 100;
        }
      }
      for (const part of label.split(PART_SPLIT_RE)) {
        if (!part) continue;
        for (const it of pool) {
          const score = scorePart(part, it);
          if (score > bestScore) {
            bestScore = score;
            best = it.item;
          }
        }
      }
      const end = m.index + m[0].length;
      const prev = out.length ? out[out.length - 1] : null;
      if (best) {
        lastCiteId = best.citeId;
        // 相邻同源注记合并为一个角标(前注记紧邻且指向同一条记录)
        if (prev && prev.citeId === best.citeId && prev.end === m.index) {
          prev.end = end;
        } else {
          // hover 用注记页面标题(链接预览)或命中记录站名,不用注记原文(可能是伪来源)
          const lab = hoverLabelOf(label, best.citeId);
          out.push({ start: m.index, end, citeId: best.citeId, label: lab, preview: hoverPreviewOf(lab, best.citeId) });
        }
      } else {
        // 无命中(2026-10-08):注记自带 URL 且非 KB 材料时降级为外链角标(点击直接开原文,
        // 与导出件角标同语义——「下载有角标 ⇒ 前端必有可点链接」);无 URL(KB/跨章已前置
        // 剥离/站名/工具名残留)维持静默剥离(正文不留文本;PDF 走后端原文仍保留)
        const ext = externalOf(label);
        if (ext) {
          lastExternal = ext;
          if (prev && prev.href === ext.href && prev.end === m.index) {
            prev.end = end; // 紧邻同链合并(与池命中角标同一语义)
          } else {
            out.push({ start: m.index, end, citeId: '', href: ext.href, label: ext.label });
          }
        } else {
          out.push({ start: m.index, end, citeId: '', hide: true });
        }
      }
    }
    // 包裹头剥壳(2026-09-28 demo_tenant_009 ch2 实证,见 WRAPPER_HEAD_RE 注):主循环未
    // 覆盖的注记头,向后走「已产出区间+纯分隔符」直到同族闭括号——全程无其它裸内容才
    // 认定包裹壳,头/分隔/尾括号逐段 hide(内层角标保留,用户可见=纯角标序列);头后有
    // 裸内容或跨行即放弃(宁裸显不吞正文)。空壳「（数据来源：）」一并整段剥离(正文
    // 绝无提示文字,2026-09-23 用户定案语义的形态延伸)。消费方 CitationMarkdown 自行
    // 按起点排序,此处追加顺序不影响渲染。
    WRAPPER_HEAD_RE.lastIndex = 0;
    while ((m = WRAPPER_HEAD_RE.exec(text)) !== null) {
      const hs = m.index;
      const he = hs + m[0].length;
      if (out.some((r) => r.start < he && hs < r.end)) continue; // 正常注记头:主循环已覆盖
      const closeChs = '（('.includes(m[0][0]) ? '）)' : ']〕';
      const shellGaps: Array<{ start: number; end: number }> = [{ start: hs, end: he }];
      let i = he;
      let gapStart = he;
      let closed = false;
      while (i < text.length) {
        const ch = text[i];
        if (ch === '\n' || ch === '\r') break;
        const r = out.find((rr) => rr.start <= i && i < rr.end);
        if (r) {
          if (gapStart < r.start) shellGaps.push({ start: gapStart, end: r.start });
          i = r.end;
          gapStart = r.end;
          continue;
        }
        if (closeChs.includes(ch)) {
          shellGaps.push({ start: gapStart, end: i }, { start: i, end: i + 1 });
          closed = true;
          break;
        }
        if (!WRAPPER_SEPARATOR_RE.test(ch)) break; // 头后有裸内容:非纯包裹壳,放弃
        i += 1;
      }
      if (closed) {
        for (const g of shellGaps) {
          if (g.end > g.start) out.push({ start: g.start, end: g.end, citeId: '', hide: true });
        }
      }
    }
    // 裸 URL 扫描:注记外的独立链接,命中溯源记录 link → 整体替换为角标;
    // 未命中 → 保留原文(保守,URL 可能是正文有意引用;产品定版 2026-09-09)。
    // placeholderMode 下池空,无记录可命中,直接跳过(保留原文)。
    if (!placeholderMode) {
      BARE_URL_RE.lastIndex = 0;
      while ((m = BARE_URL_RE.exec(text)) !== null) {
        const url = m[0];
        const start = m.index;
        const end = start + url.length;
        // 已在注记区间内的 URL 不重复处理(注记整体已角标化/剥离)
        if (out.some((r) => r.start < end && start < r.end)) continue;
        const nu = normalizeUrl(url);
        const hit = pool.find((it) => it.item.link && normalizeUrl(it.item.link) === nu);
        if (hit) {
          const lab = labelByCiteId.get(hit.item.citeId) || hit.item.domain || url;
          out.push({ start, end, citeId: hit.item.citeId, label: lab, preview: hoverPreviewOf(lab, hit.item.citeId) });
        }
      }
    }
    return out;
  };
}
