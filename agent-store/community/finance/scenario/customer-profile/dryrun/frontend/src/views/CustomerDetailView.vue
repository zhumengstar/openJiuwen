<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { api, errText } from '@/api/client'
import type { BusinessSummaryResponse, Customer360, ScoreExplainResponse, StateItem, TimelineResponse } from '@/api/types'
import { useCustomer } from '@/stores/customer'
import { reasonLabel, stateKeyLabel, stateStatusLabel, stateTypeLabel, verificationLabel } from '@/utils/labels'

const customer = useCustomer()
const data = ref<Customer360 | null>(null)
const loading = ref(false)
const error = ref('')
const showHistory = ref(false)

// 360 业务摘要 / 评分解释 / 行为时间线三区（确定性，LLM 不生成事实）
const summary = ref<BusinessSummaryResponse | null>(null)
const summaryError = ref('')
const score = ref<ScoreExplainResponse | null>(null)
const scoreError = ref('')
const timeline = ref<TimelineResponse | null>(null)
const timelineError = ref('')
const timelineCursor = ref<string | null>(null)
const timelineLoading = ref(false)

// 图谱（对齐原版五场景）
const graphView = ref('customer_service')
const graph = ref<Record<string, any> | null>(null)
const graphError = ref('')
const detailDrawer = ref<Record<string, any> | null>(null)
// 图谱控件——层级/节点上限/双时点/关系类型过滤（真实传参）
const graphDepth = ref(1)
const graphNodeLimit = ref(100)
const graphAt = ref('')
const graphKnownAt = ref('')
const graphPredicate = ref('')
const graphPredicates = [
  { value: 'spouse_of', label: '配偶' },
  { value: 'father_of', label: '父亲' },
  { value: 'child_of', label: '子女' },
  { value: 'employed_by', label: '任职' },
  { value: 'owns_equity_of', label: '持股' },
  { value: 'trustee_of', label: '受托' },
  { value: 'guarantees', label: '担保' },
  { value: 'refers', label: '推荐' }
]

const graphViews = [
  { value: 'customer_service', label: '客户服务' },
  { value: 'kyc_ubo', label: 'KYC/UBO' },
  { value: 'family_governance', label: '家庭治理' },
  { value: 'enterprise_service', label: '企业服务' },
  { value: 'risk', label: '风险管理' }
]

async function load() {
  if (!customer.selectedId) return
  loading.value = true
  error.value = ''
  try {
    data.value = await api.get<Customer360>(
      `/api/customers/${customer.selectedId}?include_history=${showHistory.value}`
    )
  } catch (e) {
    data.value = null
    error.value = errText(e)
  } finally {
    loading.value = false
  }
}

async function loadGraph() {
  if (!customer.selectedId) return
  graphError.value = ''
  const params = new URLSearchParams()
  params.set('subject_id', customer.selectedId)
  params.set('view', graphView.value)
  params.set('max_depth', String(graphDepth.value))
  params.set('node_limit', String(graphNodeLimit.value))
  if (graphPredicate.value) params.set('predicate', graphPredicate.value)
  if (graphAt.value) params.set('at', graphAt.value)
  if (graphKnownAt.value) params.set('known_at', graphKnownAt.value)
  try {
    graph.value = await api.get(`/api/v2/graph?${params.toString()}`)
  } catch (e) {
    graph.value = null
    graphError.value = errText(e)
  }
}

// 回到当前——清空双时点回放参数后重新加载
function resetGraphTime() {
  graphAt.value = ''
  graphKnownAt.value = ''
  loadGraph()
}

// 三区加载（摘要/评分/时间线首屏；时间线翻页走 loadMoreTimeline）
async function loadBusinessView() {
  if (!customer.selectedId) return
  summaryError.value = ''
  scoreError.value = ''
  timelineError.value = ''
  timelineCursor.value = null
  const [s1, s2, s3] = await Promise.allSettled([
    api.get<BusinessSummaryResponse>(`/api/customers/${customer.selectedId}/summary`),
    api.get<ScoreExplainResponse>(`/api/customers/${customer.selectedId}/score`),
    api.get<TimelineResponse>(`/api/customers/${customer.selectedId}/timeline?limit=20`)
  ])
  if (s1.status === 'fulfilled') { summary.value = s1.value } else { summary.value = null; summaryError.value = errText(s1.reason) }
  if (s2.status === 'fulfilled') { score.value = s2.value } else { score.value = null; scoreError.value = errText(s2.reason) }
  if (s3.status === 'fulfilled') {
    timeline.value = s3.value
    timelineCursor.value = s3.value.next_cursor
  } else {
    timeline.value = null
    timelineError.value = errText(s3.reason)
  }
}

async function loadMoreTimeline() {
  if (!customer.selectedId || !timelineCursor.value || timelineLoading.value) return
  timelineLoading.value = true
  try {
    const next = await api.get<TimelineResponse>(
      `/api/customers/${customer.selectedId}/timeline?limit=20&cursor=${encodeURIComponent(timelineCursor.value)}`
    )
    if (timeline.value) {
      timeline.value = {
        ...next,
        items: [...timeline.value.items, ...next.items],
        unknown_occurred: next.unknown_occurred ?? []
      }
    } else {
      timeline.value = next
    }
    timelineCursor.value = next.has_more ? next.next_cursor : null
  } catch (e) {
    timelineError.value = errText(e)
  } finally {
    timelineLoading.value = false
  }
}

watch(
  () => customer.selectedId,
  () => {
    load()
    loadGraph()
    loadBusinessView()
  },
  { immediate: true }
)
watch(graphView, loadGraph)
// 控件变更即时重载图谱（真实传参验证）
watch([graphDepth, graphNodeLimit, graphPredicate, graphAt, graphKnownAt], loadGraph)

const name = computed(() => String(data.value?.fact?.name ?? customer.selected?.name ?? customer.selectedId ?? ''))

// 三时钟：查询时点（as_of 视角）、计算成功时间（最新状态提交时间）、
// 证据发生/数据日（证据表与指标数据日）分开显示；刷新页面只改查询时点，
// 不制造“画像刚更新”的印象。
const computedAt = computed(() => {
  const ts = ((data.value?.states.states ?? []) as Array<{ created_at: string | null }>)
    .map((s) => s.created_at)
    .filter((v): v is string => Boolean(v))
  if (!ts.length) return null
  ts.sort()
  return ts[ts.length - 1]
})

// 三层标签分组：意图 / 行为 / 事实（对齐原版三层标签体系）
const grouped = computed(() => {
  const g: Record<string, StateItem[]> = { intent: [], behavior: [], attribute: [] }
  for (const s of data.value?.states.states ?? []) {
    if (s.state_type in g) g[s.state_type].push(s)
  }
  return g
})

// NBA 候选分列——eligible（推荐区）/ excluded（未选区）。
// API 已返回全目录候选与 eligible/excluded_reasons 裁决；前端如实区分
// "未入选"与"低优先级"，未选候选显示排除原因（no_active_intent 等编码
// 翻译为中文，原始编码保留在 reason 字段）。
const nbaEligible = computed(() => (data.value?.nba ?? []).filter((n) => n.eligible !== false))
const nbaExcluded = computed(() => (data.value?.nba ?? []).filter((n) => n.eligible === false))

const NBA_EXCLUDED_LABELS: Record<string, string> = {
  no_active_intent: '无当前有效意图依据',
  intent_no_longer_active: '意图已不再有效'
}

function excludedReasonLabel(n: Record<string, any>): string {
  const reasons: string[] = (n.excluded_reasons ?? []).map(
    (r: string) => NBA_EXCLUDED_LABELS[r] ?? r
  )
  return reasons.length ? reasons.join('；') : '未提供'
}

// 证据逐条入口——点击断言证据 ID 高亮证据区对应行（定位原文）
const evFocus = ref(false)
function shortEv(eid: string): string {
  return eid.length > 12 ? `…${eid.slice(-8)}` : eid
}
function focusEvidence(eid: string) {
  evFocus.value = true
  setTimeout(() => (evFocus.value = false), 2000)
  // 高亮由 evRowClass 依据 evFocusId 驱动
  evFocusId.value = eid
  setTimeout(() => (evFocusId.value = ''), 3000)
}
const evFocusId = ref('')
function evRowClass({ row }: { row: { id: string } }): string {
  return row.id === evFocusId.value ? 'ev-row-focus' : ''
}

// 前端只消费后端当前裁决——
// is_current_effective 由后端按"同 key 最新 commit_revision 为权威 + 当前
// 可消费（active/review_due 且窗口覆盖 as_of）"裁决；被较新版本遮蔽的旧
// active（即使自身窗口未结束）标记 False，不再由前端按 TTL+status 自行
// 推断遮蔽关系。后端未提供该字段（null，旧数据兼容）时退回原推断。
function isCurrentEffective(s: StateItem): boolean {
  if (s.is_current_effective !== null && s.is_current_effective !== undefined) {
    return s.is_current_effective
  }
  if (s.status !== 'active' && s.status !== 'review_due') return false
  if (s.valid_from) {
    const from = new Date(s.valid_from).getTime()
    const asOf = data.value?.states.as_of ? new Date(data.value.states.as_of).getTime() : Date.now()
    if (asOf < from) return false
  }
  if (s.valid_to) {
    const to = new Date(s.valid_to).getTime()
    const asOf = data.value?.states.as_of ? new Date(data.value.states.as_of).getTime() : Date.now()
    if (asOf >= to) return false
  }
  return true
}

const currentEffectiveStates = computed(() =>
  (data.value?.states.states ?? []).filter(isCurrentEffective)
)
const historyVersionCount = computed(
  () => (data.value?.states.states ?? []).length - currentEffectiveStates.value.length
)

// 摘要文案：默认视图 = "当前有效状态 N 条"；含历史视图分开
// "当前可用 N 条 · 含历史共 M 版本"，不把历史版本数说成当前有效数。
const statesSummary = computed(() => {
  const total = data.value?.states.states ?? []
  if (!data.value?.states.includes_history) {
    return `当前有效状态 ${total.length} 条`
  }
  return `当前可用 ${currentEffectiveStates.value.length} 条 · 含历史共 ${total.length} 版本（历史 ${historyVersionCount.value} 项已遮蔽/终止，不计当前有效）`
})

// 图谱节点环形布局
interface GraphNode {
  id: string
  label: string
  type?: string
  x: number
  y: number
  root: boolean
  [key: string]: unknown
}

const layoutNodes = computed<GraphNode[]>(() => {
  const nodes = (graph.value?.nodes ?? []) as Array<Record<string, any>>
  const n = Math.max(nodes.length, 1)
  return nodes.map((node, i): GraphNode => {
    if (node.id === customer.selectedId) return { ...node, x: 50, y: 50, root: true } as GraphNode
    const angle = (2 * Math.PI * i) / Math.max(n - 1, 1)
    const r = i % 2 === 0 ? 34 : 38
    return { ...node, x: 50 + r * Math.cos(angle), y: 50 + r * Math.sin(angle), root: false } as GraphNode
  })
})

function nodeClass(n: Record<string, any>): string {
  if (n.root) return 'root'
  const t = String(n.type ?? '')
  if (t === 'ENTERPRISE' || t === 'ORGANIZATION') return 'entity'
  if (t === 'ARRANGEMENT') return 'arrangement'
  return ''
}

function statusTag(status: string): 'success' | 'info' | 'warning' | 'danger' | 'primary' {
  const s = status.toLowerCase()
  if (s === 'active' || s === 'verified' || s === 'succeeded') return 'success'
  if (s === 'pending' || s === 'pending_verification' || s === 'inferred_valid') return 'primary'
  if (s === 'disputed' || s === 'failed') return 'danger'
  if (s === 'draft') return 'info'
  return 'warning'
}
</script>

<template>
  <div v-if="!customer.selectedId" class="cl-empty">左侧选择客户后查看 360° 画像</div>
  <div v-else>
    <p v-if="loading" class="muted small">画像计算中…</p>
    <el-alert v-if="error" :title="'画像加载失败：' + error" type="error" :closable="false" class="mt8" />

    <template v-if="data">
      <!-- 头部：头像 + 姓名 + 属性行 -->
      <div class="c360-head">
        <div class="c360-avatar">{{ name.slice(0, 1) }}</div>
        <div>
          <div class="c360-name">
            {{ name }}
            <el-tag v-if="data.fact.tier" size="small" type="warning">{{ data.fact.tier }}</el-tag>
            <el-tag v-if="data.pruned.length" size="small" type="info">已裁剪 {{ data.pruned.length }} 项</el-tag>
          </div>
          <div class="c360-sub">
            {{ data.fact.id }} · {{ data.fact.city ?? '—' }} · 归属 {{ data.fact.owner }}
            <template v-if="data.fact.risk_level"> · 风险 {{ data.fact.risk_level }}</template>
          </div>
        </div>
        <div style="margin-left: auto; display: flex; gap: 8px; align-items: center">
          <el-checkbox v-model="showHistory" size="small" @change="load">含历史</el-checkbox>
          <el-button size="small" @click="load">刷新</el-button>
        </div>
      </div>

      <el-space direction="vertical" fill style="width: 100%" :size="12">
        <!-- 0. ：360 业务摘要（确定性，逐条溯源） -->
        <el-card shadow="never">
          <template #header>
            <span class="card-title" style="margin: 0">
              📋 360 业务摘要
              <span class="sub">确定性生成 · 逐条断言溯源 · 无模型参与</span>
            </span>
          </template>
          <el-alert v-if="summaryError" :title="'摘要加载失败：' + summaryError" type="warning" :closable="false" />
          <template v-else-if="summary">
            <p class="small" style="line-height: 1.9">{{ summary.summary_text }}</p>
            <p class="small muted" style="margin: 4px 0">{{ summary.verification_note }}</p>
            <el-table v-if="summary.assertions.length" :data="summary.assertions" size="small" class="mt8">
              <el-table-column label="断言" min-width="160">
                <template #default="{ row }"><span :title="row.state_key">{{ row.label }}</span></template>
              </el-table-column>
              <el-table-column label="层" width="70">
                <template #default="{ row }"><span class="small">{{ stateTypeLabel(row.state_type) }}</span></template>
              </el-table-column>
              <el-table-column label="核验" width="110">
                <template #default="{ row }">
                  <el-tag size="small" :type="row.verification_status === 'verified' ? 'success' : 'warning'" effect="plain">{{ verificationLabel(row.verification_status) }}</el-tag>
                </template>
              </el-table-column>
              <el-table-column label="有效期" min-width="190">
                <template #default="{ row }"><span class="small">{{ row.valid_from ?? '—' }} → {{ row.valid_to ?? '未定' }}</span></template>
              </el-table-column>
              <el-table-column label="证据" min-width="150">
                <template #default="{ row }">
                  <!-- 证据逐条入口（点击跳转证据区定位原文），不只显示数量 -->
                  <span class="small" :title="row.evidence_ids.join(', ')">
                    <template v-if="row.evidence_ids.length">
                      <a
                        v-for="eid in row.evidence_ids"
                        :key="eid"
                        class="ev-link"
                        href="#evidence-card"
                        :title="`定位证据 ${eid}`"
                        @click="focusEvidence(eid)"
                      >{{ shortEv(eid) }}</a>
                    </template>
                    <template v-else>—</template>
                  </span>
                </template>
              </el-table-column>
              <el-table-column label="stale" width="70">
                <template #default="{ row }">
                  <el-tag v-if="row.stale" size="small" type="info">过期</el-tag>
                </template>
              </el-table-column>
            </el-table>
            <p class="small muted mt8">
              method {{ summary.method_version }} · policy {{ summary.policy_version }} · 查询时点 {{ summary.as_of ?? '—' }}
              · 生成时间 {{ summary.generated_at?.slice(0, 19).replace('T', ' ') }}（过期状态可展示但不作为当前建议依据）
            </p>
          </template>
        </el-card>

        <!-- 0b. ：评分解释（因子分解） -->
        <el-card shadow="never">
          <template #header>
            <span class="card-title" style="margin: 0">
              🧮 评分解释
              <span class="sub">规则评分 · 因子分解 · 缺值不默认 0</span>
            </span>
          </template>
          <el-alert v-if="scoreError" :title="'评分加载失败：' + scoreError" type="warning" :closable="false" />
          <template v-else-if="score">
            <div class="flex-between">
              <b class="small">
                <template v-if="score.value !== null">总分 {{ score.value }}（{{ score.scale }} · {{ score.score_type === 'rule' ? '规则评分' : score.score_type }}）</template>
                <template v-else>规则评分不可计算（缺官方分层/风险等级，不采用无依据默认分）</template>
              </b>
              <span class="small muted">method {{ score.method_version }} · 查询时点 {{ score.as_of ?? '—' }}</span>
            </div>
            <el-table v-if="score.factors.length" :data="score.factors" size="small" class="mt8">
              <el-table-column prop="code" label="因子" width="140" />
              <el-table-column prop="label" label="说明" min-width="160" />
              <el-table-column label="贡献" width="100">
                <template #default="{ row }">
                  <el-tag size="small" :type="row.missing ? 'info' : 'primary'">{{ row.missing ? '缺值' : row.contribution }}</el-tag>
                </template>
              </el-table-column>
            </el-table>
            <p v-if="score.missing_fields.length" class="small" style="color: #e6a23c; margin-top: 6px">
              缺值字段：{{ score.missing_fields.join(', ') }}（不默认 0，如实展示）
            </p>
            <p class="small muted" style="margin-top: 6px">{{ score.note }}</p>
          </template>
        </el-card>

        <!-- 0c. ：行为时间线（三时间） -->
        <el-card shadow="never">
          <template #header>
            <span class="card-title" style="margin: 0">
              🕘 行为时间线
              <span class="sub">发生 / 接收 / 状态生效三时间 · 未知发生时间单列</span>
            </span>
          </template>
          <el-alert v-if="timelineError" :title="'时间线加载失败：' + timelineError" type="warning" :closable="false" />
          <template v-else-if="timeline">
            <el-table v-if="timeline.items.length" :data="timeline.items" size="small">
              <el-table-column label="发生时间" width="160">
                <template #default="{ row }"><span class="small">{{ row.occurred_at?.slice(0, 19).replace('T', ' ') ?? '—' }}</span></template>
              </el-table-column>
              <el-table-column label="接收时间" width="160">
                <template #default="{ row }"><span class="small">{{ row.received_at?.slice(0, 19).replace('T', ' ') ?? '—' }}</span></template>
              </el-table-column>
              <el-table-column label="状态生效" width="160">
                <template #default="{ row }"><span class="small">{{ row.state_valid_from?.slice(0, 19).replace('T', ' ') ?? '—' }}</span></template>
              </el-table-column>
              <el-table-column label="类型" width="100">
                <template #default="{ row }">
                  {{ row.event_type }}
                  <el-tag v-if="row.synthetic" size="small" type="info" style="margin-left: 2px">合成</el-tag>
                </template>
              </el-table-column>
              <el-table-column label="内容" min-width="220" show-overflow-tooltip>
                <template #default="{ row }">
                  <span class="small">
                    {{ row.speaker ? `${row.speaker}：` : '' }}{{ row.raw_text }}
                    <template v-if="row.amount">（{{ row.amount }} {{ row.currency }}）</template>
                  </span>
                </template>
              </el-table-column>
            </el-table>
            <el-empty v-else description="暂无时间线数据" :image-size="60" />
            <div v-if="timeline.unknown_occurred.length" class="mt8">
              <div class="tg-label">{{ timeline.unknown_occurred_note }}</div>
              <div v-for="u in timeline.unknown_occurred" :key="u.event_id" class="small muted" style="margin: 2px 0">
                · [{{ u.event_type }}] {{ u.raw_text }}（接收 {{ u.received_at?.slice(0, 19).replace('T', ' ') ?? '—' }}）
              </div>
            </div>
            <div class="flex-row" style="margin-top: 8px; align-items: center">
              <el-button v-if="timelineCursor" size="small" :loading="timelineLoading" @click="loadMoreTimeline">加载更多</el-button>
              <span v-else-if="timeline.items.length" class="small muted">已全部加载</span>
            </div>
          </template>
        </el-card>

        <!-- 1. 语义画像摘要（推断层） -->
        <el-card shadow="never">
          <template #header>
            <span class="card-title" style="margin: 0">
              🤖 语义画像摘要
              <span class="sub">
                数据分层：推断层（由事实加工生成） · 查询时点 {{ data.states.as_of ?? '—' }} · 计算成功时间
                {{ computedAt ?? '暂无有效状态' }}
              </span>
            </span>
          </template>
          <p class="small muted" style="line-height: 1.8">
            {{ statesSummary }} · policy {{ data.states.policy_version }} · derivation
            v{{ data.states.derivation_version }}
            · 查询时点是本次读取视角，不代表重新计算；计算成功时间为最新状态提交时间；证据发生/数据日见「财富与风险指标」与「证据与元数据」。
          </p>
          <p v-for="(n, i) in data.states.notes" :key="i" class="small muted" style="margin: 4px 0">· {{ n }}</p>
        </el-card>

        <!-- 2. 🏷️ 三层标签体系 -->
        <el-card shadow="never">
          <template #header>
            <span class="card-title" style="margin: 0">
              🏷️ 三层标签体系
              <span class="sub">实=事实层（直采） · 推=推断层（加工） · 意图萃取</span>
            </span>
          </template>
          <div class="tag-group" v-for="(items, g) in grouped" :key="g">
            <template v-if="items.length">
              <div class="tg-label">
                {{ g === 'intent' ? '意图标签（LLM 意图萃取）' : g === 'behavior' ? '行为标签（规则引擎）' : '属性标签（直采事实）' }}
              </div>
              <el-tag
                v-for="t in items"
                :key="t.state_id"
                :type="g === 'intent' ? 'danger' : g === 'behavior' ? 'success' : 'info'"
                size="small"
                style="margin: 0 6px 6px 0"
                :title="`${t.state_key} · ${t.status} · ${t.verification} · ${t.reason}`"
              >
                {{ stateKeyLabel(t.state_key) }}<i class="tag-ev">·{{ verificationLabel(t.verification) }}</i>
              </el-tag>
            </template>
          </div>
          <el-table v-if="data.states.states.length" :data="data.states.states" size="small" class="mt8">
            <el-table-column prop="state_key" label="标签/状态键" min-width="180">
              <template #default="{ row }"><span :title="row.state_key">{{ stateKeyLabel(row.state_key) }}</span></template>
            </el-table-column>
            <el-table-column prop="state_type" label="层" width="80">
              <template #default="{ row }"><span :title="row.state_type">{{ stateTypeLabel(row.state_type) }}</span></template>
            </el-table-column>
            <el-table-column label="状态" width="130">
              <template #default="{ row }">
                <el-tag size="small" :type="statusTag(row.status)" :title="row.status">{{ stateStatusLabel(row.status) }}</el-tag>
                <el-tag v-if="data.states.includes_history && !isCurrentEffective(row)" size="small" type="info" effect="plain" title="历史版本：已被后续版本遮蔽或已终止，不计当前有效">历史</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="核验" width="110">
              <template #default="{ row }"><el-tag size="small" :type="row.verification === 'verified' ? 'success' : 'warning'" effect="plain" :title="row.verification">{{ verificationLabel(row.verification) }}</el-tag></template>
            </el-table-column>
            <el-table-column label="有效期" min-width="200">
              <template #default="{ row }"><span class="small">{{ row.display_from ?? '—' }} → {{ row.display_to ?? '未定' }}</span></template>
            </el-table-column>
            <el-table-column label="计算成功时间" width="170">
              <template #default="{ row }"><span class="small">{{ row.created_at?.slice(0, 19).replace('T', ' ') ?? '—' }}</span></template>
            </el-table-column>
            <el-table-column label="依据/原因" min-width="180" show-overflow-tooltip>
              <template #default="{ row }"><span :title="row.reason">{{ reasonLabel(row.reason) }}</span></template>
            </el-table-column>
          </el-table>
        </el-card>

        <!-- 3. 💰 财富与风险指标 -->
        <el-card shadow="never">
          <template #header>
            <span class="card-title" style="margin: 0">
              💰 财富与风险指标
              <span class="sub">指标分离 · 官方分层 · 机会信号</span>
            </span>
          </template>
          <dl class="kv">
            <dt>官方分层</dt><dd>{{ data.fact.tier ?? '未分层' }}</dd>
            <dt>本人 AUM</dt>
            <dd>
              {{ data.metrics.own_aum?.amount ?? '—' }} {{ data.metrics.own_aum?.currency ?? '' }}
              <span class="small muted">（数据日 {{ data.metrics.own_aum?.data_date ?? '—' }}）</span>
            </dd>
            <dt>授权家庭可视 AUM</dt>
            <dd>
              {{ data.metrics.family_authorized_aum?.amount ?? '—' }}
              <span class="small muted">（{{ data.metrics.family_authorized_aum?.basis ?? '' }}）</span>
            </dd>
            <dt>企业权益估值</dt>
            <dd>
              <template v-if="data.metrics.enterprise_equity?.length">
                <div v-for="e in data.metrics.enterprise_equity" :key="e.entity_id" class="small">
                  · {{ e.entity_id }}：比例 {{ e.ratio ?? '—' }}，估值 {{ e.valuation ?? '待评估' }}
                </div>
              </template>
              <span v-else class="small muted">暂无企业权益记录</span>
            </dd>
            <dt>风险敞口</dt><dd>{{ data.metrics.risk_exposure?.official_risk_level ?? '暂无风险敞口记录' }}</dd>
          </dl>
          <div v-if="data.metrics.family_authorized_aum?.members?.length" class="mt8">
            <div class="tg-label">家庭授权可视成员</div>
            <div v-for="mem in data.metrics.family_authorized_aum.members" :key="mem.subject_id" class="small muted">
              · {{ mem.name }}：{{ mem.amount ?? '—' }}（{{ mem.data_date ?? '数据日 —' }}）
            </div>
          </div>
          <div v-if="data.metrics.opportunity_signals?.length" class="mt8">
            <div class="tg-label">关系机会信号（跟进线索 · 不含金额推断）</div>
            <el-tag v-for="o in data.metrics.opportunity_signals" :key="o.topic" size="small" type="warning" style="margin-right: 6px">
              {{ o.topic }}
            </el-tag>
          </div>
          <p class="small muted mt8">注册资本仅为登记事实，不折算为权益估值；关系机会信号不覆盖官方分层。</p>
        </el-card>

        <!-- 4. 🕸️ 关系与治理图谱 -->
        <el-card shadow="never">
          <template #header>
            <div class="flex-between">
              <span class="card-title" style="margin: 0">
                🕸️ 关系与治理图谱
                <span class="sub">多主体 · 可验证 · 可授权 · 按场景裁剪</span>
              </span>
              <el-select v-model="graphView" size="small" style="width: 140px">
                <el-option v-for="v in graphViews" :key="v.value" :value="v.value" :label="v.label" />
              </el-select>
            </div>
          </template>
          <!-- 层级/节点上限/关系类型过滤/双时点控件（真实传参） -->
          <div class="graph-controls">
            <div class="gc-item">
              <label>层级</label>
              <el-input-number v-model="graphDepth" :min="1" :max="4" size="small" style="width: 90px" />
            </div>
            <div class="gc-item">
              <label>节点上限</label>
              <el-input-number v-model="graphNodeLimit" :min="1" :max="500" size="small" style="width: 100px" />
            </div>
            <div class="gc-item">
              <label>关系类型</label>
              <el-select v-model="graphPredicate" clearable size="small" style="width: 120px" placeholder="全部">
                <el-option v-for="p in graphPredicates" :key="p.value" :value="p.value" :label="p.label" />
              </el-select>
            </div>
            <div class="gc-item">
              <label>业务时点 at</label>
              <el-input v-model="graphAt" size="small" style="width: 170px" placeholder="留空=当前" />
            </div>
            <div class="gc-item">
              <label>知晓时点 known_at</label>
              <el-input v-model="graphKnownAt" size="small" style="width: 170px" placeholder="留空=当前" />
            </div>
            <div class="gc-item">
              <el-button size="small" @click="resetGraphTime">回到当前</el-button>
            </div>
          </div>
          <p v-if="graph?.truncated" class="small" style="color: #e6a23c; margin: 6px 0">
            结果已按节点上限截断（{{ graph.counts.nodes }}/{{ graph.counts.filtered_edges_total }} 条关系）——请缩小层级/过滤条件或提高节点上限。
          </p>
          <p class="small muted" style="margin: 6px 0">
            节点 {{ graph?.counts?.nodes ?? '—' }} · 关系边 {{ graph?.counts?.edges ?? '—' }}（过滤后共
            {{ graph?.counts?.filtered_edges_total ?? '—' }}） · 查询时点 {{ graph?.as_of?.slice(0, 19).replace('T', ' ') ?? '—' }}
            <template v-if="graph?.known_at"> · 知晓时点 {{ graph.known_at.slice(0, 19).replace('T', ' ') }}（历史回放，不恢复已失去的当前访问权）</template>
          </p>
          <el-alert v-if="graphError" :title="`图谱数据不可用：${graphError}`" type="warning" :closable="false" />
          <div v-else-if="graph?.nodes?.length" class="graph-canvas">
            <div
              v-for="n in layoutNodes"
              :key="n.id"
              class="graph-node"
              :class="nodeClass(n)"
              :style="{ left: n.x + '%', top: n.y + '%' }"
              :title="`${n.label}（${n.type}）`"
            >
              {{ n.label }}
            </div>
          </div>
          <el-empty v-else description="当前场景下没有关系数据" :image-size="60" />
          <div class="graph-legend">
            <span>· 客户本人（蓝底）</span><span>· 关联自然人（蓝边）</span><span>· 机构主体（绿边）</span><span>· 法律安排（紫边）</span>
            <span v-if="graph?.hidden_restricted">· 存在受限关系 ×{{ graph.hidden_restricted }}（仅计数，不泄露名称/类型/金额）</span>
          </div>
          <el-table v-if="graph?.edges?.length" :data="graph.edges" size="small" class="mt8">
            <el-table-column label="关系" min-width="150">
              <template #default="{ row }">{{ row.label }}（{{ row.predicate }}）</template>
            </el-table-column>
            <el-table-column label="状态" width="90">
              <template #default="{ row }"><el-tag size="small" :type="statusTag(row.status)">{{ row.status }}</el-tag></template>
            </el-table-column>
            <el-table-column prop="information_class" label="信息分类" width="90" />
            <el-table-column label="业务有效期" min-width="200">
              <template #default="{ row }"><span class="small">{{ row.valid_from ?? '—' }} → {{ row.valid_to ?? '未定' }}</span></template>
            </el-table-column>
            <el-table-column label="" width="70">
              <template #default="{ row }">
                <el-button size="small" text type="primary" @click="detailDrawer = row">详情</el-button>
              </template>
            </el-table-column>
          </el-table>
        </el-card>

        <!-- 5. 💡 NBA -->
        <el-card shadow="never">
          <template #header>
            <span class="card-title" style="margin: 0">
              💡 下一最佳行动（NBA）
              <span class="sub">规则推荐 · LLM 润色话术 · 已选/未选候选分列</span>
            </span>
          </template>
          <!-- eligible 候选（推荐区）——优先级与命中依据 -->
          <div v-for="n in nbaEligible" :key="n.recommendation_id" style="border-bottom: 1px dashed #e4e7ed; padding: 10px 0">
            <div class="flex-between">
              <b class="small">{{ n.title }}</b>
              <el-tag size="small" type="primary">优先级 {{ n.priority }}</el-tag>
            </div>
            <div class="small">适用产品：{{ n.target_product }} · 用途 {{ n.purpose }}</div>
            <div class="small muted">推荐理由：{{ n.reason }}</div>
            <div v-if="n.disclaimer" class="small muted">{{ n.disclaimer }}</div>
          </div>
          <el-empty v-if="!nbaEligible.length" description="暂无可解释建议" :image-size="60" />
          <!-- 未选候选（排除区）——不适合 ≠ 低优先级，排除原因如实展示 -->
          <template v-if="nbaExcluded.length">
            <el-divider style="margin: 10px 0">
              <span class="small muted">未选候选（{{ nbaExcluded.length }}）：不符合推荐条件，非低优先级</span>
            </el-divider>
            <div v-for="n in nbaExcluded" :key="n.recommendation_id" style="border-bottom: 1px dashed #f0f2f5; padding: 8px 0; opacity: 0.85">
              <div class="flex-between">
                <span class="small">{{ n.title }}</span>
                <el-tag size="small" type="info" effect="plain">未入选</el-tag>
              </div>
              <div class="small muted">
                未选原因：{{ excludedReasonLabel(n) }} · 需要依据 {{ (n.required_inputs ?? []).join('、') }}
              </div>
            </div>
          </template>
          <p class="small muted mt8">NBA 是推荐不是客户状态；LLM 只能润色不能放宽资格；未选候选不代表客户无此需求，仅当前无有效依据。</p>
        </el-card>

        <!-- 6. 📈 行动任务（快捷行动） -->
        <el-card shadow="never">
          <template #header><span class="card-title" style="margin: 0">📈 当前客户行动任务</span></template>
          <div v-for="a in data.actions" :key="String(a.id)" class="flex-between" style="border-bottom: 1px dashed #e4e7ed; padding: 8px 0">
            <div>
              <b class="small">{{ a.title }}</b>
              <div class="small muted">{{ a.owner }} · 截止 {{ a.due_at ?? '—' }}</div>
            </div>
            <div class="flex-row">
              <el-tag size="small" :type="statusTag(a.status)">{{ a.status }}</el-tag>
              <el-tag v-if="a.drill" size="small" type="info">演练</el-tag>
              <el-tag v-if="a.basis_changed" size="small" type="danger">依据已变</el-tag>
              <el-tag v-if="a.review_required" size="small" type="warning">需重审</el-tag>
            </div>
          </div>
          <el-empty v-if="!data.actions.length" description="暂无行动" :image-size="60" />
          <p class="small muted mt8">任务详情与状态流转见「🎯 行动中心」Tab。</p>
        </el-card>

        <!-- 7. 📞 证据与元数据 -->
        <el-card id="evidence-card" shadow="never" :class="{ 'ev-focus': evFocus }">
          <template #header>
            <span class="card-title" style="margin: 0">
              📞 证据与元数据
              <span class="sub">Evidence/Claim/State 权威链 · 最近 {{ data.evidence.length }} 条</span>
            </span>
          </template>
          <el-table :data="data.evidence" size="small" :row-class-name="evRowClass">
            <el-table-column prop="quote" label="证据原文片段" min-width="240" show-overflow-tooltip />
            <el-table-column prop="source" label="来源" width="130" />
            <el-table-column label="发生时间" width="170">
              <template #default="{ row }"><span class="small">{{ row.occurred_at ?? '时间未知' }}</span></template>
            </el-table-column>
            <el-table-column label="核验" width="90">
              <template #default="{ row }">
                <el-tag size="small" :type="row.verified ? 'success' : 'warning'">{{ row.verified ? '已核验' : '待核验' }}</el-tag>
              </template>
            </el-table-column>
          </el-table>
          <p class="small muted mt8">每条状态引用的证据 ID 可追溯；被裁剪字段：{{ data.pruned.length ? data.pruned.join(', ') : '无' }}。</p>
        </el-card>
      </el-space>
    </template>
  </div>

  <!-- 关系详情抽屉 -->
  <div v-if="detailDrawer" class="drawer-mask" @click="detailDrawer = null"></div>
  <div v-if="detailDrawer" class="drawer-panel">
    <div class="flex-between" style="margin-bottom: 14px">
      <b>关系详情 · {{ detailDrawer.label }}</b>
      <el-button size="small" text @click="detailDrawer = null">关闭</el-button>
    </div>
    <dl class="kv">
      <dt>关系类型</dt><dd class="mono">{{ detailDrawer.predicate }}</dd>
      <dt>状态</dt><dd><el-tag size="small" :type="statusTag(detailDrawer.status)">{{ detailDrawer.status }}</el-tag></dd>
      <dt>信息分类</dt><dd>{{ detailDrawer.information_class }}</dd>
      <dt>业务有效期</dt><dd class="small">{{ detailDrawer.valid_from ?? '—' }} → {{ detailDrawer.valid_to ?? '未定' }}</dd>
      <dt>系统记录时间</dt><dd class="small">{{ detailDrawer.known_from ?? '—' }}</dd>
      <dt>来源</dt><dd class="small">{{ detailDrawer.evidence_id ?? '未挂证据' }}</dd>
    </dl>
  </div>
</template>
