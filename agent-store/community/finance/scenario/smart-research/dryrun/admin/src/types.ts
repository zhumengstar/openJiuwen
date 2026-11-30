/**
 * 全局类型定义 — 与后端 lead-agent 契约对齐。
 *
 * 子 Agent 是动态注册的（POST /registry/agents），管理后台不写死，
 * 实时从 /registry/agents 拉取在线列表。
 */

// ── 子 Agent（动态注册，RegistryService.AgentEntry）──
export interface AgentEntry {
  agentId: string;
  displayName?: string;
  role: string;           // 关联岗位（如 credit_analyst）
  roleDisplay?: string;
  version: string;
  endpoint: string;
  intents: string[];      // 意图列表（用于路由匹配）
  tags: string[];         // 标签（用于分类展示）
  capabilities?: string[]; // 能力描述（如 ["生成信贷报告", "分析财务指标"]）
  dataSources?: string[];  // 依赖信源（如 ["demo_source"]）
  description?: string;    // Agent 描述
  status: 'online' | 'suspect' | 'dead' | 'offline';
  avgLatencyMs: number;
  loadRatio: number;
  successCalls: number;
  totalCalls: number;
}

// ── Skill 中央存储（C15）──
export interface SkillItem {
  name: string;
  skillNameCn?: string;         // 技能中文名（如"投价估值分析章节技能包"）
  description: string;
  agentIds?: string[];          // 绑定的 Agent（空=所有 Agent 共享）。Skill 绑 Agent 不绑角色
  tenantId?: string;
  fileSize?: number;
  updatedAt?: string;
  status?: string;
}

// ── 工具(给人下载的独立资源,不绑 Agent/岗位,任意文件,上传即可见)──
export interface ToolItem {
  name: string;
  description?: string;
  fileType?: string;            // 原始文件名(任意文件类型)
  fileSize?: number;
  updatedAt?: string;
}

// ── MCP 服务（C9，字段对齐 jiuwenswarm McpServerConfig）──
export interface McpService {
  name: string;
  enabled?: boolean;            // 启停开关
  transport: 'stdio' | 'sse' | 'http' | 'streamable-http';
  // HTTP 系（sse/http/streamable-http）
  url?: string;
  headers?: Record<string, string>;   // 鉴权头放这：Authorization / X-API-Key（脱敏展示）
  // stdio 系
  command?: string;
  args?: string[];
  cwd?: string;
  env?: Record<string, string>;       // 子进程环境变量（密钥放这，脱敏）
  // 通用
  timeoutS?: number;            // 单次调用超时（秒）
  // 框架扩展（jiuwenswarm 没有，我们加的）
  roles: string[];              // 角色绑定（C9.3，按角色下发）
  description?: string;
  shared?: boolean;
  status?: string;
}

// ── 模型配置（C14 统一 LLM 网关）──
export interface ModelConfig {
  id: string;
  name: string;
  provider: string;
  model: string;
  apiBase: string;
  apiKeyMasked?: string;
  roles?: string[];
  isDefault?: boolean;
  userSelectable?: boolean;   // 开放给用户选用（用户面「我的模型」可见可选用）
  userId?: string | null;     // 非空=用户自建模型（管理员只读）
  ownerUsername?: string;     // 用户自建模型的属主用户名（后端 list 注入）
  status?: string;
  category?: 'llm' | 'multimodal' | 'embedding';  // 模型类别
  params?: string;            // 批2：采样/思考参数 JSON（model_config.params，LlmParams.toMap 结构）
  // 近 24h 调用健康度（后端 list 注入，感知上游 429/故障）
  totalCalls?: number;        // 总调用数
  successCalls?: number;      // 成功数
  failedCalls?: number;       // 失败数
  successRate?: number | null; // 成功率 0-1；null=无调用
}

// ── 知识库（接入成熟 RAG：外部知识库服务，经 rag_connection 接入配置）──
export interface KnowledgeBase {
  id: string;
  name: string;
  storeType: string;            // 信息性，实际由外部 RAG 管
  docCount?: number;
  roles?: string[];
  ragConnectionId?: string;     // 关联的 RAG 接入配置 ID（空=未接入外部 RAG）
  externalKbId?: string;        // 外部 RAG 的知识库/dataset ID
  status?: string;
  description?: string;
}

// ── RAG 接入配置（独立实体，可复用：provider+apiBase+apiKey+测试）──
export interface RagConnection {
  id: string;
  name: string;
  provider: string;             // 外部知识库服务标识 / none
  apiBase: string;
  apiKeyMasked?: string;        // 脱敏
  status?: string;
  description?: string;
}

// ── 外部 RAG 上的知识库/dataset（"添加知识库"时拉取）──
export interface ExternalDataset {
  id: string;
  name: string;
  docCount?: number;
}

// ── 兜底话术场景（FallbackHandler）──
export interface FallbackScenario {
  key: string;
  name: string;
  template: string;
  variables: string[];
}

// ── 登录会话（JWT 统一登录，localStorage 持久化，与 user 端同 key 共享）──
export interface Session {
  id: string;
  username: string;
  roleId: string;        // 活动岗位（进 JWT）
  roleIds: string[];     // 全量分配岗位（多岗位选择/切换用）
  role?: { id: string; name: string; desc?: string; isSystem?: boolean };
  token: string;
  ts: number;
}

// ── 会话（SessionManager）──
export interface SessionItem {
  sessionId: string;
  userId?: string;
  role?: string;
  tenantId?: string;
  createdAt: string;
  lastActiveAt: string;
  status: 'active' | 'expired' | 'interrupted';
  agentEndpoint?: string;
  docRefs?: string[];
}

// ── 仪表盘统计 ──
export interface DashboardStats {
  agentTotal: number;
  agentOnline: number;
  mcpTotal: number;
  mcpOnline: number;
  skillTotal: number;
  sessionActive: number;
  totalCalls: number;
  successRate: number;
}

// ── 编排引擎配置 ──
export interface OrchestratorConfig {
  routeConfig: RouteConfig;
  healthConfig: HealthConfig;
  sessionTtlSeconds: number;
  canaryConfig: CanaryConfig;
}

export interface RouteConfig {
  factors: { name: string; weight: number }[];
  layers: string[];
}

export interface HealthConfig {
  suspectThresholdMs: number;
  deadThresholdMs: number;
  probeIntervalSeconds: number;
}

export interface CanaryConfig {
  enabled: boolean;
  defaultWeight: number;
}

// ── 系统设置（runtime / 多租户预留）──
export interface SystemSettings {
  runtime: {
    maxConcurrency: number;
    timeoutSeconds: number;
    checkpointerType: string;
  };
  tenant: {
    mode: 'single' | 'multi';
    defaultTenantId: string;
  };
}

// ── 数据库配置（系统设置→数据库配置，文件型 config/database.yml，重启生效）──
export interface DatabaseConfig {
  db: { enabled: boolean; url: string; username: string; password?: string };
  minio: { endpoint: string; accessKey: string; secretKey: string; bucket: string };
  redis: { enabled: boolean; host: string; port: number; password?: string };
}
export interface DatabaseStatus {
  mode: 'mysql' | 'h2';
  connected: boolean;
  url: string;
  dbProduct: string;
  error?: string;
}

// ── 通用分页 ──
export interface PageResult<T> {
  list: T[];
  total: number;
}

// ── Token 消耗统计（多维度）──
export interface TokenStats {
  totalTokens: number;
  byModel: { model: string; tokens: number }[];
  /** 原始账本：含执行角色前缀（writer-/collector-/deepagent-）与内部记账桶（lead-intent 等），供排查。 */
  byAgent: { agentId: string; tokens: number; totalCalls: number; successCalls: number; failedCalls: number }[];
  /**
   * **智能体维度**视图（后端权威口径 `BusinessAgentLedger`）：已剥执行角色前缀、只含已注册
   * 智能体、并带 displayName ⇒ **榜单类展示应当消费这个**，不要自己按 byAgent 归集。
   * 纯 jar 交付、前端客户自研，这套内部约定由接口给出，不由前端实现。
   * 旧 jar 无此字段时为 undefined（前端留了本地归集兜底）。
   */
  byBusinessAgent?: {
    agentId: string; displayName: string; tokens: number;
    totalCalls: number; successCalls: number; failedCalls: number;
  }[];
  byDate: { date: string; tokens: number }[];
}

// ── 报告统计（报告会话维度，conversation 表）──
export interface ReportStats {
  reportCount: number;       // 报告会话数（deleted=false 且 agentType 非空）
  avgDurationMin: number;   // 报告平均生成时间（分钟，首条user→首条长正文assistant）
  sampleCount: number;      // 有效配对样本数（供可信度说明）
  byAgent: { agentType: string; reportCount: number; avgDurationMin: number }[];
}

// ── 报告写作全链路统计（report_writing_stats 表，MR-2）：按会话聚合 5 项指标 ──
// token（含思考）/ 总用时 / 轮次（模型调用数）/ 大模型推理总耗时 / 工具调用总耗时
export interface ReportWritingSession {
  sessionId: string;
  title?: string;               // 报告标题（conversation.title join；null=会话无标题）
  totalTokens: number;
  modelCalls: number;
  toolCalls: number;
  totalDurationMs: number;
  updatedAt: string;
}
export interface ReportWritingSummary {
  totalTokens: number;
  promptTokens: number;
  completionTokens: number;
  reasoningTokens: number;
  modelCalls: number;
  modelDurationMs: number;
  toolCalls: number;
  toolDurationMs: number;
  totalDurationMs: number;
  model?: string;               // 主模型（MAX；旧数据 null）
}
export interface ReportWritingChapter {
  chapterNum: number;
  chapterName?: string;         // 章节名（旧数据 null，前端兜底 chN）
  model?: string;               // 章节主模型（旧数据 null）
  totalTokens: number;
  promptTokens: number;
  completionTokens: number;
  modelCalls: number;
  modelDurationMs: number;
  toolCalls: number;
  toolDurationMs: number;
  totalDurationMs: number;
}

// ── 路由配置（明确：同 agentId 多实例按权重加权）──
export interface RoutingConfig {
  routeFactors: { name: string; weight: number }[];
  routeLayers: string[];
  // 健康监控（改名+说明：可疑=降权，死亡=摘除路由）
  suspectThresholdMs: number;
  deadThresholdMs: number;
  probeIntervalSeconds: number;
  sessionTtlSeconds: number;
  canaryEnabled: boolean;
  defaultTrafficWeight: number;
}

// ── 角色（系统设置内管理，= 原型"岗位"，换名）──
export interface RoleItem {
  id: string;
  name: string;
  icon?: string;
  desc?: string;
  agentIds?: string[];          // 该角色可用的 Agent
  isSystem?: boolean;           // 系统内置不可删
}

// ── 岗位关联资源（岗位管理页，GET /admin/roles/{id}/resources）──
export interface RoleResources {
  agents: { agentId: string; displayName?: string; role?: string; status?: string }[];
  skills: { name: string; description?: string; status?: string }[];
  mcps: { name: string; transport?: string; description?: string }[];
  kbs: { id: string; name: string; storeType?: string }[];
  notFound?: boolean;  // 后端:该智能体自注册 role 在岗位表不存在(如 report_reviewer),返回空资源+此标记
}

// ── 用户（系统设置内管理，C11 预留）──
export interface UserItem {
  id: string;
  username: string;
  roleIds: string[];     // 多岗位（DB 存 JSON 字符串，前端 normalize 成数组）
  status?: string;
  createdAt?: string;
}

// ── 角色枚举（岗位=角色，动态，不写死；以下为当前已知角色，用于下拉选项）──
export const KNOWN_ROLES = [
  { id: 'credit_analyst', name: '信贷分析师', icon: '', family: 'credit' },
  { id: 'research_analyst', name: '投研分析师', icon: '', family: 'invest' },
  { id: 'admin', name: '管理员', icon: '', family: 'data' },
] as const;

// ── 业务身份色 family（借原型 oklch 5 色）──
export type AgentFamily = 'invest' | 'credit' | 'wealth' | 'risk' | 'data';
