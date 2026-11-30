// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范整改

// =============================================================================
// DeepAnalyze - Repository Interfaces & Domain Types
// Defines all repository interfaces for the data access layer.
// PostgreSQL (pgvector + zhparser) is the sole backend.
// =============================================================================

// ---------------------------------------------------------------------------
// Domain Types — Existing (anchor, wiki, document, embedding, search)
// ---------------------------------------------------------------------------

/** Structural element anchor within a document. */
export interface AnchorDef {
  id: string;
  doc_id: string;
  kb_id: string;
  element_type: string;
  element_index: number;
  section_path?: string;
  section_title?: string;
  page_number?: number;
  raw_json_path?: string;
  structure_page_id?: string;
  content_preview?: string;
  content_hash?: string;
  line_start?: number;
  metadata?: Record<string, unknown>;
}

/** Wiki page record with full content. */
export interface WikiPage {
  id: string;
  kb_id: string;
  doc_id: string | null;
  page_type: string;
  title: string;
  file_path: string;
  content: string;
  content_hash: string;
  token_count: number;
  metadata: Record<string, unknown> | null;
  session_id?: string | null;
  fts_vector?: unknown;
  created_at: string;
  updated_at: string;
}

/** Data required to create a new wiki page. */
export interface WikiPageCreate {
  kb_id: string;
  doc_id?: string;
  page_type: string;
  title: string;
  content?: string;
  file_path?: string;
  content_hash?: string;
  token_count?: number;
  metadata?: Record<string, unknown>;
  session_id?: string;
}

/** Document record. */
export interface Document {
  id: string;
  kb_id: string;
  filename: string;
  file_path: string;
  folder_path: string;
  file_hash: string;
  file_size: number;
  file_type: string;
  status: string;
  metadata: Record<string, unknown> | null;
  created_at: string;
  processing_step?: string;
  processing_progress?: number;
  processing_error?: string;
}

/** Embedding row with raw vector data. */
export interface EmbeddingRow {
  id: string;
  page_id: string;
  model_name: string;
  dimension: number;
  vector: Float32Array;
  text_chunk: string;
  chunk_index: number;
  created_at: string;
}

/** Data required to create or update an embedding. */
export interface EmbeddingCreate {
  id: string;
  page_id: string;
  model_name: string;
  dimension: number;
  vector: Float32Array;
  text_chunk?: string;
  chunk_index?: number;
}

/** Result row from vector similarity search. */
export interface VectorSearchResult {
  id: string;
  page_id: string;
  text_chunk: string;
  model_name: string;
  similarity: number;
  kb_id: string;
  doc_id: string | null;
  page_type: string;
  title: string;
}

/** Result row from full-text search. */
export interface FTSSearchResult {
  id: string;
  kb_id: string;
  doc_id: string | null;
  page_type: string;
  title: string;
  file_path: string;
  rank: number;
  /** Content text (present when the FTS query selects it). */
  content?: string;
}

// ---------------------------------------------------------------------------
// Domain Types — Session & Chat
// ---------------------------------------------------------------------------

/** Session record. */
export interface Session {
  id: string;
  title: string | null;
  kbScope: string | null;
  /** Last successful knowledge-base document-state baseline. */
  kbDocStateSnapshot?: Record<string, unknown> | null;
  /** 租户键（SEC-003 M1）：= orgId，缺省 'default-user'（单用户部署恒为默认值）。 */
  tenantId?: string;
  createdAt: string;
  updatedAt: string;
}

/** Chat message. */
export interface Message {
  id: string;
  sessionId: string;
  role: string;
  content: string;
  metadata: string | null;
  createdAt: string;
}

// ---------------------------------------------------------------------------
// Domain Types — Knowledge Base
// ---------------------------------------------------------------------------

/** Knowledge base. */
export interface KnowledgeBase {
  id: string;
  name: string;
  description: string | null;
  ownerId: string;
  visibility: string;
  /** 租户键（SEC-003 M1）：= orgId，缺省 'default-user'（单用户部署恒为默认值）。 */
  tenantId?: string;
  createdAt: string;
  updatedAt: string;
  lastPreprocessedAt?: string;
  /** Last preprocessing outcome — 'success' | 'failed' | null (never run). */
  lastPreprocessStatus?: 'success' | 'failed' | null;
  /** Failure reason (truncated ~500 chars); null on success or never-run. */
  lastPreprocessError?: string | null;
}

// ---------------------------------------------------------------------------
// Domain Types — Wiki Links
// ---------------------------------------------------------------------------

/** Wiki link between pages. */
export interface WikiLink {
  id: string;
  sourcePageId: string;
  targetPageId: string;
  linkType: string;
  entityName: string | null;
  context: string | null;
  createdAt: string;
}

/** Wiki page lightweight result for link queries. */
export interface WikiPageSummary {
  id: string;
  kbId: string;
  docId: string | null;
  pageType: string;
  title: string;
  filePath: string;
}

// ---------------------------------------------------------------------------
// Domain Types — Reports
// ---------------------------------------------------------------------------

/** Report record. */
export interface Report {
  id: string;
  sessionId: string;
  messageId: string;
  title: string;
  cleanContent: string;
  rawContent: string;
  entities: string[];
  createdAt: string;
}

/** Report reference to a source. */
export interface ReportReference {
  id: number;
  reportId: string;
  refIndex: number;
  docId: string;
  pageId: string;
  title: string;
  level: 'L0' | 'L1' | 'L2';
  snippet: string;
  highlight: string;
}

/** Report with its references. */
export interface ReportWithReferences extends Report {
  references: ReportReference[];
}

/** Data to create a report. */
export interface CreateReportData {
  sessionId: string;
  messageId: string;
  title: string;
  cleanContent: string;
  rawContent: string;
  entities?: string[];
  references?: Omit<ReportReference, 'id' | 'reportId'>[];
}

// ---------------------------------------------------------------------------
// Domain Types — Agent Teams
// ---------------------------------------------------------------------------

/** Agent team mode. */
export type TeamMode = 'pipeline' | 'graph' | 'council' | 'parallel';

/** Agent team record. */
export interface AgentTeam {
  id: string;
  name: string;
  description: string;
  mode: TeamMode;
  isActive: boolean;
  crossReview: boolean;
  enableSkills: boolean;
  modelConfig?: Record<string, unknown>;
  createdAt: string;
  updatedAt: string;
}

/** Agent team member. */
export interface AgentTeamMember {
  id: string;
  teamId: string;
  role: string;
  systemPrompt?: string;
  task: string;
  perspective?: string;
  dependsOn: string[];
  condition?: Record<string, unknown>;
  tools: string[];
  sortOrder: number;
}

/** Agent team with members. */
export interface AgentTeamWithMembers extends AgentTeam {
  members: AgentTeamMember[];
}

/** Data to create a team. */
export interface CreateTeamData {
  name: string;
  description: string;
  mode: TeamMode;
  isActive?: boolean;
  crossReview?: boolean;
  enableSkills?: boolean;
  modelConfig?: Record<string, unknown>;
  members: Omit<AgentTeamMember, 'id' | 'teamId'>[];
}

/** Data to update a team. */
export interface UpdateTeamData {
  name?: string;
  description?: string;
  mode?: TeamMode;
  isActive?: boolean;
  crossReview?: boolean;
  enableSkills?: boolean;
  modelConfig?: Record<string, unknown>;
  members?: Omit<AgentTeamMember, 'id' | 'teamId'>[];
}

// ---------------------------------------------------------------------------
// Domain Types — Cron Jobs
// ---------------------------------------------------------------------------

/** Cron job record. */
export interface CronJob {
  id: string;
  name: string;
  schedule: string;
  message: string;
  /** System action to execute. If set, overrides agent prompt execution. */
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
  /** Knowledge base ID to scope the agent session to. */
  kbId: string | null;
  /** Agent type to use for execution (default: "general"). */
  agentType: string | null;
  /** Session to resume on (null = create new session each run). */
  sessionId: string | null;
  /** 租户键（SEC-003 M2）：= orgId，缺省 'default-user'（单用户部署恒为默认值）。 */
  tenantId?: string | null;
}

/** Data to create a cron job. */
export interface NewCronJob {
  name: string;
  schedule: string;
  message: string;
  action?: string | null;
  enabled?: boolean;
  channel?: string;
  chatId?: string;
  deliverResponse?: boolean;
  nextRun?: string;
  kbId?: string | null;
  agentType?: string | null;
  sessionId?: string | null;
  /** 租户键（SEC-003 M2）：= orgId，缺省 'default-user'。 */
  tenantId?: string | null;
}

// ---------------------------------------------------------------------------
// Domain Types — Plugins & Skills
// ---------------------------------------------------------------------------

/** Plugin record. */
export interface Plugin {
  id: string;
  name: string;
  version: string;
  enabled: boolean;
  config: Record<string, unknown> | null;
  createdAt: string;
}

/** Data to upsert a plugin. */
export interface NewPlugin {
  id: string;
  name: string;
  version?: string;
  enabled?: boolean;
  config?: Record<string, unknown>;
}

/** Skill record. */
export interface Skill {
  id: string;
  name: string;
  pluginId: string;
  description?: string;
  config: Record<string, unknown> | null;
  createdAt: string;
}

/** Data to create a skill. */
export interface NewSkill {
  id: string;
  name: string;
  pluginId: string | null;
  description?: string;
  config?: Record<string, unknown>;
}

// ---------------------------------------------------------------------------
// Domain Types — Session Memory
// ---------------------------------------------------------------------------

/** Session memory record. */
export interface SessionMemory {
  id: string;
  sessionId: string;
  content: string;
  tokenCount: number;
  lastTokenPosition: number;
  searchIndexJson?: string;
  createdAt: string;
  updatedAt: string;
}

// ---------------------------------------------------------------------------
// Domain Types — Agent Tasks
// ---------------------------------------------------------------------------

/** Agent task record. */
export interface AgentTask {
  id: string;
  engineTaskId?: string | null;
  parentTaskId: string | null;
  sessionId: string | null;
  agentType: string;
  status: string;
  input: unknown;
  output: unknown;
  error: string | null;
  createdAt: string;
  completedAt: string | null;
  /** 租户键（SEC-003 M2）：= orgId，缺省 'default-user'（单用户部署恒为默认值）。 */
  tenantId?: string | null;
}

/** Data to create an agent task. */
export interface NewAgentTask {
  id?: string;
  parentTaskId?: string;
  sessionId?: string;
  agentType: string;
  input?: unknown;
  /** 租户键（SEC-003 M2）：= orgId，缺省 'default-user'。 */
  tenantId?: string | null;
}

// ---------------------------------------------------------------------------
// Domain Types — Workflow Execution Logs
// ---------------------------------------------------------------------------

/** A single event logged during workflow sub-agent execution. */
export interface WorkflowLog {
  id: string;
  workflowId: string;
  agentId: string;
  role: string | null;
  turn: number | null;
  eventType: string;
  toolName: string | null;
  content: Record<string, unknown> | null;
  durationMs: number | null;
  modelId: string | null;
  tokensIn: number | null;
  tokensOut: number | null;
  createdAt: string;
}

/** Data to insert a workflow log entry. */
export interface NewWorkflowLog {
  id?: string;
  workflowId: string;
  agentId: string;
  role?: string;
  turn?: number;
  eventType: string;
  toolName?: string;
  content?: Record<string, unknown>;
  durationMs?: number;
  modelId?: string;
  tokensIn?: number;
  tokensOut?: number;
}

/** Repository for workflow execution logs. */
export interface WorkflowLogRepo {
  /** Insert a single log entry. */
  insert(log: NewWorkflowLog): Promise<void>;
  /** Batch insert multiple log entries. */
  insertBatch(logs: NewWorkflowLog[]): Promise<void>;
  /** Query logs for a workflow, optionally filtered by agent. */
  listByWorkflow(workflowId: string, agentId?: string): Promise<WorkflowLog[]>;
  /** Delete logs older than the given number of days. */
  deleteOlderThan(days: number): Promise<number>;
}

/** Repository for workflow execution logs. */
export interface WorkflowLogRepo {
  /** Insert a single log entry. */
  insert(log: NewWorkflowLog): Promise<void>;
  /** Batch insert multiple log entries. */
  insertBatch(logs: NewWorkflowLog[]): Promise<void>;
  /** Query logs for a workflow, optionally filtered by agent. */
  listByWorkflow(workflowId: string, agentId?: string): Promise<WorkflowLog[]>;
  /** Delete logs older than the given number of days. */
  deleteOlderThan(days: number): Promise<number>;
}

// ---------------------------------------------------------------------------
// Domain Types — Workflows (structured metadata, survives restarts)
// ---------------------------------------------------------------------------

/** Workflow status (matches WorkflowEngine status). */
export type WorkflowStatus = "running" | "completed" | "failed" | "cancelled";

/** A workflow metadata record (one row per workflow run). */
export interface Workflow {
  id: string;
  sessionId: string;
  parentTaskId: string | null;
  teamName: string | null;
  mode: string | null;
  goal: string | null;
  agentCount: number | null;
  status: WorkflowStatus;
  startedAt: string;
  completedAt: string | null;
  result: Record<string, unknown> | null;
  error: string | null;
}

/** Data to insert when a workflow starts. */
export interface NewWorkflow {
  id: string;
  sessionId: string;
  parentTaskId?: string | null;
  teamName?: string;
  mode?: string;
  goal?: string;
  agentCount?: number;
}

/** Repository for workflow metadata. Pairs with WorkflowLogRepo (detailed events). */
export interface WorkflowRepo {
  /** Insert a workflow record on start. Idempotent on conflict. */
  insert(wf: NewWorkflow): Promise<void>;
  /** Update a workflow's completion state. */
  updateCompletion(id: string, status: WorkflowStatus, result?: unknown, error?: string | null): Promise<void>;
  /** List all workflows for a session (any status), newest first. */
  listBySession(sessionId: string): Promise<Workflow[]>;
  /** Get a single workflow by id. */
  get(id: string): Promise<Workflow | null>;
}

/** Settings key-value entry. */
export interface SettingEntry {
  key: string;
  value: string;
  updatedAt: string;
}

// ---------------------------------------------------------------------------
// Repository Options
// ---------------------------------------------------------------------------

/** Options for vector similarity search. */
export interface VectorSearchOptions {
  topK: number;
  minScore?: number;
  pageTypes?: string[];
  modelName?: string;
}

/** Options for full-text search. */
export interface FTSSearchOptions {
  topK: number;
}

// ---------------------------------------------------------------------------
// Repository Interfaces — Search & Knowledge
// ---------------------------------------------------------------------------

/** Vector similarity search via pgvector. */
export interface VectorSearchRepo {
  upsertEmbedding(row: EmbeddingCreate): Promise<void>;
  searchByVector(queryVector: Float32Array | number[], kbIds: string[], options: VectorSearchOptions): Promise<VectorSearchResult[]>;
  deleteByPageId(pageId: string): Promise<void>;
  deleteByDocId(docId: string): Promise<void>;
}

/** Full-text search via zhparser/GIN index. */
export interface FTSSearchRepo {
  upsertFTSEntry(pageId: string, title: string, content: string): Promise<void>;
  searchByText(query: string, kbIds: string[], options: FTSSearchOptions): Promise<FTSSearchResult[]>;
  deleteByPageId(pageId: string): Promise<void>;
}

/** Structural element anchors for documents. */
export interface AnchorRepo {
  batchInsert(anchors: AnchorDef[]): Promise<void>;
  getByDocId(docId: string): Promise<AnchorDef[]>;
  getById(id: string): Promise<AnchorDef | undefined>;
  getByFuzzyId(anchorId: string): Promise<AnchorDef | undefined>;
  getByStructurePageId(pageId: string): Promise<AnchorDef[]>;
  updateStructurePageId(anchorIds: string[], pageId: string): Promise<void>;
  deleteByDocId(docId: string): Promise<void>;
}

// ---------------------------------------------------------------------------
// Repository Interfaces — Wiki & Documents
// ---------------------------------------------------------------------------

/** Wiki page CRUD. */
export interface WikiPageRepo {
  create(data: WikiPageCreate): Promise<WikiPage>;
  getById(id: string): Promise<WikiPage | undefined>;
  getByIds(ids: string[]): Promise<Map<string, WikiPage>>;
  getByDocAndType(docId: string, pageType: string): Promise<WikiPage | undefined>;
  getManyByDocAndType(docId: string, pageType: string): Promise<WikiPage[]>;
  getManyByDocAndTypePrefix(docId: string, pageTypePrefix: string): Promise<WikiPage[]>;
  getByKbAndType(kbId: string, pageType?: string): Promise<WikiPage[]>;
  getByKbTypeAndSession(kbId: string, pageType: string, sessionId?: string): Promise<WikiPage[]>;
  getAllByType(pageType: string, limit?: number, offset?: number): Promise<WikiPage[]>;
  findByTitle(kbId: string, title: string, pageType: string): Promise<WikiPage | undefined>;
  updateMetadata(id: string, metadata: Record<string, unknown>): Promise<void>;
  updateContent(id: string, content: string, contentHash: string, tokenCount: number): Promise<void>;
  deleteById(id: string): Promise<void>;
  deleteByDocId(docId: string): Promise<void>;
  /** Delete all pages for a (doc_id, page_type) pair. Used during reprocessing to prevent duplicates. */
  deleteByDocAndType(docId: string, pageType: string): Promise<number>;
  /** Get L1 content preview (first ~300 chars) for each document in a KB. */
  getL1Previews(kbId: string): Promise<Record<string, string>>;
}

/** Document CRUD with processing status tracking. */
export interface DocumentRepo {
  getById(id: string): Promise<Document | undefined>;
  getByKbId(kbId: string): Promise<Document[]>;
  create(doc: Omit<Document, 'id' | 'created_at'>): Promise<Document>;
  updateStatus(id: string, status: string): Promise<void>;
  updateProcessing(id: string, step: string, progress: number, error?: string): Promise<void>;
  updateStatusWithProcessing(id: string, status: string, step: string, progress: number, error?: string): Promise<void>;
  deleteById(id: string): Promise<void>;
  deleteByKbId(kbId: string): Promise<void>;
  /** Reset documents stuck in intermediate states back to "uploaded". Returns count recovered. */
  recoverStuck(): Promise<number>;
  /** Update folder_path, filename, and file_path after migration. */
  updateFolderPath(id: string, folderPath: string, filename: string, filePath: string): Promise<void>;
  /** Merge-update the JSONB metadata column. */
  updateMetadata(id: string, metadata: Record<string, unknown>): Promise<void>;
  /** Find documents by status(es), optionally filtered by staleness threshold. */
  findByStatus(statuses: string[], staleThresholdMs?: number): Promise<Record<string, unknown>[]>;
  /** Persist retry_count so the counter survives process restarts and watchdog recovery. See issue #258. */
  updateRetryCount(id: string, retryCount: number): Promise<void>;
}

/** Embedding management with deduplication by page+model+chunk. */
export interface EmbeddingRepo {
  getOrNone(pageId: string, modelName: string, chunkIndex: number): Promise<EmbeddingRow | undefined>;
  upsert(row: EmbeddingCreate): Promise<void>;
  deleteByPageId(pageId: string): Promise<void>;
  markAllStale(): Promise<void>;
  getStaleCount(): Promise<number>;
}

// ---------------------------------------------------------------------------
// Repository Interfaces — Session & Chat
// ---------------------------------------------------------------------------

/** Session CRUD. */
export interface SessionRepo {
  create(title?: string, kbScope?: Record<string, unknown>, tenantId?: string): Promise<Session>;
  list(): Promise<Session[]>;
  get(id: string): Promise<Session | undefined>;
  delete(id: string): Promise<boolean>;
  updateTimestamp(id: string): Promise<void>;
  updateKbScope(id: string, kbScope: Record<string, unknown>): Promise<void>;
  getKbDocStateSnapshot(id: string): Promise<Record<string, unknown> | null>;
  updateKbDocStateSnapshot(id: string, snapshot: Record<string, unknown>): Promise<void>;
  updateTitle(id: string, title: string): Promise<void>;
}

/** Message CRUD within sessions. */
export interface MessageRepo {
  create(sessionId: string, role: string, content: string | null, metadata?: Record<string, unknown>): Promise<Message>;
  list(sessionId: string): Promise<Message[]>;
  getLatestCompactBoundary(sessionId: string): Promise<Message | undefined>;
  updateContent(id: string, content: string, metadata?: Record<string, unknown>): Promise<Message | undefined>;
  repairReplayMetadata(id: string, metadata: Record<string, unknown>, targetVersion: number): Promise<Message | undefined>;
}

// ---------------------------------------------------------------------------
// Repository Interfaces — Knowledge Base
// ---------------------------------------------------------------------------

/** Knowledge base CRUD. */
export interface KnowledgeBaseRepo {
  create(name: string, ownerId: string, description?: string, visibility?: string, tenantId?: string): Promise<KnowledgeBase>;
  get(id: string): Promise<KnowledgeBase | undefined>;
  list(): Promise<KnowledgeBase[]>;
  update(id: string, fields: { name?: string; description?: string; visibility?: string; status?: string; lastPreprocessedAt?: Date | null; lastPreprocessStatus?: 'success' | 'failed' | null; lastPreprocessError?: string | null }): Promise<KnowledgeBase | undefined>;
  delete(id: string): Promise<boolean>;
  getAnyId(): Promise<string | undefined>;
  /** Sum of documents.file_size across all KBs of a tenant, in bytes (SEC-003 M3 upload quota). */
  getDocumentBytes(tenantId: string): Promise<number>;
}

// ---------------------------------------------------------------------------
// Repository Interfaces — Wiki Links
// ---------------------------------------------------------------------------

/** Wiki link management for inter-page relationships. */
export interface WikiLinkRepo {
  create(sourcePageId: string, targetPageId: string, linkType: string, entityName?: string, context?: string): Promise<WikiLink>;
  getOutgoing(pageId: string): Promise<WikiLink[]>;
  getIncoming(pageId: string): Promise<WikiLink[]>;
  deleteByPageId(pageId: string): Promise<void>;
  findExisting(sourcePageId: string, targetPageId: string, linkType: string, entityName?: string): Promise<WikiLink | undefined>;
  findEntityLinksByKb(kbId: string): Promise<Array<{ sourcePageId: string; entityName: string }>>;
  findRelatedByEntity(kbId: string, entityName: string): Promise<WikiPageSummary[]>;
}

// ---------------------------------------------------------------------------
// Repository Interfaces — Settings
// ---------------------------------------------------------------------------

/** Key-value settings store backed by JSONB. */
export interface SettingsRepo {
  get(key: string): Promise<string | null>;
  set(key: string, value: string): Promise<void>;
  delete(key: string): Promise<boolean>;
  getProviderSettings(): Promise<any>;
  saveProviderSettings(settings: any): Promise<void>;
}

// ---------------------------------------------------------------------------
// Repository Interfaces — Reports
// ---------------------------------------------------------------------------

/** Report CRUD with references. */
export interface ReportRepo {
  create(data: CreateReportData): Promise<ReportWithReferences>;
  get(id: string): Promise<ReportWithReferences | undefined>;
  getByMessageId(messageId: string): Promise<ReportWithReferences | undefined>;
  list(limit?: number, offset?: number): Promise<Report[]>;
  listBySession(sessionId: string): Promise<Report[]>;
  delete(id: string): Promise<boolean>;
}

// ---------------------------------------------------------------------------
// Repository Interfaces — Agent Teams
// ---------------------------------------------------------------------------

/** Agent team CRUD with members. */
export interface AgentTeamRepo {
  create(data: CreateTeamData): Promise<AgentTeamWithMembers>;
  get(id: string): Promise<AgentTeamWithMembers | undefined>;
  getByName(name: string): Promise<AgentTeamWithMembers | undefined>;
  list(): Promise<AgentTeam[]>;
  update(id: string, data: UpdateTeamData): Promise<AgentTeamWithMembers | undefined>;
  delete(id: string): Promise<boolean>;
}

// ---------------------------------------------------------------------------
// Repository Interfaces — Cron Jobs
// ---------------------------------------------------------------------------

/** Scheduled job management. */
export interface CronJobRepo {
  create(job: NewCronJob): Promise<CronJob>;
  get(id: string): Promise<CronJob | undefined>;
  list(): Promise<CronJob[]>;
  update(id: string, fields: Partial<CronJob>): Promise<void>;
  delete(id: string): Promise<boolean>;
  getDueJobs(now: Date): Promise<CronJob[]>;
  markCompleted(id: string, nextRun: Date): Promise<void>;
  markFailed(id: string, error: string, nextRun: Date): Promise<void>;
}

// ---------------------------------------------------------------------------
// Repository Interfaces — Plugins & Skills
// ---------------------------------------------------------------------------

/** Plugin registry management. */
export interface PluginRepo {
  upsert(plugin: NewPlugin): Promise<void>;
  get(id: string): Promise<Plugin | undefined>;
  list(): Promise<Plugin[]>;
  updateEnabled(id: string, enabled: boolean): Promise<void>;
  updateConfig(id: string, config: Record<string, unknown>): Promise<void>;
  delete(id: string): Promise<boolean>;
}

/** Skill definitions within plugins. */
export interface SkillRepo {
  create(skill: NewSkill): Promise<Skill>;
  get(id: string): Promise<Skill | undefined>;
  list(pluginId?: string): Promise<Skill[]>;
  delete(id: string): Promise<boolean>;
}

// ---------------------------------------------------------------------------
// Repository Interfaces — Session Memory
// ---------------------------------------------------------------------------

/** Conversation memory persistence. */
export interface SessionMemoryRepo {
  load(sessionId: string): Promise<SessionMemory | undefined>;
  save(sessionId: string, content: string, tokenCount: number, lastTokenPosition: number, searchIndexJson?: string): Promise<void>;
  listRecent(limit: number): Promise<Array<{ sessionId: string; content: string }>>;
}

// ---------------------------------------------------------------------------
// Repository Interfaces — Agent Tasks
// ---------------------------------------------------------------------------

/** Agent task execution tracking. */
export interface AgentTaskRepo {
  create(data: NewAgentTask): Promise<AgentTask>;
  bindEngineTaskId(id: string, engineTaskId: string): Promise<void>;
  rebindEngineTaskId(id: string, previousEngineTaskId: string, engineTaskId: string): Promise<void>;
  updateStatus(id: string, status: string, output?: unknown, error?: string): Promise<void>;
  get(id: string): Promise<AgentTask | undefined>;
  listBySession(sessionId: string): Promise<AgentTask[]>;
}

// ---------------------------------------------------------------------------
// Domain Types — Provider & Settings Configuration
// ---------------------------------------------------------------------------

export interface ProviderConfig {
  id: string;
  name: string;
  type: string;
  /** Registry provider type ID (e.g., "zhipu", "openai") for looking up defaults/metadata */
  registryId?: string;
  endpoint: string;
  apiKey: string;
  model: string;
  maxTokens?: number;
  supportsToolUse: boolean;
  enabled: boolean;
  contextWindow?: number;
  dimension?: number;
  temperature?: number;
  topP?: number;
  // New fields
  topK?: number;
  frequencyPenalty?: number;
  presencePenalty?: number;
  apiBaseCN?: string;
  supportedFeatures?: string[];
  visionEnabled?: boolean;
  thinkingEnabled?: boolean;
  /** Alternate API keys for auth profile rotation */
  apiKeys?: Array<{ key: string; label?: string }>;
}

export interface ProviderDefaults {
  [key: string]: string | boolean;
  main: string;
  summarizer: string;
  embedding: string;
  vlm: string;
  tts: string;
  image_gen: string;
  video_gen: string;
  music_gen: string;
  audio_transcribe: string;
  video_understand: string;
  /** Whether to fall back to other providers in the provider list when main+summarizer both fail.
   *  Default true (enterprise efficiency). When false, fallback only happens between main ↔ summarizer. */
  allowProviderListFallback?: boolean;
}

export interface ProviderSettings {
  providers: ProviderConfig[];
  defaults: ProviderDefaults;
}

// ---------------------------------------------------------------------------
// RepoSet - Bundles all repositories behind a single interface
// ---------------------------------------------------------------------------

/** A complete set of repository instances for the application. */
export interface RepoSet {
  vectorSearch: VectorSearchRepo;
  ftsSearch: FTSSearchRepo;
  anchor: AnchorRepo;
  wikiPage: WikiPageRepo;
  document: DocumentRepo;
  embedding: EmbeddingRepo;
  session: SessionRepo;
  message: MessageRepo;
  knowledgeBase: KnowledgeBaseRepo;
  wikiLink: WikiLinkRepo;
  settings: SettingsRepo;
  report: ReportRepo;
  agentTeam: AgentTeamRepo;
  cronJob: CronJobRepo;
  plugin: PluginRepo;
  skill: SkillRepo;
  sessionMemory: SessionMemoryRepo;
  agentTask: AgentTaskRepo;
  agentSkill: AgentSkillRepo;
  auditLog: AuditLogRepo;
  extensionRequest: ExtensionRequestRepo;
  workflowLog: WorkflowLogRepo;
  workflow: WorkflowRepo;
  agentMemory: import('./agent-memory.js').PgAgentMemoryRepo;
  skillUsage: import('./skill-usage.js').PgSkillUsageRepo;
  skillVersion: import('./skill-version.js').PgSkillVersionRepo;
  /**
   * 按租户键派生六张租户表的读过滤 repo 集（SEC-003 M2）。
   * HTTP 路由一律经 forTenant(tenantOf(c)) 取实例；无作用域成员仅限系统/后台路径。
   */
  forTenant: (tenantId: string) => TenantRepoSet;
}

/**
 * 租户作用域 repo 集（SEC-003 M2）：六张租户表（sessions/knowledge_bases/
 * agent_skills/reports/cron_jobs/agent_tasks）的读过滤视图。
 * 由 src/store/repos/tenant.ts 的 createTenantRepos 构造；接口定义在本文件
 * 以避免 tenant.ts ↔ interfaces.ts 循环依赖。
 */
export interface TenantRepoSet {
  session: SessionRepo;
  knowledgeBase: KnowledgeBaseRepo;
  agentSkill: AgentSkillRepo;
  report: ReportRepo;
  cronJob: CronJobRepo;
  agentTask: AgentTaskRepo;
}

// ---------------------------------------------------------------------------
// Domain Types — Agent Skills (user-defined agent behaviors)
// ---------------------------------------------------------------------------

/** A user-defined skill that customizes agent behavior via a Markdown prompt. */
export interface AgentSkill {
  id: string;
  name: string;
  description: string;
  /** Markdown prompt that overrides/extends the agent's system prompt */
  prompt: string;
  /** Tool names the skill allows. ["*"] = all tools */
  tools: string[];
  /** Model role to use: "main" | "summarizer" | "embedding" | "vlm" */
  modelRole: string;
  isActive: boolean;
  /** Anti-hallucination strictness level (e.g. "strict", "moderate", "none") */
  antiHallucinationLevel?: string;
  /**
   * Optional finish-time verification gate. When declared, the agent runner
   * invokes the named audit skill before allowing finish. Fail-open: if the
   * audit itself errors, finish is allowed and a warning is logged.
   */
  preFinishVerification?: {
    auditSkill: string;
    minScore?: number;
    blockOnCritical?: boolean;
  };
  /**
   * Optional task state schema. When declared and autoCheckpoint is true,
   * the framework persists skill state to disk for long-task resume.
   */
  taskStateSchema?: {
    fields?: Record<string, "string" | "number" | "array" | "object">;
    autoCheckpoint?: boolean;
  };
  /** Test scenarios for validating skill behavior */
  testScenarios?: Record<string, unknown>[];
  /** Source of the skill: 'builtin' | 'plugin' | 'manual' | 'hub' */
  source: string;
  /** Plugin ID for skills loaded from plugins */
  pluginId?: string | null;
  /** SkillHub skill slug for skills installed from the hub */
  hubSlug?: string | null;
  /** SkillHub URL for skills installed from the hub */
  hubUrl?: string | null;
  /** Keywords/patterns for automatic skill matching */
  triggers?: string[];
  /** Requirements for skill to function */
  requires?: Record<string, unknown>;
  /** Tags for categorization and discovery */
  tags?: string[];
  /** Installation instructions */
  install?: Record<string, unknown>[];
  /** External documentation URL */
  homepage?: string | null;
  /** Version string */
  version?: string | null;
  /** Author */
  author?: string | null;
  /** Emoji icon for UI */
  emoji?: string | null;
  /** 技能多文件包目录（dataDir 相对路径，如 "skills/{id}"）；null = 无包 */
  packageDir?: string | null;
  /** 包文件数（skill packages M3）：上传/删除端点维护；null = 未持久化（存量行），读侧 walk 兜底 */
  packageFileCount?: number | null;
  /**
   * 租户键（SEC-003 M2）：= orgId，缺省 'default-user'。
   * manual 源按租户隔离；builtin/plugin/hub 源全租户共享。
   */
  tenantId?: string | null;
  createdAt: string;
  updatedAt: string;
}

/** Data for creating a new agent skill. */
export interface NewAgentSkill {
  id?: string;
  name: string;
  description?: string;
  prompt: string;
  tools?: string[];
  modelRole?: string;
  isActive?: boolean;
  /** Anti-hallucination strictness level (e.g. "strict", "moderate", "none") */
  antiHallucinationLevel?: string;
  /**
   * Optional finish-time verification gate. When declared, the agent runner
   * invokes the named audit skill before allowing finish. Fail-open: if the
   * audit itself errors, finish is allowed and a warning is logged.
   * Recursion guard: skills referenced here MUST NOT themselves declare
   * preFinishVerification (the runner skips verification for audit skills).
   */
  preFinishVerification?: {
    /** Name of the skill to invoke for verification (e.g. "audit_long_form"). */
    auditSkill: string;
    /** Minimum audit score (0-10) required to pass. Default 0. */
    minScore?: number;
    /**
     * Whether critical issues block finish. NOTE: implementation is fail-open
     * for safety — critical issues are surfaced to the user, but finish is
     * still allowed if the audit itself errored. Default false.
     */
    blockOnCritical?: boolean;
  };
  /**
   * Optional task state schema. When declared and autoCheckpoint is true,
   * the framework persists skill state to disk so long tasks can resume.
   * Schema is owned by the skill — framework does not validate fields.
   */
  taskStateSchema?: {
    /** Field declarations (informational; framework does not enforce types). */
    fields?: Record<string, "string" | "number" | "array" | "object">;
    /**
     * Whether to auto-persist state to disk on each agent step. Default false.
     * When false, the framework does nothing — skill manages its own state
     * via write_file/read_file if needed.
     */
    autoCheckpoint?: boolean;
  };
  /** Test scenarios for validating skill behavior */
  testScenarios?: Record<string, unknown>[];
  /** Source of the skill. Default: 'manual' */
  source?: string;
  /** Plugin ID for plugin-sourced skills */
  pluginId?: string | null;
  /** SkillHub slug for hub-installed skills */
  hubSlug?: string | null;
  /** SkillHub URL for hub-installed skills */
  hubUrl?: string | null;
  /** Keywords/patterns for automatic skill matching */
  triggers?: string[];
  /** Requirements for skill to function */
  requires?: Record<string, unknown>;
  /** Tags for categorization */
  tags?: string[];
  /** Installation instructions */
  install?: Record<string, unknown>[];
  /** External URL */
  homepage?: string | null;
  /** Version */
  version?: string | null;
  /** Author */
  author?: string | null;
  /** Emoji icon */
  emoji?: string | null;
  /** 技能多文件包目录（dataDir 相对路径，如 "skills/{id}"）；null = 无包 */
  packageDir?: string | null;
  /** 包文件数（skill packages M3）：上传/删除端点维护；null = 未持久化（存量行），读侧 walk 兜底 */
  packageFileCount?: number | null;
  /** 租户键（SEC-003 M2）：= orgId，缺省 'default-user'。 */
  tenantId?: string | null;
}

/** Data for updating an existing agent skill. */
export interface UpdateAgentSkill {
  name?: string;
  description?: string;
  prompt?: string;
  tools?: string[];
  modelRole?: string;
  isActive?: boolean;
  /** Anti-hallucination strictness level (e.g. "strict", "moderate", "none") */
  antiHallucinationLevel?: string;
  /** Optional finish-time verification gate (see NewAgentSkill for details). */
  preFinishVerification?: {
    auditSkill: string;
    minScore?: number;
    blockOnCritical?: boolean;
  };
  /** Optional task state schema (see NewAgentSkill for details). */
  taskStateSchema?: {
    fields?: Record<string, "string" | "number" | "array" | "object">;
    autoCheckpoint?: boolean;
  };
  /** Test scenarios for validating skill behavior */
  testScenarios?: Record<string, unknown>[];
  source?: string;
  pluginId?: string | null;
  hubSlug?: string | null;
  hubUrl?: string | null;
  /** Keywords/patterns for automatic skill matching */
  triggers?: string[];
  /** Requirements */
  requires?: Record<string, unknown>;
  /** Tags */
  tags?: string[];
  /** Installation instructions */
  install?: Record<string, unknown>[];
  /** External URL */
  homepage?: string | null;
  /** Version */
  version?: string | null;
  /** Author */
  author?: string | null;
  /** Emoji icon */
  emoji?: string | null;
  /** 技能多文件包目录（dataDir 相对路径，如 "skills/{id}"）；null = 无包 */
  packageDir?: string | null;
  /** 包文件数（skill packages M3）：上传/删除端点维护；null = 未持久化（存量行），读侧 walk 兜底 */
  packageFileCount?: number | null;
  /** 租户键（SEC-003 M2）：= orgId，缺省 'default-user'。 */
  tenantId?: string | null;
}

// ---------------------------------------------------------------------------
// Repository Interfaces — Agent Skills
// ---------------------------------------------------------------------------

/** CRUD for user-defined agent skills. */
export interface AgentSkillRepo {
  create(data: NewAgentSkill): Promise<AgentSkill>;
  get(id: string): Promise<AgentSkill | undefined>;
  getByName(name: string): Promise<AgentSkill | undefined>;
  /** Get a skill by name AND source. Returns undefined if not found. */
  getByNameAndSource(name: string, source: string): Promise<AgentSkill | undefined>;
  /** Get all skills with a given source. */
  listBySource(source: string): Promise<AgentSkill[]>;
  /** Get all skills matching a name, across all sources. */
  listByName(name: string): Promise<AgentSkill[]>;
  list(): Promise<AgentSkill[]>;
  listActive(): Promise<AgentSkill[]>;
  update(id: string, data: UpdateAgentSkill): Promise<AgentSkill | undefined>;
  delete(id: string): Promise<boolean>;
}

// ---------------------------------------------------------------------------
// Repository Interfaces — Audit Log (SEC-002)
// ---------------------------------------------------------------------------

export interface AuditLogEntry {
  id?: string;
  userId: string;
  actorName: string;
  /** 动作类型：'mcp.register' | 'hook.update' | 'plugin.install' | ... */
  action: string;
  /** 操作对象：server id / settings key / 插件 dirPath */
  target: string;
  /** 内容级明细（命令全文、args、env 键名列表——env 的值脱敏只留键名） */
  detail: Record<string, unknown>;
  orgId?: string | null;
  createdAt?: string;
}

export interface AuditLogRepo {
  insert(entry: AuditLogEntry): Promise<AuditLogEntry>;
  /** 最近审计条目；orgId 给定时按组织过滤（SEC-002 M2 admin 审计列表）。 */
  listRecent(limit?: number, orgId?: string): Promise<AuditLogEntry[]>;
}

// ---------------------------------------------------------------------------
// Repository Interfaces — Extension Requests (R5 capability recovery)
// ---------------------------------------------------------------------------

export interface ExtensionRequest { id: string; kind: "mcp_stdio" | "plugin"; payload: unknown;
  status: "pending" | "approved" | "denied"; tenantId: string; requestedBy: string; requestedByName: string | null;
  decidedBy: string | null; decidedAt: string | null; createdAt: string; }
export interface NewExtensionRequest { kind: "mcp_stdio" | "plugin"; payload: unknown; tenantId: string; requestedBy: string; requestedByName?: string | null; }
export interface ExtensionRequestRepo {
  create(r: NewExtensionRequest): Promise<ExtensionRequest>;
  listForTenant(tenantId: string): Promise<ExtensionRequest[]>;
  listAll(status?: "pending" | "approved" | "denied"): Promise<ExtensionRequest[]>;
  get(id: string): Promise<ExtensionRequest | null>;
  decide(id: string, status: "approved" | "denied", decidedBy: string): Promise<ExtensionRequest | null>;
  /** 回滚一次已落座的审批（status→pending，decided_by/decided_at 清空）。approve 执行失败时由 admin 路由调用。 */
  reset(id: string): Promise<ExtensionRequest | null>;
}
