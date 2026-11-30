// 自动碎片 manifest 模板 — 由 dryrun/scripts/gen-fragment.mjs 注入生成 dryrun/<slug>/manifest.ts。
// 本文件不参与 tsc（tsconfig exclude 精确排除本单文件）：占位符为"双下划线+大写"裸 token，
// 由生成器用 JSON.stringify(value) 整体替换（字符串自带引号，布尔/数组原样注入）。
// token 勿改名；改模板走 PR（tplHash 变化触发全量再生成）。
// 注意：本文件注释中不得出现"双下划线+大写+双下划线"字面值（生成器残留 token 自检会误报）。
import type { FragmentManifest } from '@/fragment-contract';
import {
  WritingProgressBubble,
  WritingResultBubble,
  TracePlaceholderCard,
  CitationReportBody,
} from '@/components/writingKit';

// ==== [GEN-CONFIG] 生成器替换区（token 勿改名）====
const AGENT_ID = __AGENT_ID__;
const AGENT_NAME = __AGENT_NAME__;
const AGENT_DESC = __AGENT_DESC__;
const ENABLE_TRACE = __ENABLE_TRACE__;
const ENABLE_EXPLAIN = __ENABLE_EXPLAIN__;
const ENABLE_QA = __ENABLE_QA__;
const ENABLE_RATING = __ENABLE_RATING__;
const IS_EDD = __IS_EDD__;
const CHAPTERS = __CHAPTERS_JSON__;
// ==== [GEN-CONFIG] END ====

export default {
  agentId: AGENT_ID,
  displayName: AGENT_NAME,
  short_desc: AGENT_DESC,
  color_family: 'invest',
  view: 'writing',
  phases: ['progress', 'chapter', 'result'],
  writing: {
    chapters: CHAPTERS,
    renderers: { progress: WritingProgressBubble, result: WritingResultBubble },
    // 勾选能力才声明对应卡片（hideUndeclaredCards 依赖声明与否决定 tab 显隐）：
    // trace ← 碎片占位卡；可解释性/评分 ← 框架内置真数据卡（开关声明，不用占位卡）
    cards: {
      ...(ENABLE_TRACE ? { trace: TracePlaceholderCard } : {}),
    },
    // 思维链并入可解释性（thought_chain 勾选驱动 explainability 页签，接 event_log 真数据）；
    // 质检独立页签跟随 capabilities.quality_gate 勾选（接 event_log QA gate 事件流）；
    // 评分页签跟随 capabilities.rating 勾选（接 RatingController 真数据）
    ...(ENABLE_EXPLAIN ? { explainability: true } : {}),
    ...(ENABLE_QA ? { qa: true } : {}),
    ...(ENABLE_RATING ? { rating: true } : {}),
    hideUndeclaredCards: true,
    // EDD profile（生成器按 def 技能集是否含 EDD 章节技能判定，方案 S0.2②③）：
    // renderBody 必须显式声明共享 CitationReportBody（值匹配回填角标）——缺省回落
    // CitedReportBody 的 sourceMarkMatcher 只认 [来源：X] 注记，会把 EDD 的引用标记静默剥离；
    // tskIdTicketFallback 开启共享 hook 的 32 位纯数字 TSK_ID 降级提取（仅 EDD 启用，R4 门控）
    ...(IS_EDD ? { renderBody: CitationReportBody, tskIdTicketFallback: true } : {}),
    export: { filename: `${AGENT_NAME}.pdf` }, // 复用 /api/report/{tid}/export-pdf
  },
  // welcomeCard 省略：v3 writing 模式缺省用宿主默认卡片（displayName/short_desc/color_family 已提供）
} as FragmentManifest;
