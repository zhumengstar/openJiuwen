// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范整改

// =============================================================================
// DeepAnalyze - TypeScript Type Definitions
// =============================================================================

// --- Session & Messages ---

export interface SessionInfo {
  id: string;
  title: string | null;
  kbScope?: string | null;
  createdAt: string;
  updatedAt?: string;
}

export interface ChatReportData {
  id: string;
  title: string;
  content: string;
  summary?: string;
  references?: ChatReference[];
  entities?: ChatEntity[];
  createdAt: string;
}

export interface ChatReference {
  index: number;
  sourceDocId: string;
  sourceTitle: string;
  level?: string;
  snippet?: string;
}

export interface ChatEntity {
  name: string;
  type: string;
  occurrenceCount: number;
}

export interface PushedContent {
  type: string;
  title: string;
  data: string;
  format?: string;
  timestamp?: string;
  // File push fields (from push_file tool)
  fileName?: string;
  fileSize?: number;
  mimeType?: string;
  downloadUrl?: string;
}

export interface RunQueueState {
  reason: "global_limit" | "session_limit" | "session_busy";
  ahead: number;
  running: number;
  limit: number;
}

export interface MessageInfo {
  id: string;
  role: "user" | "assistant" | "system";
  content: string;
  createdAt: string;
  toolCalls?: ToolCallInfo[];
  isStreaming?: boolean;
  report?: ChatReportData;
  pushedContents?: PushedContent[];
  /** Thinking/reasoning content from JSONL (not truncated) */
  thinkingContent?: string;
  media?: MediaAttachment[];
  /** Raw metadata from server (includes taskId for stream-to-server matching) */
  metadata?: Record<string, unknown>;
  /**
   * v0.9.4+ 时间线事件流（与 content/thinkingContent/toolCalls 并存，逐步过渡）。
   * 当 events 非空时，MessageItem 优先用 EventTimeline 渲染；
   * 否则降级到旧的并列块渲染（向后兼容）。
   */
  events?: ChatTimelineEvent[];
  /** 中途消息队列状态 */
  queueState?: "none" | "queued" | "accepted" | "failed";
  /** Agent 运行槽排队状态；收到 start 后清除 */
  runQueue?: RunQueueState;
  /** 用户点击中止按钮手动停止的任务；置位后该消息渲染「已手动中止」提示 */
  interruptedByUser?: boolean;
}

// ---------------------------------------------------------------------------
// v0.9.4+ Chat Timeline Events（交错式推理时间线）
// ---------------------------------------------------------------------------

export type ChatEventType =
  | "thinking"
  | "tool_call"
  | "tool_result"
  | "content"
  | "pushed"
  | "subagent"
  | "usage";

export type ChatEventStatus = "streaming" | "complete" | "error" | "cancelled" | "unavailable";

/**
 * 时间线中的单个事件。事件按 SSE 到达顺序追加，渲染时按数组顺序展开。
 * 这是「交错式推理显示」的核心数据结构——每个思考块、工具调用、
 * 观察结果、正文段落、推送内容都是独立事件，互不干扰。
 */
export interface ChatTimelineEvent {
  /** 服务端生成的事件 ID（{turnId}-{seq}），用于幂等去重 */
  id: string;
  type: ChatEventType;
  /** 累积文本（增量追加，永不覆盖）*/
  text: string;
  status: ChatEventStatus;
  /** 事件开始时间戳（ms）。legacy 消息可能缺失 */
  startedAt?: number;
  completedAt?: number;
  durationMs?: number;
  meta?: ChatEventMeta;
  /**
   * 对于 subagent 类型：该子 Agent 的完整时间线（递归）。
   * 默认折叠显示，点击展开后查看子 Agent 的思考→工具→回答全过程。
   */
  children?: ChatTimelineEvent[];
}

export interface ChatEventMeta {
  // 工具相关
  toolName?: string;
  toolCallId?: string;
  toolArgs?: unknown;
  toolArgsDelta?: string;
  errorMessage?: string;
  // 推送相关
  pushType?: "report" | "table" | "code" | "file" | "image" | "markdown" | "text" | "chart" | "audio" | "video" | "wiki" | "task" | string;
  itemId?: string;
  title?: string;
  summary?: string;
  /** 内容类型（影响渲染方式）。允许任意字符串，因为推送工具可能有自定义类型 */
  contentType?: string;
  /** 分片聚合时的临时缓冲长度 */
  chunkProgress?: { received: number; total: number };
  metadata?: Record<string, unknown>;
  // 子 Agent 相关
  subAgentId?: string;
  subAgentType?: string;
  parentTaskId?: string;
  goal?: string;
  // 思考段相关
  thinkingReason?: string;
  /** v0.9.4+: 该事件所属的 LLM turn 号（用于按步骤分组） */
  turn?: number;
  /** 每轮模型用量。价格由后端统一计算，前端只展示。 */
  usage?: ChatTurnUsage;
}

export interface ChatTurnUsage {
  inputTokens: number;
  outputTokens: number;
  cachedTokens?: number;
  cacheCreationTokens?: number;
  cacheReadTokens?: number;
  /** 后端按 provider pricing 计算的成本；缺省表示未定价。 */
  estimatedCostUsd?: number;
}

export interface MediaAttachment {
  mediaId: string;
  fileName: string;
  mimeType: string;
  size: number;
}

export interface ToolCallInfo {
  id: string;
  toolName: string;
  input: Record<string, unknown>;
  output?: string;
  status: "running" | "completed" | "error" | "unavailable";
  startedAt?: string;
  completedAt?: string;
  /** Full input from JSONL (complete, not truncated) */
  fullInput?: unknown;
  /** Full output from JSONL (complete, not truncated) */
  fullOutput?: string;
  /** Whether full output is available from JSONL */
  hasFullOutput?: boolean;
}

export type AskOption = string | { label?: string; description?: string };

export interface AskUserQuestionItem {
  title?: string;
  question: string;
  options?: AskOption[];
}

export interface PendingAskUserQuestion {
  taskId: string;
  question: string;
  options: AskOption[];
  toolCallId?: string;
  kind?: string;
  toolName?: string;
  questions?: AskUserQuestionItem[];
  /** 权限确认的结构化字段（#509，引擎 guardrail_ask 透出）。 */
  commandSummary?: string;
  matchedRules?: string[];
  fileGuardHits?: string[];
  riskHint?: string;
  decision?: string;
  actions?: string[];
}

// --- JSONL Transcript Types ---

export interface TranscriptEntry {
  uuid: string;
  parentUuid: string | null;
  timestamp: string;
  type: string;
  [key: string]: unknown;
}

export interface TranscriptTurn {
  turn: number;
  taskId: string;
  assistantContent: string;
  thinkingContent: string;
  toolCalls: Array<{
    toolCallId: string;
    toolName: string;
    input: unknown;
    output: string;
    persistedFilePath?: string;
    error?: boolean;
  }>;
  usage?: { inputTokens: number; outputTokens: number };
}

export interface SessionTranscript {
  sessionId: string;
  meta?: Record<string, unknown>;
  userInput?: string;
  turns: TranscriptTurn[];
  compactBoundaries: Array<Record<string, unknown>>;
  subAgents: Array<Record<string, unknown>>;
  allEntries: TranscriptEntry[];
}

// --- Agent Todo Items ---

export interface TodoItem {
  id: string;
  subject: string;
  description?: string;
  status: "pending" | "in_progress" | "completed";
}

// --- Agent Tasks ---

export interface AgentTaskInfo {
  id: string;
  agentType: string;
  status: "pending" | "running" | "awaiting_answer" | "completed" | "failed" | "cancelled";
  input: string;
  output: string | null;
  error: string | null;
  parentId: string | null;
  sessionId: string | null;
  createdAt: string;
  completedAt: string | null;
  resumeState?: "none" | "awaiting_answer" | "resume_in_flight";
  resumable?: boolean;
  lastEventId?: string | null;
  progress?: number;
}

export interface AgentUsageSummary {
  source: "prometheus";
  scope: { sessionId: string; taskId?: string };
  inputTokens: number;
  outputTokens: number;
  cachedInputTokens: number;
  knownCostUsd: number;
  completeness: "complete" | "partial" | "unknown";
  unknownPriceCalls: number;
  missingUsageCalls: number;
  invalidUsageCalls: number;
  serviceOverflowCalls: number;
}

export interface AgentUsageUnavailable {
  available: false;
  code: "METRICS_NOT_CONFIGURED" | "METRICS_QUERY_UNAVAILABLE";
}

export type AgentUsageResult = AgentUsageSummary | AgentUsageUnavailable;

export interface RunAgentResponse {
  taskId: string;
  status: string;
  output?: string;
  error?: string;
  turnsUsed?: number;
  usage?: { inputTokens: number; outputTokens: number };
}

export interface RunCoordinatedResponse {
  taskId: string;
  status: string;
}

// --- Provider / Settings ---

export interface ProviderConfig {
  id: string;
  name: string;
  type: "openai-compatible" | "anthropic" | "ollama";
  /** Registry provider type ID (e.g., "zhipu") for looking up defaults/metadata */
  registryId?: string;
  endpoint: string;
  apiKey: string;
  model: string;
  maxTokens?: number;
  supportsToolUse: boolean;
  enabled: boolean;
  temperature?: number;
  topP?: number;
  contextWindow?: number;
  dimension?: number;
}

export interface ProviderDefaults {
  main: string;
  summarizer: string;
  embedding: string;
  vlm: string;
  tts: string;
  image_gen: string;
  video_gen: string;
  music_gen: string;
  audio_transcribe?: string;
  video_understand?: string;
}

export interface ProviderSettings {
  providers: ProviderConfig[];
  defaults: ProviderDefaults;
}

// --- Enhanced Models ---

export type EnhancedModelType =
  | "image_gen"
  | "video_gen"
  | "music_gen"
  | "tts";

export interface EnhancedModelEntry {
  id: string;
  modelType: EnhancedModelType;
  name: string;
  description: string;
  providerId: string;
  model: string;
  enabled: boolean;
  capabilities: string[];
  priority: number;
  temperature?: number;
  maxTokens?: number;
}

export interface ProviderEngineReload {
  attempted: boolean;
  success: boolean;
  effectiveVersion?: string | null;
  reason?: string;
}

export interface ProviderRuntimeActivation {
  applied?: boolean;
  activation?: string;
  effectiveVersion?: string | null;
  reason?: string;
  /** Compatibility with older TS backends. */
  engineReload?: ProviderEngineReload;
}

export interface ProviderSaveResult extends ProviderRuntimeActivation {
  success: boolean;
  provider: ProviderConfig;
}

export interface ProviderDefaultsSaveResult extends ProviderRuntimeActivation {
  success: boolean;
  defaults: ProviderDefaults;
}

export interface ProviderDeleteResult extends ProviderRuntimeActivation {
  success: boolean;
}

export interface ProviderTestResult {
  success: boolean;
  status?: number;
  models?: string[];
  error?: string;
  warning?: string;
  affectedRoles?: string[];
  testedModel?: string;
  verification?: "chat_completion" | "messages";
}

export interface ProviderMetadata {
  id: string;
  name: string;
  apiBase: string;
  apiBaseCN?: string;
  defaultModel: string;
  models: ModelMeta[];
  isLocal: boolean;
  apiKeyEnvVar?: string;
  recommendedMaxTokens: number;
  contextWindow: number;
  features: ProviderFeatures;
}

export interface ModelMeta {
  id: string;
  name: string;
  contextWindow: number;
  maxOutputTokens: number;
  supportsToolUse: boolean;
  supportsVision: boolean;
  supportsStreaming: boolean;
  recommendedTemperature?: { min: number; max: number; default: number };
  recommendedTopP?: { min: number; max: number; default: number };
  thinkingSupport?: 'native' | 'compat' | 'experimental' | 'unsupported';
  thinkingConfig?: ThinkingConfig;
}

export interface ThinkingConfig {
  type: 'extra_body' | 'top_level';
  field: string;
  values: { enabled: unknown; disabled: unknown };
}

export interface ProviderFeatures {
  chat: boolean;
  embeddings: boolean;
  tts: boolean;
  imageGeneration: boolean;
  videoGeneration: boolean;
  musicGeneration: boolean;
  audioTranscription: boolean;
  vision: boolean;
}

// --- Knowledge Base ---

export interface KnowledgeBase {
  id: string;
  name: string;
  description: string | null;
  documentCount?: number;
  createdAt: string;
  updatedAt?: string;
}

export interface DocumentInfo {
  id: string;
  kbId: string;
  filename: string;
  folderPath: string;
  fileType: string;
  fileSize: number;
  status: "uploaded" | "parsing" | "compiling" | "indexing" | "quality_audit" | "linking" | "ready" | "error";
  createdAt: string;
  l1Preview?: string | null;
}

// --- Analysis Scope ---

export interface AnalysisScope {
  knowledgeBases: Array<{
    kbId: string;
    /** Legacy alias for kbId (some clients still send {id, type}). */
    id?: string;
    mode: "all" | "selected";
    /** Legacy alias for mode. */
    type?: "all" | "selected" | "full";
    documentIds?: string[];
  }>;
  webSearch: boolean;
}

// --- Wiki ---

export interface WikiPage {
  id: string;
  kbId: string;
  docId?: string;
  pageType: "abstract" | "overview" | "fulltext" | "entity" | "concept" | "report";
  title: string;
  content: string;
  tokenCount?: number;
  links?: WikiLink[];
  metadata?: Record<string, unknown>;
}

export interface WikiLink {
  sourcePageId: string;
  targetPageId: string;
  linkType: "forward" | "backward" | "entity_ref" | "concept_ref";
  entityName?: string;
}

// --- Reports ---

export interface ReportInfo {
  id: string;
  kbId: string;
  title: string;
  tokenCount: number;
  createdAt: string;
  updatedAt: string;
}

export interface PushedContentGroup {
  kbId: string;
  kbName: string;
  items: PushedContentItem[];
}

export interface PushedContentItem {
  sessionId: string;
  sessionTitle: string;
  messageId: string;
  pushedContent: {
    type: string;
    title: string;
    dataLength?: number;
    format?: string;
    timestamp?: string;
  };
  createdAt: string;
}

export interface ReportDetail extends ReportInfo {
  content: string;
}

export interface TimelineEvent {
  date: string;
  title: string;
  description: string;
  sourcePageId: string;
  sourceTitle: string;
}

export interface GraphNode {
  id: string;
  label: string;
  type: string;
  group?: string;
}

export interface GraphEdge {
  source: string;
  target: string;
  label?: string;
  type: string;
}

// --- Plugins / Skills ---

export type PluginActivationStatus =
  | "active"
  | "inactive"
  | "pending"
  | "pending_reload"
  | "failed"
  | "mismatch"
  | "degraded"
  | "unknown"
  | "not_installed";

export interface PluginRuntimeState {
  desiredEnabled?: boolean;
  active?: boolean;
  loaded?: boolean;
  activationStatus?: PluginActivationStatus;
  generation?: number;
  updatedAt?: string;
}

export interface PluginInfo extends PluginRuntimeState {
  id: string;
  name: string;
  version: string;
  description: string;
  author?: string;
  enabled: boolean;
  config: Record<string, unknown>;
  toolNames: string[];
  agentTypes: string[];
  loadedAt: string;
  error?: string;
  /** Legacy inferred observation; newer responses use the Java fields above. */
  runtimeStatus?: PluginActivationStatus;
  runtimeToolNames?: string[];
  runtimeObservedAt?: string;
  runtimeError?: string;
}

export interface PluginOperationResult extends PluginRuntimeState {
  pluginId: string;
  enabled?: boolean;
  installed?: boolean;
  deleted?: boolean;
  configUpdated?: boolean;
  config?: Record<string, unknown>;
  toolNames?: string[];
  runtimeToolNames?: string[];
  runtimeError?: string;
  /** Legacy TS-only persistence marker, never proof of Java activation. */
  activation?: "pending_reload";
}

export interface AgentSkillInfo {
  id: string;
  name: string;
  description: string;
  prompt: string;
  tools: string[];
  modelRole: string;
  isActive: boolean;
  antiHallucinationLevel?: string;
  createdAt: string;
  updatedAt: string;
  packageDir?: string | null;
  packageFileCount?: number;
  remoteSkillSync?: RemoteSkillSyncState;
}

export interface AgentSkillPackageFileInfo {
  path: string;
  size: number;
  executable: boolean;
}

export interface AgentSkillPackageTree {
  packageDir: string | null;
  files: AgentSkillPackageFileInfo[];
  truncated: boolean;
}

export interface AgentSkillPackageUploadResult extends AgentSkillPackageTree {
  forkedSkillId?: string;
}

export interface AgentSkillPackageDeleteResult {
  success: boolean;
  forkedSkillId?: string;
}

export type PackageFileContent = string;

export interface RemoteSkillSyncState {
  status: "ok" | "pending";
  mode?: "compatibility";
  executionVerified: false;
  rebuilt?: number;
  removed?: number;
  syncedAt?: string;
  reason?: string;
}

// --- WebSocket Events ---

export type WsEventType =
  | "message_chunk"
  | "message_complete"
  | "tool_call"
  | "tool_result"
  | "subtask_start"
  | "subtask_progress"
  | "subtask_complete"
  | "task_created"
  | "task_progress"
  | "task_complete"
  | "task_failed"
  | "error"
  | "pong";

export interface WsEvent {
  type: WsEventType;
  [key: string]: unknown;
}

export interface WsMessageChunk {
  type: "message_chunk";
  sessionId: string;
  messageId: string;
  content: string;
}

export interface WsMessageComplete {
  type: "message_complete";
  sessionId: string;
  messageId: string;
  content: string;
  toolCalls?: ToolCallInfo[];
}

export interface WsToolCall {
  type: "tool_call";
  id: string;
  toolName: string;
  input: Record<string, unknown>;
}

export interface WsToolResult {
  type: "tool_result";
  id: string;
  output: string;
  status: "completed" | "error" | "unavailable";
}

export interface WsSubtaskStart {
  type: "subtask_start";
  taskId: string;
  agent: string;
  parentTaskId?: string;
}

export interface WsSubtaskProgress {
  type: "subtask_progress";
  taskId: string;
  progress: number;
  message?: string;
}

export interface WsSubtaskComplete {
  type: "subtask_complete";
  taskId: string;
  result: unknown;
}

export interface WsTaskEvent {
  type: "task_created" | "task_progress" | "task_complete" | "task_failed";
  taskId: string;
  [key: string]: unknown;
}

export interface WsError {
  type: "error";
  error: string;
  code?: string;
}

// --- Agent Settings ---

export interface AgentSettings {
  maxTurns: number;
  contextWindow: number;
  compactionBuffer: number;
  sessionMemoryInitThreshold: number;
  sessionMemoryUpdateInterval: number;
  microcompactKeepTurns: number;
  autoDreamIntervalHours: number;
  autoDreamSessionThreshold: number;
  subAgentMaxTurns: number;
  consecutiveErrorThreshold: number;
  stuckDetectionThreshold: number;
  outputTokenBudget: number;
  toolResultMaxTokens: number;
  proactiveCompactLowerRatio: number;
  proactiveCompactUpperRatio: number;
  reservedOutputTokens: number;
}

// --- Cron Jobs ---

export interface CronJob {
  id: string;
  name: string;
  schedule: string;
  message: string;
  action: string | null;
  enabled: boolean;
  channel: string | null;
  chatId: string | null;
  deliverResponse: boolean;
  lastRun: string | null;
  nextRun: string | null;
  lastStatus: string | null;
  lastError: string | null;
  runCount: number;
  errorCount: number;
  createdAt: string;
  updatedAt: string;
}

export interface CreateCronJobRequest {
  name: string;
  schedule: string;
  message?: string;
  action?: string | null;
  enabled?: boolean;
  channel?: string | null;
  chatId?: string | null;
  deliverResponse?: boolean;
}

export interface UpdateCronJobRequest extends Partial<CreateCronJobRequest> {}

export interface CronValidateResult {
  valid: boolean;
  description: string;
  nextRun: string | null;
}

// --- MCP Servers ---

export interface MCPServerConfig {
  id: string;
  name: string;
  type: "stdio" | "sse" | "streamable-http" | "websocket";
  command?: string;
  args?: string[];
  /** API responses contain empty values; empty edit values preserve saved secrets. */
  env?: Record<string, string>;
  url?: string;
  enabled: boolean;
  /** API responses contain empty values; submit an empty object to clear all. */
  authHeaders?: Record<string, string>;
  callTimeoutSeconds?: number;
  params?: Record<string, unknown>;
}

export interface MCPServerStatus {
  id: string;
  name: string;
  status: "pending" | "connected" | "configured" | "disabled" | "not_found" | "failed";
  toolCount: number;
  error?: string;
}

// --- Communication Channels (disabled) --- // [Removed] channels disabled - 钟河东

// export type ChannelId = "feishu" | "dingtalk" | "wechat" | "qq" | "telegram" | "discord";

// export interface ChannelInfo {
//   id: ChannelId;
//   name: string;
//   description: string;
//   icon: string;
//   enabled: boolean;
//   configured: boolean;
//   running: boolean;
// }

// export interface FeishuConfig {
//   enabled: boolean;
//   app_id: string;
//   app_secret: string;
//   encrypt_key?: string;
//   verification_token?: string;
//   allow_from: string[];
// }

// export interface DingTalkConfig {
//   enabled: boolean;
//   client_id: string;
//   client_secret: string;
//   allow_from: string[];
// }

// export interface WeChatConfig {
//   enabled: boolean;
//   app_id: string;
//   app_secret: string;
//   token: string;
//   encoding_aes_key?: string;
//   allow_from: string[];
// }

// export interface QQConfig {
//   enabled: boolean;
//   app_id: string;
//   app_secret: string;
//   allow_from: string[];
//   markdown_enabled: boolean;
//   group_markdown_enabled: boolean;
// }

// export interface TelegramConfig {
//   enabled: boolean;
//   token: string;
//   proxy?: string;
//   allow_from: string[];
// }

// export interface DiscordConfig {
//   enabled: boolean;
//   token: string;
//   application_id?: string;
//   guild_id?: string;
//   allow_from: string[];
// }

// export interface ChannelsConfig {
//   feishu: FeishuConfig;
//   dingtalk: DingTalkConfig;
//   wechat: WeChatConfig;
//   qq: QQConfig;
//   telegram: TelegramConfig;
//   discord: DiscordConfig;
// }

// export interface ChannelTestResult {
//   success: boolean;
//   message: string;
// }

// export interface ChannelStatus {
//   enabled: boolean;
//   running: boolean;
//   displayName: string;
// }

// --- MinerU Document Processing Config ---

export interface MinerUConfig {
  mode: "local" | "remote" | "disabled";
  apiUrl: string;
  defaultBackend: "hybrid-auto-engine" | "pipeline" | "vlm-auto-engine" | string;
  defaultLang: "ch" | "en" | "japan" | "korean" | string;
  formulaEnable: boolean;
  tableEnable: boolean;
  imageAnalysis: boolean;
  timeout: number;
  enabled: boolean;
}

// --- UI State ---

export type TabId = "chat" | "knowledge" | "reports" | "tasks";

// ─── Hub (Worker ↔ Server) ──────────────────────────────

export interface HubSyncState {
  lastHeartbeat: string | null;
  lastConfigSync: string | null;
  configVersionCached: string | null;
  serverReachable: boolean;
  pendingNotifications: { type: string; message: string; timestamp: string }[];
  registeredWorkerId: string | null;
}

export interface MarketplaceSkillItem {
  slug: string;
  name: string;
  description: string;
  version: string;
  tags: string[];
  downloadCount: number;
  ratingAvg: number;
  reviewCount: number;
  publishedAt: string;
  compatibility: { minVersion: string; requiredTools?: string[]; requiredProviders?: string[] };
}

export interface MarketplaceSkillDetail extends MarketplaceSkillItem {
  prompt: string;
  tools: string[];
  modelRole: string;
  antiHallucinationLevel?: string;
}
