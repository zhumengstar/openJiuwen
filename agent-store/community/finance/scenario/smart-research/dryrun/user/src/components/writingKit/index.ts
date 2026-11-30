/**
 * writingKit — 自动生成的 writing 碎片共享的通用组件库。
 *
 * 章节无关、场景无关：生成碎片（dryrun/<slug>/manifest.ts）只 import 本包，
 * 不自带任何 tsx。组件真实现升级时改这里，全部生成碎片随下次部署统一生效。
 */
export { default as WritingProgressBubble } from './WritingProgressBubble';
export { default as WritingResultBubble } from './WritingResultBubble';
/** 右栏章节气泡缺省渲染器（2026-09-16 报障修复）：编排版勾选溯源时经运行时 manifest 接
 *  CitedReportBody 角标化，未声明碎片渲染器的场景右栏不再裸 Markdown。 */
export { default as WritingChapterBubble } from './WritingChapterBubble';
export { default as TraceCard } from './TraceCard';
/** @deprecated 兼容别名:已生成碎片仍 import 旧名,与 TraceCard 同一实现 */
export { default as TracePlaceholderCard } from './TracePlaceholderCard';
export { default as ThoughtPlaceholderCard } from './ThoughtPlaceholderCard';
/** 思考气泡（批3 step3）：上游 reasoning_content 原文流式折叠展示——写作视图与对话链共用
 *  （通用能力，不做进碎片声明：WritingAgentView/MessageRenderer 按 phase==='thinking' 统一渲染，
 *  新发布智能体免碎片即得）。 */
export { default as ThinkingBubble } from './ThinkingBubble';
/** 缺省正文渲染器:正文 [来源：X] 注记角标化 + 点击跳溯源页签(声明 cards.trace 的碎片经 WritingAgentView 缺省启用,亦可显式声明 renderBody) */
export { default as CitedReportBody } from './CitedReportBody';
/** 值匹配回填正文渲染器(EDD profile 专用,gen-fragment 检测 def 含 EDD 技能时经模板显式声明 renderBody):
 *  正文与 DB 字段值逐字一致的片段加行内溯源角标。由 dryrun/edd-report/ 场景版复制改造(方案 S0.2②,本地文件不移动)。 */
export { default as CitationReportBody } from './CitationReportBody';
