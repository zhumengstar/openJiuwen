<template>
  <div class="tab-page">
    <el-skeleton v-if="loading && !state" :rows="6" animated />
    <div v-else-if="!state" class="empty-hint">案件不存在或后端不可用</div>
    <template v-else>
      <!-- 模型建议 vs 人工审批 -->
      <div class="split-row">
        <div class="panel-card half">
          <div class="panel-title">模型建议（V{{ state.risk.version }}）</div>
          <div class="panel-body">
            <div class="reco-row">
              <el-tag :type="riskTagType(state.risk.riskLevel)">{{ riskText(state.risk.riskLevel) }}</el-tag>
              <span>{{ plainText(state.risk.agentRecommendation) || '暂无模型建议' }}</span>
            </div>
            <p class="summary">{{ plainText(state.risk.summary) || '—' }}</p>
          </div>
        </div>
        <div class="panel-card half">
          <div class="panel-title">人工审批（LLM 不代填）</div>
          <div class="panel-body">
            <el-form label-position="top" size="small">
              <el-form-item label="审批结果" required>
                <el-radio-group v-model="approval.result">
                  <el-radio value="approve">通过</el-radio>
                  <el-radio value="conditional_approve">有条件通过</el-radio>
                  <el-radio value="reject">拒绝</el-radio>
                </el-radio-group>
              </el-form-item>
              <el-form-item label="人工理由（必填，进入审计链）" required>
                <el-input v-model="approval.rationale" type="textarea" :rows="2"
                  placeholder="如：收入真实性疑点要求追加风控，压缩敞口并控制抵押率" />
              </el-form-item>
              <el-form-item v-if="approval.result === 'conditional_approve'" label="结构化审批条件">
                <div class="cond-editor">
                  <div v-for="(c, i) in approval.conditions" :key="i" class="cond-line">
                    <el-input v-model="c.name" placeholder="条件名称" style="width: 130px" size="small" />
                    <el-input v-model="c.field" placeholder="字段（如抵押率 collateral_ratio）" style="width: 130px" size="small" />
                    <el-select v-model="c.operator" style="width: 70px" size="small">
                      <el-option v-for="op in ['<=','>=','<','>','==','!=']" :key="op" :value="op" :label="op" />
                    </el-select>
                    <el-input v-model="c.threshold" placeholder="阈值" style="width: 80px" size="small" />
                    <el-button size="small" text type="danger" @click="approval.conditions.splice(i, 1)">删除</el-button>
                  </div>
                  <el-button size="small" text type="primary" @click="addCondition">+ 添加条件</el-button>
                  <div v-if="isPresentation" class="cond-hint">
                    黄金故事条件：名称「抵押率上限」，字段填系统字段名 collateral_ratio（对应抵押率），
                    运算符「不高于」，阈值 0.6（即 60%）
                  </div>
                </div>
              </el-form-item>
              <el-button type="primary" size="small" :loading="submitting" @click="submit">
                提交审批决定
              </el-button>
            </el-form>
            <div v-if="lastDecision" class="decision-card">
              <div class="decision-line">
                <el-tag :type="decTag(lastDecision.result)">{{ decText(lastDecision.result) }}</el-tag>
                <span class="muted">{{ lastDecision.humanActor }} · {{ lastDecision.createdAt?.slice(0, 19) }}</span>
              </div>
              <p class="decision-rationale">{{ lastDecision.rationale }}</p>
            </div>
          </div>
        </div>
      </div>

      <!-- 条件清单 -->
      <div class="panel-card" style="margin-top: 12px">
        <div class="panel-title">审批条件（{{ conditions.length }} 项）与豁免</div>
        <div class="panel-body">
          <div v-if="!conditions.length" class="empty-hint">
            暂无审批条件；有条件通过时提交后自动生成结构化条件
          </div>
          <el-table v-else :data="conditions" size="small">
            <el-table-column prop="conditionId" label="条件" width="100" />
            <el-table-column prop="name" label="名称" width="150" />
            <el-table-column label="验收口径" width="190">
              <template #default="{ row }">{{ conditionText(row) }}</template>
            </el-table-column>
            <el-table-column label="比对状态" width="100">
              <template #default="{ row }">
                <el-tag :type="cmpTagType(row._cmpStatus)" size="small">{{ cmpText(row._cmpStatus) }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="豁免状态" width="90">
              <template #default="{ row }">
                <el-tag v-if="row.status === 'waived'" type="info" size="small">已豁免</el-tag>
                <el-tag v-else type="warning" size="small">生效中</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="110">
              <template #default="{ row }">
                <el-button v-if="row.status !== 'waived'" size="small" text type="warning"
                  @click="openWaive(row)">人工豁免</el-button>
                <span v-else class="muted">{{ row.waivedBy }}</span>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </div>

      <!-- G08/REQ-0032：决策历史与更正链 -->
      <div class="panel-card" style="margin-top: 12px">
        <div class="panel-title">决策历史（{{ decisions.length }} 条 · 更正追加记录，原决定保留）</div>
        <div class="panel-body">
          <div v-if="!decisions.length" class="empty-hint">暂无审批决定</div>
          <el-table v-else :data="decisions" size="small">
            <el-table-column prop="decisionId" label="决定" width="110" />
            <el-table-column label="结果" width="100">
              <template #default="{ row }">
                <el-tag :type="decTag(row.result)" size="small">{{ decText(row.result) }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="类型" width="90">
              <template #default="{ row }">
                <el-tag v-if="row.decisionType === 'approval_correction'" type="warning" size="small">
                  更正
                </el-tag>
                <el-tag v-else type="info" size="small">审批</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="基于" width="70">
              <template #default="{ row }">V{{ row.basedOnVersion }}</template>
            </el-table-column>
            <el-table-column label="更正对象" width="110">
              <template #default="{ row }">
                <span v-if="row.correctionOf" class="mono">{{ row.correctionOf }}</span>
                <span v-else class="muted">—</span>
              </template>
            </el-table-column>
            <el-table-column prop="rationale" label="理由" show-overflow-tooltip />
            <el-table-column prop="humanActor" label="操作人" width="110" />
            <el-table-column prop="createdAt" label="时间" width="165" />
            <el-table-column label="操作" width="80">
              <template #default="{ row }">
                <el-button size="small" text type="warning" @click="openCorrection(row)">
                  更正
                </el-button>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </div>

      <!-- 合同与一致性矩阵 -->
      <div class="panel-card" style="margin-top: 12px">
        <div class="panel-title">
          合同要素一致性（{{ contract ? `当前修订 rev${contract.revision}` : '无合同' }}）
          <el-tag v-if="matrix.length" :type="checkedPersisted ? 'success' : 'info'" size="small" style="margin-left: 8px">
            {{ checkedPersisted ? '已留痕' : '预览（未留痕）' }}
          </el-tag>
        </div>
        <div class="panel-body">
          <div class="contract-bar">
            <el-input-number v-model="contractInput.collateral_ratio" :min="0" :max="1" :step="0.01"
              :precision="2" size="small" style="width: 130px" />
            <span class="muted">抵押率</span>
            <el-button size="small" type="primary" plain :loading="revising" @click="reviseContract">
              新增合同修订
            </el-button>
            <el-button size="small" type="primary" plain @click="runCheck"
              :disabled="!conditions.length || !contract">
              执行一致性检查（留痕）
            </el-button>
            <span v-if="isPresentation" class="cond-hint">黄金故事：先 0.75（不一致）→ 放款被 422 阻断 → 再改 0.58（一致）→ 放款成功</span>
          </div>
          <div v-if="!matrix.length" class="empty-hint">暂无比对结果：需先提交带条件的审批并新增合同修订</div>
          <template v-else>
            <div v-if="!checkedPersisted" class="cond-hint">
              当前为进入页面自动生成的纯计算预览，未写入比对记录与审计；如需留痕请点击「执行一致性检查」
            </div>
            <el-table :data="matrix" size="small" style="margin-top: 10px">
            <el-table-column prop="name" label="审批条件" width="150" />
            <el-table-column label="审批要求" width="150">
              <template #default="{ row }">{{ matrixRequirement(row) }}</template>
            </el-table-column>
            <el-table-column label="合同实际值" width="120">
              <template #default="{ row }">
                <span v-if="row.contractValue !== null">{{ conditionValue(row.field, row.contractValue) }}</span>
                <span v-else class="muted">合同未提供</span>
              </template>
            </el-table-column>
            <el-table-column label="比对结论" width="100">
              <template #default="{ row }">
                <el-tag :type="cmpTagType(row.status)" size="small">{{ cmpText(row.status) }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="差异说明" show-overflow-tooltip>
              <template #default="{ row }">{{ matrixDetail(row) }}</template>
            </el-table-column>
            </el-table>
          </template>
        </div>
      </div>

      <!-- 放款门禁 -->
      <div class="panel-card" style="margin-top: 12px">
        <div class="panel-title">放款门禁</div>
        <div class="panel-body">
          <div class="gate-bar">
            <el-button size="small" @click="checkGate" :loading="gateLoading">检查门禁</el-button>
            <!-- R17/B7：放款按钮不再被检查结果禁用——尝试放款由服务端门禁
                 裁决（422 阻断并留痕 blocked 记录），保证黄金故事第 4 步
                 可通过正常 UI 路径完成；确定性门禁语义不变 -->
            <el-button size="small" type="primary"
              :loading="disbursing" @click="disburse">
              执行放款{{ gate && !gate.passed ? '（门禁未过，将被阻断）' : '' }}
            </el-button>
            <span v-if="gate" class="gate-status" :class="gate.passed ? 'ok' : 'bad'">
              {{ gate.passed ? '✓ 门禁通过，可放款' : `✗ 未通过（${gate.reasons.length} 项）` }}
            </span>
          </div>
          <div v-if="gate && !gate.passed" class="gate-reasons">
            <div v-for="(r, i) in gate.reasons" :key="i" class="reason-row">{{ r }}</div>
          </div>
          <div v-if="disbursements.length" style="margin-top: 10px">
            <el-table :data="disbursements" size="small">
              <el-table-column prop="disbursementId" label="放款单" width="120" />
              <el-table-column label="状态" width="90">
                <template #default="{ row }">
                  <el-tag :type="row.status === 'executed' ? 'success' : 'danger'" size="small">
                    {{ row.status === 'executed' ? '已执行' : '已阻断' }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column label="阻断原因">
                <template #default="{ row }">
                  <span v-if="row.blockedReasons?.length" class="muted">{{ row.blockedReasons.join('；') }}</span>
                  <span v-else class="muted">—</span>
                </template>
              </el-table-column>
              <el-table-column prop="createdAt" label="时间" width="165" />
            </el-table>
          </div>
        </div>
      </div>
    </template>

    <!-- 豁免对话框 -->
    <el-dialog v-model="waiveVisible" title="人工豁免审批条件" width="440px">
      <el-form label-position="top" size="small">
        <el-form-item label="豁免理由（必填，进入审计链）">
          <el-input v-model="waiveForm.reason" type="textarea" :rows="3"
            placeholder="如：已取得追加连带责任保证，抵押率条件可豁免" />
        </el-form-item>
        <el-form-item label="操作者">
          <el-input v-model="waiveForm.operator" style="width: 200px" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button size="small" @click="waiveVisible = false">取消</el-button>
        <el-button size="small" type="warning" @click="doWaive">确认豁免</el-button>
      </template>
    </el-dialog>

    <!-- 决策更正对话框 -->
    <el-dialog v-model="correctionVisible" title="决策更正（追加更正记录，原决定保留）" width="480px">
      <el-form label-position="top" size="small">
        <el-form-item label="更正为">
          <el-radio-group v-model="correctionForm.result">
            <el-radio value="approve">通过</el-radio>
            <el-radio value="conditional_approve">有条件通过</el-radio>
            <el-radio value="reject">拒绝</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="更正理由（必填，进入审计链）" required>
          <el-input v-model="correctionForm.rationale" type="textarea" :rows="3"
            placeholder="如：新证据已核实收入真实性，原拒绝决定不成立" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button size="small" @click="correctionVisible = false">取消</el-button>
        <el-button size="small" type="warning" :loading="correcting" @click="doCorrection">
          提交更正
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { api, getWorkspace } from '@/api'
import { useCaseState, useOperator, riskText, riskTagType, plainText } from '@/composables'

const props = defineProps({ caseId: { type: String, required: true } })
const caseIdRef = computed(() => props.caseId)
const { state, loading, reload } = useCaseState(caseIdRef)
// 审批人身份取部署账号，不在代码内硬编码人名
const operator = useOperator('APR-001')

// R19/C 尾项（REQ0038-MODE-UI）：黄金故事演示值提示仅演示空间显示，
// 业务空间不常驻演示文案（审批/合同/放款按钮不受影响）
const isPresentation = ref(getWorkspace() === 'presentation')
let wsTimer = null
onMounted(() => {
  wsTimer = setInterval(() => {
    isPresentation.value = getWorkspace() === 'presentation'
  }, 1000)
})
onBeforeUnmount(() => clearInterval(wsTimer))

const approval = ref({
  result: 'conditional_approve',
  rationale: '',
  conditions: [{ category: 'collateral', name: '抵押率上限', field: 'collateral_ratio', operator: '<=', threshold: '0.6' }],
})
const submitting = ref(false)
const decisions = ref([])
const conditions = ref([])
const contractInput = ref({ collateral_ratio: 0.75 })
const contract = ref(null)
const matrix = ref([])
// R27/BROWSE-CHECK：当前比对结果是纯计算预览（false）还是已显式留痕（true）
const checkedPersisted = ref(false)
const revising = ref(false)
const gate = ref(null)
const gateLoading = ref(false)
const disbursing = ref(false)
const disbursements = ref([])
const waiveVisible = ref(false)
const waiveForm = ref({ reason: '', operator: '', conditionId: '' })
const correctionVisible = ref(false)
const correcting = ref(false)
const correctionForm = ref({ decisionId: '', result: 'approve', rationale: '' })

const lastDecision = computed(() => decisions.value[0] || null)

function addCondition() {
  approval.value.conditions.push({ category: 'compliance', name: '', field: '', operator: '<=', threshold: '' })
}

async function loadAll() {
  const cid = props.caseId
  const [ds, cs, ct] = await Promise.all([
    api.get(`/api/cases/${cid}/decisions`).catch(() => []),
    api.get(`/api/cases/${cid}/approval-conditions`).catch(() => []),
    api.get(`/api/cases/${cid}/contracts/latest`).catch(() => ({})),
  ])
  decisions.value = ds
  conditions.value = cs
  contract.value = ct && ct.contractId ? ct : null
  if (cs.length && ct && ct.contractId) {
    // R27/BROWSE-CHECK：页面加载/写操作后刷新只做纯计算预览（persist:false
    // 零业务写）；持久化检查由"执行一致性检查"按钮显式触发留痕
    await previewCheck()
  } else {
    matrix.value = []
    checkedPersisted.value = false
  }
  disbursements.value = await api.get(`/api/cases/${cid}/disbursements`).catch(() => [])
  gate.value = null
}

async function submit() {
  if (!approval.value.rationale.trim()) {
    ElMessage.warning('人工理由必填')
    return
  }
  submitting.value = true
  try {
    const conds = approval.value.conditions
      .filter((c) => c.name && c.field && c.threshold !== '')
      .map((c) => ({ ...c, threshold: Number(c.threshold) }))
    const r = await api.post(`/api/cases/${props.caseId}/approval`, {
      result: approval.value.result,
      rationale: approval.value.rationale,
      actor: operator.value,
      conditions: approval.value.result === 'conditional_approve' ? conds : [],
    })
    ElMessage.success(`审批已提交：${decText(r.result)}，案件进入 ${r.stage}`)
    approval.value.rationale = ''
    await loadAll()
    reload()
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    submitting.value = false
  }
}

async function reviseContract() {
  revising.value = true
  try {
    await api.post(`/api/cases/${props.caseId}/contracts/revisions`, {
      fields: { ...contractInput.value },
      reason: `修订抵押率至 ${(contractInput.value.collateral_ratio * 100).toFixed(0)}%`,
    })
    ElMessage.success('合同修订已创建')
    await loadAll()
    reload()
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    revising.value = false
  }
}

async function previewCheck() {
  // R27/BROWSE-CHECK：纯计算预览（persist:false），不落比对记录与审计
  try {
    const r = await api.post(`/api/cases/${props.caseId}/consistency-check`,
      { persist: false })
    matrix.value = r.matrix || []
    checkedPersisted.value = false
  } catch {
    matrix.value = []
    checkedPersisted.value = false
    return
  }
  const byCond = {}
  for (const m of matrix.value) byCond[m.conditionId] = m.status
  for (const c of conditions.value) c._cmpStatus = byCond[c.conditionId] || 'pending'
}

async function runCheck() {
  // R27/BROWSE-CHECK：显式执行一致性检查——持久化落比对记录与审计留痕
  try {
    const r = await api.post(`/api/cases/${props.caseId}/consistency-check`)
    matrix.value = r.matrix || []
    checkedPersisted.value = true
    ElMessage.success(`已执行一致性检查并留痕（${r.mismatchCount ?? 0} 项不一致）`)
  } catch {
    matrix.value = []
    checkedPersisted.value = false
    return
  }
  const byCond = {}
  for (const m of matrix.value) byCond[m.conditionId] = m.status
  for (const c of conditions.value) c._cmpStatus = byCond[c.conditionId] || 'pending'
}

async function checkGate() {
  gateLoading.value = true
  try {
    gate.value = await api.get(`/api/cases/${props.caseId}/disbursement/gate`)
    if (gate.value.passed) ElMessage.success('门禁通过')
    else ElMessage.warning(`门禁未通过：${gate.value.reasons.length} 项原因`)
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    gateLoading.value = false
  }
}

async function disburse() {
  disbursing.value = true
  try {
    const r = await api.post(`/api/cases/${props.caseId}/disbursement`, {
      idempotencyKey: `dis-${props.caseId}`,
    })
    ElMessage.success(`放款${r.idempotent ? '（幂等命中）' : ''}：${r.disbursementId}`)
    await loadAll()
    reload()
  } catch (e) {
    // 422：门禁阻断。R18/C2：反馈留痕位置（blocked 放款记录 + 审计
    // disbursement.blocked），操作者可从下方放款记录表查看条件 ID/修订/
    // 阻断原因明细，不只是一条失败 toast。
    try {
      const resp = await api.get(`/api/cases/${props.caseId}/disbursements`)
      disbursements.value = resp
    } catch { /* ignore */ }
    ElMessage.error(`放款被阻断（422）：${e.message}`)
    try {
      const r422 = await api.get(`/api/cases/${props.caseId}/disbursement/gate`)
      gate.value = r422
      ElMessage.info(
        `已留痕：下方放款记录表新增 blocked 记录（原因：${(r422.reasons || []).join('；')}），`
        + '审计位置见「里程碑事件日志」disbursement.blocked')
    } catch { /* ignore */ }
    await loadAll()
  } finally {
    disbursing.value = false
  }
}

function openWaive(row) {
  waiveForm.value.conditionId = row.conditionId
  waiveForm.value.reason = ''
  waiveForm.value.operator = operator.value
  waiveVisible.value = true
}

async function doWaive() {
  if (!waiveForm.value.reason.trim()) {
    ElMessage.warning('豁免理由必填')
    return
  }
  try {
    await api.post(
      `/api/cases/${props.caseId}/approval-conditions/${waiveForm.value.conditionId}/waive`,
      { reason: waiveForm.value.reason, operator: waiveForm.value.operator },
    )
    ElMessage.success('已豁免并写入审计')
    waiveVisible.value = false
    await loadAll()
  } catch (e) {
    ElMessage.error(e.message)
  }
}

function openCorrection(row) {
  correctionForm.value = {
    decisionId: row.decisionId,
    result: row.result === 'reject' ? 'approve' : 'reject',
    rationale: '',
  }
  correctionVisible.value = true
}

async function doCorrection() {
  if (!correctionForm.value.rationale.trim()) {
    ElMessage.warning('更正理由必填')
    return
  }
  correcting.value = true
  try {
    await api.post(`/api/cases/${props.caseId}/decision-correction`, {
      decisionId: correctionForm.value.decisionId,
      result: correctionForm.value.result,
      rationale: correctionForm.value.rationale,
      actor: operator.value,
    })
    ElMessage.success('更正记录已追加（原决定保留）')
    correctionVisible.value = false
    await loadAll()
    reload()
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    correcting.value = false
  }
}

function decText(r) {
  return { approve: '通过', reject: '拒绝', conditional_approve: '有条件通过' }[r] || r
}
function decTag(r) {
  return { approve: 'success', reject: 'danger', conditional_approve: 'warning' }[r] || 'info'
}
function cmpText(s) {
  return { pending: '待比对', matched: '一致', mismatch: '不一致', missing: '合同缺失', waived: '已豁免' }[s] || s
}
function cmpTagType(s) {
  return { pending: 'info', matched: 'success', mismatch: 'danger', missing: 'warning', waived: 'info' }[s] || 'info'
}

/** 合同要素字段 → 中文业务名称（页面不直接显示 collateral_ratio） */
const FIELD_TEXT = { collateral_ratio: '抵押率', guarantee_ratio: '担保比例' }
function fieldText(f) {
  return FIELD_TEXT[f] || '合同要素'
}
function opText(op) {
  return { '<=': '不高于', '>=': '不低于', '<': '低于', '>': '高于', '==': '等于', '!=': '不等于' }[op] || '满足'
}
/** 比例类字段转百分比，其余按原值展示 */
function conditionValue(field, v) {
  if (v === null || v === undefined || v === '') return '未提供'
  const n = Number(v)
  if (field === 'collateral_ratio' && !Number.isNaN(n)) {
    const pct = n * 100
    return `${pct.toFixed(pct % 1 ? 1 : 0)}%`
  }
  return String(v)
}
/** 审批条件（字段/运算符/阈值）→ 中文验收口径 */
function conditionText(row) {
  return `${fieldText(row.field)}${opText(row.operator)}${conditionValue(row.field, row.threshold)}`
}
/** 比对矩阵：审批要求 */
function matrixRequirement(row) {
  if (row.field) {
    return `${fieldText(row.field)}${opText(row.operator)}${conditionValue(row.field, row.threshold)}`
  }
  // 兼容旧接口：approvalValue 形如 "<= 0.6"
  const m = String(row.approvalValue || '').match(/^(<=|>=|<|>|==|!=)\s*(.+)$/)
  return m ? `要求${opText(m[1])}${m[2]}` : (row.approvalValue || '—')
}
/** 比对矩阵：差异说明（人话，不显示原始表达式） */
function matrixDetail(row) {
  const f = fieldText(row.field)
  const cv = conditionValue(row.field, row.contractValue)
  if (row.status === 'waived') return '已人工豁免，不参与本次比对'
  if (row.status === 'missing') return row.contractValue === null ? `合同中未找到「${f}」要素` : `缺少「${f}」比对值`
  if (row.status === 'matched') return `合同${f}为 ${cv}，满足审批要求`
  if (row.status === 'mismatch') return `合同${f}为 ${cv}，不满足审批要求（${matrixRequirement(row)}）`
  return '等待比对'
}

watch(() => props.caseId, loadAll, { immediate: true })
</script>

<style scoped>
.split-row {
  display: flex;
  gap: 12px;
  align-items: stretch;
}
.split-row .half {
  flex: 1;
  min-width: 0;
}
.mono {
  font-family: monospace;
  font-size: 12px;
  color: #337ecc;
}
.muted { color: #909399; font-size: 12px; }
.reco-row {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  line-height: 1.7;
}
.summary {
  margin-top: 8px;
  font-size: 13px;
  color: #606266;
  line-height: 1.7;
}
.cond-editor { width: 100%; }
.cond-line {
  display: flex;
  gap: 6px;
  margin-bottom: 6px;
  align-items: center;
}
.cond-hint {
  font-size: 12px;
  color: #909399;
  margin-top: 4px;
}
.decision-card {
  margin-top: 10px;
  border: 1px solid #e4e7ed;
  border-radius: 6px;
  padding: 8px 10px;
  background: #fafbfc;
}
.decision-line {
  display: flex;
  align-items: center;
  gap: 8px;
}
.decision-rationale {
  margin-top: 4px;
  font-size: 13px;
  color: #606266;
}
.contract-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.gate-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.gate-status { font-size: 13px; font-weight: 600; }
.gate-status.ok { color: #67c23a; }
.gate-status.bad { color: #f56c6c; }
.gate-reasons {
  margin-top: 8px;
  border: 1px solid #fde2e2;
  background: #fef0f0;
  border-radius: 6px;
  padding: 8px 12px;
}
.reason-row {
  color: #f56c6c;
  font-size: 13px;
  line-height: 1.8;
}
</style>
