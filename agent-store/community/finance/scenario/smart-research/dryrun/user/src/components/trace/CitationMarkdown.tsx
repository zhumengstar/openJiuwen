import React, { useMemo, type ReactNode } from 'react';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import {
  CITATION_MARK_RE,
  markMatchToRawId,
  parseCiteId,
  toCiteId,
} from './contract';
import { buildMarkdownComponents, normalizeMarkdownContent } from '../Markdown';
import CitationBadge from './CitationBadge';

/**
 * 正文行内可匹配区间(值匹配回填插槽,场景提供):
 *   EDD(DB 拉取型)正文没有显式 [cite:] 标记,由 matchInline 在文本里找出
 *   字段值片段并给出 citeId;LLM 写作型场景用显式标记,不需要此插槽。
 *
 * keepText 语义:值匹配命中的片段本身就是正文内容——保留原文、在片段后
 * 追加角标(keepText: true);显式标记是纯标记非正文,整体替换成角标
 * (keepText 缺省 false)。
 */
export interface InlineCiteRange {
  start: number;
  end: number;
  citeId: string;
  /** true:保留区间原文,角标追加在原文后(值匹配);缺省:区间替换为角标(显式标记) */
  keepText?: boolean;
  /** 角标 hover 展示的来源标签(来源注记回填时传注记原文,如「示例网」;缺省显示 citeId) */
  label?: string;
  /** true:区间静默剥离,不渲染任何节点(无对应溯源的来源注记,正文只留角标不留文本) */
  hide?: boolean;
  /** true:占位角标——「点不开的溯源」(2026-09-23 用户定案)。池拉取失败/为空时,
   *  来源注记不裸显不 hide,渲染成不可点的中性灰胶囊;citeId 为空,由 CitationBadge 兜底 */
  placeholder?: boolean;
  /** 角标 hover 内容摘要(溯源记录 snippet 截断,由来源注记匹配器回填;缺省不显示) */
  preview?: string;
  /** 外链角标(2026-10-08):注记自带 URL 但池未命中/池空时降级——点击直接开原文,
   *  不走溯源卡;citeId 为空。与导出件 ReportSourceAppendix 的 URL 角标同语义 */
  href?: string;
}

function rangesOverlap(a: InlineCiteRange, b: InlineCiteRange): boolean {
  return a.start < b.end && b.start < a.end;
}

/**
 * 把一段文本按区间拆成 文本/角标 交替节点。区间须不重叠且 citeId 合法
 * (调用方已过滤排序)。
 */
function splitByRanges(
  text: string,
  ranges: InlineCiteRange[],
  onOpen?: (citeId: string) => void,
  keyPrefix = 'c',
): ReactNode[] {
  const parts: ReactNode[] = [];
  let last = 0;
  ranges.forEach((r, i) => {
    if (r.start > last) parts.push(text.slice(last, r.start));
    if (r.hide) {
      // 静默剥离:无对应溯源的来源注记,正文不留文本
      last = r.end;
      return;
    }
    const badge = (
      <CitationBadge
        key={`${keyPrefix}-${i}`}
        citeId={r.citeId}
        label={r.label}
        preview={r.preview}
        placeholder={r.placeholder}
        href={r.href}
        onOpen={onOpen}
      />
    );
    if (r.keepText) {
      // 值匹配:保留原文,角标追加在值后(正文一字不挖)
      parts.push(text.slice(r.start, r.end));
      parts.push(badge);
    } else {
      // 显式标记:标记本身非正文,替换为角标
      parts.push(badge);
    }
    last = r.end;
  });
  if (last < text.length) parts.push(text.slice(last));
  return parts;
}

/**
 * 四源统一正文渲染器(统一交互规范:报告正文角标 → 溯源页签证据卡)。
 *
 * 数据通路两路合一:
 *   1. 显式标记(写作型场景产出):[cite:db:X:1.2] / [ivr_xxx] / [uuid],正则扫描;
 *   2. 值匹配(拉取型场景回填,如 EDD):matchInline 插槽在纯文本中找字段值区间。
 * 两者重叠时显式标记优先;标记落在 code/table 结构内不替换(code 保 verbatim)。
 *
 * 排版复用 Markdown.buildMarkdownComponents(与共享渲染器零漂移);对话气泡
 * 仍用 Markdown,不受本组件影响。
 */
export default function CitationMarkdown({
  content,
  variant = 'report',
  onOpen,
  matchInline,
}: {
  content: string;
  variant?: 'chat' | 'report';
  /** 角标点击回调(场景接 openTrace → 溯源页签定位) */
  onOpen?: (citeId: string) => void;
  /** 值匹配插槽:对一段纯文本返回可标区间(EDD 用 citations.field_value 唯一命中) */
  matchInline?: (text: string) => InlineCiteRange[];
}) {
  const splitText = useMemo(() => {
    return (text: string, keyPrefix: string): ReactNode => {
      // 1) 显式标记扫描
      const ranges: InlineCiteRange[] = [];
      const re = new RegExp(CITATION_MARK_RE.source, 'g');
      let m: RegExpExecArray | null;
      while ((m = re.exec(text)) !== null) {
        const citeId = toCiteId(markMatchToRawId(m));
        if (citeId) {
          // 显式标记整体替换为角标(keepText 缺省 false)。
          // EDD(db:)标记由后端拼在值文本后(如 "客户甲[cite:db:...]")——区间是标记
          // 本身(非值),替换掉标记只留角标;值文本"客户甲"在标记前、不在区间内,自然保留,
          // 呈现 = 值 + 胶囊。IVR/投价(kb:/ivr_/uuid)同理替换为角标。
          ranges.push({ start: m.index, end: m.index + m[0].length, citeId });
        }
      }
      // 2) 值匹配插槽(仅无显式标记的文本段;与显式区间重叠的丢弃)
      if (matchInline && ranges.length === 0) {
        for (const r of matchInline(text)) {
          if ((r.citeId || r.hide || r.placeholder || r.href) && r.end > r.start && !ranges.some((x) => rangesOverlap(x, r))) {
            ranges.push(r);
          }
        }
      }
      if (ranges.length === 0) return text;
      const valid = ranges.filter((r) => r.hide || r.placeholder || r.href || parseCiteId(r.citeId));
      if (valid.length === 0) return text;
      valid.sort((a, b) => a.start - b.start);
      const nodes = splitByRanges(text, valid, onOpen, keyPrefix);
      return nodes.length === 1 ? nodes[0] : <>{nodes}</>;
    };
  }, [matchInline, onOpen]);

  const components = useMemo(() => {
    return buildMarkdownComponents(variant, (children) =>
      React.Children.map(children, (child, i) => {
        if (typeof child === 'string') {
          return splitText(child, `cm${i}`);
        }
        return child;
      }),
    );
  }, [variant, splitText]);

  return (
    <div className="markdown-body" style={{ wordBreak: 'break-word' }}>
      <ReactMarkdown remarkPlugins={[remarkGfm]} components={components}>
        {normalizeMarkdownContent(content)}
      </ReactMarkdown>
    </div>
  );
}
