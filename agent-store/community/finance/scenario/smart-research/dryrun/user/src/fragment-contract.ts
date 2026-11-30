import type { ComponentType, ReactNode } from 'react';
import type { Message, Agent, Session, Thread, AgentEvent } from './types';

/**
 * 碎片契约 — 框架 API。
 *
 * 一个碎片 = 一个智能体的前端呈现包,放在 dryrun/<agent>/ 下,manifest.ts export default。
 * 宿主(dryrun/user/)外壳不变,碎片只负责"这个 agent 怎么渲染":
 *   - v2: AgentView 组件接管整个对话视图（布局 + 气泡 + 输入 + 交互），框架提供数据管道
 *   - v1: 按 phase 提供气泡渲染器(renderers) + 欢迎卡(welcomeCard) + 结果区(resultRenderer)
 *
 * DB 是路由/意图/存在性的唯一真源;manifest 只管呈现。
 * 不要把 intents/路由复制进 manifest(会和 DB 漂移)。
 */

// ========== v2: AgentView 模式（推荐）==========

/** 两栏布局默认左栏比例（百分比），所有碎片共享。碎片 manifest 可声明 splitRatio 覆盖。 */
export const DEFAULT_SPLIT_RATIO = 60;

/** 上传结果 */
export interface UploadResult {
  ref: string;
  name: string;
  error?: string;
}

/**
 * AgentView props — 框架传给碎片 AgentView 的完整数据+动作。
 *
 * 碎片从这个接口拿到会话数据（messages/thread/agent/isStreaming）和
 * 用户交互动作（send/uploadFile），自行组装布局。
 * 框架不干预碎片内部怎么排列、phase 怎么管理、气泡怎么渲染。
 */
export interface AgentViewProps {
  /** 当前会话 */
  thread: Thread;
  /** 全部消息（框架已做 token 累积 + phase 拆分），碎片按需过滤/分组 */
  messages: Message[];
  /** 是否正在流式接收 SSE token */
  isStreaming: boolean;
  /** 登录会话 */
  session: Session;
  /** 当前智能体信息 */
  agent: Agent | null;

  /** 本线程累计的 Agent 自定义 SSE 命名事件（M3：interaction_pending 确认卡 / report_charts
   *  图表 / stage_* 进度 / system_notice 警示等，按到达序；渲染态不落库，刷新即清——
   *  恢复走重发，子 Agent pending 分支对新消息必回卡）。无自定义事件的 Agent 为空数组。 */
  events?: AgentEvent[];

  /** 发送消息（触发框架 SSE 流式管道） */
  send: (text: string) => Promise<void>;
  /** 停止当前流式响应 */
  stop: () => void;
  /** 上传文件（框架处理 MinIO 上传 + 进度）。绑定私有公司库的会话走 KB 入库通道（D6，
   *  2026-10 公司库·会话级隔离）；onProgress=真实百分比（可选，旧签名调用方不受影响） */
  uploadFile: (file: File, onProgress?: (p: number) => void) => Promise<UploadResult>;
  /** 打开写作配置弹窗（框架提供，碎片在标题栏按钮中调用） */
  onOpenConfig?: () => void;
}

// ========== v1: 渲染器模式（兼容，@deprecated）==========

/** 渲染器 props — 传给碎片每个 phase 渲染器。 */
export interface BubbleProps {
  msg: Message;
  streaming?: boolean;
}

/** 欢迎卡片 props — onStart(text) 触发以该 starter 文本开聊。 */
export interface WelcomeCardProps {
  agent: any;
  onStart: (text: string) => void;
}

/** 结果区渲染器 props（view='split' 时左栏用）。
 *  content 是 result phase 消息的完整内容（信贷报告 Markdown / 评分结果 JSON）。
 *  done=false 时结果仍在流式输出中（resultRenderer 内部处理加载态）。 */
export interface ResultPanelProps {
  content: string;
  agent?: string | null;
  done?: boolean;
}

/** 碎片元数据(呈现层,DB 不存)。 */
export interface FragmentMeta {
  agentId: string;
  displayName?: string;        // DB 优先,manifest 兜底
  color_family?: string;       // invest/credit/wealth/risk/data(见 design-tokens FAMILY_HEX)
  short_desc?: string;
  starters?: string[];
/** 视图类型：chat=单栏对话流(默认)；split=两栏(左结果区+右对话流,过程+结果型 Agent 用)；writing=三栏写作(框架固定布局,碎片声明 writing 配置即套用,无需自实现 AgentView)。 */
  view?: 'chat' | 'split' | 'writing';
  /** 两栏布局左栏百分比（1-100），默认 {@link DEFAULT_SPLIT_RATIO}。碎片可覆盖。 */
  splitRatio?: number;
  phases?: string[];           // 该 agent 阶段集,如 ['retrieval','result'](最终阶段统一用 'result',见 phase 命名标准)
  aliases?: string[];          // 兼容旧 agentId(历史 agentId → 现行 agentId)
  /** view='writing' 时碎片的写作呈现配置(章节定义+渲染器+三卡片+PDF导出)。声明后框架自动套三栏,碎片无需自实现 AgentView。 */
  writing?: WritingManifest;
}

/** 碎片完整 manifest = 元数据 + 视图。manifest.ts 须 export default 此类型。 */
export interface FragmentManifest extends FragmentMeta {
  /**
   * v2: 碎片主视图组件 — 接管整个对话视图（布局 + 气泡 + 输入 + 交互）。
   * 框架只提供数据管道（AgentViewProps），不干预碎片内部布局。
   * 有 AgentView 时优先走 AgentView，忽略 renderers/resultRenderer。
   */
  AgentView?: ComponentType<AgentViewProps>;

  /**
   * v1: 按 phase 选渲染器。
   *   - key 为 phase 字符串(如 'retrieval'/'result'),与后端 token 事件的 phase 对齐
   *   - 'default' 为兜底(无 phase 或 phase 未声明时用)
   * 宿主 getBubbleRenderer(agentId, phase) 取 renderers[phase||'default'] ?? renderers.default ?? DefaultBubble。
   * @deprecated 迁移到 v2 AgentView 内自行管理 phase 渲染
   */
  renderers?: {
    default: ComponentType<BubbleProps>;
    [phase: string]: ComponentType<BubbleProps>;
  };
  /** 欢迎页该 agent 卡片(可选,缺省用宿主默认卡片)。
   * @deprecated 迁移到 v2 AgentView 内自行管理 */
  welcomeCard?: ComponentType<WelcomeCardProps>;
  /** 结果区渲染器(view='split' 时左栏用)。渲染 result phase 消息内容(信贷报告/评分卡片)。
   *  未声明或 view!='split' 时,result phase 消息走右栏 MessageRenderer(单栏 bubble 渲染器)。
   * @deprecated 迁移到 v2 AgentView 内自行管理 */
  resultRenderer?: ComponentType<ResultPanelProps>;
}

// ========== v3: view='writing' 三栏写作框架模式 ==========

/**
 * 三栏写作布局是所有报告写作智能体共用的框架能力。
 * 碎片在 manifest 声明 view:'writing' + writing 配置,框架自动套用三栏 AgentView(WritingAgentView):
 *   - 中栏「报告结果」:标题栏 + PDF下载 + 章节大纲 rail + 正文(框架固定)
 *   - 右栏「工作区」:标题栏 + 写作配置按钮 + 对话/溯源/思维链三卡片(框架固定标题,内容碎片提供)
 * 碎片只声明"剩下的":章节定义、气泡渲染器、三卡片内容、PDF导出配置。
 *
 * 接入规范详见 doc/业务智能体接入规范.md §8.9(三栏结构/manifest 规范/章节大纲接口/SSE phase 契约/子节联动约束)。
 */

/** 报告写作碎片声明的章节定义(碎片提供,不同报告章节不同)。 */
export interface WritingChapter {
  /** 章节 phase,如 'chapter_ch1'(与后端 token 事件 phase 对齐)。
   *  必须是 chapter_ch{N} 格式(框架靠此正则提取章号转中文"第N章")。
   *  子节大纲由子智能体运行时推送 phase=chapter_outline_chN 消息填充(见接入规范 §8.9.3)。 */
  id: string;
  /** 章节标题,如 '结论'(大纲 rail + 正文标题 + PDF 导出共用) */
  label: string;
  /** 小节（编号 + 标题，如 ['1.1 产业定义','1.2 驱动因素']）。
   *  **仅自由写作的待确认态**（L2 草案）由 report-outline 带出——写作期的小节走
   *  phase=chapter_outline_chN 消息，那个相位只在开写后才有。两路格式相同
   *  （"编号 标题"），前端 parseSubSectionsWithLevel 共用一套解析。
   *  存量 def（静态 template.sections）不返回此字段。 */
  subs?: string[];
}

/** 气泡渲染器 props(框架算好上下文后传入 progress 渲染器)。 */
export interface WritingBubbleProps extends BubbleProps {
  /** 框架按 phase 算好的标题(如 "ch1 结论 撰写中") */
  title?: string;
  /** 是否所有章节完成(progress 气泡判定完成态用) */
  allDone?: boolean;
  /** 是否为最新一条 progress 气泡(框架按消息顺序算出)。最新气泡默认展开,历史气泡收起。 */
  latest?: boolean;
  /** 附加内容区(物理整合):框架算好随 phase 联动的附加节点(如该章检索卡片组),
   *  由内置气泡渲染在展开体底部。碎片自定义 progress 渲染器不消费此字段时优雅降级
   *  (附加内容不显示,不影响气泡本身)。 */
  extra?: ReactNode;
}

/** 右栏气泡渲染器(碎片提供,缺省用框架内置默认气泡)。 */
export interface WritingRenderers {
  /** 进度/状态气泡(phase='progress' 或 progress_chN)。框架算好 title/allDone 传入。 */
  progress?: ComponentType<WritingBubbleProps>;
  /** 章节气泡(phase='chapter_chN',右栏对话区兜底渲染)。 */
  chapter?: ComponentType<BubbleProps>;
  /** 结果完成气泡(phase='result',完成信号卡)。 */
  result?: ComponentType<BubbleProps>;
}

/** 右栏溯源/思维链卡片内容渲染器(碎片提供内容,框架只固定卡片标题+切换)。
 *  对话卡片框架用 ChatContainer,碎片通过 renderers 提供气泡即可。
 *  trace 卡片额外接收 focusCiteId(正文角标 openTrace 定位,配合 TracePanel 联动)。 */
export interface WritingCards {
  /** 溯源卡片内容渲染器(接收当前会话全部消息,碎片自行组织溯源视图)。 */
  trace?: ComponentType<{ messages: Message[]; thread: Thread; focusCiteId?: string | null }>;
  /** 思维链卡片内容渲染器(@deprecated 思维链并入可解释性(页签已由 explainability 取代),保留类型兼容存量碎片)。 */
  thought?: ComponentType<{ messages: Message[]; thread: Thread }>;
  /** 可解释性卡片内容渲染器(碎片定制；缺省框架内置 ExplainabilityCard 接 event-log 真数据)。 */
  explainability?: ComponentType<{ messages: Message[]; thread: Thread }>;
  /** 评分卡片内容渲染器(碎片定制；缺省框架内置 RatingCard 接 RatingController)。 */
  rating?: ComponentType<{ messages: Message[]; thread: Thread }>;
  /** 质检卡片内容渲染器(碎片定制；缺省框架内置 QaCard 接 event-log QA gate 事件)。 */
  qa?: ComponentType<{ messages: Message[]; thread: Thread }>;
}

/** 正文渲染扩展点 props(renderBody,框架算好上下文传入)。 */
export interface WritingRenderBodyProps {
  /** 章节正文 Markdown 原文 */
  content: string;
  /** 排版变体(与 bodyVariant 一致,默认 'report') */
  variant: 'chat' | 'report';
  /** 当前会话消息(值匹配回填需要从消息提取工单号等场景键) */
  messages: Message[];
  thread: Thread;
}

/** 报告导出格式。 */
export type ReportFormat = 'pdf' | 'docx' | 'md';

/** 报告导出配置（碎片提供）。 */
export interface WritingExportConfig {
  /** 下载文件名,如 '投价报告.pdf'（可带扩展名,前端自动剥成基础名并按所选格式拼回） */
  filename: string;
  /** 导出端点模板,{tid} 替换为 thread.id。缺省 '/api/report/{tid}/export'（?format= 参数选格式）。
   *  兼容旧碎片自定义端点(如 '/api/report/{tid}/export-pdf')时保持原路径,仅支持 pdf。 */
  endpoint?: string;
  /** 可导出的格式,缺省三格式全显示。 */
  formats?: ReportFormat[];
}

/** view='writing' 时碎片声明的全部呈现配置。 */
export interface WritingManifest {
  /** 章节定义(顺序即大纲顺序),必填。 */
  chapters: WritingChapter[];
  /** 右栏气泡渲染器,可选(缺省用框架内置默认气泡)。 */
  renderers?: WritingRenderers;
  /** 右栏溯源/思维链卡片内容渲染器,可选(缺省占位"敬请期待")。 */
  cards?: WritingCards;
  /** 正文渲染器扩展点,可选(缺省框架 Markdown)。场景声明后接管章节正文渲染,
   *  用于值匹配回填角标等场景级正文增强(如 EDD 的 CitationReportBody)。 */
  renderBody?: ComponentType<WritingRenderBodyProps>;
  /** 溯源工单号降级提取接受 32 位纯数字 TSK_ID 形态(定界 \b\d{32}\b,方案 S0.2③)。
   *  仅 EDD profile 置 true(gen-fragment 按 def 技能判定注入模板):防非 EDD 场景正文的
   *  账号/流水号等 32 位数字把 ticketNo 从 sessionId 占位误变成该数字、触发无效 citations 请求(R4)。 */
  tskIdTicketFallback?: boolean;
  /** PDF 导出配置,可选(缺省文件名'报告.pdf' + 默认端点)。 */
  export?: WritingExportConfig;
  /** 正文 Markdown 渲染变体,默认 'report'。 */
  bodyVariant?: 'report' | 'chat';
  /** true = 未声明 writing.cards.trace/thought 时隐藏对应右栏卡片(默认 false,维持现状占位显示)。
   *  自动生成碎片按能力勾选置 true,存量手写碎片不声明该字段,行为零变化。 */
  hideUndeclaredCards?: boolean;
  /** 可解释性页签开关(true=显示内置 ExplainabilityCard 接 event-log 真数据;思维链并入可解释性,
   *  显隐跟随 thought_chain 勾选)。hideUndeclaredCards=true 时仅声明才显示;碎片 cards.explainability 优先。 */
  explainability?: boolean;
  /** 可解释性默认视图(2026-10-11 推导图支持面):'events'=该场景推导图结构性为空(outline 下发
   *  derivationSupported=false,技能族不被 ExplainabilityController 覆盖,如投价/自由写作)→
   *  默认显示「过程事件」(event_log 真数据);缺省=推导图(2026-09-16 拍板)。用户手动切换永远优先。 */
  explainabilityDefaultView?: 'graph' | 'events';
  /** 评分页签开关(true=显示内置 RatingCard 接 RatingController;跟随 capabilities.rating 勾选)。
   *  hideUndeclaredCards=true 时仅声明才显示;碎片 cards.rating 优先。 */
  rating?: boolean;
  /** 质检页签开关(true=显示内置 QaCard 接 event-log QA gate 事件流;跟随 capabilities.quality_gate 勾选)。
   *  hideUndeclaredCards=true 时仅声明才显示;碎片 cards.qa 优先。 */
  qa?: boolean;
}
