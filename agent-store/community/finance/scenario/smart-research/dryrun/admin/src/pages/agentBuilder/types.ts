import type { SkillItem, KnowledgeBase, McpService, ModelConfig, DatabaseStatus } from '../../types';
import type { TrustedSite } from './capabilities';

// ---- 向导草稿状态（单一事实源；definitionJson 仅在发布/保存草稿时现算）----

export interface ChapterDraft {
  id: string;                // 前端 key（自增），不落 def
  name: string;              // 章节名 → def section.name
  desc: string;              // 写法要点 → def section.desc（非标字段，仅向导回读用）
  skill?: string;            // 绑定技能名（SkillItem.name）；undefined = 待选
  no?: number;               // 章节编号（报告成稿章号，1-based）——与写作顺序解耦：拖拽只改写作顺序，编号不变；
                             // undefined = 旧状态回退按展平写作顺序编号
}

export interface BatchDraft {
  id: string;
  par: boolean;              // true = 批次内章节并行（同时写）
  chapters: ChapterDraft[];
}

// ---- 扩展能力（与 SDK 能力对齐；检索是声明层，资源仍在数据源勾选）----

export type RetrievalChannel = 'rag' | 'mcp-database' | 'mcp-websearch' | 'mcp-api';

export interface CapabilityState {
  retrieval: RetrievalChannel[];   // 检索渠道多选（rag 命中数据源知识库，mcp-* 按关键词归类命中已勾 MCP）
  arbitration: string[];           // 多源仲裁规则（策略 token + 排序 token 混存；语义与后端 ArbitrationRules.from 对齐：
                                   //   策略 mark_conflict/prefer_authority/llm_adjudicate 取首命中，
                                   //   排序 timestamp/credibility 取首命中；空 = 未启用）
  trustedSites: string[];          // 可信网站白名单（domain，默认候选见 capabilities.ts）
  sourceCredibility: string[];     // 域名可信度分级（「域名:档位」1-5；无编辑 UI，回灌透传防重发布剥值）
  traceability: boolean;           // 溯源开关（开 = 按检索渠道自动派生溯源方式）
  searchProvider?: string;         // 检索源定向（fin-mcp-server 源名；未选 = 平台默认源，治理链自动跟源）
  qualityCheck: boolean;           // 质检（报告级质检工具注册门；质检技能绑定在 WizardState.qualitySkill）
  thoughtChain: boolean;           // 可解释性（原思维链；控制用户面思维链页签显隐）
  rating: boolean;                 // 评分（SDK 能力：勾选=check_report_rating 手动触发可用）
}

export interface WizardState {
  startMode: 'tpl' | 'blank';
  templateKey?: string;      // TplMeta.key（第 1 步选中态回显）
  name: string;
  desc: string;
  slug?: string;             // 隐藏透传字段（无 UI）：历史 def 回灌保留，重发后碎片目录不变名；新建 agent 缺省，由生成器按 sanitize(agentId) 派生
  batches: BatchDraft[];     // 数组顺序 = 写作顺序
  kbNames: string[];         // 知识库（按 name）
  mcpNames: string[];        // 外部工具 MCP（按 name）——原型的 db/ext/tool 三合一
  modelId?: string;          // ModelConfig.id
  // 智能体级参数覆盖（批2 → agent-def.model）：优先级高于 model_config.params、低于会话级/请求级
  modelTemperature?: number;
  modelMaxTokens?: number;
  modelTimeout?: number;     // 调用超时秒（非生成参数，agent-def.model 既有字段开放编辑）
  modelTopP?: number;
  modelThinkingMode?: 'on' | 'off' | 'auto';
  modelThinkingEffort?: string;
  modelThinkingBudget?: number;
  cap: CapabilityState;      // 扩展能力（默认值 defaultCapabilities()）
  qualitySkill?: string;     // 质检技能绑定（SkillItem.name）→ def.commonSkills 首位；取消勾选质检时同步清空（kbNames 同款）
  commonSkillsPassthrough?: string[];  // 隐藏透传字段（无 UI）：def.commonSkills 中非质检类条目回灌暂存，重发原样写回（slug 同款先例）
  trustedSiteOptions: TrustedSite[]; // 可信网站候选列表（默认 30 个按信源类型分组，可增删；勾选集在 cap.trustedSites）
  /** 隐藏透传字段（无 UI）：def.freeWriting —— 自由写作智能体的标志。
   *  创建页据此**跳过章节类校验**（它的章节/小节由对话在运行时生成，创建页不显示章节编排），
   *  并在 toDefinition 里回写该标志、改用 skillsPassthrough 供 skills。
   *  ⚠ 它同时是「全局唯一、不允许新建自由写作」的实现基础：新建 agent 拿不到这个标志。 */
  freeWriting?: boolean;
  /** 隐藏透传字段（无 UI）：def.skills 原样回写。
   *  ⚠ **自由写作必须有它**：`toDefinition` 的 `skills` 是**从章节列表派生的**（`emitChapter` 里 push），
   *  零章的 def 会派生出 `[]` → `resolveSkillsForRuntime` 的 `allowed=null` → **全量下载所有 published 技能**
   *  （`AgentBuilderService:777-789`）。而自由写作在创建页不显示章节编排，`skills` 就只剩这一个来源。
   *  存量（有章节）场景照旧由章节派生，本字段只在自由写作下生效——见 `toDefinition`。 */
  skillsPassthrough?: string[];
  /** 隐藏透传字段（无 UI）：def.sopDescription 原样回写。
   *  `publish` 里它是 `description` 为空时的兜底（`AgentBuilderService:654-655`）；两个都丢 = 该 agent
   *  的 `description` 为空 → 被 `IntentRouterAgent:213-217` 的非空判据滤掉 → **永远路由不到**。 */
  sopDescription?: string;
}

// ---- 资源集合（useWizardResources 提供）----

export interface WizardResources {
  skills: SkillItem[];       // 仅 published
  kbs: KnowledgeBase[];
  mcps: McpService[];        // 仅 enabled !== false
  models: ModelConfig[];
  dbStatus?: DatabaseStatus; // 系统数据库连接状态（非 MCP，供「MCP 数据库」渠道子菜单展示后端已连库）
  loading: boolean;
  refresh: () => void;
}

// ---- AgentDefinition 前端镜像（对齐 standalone-mvp AgentDefinition 与发布链路消费的 schema）----
// 注意：不写 tools 字段——def.tools 非空会整体替换内置工具集（search_kb 等），是运行时白名单陷阱。

export interface TemplateField {
  key: string;
  label: string;
  type?: 'text' | 'number' | 'date' | 'richtext' | 'chart' | 'table' | 'citation';
  chartType?: 'line' | 'bar' | 'pie';
}

export interface TemplateSection {
  name: string;
  layout: 'form' | 'mixed' | 'paragraph' | 'table';
  fields: TemplateField[];
  citations?: boolean;
  review?: { hitl: boolean };
  workflowNodeId?: string;
  desc?: string;             // 非标字段：Jackson ignoreUnknown 写入，运行时忽略，仅向导回读
}

export interface WorkflowNode {
  id: string;
  type: string;              // retrieve | draft | assemble
  dependsOn?: string[];
  skill?: string;
}

export interface WorkflowPhase {
  phase: number;
  type: string;              // pre_retrieval | chapter_writing | post_processing
  parallel?: boolean;
  chapters: string[];        // 该 phase 的节点 id 列表
}

export interface McpEntry {
  id?: string;
  name?: string;
  url?: string;
}

export interface KbEntry {
  name?: string;
}

export interface AgentDefinition {
  agentId: string;
  agentName: string;
  description?: string;      // publish 时写 agents 表 description（cap 300 字，意图路由依赖）
  slug?: string;             // 非标字段（desc 同款先例）：后端原样存 definition_json 无清洗，碎片生成器消费为目录名
  /** 自由写作智能体标志（后端 AgentDefinition.freeWriting）：章节/小节由对话生成，def.template.sections
   *  为空、workflow 走 phases 而非 nodes。创建页**只读不写**——见 WizardState.freeWriting 的说明。 */
  freeWriting?: boolean;
  /** SOP 文本（后端 `AgentDefinition.sopDescription`）：publish 时 `description` 为空则用它兜底
   *  （`AgentBuilderService:654-655`）。创建页无编辑 UI，仅自由写作场景透传回写。 */
  sopDescription?: string;
  // 批2：非敏感快照全字段（provider/model 匹配 model_config 行；参数走 ModelRoutes.spec 8 槽位）
  model?: {
    provider?: string;
    model?: string;
    temperature?: number;
    maxTokens?: number;
    timeout?: number;
    topP?: number;
    thinkingMode?: 'on' | 'off' | 'auto';
    thinkingEffort?: string;
    thinkingBudget?: number;
  };
  template: { sections: TemplateSection[] };
  workflow: { nodes: WorkflowNode[]; phases?: WorkflowPhase[] };
  skills: string[];
  mcp: McpEntry[];
  kb: KbEntry[];
  commonSkills?: string[];
  // 扩展能力声明（对齐 PRD §3.8.4 capabilities 插拔命名）；后端 Jackson ignoreUnknown 保留，运行时暂不消费
  capabilities?: {
    retrieval?: RetrievalChannel[];
    arbitration?: string[];
    trusted_sites?: string[];
    source_credibility?: string[];
    traceability?: string[];
    quality_gate?: boolean;
    thought_chain?: boolean;
    rating?: boolean;
    search_provider?: string;
  };
}

// ---- 自增 id（仅前端 key 用）----

let seq = 0;
export function nextId(prefix: string): string {
  seq += 1;
  return `${prefix}_${Date.now().toString(36)}_${seq}`;
}
