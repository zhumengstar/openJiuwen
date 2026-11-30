// 类型化 API 契约（与后端共享 DTO 对应）
export interface StatusResponse {
  app: { version: string; build: string; commit: string; schema: number; derivation: number }
  sdk: { openjiuwen: string; jiuwen_memory: string; agent_mode: string }
  llm_health: {
    configured: boolean
    state: string
    model: string
    provider_fingerprint: string
    samples_last_1h: { ok: number; failed: number }
    // 当前指纹最近一次成功/provider 故障时间（不限窗口），null 表示从未
    last_success_at: string | null
    last_provider_failure_at: string | null
    note: string
  }
  memory: { mode: string; sdk_available: boolean; degraded: boolean; note: string }
  auth: { actor: string; roles: string[] }
}

export interface CustomerBrief {
  id: string
  name: string
  city: string | null
  tier: string | null
  risk_level: string | null
  owner: string
  aum: string | null
  aum_currency: string | null
  aum_data_date: string | null
}

export interface StateItem {
  state_id: string
  state_type: string
  state_key: string
  value: Record<string, unknown>
  status: string
  verification: string
  confidence: number | null
  evidence_ids: string[]
  valid_from: string | null
  valid_to: string | null
  // 状态提交（计算成功）时间；与查询视角 as_of 分开（三时钟）
  created_at: string | null
  display_from: string | null
  display_to: string | null
  reason: string
  // 后端当前裁决标记（同 key 最新提交为权威且当前可消费）；
  // null=旧后端未提供，前端退回 status+窗口推断（兼容）
  is_current_effective: boolean | null
}

export interface StateQueryResult {
  customer_id: string
  as_of: string | null
  policy_version: string
  derivation_version: number
  scope: string
  includes_history: boolean
  pruned: string[]
  coverage: Record<string, number>
  states: StateItem[]
  notes: string[]
}

export interface Customer360 {
  fact: Record<string, unknown>
  states: StateQueryResult
  relations: Array<Record<string, unknown>>
  metrics: Record<string, any>
  nba: Array<Record<string, any>>
  actions: Array<Record<string, any>>
  evidence: Array<{ id: string; source: string; quote: string; occurred_at: string | null; verified: boolean }>
  pruned: string[]
}

export interface ActionItem {
  id: string
  customer_id: string
  title: string
  action_type: string
  status: string
  owner: string
  priority: string
  drill: boolean
  required: string[]
  alternatives: string[][]
  basis: Array<Record<string, unknown>>
  product: string
  target_product: string
  policy_id: string
  policy_version: number | null
  threshold: string | null
  due_at: string | null
  sla_hours: number | null
  overdue: boolean
  review_required: boolean
  basis_changed: boolean
  revision: number
  /** 可理解禁用原因（空=可正常执行；同意撤回/依据变化） */
  blocked_reason?: string
}

/** AG-UI 协议标准事件（扁平字段；type 为 SCREAMING_SNAKE_CASE 枚举） */
export interface AgUiEvent {
  type: string
  timestamp?: number
  metadata?: Record<string, unknown>
  /** 文本消息三段式 */
  messageId?: string
  role?: string
  delta?: string
  /** 工具调用生命周期 */
  toolCallId?: string
  toolCallName?: string
  content?: string
  /** run 生命周期 */
  threadId?: string
  runId?: string
  message?: string
  /** CUSTOM 扩展 */
  name?: string
  value?: unknown
}

// ---- 业务呈现层契约 ----

/** 360 业务摘要：确定性摘要 + 逐条断言溯源 */
export interface BusinessSummaryResponse {
  customer_id: string
  summary_text: string
  assertions: Array<{
    state_id: string
    state_type: string
    state_key: string
    label: string
    verification_status: string
    valid_from: string | null
    valid_to: string | null
    subject_id: string
    evidence_ids: string[]
    stale: boolean
  }>
  method_version: string
  policy_version: string
  as_of: string | null
  generated_at: string
  verification_note: string
}

/** 评分解释：确定性因子分解。缺官方分层/风险等级时 value=null（不可计算，不采用默认分） */
export interface ScoreExplainResponse {
  customer_id: string
  score_type: string
  scale: string
  value: string | null
  factors: Array<{ code: string; label: string; contribution: string; missing: boolean }>
  missing_fields: string[]
  method_version: string
  as_of: string | null
  generated_at: string
  note: string
}

/** 行为时间线：三时间保留 + 未知发生时间单列 + 游标分页 */
export interface TimelineResponse {
  customer_id: string
  items: Array<{
    event_id: string
    event_type: string
    source_namespace: string
    raw_text: string
    occurred_at: string | null
    received_at: string | null
    state_valid_from: string | null
    speaker: string
    synthetic: boolean
    amount: string | null
    currency: string
    product: string
  }>
  unknown_occurred: Array<{
    event_id: string
    event_type: string
    source_namespace: string
    raw_text: string
    received_at: string | null
    speaker: string
    synthetic: boolean
  }>
  unknown_occurred_note: string
  next_cursor: string | null
  has_more: boolean
  as_of: string | null
  generated_at: string
}

/** 事件结果 State 变化面板 */
export interface EventStateChanges {
  before_count: number
  after_count: number
  changes: Array<{
    state_key: string
    change: string
    from: Record<string, unknown> | null
    to: Record<string, unknown> | null
  }>
  unchanged_reason: string
}
