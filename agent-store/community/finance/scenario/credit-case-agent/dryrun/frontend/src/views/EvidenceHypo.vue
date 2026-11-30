<template>
  <div class="tab-page">
    <el-skeleton v-if="loading && !state" :rows="6" animated />
    <div v-else-if="!state" class="empty-hint">案件不存在或后端不可用</div>
    <template v-else>
      <div class="panel-card">
        <div class="panel-title">证据链（{{ evidence.length }} 条 · 哈希存证）</div>
        <div class="panel-body">
          <div v-if="!evidence.length" class="empty-hint">暂无证据；发起调查任务后由 Case Agent 工具落证</div>
          <el-table v-else :data="evidence" size="small" :expand-row-keys="expanded" row-key="id"
                    @expand-change="onExpandChange">
            <el-table-column type="expand">
              <template #default="{ row }">
                <div class="ev-expand">
                  <!-- R56/A2：结构化证据先投影为业务字段；缺失如实显示“未获取” -->
                  <div v-if="structuredFacts(row).length" class="ev-facts">
                    <div v-for="(f, i) in structuredFacts(row)" :key="i" class="ev-fact">
                      <span class="ev-fact-k">{{ f.label }}</span>
                      <span class="ev-fact-v">{{ f.value }}</span>
                    </div>
                  </div>
                  <p v-else><b>内容：</b>{{ contentText(row.content, 600) }}</p>
                  <details v-if="isJsonText(row.content)" class="ev-raw">
                    <summary>技术原文（审计核对用，默认折叠）</summary>
                    <pre>{{ row.content }}</pre>
                  </details>
                  <p v-if="row.dispositionReason"><b>处置理由：</b>{{ bizText(row.dispositionReason) }}</p>
                  <p v-if="row.supersededBy"><b>后继证据：</b>{{ row.supersededBy }}</p>
                  <p v-if="row.originalSource"><b>原始出处：</b>{{ bizText(row.originalSource) }}</p>
                  <p v-if="row.materialRef"><b>材料编号：</b>{{ row.materialRef }}</p>
                  <p v-if="row.dataPeriod"><b>数据期间：</b>{{ row.dataPeriod }}</p>
                  <p><b>采集人：</b>{{ row.collectedBy }} · <b>周期：</b>{{ row.cycleId }}</p>
                </div>
              </template>
            </el-table-column>
            <el-table-column label="类型" width="110">
              <template #default="{ row }">
                <el-tag size="small" :type="evTagType(row.type)">{{ evTypeText(row.type) }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="内容摘要" show-overflow-tooltip>
              <template #default="{ row }">{{ evidenceSummaryText(row.content, row.type, row.dataPeriod) }}</template>
            </el-table-column>
            <el-table-column label="来源工具" width="130">
              <template #default="{ row }">{{ toolText(row.sourceTool) }}</template>
            </el-table-column>
            <el-table-column label="置信度" width="75">
              <template #default="{ row }">
                <span :class="`conf-${row.confidence}`">{{ confText(row.confidence) }}</span>
              </template>
            </el-table-column>
            <!-- R4/B2：状态 + 双维度验收 + 生命周期操作（REQ-0030） -->
            <el-table-column label="状态" width="95">
              <template #default="{ row }">
                <el-tag size="small" :type="evStatusTag(row.status)">{{ evStatusText(row.status) }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="验收（事实/人工）" width="150">
              <template #default="{ row }">
                <div class="verify-cell">
                  <el-button
                    v-if="row.factualVerification === 'pending'"
                    size="small" type="primary" plain
                    @click="openVerify(row, 'factual')"
                  >事实核验</el-button>
                  <el-tag v-else size="small" :type="fvTag(row.factualVerification)" effect="plain">
                    事实{{ fvText(row.factualVerification) }}
                  </el-tag>
                  <el-button
                    v-if="row.humanAcceptance === 'pending'"
                    size="small" type="warning" plain
                    @click="openVerify(row, 'human')"
                  >人工验收</el-button>
                  <el-tag v-else size="small" :type="haTag(row.humanAcceptance)" effect="plain">
                    人工{{ haText(row.humanAcceptance) }}
                  </el-tag>
                </div>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="110">
              <template #default="{ row }">
                <template v-if="row.status === 'active'">
                  <el-button size="small" link type="primary" @click="openCover(row)">覆盖</el-button>
                  <el-button size="small" link type="danger" @click="openInvalidate(row)">作废</el-button>
                </template>
                <span v-else class="mono">—</span>
              </template>
            </el-table-column>
            <el-table-column prop="hash" label="哈希" width="118">
              <template #default="{ row }">
                <span class="mono">{{ row.hash }}</span>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </div>

      <div class="panel-card" style="margin-top: 12px">
        <div class="panel-title">定向补证联看（新增证据 → 目标假设 → 候选结果）</div>
        <div class="panel-body">
          <div v-if="!linkCycles.length" class="empty-hint">暂无调查周期；发起定向核实后生成</div>
          <template v-else>
            <el-select v-model="linkCycleId" size="small" style="width: 100%">
              <el-option v-for="c in linkCycles" :key="c.id" :value="c.id"
                         :label="`${cycleKindText(c.kind)} · ${c.producedVersion ? 'V' + c.producedVersion : '未落版'} · ${c.id.slice(0, 10)}`" />
            </el-select>
            <div v-if="linkCycle" class="link-cols">
              <div class="link-col">
                <div class="link-head">新增证据 {{ linkEvidence.length }}</div>
                <div v-for="e in linkEvidence.slice(0, 5)" :key="e.id" class="link-row">
                  <span class="mono">{{ e.id }}</span>
                  <span class="link-text">{{ evidenceSummaryText(e.content, e.type, e.dataPeriod, 40) }}</span>
                </div>
                <div v-if="!linkEvidence.length" class="muted">本周期无新增证据</div>
              </div>
              <div class="link-arrow">→</div>
              <div class="link-col">
                <div class="link-head">目标假设 {{ linkHypotheses.length }}</div>
                <div v-for="h in linkHypotheses" :key="h.id" class="link-row">
                  <el-tag size="small" :type="hypTagType(h.status)" effect="plain">{{ hypText(h.status) }}</el-tag>
                  <el-tag v-if="h.amountVerification" type="warning" size="small"
                          :title="h.amountVerification.message || ''">
                    {{ amountTagText(h.amountVerification) }}
                  </el-tag>
                  <span class="link-text">{{ bizText(String(h.text || '').slice(0, 48)) }}</span>
                </div>
                <div v-if="!linkHypotheses.length" class="muted">本周期无核定目标</div>
              </div>
              <div class="link-arrow">→</div>
              <div class="link-col">
                <div class="link-head">候选结果</div>
                <div v-if="linkRejections.length" class="link-rejects">
                  <div v-for="rj in linkRejections.slice(0, 5)" :key="rj.auditEventId" class="link-row">
                    <el-tag size="small" type="danger" effect="plain">{{ candidateKindText(rj.kind) }}</el-tag>
                    <span class="link-text">未完整受理：{{ rejectReasonText(rj.reason) }}</span>
                  </div>
                  <el-button size="small" text type="primary" @click="goAudit">查看审计明细</el-button>
                </div>
                <div v-else class="muted">本周期候选均已被受理（不代表语义全部正确）</div>
              </div>
            </div>
            <div class="link-note">
              说明：新增证据=本周期采集；目标假设=本周期新增或核验的假设；候选结果=确定性校验的
              受理/拒绝/引用剔除记录。未完整受理的候选不写入权威状态，执行完成不等于核验全部成功。
            </div>
          </template>
        </div>
      </div>

      <div class="panel-card" style="margin-top: 12px">
        <div class="panel-title">假设列表（{{ hypotheses.length }} 条）</div>
        <div class="panel-body">
          <div v-if="!hypotheses.length" class="empty-hint">暂无假设</div>
          <div v-for="h in hypotheses" :key="h.id" class="hyp-card">
            <div class="hyp-line1">
              <el-tag :type="hypTagType(h.status)" size="small">{{ hypText(h.status) }}</el-tag>
              <!-- MONEY-FACT-r1：金额核验状态可见（原文保留，附待更正/未核验提示） -->
              <el-tag v-if="h.amountVerification" type="warning" size="small"
                      :title="h.amountVerification.message || ''">
                {{ amountTagText(h.amountVerification) }}
              </el-tag>
              <span class="hyp-text">{{ bizText(h.text) }}</span>
            </div>
            <!-- R30/C2：验证计划按 支持/反驳/不足 三出口分列展示（数据契约不变，纯展示分段） -->
            <!-- R31/PLAN-PREFACE：第一个出口标签之前的前置核验步骤以"核验前提"行保真展示，不丢弃 -->
            <div v-if="h.verificationPlan" class="hyp-plan">
              <!-- MONEY-FACT-r1：所属假设金额未通过核验时，计划行同样标注，避免“statement 干净、plan 有错值” -->
              <div v-if="h.amountVerification" class="plan-amt">
                <el-tag type="warning" size="small" effect="dark"
                        :title="h.amountVerification.message || ''">
                  {{ amountTagText(h.amountVerification) }}
                </el-tag>
                <span class="muted">验证计划中的金额同样未通过核验，需一并更正（原文见审计）</span>
              </div>
              <template v-if="planExits(h.verificationPlan).length">
                <div v-if="planPreface(h.verificationPlan)" class="plan-preface">
                  核验前提：{{ bizText(planPreface(h.verificationPlan)) }}
                </div>
                <div v-for="ex in planExits(h.verificationPlan)" :key="ex.label" class="plan-exit">
                  <span class="plan-exit-tag" :class="`plan-exit-${ex.key}`">{{ ex.label }}</span>
                  <span>{{ bizText(ex.text) }}</span>
                </div>
              </template>
              <template v-else>验证计划：{{ bizText(h.verificationPlan) }}</template>
            </div>
            <!-- R25：提出依据（formationIds）与支持/反证核验依据分开展示 -->
            <div class="hyp-formation">
              提出依据：{{ (h.formationIds || []).length }} 条
              <template v-if="(h.formationIds || []).length">
                （<span class="mono">{{ h.formationIds.join('、') }}</span>）
              </template>
              <template v-else>（本周期无对应形成证据）</template>
              <span class="hyp-formation-note">；核验依据：支持 {{ (h.supportingIds || []).length }} 条 / 反证 {{ (h.opposingIds || []).length }} 条</span>
            </div>
            <!-- R16：来源周期标注（区分结构化落库对象与对话仅文字分析） -->
            <div class="hyp-cycle">来源周期：{{ h.cycleId || '—' }}（结构化落库对象）</div>
          </div>
          <!-- R16：未沉淀假设说明——对话文字假设不进入结构化验证与评测 -->
          <div class="hyp-note">
            说明：对话中提及但未沉淀的假设仅存在于分析文本（“仅分析，未形成结构化对象”），
            不进入本列表的结构化验证、Finding 关联与评测断言；本列表均为结构化落库假设。
          </div>
        </div>
      </div>

      <!-- R4/B2：覆盖弹窗 -->
      <el-dialog v-model="coverDlg.visible" title="覆盖证据（supersede）" width="520px">
        <p class="dlg-target">目标证据：{{ coverDlg.evidenceId }}</p>
        <el-select v-model="coverDlg.successorId" placeholder="选择后继证据（同案有效证据）" size="small" style="width: 100%">
          <el-option v-for="e in activeEvidenceOthers(coverDlg.evidenceId)" :key="e.id" :value="e.id"
                     :label="`${e.id} · ${String(e.content || '').slice(0, 34)}`" />
        </el-select>
        <el-input v-model="coverDlg.reason" type="textarea" :rows="2" style="margin-top: 10px"
                  placeholder="覆盖理由（必填，将记入审计）" />
        <template #footer>
          <el-button size="small" @click="coverDlg.visible = false">取消</el-button>
          <el-button size="small" type="primary" :disabled="!coverDlg.successorId || !coverDlg.reason.trim()"
                     @click="submitCover">确认覆盖</el-button>
        </template>
      </el-dialog>

      <!-- R4/B2：作废弹窗 -->
      <el-dialog v-model="invalDlg.visible" title="作废证据（invalidate）" width="480px">
        <p class="dlg-target">目标证据：{{ invalDlg.evidenceId }}</p>
        <el-input v-model="invalDlg.reason" type="textarea" :rows="2"
                  placeholder="作废理由（必填，将记入审计；终态不可恢复）" />
        <template #footer>
          <el-button size="small" @click="invalDlg.visible = false">取消</el-button>
          <el-button size="small" type="danger" :disabled="!invalDlg.reason.trim()"
                     @click="submitInvalidate">确认作废</el-button>
        </template>
      </el-dialog>

      <!-- R4/B2：双维度确认弹窗（事实核验 / 人工验收） -->
      <el-dialog v-model="verifyDlg.visible" :title="verifyDlg.dim === 'factual' ? '事实核验' : '人工验收'" width="460px">
        <p class="dlg-target">目标证据：{{ verifyDlg.evidenceId }}</p>
        <el-select v-model="verifyDlg.value" size="small" style="width: 100%">
          <el-option v-if="verifyDlg.dim === 'factual'" value="verified" label="已核实（verified）" />
          <el-option v-if="verifyDlg.dim === 'factual'" value="unverified" label="未核实（unverified）" />
          <el-option v-if="verifyDlg.dim === 'factual'" value="failed" label="核验失败（failed）" />
          <el-option v-if="verifyDlg.dim === 'human'" value="accepted" label="接受（accepted）" />
          <el-option v-if="verifyDlg.dim === 'human'" value="rejected" label="拒绝（rejected）" />
        </el-select>
        <el-input v-model="verifyDlg.reason" type="textarea" :rows="2" style="margin-top: 10px"
                  :placeholder="verifyDlg.dim === 'human' ? '理由（必填）' : '备注（可选）'" />
        <template #footer>
          <el-button size="small" @click="verifyDlg.visible = false">取消</el-button>
          <el-button size="small" type="primary" :disabled="!verifyDlg.value || (verifyDlg.dim === 'human' && !verifyDlg.reason.trim())"
                     @click="submitVerify">确认</el-button>
        </template>
      </el-dialog>

      <!-- G10：失效证据影响提示与重查（REQ-0030/0032） -->
      <el-dialog v-model="impactDlg.visible" title="证据处置影响提示" width="540px">
        <div class="impact-body">
          <p>
            证据 <span class="mono">{{ impactDlg.evidenceId }}</span> 已{{ impactDlg.action }}。
            以下结论引用了该证据，可能受影响（影响已记入审计，不静默抹历史）：
          </p>
          <div class="impact-list">
            <div v-for="h in impactDlg.affectedHypotheses" :key="h" class="impact-row">
              <el-tag size="small" type="warning">假设</el-tag>
              <span class="mono">{{ h }}</span>
              <span class="muted">{{ hypTextById(h) }}</span>
            </div>
            <div v-for="f in impactDlg.affectedFindings" :key="f" class="impact-row">
              <el-tag size="small" type="danger">发现</el-tag>
              <span class="mono">{{ f }}</span>
            </div>
            <div v-if="!impactDlg.affectedHypotheses.length && !impactDlg.affectedFindings.length"
                 class="muted">无直接引用记录</div>
          </div>
          <el-form label-position="top" size="small" style="margin-top: 8px">
            <el-form-item label="重查理由（必填，以当前版本为基线落新版本，不改旧版本）" required>
              <el-input v-model="impactDlg.reason" type="textarea" :rows="2" />
            </el-form-item>
          </el-form>
        </div>
        <template #footer>
          <el-button size="small" @click="impactDlg.visible = false">暂不重查</el-button>
          <el-button
            size="small" type="primary"
            :loading="impactDlg.submitting"
            :disabled="!impactDlg.reason.trim()"
            @click="doRecheck"
          >发起重查任务</el-button>
        </template>
      </el-dialog>
    </template>
  </div>
</template>

<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { api } from '@/api'
import {
  useCaseState, toolText, bizText, contentText, evidenceFacts, evidenceSummaryText,
  evidenceTypeText, candidateKindText, rejectReasonText,
} from '@/composables'

const props = defineProps({ caseId: { type: String, required: true } })
const caseIdRef = computed(() => props.caseId)
const { state, loading, reload } = useCaseState(caseIdRef)

const evidence = computed(() => state.value?.evidence || [])
const hypotheses = computed(() => state.value?.hypotheses || [])
// R56/A2：展开态记入响应式 key，状态轮询刷新后保持已展开的证据行
const expanded = ref([])
function onExpandChange(row, rows) {
  expanded.value = (rows || []).map((r) => r.id)
}
watch(() => props.caseId, () => { expanded.value = [] })

// R50 §6.2-3：定向补证联看（新增证据 → 目标假设 → 候选结果）
const linkCycles = computed(() =>
  (state.value?.investigationCycles || [])
    .filter((c) => ['initial', 'targeted', 'incremental'].includes(c.kind))
    .slice(0, 6))
const linkCycleId = ref('')
watch(linkCycles, (list) => {
  if (!list.some((c) => c.id === linkCycleId.value)) {
    linkCycleId.value = list[0]?.id || ''
  }
}, { immediate: true })
const linkCycle = computed(() =>
  linkCycles.value.find((c) => c.id === linkCycleId.value) || null)
const linkEvidence = computed(() =>
  evidence.value.filter((e) => e.cycleId === linkCycleId.value))
const linkHypotheses = computed(() => {
  const c = linkCycle.value
  if (!c) return []
  const byId = new Map(hypotheses.value.map((h) => [h.id, h]))
  const out = []
  const seen = new Set()
  const push = (id, fallback) => {
    if (!id || seen.has(id)) return
    seen.add(id)
    const h = byId.get(id)
    out.push({
      id,
      text: h?.text || fallback?.text || '',
      status: h?.status || fallback?.status || 'pending',
      amountVerification: h?.amountVerification || fallback?.amountVerification || null,
    })
  }
  ;(c.verifiedHypotheses || []).forEach((h) => push(h.id, h))
  hypotheses.value.filter((h) => h.cycleId === c.id).forEach((h) => push(h.id, h))
  return out
})
const linkRejections = computed(() => linkCycle.value?.candidateRejections || [])

function cycleKindText(k) {
  return { initial: '首查', targeted: '定向核实', incremental: '增量', chat: '问答' }[k] || k
}
/** R56/A2：结构化证据展开后的业务字段投影 */
function structuredFacts(row) {
  return evidenceFacts(row.content, row.type, row.dataPeriod)
}
/** R50 §6.2-3：候选拒绝明细跳转审计页 */
function goAudit() {
  window.dispatchEvent(new CustomEvent('go-tab', {
    detail: { tab: 'audit', caseId: props.caseId },
  }))
}

// R4/B2：证据生命周期操作状态（REQ-0030）
const coverDlg = reactive({ visible: false, evidenceId: '', successorId: '', reason: '' })
const invalDlg = reactive({ visible: false, evidenceId: '', reason: '' })
const verifyDlg = reactive({ visible: false, evidenceId: '', dim: 'factual', value: '', reason: '' })
const impactDlg = reactive({
  visible: false, evidenceId: '', action: '',
  affectedHypotheses: [], affectedFindings: [],
  reason: '', submitting: false,
})

function activeEvidenceOthers(eid) {
  return evidence.value.filter((e) => e.status === 'active' && e.id !== eid)
}
function openCover(row) {
  coverDlg.visible = true
  coverDlg.evidenceId = row.id
  coverDlg.successorId = ''
  coverDlg.reason = ''
}
function openInvalidate(row) {
  invalDlg.visible = true
  invalDlg.evidenceId = row.id
  invalDlg.reason = ''
}
function openVerify(row, dim) {
  verifyDlg.visible = true
  verifyDlg.evidenceId = row.id
  verifyDlg.dim = dim
  verifyDlg.value = ''
  verifyDlg.reason = ''
}

async function postEvidenceStatus(evidenceId, payload) {
  const r = await api.post(`/api/cases/${props.caseId}/evidence/${evidenceId}/status`, payload)
  reload()
  return r
}
async function submitCover() {
  try {
    const r = await postEvidenceStatus(coverDlg.evidenceId, {
      action: 'supersede', successorId: coverDlg.successorId, reason: coverDlg.reason.trim(),
    })
    coverDlg.visible = false
    handleImpact(r, '覆盖')
  } catch (e) { ElMessage.error(e.message) }
}
async function submitInvalidate() {
  try {
    const r = await postEvidenceStatus(invalDlg.evidenceId, {
      action: 'invalidate', reason: invalDlg.reason.trim(),
    })
    invalDlg.visible = false
    handleImpact(r, '作废')
  } catch (e) { ElMessage.error(e.message) }
}
async function submitVerify() {
  const key = verifyDlg.dim === 'factual' ? 'factualVerification' : 'humanAcceptance'
  const payload = { [key]: verifyDlg.value }
  if (verifyDlg.reason.trim()) payload.remark = verifyDlg.reason.trim()
  try {
    const r = await postEvidenceStatus(verifyDlg.evidenceId, payload)
    verifyDlg.visible = false
    if (verifyDlg.value === 'failed' && r && r.needsRecheck) {
      handleImpact(r, '核验失败')
    } else {
      ElMessage.success('验收维度已更新')
    }
  } catch (e) { ElMessage.error(e.message) }
}

// G10：证据失效影响提示（引用该证据的假设/发现）+ 按当前版本基线发起重查
function handleImpact(r, actionText) {
  if (!r || !r.needsRecheck) {
    ElMessage.success(`证据已${actionText}（理由记入审计）`)
    return
  }
  impactDlg.evidenceId = r.evidenceId
  impactDlg.action = actionText
  impactDlg.affectedHypotheses = r.affectedHypotheses || []
  impactDlg.affectedFindings = r.affectedFindings || []
  impactDlg.reason = `证据 ${r.evidenceId} 已${actionText}，受影响的假设/发现需重新核实`
  impactDlg.visible = true
}

function hypTextById(id) {
  const h = hypotheses.value.find((x) => x.id === id)
  return h ? bizText(String(h.text || '').slice(0, 44)) : ''
}

async function doRecheck() {
  impactDlg.submitting = true
  try {
    const version = state.value?.risk?.version || 1
    const r = await api.post(
      `/api/cases/${props.caseId}/risk-versions/${version}/recheck`,
      { reason: impactDlg.reason.trim(), operator: '信贷调查岗' },
    )
    ElMessage.success(`重查任务已创建（基于 V${r.basedOnVersion}）：${(r.taskId || '').slice(0, 14)}`)
    impactDlg.visible = false
    window.dispatchEvent(new CustomEvent('go-tab', {
      detail: { tab: 'investigation', caseId: props.caseId },
    }))
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    impactDlg.submitting = false
  }
}

function evTypeText(t) {
  return evidenceTypeText(t)
}
function evTagType(t) {
  return {
    financial: 'primary', account_flow: 'success', court: 'danger',
    news: 'warning', credit_report: 'primary', tax: 'success',
    field_visit: 'info', material: 'info', cross_case: 'danger',
    repayment: 'warning', related_party: 'danger', collateral: 'success',
    policy: 'warning', contract: 'primary', external: 'danger',
  }[t] || 'info'
}
function confText(c) {
  return { high: '高', medium: '中', low: '低' }[c] || c || '—'
}
function evStatusText(s) {
  return { active: '有效', superseded: '已覆盖', invalidated: '已作废' }[s] || s
}
function evStatusTag(s) {
  return { active: 'success', superseded: 'warning', invalidated: 'danger' }[s] || 'info'
}
function fvText(v) {
  return { pending: '待核', verified: '已核', unverified: '未核', failed: '失败' }[v] || v || '待核'
}
function fvTag(v) {
  return { verified: 'success', unverified: 'warning', failed: 'danger' }[v] || 'info'
}
function haText(v) {
  return { pending: '待验', accepted: '已接', rejected: '已拒' }[v] || v || '待验'
}
function haTag(v) {
  return { accepted: 'success', rejected: 'danger' }[v] || 'info'
}
function hypText(s) {
  // REQ-0005 三态契约：pending/verified/falsified → 待验证/已证实/已证伪；
  // supported/refuted 为旧展示值兼容；inconclusive 为内部细分态
  return {
    pending: '待验证', verified: '已证实', falsified: '已证伪',
    supported: '已证实', refuted: '已证伪', inconclusive: '暂无结论',
    open: '开放中', closed: '已关闭',
  }[s] || s
}
/** 是否为结构化 JSON 文本（展开时可另附技术原文） */
function isJsonText(v) {
  const s = String(v ?? '').trim()
  if (!/^[\[{]/.test(s)) return false
  try { JSON.parse(s); return true } catch { return false }
}
function hypTagType(s) {
  return {
    pending: 'warning', verified: 'success', falsified: 'danger',
    supported: 'success', refuted: 'danger', inconclusive: 'info',
    open: 'info', closed: 'info',
  }[s] || 'info'
}
/** MONEY-FACT-r1：金额核验状态文案（原文保留，附待更正/未核验提示） */
function amountTagText(v) {
  return v?.status === 'MISMATCH' ? '金额待更正' : '金额未核验'
}
/** R30/C2：验证计划三出口分段（支持/反驳/不足）——纯展示分段，
 *  数据契约不变；不含三类出口原文时整体回退原样展示。 */
function planExits(plan) {
  const text = String(plan || '')
  const starts = [
    { key: 'support', label: '支持', re: /支持[:：]/ },
    { key: 'oppose', label: '反驳', re: /反驳[:：]/ },
    { key: 'gap', label: '不足', re: /不足[:：]/ },
  ].map((s) => ({ ...s, idx: text.search(s.re) })).filter((s) => s.idx >= 0)
  if (!starts.length) return []
  starts.sort((a, b) => a.idx - b.idx)
  return starts.map((s, i) => {
    const end = i + 1 < starts.length ? starts[i + 1].idx : text.length
    return { key: s.key, label: s.label, text: text.slice(s.idx, end).trim() }
  })
}
/** R31/PLAN-PREFACE：第一个出口标签之前的前置核验步骤（如"先核实交易
 *  主体身份，再核对两笔资金用途。"），分段展示时不得丢弃；无前文返回空串。 */
function planPreface(plan) {
  const text = String(plan || '')
  const first = [text.search(/支持[:：]/), text.search(/反驳[:：]/), text.search(/不足[:：]/)]
    .filter((i) => i >= 0)
  if (!first.length) return ''
  return text.slice(0, Math.min(...first)).trim()
}
</script>

<style scoped>
.mono {
  font-family: monospace;
  font-size: 12px;
  color: #909399;
}
.muted { color: #909399; font-size: 12px; }
/* R50 §6.2-3：定向补证联看三栏 */
.link-cols {
  display: flex;
  gap: 8px;
  margin-top: 8px;
  align-items: stretch;
}
.link-col {
  flex: 1;
  min-width: 0;
  border: 1px solid #e4e7ed;
  border-radius: 6px;
  background: #fafcff;
  padding: 6px 8px;
}
.link-head {
  font-size: 12px;
  font-weight: 600;
  color: #337ecc;
  margin-bottom: 4px;
}
.link-row {
  display: flex;
  gap: 6px;
  align-items: baseline;
  font-size: 12px;
  line-height: 1.7;
  color: #606266;
  word-break: break-all;
}
.link-text {
  color: #606266;
}
.link-arrow {
  flex-shrink: 0;
  align-self: center;
  color: #409eff;
  font-size: 16px;
}
.link-note {
  margin-top: 6px;
  font-size: 12px;
  color: #909399;
  background: #fafafa;
  border: 1px dashed #e4e7ed;
  border-radius: 6px;
  padding: 6px 10px;
}
.impact-body p {
  font-size: 13px;
  color: #303133;
  line-height: 1.7;
  margin: 0 0 8px;
}
.impact-list {
  border: 1px dashed #f3d19e;
  background: #fdf6ec;
  border-radius: 6px;
  padding: 6px 10px;
  max-height: 180px;
  overflow-y: auto;
}
.impact-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 4px 0;
  font-size: 13px;
}
.conf-high { color: #67c23a; font-weight: 600; }
.conf-medium { color: #e6a23c; }
.conf-low { color: #f56c6c; }
.ev-expand {
  padding: 6px 10px;
  font-size: 13px;
  line-height: 1.8;
  color: #606266;
}
.ev-expand p { margin: 2px 0; }
/* R56/A2：结构化证据业务字段表 */
.ev-facts {
  display: flex;
  flex-direction: column;
  gap: 2px;
  margin: 2px 0 6px;
}
.ev-fact {
  display: flex;
  gap: 10px;
  align-items: baseline;
  line-height: 1.8;
}
.ev-fact-k {
  flex: 0 0 128px;
  color: #909399;
  font-size: 12px;
}
.ev-fact-v {
  color: #303133;
  word-break: break-all;
}
.ev-raw { margin: 4px 0; }
.ev-raw summary {
  cursor: pointer;
  color: #909399;
  font-size: 12px;
}
.ev-raw pre {
  margin: 4px 0 0;
  padding: 8px 10px;
  background: #fafbfc;
  border: 1px dashed #e4e7ed;
  border-radius: 4px;
  white-space: pre-wrap;
  word-break: break-all;
  font-size: 12px;
  color: #606266;
  max-height: 220px;
  overflow: auto;
}
.hyp-card {
  border: 1px solid #e4e7ed;
  border-radius: 6px;
  padding: 10px 12px;
  margin-bottom: 8px;
  background: #fff;
}
.hyp-line1 {
  display: flex;
  align-items: flex-start;
  gap: 8px;
}
.hyp-text {
  font-size: 14px;
  line-height: 1.6;
}
.hyp-plan {
  margin-top: 6px;
  padding-left: 56px;
  font-size: 13px;
  color: #909399;
}
/* MONEY-FACT-r1：验证计划行的金额核验提示 */
.plan-amt {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  margin-bottom: 2px;
}
/* R30/C2：三出口分列（支持/反驳/不足），方向冲突可由人工复核者辨识 */
/* R31/PLAN-PREFACE：前置核验步骤保真行 */
.plan-preface {
  line-height: 1.7;
  margin-bottom: 2px;
  color: #606266;
}
.plan-exit {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  line-height: 1.7;
}
.plan-exit-tag {
  flex-shrink: 0;
  font-size: 12px;
  padding: 0 6px;
  border-radius: 3px;
  color: #fff;
  background: #909399;
}
.plan-exit-support { background: #e6a23c; }
.plan-exit-oppose { background: #f56c6c; }
.plan-exit-gap { background: #909399; }
/* R16：来源周期标注 + 未沉淀假设说明 */
.hyp-cycle {
  margin-top: 4px;
  padding-left: 56px;
  font-size: 12px;
  color: #909399;
}
/* R25：提出依据（formationIds）展示，与核验依据分开 */
.hyp-formation {
  margin-top: 4px;
  padding-left: 56px;
  font-size: 12px;
  color: #606266;
}
.hyp-formation-note {
  color: #909399;
}
.hyp-note {
  margin-top: 6px;
  font-size: 12px;
  color: #909399;
  background: #fafafa;
  border: 1px dashed #e4e7ed;
  border-radius: 6px;
  padding: 6px 10px;
}
.dlg-target {
  font-size: 13px;
  color: #606266;
  margin: 0 0 10px;
  font-family: monospace;
}
.verify-cell {
  display: flex;
  gap: 6px;
  align-items: center;
}
.v-tag {
  font-size: 12px;
  padding: 1px 8px;
  border-radius: 10px;
  border: 1px solid #e4e7ed;
  color: #909399;
  background: #fafbfc;
}
.v-tag.fv-verified, .v-tag.ha-accepted { color: #67c23a; border-color: #b3e19d; background: #f0f9eb; }
.v-tag.fv-unverified, .v-tag.ha-rejected { color: #e6a23c; border-color: #f3d19e; background: #fdf6ec; }
.v-tag.fv-failed { color: #f56c6c; border-color: #fab6b6; background: #fef0f0; }
.v-tag.actionable {
  cursor: pointer;
  color: #409eff;
  border-color: #b3d8ff;
  background: #ecf5ff;
  text-decoration: underline dotted;
}
</style>
