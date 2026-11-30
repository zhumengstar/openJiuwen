<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, ApiError, errText } from '@/api/client'
import type { ActionItem } from '@/api/types'
import { useCustomer } from '@/stores/customer'
import { useSession } from '@/stores/session'
import { stateKeyLabel } from '@/utils/labels'

const customer = useCustomer()
const session = useSession()
const actions = ref<ActionItem[]>([])
const filterStatus = ref('')
const filterCustomer = ref('')
const filterOwner = ref('')
const filterOverdue = ref(false)
const error = ref('')
const message = ref('')
const formalStats = ref<Record<string, any> | null>(null)
const drillStats = ref<Record<string, any> | null>(null)
const assistText = ref('')
const selected = ref<string[]>([])
const canGovern = computed(() => session.roles.some((r) => ['lead', 'admin'].includes(r)))

const statusLabels: Record<string, string> = {
  pending: '待处理',
  contacted: '已触达',
  converted: '已转化',
  lost: '已流失',
  cancelled: '已取消'
}

const statusTag: Record<string, 'warning' | 'primary' | 'success' | 'danger' | 'info'> = {
  pending: 'warning',
  contacted: 'primary',
  converted: 'success',
  lost: 'danger',
  cancelled: 'info'
}

async function load() {
  error.value = ''
  try {
    const q = new URLSearchParams()
    if (filterStatus.value) q.set('status', filterStatus.value)
    if (filterOwner.value) q.set('owner', filterOwner.value)
    if (filterCustomer.value) q.set('customer_id', filterCustomer.value)
    if (filterOverdue.value) q.set('overdue', 'true')
    const resp = await api.get<{ items: ActionItem[] }>(`/api/actions?${q.toString()}`)
    actions.value = resp.items
    formalStats.value = await api.get('/api/actions/stats?drill=false')
    drillStats.value = await api.get('/api/actions/stats?drill=true')
    // 分类型漏斗（正式窗口全量统计，小样本隐藏比率）
    // outcome_origin 第二维度筛选（real/synthetic/unknown，与 drill 正交）
    const fq = new URLSearchParams({ drill: 'false', window_days: '30' })
    if (funnelOrigin.value) fq.set('outcome_origin', funnelOrigin.value)
    funnelResult.value = await api.get(`/api/actions/funnel-by-type?${fq.toString()}`)
    if (!customer.list.length) await customer.load()
    selected.value = selected.value.filter((id) => actions.value.some((a) => a.id === id))
  } catch (e) {
    error.value = errText(e)
  }
}
onMounted(load)

// ---- 分类型漏斗（口径/小样本） ----
const funnelResult = ref<Record<string, any> | null>(null)

// ---- 漏斗结果来源筛选（真实/合成独立维度） ----
const funnelOrigin = ref('')

async function transition(a: ActionItem, to: string) {
  message.value = ''
  try {
    // 迁移携带读取时的 revision（乐观并发），
    // 另一并发迁移已推进版本时后端 409，不静默覆盖他人状态变更
    await api.post(`/api/actions/${a.id}/transition`, {
      to_status: to,
      cancel_reason: to === 'cancelled' ? '手工取消' : '',
      expected_revision: a.revision
    })
    message.value = `已迁移 ${a.title} → ${statusLabels[to] ?? to}`
    await load()
  } catch (e) {
    // 409 版本冲突：另一用户/窗口已迁移，提示刷新重试而非报错文案
    if (e instanceof ApiError && e.status === 409) {
      message.value = `「${a.title}」已被其他操作迁移（版本冲突），已刷新列表，请基于最新状态重试`
      await load()
    } else {
      message.value = errText(e)
    }
  }
}

async function assist(a: ActionItem) {
  message.value = ''
  assistText.value = ''
  try {
    const resp = await api.post<Record<string, any>>(`/api/actions/${a.id}/assist`)
    if (resp.allow) {
      assistText.value = String(resp.text ?? '')
      message.value = '话术草稿已生成（未发送）'
    } else {
      message.value = `已阻止：${resp.reason_code}${resp.basis_changed ? '（依据已变化，需重审）' : ''}`
    }
  } catch (e) {
    message.value = errText(e)
  }
}

async function outcome(a: ActionItem, type: string) {
  message.value = ''
  try {
    const resp = await api.post<Record<string, any>>(`/api/actions/${a.id}/outcomes`, {
      outcome_type: type,
      idempotency_key: `ui-${a.id}-${type}`,
      manual: true,
      source: 'manual'
    })
    message.value = resp.duplicate ? '重复回流，未重复转化' : `已记录结果：${type}`
    await load()
  } catch (e) {
    message.value = errText(e)
  }
}

async function batchTransition(to: string) {
  for (const id of selected.value) {
    const a = actions.value.find((x) => x.id === id)
    if (a) await transition(a, to)
  }
}

// ---- 行动分派（lead 在 owner_scope 内改派）+ SLA 升级扫描 ----
const assignTarget = ref<ActionItem | null>(null)
const assignOwner = ref('')
const assignBusy = ref(false)

function askAssign(a: ActionItem) {
  assignTarget.value = a
  assignOwner.value = a.owner
}

async function doAssign() {
  if (!assignTarget.value || !assignOwner.value.trim()) return
  assignBusy.value = true
  message.value = ''
  try {
    await api.post(`/api/actions/${assignTarget.value.id}/assign`, { owner: assignOwner.value.trim() })
    message.value = `已分派「${assignTarget.value.title}」→ ${assignOwner.value.trim()}`
    assignTarget.value = null
    await load()
  } catch (e) {
    message.value = errText(e)
  } finally {
    assignBusy.value = false
  }
}

async function slaScan() {
  message.value = ''
  try {
    const resp = await api.post<Record<string, any>>('/api/actions/sla-scan')
    message.value = `SLA 扫描完成：超期未终结 ${resp.overdue} 项，新标记需重审 ${resp.escalated} 项`
    await load()
  } catch (e) {
    message.value = errText(e)
  }
}

function nextStatuses(s: string): string[] {
  const map: Record<string, string[]> = {
    pending: ['contacted', 'cancelled'],
    contacted: ['converted', 'lost', 'cancelled'],
    converted: [],
    lost: [],
    cancelled: []
  }
  return map[s] ?? []
}

// 主要业务文案用中文（客户名、必备依据状态键），原始 ID/编码保留在 tooltip
function customerName(id: string): string {
  return customer.list.find((c) => c.id === id)?.name ?? id
}

// ---- G13：正常发起行动（资格合同先行）----
const createVisible = ref(false)
const createBusy = ref(false)
const createForm = ref({
  customer_id: '',
  title: '教育金配置建议',
  action_type: 'customer_service',
  product: 'education_product',
  target_product: '',
  priority: 'medium',
  basis_key: 'intent:education_fund',
  due_days: 7
})
const createQual = ref<Record<string, any> | null>(null)

// 依据引用键（完整 State 键）与资格主题是两个合同字段——
// basis[].key 用 `intent:education_fund` 这样的完整键，required/alternatives
// 用后端 `active_topics` 口径的主题 `education_fund`。把同一个输入原样写进
// 两个字段会让默认表单永远 required_missing；空值也不生成空主题。
function basisContract(stateKey: string): { basisKey: string; topics: string[] } {
  const key = (stateKey || '').trim()
  if (!key) return { basisKey: '', topics: [] }
  const topic = key.includes(':') ? key.slice(key.indexOf(':') + 1).trim() : key
  return { basisKey: key, topics: topic ? [topic] : [] }
}

async function openCreate() {
  if (!customer.list.length) await customer.load()
  createForm.value.customer_id = customer.selectedId || customer.list[0]?.id || ''
  createQual.value = null
  createVisible.value = true
}

async function precheckQualify() {
  createQual.value = null
  const { basisKey, topics } = basisContract(createForm.value.basis_key)
  try {
    createQual.value = await api.post<Record<string, any>>('/api/actions/qualify', {
      customer_id: createForm.value.customer_id,
      action_type: createForm.value.action_type,
      product: createForm.value.product,
      target_product: createForm.value.target_product || createForm.value.product,
      priority: createForm.value.priority,
      basis: basisKey ? [{ kind: 'intent', key: basisKey }] : [],
      required: topics,
      due_at: null
    })
  } catch (e) {
    message.value = errText(e)
  }
}

async function submitCreate() {
  createBusy.value = true
  message.value = ''
  const { basisKey, topics } = basisContract(createForm.value.basis_key)
  try {
    const resp = await api.post<Record<string, any>>('/api/actions', {
      customer_id: createForm.value.customer_id,
      title: createForm.value.title,
      action_type: createForm.value.action_type,
      product: createForm.value.product,
      target_product: createForm.value.target_product || createForm.value.product,
      priority: createForm.value.priority,
      basis: basisKey ? [{ kind: 'intent', key: basisKey }] : [],
      required: topics,
      due_at: new Date(Date.now() + createForm.value.due_days * 86400_000).toISOString()
    })
    message.value = `行动已创建：${resp.id}（资格合同见详情）`
    createVisible.value = false
    await load()
  } catch (e) {
    message.value = errText(e)
  } finally {
    createBusy.value = false
  }
}

// ---- 行动详情 / 结果回看链 ----
const detailTarget = ref<ActionItem | null>(null)
const detailOutcomes = ref<Array<Record<string, any>>>([])
const detailHistory = ref<Array<Record<string, any>>>([])
const detailBusy = ref(false)

// ---- 渠道触达链（preview→prepare→confirm→execute，模拟适配器） ----
const channelVisible = ref(false)
const channelBusy = ref(false)
const channelTarget = ref<ActionItem | null>(null)
const channelKind = ref<'sms' | 'app_push'>('sms')
const channelMsg = ref<Record<string, any> | null>(null)
const channelErr = ref('')
const confirmToken = ref('')

function openChannel(a: ActionItem) {
  channelTarget.value = a
  channelMsg.value = null
  channelErr.value = ''
  confirmToken.value = ''
  channelKind.value = 'sms'
  channelVisible.value = true
  void loadChannelList(a.id)
}

async function chPreview() {
  if (!channelTarget.value) return
  channelErr.value = ''
  channelBusy.value = true
  try {
    channelMsg.value = await api.post(`/api/channels/preview`, {
      action_id: channelTarget.value.id,
      channel: channelKind.value
    })
    confirmToken.value = ''
  } catch (e) {
    channelErr.value = errText(e)
  } finally {
    channelBusy.value = false
  }
}

async function chPrepare() {
  if (!channelMsg.value) return
  channelErr.value = ''
  channelBusy.value = true
  try {
    const resp = await api.post<Record<string, any>>(
      `/api/channels/${channelMsg.value.id}/prepare`
    )
    channelMsg.value = resp
    confirmToken.value = String(resp.confirm_token ?? '')
  } catch (e) {
    channelErr.value = errText(e)
    confirmToken.value = ''
  } finally {
    channelBusy.value = false
  }
}

async function chConfirm() {
  if (!channelMsg.value || !confirmToken.value) return
  channelErr.value = ''
  channelBusy.value = true
  try {
    const resp = await api.post<Record<string, any>>(
      `/api/channels/${channelMsg.value.id}/confirm`,
      { token: confirmToken.value }
    )
    channelMsg.value = resp
  } catch (e) {
    channelErr.value = errText(e)
  } finally {
    channelBusy.value = false
  }
}

async function chExecute() {
  if (!channelMsg.value) return
  channelErr.value = ''
  channelBusy.value = true
  try {
    const resp = await api.post<Record<string, any>>(
      `/api/channels/${channelMsg.value.id}/execute`
    )
    channelMsg.value = resp
  } catch (e) {
    channelErr.value = errText(e)
  } finally {
    channelBusy.value = false
  }
}

async function chCancel() {
  if (!channelMsg.value) return
  channelErr.value = ''
  channelBusy.value = true
  try {
    const resp = await api.post<Record<string, any>>(
      `/api/channels/${channelMsg.value.id}/cancel`,
      { reason: '人工取消' }
    )
    channelMsg.value = resp
    confirmToken.value = ''
  } catch (e) {
    channelErr.value = errText(e)
  } finally {
    channelBusy.value = false
  }
}

async function loadChannelList(actionId: string) {
  try {
    const resp = await api.get<{ items: Array<Record<string, any>> }>(`/api/channels?action_id=${actionId}`)
    channelHistory.value = resp.items
  } catch {
    channelHistory.value = []
  }
}

const channelHistory = ref<Array<Record<string, any>>>([])

const chStatusLabels: Record<string, string> = {
  draft: '草稿',
  prepared: '已预检',
  confirmed: '已确认',
  queued: '已入队',
  sent: '已发送',
  failed: '失败',
  cancelled: '已取消'
}

async function openDetail(a: ActionItem) {
  detailTarget.value = a
  detailOutcomes.value = []
  detailHistory.value = []
  detailBusy.value = true
  try {
    // 结果回看（含反馈证据）与迁移历史并行拉取
    const [outcomes, history] = await Promise.all([
      api.get<{ items: Array<Record<string, any>> }>(`/api/actions/${a.id}/outcomes`),
      api.get<{ items: Array<Record<string, any>> }>(`/api/actions/${a.id}/history`),
    ])
    detailOutcomes.value = outcomes.items
    detailHistory.value = history.items
  } catch {
    detailOutcomes.value = []
    detailHistory.value = []
  } finally {
    detailBusy.value = false
  }
}
</script>

<template>
  <!-- 顶部统计卡（正式/演练分离，对齐原版） -->
  <div class="stat-grid">
    <div class="stat"><div class="num">{{ formalStats?.funnel.created ?? '—' }}</div><div class="lbl">正式 · 创建</div></div>
    <div class="stat"><div class="num">{{ formalStats?.funnel.contacted ?? '—' }}</div><div class="lbl">正式 · 已触达</div></div>
    <div class="stat"><div class="num">{{ formalStats?.funnel.converted ?? '—' }}</div><div class="lbl">正式 · 已转化</div></div>
    <div class="stat err"><div class="num">{{ formalStats?.funnel.lost ?? '—' }}</div><div class="lbl">正式 · 已流失</div></div>
    <div class="stat"><div class="num">{{ formalStats?.conversion_rate != null ? Math.round((formalStats.conversion_rate as number) * 100) + '%' : '—' }}</div><div class="lbl">转化率（仅正式）</div></div>
    <div class="stat warn"><div class="num">{{ drillStats?.funnel.created ?? '—' }}</div><div class="lbl">演练任务（不计入正式）</div></div>
  </div>
  <p v-if="formalStats?.note" class="small muted" style="margin: 0 0 12px">{{ formalStats.note }}</p>

  <!-- 分类型漏斗（口径/去重/小样本显式声明） -->
  <div v-if="funnelResult" class="cp-card" style="margin-bottom: 12px">
    <div class="card-title">
      分类型转化漏斗
      <span class="sub">窗口 {{ funnelResult.window?.days }} 天 · {{ funnelResult.window?.stage_basis }}</span>
    </div>
    <div class="flex-row" style="margin-bottom: 6px">
      <span class="small muted">结果来源：</span>
      <el-radio-group v-model="funnelOrigin" size="small" @change="load">
        <el-radio-button value="">全部</el-radio-button>
        <el-radio-button value="real">真实结果</el-radio-button>
        <el-radio-button value="synthetic">合成/演示</el-radio-button>
        <el-radio-button value="unknown">来源未标注</el-radio-button>
      </el-radio-group>
      <span class="small muted">与正式/演练正交：演示任务可记真实结果，正式任务也可能回流合成回执</span>
    </div>
    <el-table v-if="funnelResult.groups?.length" :data="funnelResult.groups" size="small">
      <el-table-column prop="action_type" label="行动类型" width="150" />
      <el-table-column label="创建 → 触达 → 反馈 → 转化 / 流失" min-width="240">
        <template #default="{ row }">
          {{ row.stages.created }} → {{ row.stages.contacted }} → {{ row.stages.feedback ?? 0 }} → {{ row.stages.converted }} / {{ row.stages.lost }}
        </template>
      </el-table-column>
      <el-table-column prop="unique_customers" label="去重客户" width="90" />
      <el-table-column label="转化率" width="120">
        <template #default="{ row }">
          <span v-if="row.conversion_rate != null">{{ Math.round((row.conversion_rate as number) * 100) }}%</span>
          <span v-else class="small muted">{{ row.sample_sufficient ? '—' : '小样本隐藏' }}</span>
        </template>
      </el-table-column>
      <el-table-column label="反馈率" width="120">
        <template #default="{ row }">
          <span v-if="row.feedback_rate != null">{{ Math.round((row.feedback_rate as number) * 100) }}%</span>
          <span v-else class="small muted">{{ row.sample_sufficient ? '—' : '小样本隐藏' }}</span>
        </template>
      </el-table-column>
    </el-table>
    <p v-else class="small muted" style="margin: 6px 0 0">窗口内无正式行动样本</p>
    <p class="small muted" style="margin: 8px 0 0">
      {{ funnelResult.denominators }}；{{ funnelResult.attribution_note }}
    </p>
  </div>

  <!-- 筛选 + 批量操作 -->
  <div class="cp-card" style="margin-bottom: 12px">
    <div class="flex-row">
      <el-select v-model="filterStatus" size="default" clearable placeholder="全部状态" style="width: 140px" @change="load">
        <el-option v-for="(lbl, key) in statusLabels" :key="key" :value="key" :label="lbl" />
      </el-select>
      <el-select v-model="filterCustomer" size="default" clearable filterable placeholder="全部客户" style="width: 160px" @change="load">
        <el-option v-for="c in customer.list" :key="c.id" :value="c.id" :label="c.name" />
      </el-select>
      <el-input v-model="filterOwner" size="default" placeholder="负责人" style="width: 140px" clearable @keyup.enter="load" />
      <el-checkbox v-model="filterOverdue" @change="load">仅超期</el-checkbox>
      <el-button size="default" @click="load">筛选</el-button>
      <el-button size="default" text @click="load">刷新</el-button>
      <el-button v-if="canGovern" size="default" plain @click="slaScan">SLA 扫描</el-button>
      <el-button size="default" type="primary" plain @click="openCreate">发起行动</el-button>
      <span class="small muted" style="margin-left: auto">
        已选 {{ selected.length }} 项
        <el-button v-if="selected.length" size="small" type="primary" link @click="batchTransition('contacted')">批量开始触达</el-button>
        <el-button v-if="selected.length" size="small" type="danger" link @click="batchTransition('lost')">批量标记流失</el-button>
        <el-button v-if="selected.length" size="small" link @click="selected = []">清空</el-button>
      </span>
    </div>
  </div>

  <el-alert v-if="message" :title="message" type="info" :closable="true" style="margin-bottom: 12px" show-icon />
  <el-alert v-if="error" :title="error" type="error" :closable="false" style="margin-bottom: 12px" show-icon />

  <div v-if="assistText" class="cp-card" style="margin-bottom: 12px">
    <div class="card-title">话术草稿<span class="sub">未发送 · 生成不等于发送</span></div>
    <pre class="json-view">{{ assistText }}</pre>
    <p class="small muted" style="margin-bottom: 0">正式发送前需复核依据与同意；预检与状态迁移由服务器重验。</p>
  </div>

  <!-- 任务列表 -->
  <div class="cp-card">
    <div class="card-title">任务列表<span class="sub">正式任务与演练任务统计分开</span></div>
    <el-table :data="actions" size="default" @selection-change="(rows: ActionItem[]) => (selected = rows.map((r) => r.id))">
      <el-table-column type="selection" width="44" />
      <el-table-column label="客户" width="150" show-overflow-tooltip>
        <template #default="{ row }"><span :title="row.customer_id">{{ customerName(row.customer_id) }}</span></template>
      </el-table-column>
      <el-table-column label="任务" min-width="200">
        <template #default="{ row }">
          <b>{{ row.title }}</b>
          <el-tag v-if="row.drill" size="small" type="warning" style="margin-left: 6px">演练</el-tag>
          <el-tag v-if="row.overdue" size="small" type="danger" style="margin-left: 6px">超期</el-tag>
          <el-tag v-if="row.review_required" size="small" type="danger" style="margin-left: 6px">需重审</el-tag>
          <el-tag v-if="row.basis_changed" size="small" type="danger" style="margin-left: 6px">依据已变</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="90">
        <template #default="{ row }">
          <el-tag size="small" :type="statusTag[row.status] ?? 'info'">{{ statusLabels[row.status] ?? row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="执行资格" min-width="160">
        <template #default="{ row }">
          <!-- 同意已撤回/依据变化的待办行动给出可理解禁用原因，
               服务器在 transition 时仍会重验（前端禁用不放宽后端门禁） -->
          <el-tooltip v-if="row.blocked_reason" :content="row.blocked_reason" placement="top">
            <el-tag size="small" type="danger" effect="plain">禁用</el-tag>
          </el-tooltip>
          <span v-else-if="row.status === 'pending'" class="small muted">可触达</span>
          <span v-else class="small muted">—</span>
        </template>
      </el-table-column>
      <el-table-column prop="owner" label="负责人" width="110" />
      <el-table-column label="截止 / SLA" width="170">
        <template #default="{ row }">
          <span>{{ row.due_at?.slice(0, 16).replace('T', ' ') ?? '—' }}</span>
          <span v-if="row.sla_hours" class="small muted">（{{ row.sla_hours }}h）</span>
        </template>
      </el-table-column>
      <el-table-column label="资格合同" min-width="170" show-overflow-tooltip>
        <template #default="{ row }">
          <span class="small" :title="row.required.join(' ∧ ')">必备 {{ row.required.map(stateKeyLabel).join(' ∧ ') || '—' }}</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="360" fixed="right">
        <template #default="{ row }">
          <el-button size="small" link type="primary" @click="openDetail(row)">详情</el-button>
          <!-- 渠道触达（模拟适配器，草稿/预检/确认/执行显式分步） -->
          <el-button size="small" link type="primary" @click="openChannel(row)">渠道</el-button>
          <el-button size="small" link type="primary" @click="assist(row)">话术</el-button>
          <el-button
            v-if="canGovern && (row.status === 'pending' || row.status === 'contacted')"
            size="small"
            link
            type="warning"
            @click="askAssign(row)"
          >分派</el-button>
          <el-button
            v-for="s in nextStatuses(row.status)"
            :key="s"
            size="small"
            link
            :type="s === 'cancelled' ? 'info' : 'primary'"
            :disabled="s !== 'cancelled' && !!row.blocked_reason"
            :title="s !== 'cancelled' && row.blocked_reason ? row.blocked_reason : undefined"
            @click="transition(row, s)"
          >→ {{ statusLabels[s] ?? s }}</el-button>
          <el-button v-if="row.status === 'contacted'" size="small" link type="success" @click="outcome(row, 'converted')">记录转化</el-button>
          <el-button v-if="row.status === 'contacted'" size="small" link type="danger" @click="outcome(row, 'lost')">记录未成</el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-empty v-if="!actions.length" description="没有匹配的行动" :image-size="70" />
    <p class="small muted" style="margin: 10px 0 0">
      预检与状态迁移由服务器重验（缺 Principal 默认拒绝）；频控与依据变化在服务器端强制；模型生成文案与已触达事实分开。
    </p>
  </div>

  <!-- G13：发起行动对话框（资格预检先行） -->
  <el-dialog v-model="createVisible" title="发起行动" width="520px">
    <div class="form-grid" style="display: grid; grid-template-columns: 1fr 1fr; gap: 10px">
      <div style="display: flex; flex-direction: column; gap: 4px">
        <label style="font-size: 12px; color: #606266">客户</label>
        <el-select v-model="createForm.customer_id" filterable size="default">
          <el-option v-for="c in customer.list" :key="c.id" :value="c.id" :label="`${c.name}（${c.id}）`" />
        </el-select>
      </div>
      <div style="display: flex; flex-direction: column; gap: 4px">
        <label style="font-size: 12px; color: #606266">标题</label>
        <el-input v-model="createForm.title" size="default" />
      </div>
      <div style="display: flex; flex-direction: column; gap: 4px">
        <label style="font-size: 12px; color: #606266">行动类型</label>
        <el-select v-model="createForm.action_type" size="default">
          <el-option value="customer_service" label="客户服务" />
          <el-option value="marketing" label="营销触达" />
          <el-option value="referral" label="转介" />
        </el-select>
      </div>
      <div style="display: flex; flex-direction: column; gap: 4px">
        <label style="font-size: 12px; color: #606266">产品</label>
        <el-input v-model="createForm.product" size="default" />
      </div>
      <div style="display: flex; flex-direction: column; gap: 4px">
        <label style="font-size: 12px; color: #606266">必备依据（完整状态键）</label>
        <el-input v-model="createForm.basis_key" size="default" placeholder="intent:education_fund" />
      </div>
      <div style="display: flex; flex-direction: column; gap: 4px">
        <label style="font-size: 12px; color: #606266">截止天数</label>
        <el-input-number v-model="createForm.due_days" :min="1" :max="90" size="default" />
      </div>
    </div>
    <div class="flex-row" style="margin-top: 12px">
      <el-button size="small" @click="precheckQualify">资格预检（不落库）</el-button>
      <span v-if="createQual" class="small" :style="{ color: createQual.allow ? '#67c23a' : '#f56c6c' }">
        预检：{{ createQual.allow ? '通过' : '不通过' }}{{ createQual.reason_code ? ' · ' + createQual.reason_code : '' }}
      </span>
    </div>
    <template #footer>
      <el-button size="default" @click="createVisible = false">取消</el-button>
      <el-button size="default" type="primary" :loading="createBusy" @click="submitCreate">创建（服务器重验资格）</el-button>
    </template>
  </el-dialog>

  <!-- 分派负责人对话框 -->
  <el-dialog :model-value="!!assignTarget" title="分派负责人" width="420px" @update:model-value="assignTarget = null">
    <p class="small muted" style="margin: 0 0 10px">
      「{{ assignTarget?.title }}」当前负责人 {{ assignTarget?.owner || '未分派' }}；lead 只能在名下范围内改派，服务器重验归属与状态。
    </p>
    <el-input v-model="assignOwner" placeholder="新负责人，如 rm_demo_1" />
    <template #footer>
      <el-button size="default" @click="assignTarget = null">取消</el-button>
      <el-button size="default" type="primary" :loading="assignBusy" @click="doAssign">确认分派</el-button>
    </template>
  </el-dialog>

  <!-- 行动详情 / 结果回看 -->
  <el-drawer :model-value="!!detailTarget" title="行动详情与结果回看" size="420px" @update:model-value="detailTarget = null">
    <template v-if="detailTarget">
      <h4 style="margin: 0 0 8px">{{ detailTarget.title }}</h4>
      <p class="small muted" style="margin: 0 0 12px">
        客户 <span :title="detailTarget.customer_id">{{ customerName(detailTarget.customer_id) }}</span> · 负责人 {{ detailTarget.owner || '未分派' }} · 状态 {{ statusLabels[detailTarget.status] ?? detailTarget.status }}
      </p>
      <!-- 详情同步展示禁用原因（与列表同一后端字段，服务器仍重验） -->
      <el-alert
        v-if="detailTarget.blocked_reason"
        :title="detailTarget.blocked_reason"
        type="warning"
        :closable="false"
        style="margin: 0 0 12px"
        show-icon
      />
      <div class="cp-card" style="margin-bottom: 12px">
        <div class="card-title" style="font-size: 13px">资格合同</div>
        <p class="small" style="margin: 4px 0" :title="detailTarget.required.join(' ∧ ')">必备：{{ detailTarget.required.map(stateKeyLabel).join(' ∧ ') || '—' }}</p>
        <p class="small" style="margin: 4px 0" :title="(detailTarget.alternatives ?? []).join(' ∨ ')">替代：{{ (detailTarget.alternatives ?? []).map((g: string[]) => g.map(stateKeyLabel).join(' ∨ ')).join('；') || '—' }}</p>
        <p class="small" style="margin: 4px 0">政策：{{ detailTarget.policy_id ?? '—' }}@v{{ detailTarget.policy_version ?? '—' }} · 阈值 {{ detailTarget.threshold ?? '—' }}</p>
      </div>
      <div class="cp-card">
        <div class="card-title" style="font-size: 13px">结果回看链（Outcome 历史）</div>
        <div v-if="detailBusy" class="small muted">加载中…</div>
        <template v-else>
          <div v-for="o in detailOutcomes" :key="o.id" class="small" style="padding: 6px 0; border-bottom: 1px dashed #ebeef5">
            <b>{{ o.outcome_type }}</b> · {{ o.manual ? '手工' : o.source }} · {{ o.created_at?.slice(0, 19).replace('T', ' ') }}
            <span v-if="o.evidence && Object.keys(o.evidence).length" class="muted" style="display: block">
              证据：{{ o.evidence.source || '—' }}{{ o.evidence.ref ? ' · ' + o.evidence.ref : '' }}
            </span>
          </div>
          <p v-if="!detailOutcomes.length" class="small muted" style="margin: 6px 0 0">暂无结果记录（触达后可记录转化/未成）</p>
        </template>
      </div>
      <div class="cp-card" style="margin-top: 12px">
        <div class="card-title" style="font-size: 13px">迁移历史（谁做、为什么、发生了什么）</div>
        <div v-if="detailBusy" class="small muted">加载中…</div>
        <template v-else>
          <div v-for="(h, i) in detailHistory" :key="i" class="small" style="padding: 6px 0; border-bottom: 1px dashed #ebeef5">
            {{ h.at?.slice(0, 19).replace('T', ' ') }} · {{ h.action }} · {{ h.actor }}{{ h.reason ? ` · ${h.reason}` : '' }}
          </div>
          <p v-if="!detailHistory.length" class="small muted" style="margin: 6px 0 0">暂无迁移记录</p>
        </template>
      </div>
    </template>
  </el-drawer>

  <!-- 渠道触达对话框（preview→prepare→confirm→execute，模拟适配器） -->
  <el-dialog v-model="channelVisible" title="渠道触达（模拟适配器）" width="640px" @closed="channelTarget = null">
    <template v-if="channelTarget">
      <p class="small muted" style="margin: 0 0 10px">
        「{{ channelTarget.title }}」· 客户 {{ customerName(channelTarget.customer_id) }} · 状态机由服务器逐环节重验（确认不是执行的永久通行证）。
      </p>
      <div class="flex-row" style="margin-bottom: 10px">
        <el-select v-model="channelKind" size="default" style="width: 140px">
          <el-option value="sms" label="短信" />
          <el-option value="app_push" label="App 推送" />
        </el-select>
        <el-button size="default" type="primary" :disabled="channelBusy || !!channelMsg" @click="chPreview">① 生成草稿（不发送）</el-button>
        <el-button size="default" :disabled="channelBusy || !channelMsg || channelMsg.status !== 'draft'" @click="chPrepare">② 预检</el-button>
        <el-button size="default" :disabled="channelBusy || !channelMsg || channelMsg.status !== 'prepared'" @click="chConfirm">③ 确认</el-button>
        <el-button size="default" type="success" :disabled="channelBusy || !channelMsg || (channelMsg.status !== 'confirmed' && channelMsg.status !== 'queued')" @click="chExecute">④ 执行（模拟发送）</el-button>
        <el-button size="default" type="danger" plain :disabled="channelBusy || !channelMsg || ['sent', 'failed', 'cancelled'].includes(channelMsg.status)" @click="chCancel">取消</el-button>
      </div>
      <el-alert v-if="channelErr" :title="channelErr" type="error" :closable="false" style="margin-bottom: 10px" show-icon />
      <template v-if="channelMsg">
        <div class="cp-card">
          <div class="flex-between" style="margin-bottom: 6px">
            <b class="small">{{ channelMsg.channel === 'sms' ? '短信' : 'App 推送' }} · {{ chStatusLabels[channelMsg.status] ?? channelMsg.status }}</b>
            <el-tag size="small" type="warning" effect="plain">模拟适配器 · 无真实外部渠道</el-tag>
          </div>
          <pre class="small" style="white-space: pre-wrap; margin: 0 0 6px; font-family: inherit">{{ channelMsg.content }}</pre>
          <p class="small muted" style="margin: 0">
            模板 {{ channelMsg.template_id }}@v{{ channelMsg.template_version }} · 凭证到期 {{ channelMsg.confirm_expires_at?.slice(0, 19).replace('T', ' ') ?? '—' }}
            <template v-if="channelMsg.receipt?.synthetic"> · 回执 synthetic={{ channelMsg.receipt.synthetic }}</template>
          </p>
        </div>
      </template>
      <div v-if="channelHistory.length" class="cp-card" style="margin-top: 10px">
        <div class="card-title" style="font-size: 13px">该行动历史消息</div>
        <div v-for="h in channelHistory" :key="h.id" class="small" style="padding: 4px 0; border-bottom: 1px dashed #ebeef5">
          {{ h.created_at?.slice(0, 19).replace('T', ' ') }} · {{ h.channel }} · {{ chStatusLabels[h.status] ?? h.status }}{{ h.receipt?.synthetic ? ' · 模拟回执' : '' }}
        </div>
      </div>
    </template>
  </el-dialog>
</template>
