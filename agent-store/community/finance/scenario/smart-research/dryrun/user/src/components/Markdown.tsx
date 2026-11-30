import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import { Children, cloneElement, createContext, isValidElement, memo, useContext, useState } from 'react';
import type { ReactElement, ReactNode } from 'react';

/**
 * 共享 GFM markdown 渲染器 — DefaultBubble 与碎片(ReportBubble 等)复用,避免渲染配置漂移。
 *
 * variant 控制排版密度:
 *   - 'chat'(默认):对话气泡风格,标题偏小、间距紧凑
 *   - 'report':报告级排版,大标题/分节,适合结构化报告气泡
 * table/code/list 等元素渲染两种 variant 一致(防漂移),仅标题/段落字号不同。
 *
 * buildMarkdownComponents 导出给 CitationMarkdown(四源溯源正文渲染)复用同一套
 * 排版,可选 wrapText 钩子只在文本类元素内做行内替换——不带钩子时行为与
 * 直接使用本组件完全一致(对话气泡不受影响)。
 *
 * 2026-10-16 长表格逐行折叠(仅 chat variant;report/溯源正文零改动):优化清单
 * 六列表长文本把每行撑高,超过阈值时行默认折叠、点击展开。
 *
 * 2026-10-19 窄容器表格卡片化(仅 chat variant;report/溯源正文零改动):折叠只治「行被撑高」,
 * 治不了「列被挤窄」——工作区右栏「对话」页签内容区仅 ~500px,六列清单每列分到 ~80px,
 * 中文一格 4-5 字竖成条。现在 chat 表格外套 .md-table-wrap,index.css 的 @container
 * ≤640px 时整表折成竖排卡片,字段名由表头经 td 的 data-label 注入(::before 显示)。
 *
 * 2026-10-26 卡片化加列数闸(仅 chat variant):上条的 @container 与列数无关 ⇒ 三列质检表
 * (`| # | 级 | 问题 |`)、四列评分表(`| 维度 | 轴 | 得分 | 依据 |`)在窄栏也被折成堆叠块,
 * 而它们头两列只有 1-2 字、从未被挤窄——一条发现从 1 行膨胀成 3 个带标题的块。卡片化本是
 * 为「列多到挤」而设,故只对 ≥CARDIFY_MIN_COLS 列的表生效(窄键表保持表格 = 一条一行)。
 */

// eslint-disable-next-line @typescript-eslint/no-explicit-any
type ComponentsMap = Record<string, any>;

/** 可承载行内文本的元素(溯源角标替换只发生在这类元素内部;code/table 结构不碰)。 */
const TEXT_BEARING: readonly string[] = ['p', 'li', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'td', 'th', 'strong', 'em', 'blockquote'];

type MdProps = { children?: ReactNode };
type MdComp = (props: MdProps) => ReactNode;

// ── 长表格逐行折叠（2026-10-16，仅 chat variant）────────────────────────────────
// 双层阈值对应用户口径「内容不是很多的表格可以不折叠」：表级闸先挡住短表（整表原样），
// 行级闸只折长行（如优化清单的「问题·建议」「怎么处理」列）。
const TABLE_FOLD_CHARS = 600;
const TABLE_FOLD_ROWS = 8;
const ROW_FOLD_CHARS = 120;
/** 卡片化列数闸（2026-10-26）：列数 ≥ 本值才折成竖排卡片；窄键表（质检 3 列 / 评分 4 列）
 *  保持表格形态。阈值 5 对应「六列清单每列 ~80px 竖成条」这个原始病象。 */
const CARDIFY_MIN_COLS = 5;

/** 表级折叠闸：false=整表原样（表太短）。 */
const TableFoldCtx = createContext(false);
/** 表头字段名（按列序）：卡片化时经 cloneElement 注入各数据单元格的 data-label。 */
const TableLabelsCtx = createContext<readonly string[]>([]);
/** 折叠态 + 展开控件（由 FoldableRow 经 cloneElement 注入首列单元格）。 */
type FoldState = { folded: boolean; toggle: ReactNode };

/** 递归取元素子树纯文本（表头取字段名、阈值判定共用）。 */
function textOf(node: ReactNode): string {
  if (node == null || typeof node === 'boolean') return '';
  if (typeof node === 'string' || typeof node === 'number') return String(node);
  if (Array.isArray(node)) return node.map(textOf).join('');
  if (isValidElement(node)) return textOf((node.props as MdProps).children);
  return '';
}

/** 递归取元素子树纯文本长度（表级/行级阈值判定用）。 */
function textLen(node: ReactNode): number {
  return textOf(node).length;
}

/** 从 thead 首行取各列字段名（data-label 来源；无表头返回空数组=不注入）。 */
function headerLabels(children: ReactNode): string[] {
  for (const child of Children.toArray(children)) {
    if (!isValidElement(child) || child.type !== 'thead') continue;
    for (const row of Children.toArray((child.props as MdProps).children)) {
      if (!isValidElement(row)) continue;
      return Children.toArray((row.props as MdProps).children).map((c) => textOf(c).trim());
    }
  }
  return [];
}

/** 表头单元格基元（折叠路径按元素身份识别表头行，故须模块级常量）。 */
const MdTh = ({ children }: MdProps) => (
  <th style={{ border: '1px solid var(--sem-border)', padding: '6px 10px', background: 'var(--sem-band-bg)', textAlign: 'left' }}>{children}</th>
);

/** 数据单元格基元：折叠态内容裁切容器（2026-10-26 起**每格**都挂，见 FoldableRow）。
 *  裁切本身（2 行 + 省略号）由 index.css 的 .md-clamp 在**卡片态**施加——表格态宽度够、
 *  整行不裁（表格态若一并裁，窄列如 F-id 会被切掉半个指纹，值就读不到了）。
 *  展开控件只由首列携带（其余格的 toggle 为 null）。
 *  data-label=表头字段名，只在窄容器卡片化（index.css @container .md-wide）时由 ::before 显示，
 *  宽容器/表格形态下不参与渲染。 */
const MdTd = ({ children, __fold, 'data-label': dataLabel }: MdProps & { __fold?: FoldState; 'data-label'?: string }) => (
  <td data-label={dataLabel} style={{ border: '1px solid var(--sem-border)', padding: '6px 10px' }}>
    {__fold ? (
      <>
        {__fold.folded ? <div className="md-clamp">{children}</div> : children}
        {__fold.toggle}
      </>
    ) : children}
  </td>
);

/**
 * 可折叠行（仅 chat variant）。
 *
 * <p><b>必须模块级</b>：定义在父组件内会随流式每帧渲染重置 expanded
 * （同 WritingAgentView.DialogueBubble 的 2026-10-13 教训）。表头行一律原样 &lt;tr&gt;，
 * 短行原样 &lt;tr&gt; 但**仍挂 data-label**（卡片化与折叠是两件事：窄容器里短行也要字段名）。
 */
function FoldableRow({ children }: MdProps) {
  const eligible = useContext(TableFoldCtx);
  const labels = useContext(TableLabelsCtx);
  const [folded, setFolded] = useState(true);
  const cells = Children.toArray(children);
  const isHeader = cells.some((c) => isValidElement(c) && c.type === MdTh);
  if (isHeader) return <tr>{children}</tr>;
  const labeled = Children.map(cells, (c, i) =>
    isValidElement(c) && i < labels.length
      ? cloneElement(c as ReactElement<{ 'data-label'?: string }>, { 'data-label': labels[i] })
      : c);
  if (!(eligible && textLen(children) > ROW_FOLD_CHARS)) return <tr>{labeled}</tr>;
  const toggle = (
    <span
      className="md-row-toggle"
      onClick={(e) => { e.stopPropagation(); setFolded((v) => !v); }}
      style={{ display: 'inline-block', marginTop: 4, color: 'var(--sem-primary)', cursor: 'pointer', fontSize: 12, userSelect: 'none' }}
    >
      {folded ? '▸ 展开' : '▾ 收起'}
    </span>
  );
  // 折叠态注入**所有**单元格（2026-10-26）：此前只给 i===0 注入，而首列是短的「项」列
  // ⇒ 裁切形同虚设——长文本都在「问题·建议」「怎么处理」列，从没被裁过，行高并没降下来。
  // 展开控件仍只挂首列（一行一个入口，避免每格一个「▸ 展开」）。
  const withFold = Children.map(labeled, (c, i) =>
    isValidElement(c)
      ? cloneElement(c as ReactElement<MdProps & { __fold?: FoldState }>, {
          __fold: { folded, toggle: i === 0 ? toggle : null },
        })
      : c);
  // 行光标不写行内样式：整行可点**只在卡片态**成立（表格态不裁、点了没有任何变化），
  // 由 index.css 的 .md-foldable 按「是否卡片态」给 default / pointer（见该处注释）。
  return (
    <tr
      className="md-foldable"
      onClick={(e) => {
        const el = e.target as HTMLElement;
        if (el && el.closest && el.closest('a, button')) return; // 链接/按钮不触发展开
        setFolded((v) => !v);
      }}
    >
      {withFold}
    </tr>
  );
}

export function buildMarkdownComponents(
  variant: 'chat' | 'report',
  wrapText?: (children: ReactNode) => ReactNode,
): ComponentsMap {
  const report = variant === 'report';
  // 对文本类元素,先过 wrapText 再交给原样式组件(无钩子时原样)。额外 props 透传:
  // 折叠路径给首列 td 注入 __fold,包装器吞掉就没折叠控件了。
  const t = (Tag: MdComp) =>
    wrapText
      ? ({ children, ...rest }: MdProps) => <Tag {...rest}>{wrapText(children)}</Tag>
      : Tag;
  const tableStyle = { borderCollapse: 'collapse' as const, width: '100%', margin: '8px 0', fontSize: 13 };
  const map: ComponentsMap = {
    // chat：外套 .md-table-wrap（index.css @container ≤640px 时**宽表**折成竖排卡片，字段名走
    // 各 td 的 data-label）。列数闸见 CARDIFY_MIN_COLS：窄键表不挂 .md-wide ⇒ 窄栏保持表格。
    // report/溯源正文不套壳、不注入 label，逐字节零改动。
    table: ({ children }: MdProps) => {
      if (report) return <table style={tableStyle}>{children}</table>;
      const labels = headerLabels(children);
      // 无表头（labels 为空）不卡片化：没有字段名，卡片化出来只有裸值、更不可读。
      const cardify = labels.length >= CARDIFY_MIN_COLS;
      return (
        <TableLabelsCtx.Provider value={labels}>
          <TableFoldCtx.Provider
            value={Children.count(children) > TABLE_FOLD_ROWS || textLen(children) > TABLE_FOLD_CHARS}
          >
            <div className="md-table-wrap">
              <table className={cardify ? 'md-wide' : undefined} style={tableStyle}>{children}</table>
            </div>
          </TableFoldCtx.Provider>
        </TableLabelsCtx.Provider>
      );
    },
    th: t(MdTh),
    td: t(MdTd),
    code: ({ children, className }: MdProps & { className?: string }) => {
      const isBlock = className?.includes('language-');
      return isBlock ? (
        <pre style={{ background: 'var(--sem-bg-subtle)', padding: 12, borderRadius: 6, overflow: 'auto', fontSize: 12 }}>
          <code>{children}</code>
        </pre>
      ) : (
        <code style={{ background: 'var(--sem-divider)', padding: '2px 4px', borderRadius: 3, fontSize: 12 }}>{children}</code>
      );
    },
    pre: ({ children }: MdProps) => <>{children}</>, // pre 由 code 处理,避免双重包裹
    h1: t(({ children }: MdProps) => <h1 style={{ fontSize: report ? 22 : 18, margin: report ? '16px 0 10px' : '12px 0 8px', fontWeight: 700 }}>{children}</h1>),
    h2: t(({ children }: MdProps) => <h2 style={{ fontSize: report ? 18 : 16, margin: report ? '14px 0 8px' : '12px 0 8px', fontWeight: 700, borderBottom: report ? '1px solid var(--sem-border)' : 'none', paddingBottom: report ? 4 : 0 }}>{children}</h2>),
    h3: t(({ children }: MdProps) => <h3 style={{ fontSize: report ? 16 : 15, margin: report ? '12px 0 6px' : '10px 0 6px', fontWeight: 600 }}>{children}</h3>),
    p: t(({ children }: MdProps) => <p style={{ margin: report ? '8px 0' : '3px 0', lineHeight: report ? 1.7 : 1.4 }}>{children}</p>),
    ul: ({ children }: MdProps) => <ul style={{ margin: report ? '8px 0' : '4px 0', paddingLeft: 20 }}>{children}</ul>,
    ol: ({ children }: MdProps) => <ol style={{ margin: report ? '8px 0' : '4px 0', paddingLeft: 20 }}>{children}</ol>,
    li: t(({ children }: MdProps) => <li style={{ margin: '2px 0', lineHeight: report ? 1.7 : 1.4 }}>{children}</li>),
    blockquote: t(({ children }: MdProps) => (
      <blockquote style={{ borderLeft: '3px solid var(--sem-primary)', margin: '8px 0', padding: '4px 12px', color: 'var(--sem-text-secondary)' }}>{children}</blockquote>
    )),
  };
  if (!report) map.tr = FoldableRow;   // 仅 chat 折叠;report 表行原样 <tr>
  return map;
}

/**
 * 渲染前内容规整：行首 ATX 标题 `#` 后补空格（模型常输出 `##5.1`，CommonMark 要求
 * `#` 后空格，否则渲染不出标题、原文 `##5.1` 漏出）。存量会话 DB 已存无空格标题，
 * 靠本函数在渲染层兼容（后端 normalize 只治新数据）。对正常文本是恒等变换；
 * fenced code block 内的行不处理（代码里 `#` 是注释）。
 */
export function normalizeMarkdownContent(content: string): string {
  if (!content) return content;
  // 2026-09-12：换行兜底——上游落库链路某环节把真换行(0x0A)序列化成了字面"\n"(反斜杠+n 两字符)，
  // react-markdown 不识别字面"\n"为换行 → 标题与正文粘连成一行。渲染前把字面"\n"还原为真换行。
  // 仅当含字面反斜杠+n 才处理（正常 content 真换行 indexOf 命不到，恒等跳过）；fenced code block 外。
  if (content.indexOf('\\n') >= 0) {
    const lines = content.split('\n');
    let inFence = false;
    const out: string[] = [];
    for (const line of lines) {
      const trimmed = line.trimStart();
      if (trimmed.startsWith('```')) {
        inFence = !inFence;
        out.push(line);
        continue;
      }
      out.push(inFence ? line : line.replace(/\\n/g, '\n'));
    }
    content = out.join('\n');
  }
  if (content.indexOf('#') < 0) return content;
  // 行中标题补换行（2026-09-13）：agent-core 丢纯换行 chunk 时标题嵌正文行中
  // （"…正文###4.2标题###4.2.1标题正文…"整行无换行），react-markdown 不认行中 ### → 全部粘连。
  // 标题模式 "#{2,4}数字.数字" 在报告中足够独特，前补换行落到行首不误伤正文。
  // 后端 FixNewlineLostHeadings 已修新写作（schema 精确拆）；存量已粘连章节（DB 真无换行）
  // 靠本兜底恢复标题可读，无需重写。fenced code block 内不处理。
  {
    let inFence2 = false;
    const expanded: string[] = [];
    for (const rawLine of content.split('\n')) {
      const t2 = rawLine.trimStart();
      if (t2.startsWith('```')) { inFence2 = !inFence2; expanded.push(rawLine); continue; }
      expanded.push(inFence2 ? rawLine : rawLine.replace(
        /#{2,4}\s*\d+(?:\.\d+)*(?=\s*\S)/g,
        (m, off: number) => (off > 0 ? '\n\n' : '') + m));
    }
    content = expanded.join('\n');
  }
  const lines = content.split('\n');
  let inFence = false;
  for (let i = 0; i < lines.length; i++) {
    const trimmed = lines[i].trimStart();
    if (trimmed.startsWith('```')) {
      inFence = !inFence;
      continue;
    }
    if (inFence) continue;
    if (/^#{1,6}(?!#)(?=\S)/.test(trimmed)) {
      const indent = lines[i].slice(0, lines[i].length - trimmed.length);
      lines[i] = indent + trimmed.replace(/^(#{1,6})(?!#)(?=\S)/, '$1 ');
    }
  }
  return lines.join('\n');
}

/** 组件映射按 variant 模块级缓存（2026-09-23 流式节奏第二轮 memo）：此前每次渲染重建
 * 全套组件函数，组件身份漂移导致 ReactMarkdown 子树反复重挂载；缓存后身份稳定。
 * CitationMarkdown 等带 wrapText 钩子的调用仍直接调 buildMarkdownComponents，不走缓存。 */
const COMPONENTS_CACHE: Record<'chat' | 'report', ComponentsMap> = {
  chat: buildMarkdownComponents('chat'),
  report: buildMarkdownComponents('report'),
};

function MarkdownBody({ content, variant = 'chat' }: { content: string; variant?: 'chat' | 'report' }) {
  return (
    <div className="markdown-body" style={{ wordBreak: 'break-word' }}>
      <ReactMarkdown remarkPlugins={[remarkGfm]} components={COMPONENTS_CACHE[variant]}>
        {normalizeMarkdownContent(content)}
      </ReactMarkdown>
    </div>
  );
}

/**
 * 按值 memo（2026-09-23 流式节奏第二轮，与 chapterSlices.ChapterSliceBody 同款比较语义）：
 * 流式期间 store 每 50ms flush 一次整树，历史消息 content 字符串值不变——按值比较直接
 * 跳过 ReactMarkdown 的 normalize+全量重新解析。此前无 memo，每拍全会话 markdown 重解析
 * （老会话几十条长消息每拍数百 ms，打字机被拖成 20+ 字/拍，09-23 新老会话对照实验实锤）。
 */
export default memo(MarkdownBody, (prev, next) =>
  prev.content === next.content && prev.variant === next.variant);

export { TEXT_BEARING };
