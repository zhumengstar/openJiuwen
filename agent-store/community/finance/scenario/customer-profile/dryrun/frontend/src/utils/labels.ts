// 业务编码 → 中文文案映射：
// 主要业务标签/状态/原因显示中文；原始编码保留在 tooltip/诊断中，不删除编码本身。

// 意图主题（与后端 extraction.TOPIC_LEXICON 对齐）
const INTENT_TOPIC_LABELS: Record<string, string> = {
  education_fund: '教育金',
  retirement: '退休养老',
  loan: '贷款融资',
  wealth: '财富配置'
}

// 状态键（intent:<topic> → 中文需求名）
export function stateKeyLabel(key: string): string {
  if (key.startsWith('intent:')) {
    const topic = key.slice('intent:'.length)
    return `${INTENT_TOPIC_LABELS[topic] ?? topic}需求`
  }
  return key
}

// 标签层级（StateDTO.state_type）
export function stateTypeLabel(t: string): string {
  const map: Record<string, string> = { intent: '意图', behavior: '行为', attribute: '属性' }
  return map[t] ?? t
}

// 状态生命周期（StateStatus：active ≠ confirmed）
export function stateStatusLabel(s: string): string {
  const map: Record<string, string> = {
    active: '有效',
    review_due: '待复核',
    revoked: '已撤回',
    expired: '已到期',
    corrected: '已更正'
  }
  return map[s] ?? s
}

// 核验维度（VerificationStatus，独立于生命周期）
export function verificationLabel(v: string): string {
  const map: Record<string, string> = {
    unverified: '未核验',
    inferred_valid: '推断有效',
    confirmed: '已确认',
    verified: '已核验',
    unknown: '未知'
  }
  return map[v] ?? v
}

// 归约/重算原因编码（reducer/recompute 决策 reason）
const REASON_LABELS: Record<string, string> = {
  same_time_conflicting_sources_unknown_order: '同时点冲突且来源顺序未知，转待复核',
  proven_misderivation_not_customer_cancellation: '已证实为误推导，非客户撤销',
  valid_window_elapsed: '有效窗口已过期',
  no_relevant_change: '无相关变化，维持原状态',
  third_party_not_self: '第三方提及，非客户本人表达',
  third_party_report_not_self_need: '第三方转述，非客户本人需求',
  blocked_by_negative_watermark: '被负向水位线阻断，不作恢复',
  no_evidence_of_withdrawal: '无撤回证据',
  presentation_rejected_not_withdrawal: '拒绝产品介绍不构成需求撤回',
  uncertain_change_requires_review: '变化不确定，需人工复核',
  condition_unproven_no_current_change: '条件未证实，无当前变化',
  earlier_withdrawal_does_not_override_later_recovery: '早前撤回不覆盖其后的恢复',
  explicit_customer_withdrawal: '客户明确撤回',
  unknown_evidence_time: '证据时间未知，拒绝裁决',
  positive_assertion_inferred_valid: '正向断言，推断有效',
  state_ttl_elapsed: '状态有效期（TTL）已过',
  customer_level_no_event: '客户级无事件'
}

export function reasonLabel(reason: string): string {
  if (!reason) return reason
  if (REASON_LABELS[reason]) return REASON_LABELS[reason]
  // metrics 复合标记："recurrence: <reason>"
  const m = reason.match(/^recurrence:\s*(.+)$/)
  if (m) return `复发：${REASON_LABELS[m[1]] ?? m[1]}`
  return reason
}
