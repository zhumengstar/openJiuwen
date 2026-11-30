<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ApiError, api, errText } from '@/api/client'
import { useSession } from '@/stores/session'
import { stateKeyLabel } from '@/utils/labels'

const session = useSession()
const section = ref('tags')

// 六分区（对齐原版 z3e：tags/audit/events/identity/metrics/relations，无「规则政策」）
const sections = [
  { value: 'tags', label: '🏷️ 标签目录' },
  { value: 'audit', label: '🧾 审计日志' },
  { value: 'events', label: '📋 领域事件' },
  { value: 'identity', label: '🔗 身份图谱' },
  { value: 'metrics', label: '📊 系统监控' },
  { value: 'relations', label: '🧩 关系治理' }
]

const isAdmin = computed(() => session.roles.includes('admin'))

// 数据
const catalog = ref<Record<string, any> | null>(null)
const metrics = ref<Record<string, any> | null>(null)
const metricsError = ref('')
const audit = ref<Array<Record<string, any>>>([])
const auditVerify = ref<Record<string, any> | null>(null)
const domainEvents = ref<Array<Record<string, any>>>([])
const claims = ref<Array<Record<string, any>>>([])
const consents = ref<Array<Record<string, any>>>([])
const predicates = ref<Array<Record<string, any>>>([])
const subjects = ref<Array<Record<string, any>>>([])
const merges = ref<Array<Record<string, any>>>([])
const error = ref('')

// 专业协作方与转介包（专业方准入/冲突/缺项/转介预览）
const parties = ref<Array<Record<string, any>>>([])
const packs = ref<Array<Record<string, any>>>([])
const partyVisible = ref(false)
const partyBusy = ref(false)
const partyForm = ref({
  name: '',
  profession: '',
  qualification_ref_id: '',
  qualification_valid_to: '',
  case_scope: '',
  purpose: 'customer_service'
})
const packVisible = ref(false)
const packBusy = ref(false)
const packForm = ref({ party_id: '', customer_id: '', case_ref: '', purpose: 'customer_service' })
const packResult = ref<Record<string, any> | null>(null)
const canGovernParty = computed(() => session.roles.some((r) => ['lead', 'admin'].includes(r)))
const canUseParty = computed(() => session.roles.some((r) => ['rm', 'lead', 'admin'].includes(r)))

const partyStatusName = (s: string): string =>
  ({ pending: '待准入', admitted: '已准入', suspended: '已暂停', rejected: '已拒绝', expired: '已过期' })[s] ?? s
const partyStatusTag = (s: string): 'success' | 'warning' | 'info' | 'danger' =>
  ({ pending: 'warning', admitted: 'success', suspended: 'danger', rejected: 'info', expired: 'info' })[s] as
    'success' | 'warning' | 'info' | 'danger' ?? 'info'
const conflictName = (s: string): string => ({ none: '无冲突', pending_review: '待澄清', conflicted: '有冲突' })[s] ?? s

function openParty() {
  partyForm.value = { name: '', profession: '', qualification_ref_id: '', qualification_valid_to: '', case_scope: '', purpose: 'customer_service' }
  partyVisible.value = true
}

async function doParty() {
  partyBusy.value = true
  error.value = ''
  try {
    const qualification_refs = partyForm.value.qualification_ref_id
      ? [{
          ref_id: partyForm.value.qualification_ref_id,
          name: partyForm.value.name,
          ...(partyForm.value.qualification_valid_to ? { valid_to: partyForm.value.qualification_valid_to } : {})
        }]
      : []
    await api.post('/api/professionals/parties', {
      name: partyForm.value.name,
      profession: partyForm.value.profession,
      qualification_refs,
      case_scope: partyForm.value.case_scope,
      purpose: partyForm.value.purpose
    })
    partyVisible.value = false
    await load()
  } catch (e) {
    error.value = errText(e)
  } finally {
    partyBusy.value = false
  }
}

async function partyAdmission(p: Record<string, any>, to_status: string) {
  error.value = ''
  try {
    await api.post(`/api/professionals/parties/${p.party_id}/admission`, {
      to_status,
      valid_months: 12,
      reviewer_note: `UI ${to_status}`
    })
    await load()
  } catch (e) {
    error.value = errText(e)
  }
}

async function partyConflict(p: Record<string, any>, conflict_status: string) {
  error.value = ''
  try {
    await api.post(`/api/professionals/parties/${p.party_id}/conflict`, { conflict_status })
    await load()
  } catch (e) {
    error.value = errText(e)
  }
}

function openPack(party?: Record<string, any>) {
  packForm.value = { party_id: String(party?.party_id ?? ''), customer_id: '', case_ref: '', purpose: String(party?.purpose ?? 'customer_service') }
  packResult.value = null
  packVisible.value = true
}

async function doPack() {
  packBusy.value = true
  packResult.value = null
  try {
    packResult.value = await api.post('/api/professionals/referral-packs', { ...packForm.value })
  } catch (e) {
    error.value = errText(e)
  } finally {
    packBusy.value = false
  }
}

// 过滤器
const auditAction = ref('')
const auditTrace = ref('')
const eventType = ref('')
const eventSubject = ref('')

// 身份解析
const idType = ref('phone')
const idValue = ref('')
const idBusy = ref(false)
const idResult = ref<Record<string, any> | null>(null)

// 同意撤回对话框
const revokeTarget = ref<Record<string, any> | null>(null)
const revokeReason = ref('')
const revokeBusy = ref(false)

// 主张核验过滤
const claimFilter = ref('all')

// 领域事件类型文案（对齐原版 ie）
const eventNames: Record<string, string> = {
  RelationshipVerified: '关系核验通过',
  RelationshipDisputed: '关系发起争议',
  RelationshipExpired: '关系到期失效',
  RelationshipRetracted: '关系已撤回',
  ConsentCreated: '同意登记',
  ConsentGranted: '同意确认生效',
  ConsentExpired: '同意自然到期',
  ConsentRevoked: '同意已撤销',
  EntityMerged: '主体合并',
  EntityMergeReverted: '主体合并回退',
  OwnershipChanged: '持股关系变更',
  HouseholdMembershipChanged: '家庭成员关系变更'
}
const eventTypeColor: Record<string, string> = {
  RelationshipVerified: 'success',
  RelationshipDisputed: 'danger',
  RelationshipExpired: 'warning',
  RelationshipRetracted: 'info',
  ConsentCreated: 'info',
  ConsentGranted: 'success',
  ConsentExpired: 'warning',
  ConsentRevoked: 'danger',
  EntityMerged: 'warning',
  EntityMergeReverted: 'info',
  OwnershipChanged: 'primary',
  HouseholdMembershipChanged: 'primary'
}

// 审计动作文案（对齐原版 W）
const actionNames: Record<string, string> = {
  agent_tool_call: '智能体工具调用',
  view: '详情查看',
  event_add: '事件接入',
  conversation_add: '对话接入',
  refresh_all: '全量刷新',
  segment: '客群圈选',
  activate: '渠道激活',
  merge: '身份合并',
  merge_preview: '合并预览',
  merge_approve: '合并复核',
  status: '状态流转'
}
const actionColor = (a: string): string =>
  ({ agent_tool_call: 'warning', event_add: 'success', activate: 'warning', merge: 'danger', merge_preview: 'info', merge_approve: 'warning', status: 'info', segment: 'info' })[a] ?? 'info'

// 同意范围文案（对齐原版 g()）
const scopeName = (s: string): string =>
  ({ asset_view: '资产可视', info_share: '信息共享', referral: '转介', marketing: '营销触达' })[s] ?? s ?? '—'
const consentColor = (s: string): string =>
  ({ PENDING_CONFIRMATION: 'warning', ACTIVE: 'success', REVOKED: 'info' })[s] ?? 'info'
const consentName = (s: string): string =>
  ({ PENDING_CONFIRMATION: '待确认', ACTIVE: '生效中', REVOKED: '已撤销' })[s] ?? s ?? '—'

// 合并状态文案（对齐原版 ke）
const mergeNames: Record<string, string> = {
  draft: '待复核',
  approved_1: '一审通过',
  approved_2: '双审通过',
  executed: '已执行',
  rejected: '已驳回',
  reverted: '已撤销'
}
const mergeColor = (s: string): string =>
  ({ draft: 'info', approved_1: 'warning', approved_2: 'success', executed: 'danger', rejected: 'info', reverted: 'info' })[s] ?? 'info'

function statusTagType(s: string): 'success' | 'warning' | 'danger' | 'info' | 'primary' {
  const v = String(s).toLowerCase()
  if (['active', 'verified', 'succeeded', 'granted', 'ok', 'published'].includes(v)) return 'success'
  if (['pending', 'pending_verification', 'inferred_valid', 'draft', 'approved_1'].includes(v)) return 'primary'
  if (['disputed', 'failed', 'dead', 'revoked', 'rejected'].includes(v)) return 'danger'
  return 'warning'
}

// 主张状态文案
const claimStatusName = (s: string): string =>
  ({ DRAFT: '草稿', PENDING_VERIFICATION: '待核验', ACTIVE: '已生效', DISPUTED: '争议中', RETRACTED: '已撤销', REJECTED: '已驳回', SUPERSEDED: '已取代', EXPIRED: '已过期' })[s] ?? s

// 分区副标题（对齐原版 z 计算属性）
const sectionHint = computed(() => {
  const tags = catalog.value?.tags ?? []
  return {
    tags: `标签资产 ${tags.length} 个 · 目录无法识别 ${Number(catalog.value?.counts?.unregistered_tags ?? 0)}`,
    audit: `合规审计 ${audit.value.length} 条（写操作全记录，敏感读留痕）`,
    events: `领域事件 ${domainEvents.value.length} 条（治理操作事件流——指标/图谱/摘要/索引/缓存五处派生数据同步收缩的传播源）`,
    identity: `OneID 身份图谱 · 合并留痕 ${merges.value.length} 条`,
    metrics: '系统健康度指标（错误率 / 认证 / 工具成功率 / 新鲜度 / 积压）',
    relations: '关系治理工作台（主张核验队列 / 同意管理 / 疑似重复主体）'
  }[section.value]
})

const canAudit = computed(() =>
  session.roles.some((r) => ['auditor', 'admin', 'lead'].includes(r))
)

// ---- 谓词目录生命周期（candidate → active → retired）----
const canGovernPred = computed(() => session.roles.some((r) => ['lead', 'admin'].includes(r)))
const canProposePred = computed(() => session.roles.some((r) => ['rm', 'lead', 'admin'].includes(r)))

const predStatusName = (s: string): string =>
  ({ candidate: '待审批', active: '在用', retired: '已退役' })[s] ?? s
const PRED_STATUS_TAG: Record<string, 'primary' | 'success' | 'info'> = {
  candidate: 'primary',
  active: 'success',
  retired: 'info'
}
const predStatusTag = (s: string): 'primary' | 'success' | 'info' => PRED_STATUS_TAG[s] ?? 'info'

async function predicateAction(p: Record<string, any>, action: 'approve' | 'retire') {
  error.value = ''
  try {
    if (action === 'approve') {
      await api.post(`/api/v2/predicates/${p.id}/approve`)
      await load()
    } else {
      askRetire(p)
    }
  } catch (e) {
    error.value = errText(e)
  }
}

// 退役对话框：无在用主张直接退役；409 时展示影响面，勾选 force 后重试
const retireTarget = ref<Record<string, any> | null>(null)
const retireForce = ref(false)
const retireNote = ref('')
const retireBusy = ref(false)

function askRetire(p: Record<string, any>) {
  retireTarget.value = p
  retireForce.value = false
  retireNote.value = ''
}

async function doRetire() {
  if (!retireTarget.value) return
  retireBusy.value = true
  try {
    await api.post(`/api/v2/predicates/${retireTarget.value.id}/retire`, { force: retireForce.value })
    retireTarget.value = null
    await load()
  } catch (e) {
    if (e instanceof ApiError && e.status === 409) {
      retireNote.value = e.message
    } else {
      error.value = errText(e)
    }
  } finally {
    retireBusy.value = false
  }
}

// 注册对话框：登记 candidate，审批后才可用于新主张
const registerVisible = ref(false)
const registerBusy = ref(false)
const registerForm = ref({
  predicate: '',
  label_cn: '',
  sensitivity: 'low',
  requires_evidence: true,
  requires_verification: false,
  ttl_hours: null as number | null
})

function openRegister() {
  registerForm.value = {
    predicate: '',
    label_cn: '',
    sensitivity: 'low',
    requires_evidence: true,
    requires_verification: false,
    ttl_hours: null
  }
  registerVisible.value = true
}

async function doRegister() {
  registerBusy.value = true
  error.value = ''
  try {
    await api.post('/api/v2/predicates', registerForm.value)
    registerVisible.value = false
    await load()
  } catch (e) {
    error.value = errText(e)
  } finally {
    registerBusy.value = false
  }
}

// ---- 规则政策生命周期（candidate → active → retired）----
const rules = ref<Array<Record<string, any>>>([])
const canGovernRule = computed(() => session.roles.some((r) => ['lead', 'admin'].includes(r)))

const RULE_STATUS_TYPE: Record<string, 'success' | 'warning' | 'info'> = {
  candidate: 'warning',
  active: 'success',
  retired: 'info'
}
const ruleStatusTag = (s: string): 'success' | 'warning' | 'info' => RULE_STATUS_TYPE[s] ?? 'info'
const ruleStatusName = (s: string): string =>
  ({ candidate: '待审批', active: '在用', retired: '已退役' })[s] ?? s

// 规则退役对话框：唯一 active 需 409 影响面 + force 二次决策（对齐谓词/标签退役模式）
const ruleRetireTarget = ref<Record<string, any> | null>(null)
const ruleRetireForce = ref(false)
const ruleRetireNote = ref('')
const ruleRetireBusy = ref(false)

function askRuleRetire(r: Record<string, any>) {
  ruleRetireTarget.value = r
  ruleRetireForce.value = false
  ruleRetireNote.value = ''
}

async function doRuleRetire() {
  if (!ruleRetireTarget.value) return
  ruleRetireBusy.value = true
  try {
    await api.post(`/api/rules/${ruleRetireTarget.value.id}/retire`, { force: ruleRetireForce.value })
    ruleRetireTarget.value = null
    await load()
  } catch (e) {
    if (e instanceof ApiError && e.status === 409) {
      ruleRetireNote.value = e.message
    } else {
      error.value = errText(e)
    }
  } finally {
    ruleRetireBusy.value = false
  }
}

async function ruleAction(r: Record<string, any>, action: 'activate' | 'retire') {
  error.value = ''
  try {
    if (action === 'activate') {
      await api.post(`/api/rules/${r.id}/activate`)
      await load()
    } else {
      askRuleRetire(r)
    }
  } catch (e) {
    error.value = errText(e)
  }
}

async function load() {
  error.value = ''
  metricsError.value = ''
  const safe = async <T>(fn: () => Promise<T>, fallback: T): Promise<T> => {
    try {
      return await fn()
    } catch {
      return fallback
    }
  }
  catalog.value = await safe(() => api.get('/api/catalog'), null)
  try {
    metrics.value = await api.get('/api/metrics')
  } catch {
    metrics.value = null
  }
  if (canAudit.value) {
    audit.value = (await safe(() => api.get<{ items: any[] }>('/api/audit'), { items: [] })).items
    auditVerify.value = await safe(() => api.get('/api/audit/verify'), null)
  }
  domainEvents.value = (await safe(() => api.get<{ items: any[] }>('/api/v2/domain-events'), { items: [] })).items
  claims.value = (await safe(() => api.get<{ items: any[] }>('/api/v2/relationship-claims'), { items: [] })).items
  consents.value = (await safe(() => api.get<{ items: any[] }>('/api/v2/consents'), { items: [] })).items
  predicates.value = (await safe(() => api.get<{ items: any[] }>('/api/v2/predicates'), { items: [] })).items
  subjects.value = (await safe(() => api.get<{ items: any[] }>('/api/v2/subjects'), { items: [] })).items
  merges.value = (await safe(() => api.get<{ items: any[] }>('/api/identity/merges'), { items: [] })).items
  // 治理队列统计（draft/pending/overdue/disputed/active 分列，lead 范围内）
  queueStats.value = await safe(() => api.get('/api/v2/relationship-claims/queue-stats'), null)
  // 规则政策目录（含历史版本，激活/退役操作按 lead/admin 审批）
  rules.value = (await safe(() => api.get<{ items: any[] }>('/api/rules'), { items: [] })).items
  // 专业协作方与转介包（关系治理分区内呈现）
  parties.value = (await safe(() => api.get<{ items: any[] }>('/api/professionals/parties'), { items: [] })).items
  packs.value = (await safe(() => api.get<{ items: any[] }>('/api/professionals/referral-packs'), { items: [] })).items
}

async function verifyAudit() {
  try {
    const resp = await api.get<Record<string, any>>('/api/audit/verify')
    auditVerify.value = resp
  } catch (e) {
    error.value = errText(e)
  }
}

// ---- 标签治理注册表（继承缺口收口）----
const canGovernTag = computed(() => session.roles.some((r) => ['lead', 'admin'].includes(r)))
const canProposeTag = computed(() => session.roles.some((r) => ['rm', 'lead', 'admin'].includes(r)))

const tagStatusName = (s: string): string =>
  ({ candidate: '待审批', active: '在用', retired: '已退役', unregistered: '未登记' })[s] ?? s
const TAG_STATUS_TYPE: Record<string, 'success' | 'warning' | 'info' | 'danger'> = {
  candidate: 'warning',
  active: 'success',
  retired: 'info',
  unregistered: 'danger'
}
const tagStatusTag = (s: string): 'success' | 'warning' | 'info' | 'danger' => TAG_STATUS_TYPE[s] ?? 'info'
const tagDisplayName = (t: Record<string, any>): string =>
  String(t.label_cn || '') || stateKeyLabel(String(t.tag))

async function tagAction(t: Record<string, any>, action: 'activate' | 'retire' | 'merge') {
  error.value = ''
  // 标签退役改走对话框路径——在用 State 引用时 409 展示影响面，
  // 勾选 force 二次决策后才强制退役（对齐谓词退役模式）
  if (action === 'merge') {
    mergeTagTarget.value = t
    mergeIntoId.value = ''
  } else if (action === 'retire') {
    askTagRetire(t)
  } else {
    try {
      await api.post(`/api/v2/tags/${t.id}/${action}`)
      await load()
    } catch (e) {
      error.value = errText(e)
    }
  }
}

const tagRetireTarget = ref<Record<string, any> | null>(null)
const tagRetireForce = ref(false)
const tagRetireNote = ref('')
const tagRetireBusy = ref(false)

function askTagRetire(t: Record<string, any>) {
  tagRetireTarget.value = t
  tagRetireForce.value = false
  tagRetireNote.value = ''
}

async function doTagRetire() {
  if (!tagRetireTarget.value) return
  tagRetireBusy.value = true
  error.value = ''
  try {
    await api.post(`/api/v2/tags/${tagRetireTarget.value.id}/retire`, { force: tagRetireForce.value })
    tagRetireTarget.value = null
    await load()
  } catch (e) {
    if (e instanceof ApiError && e.status === 409) {
      tagRetireNote.value = e.message
    } else {
      error.value = errText(e)
    }
  } finally {
    tagRetireBusy.value = false
  }
}

const mergeTagTarget = ref<Record<string, any> | null>(null)
const mergeIntoId = ref('')
const mergeBusy = ref(false)
const mergeTargetOptions = computed(() =>
  (catalog.value?.tags ?? []).filter(
    (t: Record<string, any>) => t.status === 'active' && t.id && t.id !== mergeTagTarget.value?.id
  )
)

async function doMergeTag() {
  if (!mergeTagTarget.value || !mergeIntoId.value) return
  mergeBusy.value = true
  error.value = ''
  try {
    await api.post(`/api/v2/tags/${mergeTagTarget.value.id}/merge`, { target_id: mergeIntoId.value })
    mergeTagTarget.value = null
    await load()
  } catch (e) {
    error.value = errText(e)
  } finally {
    mergeBusy.value = false
  }
}

const tagRegisterVisible = ref(false)
const tagRegisterBusy = ref(false)
const tagRegisterForm = ref({
  tag: '',
  label_cn: '',
  definition: '',
  owner: '',
  ttl_hours: null as number | null,
  requires_evidence: true,
  requires_verification: false
})

function openTagRegister(pre?: Record<string, any>) {
  tagRegisterForm.value = {
    tag: String(pre?.tag ?? ''),
    label_cn: '',
    definition: '',
    owner: session.actor ?? '',
    ttl_hours: null,
    requires_evidence: true,
    requires_verification: false
  }
  tagRegisterVisible.value = true
}

async function doTagRegister() {
  tagRegisterBusy.value = true
  error.value = ''
  try {
    await api.post('/api/v2/tags', tagRegisterForm.value)
    tagRegisterVisible.value = false
    await load()
  } catch (e) {
    error.value = errText(e)
  } finally {
    tagRegisterBusy.value = false
  }
}

// ---- 主张操作 ----
async function claimAction(c: Record<string, any>, action: 'submit' | 'verify' | 'dispute' | 'retract') {
  try {
    if (action === 'submit') {
      await api.post(`/api/v2/relationship-claims/${c.id}/submit`)
    } else if (action === 'verify') {
      await api.post(`/api/v2/relationship-claims/${c.id}/verify`, { approve: true, reason: '治理中心核验' })
    } else if (action === 'dispute') {
      await api.post(`/api/v2/relationship-claims/${c.id}/dispute`, { reason: '人工争议' })
    } else {
      await api.post(`/api/v2/relationship-claims/${c.id}/retract`, { reason: '人工撤回' })
    }
    await load()
  } catch (e) {
    error.value = errText(e)
  }
}

// ---- 治理接线----
// 治理动作（SLA 扫描/分派/取代）限 lead/admin；队列统计对 lead 按授权范围分列
const canGovernClaim = computed(() => session.roles.some((r) => ['lead', 'admin'].includes(r)))
const queueStats = ref<Record<string, any> | null>(null)
const slaScanBusy = ref(false)
const slaScanResult = ref('')

async function doSlaScan() {
  slaScanBusy.value = true
  slaScanResult.value = ''
  error.value = ''
  try {
    const r = await api.post<Record<string, any>>('/api/v2/relationship-claims/sla-scan')
    slaScanResult.value = `本次扫描待核验 ${r.scanned} 条，升级 ${r.escalated} 条（SLA ${r.sla_hours}h，范围内口径）`
    await load()
  } catch (e) {
    error.value = errText(e)
  } finally {
    slaScanBusy.value = false
  }
}

// 主张分派：lead/admin 把待核验主张指派给责任 RM
const assignTarget = ref<Record<string, any> | null>(null)
const assignOwner = ref('')
const assignBusy = ref(false)

function askAssign(c: Record<string, any>) {
  assignTarget.value = c
  assignOwner.value = String(c.owner ?? '')
}

async function doAssign() {
  if (!assignTarget.value || !assignOwner.value.trim()) return
  assignBusy.value = true
  error.value = ''
  try {
    await api.post(`/api/v2/relationship-claims/${assignTarget.value.id}/assign`, { owner: assignOwner.value.trim() })
    assignTarget.value = null
    await load()
  } catch (e) {
    error.value = errText(e)
  } finally {
    assignBusy.value = false
  }
}

// 主张队列批量分派闭环——
// 勾选多条可分派主张（DRAFT/PENDING_VERIFICATION/DISPUTED），一次分派给
// 同一责任人；逐条结果合同（assigned/error），单条失败不终止整批。
const batchSel = ref<Record<string, boolean>>({})
const batchOwner = ref('')
const batchBusy = ref(false)
const batchResult = ref('')

const assignableClaims = computed(() =>
  claims.value.filter((c) => ['DRAFT', 'PENDING_VERIFICATION', 'DISPUTED'].includes(c.status))
)
const batchSelCount = computed(
  () => Object.entries(batchSel.value).filter(([id, on]) => on && assignableClaims.value.some((c) => c.id === id)).length
)

function toggleBatchAll(on: boolean) {
  const next: Record<string, boolean> = {}
  if (on) for (const c of assignableClaims.value) next[c.id] = true
  batchSel.value = next
}

async function doAssignBatch() {
  const ids = Object.entries(batchSel.value)
    .filter(([id, on]) => on && assignableClaims.value.some((c) => c.id === id))
    .map(([id]) => id)
  if (!ids.length || !batchOwner.value.trim()) return
  batchBusy.value = true
  batchResult.value = ''
  error.value = ''
  try {
    const r = await api.post<Record<string, any>>('/api/v2/relationship-claims/assign-batch', {
      assignments: ids.map((claim_id) => ({ claim_id, owner: batchOwner.value.trim() })),
    })
    batchResult.value = `共 ${r.total} 条：成功 ${r.assigned} 条，失败 ${r.failed} 条`
    batchSel.value = {}
    await load()
  } catch (e) {
    error.value = errText(e)
  } finally {
    batchBusy.value = false
  }
}

// 关系取代：旧主张 → 同 (subject, predicate) 已核验的新主张，双写须双授权
const supersedeTarget = ref<Record<string, any> | null>(null)
const supersedeBy = ref('')
const supersedeReason = ref('')
const supersedeBusy = ref(false)
const supersedeOptions = computed(() => {
  const t = supersedeTarget.value
  if (!t) return []
  return claims.value.filter(
    (c) => c.id !== t.id && c.subject_id === t.subject_id && c.predicate === t.predicate && c.status === 'ACTIVE'
  )
})

function askSupersede(c: Record<string, any>) {
  supersedeTarget.value = c
  supersedeBy.value = ''
  supersedeReason.value = ''
}

async function doSupersede() {
  if (!supersedeTarget.value || !supersedeBy.value) return
  supersedeBusy.value = true
  error.value = ''
  try {
    await api.post(`/api/v2/relationship-claims/${supersedeTarget.value.id}/supersede`, {
      superseded_by: supersedeBy.value,
      reason: supersedeReason.value.trim() || '治理中心取代纠错'
    })
    supersedeTarget.value = null
    await load()
  } catch (e) {
    error.value = errText(e)
  } finally {
    supersedeBusy.value = false
  }
}

// ---- 同意撤回（对齐原版 p/v：对话框+理由）----
function askRevoke(c: Record<string, any>) {
  revokeTarget.value = c
  revokeReason.value = ''
}

async function doRevoke() {
  if (!revokeTarget.value) return
  revokeBusy.value = true
  try {
    await api.post(`/api/v2/consents/${revokeTarget.value.id}/revoke`)
    revokeTarget.value = null
    await load()
  } catch (e) {
    error.value = errText(e)
  } finally {
    revokeBusy.value = false
  }
}

// ---- 身份解析（对齐原版 de：四渠道选择）----
async function resolveIdentity() {
  if (!idValue.value.trim()) {
    idResult.value = { missed: true }
    return
  }
  idBusy.value = true
  idResult.value = null
  try {
    const all = await api.get<{ items: Array<Record<string, any>> }>('/api/v2/subjects')
    const q = idValue.value.trim().toLowerCase()
    idResult.value = {
      matched: true,
      items: all.items.filter((s) => String(s.id).toLowerCase().includes(q) || String(s.name ?? '').toLowerCase().includes(q))
    }
  } catch (e) {
    error.value = errText(e)
  } finally {
    idBusy.value = false
  }
}

// 过滤后列表
const filteredAudit = computed(() =>
  audit.value.filter((a) => (!auditAction.value || a.action === auditAction.value) && (!auditTrace.value || String(a.id).includes(auditTrace.value) || String(a.target ?? '').includes(auditTrace.value)))
)
const filteredEvents = computed(() =>
  domainEvents.value.filter((e) => !eventType.value || e.type === eventType.value)
)
const filteredClaims = computed(() =>
  claims.value.filter((c) => claimFilter.value === 'all' || (claimFilter.value === 'pending' ? c.status === 'PENDING_VERIFICATION' : c.status === 'ACTIVE'))
)

// 指标派生（对齐原版 mt 卡片口径）
const mTotal = computed(() => Object.values(metrics.value?.counters ?? {}).reduce((a: number, b: any) => a + Number(b), 0))

// LLM 上次成功时间（当前指纹，不限窗口）
const llmLastSuccess = computed(() => {
  const iso = session.status?.llm_health.last_success_at
  return iso ? new Date(iso).toLocaleString('zh-CN', { hour12: false }) : '—'
})

onMounted(load)
</script>

<template>
  <div class="gov-panel">
    <div class="toolbar">
      <el-radio-group v-model="section" size="small" @change="load">
        <el-radio-button v-for="s in sections" :key="s.value" :value="s.value">{{ s.label }}</el-radio-button>
      </el-radio-group>
      <span class="dim">{{ sectionHint }}</span>
      <el-button size="small" @click="load">刷新</el-button>
    </div>

    <el-alert v-if="error" :title="'治理数据加载失败：' + error" type="error" :closable="false" style="margin: 12px 16px 0" show-icon />

    <!-- 🏷️ 标签目录：条目流 + 注册表 -->
    <div v-if="section === 'tags'" class="list">
      <div v-for="t in catalog?.tags ?? []" :key="t.tag" class="tg" :class="{ unreg: t.status === 'unregistered' }">
        <div class="tg-head">
          <b>{{ tagDisplayName(t) }}</b>
          <span class="dim">{{ t.tag }}</span>
          <el-tag size="small" effect="plain" :type="tagStatusTag(t.status)">{{ tagStatusName(t.status) }}</el-tag>
          <span class="spacer" />
          <span class="tg-use">权限内命中 {{ t.customers ?? 0 }} 客户</span>
        </div>
        <div class="tg-def">{{ t.definition || (t.status === 'unregistered' ? '目录无法识别该标签（未登记，待治理）' : '暂无定义说明') }}</div>
        <div class="tg-meta">
          <span>命名空间：{{ t.namespace || t.kind || '—' }}</span>
          <span>类型：{{ t.kind ?? 'intent' }}</span>
          <span>时效：{{ t.ttl_hours != null ? t.ttl_hours + ' 小时' : '—' }}</span>
        </div>
        <div class="tg-meta tg-policy">
          <span>证据：{{ t.requires_evidence === false ? '不强制' : '必填' }}</span>
          <span>核验：{{ t.requires_verification ? '需要' : '不需要' }}</span>
          <span>责任人：{{ t.owner || '待指定' }}</span>
          <span>治理版本：v{{ t.version ?? 0 }}</span>
          <span v-if="t.merged_into">并入：{{ t.merged_into }}</span>
        </div>
        <!-- 标签资产卡业务说明（置信含义/计算口径） -->
        <div class="tg-meta tg-policy">
          <span>置信含义：{{ t.confidence_note ?? '—' }}</span>
          <span>计算口径：{{ t.calc_note ?? '—' }}</span>
        </div>
      </div>
      <p v-if="catalog?.counting_note" class="small muted" style="margin: 6px 0 0">{{ catalog.counting_note }}</p>
      <el-empty v-if="!(catalog?.tags ?? []).length" description="暂无标签数据" :image-size="80" />

      <div class="rg-title">标签治理注册表<span class="dim">（candidate → active → retired / merged）</span></div>
      <p v-if="canProposeTag" class="small muted" style="margin: 4px 0 8px">
        <el-button size="small" type="primary" plain @click="openTagRegister()">注册标签</el-button>
        注册进入 candidate，经 lead/admin 审批激活；退役/并入留痕不删除。
      </p>
      <div v-for="t in catalog?.tags ?? []" :key="'rg-' + t.tag" class="rg">
        <b>{{ t.tag }}</b>
        <el-tag size="small" :type="tagStatusTag(t.status)" effect="plain">{{ tagStatusName(t.status) }}</el-tag>
        <span class="dim">命中 {{ t.customers ?? 0 }} 次 · v{{ t.version ?? 0 }}</span>
        <span class="spacer" />
        <template v-if="t.id">
          <el-button v-if="canGovernTag && t.status === 'candidate'" size="small" type="success" @click="tagAction(t, 'activate')">激活</el-button>
          <el-button v-if="canGovernTag && t.status === 'active'" size="small" type="warning" plain @click="tagAction(t, 'retire')">废弃</el-button>
          <el-button v-if="canGovernTag && t.status !== 'retired'" size="small" type="primary" plain @click="tagAction(t, 'merge')">并入…</el-button>
        </template>
        <el-button v-else-if="canProposeTag" size="small" @click="openTagRegister(t)">注册</el-button>
      </div>

      <div class="rg-title">业务 Skills<span class="dim">（Agent Skills 规范符合性）</span></div>
      <div class="cp-card">
        <div class="flex-row" style="row-gap: 8px">
          <div class="flex-between" style="width: 100%">
            <div class="flex-row">
              <b class="small">客户画像 Skills</b>
              <span class="small muted">规范符合</span>
            </div>
          </div>
        </div>
        <p class="small muted" style="margin-bottom: 0">详情见智能体工作台 /api/skills；规范问题在此不重复计数。</p>
      </div>

      <div class="rg-title">告警</div>
      <div class="cp-card">
        <el-empty description="无告警" :image-size="60" />
        <p class="small muted" style="margin: 0">告警数据在系统监控分区呈现（可用性失败率 / 积压 / 迟到样本）。</p>
      </div>

      <!-- 规则政策生命周期（candidate → active → retired，与谓词/标签同构） -->
      <div class="rg-title">规则政策目录<span class="dim">（candidate → active → retired，历史版本留痕）</span></div>
      <p class="small muted" style="margin: 4px 0 8px">规则提案进入 candidate，lead/admin 审批激活后参与归约与资格判定；退役留痕不删除，归约回退到仍生效版本。</p>
      <div v-for="r in rules" :key="r.id" class="rg">
        <b>{{ r.policy_id }}</b>
        <el-tag size="small" :type="ruleStatusTag(r.status)" effect="plain">{{ ruleStatusName(r.status) }}</el-tag>
        <span class="dim">v{{ r.version }} · {{ r.kind }}</span>
        <span class="dim">审批：{{ r.approved_by || '—' }}</span>
        <span class="spacer" />
        <template v-if="canGovernRule">
          <el-button v-if="r.status === 'candidate'" size="small" type="success" @click="ruleAction(r, 'activate')">激活</el-button>
          <el-button v-if="r.status === 'active'" size="small" type="warning" plain @click="ruleAction(r, 'retire')">退役</el-button>
        </template>
      </div>
      <el-empty v-if="!rules.length" description="暂无规则政策" :image-size="60" />
    </div>

    <!-- 🧾 审计日志：条目流 + 动作过滤 + trace 串联 + AI 行为日志 -->
    <div v-else-if="section === 'audit'" class="list">
      <div class="au-filter">
        <el-select v-model="auditAction" size="small" class="rg-filter" placeholder="全部动作" clearable @change="load">
          <el-option v-for="(label, val) in actionNames" :key="val" :label="label" :value="val" />
        </el-select>
        <el-input v-model="auditTrace" size="small" clearable placeholder="trace_id 串联过滤（回车应用）" style="width: 260px" @keyup.enter="load" @clear="load" />
        <el-button size="small" @click="verifyAudit">校验审计链</el-button>
        <span v-if="auditVerify" class="dim">审计链：{{ auditVerify.ok ? '完整' : '发现断链' }} · 共 {{ auditVerify.total }} 条</span>
      </div>
      <div v-for="a in filteredAudit" :key="a.id" class="au">
        <div class="au-head">
          <el-tag size="small" :type="actionColor(a.action)">{{ actionNames[a.action] ?? a.action }}</el-tag>
          <span class="au-actor">{{ a.actor }}</span>
          <span v-if="a.customer_id" class="au-cid">客户 #{{ a.customer_id }}</span>
          <span class="spacer" />
          <span class="au-ts">{{ a.at }}</span>
        </div>
        <div v-if="a.reason || a.target" class="au-detail">{{ a.target }}<template v-if="a.reason"> — {{ a.reason }}</template></div>
      </div>
      <el-empty v-if="!filteredAudit.length" :description="canAudit ? '暂无审计记录' : '当前角色无审计权限（需 auditor/admin/lead）'" :image-size="80" />
      <div class="ai-title">AI 行为日志（按 trace 串联）</div>
      <div class="au ai-log">
        <div class="au-head">
          <el-tag size="small" :type="statusTagType(session.status?.sdk.agent_mode === 'openjiuwen_react' ? 'ok' : 'cancelled')">
            {{ session.status?.sdk.agent_mode === 'openjiuwen_react' ? '正常' : '降级' }}
          </el-tag>
          <span class="au-actor">{{ session.actor || '—' }}</span>
          <span class="au-cid">模型 {{ session.status?.llm_health.model || '—' }}</span>
          <span class="spacer" />
          <span class="au-ts">{{ session.status?.llm_health.state }}</span>
        </div>
        <div class="au-detail">LLM {{ session.status?.llm_health.state }}（{{ session.status?.llm_health.model }}）；记忆 {{ session.status?.memory.mode }}{{ session.status?.memory.degraded ? '（降级）' : '' }}</div>
      </div>
    </div>

    <!-- 📋 领域事件：事件类型过滤 + 条目流 -->
    <div v-else-if="section === 'events'" class="list">
      <div class="au-filter">
        <el-select v-model="eventType" size="small" class="rg-filter" placeholder="全部类型" clearable>
          <el-option v-for="(label, val) in eventNames" :key="val" :label="label" :value="val" />
        </el-select>
        <el-input v-model="eventSubject" size="small" clearable placeholder="主体 ref 过滤，如 Person:P12（回车应用）" style="width: 260px" />
      </div>
      <div v-for="e in filteredEvents" :key="e.id" class="au">
        <div class="au-head">
          <el-tag size="small" :type="eventTypeColor[e.type] ?? 'info'">{{ eventNames[e.type] ?? e.type }}</el-tag>
          <span class="au-actor">{{ e.aggregate }}</span>
          <span class="spacer" />
          <span class="au-ts">{{ e.created_at }}</span>
        </div>
      </div>
      <el-empty v-if="!filteredEvents.length" description="暂无领域事件" :image-size="80" />
    </div>

    <!-- 🔗 身份图谱：身份解析（四渠道）+ 合并留痕 -->
    <div v-else-if="section === 'identity'" class="list">
      <div class="cp-card id-card">
        <div class="card-title">身份解析<span class="sub">（OneID Resolve）</span></div>
        <div class="id-form">
          <el-select v-model="idType" size="small" style="width: 110px">
            <el-option label="手机号" value="phone" />
            <el-option label="微信 openid" value="openid" />
            <el-option label="设备号" value="device" />
            <el-option label="会员号" value="member_no" />
          </el-select>
          <el-input v-model="idValue" size="small" placeholder="输入标识，如 138014007" style="width: 200px" @keyup.enter="resolveIdentity" />
          <el-button size="small" type="primary" :loading="idBusy" @click="resolveIdentity">解析</el-button>
        </div>
        <div v-if="idResult?.matched" class="id-result">
          <template v-if="idResult.items?.length">
            命中 <b>{{ idResult.items.length }}</b> 个主体（{{ idType }}:{{ idValue }}）
            <div v-for="s in idResult.items" :key="s.id" class="rg">
              <b>{{ s.name }}</b>
              <el-tag size="small" effect="plain">{{ s.type }}</el-tag>
              <span class="dim">{{ s.id }}</span>
              <span class="spacer" />
              <span class="au-ts">{{ s.owner }}</span>
            </div>
          </template>
          <span v-else class="id-miss">未命中：该标识未关联任何主体（可能是新渠道客户）</span>
        </div>
      </div>

      <div class="cp-card id-card">
        <div class="card-title">身份合并记录<span class="sub">（草案流：预览 → 双人复核 → 执行 → 可撤销）</span></div>
        <div v-for="r in merges" :key="r.id" class="mg">
          <b>{{ r.from }}</b> → <b>{{ r.to }}</b>
          <el-tag size="small" :type="mergeColor(r.status)">{{ mergeNames[r.status] ?? r.status }}</el-tag>
          <span class="spacer" />
          <span class="au-ts">{{ r.actor }} · {{ r.created_at }}</span>
        </div>
        <el-empty v-if="!merges.length" description="暂无合并记录" :image-size="70" />
      </div>
    </div>

    <!-- 📊 系统监控：mt 卡片网格 -->
    <div v-else-if="section === 'metrics'" class="list">
      <div class="mt-grid">
        <div class="mt">
          <div class="mt-name">可用性失败率</div>
          <div class="mt-val" :class="{ bad: (metrics?.counters?.server_5xx ?? 0) > 0 }">{{ metrics ? ((metrics.counters?.server_5xx ?? 0) / Math.max(1, mTotal)).toFixed(2) : '—' }}%</div>
          <div class="mt-sub">服务端故障 {{ metrics?.counters?.server_5xx ?? 0 }} / {{ mTotal }} 次请求</div>
          <div class="mt-sub">总错误率含正常拒绝（401/403/422）</div>
        </div>
        <div class="mt">
          <div class="mt-name">认证失败率</div>
          <div class="mt-val">{{ metrics ? ((metrics.counters?.auth_401 ?? 0) / Math.max(1, mTotal) * 100).toFixed(2) : '—' }}%</div>
          <div class="mt-sub">401 未认证 {{ metrics?.counters?.auth_401 ?? 0 }} 次（正常拒绝）</div>
        </div>
        <div class="mt">
          <div class="mt-name">授权拒绝率</div>
          <div class="mt-val">{{ metrics ? ((metrics.counters?.authz_403 ?? 0) / Math.max(1, mTotal) * 100).toFixed(2) : '—' }}%</div>
          <div class="mt-sub">403 越权 {{ metrics?.counters?.authz_403 ?? 0 }} 次（正常拒绝）</div>
        </div>
        <div class="mt">
          <div class="mt-name">业务校验拒绝率</div>
          <div class="mt-val">{{ metrics ? ((metrics.counters?.validation_422 ?? 0) / Math.max(1, mTotal) * 100).toFixed(2) : '—' }}%</div>
          <div class="mt-sub">422 校验 {{ metrics?.counters?.validation_422 ?? 0 }} 次（正常拒绝）</div>
        </div>
        <div class="mt">
          <div class="mt-name">AI 轮次延迟 P95</div>
          <div class="mt-val">{{ metrics?.ai_runs?.p95_ms != null ? metrics.ai_runs.p95_ms + ' ms' : '样本不足' }}</div>
          <div class="mt-sub">AI runs {{ metrics?.ai_runs?.total ?? '—' }}（{{ metrics?.window_hours ?? '—' }}h 窗口，样本&lt;20 不报）</div>
        </div>
        <div class="mt">
          <div class="mt-name">LLM 引擎健康</div>
          <div class="mt-val" :class="{ bad: ['degraded', 'degraded_partial'].includes(session.status?.llm_health.state ?? '') }">
            {{ ({ healthy: '健康', degraded: '已降级', degraded_partial: '部分降级', not_configured: '未配置', unsampled: '未采样' })[session.status?.llm_health.state ?? ''] ?? session.status?.llm_health.state }}
          </div>
          <div class="mt-sub">模型 {{ session.status?.llm_health.model || '—' }} · 模式 {{ session.status?.sdk.agent_mode }}</div>
          <div class="mt-sub">上次成功 {{ llmLastSuccess }} · 近 1h {{ session.status?.llm_health.samples_last_1h?.ok ?? 0 }} 成功 / {{ session.status?.llm_health.samples_last_1h?.failed ?? 0 }} 失败</div>
        </div>
        <div class="mt">
          <div class="mt-name">队列积压</div>
          <div class="mt-val" :class="{ warn: (metrics?.queue?.pending_jobs ?? 0) > 10 }">{{ metrics?.queue?.pending_jobs ?? '—' }} 单</div>
          <div class="mt-sub">待处理 {{ metrics?.queue?.pending_jobs ?? '—' }} · 死信 {{ metrics?.queue?.dead_jobs ?? '—' }} · Outbox {{ metrics?.queue?.pending_outbox ?? '—' }}</div>
        </div>
        <div class="mt">
          <div class="mt-name">数据新鲜度</div>
          <div class="mt-val">{{ metrics?.states?.active ?? '—' }}</div>
          <div class="mt-sub">active 状态数（重算不刷新证据发生日）</div>
        </div>
        <div class="mt">
          <div class="mt-name">版本信息</div>
          <div class="mt-val">v{{ session.status?.app.version ?? '—' }}</div>
          <div class="mt-sub">schema {{ session.status?.app.schema }} · 派生 v{{ session.status?.app.derivation }}</div>
          <div class="mt-sub">OpenJiuwen {{ session.status?.sdk.openjiuwen }} · JiuwenMemory {{ session.status?.sdk.jiuwen_memory }}</div>
        </div>
      </div>
      <p class="small muted" style="margin: 8px 0 0">{{ metrics?.note }}</p>
    </div>

    <!-- 🧩 关系治理：主张队列 + 同意管理 + 疑似重复主体 -->
    <div v-else-if="section === 'relations'" class="list">
      <div class="gq-bar">
        <span class="gq-title">待核验主张队列</span>
        <el-radio-group v-model="claimFilter" size="small">
          <el-radio-button value="all">全部</el-radio-button>
          <el-radio-button value="pending">待核验</el-radio-button>
          <el-radio-button value="active">已生效</el-radio-button>
        </el-radio-group>
        <el-button size="small" @click="load">刷新</el-button>
      </div>
      <!-- 队列五类分列统计 + SLA 扫描（lead 范围内口径 / admin 全量） -->
      <div v-if="queueStats" class="au-filter">
        <el-tag size="small" type="info" effect="plain">草稿 {{ queueStats.draft ?? 0 }}</el-tag>
        <el-tag size="small" type="warning" effect="plain">待核验 {{ queueStats.pending_verification ?? 0 }}</el-tag>
        <el-tag size="small" :type="(queueStats.overdue_pending ?? 0) > 0 ? 'danger' : 'info'" effect="plain">
          超期待核验 {{ queueStats.overdue_pending ?? 0 }}
        </el-tag>
        <el-tag size="small" type="danger" effect="plain">争议 {{ queueStats.disputed ?? 0 }}</el-tag>
        <el-tag size="small" type="success" effect="plain">已生效 {{ queueStats.active ?? 0 }}</el-tag>
        <span class="dim">SLA {{ queueStats.sla_hours ?? '—' }}h</span>
        <span class="spacer" />
        <el-button v-if="canGovernClaim" size="small" type="warning" plain :loading="slaScanBusy" @click="doSlaScan">SLA 扫描</el-button>
      </div>
      <p v-if="slaScanResult" class="small muted" style="margin: 0 0 8px">{{ slaScanResult }}</p>
      <!-- 批量分派操作栏——勾选多条可分派主张（草稿/待核验/争议），
           一次分派同一责任人；逐条结果合同，单条失败不终止整批 -->
      <div v-if="canGovernClaim && assignableClaims.length" class="au-filter" style="margin: 0 0 8px">
        <el-checkbox
          :model-value="batchSelCount >= assignableClaims.length && assignableClaims.length > 0"
          :indeterminate="batchSelCount > 0 && batchSelCount < assignableClaims.length"
          @update:model-value="toggleBatchAll"
        >全选可分派</el-checkbox>
        <span class="dim">已选 {{ batchSelCount }} / {{ assignableClaims.length }}</span>
        <el-input v-model="batchOwner" size="small" placeholder="批量责任人，如 rm_demo_1" style="width: 200px" />
        <el-button
          size="small"
          type="primary"
          :loading="batchBusy"
          :disabled="batchSelCount < 1 || !batchOwner.trim()"
          @click="doAssignBatch"
        >批量分派（{{ batchSelCount }}）</el-button>
        <span v-if="batchResult" class="small muted">{{ batchResult }}</span>
      </div>
      <div v-for="c in filteredClaims" :key="c.id" class="gq-row">
        <div class="gq-head">
          <el-checkbox
            v-if="canGovernClaim && ['DRAFT', 'PENDING_VERIFICATION', 'DISPUTED'].includes(c.status)"
            v-model="batchSel[c.id]"
          />
          <b>{{ c.predicate }}</b>
          <el-tag size="small" :type="statusTagType(c.status)">{{ claimStatusName(c.status) }}</el-tag>
          <span v-if="c.owner" class="dim">责任人 {{ c.owner }}</span>
          <span v-if="c.supersedes_id" class="dim">取代 {{ c.supersedes_id }}</span>
          <span class="spacer" />
          <span class="gq-assignee">{{ c.subject_id }} → {{ c.object_id }}</span>
        </div>
        <div class="gq-pair">{{ c.subject_id }} → {{ c.object_id }}</div>
        <div v-if="c.readiness" class="gq-ready">
          <b class="gq-rd-t">证据就绪度</b>
          <span :class="c.readiness.ready ? 'gq-rd-ok' : 'gq-rd-bad'">{{ c.readiness.ready ? '证据核验通过' : '证据核验未通过' }}</span>
          <span v-if="(c.readiness.reasons ?? []).length" class="gq-rd-bad">缺失项：{{ c.readiness.reasons.join('、') }}</span>
        </div>
        <div v-if="canAudit || isAdmin" class="gq-ops">
          <el-button v-if="c.status === 'DRAFT'" size="small" @click="claimAction(c, 'submit')">提交核验</el-button>
          <el-button v-if="c.status === 'PENDING_VERIFICATION'" size="small" type="success" plain @click="claimAction(c, 'verify')">通过</el-button>
          <el-button v-if="c.status === 'ACTIVE'" size="small" type="danger" plain @click="claimAction(c, 'dispute')">争议</el-button>
          <el-button v-if="canGovernClaim && ['DRAFT', 'PENDING_VERIFICATION', 'DISPUTED'].includes(c.status)" size="small" type="primary" plain @click="askAssign(c)">分派…</el-button>
          <el-button v-if="canGovernClaim && c.status === 'ACTIVE'" size="small" type="warning" plain @click="askSupersede(c)">取代…</el-button>
          <el-button size="small" type="info" plain @click="claimAction(c, 'retract')">撤回</el-button>
        </div>
      </div>
      <el-empty v-if="!filteredClaims.length" description="暂无待核验主张" :image-size="60" />

      <div class="cm-bar">
        <span class="cm-title">同意 / 授权管理</span>
        <span class="cm-dim">PENDING_CONFIRMATION（待确认）/ ACTIVE（生效）/ REVOKED（已撤销）</span>
        <el-button size="small" @click="load">刷新</el-button>
      </div>
      <div v-for="c in consents" :key="c.id" class="cm-row">
        <div class="cm-head">
          <b>{{ c.subject_id }}</b>
          <span class="cm-arrow">→</span>
          <b>{{ c.recipient }}</b>
          <el-tag size="small" type="primary" effect="plain">{{ scopeName(c.action_scope) }}</el-tag>
          <el-tag size="small" :type="consentColor(c.status)">{{ consentName(c.status) }}</el-tag>
          <span v-if="c.expired" class="cm-expired">已过有效期</span>
          <span class="spacer" />
          <a v-if="c.status === 'ACTIVE' || c.status === 'granted'" class="cm-link" @click.prevent="askRevoke(c)">撤回</a>
        </div>
        <div class="cm-meta">
          <span>用途：{{ c.purpose ?? '—' }}</span>
          <span>有效期至：{{ c.valid_to ?? '长期' }}</span>
        </div>
      </div>
      <el-empty v-if="!consents.length" description="暂无同意记录" :image-size="60" />

      <div class="sr-bar">
        <span class="sr-title">疑似重复主体</span>
        <span class="sr-dim">主体解析 · 同码冲突（待人工闭环）/ 同名不同码（疑似重复）</span>
        <el-button size="small" @click="load">刷新</el-button>
      </div>
      <div v-for="(grp, i) in Object.values(subjects.reduce((acc: Record<string, any[]>, s) => { const k = s.name; (acc[k] ??= []).push(s); return acc }, {})).filter((g: any[]) => g.length > 1)" :key="i" class="sr-entity">
        <div v-for="s in grp" :key="s.id" class="rg">
          <b>{{ s.name }}</b>
          <el-tag size="small" type="danger">同名不同码·疑似重复</el-tag>
          <span class="dim">{{ s.id }}</span>
          <span class="spacer" />
          <span class="au-ts">{{ s.owner }}</span>
        </div>
      </div>
      <el-empty v-if="!subjects.filter((s, i) => subjects.findIndex((x) => x.name === s.name) !== i).length" description="暂无疑似重复主体" :image-size="60" />

      <div class="rg-title">关系谓词目录</div>
      <div class="flex-row" style="justify-content: flex-end; margin-bottom: 8px">
        <el-button v-if="canProposePred" size="small" type="primary" plain @click="openRegister">注册谓词</el-button>
      </div>
      <div v-for="p in predicates" :key="p.predicate" class="rg">
        <b>{{ p.predicate }}</b>
        <span class="dim">{{ p.label_cn }}</span>
        <el-tag size="small" :type="predStatusTag(p.status)">{{ predStatusName(p.status) }}</el-tag>
        <el-tag size="small" :type="p.sensitivity === 'high' || p.sensitivity === 'sensitive' ? 'danger' : 'success'">{{ p.sensitivity }}</el-tag>
        <span class="dim">证据{{ p.requires_evidence ? '必填' : '可选' }} · 核验{{ p.requires_verification ? '必须' : '免' }} · v{{ p.version }}<template v-if="p.ttl_hours"> · TTL {{ p.ttl_hours }}h</template></span>
        <span class="spacer" />
        <el-button v-if="canGovernPred && p.status === 'candidate'" size="small" type="success" @click="predicateAction(p, 'approve')">审批</el-button>
        <el-button v-if="canGovernPred && p.status === 'active'" size="small" type="warning" plain @click="askRetire(p)">退役</el-button>
        <span class="au-ts">{{ p.direction }}</span>
      </div>

      <!-- 专业协作方治理（准入/冲突/案件范围/资质引用） -->
      <div class="rg-title" style="margin-top: 20px">专业协作方<span class="dim">（准入 → 冲突 → 案件范围/资质 → 转介包）</span></div>
      <p v-if="canUseParty" class="small muted" style="margin: 4px 0 8px">
        <el-button size="small" type="primary" plain @click="openParty()">登记协作方</el-button>
        协作方登记为 pending，lead/admin 审批准入；资质引用须含可核验 ref_id；案件范围精确匹配。
      </p>
      <div v-for="p in parties" :key="p.party_id" class="rg">
        <b>{{ p.name }}</b>
        <span class="dim">{{ p.profession }}</span>
        <el-tag size="small" :type="partyStatusTag(p.admission_status)" effect="plain">{{ partyStatusName(p.admission_status) }}</el-tag>
        <el-tag size="small" :type="p.conflict_status === 'none' ? 'info' : 'danger'" effect="plain">{{ conflictName(p.conflict_status) }}</el-tag>
        <span class="dim">资质 {{ (p.qualification_refs ?? []).length }} 条 · 案件 {{ p.case_scope || '不限' }} · 用途 {{ p.purpose }}</span>
        <span class="dim" v-if="p.admission_valid_to">准入至 {{ p.admission_valid_to.slice(0, 10) }}</span>
        <span class="spacer" />
        <template v-if="canGovernParty">
          <el-button v-if="p.admission_status === 'pending'" size="small" type="success" @click="partyAdmission(p, 'admitted')">准入</el-button>
          <el-button v-if="p.admission_status === 'pending'" size="small" type="danger" plain @click="partyAdmission(p, 'rejected')">拒绝</el-button>
          <el-button v-if="p.admission_status === 'admitted'" size="small" type="warning" plain @click="partyAdmission(p, 'suspended')">暂停</el-button>
          <el-button v-if="p.admission_status === 'suspended'" size="small" type="success" plain @click="partyAdmission(p, 'admitted')">恢复</el-button>
        </template>
        <el-button v-if="p.conflict_status === 'none'" size="small" link type="warning" @click="partyConflict(p, 'pending_review')">标记冲突待澄清</el-button>
        <el-button v-if="p.conflict_status === 'pending_review'" size="small" link type="success" @click="partyConflict(p, 'none')">澄清完成</el-button>
        <el-button v-if="canUseParty" size="small" type="primary" plain @click="openPack(p)">转介预览…</el-button>
      </div>
      <el-empty v-if="!parties.length" description="暂无专业协作方" :image-size="60" />

      <div class="rg-title" style="margin-top: 16px">转介包<span class="dim">（最小必要披露 · 读取时重验 · 失效脱敏）</span></div>
      <div v-for="pk in packs" :key="pk.id" class="rg">
        <b class="small">{{ pk.party_id }}</b>
        <span class="dim">{{ pk.customer_id }} · {{ pk.case_ref }} · {{ pk.purpose }}</span>
        <el-tag size="small" :type="pk.still_valid === false ? 'danger' : 'success'" effect="plain">
          {{ pk.still_valid === false ? '已失效（脱敏）' : '有效' }}
        </el-tag>
        <span v-if="pk.expires_at" class="dim">到期 {{ pk.expires_at.slice(0, 16).replace('T', ' ') }}</span>
        <span v-if="(pk.missing_items ?? []).length" class="dim">缺项 {{ pk.missing_items.length }}</span>
        <span class="spacer" />
        <span v-if="pk.recheck?.reasons" class="dim">{{ pk.recheck.reasons.join('、') }}</span>
        <span v-if="pk.watermark" class="dim">{{ pk.watermark }}</span>
      </div>
      <el-empty v-if="!packs.length" description="暂无转介包" :image-size="60" />
    </div>

    <!-- 登记专业协作方对话框 -->
    <el-dialog v-model="partyVisible" title="登记专业协作方（pending）" width="520px" append-to-body>
      <div style="display: grid; grid-template-columns: 1fr 1fr; gap: 10px">
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">名称</label>
          <el-input v-model="partyForm.name" placeholder="XX 律师事务所" />
        </div>
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">专业领域</label>
          <el-input v-model="partyForm.profession" placeholder="lawyer / tax_advisor" />
        </div>
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">资质引用 ref_id（可核验）</label>
          <el-input v-model="partyForm.qualification_ref_id" placeholder="QL-2026-001" />
        </div>
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">资质有效期至（可空=长期）</label>
          <el-input v-model="partyForm.qualification_valid_to" placeholder="2027-12-31T00:00:00+08:00" />
        </div>
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">案件范围（逗号分隔精确 ID，空=不限）</label>
          <el-input v-model="partyForm.case_scope" placeholder="CASE-100,CASE-200" />
        </div>
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">用途</label>
          <el-select v-model="partyForm.purpose">
            <el-option value="customer_service" label="客户服务" />
            <el-option value="family_governance" label="家庭治理" />
            <el-option value="enterprise_service" label="企业服务" />
          </el-select>
        </div>
      </div>
      <template #footer>
        <el-button size="small" @click="partyVisible = false">取消</el-button>
        <el-button size="small" type="primary" :loading="partyBusy" @click="doParty">登记（待审批）</el-button>
      </template>
    </el-dialog>

    <!-- 转介包预览对话框（缺项逐项可见，不满足不出包） -->
    <el-dialog v-model="packVisible" title="转介包预览（MVP 不自动发送）" width="560px" append-to-body>
      <div style="display: grid; grid-template-columns: 1fr 1fr; gap: 10px; margin-bottom: 10px">
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">协作方</label>
          <el-select v-model="packForm.party_id" filterable>
            <el-option v-for="p in parties" :key="p.party_id" :value="p.party_id" :label="p.name" />
          </el-select>
        </div>
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">客户</label>
          <el-input v-model="packForm.customer_id" placeholder="cust001" />
        </div>
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">案件号（精确匹配）</label>
          <el-input v-model="packForm.case_ref" placeholder="CASE-100" />
        </div>
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">用途</label>
          <el-select v-model="packForm.purpose">
            <el-option value="customer_service" label="客户服务" />
            <el-option value="family_governance" label="家庭治理" />
            <el-option value="enterprise_service" label="企业服务" />
          </el-select>
        </div>
      </div>
      <el-button size="small" type="primary" :loading="packBusy" @click="doPack">预检并生成</el-button>
      <template v-if="packResult">
        <el-alert
          :title="packResult.prepared ? '预检通过，最小必要包已生成（仅预览，不发送）' : '预检未通过，不出包'"
          :type="packResult.prepared ? 'success' : 'warning'"
          :closable="false"
          style="margin-top: 10px"
          show-icon
        />
        <p v-if="(packResult.missing_items ?? []).length" class="small" style="color: #e6a23c; margin: 8px 0 0">
          缺项：{{ packResult.missing_items.join('；') }}
        </p>
        <div v-if="packResult.pack_content" class="cp-card" style="margin-top: 10px">
          <div class="card-title" style="font-size: 13px">最小必要字段</div>
          <pre class="small" style="white-space: pre-wrap; margin: 0; font-family: inherit">{{ JSON.stringify(packResult.pack_content, null, 2) }}</pre>
          <p class="small muted" style="margin: 6px 0 0">水印 {{ packResult.watermark }} · 到期 {{ packResult.expires_at?.slice(0, 19).replace('T', ' ') ?? '—' }}</p>
        </div>
      </template>
    </el-dialog>

    <!-- 撤回同意对话框 -->
    <el-dialog :model-value="!!revokeTarget" title="撤回同意" width="420px" append-to-body @update:model-value="revokeTarget = null">
      <div class="cm-revoke-hint">撤回 {{ revokeTarget?.subject_id }} → {{ revokeTarget?.recipient }} 的授权（只收缩不扩大）：</div>
      <el-input v-model="revokeReason" placeholder="撤回原因（可选）" />
      <template #footer>
        <el-button size="small" @click="revokeTarget = null">取消</el-button>
        <el-button size="small" type="danger" :loading="revokeBusy" @click="doRevoke">确认撤回</el-button>
      </template>
    </el-dialog>

    <!-- 退役谓词对话框（在用主张影响分析） -->
    <el-dialog :model-value="!!retireTarget" title="退役谓词" width="460px" append-to-body @update:model-value="retireTarget = null">
      <p class="small muted" style="margin: 0 0 10px">
        将「{{ retireTarget?.predicate }}」标记为 retired：存量主张保留可读，新主张将被拒绝；退役前做在用 ACTIVE 主张影响分析。
      </p>
      <el-alert v-if="retireNote" :title="retireNote" type="warning" :closable="false" style="margin-bottom: 10px" show-icon />
      <el-checkbox v-model="retireForce">已复核影响面，强制退役（force）</el-checkbox>
      <template #footer>
        <el-button size="small" @click="retireTarget = null">取消</el-button>
        <el-button size="small" type="warning" :loading="retireBusy" @click="doRetire">退役</el-button>
      </template>
    </el-dialog>

    <!-- 退役规则对话框（同 kind 唯一 active 需 force 二次决策） -->
    <el-dialog :model-value="!!ruleRetireTarget" title="退役规则" width="460px" append-to-body @update:model-value="ruleRetireTarget = null">
      <p class="small muted" style="margin: 0 0 10px">
        将「{{ ruleRetireTarget?.policy_id }}」v{{ ruleRetireTarget?.version }} 标记为 retired：历史版本保留可查，
        归约/资格判定回退到同 kind 仍生效版本；同 kind 唯一 active 版本退役时将提示影响面。
      </p>
      <el-alert v-if="ruleRetireNote" :title="ruleRetireNote" type="warning" :closable="false" style="margin-bottom: 10px" show-icon />
      <el-checkbox v-model="ruleRetireForce">已复核影响面，强制退役（force）</el-checkbox>
      <template #footer>
        <el-button size="small" @click="ruleRetireTarget = null">取消</el-button>
        <el-button size="small" type="warning" :loading="ruleRetireBusy" @click="doRuleRetire">退役</el-button>
      </template>
    </el-dialog>

    <!-- 注册谓词对话框（candidate） -->
    <el-dialog v-model="registerVisible" title="注册谓词（candidate）" width="500px" append-to-body>
      <div style="display: grid; grid-template-columns: 1fr 1fr; gap: 10px">
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">谓词名（小写字母/数字/连字符）</label>
          <el-input v-model="registerForm.predicate" placeholder="neighbor_of" />
        </div>
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">中文名</label>
          <el-input v-model="registerForm.label_cn" placeholder="邻居关系" />
        </div>
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">敏感级别</label>
          <el-select v-model="registerForm.sensitivity">
            <el-option value="low" label="low" />
            <el-option value="sensitive" label="sensitive" />
          </el-select>
        </div>
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">TTL（小时，可空）</label>
          <el-input-number v-model="registerForm.ttl_hours" :min="1" :max="8760" style="width: 100%" />
        </div>
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">证据必填</label>
          <el-switch v-model="registerForm.requires_evidence" />
        </div>
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">需授权核验人</label>
          <el-switch v-model="registerForm.requires_verification" />
        </div>
      </div>
      <p class="small muted" style="margin: 10px 0 0">
        注册后进入 candidate，经 lead/admin 审批转为 active 才可建新主张；TTL 落到未显式给定有效期的主张上。
      </p>
      <template #footer>
        <el-button size="small" @click="registerVisible = false">取消</el-button>
        <el-button size="small" type="primary" :loading="registerBusy" @click="doRegister">注册</el-button>
      </template>
    </el-dialog>

    <!-- 注册标签对话框（candidate） -->
    <el-dialog v-model="tagRegisterVisible" title="注册标签（candidate）" width="500px" append-to-body>
      <div style="display: grid; grid-template-columns: 1fr 1fr; gap: 10px">
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">标签键（命名空间:主题）</label>
          <el-input v-model="tagRegisterForm.tag" placeholder="intent:education_fund" />
        </div>
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">中文名</label>
          <el-input v-model="tagRegisterForm.label_cn" placeholder="教育金需求" />
        </div>
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">责任人</label>
          <el-input v-model="tagRegisterForm.owner" placeholder="rm_demo_1" />
        </div>
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">TTL（小时，可空）</label>
          <el-input-number v-model="tagRegisterForm.ttl_hours" :min="1" :max="8760" style="width: 100%" />
        </div>
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">证据必填</label>
          <el-switch v-model="tagRegisterForm.requires_evidence" />
        </div>
        <div style="display: flex; flex-direction: column; gap: 4px">
          <label style="font-size: 12px; color: #606266">需授权核验人</label>
          <el-switch v-model="tagRegisterForm.requires_verification" />
        </div>
      </div>
      <div style="display: flex; flex-direction: column; gap: 4px; margin-top: 10px">
        <label style="font-size: 12px; color: #606266">定义说明</label>
        <el-input v-model="tagRegisterForm.definition" type="textarea" :rows="2" placeholder="标签的业务定义、口径与证据要求" />
      </div>
      <p class="small muted" style="margin: 10px 0 0">
        注册后进入 candidate，经 lead/admin 审批转为 active 才算登记在用；目录计数与治理版本随生命周期更新。
      </p>
      <template #footer>
        <el-button size="small" @click="tagRegisterVisible = false">取消</el-button>
        <el-button size="small" type="primary" :loading="tagRegisterBusy" @click="doTagRegister">注册</el-button>
      </template>
    </el-dialog>

    <!-- 并入标签对话框（原标签退役 + merged_into 留痕） -->
    <el-dialog :model-value="!!mergeTagTarget" title="并入标签" width="460px" append-to-body @update:model-value="mergeTagTarget = null">
      <p class="small muted" style="margin: 0 0 10px">
        将「{{ mergeTagTarget?.tag }}」并入在用标签：原标签退役并留 merged_into 记录，不删除历史。
      </p>
      <el-select v-model="mergeIntoId" placeholder="选择目标标签（在用）" style="width: 100%">
        <el-option v-for="t in mergeTargetOptions" :key="t.id" :value="t.id" :label="t.tag" />
      </el-select>
      <template #footer>
        <el-button size="small" @click="mergeTagTarget = null">取消</el-button>
        <el-button size="small" type="primary" :loading="mergeBusy" :disabled="!mergeIntoId" @click="doMergeTag">并入</el-button>
      </template>
    </el-dialog>

    <!-- 主张分派对话框（lead/admin） -->
    <el-dialog :model-value="!!assignTarget" title="分派主张" width="420px" append-to-body @update:model-value="assignTarget = null">
      <p class="small muted" style="margin: 0 0 10px">
        将「{{ assignTarget?.predicate }}」（{{ assignTarget?.subject_id }} → {{ assignTarget?.object_id }}）分派给责任人，明确待核验主张的处置归属。
      </p>
      <el-input v-model="assignOwner" placeholder="责任人，如 rm_demo_1" />
      <template #footer>
        <el-button size="small" @click="assignTarget = null">取消</el-button>
        <el-button size="small" type="primary" :loading="assignBusy" :disabled="!assignOwner.trim()" @click="doAssign">分派</el-button>
      </template>
    </el-dialog>

    <!-- 关系取代对话框（同主体同谓词已核验新主张） -->
    <el-dialog :model-value="!!supersedeTarget" title="取代主张" width="460px" append-to-body @update:model-value="supersedeTarget = null">
      <p class="small muted" style="margin: 0 0 10px">
        旧主张「{{ supersedeTarget?.predicate }}」（{{ supersedeTarget?.subject_id }} → {{ supersedeTarget?.object_id }}）被同主体同谓词的已核验新主张取代：旧主张转已取代并关闭认知历史，新主张保留取代链。
      </p>
      <el-select v-model="supersedeBy" placeholder="选择新主张（同主体同谓词、已核验）" style="width: 100%">
        <el-option v-for="c in supersedeOptions" :key="c.id" :value="c.id" :label="`${c.subject_id} → ${c.object_id}（${c.id}）`" />
      </el-select>
      <el-input v-model="supersedeReason" style="margin-top: 10px" placeholder="取代原因（纠错 / 关系更新）" />
      <p v-if="!supersedeOptions.length" class="small" style="color: #e6a23c; margin: 8px 0 0">
        暂无可选新主张：需先创建并核验同主体同谓词的新主张。
      </p>
      <template #footer>
        <el-button size="small" @click="supersedeTarget = null">取消</el-button>
        <el-button size="small" type="warning" :loading="supersedeBusy" :disabled="!supersedeBy" @click="doSupersede">取代</el-button>
      </template>
    </el-dialog>

    <!-- 退役标签对话框（在用 State 影响分析 + force 二次决策） -->
    <el-dialog :model-value="!!tagRetireTarget" title="退役标签" width="460px" append-to-body @update:model-value="tagRetireTarget = null">
      <p class="small muted" style="margin: 0 0 10px">
        将「{{ tagRetireTarget?.tag }}」标记为已退役：存在在用状态引用时须先复核影响面；存量状态保留可读，不静默删除。
      </p>
      <el-alert v-if="tagRetireNote" :title="tagRetireNote" type="warning" :closable="false" style="margin-bottom: 10px" show-icon />
      <el-checkbox v-model="tagRetireForce">已复核影响面，强制退役（force）</el-checkbox>
      <template #footer>
        <el-button size="small" @click="tagRetireTarget = null">取消</el-button>
        <el-button size="small" type="warning" :loading="tagRetireBusy" @click="doTagRetire">退役</el-button>
      </template>
    </el-dialog>
  </div>
</template>
