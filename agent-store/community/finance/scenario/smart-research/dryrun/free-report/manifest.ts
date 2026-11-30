import type { FragmentManifest } from '@/fragment-contract';
import {
  WritingProgressBubble,
  WritingResultBubble,
  WritingChapterBubble,
  TraceCard,
} from '@/components/writingKit';

/**
 * 自由写作智能体碎片（v5 实施计划 §3.3 F1）。
 *
 * agentId 与 DB agent_definitions.agent_id 对齐（free_report_v1）。
 * 触发字段 = def.freeWriting:true（S7）——不是 outlineGate 复用。
 *
 * 与其它写作碎片的三点不同：
 *  1. **章节运行时定**：writing.chapters 留空——骨架由 propose_outline 对话生成、
 *     confirm_outline 冻结，章节 rail 从 `GET /api/report-outline/{agentId}?sessionId=`
 *     拉取（L3 冻结优先，未确认时返 L2 草案 + outlineStatus='draft' → 前端 F3 渲染「待确认」态）。
 *  2. **正文渲染器不声明**：缺省回落框架 CitedReportBody——它的 sourceMarkMatcher 正是为
 *     LLM 自由写作的 `[来源：X]` 注记设计的（角标化 + 点击跳溯源页签）；EDD 的值匹配回填
 *     CitationReportBody 是 DB 拉取型专属，自由写作不适用。
 *  3. **无 tskIdTicketFallback**：非 EDD 场景（R4 门控：防正文里 32 位账号/流水号被误当工单号）。
 *
 * 三栏（框架固定，view:'writing'）：
 *   中栏「报告结果」+ PDF 下载 + 章节 rail + 正文；右栏「工作区」+ 对话/溯源/可解释性页签。
 */
const manifest: FragmentManifest = {
  agentId: 'free_report_v1',
  displayName: '自由写作',
  color_family: 'invest',
  view: 'writing',
  splitRatio: 60,
  phases: ['progress', 'chapter', 'result'],
  short_desc: '给定任意研究课题，先对话生成章节骨架，确认后逐章检索写作，产出带溯源角标的研究报告',
  starters: ['深入浅出的研究一下新能源换电行业，并总结发现'],
  writing: {
    // 留空：章节在 confirm_outline 冻结后才确定，rail 运行时从 report-outline?sessionId 拉取
    chapters: [],
    renderers: {
      progress: WritingProgressBubble,
      chapter: WritingChapterBubble,
      result: WritingResultBubble,
    },
    // 溯源卡常开（自由写作的取材以 web 检索为主，来源角标是交付要求）。
    cards: {
      trace: TraceCard,
    },
    // 可解释性/质检/评分三个页签：**必须在此显式声明**——MainView.mergeWritingCapabilities
    // 是「能力 ∧ 声明」的合并，**只摘不加**（后端 capabilities 说 false 就摘掉已声明的卡片，
    // 但从不因为后端说 true 就把没声明的卡片补上）。所以「def 里勾了就会自动出现」是错的：
    // 这里不声明 = 永远不显示。真值仍由 def capabilities 的
    // thought_chain / quality_gate / rating 控制（勾了才留，没勾会被摘）。
    explainability: true,
    qa: true,
    rating: true,
    hideUndeclaredCards: true,
    export: { filename: '研究报告.pdf' },
  },
  // welcomeCard 省略：v3 writing 模式缺省用宿主默认卡片（displayName/short_desc/color_family 已提供）
};

export default manifest;
