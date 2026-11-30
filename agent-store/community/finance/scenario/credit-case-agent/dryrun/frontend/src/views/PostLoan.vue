<template>
  <div class="tab-page">
    <el-skeleton v-if="loading && !state" :rows="6" animated />
    <div v-else-if="!state" class="empty-hint">案件不存在或后端不可用</div>
    <template v-else>
      <!-- 事件投递 -->
      <div class="panel-card">
        <div class="panel-title">投递模拟外部事件（五类路由）</div>
        <div class="panel-body">
          <div class="deliver-bar">
            <el-select v-model="evForm.type" size="small" style="width: 200px">
              <el-option label="重大诉讼" value="lawsuit" />
              <el-option label="交易异常" value="transaction_anomaly" />
              <el-option label="财报更新" value="financial_report_update" />
              <el-option label="担保人评级下调" value="guarantor_downgrade" />
              <el-option label="环保处罚" value="environmental_penalty" />
            </el-select>
            <el-input v-model="evForm.detail" size="small" style="flex: 1"
              placeholder="事件详情，如：新增重大诉讼 890 万（被告）" />
            <el-button size="small" type="primary" :loading="delivering" @click="deliver">
              投递事件
            </el-button>
          </div>
          <div class="route-hint">
            路由规则：存续案件→增量调查；重复→isNew=false；24h 同类→抑制；拒贷/关闭→只留痕；等待材料+财报→自动恢复
          </div>
          <div v-if="lastDeliver" class="deliver-result">
            <el-tag :type="routeTag(lastDeliver.routed)" size="small">
              {{ routeText(lastDeliver.routed) }}
            </el-tag>
            <span v-if="lastDeliver.taskId" class="muted">增量任务：{{ lastDeliver.taskId }}</span>
            <span v-else-if="lastDeliver.routed === 'duplicate'" class="muted">isNew=false，不重复调查</span>
            <span v-else-if="lastDeliver.routed === 'suppressed'" class="muted">
              已抑制（24h 窗口），留痕于审计
            </span>
            <span v-else-if="lastDeliver.routed === 'dismissed'" class="muted">案件已关闭，仅留痕</span>
          </div>
        </div>
      </div>

      <!-- 贷后监测计划 -->
      <div class="panel-card" style="margin-top: 12px">
        <div class="panel-title">贷后监测计划（{{ plans.length }} 项）</div>
        <div class="panel-body">
          <div v-if="plansError" class="empty-hint" style="color: #f56c6c">
            监测计划加载失败：{{ plansError }}（接口 /api/cases/{{ props.caseId }}/post-loan-plans）
          </div>
          <div v-else-if="!plans.length" class="empty-hint">
            本案尚未放款或未建立贷后监测计划；放款执行后由 Agent 生成监测计划
          </div>
          <div v-for="p in plans" :key="p.subject" class="plan-card">
            <div class="plan-line1">
              <el-tag :type="p.status === 'pending' ? 'warning' : p.status === 'done' ? 'success' : 'info'" size="small">
                {{ planText(p.status) }}
              </el-tag>
              <span class="plan-subject">{{ bizText(p.subject) }}</span>
              <span class="plan-owner">{{ bizText(p.owner) }}</span>
            </div>
            <div class="plan-line2">所需证据：{{ bizText(p.requiredEvidence) }}</div>
            <div class="plan-line2">截止：{{ p.deadline }} · 完成标准：{{ bizText(p.completionCriteria) }}</div>
          </div>
        </div>
      </div>

      <!-- 收件箱 -->
      <div class="panel-card" style="margin-top: 12px">
        <div class="panel-title-row">
          <span class="panel-title">外部事件收件箱（待处理 {{ pendingInbox.length }} / 共 {{ inbox.length }}）</span>
          <el-button size="small" type="primary" plain @click="goInvestigation">去发起增量调查</el-button>
        </div>
        <div class="panel-body">
          <div v-if="!inbox.length" class="empty-hint">暂无外部事件</div>
          <el-table v-else :data="inbox" size="small">
            <el-table-column label="类型" width="120">
              <template #default="{ row }">{{ inboxTypeText(row.type) }}</template>
            </el-table-column>
            <el-table-column prop="title" label="标题" min-width="180" show-overflow-tooltip>
              <template #default="{ row }">{{ bizText(row.title) }}</template>
            </el-table-column>
            <el-table-column label="优先级" width="70">
              <template #default="{ row }">
                <el-tag :type="row.priority === 'high' ? 'danger' : row.priority === 'medium' ? 'warning' : 'info'" size="small">
                  {{ { high: '高', medium: '中', low: '低' }[row.priority] || row.priority }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="90">
              <template #default="{ row }">
                <el-tag :type="row.status === 'pending' ? 'warning' : 'info'" size="small">
                  {{ { pending: '待处理', verified: '已核实', noted: '已留痕' }[row.status] || row.status }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="核实结果" width="90">
              <template #default="{ row }">
                <span v-if="row.verificationResult" class="muted">{{ vrText(row.verificationResult) }}</span>
                <span v-else class="muted">—</span>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="180">
              <template #default="{ row }">
                <template v-if="row.status === 'pending'">
                  <el-button size="small" text type="success" @click="verify(row, 'confirmed')">确认</el-button>
                  <el-button size="small" text type="warning" @click="verify(row, 'needs_more')">需补充</el-button>
                  <el-button size="small" text type="info" @click="verify(row, 'dismissed')">忽略</el-button>
                </template>
                <span v-else class="muted">{{ row.verifiedBy || '—' }}</span>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </div>

      <!-- 处置任务 -->
      <div class="panel-card" style="margin-top: 12px">
        <div class="panel-title">贷后处置任务（{{ actions.length }} 项）</div>
        <div class="panel-body">
          <div class="action-bar">
            <el-select v-model="newAction.type" size="small" style="width: 110px">
              <el-option label="监测" value="monitor" />
              <el-option label="预警" value="alert" />
              <el-option label="处置" value="disposition" />
              <el-option label="走访" value="field_visit" />
              <el-option label="报告" value="report" />
            </el-select>
            <el-input v-model="newAction.title" size="small" style="flex: 1"
              placeholder="处置任务内容，如：冻结新增用信并启动提前收贷预案评估" />
            <el-button size="small" @click="createAction">创建（Agent/人工）</el-button>
          </div>
          <div v-if="!actions.length" class="empty-hint">暂无处置任务</div>
          <el-table v-else :data="actions" size="small" style="margin-top: 8px">
            <el-table-column label="类型" width="80">
              <template #default="{ row }">{{ actTypeText(row.type) }}</template>
            </el-table-column>
            <el-table-column prop="title" label="内容" min-width="200" show-overflow-tooltip>
              <template #default="{ row }">{{ bizText(row.title) }}</template>
            </el-table-column>
            <el-table-column label="来源" width="90">
              <template #default="{ row }">{{ srcText(row.source) }}</template>
            </el-table-column>
            <el-table-column label="责任人" width="110">
              <template #default="{ row }">
                <span v-if="row.assignee">{{ row.assignee }}</span>
                <span v-else class="muted">{{ row.owner }}</span>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="90">
              <template #default="{ row }">
                <el-tag :type="row.status === 'done' ? 'success' : row.status === 'assigned' ? 'primary' : 'warning'" size="small">
                  {{ actText(row.status) }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="170">
              <template #default="{ row }">
                <template v-if="row.status === 'pending'">
                  <el-button size="small" text type="primary" @click="assign(row)">接受/指派</el-button>
                </template>
                <template v-else-if="row.status === 'assigned'">
                  <el-button size="small" text type="success" @click="complete(row)">完成闭环</el-button>
                </template>
                <span v-else class="muted" :title="row.completionResult">{{ row.completedBy }}</span>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </div>
    </template>

    <!-- 指派对话框 -->
    <el-dialog v-model="assignVisible" title="接受/调整处置建议（人工接管）" width="420px">
      <el-form label-position="top" size="small">
        <el-form-item label="指派责任人">
          <el-input v-model="assignForm.assignee" style="width: 240px" placeholder="如：PL-001" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button size="small" @click="assignVisible = false">取消</el-button>
        <el-button size="small" type="primary" @click="doAssign">确认指派</el-button>
      </template>
    </el-dialog>

    <!-- 完成对话框 -->
    <el-dialog v-model="completeVisible" title="完成处置（写入审计闭环）" width="440px">
      <el-form label-position="top" size="small">
        <el-form-item label="处置结果说明">
          <el-input v-model="completeForm.result" type="textarea" :rows="3"
            placeholder="如：已完成：追加抵押物评估，客户签署补充协议" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button size="small" @click="completeVisible = false">取消</el-button>
        <el-button size="small" type="success" @click="doComplete">确认完成</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { api } from '@/api'
import { useCaseState, bizText, dispositionTypeText } from '@/composables'

const props = defineProps({ caseId: { type: String, required: true } })
const caseIdRef = computed(() => props.caseId)
const { state, loading, reload } = useCaseState(caseIdRef)

const evForm = ref({ type: 'lawsuit', detail: '' })
const delivering = ref(false)
const lastDeliver = ref(null)
const inbox = ref([])
const actions = ref([])
const plansError = ref('')
const newAction = ref({ type: 'disposition', title: '' })
const assignVisible = ref(false)
const assignForm = ref({ actionId: '', assignee: 'PL-001' })
const completeVisible = ref(false)
const completeForm = ref({ actionId: '', result: '' })

const plans = ref([])
const pendingInbox = computed(() => inbox.value.filter((i) => i.status === 'pending'))

/** G05：事件示例按当前案件授信动态计算（不硬编码与他案匹配的金额比例） */
const caseAmount = computed(() => state.value?.case?.amount || 0)
function buildEventSample(amt) {
  if (!amt) return '新增重大诉讼（被告），请补充涉案金额与案由'
  const sample = Math.round(amt * 0.25)
  const ratio = ((sample / amt) * 100).toFixed(1)
  return `新增重大诉讼 ${Math.round(sample / 10000)} 万（被告），占授信 ${ratio}%（示例，请按实际事件修改）`
}
watch(caseAmount, () => {
  evForm.value.detail = buildEventSample(caseAmount.value)
}, { immediate: true })

async function loadAll() {
  const cid = props.caseId
  plansError.value = ''
  inbox.value = await api.get(`/api/cases/${cid}/inbox`).catch(() => [])
  actions.value = await api.get(`/api/cases/${cid}/post-loan-actions`).catch(() => [])
  try {
    plans.value = await api.get(`/api/cases/${cid}/post-loan-plans`)
  } catch (e) {
    // G09：接口失败显式呈现错误态，不伪装成业务空态
    plans.value = []
    plansError.value = e.message || '请求失败'
  }
}

async function deliver() {
  if (!evForm.value.detail.trim()) {
    ElMessage.warning('事件详情必填')
    return
  }
  delivering.value = true
  try {
    lastDeliver.value = await api.post(`/api/cases/${props.caseId}/events/deliver`, {
      type: evForm.value.type, detail: evForm.value.detail,
    })
    const r = lastDeliver.value
    if (r.routed === 'incremental') {
      ElMessage.success(`已触发增量调查：${r.taskId}，正在跳转调查工作台`)
      goInvestigation()
      // 首次切页签时 Investigation 尚未挂载，事件可能早于监听注册：
      // 全局 pending 变量 + 延迟事件双通道兜底
      window.__pendingAttachTask = r.taskId
      setTimeout(() => {
        window.dispatchEvent(new CustomEvent('attach-task', { detail: r.taskId }))
      }, 250)
    }
    else if (r.routed === 'auto_resumed') ElMessage.success('材料到达，调查已恢复')
    else ElMessage.info(routeText(r.routed))
    await loadAll()
    reload()
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    delivering.value = false
  }
}

async function verify(row, result) {
  try {
    await api.post(`/api/cases/${props.caseId}/inbox/${row.itemId}/verify`, { result })
    ElMessage.success(result === 'confirmed' ? '已核实；如需跟进，可在调查工作台发起增量调查' : '已核实')
    await loadAll()
  } catch (e) {
    ElMessage.error(e.message)
  }
}

/** R4/B3：跳转调查工作台（事件→调查衔接） */
function goInvestigation() {
  window.dispatchEvent(new CustomEvent('go-tab', { detail: { tab: 'investigation' } }))
}

async function createAction() {
  if (!newAction.value.title.trim()) {
    ElMessage.warning('处置内容必填')
    return
  }
  try {
    await api.post(`/api/cases/${props.caseId}/post-loan-actions`, {
      type: newAction.value.type, title: newAction.value.title, source: 'human',
    })
    ElMessage.success('处置任务已创建')
    newAction.value.title = ''
    await loadAll()
  } catch (e) {
    ElMessage.error(e.message)
  }
}

function assign(row) {
  assignForm.value.actionId = row.actionId
  assignVisible.value = true
}

async function doAssign() {
  try {
    await api.post(
      `/api/cases/${props.caseId}/post-loan-actions/${assignForm.value.actionId}/assign`,
      { assignee: assignForm.value.assignee },
    )
    ElMessage.success('已指派（人工接管）')
    assignVisible.value = false
    await loadAll()
  } catch (e) {
    ElMessage.error(e.message)
  }
}

function complete(row) {
  completeForm.value.actionId = row.actionId
  completeForm.value.result = ''
  completeVisible.value = true
}

async function doComplete() {
  if (!completeForm.value.result.trim()) {
    ElMessage.warning('处置结果必填')
    return
  }
  try {
    await api.post(
      `/api/cases/${props.caseId}/post-loan-actions/${completeForm.value.actionId}/complete`,
      { result: completeForm.value.result },
    )
    ElMessage.success('处置已闭环并写入审计')
    completeVisible.value = false
    await loadAll()
  } catch (e) {
    ElMessage.error(e.message)
  }
}

function routeText(r) {
  return { incremental: '增量调查', duplicate: '重复事件', suppressed: '已抑制',
           dismissed: '仅留痕', auto_resumed: '自动恢复' }[r] || r
}
function routeTag(r) {
  return { incremental: 'primary', duplicate: 'info', suppressed: 'warning',
           dismissed: 'info', auto_resumed: 'success' }[r] || 'info'
}
function vrText(v) {
  return { confirmed: '已确认', dismissed: '已忽略', needs_more: '需补充' }[v] || v
}
function planText(s) {
  return { pending: '进行中', done: '已完成', overdue: '已逾期' }[s] || s
}
function actTypeText(t) {
  return dispositionTypeText(t)
}
function actText(s) {
  return { pending: '待接管', assigned: '已指派', done: '已闭环' }[s] || s
}
function srcText(s) {
  return { agent: 'Agent', human: '人工', event: '事件触发', playbook: 'Playbook' }[s] || s
}
function inboxTypeText(t) {
  return { external_risk_event: '外部风险', judicial: '司法涉诉', regulatory_penalty: '监管处罚',
           market_signal: '市场信号', borrower_request: '借款人请求' }[t] || t
}

watch(() => props.caseId, loadAll, { immediate: true })
</script>

<style scoped>
.muted { color: #909399; font-size: 12px; }
.panel-title-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.deliver-bar {
  display: flex;
  gap: 10px;
  align-items: center;
}
.route-hint {
  margin-top: 8px;
  font-size: 12px;
  color: #909399;
}
.deliver-result {
  margin-top: 10px;
  display: flex;
  align-items: center;
  gap: 10px;
}
.plan-card {
  border: 1px solid #e4e7ed;
  border-radius: 6px;
  padding: 10px 12px;
  margin-bottom: 8px;
}
.plan-line1 {
  display: flex;
  align-items: center;
  gap: 8px;
}
.plan-subject { font-weight: 600; }
.plan-owner { margin-left: auto; color: #909399; font-size: 12px; }
.plan-line2 {
  margin-top: 4px;
  font-size: 13px;
  color: #606266;
}
.action-bar {
  display: flex;
  gap: 10px;
  align-items: center;
}
</style>
