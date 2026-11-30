<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { api, errText } from '@/api/client'
import { useCustomer } from '@/stores/customer'

const customer = useCustomer()

// —— 行为事件接入（结构化事件 → 规则引擎实时标签） ——
const evtType = ref('browse')
const evtTypes = [
  { value: 'browse', label: '浏览' },
  { value: 'purchase', label: '购买' },
  { value: 'redeem', label: '赎回' },
  { value: 'login', label: '登录' },
  { value: 'transfer_in', label: '转入' },
  { value: 'transfer_out', label: '转出' }
]
const evtProduct = ref('稳健理财90天')
const evtCategory = ref('理财')
const evtCategories = ['理财', '基金', '保险', '存款', '贵金属', '转账', '未分类']
const evtTime = ref('')
const evtPurposeNote = ref('')
// 交易类结构化金额字段（amount/currency/product；非交易类后端静默忽略）
const TRANSACTION_TYPES = ['purchase', 'redeem', 'transfer_in', 'transfer_out']
const evtAmount = ref('')
const evtCurrency = ref('CNY')
const evtResult = ref<Record<string, any> | null>(null)
const evtError = ref('')
const evtBusy = ref(false)
const isTxType = () => TRANSACTION_TYPES.includes(evtType.value)

// —— 非结构化对话接入（电话银行通话 → LLM 意图重萃取） ——
const convChannel = ref('phone')
const convChannels = [
  { value: 'phone', label: '电话银行' },
  { value: 'meeting', label: '面谈纪要' },
  { value: 'sms', label: '短信' },
  { value: 'push', label: '推送' }
]
const convText = ref('我想给孩子准备年金，用于教育')
const convTime = ref('')
const convResult = ref<Record<string, any> | null>(null)
const convError = ref('')
const convBusy = ref(false)

// —— 列表 ——
const events = ref<Array<Record<string, any>>>([])
const conversations = ref<Array<Record<string, any>>>([])
const dead = ref<Array<Record<string, any>>>([])
const listTab = ref('recent')

function newKey(): string {
  return `ui-${Date.now()}-${Math.floor(Math.random() * 1000)}`
}
const evtKey = ref(newKey())
const convKey = ref(newKey())

// 输入内容变更自动换幂等键——同键不同内容会被后端 409 拒绝，
// 前端在用户改内容后换新键，避免"改内容重发"踩冲突；键展示当前值。
watch([evtType, evtProduct, evtCategory, evtTime, evtPurposeNote, evtAmount, evtCurrency], () => { evtKey.value = newKey() })
watch([convChannel, convText, convTime], () => { convKey.value = newKey() })

async function loadLists() {
  const safe = async <T>(fn: () => Promise<T>, fb: T): Promise<T> => {
    try {
      return await fn()
    } catch {
      return fb
    }
  }
  events.value = (await safe(() => api.get<{ items: any[] }>('/api/events?limit=50'), { items: [] })).items
  // 最近会话独立分区——conversation 类事件单独拉取，不与结构化行为事件混排
  conversations.value = (
    await safe(() => api.get<{ items: any[] }>('/api/events?limit=50&event_type=conversation'), { items: [] })
  ).items
  dead.value = (await safe(() => api.get<{ items: any[] }>('/api/events/quarantine'), { items: [] })).items
}

onMounted(() => {
  if (!customer.list.length) customer.load()
  loadLists()
})

async function submitEvent() {
  if (!customer.selectedId || evtBusy.value) return
  evtBusy.value = true
  evtError.value = ''
  evtResult.value = null
  try {
    // 交易类才提交金额字段；非交易类不上送（后端收到也静默忽略）
    const txFields: Record<string, unknown> = {}
    if (isTxType()) {
      if (evtAmount.value) txFields.amount = evtAmount.value
      if (evtCurrency.value) txFields.currency = evtCurrency.value
      if (evtProduct.value) txFields.product = evtProduct.value
    }
    evtResult.value = await api.post<Record<string, any>>('/api/events', {
      customer_id: customer.selectedId,
      source_namespace: 'crm',
      source_event_id: evtKey.value,
      event_type: evtType.value,
      raw_text: `客户${evtTypes.find((t) => t.value === evtType.value)?.label ?? evtType.value}${evtProduct.value}`,
      payload: { product: evtProduct.value, category: evtCategory.value, purpose_note: evtPurposeNote.value },
      occurred_at: evtTime.value || null,
      marketing_flag: evtPurposeNote.value.includes('营销'),
      ...txFields
    })
    await loadLists()
  } catch (e) {
    evtError.value = errText(e)
  } finally {
    evtBusy.value = false
  }
}

async function submitConversation() {
  if (!customer.selectedId || convBusy.value) return
  convBusy.value = true
  convError.value = ''
  convResult.value = null
  try {
    convResult.value = await api.post<Record<string, any>>('/api/events', {
      customer_id: customer.selectedId,
      source_namespace: 'conversation',
      source_event_id: convKey.value,
      event_type: 'conversation',
      raw_text: convText.value,
      channel: convChannel.value,
      occurred_at: convTime.value || null
    })
    await loadLists()
  } catch (e) {
    convError.value = errText(e)
  } finally {
    convBusy.value = false
  }
}

// 按后端真实返回呈现处理结果，不虚称"画像已刷新"
function recomputeText(r: Record<string, any>): string {
  if (r.duplicate) return '重复接收（幂等命中，不重复入库）'
  if (r.recompute_status === 'succeeded') {
    const pub = Number(r.published_states ?? 0)
    const dec = Number(r.decisions ?? 0)
    if (pub > 0) return `重算完成：发布 ${pub} 个状态变化（${dec} 条裁决）`
    return `重算完成：无状态变化（裁决 ${dec} 条，本次事件未改变当前画像）`
  }
  if (r.recompute_status === 'pending') return '已入重算队列（pending），后台处理后更新'
  if (r.recompute_status === 'failed') return '重算失败（见失败队列），同键可安全重试'
  return String(r.recompute_status ?? '')
}

// State 前后变化面板辅助（原 State → 新 State 对照）
function changeLabel(c: string): string {
  if (c === 'new') return '新增'
  if (c === 'changed') return '变化'
  if (c === 'ended') return '终止'
  return c
}
function stateBrief(s: Record<string, any> | null): string {
  if (!s) return '（无）'
  const parts: string[] = []
  if (s.status) parts.push(`status=${s.status}`)
  if (s.value !== undefined) parts.push(`value=${JSON.stringify(s.value)}`)
  return parts.join(' ') || JSON.stringify(s)
}
function stateChangesText(r: Record<string, any>): string {
  const sc = r.state_changes as { before_count: number; after_count: number; changes: unknown[]; unchanged_reason: string } | undefined
  if (!sc) return ''
  if (sc.changes?.length) return `State 变化：${sc.before_count} → ${sc.after_count} 条（${sc.changes.length} 项变化，见下方对照）`
  return `State 未变化：${sc.before_count} → ${sc.after_count} 条（${sc.unchanged_reason}）`
}
</script>

<template>
  <div class="ingest-layout">
    <!-- 左栏：行为事件接入 -->
    <div class="ingest-col">
      <div class="cp-card">
        <div class="card-title">⚡ 行为事件接入<span class="sub">结构化事件 → 规则引擎实时标签</span></div>
        <div class="form-grid">
          <div class="form-item">
            <label>客户</label>
            <el-select v-model="customer.selectedId" filterable size="default" placeholder="左侧选择客户">
              <el-option v-for="c in customer.list" :key="c.id" :value="c.id" :label="`${c.name}（${c.id}）`" />
            </el-select>
          </div>
          <div class="form-item">
            <label>事件类型</label>
            <el-select v-model="evtType" size="default">
              <el-option v-for="t in evtTypes" :key="t.value" :value="t.value" :label="t.label + '（演示）'" />
            </el-select>
          </div>
          <div class="form-item">
            <label>产品名称</label>
            <el-input v-model="evtProduct" size="default" placeholder="产品名称" />
          </div>
          <div class="form-item">
            <label>产品大类</label>
            <el-select v-model="evtCategory" size="default">
              <el-option v-for="c in evtCategories" :key="c" :value="c" :label="c" />
            </el-select>
          </div>
          <div class="form-item">
            <label>事件时间</label>
            <el-input v-model="evtTime" size="default" placeholder="默认当前，可补录（ISO）" />
          </div>
          <div class="form-item">
            <label>用途说明</label>
            <el-input v-model="evtPurposeNote" size="default" placeholder="合规审计留痕" />
          </div>
          <template v-if="isTxType()">
            <div class="form-item">
              <label>金额（交易类）</label>
              <el-input v-model="evtAmount" size="default" placeholder="如 50000.00，须为正数" />
            </div>
            <div class="form-item">
              <label>币种（交易类）</label>
              <el-input v-model="evtCurrency" size="default" placeholder="CNY" />
            </div>
          </template>
        </div>
        <p v-if="!isTxType()" class="small muted" style="margin: 6px 0 0">
          当前事件类型非交易类（{{ evtType }}），金额/币种/产品结构化字段不适用，提交后端将忽略。
        </p>
        <div class="flex-row" style="margin-top: 10px">
          <el-button type="primary" :disabled="evtBusy || !customer.selectedId" @click="submitEvent">接入事件</el-button>
          <el-button size="small" text @click="evtKey = newKey()">更换幂等键</el-button>
          <span class="small muted">幂等键 {{ evtKey }}（输入变更自动换新键，避免同键改内容 409）</span>
        </div>
        <p v-if="evtError" class="small" style="color: #f56c6c">{{ evtError }}</p>
        <el-alert
          v-if="evtResult"
          :title="recomputeText(evtResult)"
          :type="evtResult.duplicate ? 'warning' : 'success'"
          :closable="false"
          class="mt8"
          show-icon
        >
          <div class="small">事件 {{ evtResult.event_id }} · 接收身份 {{ evtResult.accepted_source_id }}</div>
        </el-alert>
        <!-- State 前后变化面板（原 State → 新 State） -->
        <div v-if="evtResult?.state_changes" class="mt8" style="border: 1px dashed #e4e7ed; border-radius: 4px; padding: 8px 10px">
          <div class="small" style="font-weight: 600">State 变化对照</div>
          <p class="small muted" style="margin: 4px 0">{{ stateChangesText(evtResult) }}</p>
          <div v-for="c in evtResult.state_changes.changes" :key="c.state_key + String(c.change)" class="small" style="margin: 3px 0">
            <el-tag size="small" :type="c.change === 'new' ? 'success' : c.change === 'ended' ? 'danger' : 'warning'" style="margin-right: 6px">{{ changeLabel(String(c.change)) }}</el-tag>
            <span class="mono">{{ c.state_key }}</span>
            <span class="muted">：{{ stateBrief(c.from) }} → {{ stateBrief(c.to) }}</span>
          </div>
          <p v-if="!evtResult.state_changes.changes?.length" class="small muted" style="margin: 4px 0">
            {{ evtResult.state_changes.unchanged_reason }}
          </p>
        </div>
      </div>
    </div>

    <!-- 右栏：非结构化对话接入 -->
    <div class="ingest-col">
      <div class="cp-card">
        <div class="card-title">📞 非结构化对话接入<span class="sub">电话银行通话 → LLM 意图重萃取</span></div>
        <div class="form-grid">
          <div class="form-item">
            <label>渠道</label>
            <el-select v-model="convChannel" size="default">
              <el-option v-for="c in convChannels" :key="c.value" :value="c.value" :label="c.label" />
            </el-select>
          </div>
        </div>
        <div class="form-item" style="margin-top: 10px">
          <label>通话内容</label>
          <el-input
            v-model="convText"
            type="textarea"
            :rows="5"
            placeholder="粘贴通话内容 / 客户原话纪要"
          />
        </div>
        <div class="form-item" style="margin-top: 10px">
          <label>通话发生时间</label>
          <el-input v-model="convTime" size="default" placeholder="留空表示发生时间未知（接收时间即处理基准）" />
        </div>
        <div class="flex-row" style="margin-top: 10px">
          <el-button type="primary" :disabled="convBusy || !customer.selectedId" @click="submitConversation">接入通话</el-button>
          <el-button size="small" text @click="convKey = newKey()">更换幂等键</el-button>
          <span class="small muted">幂等键 {{ convKey }}（输入变更自动换新键，避免同键改内容 409）</span>
        </div>
        <p v-if="convError" class="small" style="color: #f56c6c">{{ convError }}</p>
        <el-alert
          v-if="convResult"
          :title="recomputeText(convResult)"
          :type="convResult.duplicate ? 'warning' : 'success'"
          :closable="false"
          class="mt8"
          show-icon
        >
          <div class="small">事件 {{ convResult.event_id }} · 意图标签由萃取流水线生成并留痕</div>
        </el-alert>
        <!-- 对话事件同样展示 State 前后变化面板 -->
        <div v-if="convResult?.state_changes" class="mt8" style="border: 1px dashed #e4e7ed; border-radius: 4px; padding: 8px 10px">
          <div class="small" style="font-weight: 600">State 变化对照</div>
          <p class="small muted" style="margin: 4px 0">{{ stateChangesText(convResult) }}</p>
          <div v-for="c in convResult.state_changes.changes" :key="c.state_key + String(c.change)" class="small" style="margin: 3px 0">
            <el-tag size="small" :type="c.change === 'new' ? 'success' : c.change === 'ended' ? 'danger' : 'warning'" style="margin-right: 6px">{{ changeLabel(String(c.change)) }}</el-tag>
            <span class="mono">{{ c.state_key }}</span>
            <span class="muted">：{{ stateBrief(c.from) }} → {{ stateBrief(c.to) }}</span>
          </div>
          <p v-if="!convResult.state_changes.changes?.length" class="small muted" style="margin: 4px 0">
            {{ convResult.state_changes.unchanged_reason }}
          </p>
        </div>
      </div>
    </div>
  </div>

  <!-- 最近事件 / 死信队列 -->
  <div class="cp-card" style="margin-top: 12px">
    <div class="flex-between">
      <el-radio-group v-model="listTab" size="small">
        <el-radio-button value="recent">最近事件（{{ events.length }}）</el-radio-button>
        <el-radio-button value="conversations">最近会话（{{ conversations.length }}）</el-radio-button>
        <el-radio-button value="dead">死信 / 失败队列（{{ dead.length }}）</el-radio-button>
      </el-radio-group>
      <span class="small muted">accepted_source_id 与 recompute 状态分离；succeeded 重试保持终态</span>
    </div>

    <el-table v-if="listTab === 'recent'" :data="events" size="small" style="margin-top: 10px">
      <el-table-column prop="id" label="事件" width="200" show-overflow-tooltip>
        <template #default="{ row }"><span class="mono">{{ row.id }}</span></template>
      </el-table-column>
      <el-table-column prop="customer_id" label="客户" width="150" />
      <el-table-column label="来源" width="160">
        <template #default="{ row }">
          {{ row.source_namespace }}<el-tag v-if="row.is_marketing" size="small" type="warning" style="margin-left: 4px">营销</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="event_type" label="类型" width="110" />
      <el-table-column prop="occurred_at" label="发生时间" min-width="170">
        <template #default="{ row }">{{ row.occurred_at ?? '—' }}</template>
      </el-table-column>
      <el-table-column prop="received_at" label="接收时间" min-width="170" />
      <el-table-column label="重算状态" width="110">
        <template #default="{ row }">
          <el-tag
            size="small"
            :type="row.recompute_status === 'succeeded' ? 'success' : row.recompute_status === 'pending' ? 'warning' : 'danger'"
          >{{ row.recompute_status }}</el-tag>
        </template>
      </el-table-column>
    </el-table>

    <el-table v-else-if="listTab === 'conversations'" :data="conversations" size="small" style="margin-top: 10px">
      <el-table-column prop="id" label="会话事件" width="200" show-overflow-tooltip>
        <template #default="{ row }"><span class="mono">{{ row.id }}</span></template>
      </el-table-column>
      <el-table-column prop="customer_id" label="客户" width="150" />
      <el-table-column prop="source_namespace" label="来源命名空间" width="160" />
      <el-table-column prop="event_type" label="类型" width="110" />
      <el-table-column prop="occurred_at" label="发生时间" min-width="170">
        <template #default="{ row }">{{ row.occurred_at ?? '—（接收时间即处理基准）' }}</template>
      </el-table-column>
      <el-table-column prop="received_at" label="接收时间" min-width="170" />
      <el-table-column label="重算状态" width="110">
        <template #default="{ row }">
          <el-tag
            size="small"
            :type="row.recompute_status === 'succeeded' ? 'success' : row.recompute_status === 'pending' ? 'warning' : 'danger'"
          >{{ row.recompute_status }}</el-tag>
        </template>
      </el-table-column>
    </el-table>

    <el-table v-else :data="dead" size="small" style="margin-top: 10px">
      <el-table-column prop="job_id" label="任务" width="200">
        <template #default="{ row }"><span class="mono">{{ row.job_id }}</span></template>
      </el-table-column>
      <el-table-column prop="customer_id" label="客户" width="150" />
      <el-table-column label="状态" width="90">
        <template #default="{ row }">
          <el-tag size="small" :type="row.status === 'dead' ? 'danger' : 'warning'">{{ row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="attempt" label="尝试" width="60" />
      <el-table-column label="错误" min-width="220">
        <template #default="{ row }"><span class="small" style="color: #f56c6c">{{ row.error }}</span></template>
      </el-table-column>
      <el-table-column prop="next_retry_at" label="下次重试" min-width="160">
        <template #default="{ row }">{{ row.next_retry_at ?? '—' }}</template>
      </el-table-column>
    </el-table>
    <el-empty
      v-if="(listTab === 'recent' && !events.length) || (listTab === 'conversations' && !conversations.length) || (listTab === 'dead' && !dead.length)"
      :description="listTab === 'dead' ? '没有死信任务' : listTab === 'conversations' ? '暂无会话事件（右侧接入通话后展示）' : '暂无事件'"
      :image-size="60"
    />
  </div>

  <p class="small muted" style="margin-top: 12px">
    合规：营销用途须客户已授权营销触达，未授权将被拒绝入库；同键不同内容返回 409 冲突。
  </p>
</template>

<style scoped>
.form-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 10px 14px; }
.form-item { display: flex; flex-direction: column; gap: 4px; }
.form-item label { font-size: 12px; color: #606266; }
.form-item .el-select, .form-item .el-input { width: 100%; }
@media (max-width: 900px) { .form-grid { grid-template-columns: 1fr; } }
</style>
