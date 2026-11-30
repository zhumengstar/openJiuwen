import { useState, useRef, useEffect, memo, useCallback } from 'react';
import type { ComponentType } from 'react';
import Markdown from '@/components/Markdown';
import type { WritingChapter, WritingRenderBodyProps } from '@/fragment-contract';
import type { Message, Thread } from '@/types';

/**
 * 报告写作三栏 — 中栏正文区(章节大纲 rail + 章节正文)。
 *
 * 框架级组件,由 {@link WritingAgentView} 调用。章节定义(几章/标题)由碎片 manifest 声明,
 * 经 WritingAgentView 计算成 chapters 状态后传入;本组件只管渲染机制(大纲状态图标、
 * 点击联动滚动、子节折叠、Markdown 正文、撰写中转圈),不含任何报告特定逻辑。
 *
 * 与 standalone-report/ReportPanel 的区别:CHAPTER_ORDER/CHAPTER_LABELS 不再硬编码,
 * 从 chapters 配置(碎片声明)驱动。
 */

export interface Chapter {
  id: string;
  label: string;
  content: string;
  streaming: boolean;
  done: boolean;
  /** 重写轮"待重写"（上一轮完成、本轮还没轮到）——灰态，区别于本轮完成的绿✓ */
  stale?: boolean;
}

interface ReportPanelProps {
  /** 章节定义(顺序即大纲顺序,碎片声明)——用于 label 映射 */
  chapterDefs: WritingChapter[];
  /** 章节状态(框架从消息流计算) */
  chapters: Chapter[];
  /** 当前撰写中的章节 id */
  activeChapterId: string;
  /** agent 显示名(正文底部标注) */
  agent?: string | null;
  /** 章节 → 子节标题列表(outline 生成后推送,含层级 level 0=一级子节 1=二级) */
  subSections?: Map<string, { text: string; level: number }[]>;
  /** 正文渲染扩展点(碎片声明 writing.renderBody 时接管章节正文渲染;缺省 Markdown) */
  renderBody?: ComponentType<WritingRenderBodyProps>;
  /** 当前会话消息/线程(renderBody 的值匹配回填上下文) */
  renderBodyMessages?: Message[];
  renderBodyThread?: Thread | null;
  /** 选中引用回调（可选）：中栏正文选段后带章节/节号预填对话输入框；不传则无此交互 */
  onSelectionQuote?: (q: SelectionQuote) => void;
  /** 自由写作（v5 §3.3 F3）：会话大纲状态。'draft'=L2 草案待用户确认（rail 打「待确认」徽标，
   *  正文区显示"待确认"提示而非"等待生成…"）；'frozen'/undefined=存量行为（逐字不变）。 */
  outlineStatus?: 'draft' | 'frozen';
  /** 自由写作报告主题（L2 researchOverview.subject）。传了就用它当报告标题——
   *  会话标题是用户原话（可能是「深入浅出的研究一下[X]，并总结发现。」这类模板句），
   *  直接当报告名既长又不像标题。存量场景不传，走 thread.title，逐字不变。 */
  reportSubject?: string;
}

const ACTIVE_COLOR = 'var(--sem-primary)';
const TEXT_PRIMARY = 'var(--sem-text-strong)';
const TEXT_DISABLED = 'var(--sem-text-tertiary)';

/** 1..99 → 中文数字（十一、二十、二十一…），≥100 回退阿拉伯数字——章节数不设上限。 */
function toChineseNum(num: number): string {
  if (num <= 0 || num >= 100) return String(num);
  const D = ['', '一', '二', '三', '四', '五', '六', '七', '八', '九'];
  const t = Math.floor(num / 10);
  const o = num % 10;
  return t === 0 ? D[o] : `${t > 1 ? D[t] : ''}十${o > 0 ? D[o] : ''}`;
}

/** 章节显示标题:从 chapterDefs 查 label,序号转中文(第一章 结论)。 */
function getChapterDisplayTitle(chapterDefs: WritingChapter[], id: string): string {
  const def = chapterDefs.find((c) => c.id === id);
  const label = def?.label || '';
  // 从 id 提取章号(chapter_ch1 → 1)
  const numMatch = id.match(/ch?(\d+)$/);
  const num = numMatch ? parseInt(numMatch[1], 10) : 0;
  const cn = toChineseNum(num);
  return label ? `第${cn}章 ${label}` : id;
}

/** 章节状态图标:✓完成 / ◌撰写中 / ○待生成 / ○灰待重写 */
function ChapterStatusIcon({ chapter, active }: { chapter: Chapter; active: boolean }) {
  const size = 16;
  if (chapter.stale) {
    return (
      <span title="待重写" style={{ width: size, height: size, flexShrink: 0, display: 'inline-flex', alignItems: 'center', justifyContent: 'center', borderRadius: '50%', background: 'var(--sem-border)', color: '#fff', fontSize: 10, lineHeight: 1, fontWeight: 700 }}>○</span>
    );
  }
  if (chapter.done) {
    return (
      <span style={{ width: size, height: size, flexShrink: 0, display: 'inline-flex', alignItems: 'center', justifyContent: 'center', borderRadius: '50%', background: 'var(--sem-success)', color: '#fff', fontSize: 10, lineHeight: 1, fontWeight: 700 }}>✓</span>
    );
  }
  if (chapter.streaming) {
    return (
      <span style={{ width: size, height: size, flexShrink: 0, borderRadius: '50%', border: `2px solid ${ACTIVE_COLOR}`, borderTopColor: 'rgba(23,107,117,0.3)', display: 'inline-block', animation: 'spin 0.8s linear infinite' }} />
    );
  }
  return (
    <span style={{ width: size, height: size, flexShrink: 0, borderRadius: '50%', border: '1.5px solid var(--sem-border)', display: 'inline-block' }} />
  );
}

const OutlineItem = memo(function OutlineItem({
  chapterDefs,
  chapter,
  active,
  onClick,
  subSections,
}: {
  chapterDefs: WritingChapter[];
  chapter: Chapter;
  active: boolean;
  onClick: () => void;
  subSections?: { text: string; level: number }[];
}) {
  const hasContent = chapter.content.trim().length > 0;
  const title = getChapterDisplayTitle(chapterDefs, chapter.id);
  const [expanded, setExpanded] = useState(false);
  const hasSubs = subSections && subSections.length > 0;
  return (
    <div>
      <button
        type="button"
        onClick={() => { if (hasSubs) setExpanded(!expanded); onClick(); }}
        style={{
          width: '100%',
          textAlign: 'left',
          padding: '8px 10px',
          fontSize: 13,
          color: active ? ACTIVE_COLOR : hasContent ? TEXT_PRIMARY : TEXT_DISABLED,
          fontWeight: active ? 600 : 400,
          background: active ? 'var(--sem-primary-soft)' : 'transparent',
          border: 'none',
          borderLeft: active ? `3px solid ${ACTIVE_COLOR}` : '3px solid transparent',
          cursor: 'pointer',
          transition: 'all 0.2s ease',
          display: 'flex',
          alignItems: 'center',
          gap: 8,
        }}
      >
        <ChapterStatusIcon chapter={chapter} active={active} />
        <span style={{ whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis', flex: 1 }}>{title}</span>
        {hasSubs && (
          <span style={{ fontSize: 10, color: 'var(--sem-text-secondary)', flexShrink: 0 }}>{expanded ? '▾' : '▸'}</span>
        )}
      </button>
      {hasSubs && expanded && (
        <div style={{ paddingLeft: 4, paddingRight: 4, paddingBottom: 4 }}>
          {subSections!.map((sub, i) => {
            const subId = `${chapter.id}_sub_${i}`;
            return (
              <div
                key={i}
                onClick={() => {
                  const el = document.getElementById(subId);
                  el?.scrollIntoView({ behavior: 'smooth', block: 'start' });
                }}
                style={{
                  fontSize: 11,
                  color: active ? 'var(--sem-primary)' : 'var(--sem-text-secondary)',
                  padding: '2px 0',
                  paddingLeft: 20 + sub.level * 16,
                  whiteSpace: 'nowrap',
                  overflow: 'hidden',
                  textOverflow: 'ellipsis',
                  cursor: 'pointer',
                }}
              >
                {sub.text}
              </div>
            );
          })}
        </div>
      )}
    </div>
  );
});

// 按节 memo 渲染（2026-09-23 流式节奏修复）：切节片+按值记忆，流式时只有正在写的节重新解析
import { splitChapterSlices, ChapterSliceBody, sliceSectionNo } from './writingKit/chapterSlices';

/** 选中引用（2026-09-27）：中栏正文选段 → 定位章节/节号 → 预填对话输入框（修改要求走既有对话链路）。 */
export interface SelectionQuote {
  /** 章显示标题（getChapterDisplayTitle，如「第2章 公司分析」）——选区**起点**所在章 */
  chapterTitle: string;
  /** 起点节号（sliceSectionNo，如 1.3.2）；章标题/前言选段无节号 → null */
  sectionNo: string | null;
  /** 终点节号（选区终点所在节片；同节选区与 sectionNo 相同，终点落前言 → null） */
  sectionEnd: string | null;
  /** 终点章标题（仅跨章选区非空——拼装时两端都要带章引用；同章恒 null） */
  chapterEndTitle: string | null;
  /** 选中文本快照（空白压缩+截断 10 字，采集时定格，流式漂移无关） */
  text: string;
}

const ChapterSection = memo(function ChapterSection({
  chapterDefs,
  chapter,
  active,
  subSections,
  renderBody: RenderBody,
  renderBodyMessages,
  renderBodyThread,
}: {
  chapterDefs: WritingChapter[];
  chapter: Chapter;
  active: boolean;
  subSections?: { text: string; level: number }[];
  renderBody?: ComponentType<WritingRenderBodyProps>;
  renderBodyMessages?: Message[];
  renderBodyThread?: Thread | null;
}) {
  const title = getChapterDisplayTitle(chapterDefs, chapter.id);
  const contentRef = useRef<HTMLDivElement>(null);

  // Markdown 渲染后给正文中的 heading 加锚点 id(子节点击联动用)
  useEffect(() => {
    if (!contentRef.current || !subSections?.length) return;
    const headings = contentRef.current.querySelectorAll('h2, h3, h4');
    headings.forEach((el, i) => {
      el.id = `${chapter.id}_sub_${i}`;
    });
  }, [chapter.content, chapter.id, subSections]);

  return (
    <section
      id={chapter.id}
      style={{
        minHeight: 160,
        marginBottom: 32,
        paddingBottom: 24,
        borderBottom: '1px solid var(--sem-divider)',
      }}
    >
      <div
        style={{
          fontSize: 20,
          fontWeight: 600,
          color: active ? ACTIVE_COLOR : TEXT_PRIMARY,
          margin: '0 0 16px 0',
          paddingBottom: 8,
          borderBottom: `2px solid ${active ? ACTIVE_COLOR : 'transparent'}`,
          display: 'inline-flex',
          alignItems: 'center',
          gap: 10,
          minWidth: 120,
          transition: 'all 0.2s ease',
        }}
      >
        {title}
        {chapter.streaming && (
          <span style={{ fontSize: 12, fontWeight: 400, color: 'var(--sem-text-secondary)', display: 'inline-flex', alignItems: 'center', gap: 6 }}>
            <span style={{ width: 12, height: 12, borderRadius: '50%', border: `2px solid ${ACTIVE_COLOR}`, borderTopColor: 'rgba(23,107,117,0.3)', display: 'inline-block', animation: 'spin 0.8s linear infinite' }} />
            撰写中
          </span>
        )}
      </div>
      {chapter.content ? (
        <div ref={contentRef} style={{ position: 'relative', fontSize: 14, lineHeight: 1.8, color: 'var(--sem-text-strong)' }}>
          {splitChapterSlices(chapter.content).map((slice, i) => {
            const sec = sliceSectionNo(slice);
            return (
              // data-quote-*：选中引用定位锚（选段 → closest 拿章节 id+节号，见 ReportPanel onMouseUp）
              <div key={i} data-quote-chapter={chapter.id} data-quote-section={sec ?? ''}>
                <ChapterSliceBody
                  content={slice}
                  renderBody={RenderBody}
                  variant="report"
                  messages={renderBodyMessages}
                  thread={renderBodyThread}
                />
              </div>
            );
          })}
          {chapter.streaming && <span className="ivr-typing-cursor" />}
        </div>
      ) : (
        <div style={{ color: TEXT_DISABLED, padding: '32px 0', textAlign: 'center', fontSize: 14 }}>
          {chapter.streaming ? '正在撰写…' : '等待生成…'}
        </div>
      )}
    </section>
  );
});

export default function ReportPanel({ chapterDefs, chapters, activeChapterId, agent, subSections, renderBody, renderBodyMessages, renderBodyThread, onSelectionQuote, outlineStatus, reportSubject }: ReportPanelProps) {
  const mainRef = useRef<HTMLDivElement>(null);
  // 用户主动上滚时暂停自动追底（流式逐 token 增长时，滚动到底部跟随正文输出）
  const userScrolledUpRef = useRef(false);
  // 当前 active 章上一次看到的 content 长度（检测增长）
  const lastActiveLenRef = useRef(0);

  // 当前生成章节变化时自动滚动到对应区块
  useEffect(() => {
    if (!activeChapterId) return;
    const el = document.getElementById(activeChapterId);
    if (el && mainRef.current) {
      el.scrollIntoView({ behavior: 'smooth', block: 'start' });
    }
  }, [activeChapterId]);

  // 章节正文逐 token 增长时自动滚到底部（跟随输出）。仅当用户没主动上滚时。
  useEffect(() => {
    const active = chapters.find((c) => c.id === activeChapterId);
    const len = active?.content?.length ?? 0;
    if (len > lastActiveLenRef.current) {
      lastActiveLenRef.current = len;
      const el = mainRef.current;
      if (el && !userScrolledUpRef.current) {
        // 滚动到主容器内容底部（含 paddingBottom 48，scrollHeight 已含）
        el.scrollTop = el.scrollHeight;
      }
    }
  }, [chapters, activeChapterId]);

  const handleMainScroll = () => {
    const el = mainRef.current;
    if (!el) return;
    // 距底部 > 120px 视为用户主动上滚，停止自动追底
    userScrolledUpRef.current = (el.scrollHeight - el.scrollTop - el.clientHeight) > 120;
  };

  // 选中引用（2026-09-27）：mouseup 时捕获非折叠选区 → 起点所在节片的 data-quote-* 锚
  // 解析章节/节号 → 回调预填对话输入框。文本采集时定格快照（流式漂移无关）；选区清空防重复触发。
  const handleMouseUp = useCallback(() => {
    if (!onSelectionQuote) return;
    const sel = window.getSelection();
    if (!sel || sel.isCollapsed || sel.rangeCount === 0) return;
    const text = sel.toString().replace(/\s+/g, ' ').trim();
    if (!text) return;
    // 起止都落在正文容器内才引用（防从对话区拖选混入）；跨章取起点所在节
    const nodeEl = (n: Node | null): Element | null =>
      n instanceof Element ? n : n?.parentElement ?? null;
    const startWrap = nodeEl(sel.anchorNode)?.closest('[data-quote-chapter]');
    const endWrap = nodeEl(sel.focusNode)?.closest('[data-quote-chapter]');
    if (!startWrap || !endWrap || !mainRef.current?.contains(startWrap) || !mainRef.current?.contains(endWrap)) return;
    const startChapter = startWrap.getAttribute('data-quote-chapter') || '';
    const endChapter = endWrap.getAttribute('data-quote-chapter') || '';
    onSelectionQuote({
      chapterTitle: getChapterDisplayTitle(chapterDefs, startChapter),
      sectionNo: startWrap.getAttribute('data-quote-section') || null,
      // 终点两端都带上（2026-09-27 用户实测：跨节选段只记起点，DeepAgent 猜错另一节）——
      // 跨节/跨章由拼装方（WritingAgentView）按差异决定展示形态
      sectionEnd: endWrap.getAttribute('data-quote-section') || null,
      chapterEndTitle: endChapter !== startChapter ? getChapterDisplayTitle(chapterDefs, endChapter) : null,
      // 只取前 10 字：引文是「哪段」的提示（定位靠章节号，正文由后端 read_chapter 取全），右栏输入框窄
      text: text.length > 10 ? `${text.slice(0, 10)}…` : text,
    });
    sel.removeAllRanges();
  }, [onSelectionQuote, chapterDefs]);

  const completed = chapters.filter((c) => c.done).length;

  // FRC UI 2026-10-08：报告纸面化——暖白页底 + 白色纸面卡（外边距/圆角/细边框），
  // 大纲 rail 移入卡片内；卡片顶部新增「报告类型(眉题) + 报告名称」两级标题与分割线。
  // 自由写作传 reportSubject（L2 researchOverview.subject）→ 用它当报告名；
  // 存量场景不传 → 回落会话标题（逐字不变）。
  const reportTitle = (reportSubject && reportSubject.trim()) || renderBodyThread?.title || '未命名报告';
  return (
    <div style={{ height: '100%', background: 'var(--sem-bg-page)', padding: 16, boxSizing: 'border-box' }}>
      <div style={{
        display: 'flex', height: '100%',
        background: '#fff', border: '1px solid var(--sem-border)', borderRadius: 12,
        overflow: 'hidden',
      }}>
      {/* 左侧常驻大纲 rail（移入纸面卡内） */}
      <div style={{
        width: 180,
        flexShrink: 0,
        borderRight: '1px solid var(--sem-divider)',
        display: 'flex',
        flexDirection: 'column',
        background: 'var(--sem-band-bg)',
      }}>
        <div style={{ padding: '12px 14px', borderBottom: '1px solid var(--sem-divider)', display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
          <span style={{ fontSize: 13, fontWeight: 600, color: 'var(--sem-text-strong)' }}>章节大纲</span>
          {/* F3 自由写作草案态：确认前 L2 章节按「待确认」呈现（章节内容尚不可信，
              用户需先在对话里确认/修改大纲）。确认后（frozen）回到常规计数。 */}
          {outlineStatus === 'draft' ? (
            <span
              title="大纲尚未确认——请在对话中确认或提出修改"
              style={{
                fontSize: 10, fontWeight: 600, color: 'var(--sem-warning, #b45309)',
                background: 'var(--sem-warning-soft, #fef3c7)',
                border: '1px solid var(--sem-warning-border, #fcd34d)',
                borderRadius: 4, padding: '1px 6px', whiteSpace: 'nowrap',
              }}
            >
              待确认
            </span>
          ) : (
            <span style={{ fontSize: 11, color: 'var(--sem-text-secondary)' }}>{completed}/{chapters.length}</span>
          )}
        </div>
        <div style={{ flex: 1, overflow: 'auto', padding: '6px 0' }}>
          {chapters.map((ch) => (
            <OutlineItem
              key={ch.id}
              chapterDefs={chapterDefs}
              chapter={ch}
              active={ch.id === activeChapterId}
              onClick={() => {
                const el = document.getElementById(ch.id);
                el?.scrollIntoView({ behavior: 'smooth', block: 'start' });
              }}
              subSections={subSections?.get(ch.id)}
            />
          ))}
        </div>
      </div>

      {/* 主内容区 */}
      <div style={{ flex: 1, minWidth: 0, display: 'flex', flexDirection: 'column' }}>
        <div
          ref={mainRef}
          onScroll={handleMainScroll}
          onMouseUp={handleMouseUp}
          style={{
            flex: 1,
            overflow: 'auto',
            padding: '24px 32px 48px 32px',
          }}
        >
          {/* 报告标题区：只显示报告名——整块居中（像文档封面题头，左右两栏都是章节导航/正文，
              左对齐会让题头看起来像正文的一部分）。
              2026-10-10 去掉标题上方的眉题（原显示报告类型/智能体名，如「尽调报告智能体」）：
              与报告名重复且抢占视觉重心，报告名本身就是最该被看到的那行。 */}
          <div style={{ marginBottom: 28, paddingBottom: 16, borderBottom: '1px solid var(--sem-divider)', textAlign: 'center' }}>
            <div style={{ fontSize: 22, fontWeight: 700, color: 'var(--sem-text-strong)', lineHeight: 1.3 }}>{reportTitle}</div>
          </div>
          {chapters.map((ch) => (
            <ChapterSection
              key={ch.id}
              chapterDefs={chapterDefs}
              chapter={ch}
              active={ch.id === activeChapterId}
              subSections={subSections?.get(ch.id)}
              renderBody={renderBody}
              renderBodyMessages={renderBodyMessages}
              renderBodyThread={renderBodyThread}
            />
          ))}
          {agent && (
            <div style={{ fontSize: 11, color: 'var(--sem-text-secondary)', marginTop: 48, paddingTop: 16, borderTop: '1px solid var(--sem-divider)' }}>
              {agent}
            </div>
          )}
        </div>
      </div>
      </div>
    </div>
  );
}
