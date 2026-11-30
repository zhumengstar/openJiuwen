<template>
  <div class="tab-page">
    <el-skeleton v-if="loading && !state" :rows="6" animated />
    <div v-else-if="!state" class="empty-hint">案件不存在或后端不可用</div>
    <template v-else>
      <div class="panel-card">
        <div class="panel-title">风险因子矩阵（V{{ state.risk.version }}）</div>
        <div class="panel-body">
          <div v-if="!factors.length" class="empty-hint">暂无风险因子；发起调查后由 Agent 构建因子矩阵</div>
          <el-table v-else :data="factors" size="small">
            <el-table-column prop="name" label="风险因子" width="150" />
            <el-table-column label="等级" width="90">
              <template #default="{ row }">
                <el-tag v-if="row.level === 'unknown'" type="info" size="small" effect="plain">未评估</el-tag>
                <el-tag v-else :type="row.level === 'high' ? 'danger' : row.level === 'medium' ? 'warning' : 'success'" size="small">
                  {{ { high: '高', medium: '中', low: '低' }[row.level] || row.level }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="分值" width="70">
              <template #default="{ row }">
                <span v-if="row.level === 'unknown' || row.score == null" class="muted">—</span>
                <span v-else>{{ row.score }}</span>
              </template>
            </el-table-column>
            <el-table-column label="评级依据" show-overflow-tooltip>
              <template #default="{ row }">{{ bizText(row.rationale) }}</template>
            </el-table-column>
            <el-table-column label="证据" width="130">
              <template #default="{ row }">
                <span :class="{ 'ev-invalid': invalidEvidence(row).length }" class="mono">
                  {{ row.evidenceIds?.length ? row.evidenceIds.join(', ') : '—' }}
                </span>
              </template>
            </el-table-column>
            <el-table-column label="依据状态" width="185">
              <template #default="{ row }">
                <div class="status-cell">
                  <!-- MONEY-FACT-r1：金额核验状态独立标识，避免“引用有效”被读成金额已核验 -->
                  <el-tooltip
                    v-if="row.amountVerification"
                    :content="row.amountVerification.message || '金额未通过核验，原文保留在审计'"
                    placement="top"
                  >
                    <el-tag type="warning" size="small" effect="dark">{{ amountTagText(row.amountVerification) }}</el-tag>
                  </el-tooltip>
                  <template v-if="invalidEvidence(row).length">
                    <el-tag type="danger" size="small" effect="dark">依据失效</el-tag>
                    <el-button size="small" text type="warning" @click="openRecheck(row)">
                      待重查
                    </el-button>
                  </template>
                  <el-tag v-else-if="row.level === 'unknown' || row.score == null" type="info" size="small" effect="plain">未评估</el-tag>
                  <el-tooltip
                    v-else-if="row.evidenceIds?.length"
                    content="该因子引用的证据记录仍可访问（引用有效）；仅表示引用可解析，不表示金额已核验，金额核验状态见同列标签"
                    placement="top"
                  >
                    <el-tag type="success" size="small" effect="plain">引用有效</el-tag>
                  </el-tooltip>
                  <el-tag v-else type="warning" size="small" effect="plain">无引用</el-tag>
                </div>
              </template>
            </el-table-column>
            <el-table-column label="来源工具" width="110">
              <template #default="{ row }">{{ toolText(row.sourceTool) }}</template>
            </el-table-column>
          </el-table>
        </div>
      </div>

      <div class="panel-card" style="margin-top: 12px">
        <div class="panel-title">版本 Delta 对比</div>
        <!-- R12/G14：不足两个版本不默认指向不存在的 V2，明确展示"暂无可比较版本" -->
        <div v-if="!hasComparableVersions" class="panel-body">
          <div class="empty-hint">
            暂无可比较版本（当前仅 V{{ state.risk.version }}，需两个及以上风险版本才能计算 Delta）
          </div>
        </div>
        <template v-else>
          <div class="panel-body delta-bar">
            <span>版本：</span>
            <el-select v-model="deltaVersion" size="small" style="width: 110px">
              <el-option v-for="v in versionOptions" :key="v" :value="v" :label="`V${v}`" :disabled="v < 2" />
            </el-select>
            <span class="muted">对比 V{{ deltaVersion - 1 }} → V{{ deltaVersion }}</span>
            <el-button size="small" type="primary" plain @click="loadDelta">查看 Delta</el-button>
            <span v-if="delta" class="muted">
              新增 {{ delta.added.length }} · 变化 {{ delta.changed.length }} · 移除 {{ delta.removed.length }}
            </span>
          </div>
          <div v-if="delta" class="panel-body">
            <template v-if="!delta.added.length && !delta.changed.length && !delta.removed.length">
              <div class="empty-hint">两个版本因子无差异</div>
            </template>
            <div v-for="c in delta.changed" :key="c.factorKey" class="delta-row changed">
              <span class="d-name">{{ c.name }}</span>
              <span class="d-old">{{ deltaFactorText(c.previous) }}</span>
              <span class="d-arrow">→</span>
              <span class="d-new">{{ deltaFactorText(c.current) }}</span>
              <span class="d-reason">{{ bizText(c.reason) }}</span>
            </div>
            <div v-for="a in delta.added" :key="a.factorKey" class="delta-row added">
              <span class="d-name">{{ a.name }}</span>
              <el-tag type="success" size="small">新增</el-tag>
              <span class="d-new">{{ deltaFactorText(a) }}</span>
              <span class="d-reason">{{ bizText(a.rationale) }}</span>
            </div>
            <div v-for="r in delta.removed" :key="r.factorKey" class="delta-row removed">
              <span class="d-name">{{ r.name }}</span>
              <el-tag type="info" size="small">移除</el-tag>
              <span class="d-old">{{ deltaFactorText(r) }}</span>
              <span class="d-reason">{{ bizText(r.rationale) }}</span>
            </div>
          </div>
        </template>
      </div>

      <div class="panel-card" style="margin-top: 12px">
        <div class="panel-title">Agent 建议</div>
        <div class="panel-body">
          <!-- MONEY-FACT-r1：本版本摘要/建议的金额核验状态必须可见，不以“引用有效”暗示已核验 -->
          <el-alert
            v-if="riskAmountVerification"
            type="warning"
            :closable="false"
            show-icon
            class="amount-alert"
            :title="riskAmountAlertText"
          />
          <div class="reco-row">
            <el-tag :type="riskTagType(state.risk.riskLevel)">{{ riskText(state.risk.riskLevel) }}</el-tag>
            <span class="reco-text">{{ plainText(state.risk.agentRecommendation) || '暂无建议' }}</span>
          </div>
          <p v-if="state.risk.waitingReason" class="waiting">等待原因：{{ bizText(state.risk.waitingReason) }}</p>
        </div>
      </div>

      <!-- R4/A1：审查报告（生成/查看/下载，REQ-0031；版本基准=历史时点投影） -->
      <div class="panel-card" style="margin-top: 12px">
        <div class="panel-title">审查报告（{{ reports.length }} 份）</div>
        <div class="panel-body report-bar">
          <span>基准：</span>
          <el-select v-model="reportBasis" size="small" style="width: 150px">
            <el-option value="live" label="当前状态（实时投影）" />
            <el-option value="version" label="历史版本（按版本）" :disabled="!versionOptions.length" />
          </el-select>
          <el-select v-if="reportBasis === 'version'" v-model="reportVersion" size="small" style="width: 100px">
            <el-option v-for="v in versionOptions" :key="v" :value="v" :label="`V${v}`" />
          </el-select>
          <el-button size="small" type="primary" plain :loading="reportGenerating" @click="generateReport">
            生成报告
          </el-button>
          <span class="muted">版本基准报告 = 该版本时点有效状态投影（阶段/证据/假设均为历史值）</span>
        </div>
        <div v-if="report" class="report-view">
          <div class="report-meta">
            <span>报告 {{ report.reportId }}</span>
            <span>指纹 <span class="mono">{{ report.snapshotHash }}</span></span>
            <span>{{ report.basis === 'live' ? '当前状态基准' : `V${report.basedOnVersion} 历史基准` }}</span>
            <span>{{ report.createdAt }}</span>
            <el-button size="small" @click="downloadReport">下载 .md</el-button>
          </div>
          <!-- 审查报告为 Markdown：渲染标题/列表/表格，不再显示原始标记 -->
          <div class="report-md">
            <MarkdownView :source="reportDisplayMarkdown" />
          </div>
        </div>
        <div class="panel-body">
          <div v-if="!reports.length" class="empty-hint">暂无历史报告；选择基准后生成</div>
          <el-table v-else :data="reports" size="small" class="clickable" @row-click="openReport">
            <el-table-column prop="reportId" label="报告号" width="180" />
            <el-table-column label="基准" width="130">
              <template #default="{ row }">
                {{ row.basis === 'live' ? '当前状态' : `V${row.basedOnVersion} 历史基准` }}
              </template>
            </el-table-column>
            <el-table-column label="指纹" width="150">
              <template #default="{ row }"><span class="mono">{{ row.snapshotHash }}</span></template>
            </el-table-column>
            <el-table-column prop="operator" label="操作人" width="110" />
            <el-table-column prop="createdAt" label="生成时间" width="165" />
            <el-table-column label="操作" width="120">
              <template #default="{ row }">
                <el-button
                  v-if="row.basis === 'version'"
                  size="small" text type="primary"
                  @click="openRecheckFromVersion(row.basedOnVersion)"
                >以 V{{ row.basedOnVersion }} 重查</el-button>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </div>

      <!-- G10/G14：历史重查对话框（以所选版本为基线落新版本） -->
      <el-dialog v-model="recheckDlg.visible" title="发起历史重查" width="480px">
        <p class="recheck-target">
          基线版本：V{{ recheckDlg.version }}（历史快照不删除、不覆盖；重查任务将产出新版本）
        </p>
        <!-- G04/G05 R4：重查范围预览（与后台执行同口径） -->
        <div v-if="recheckDlg.scopeLoading" class="scope-box">范围加载中…</div>
        <div v-else-if="recheckDlg.scope" class="scope-box">
          <div class="scope-line">
            基线时点：<span class="mono">{{ String(recheckDlg.scope.baselineCreatedAt || '').replace('T', ' ').slice(0, 19) }}</span>
            · 基线风险：{{ riskText(recheckDlg.scope.baselineRiskLevel) }}
          </div>
          <div class="scope-line">
            目标假设（{{ recheckDlg.scope.targetHypotheses.length }} 项）：
          </div>
          <div v-if="!recheckDlg.scope.targetHypotheses.length" class="scope-empty">基线时点无可核实的待验证假设</div>
          <ul v-else class="scope-list">
            <li v-for="h in recheckDlg.scope.targetHypotheses" :key="h.hypothesisId">
              <el-tag size="small" :type="h.status === 'pending' ? 'warning' : h.status === 'verified' ? 'success' : 'info'">
                {{ hypText(h.status) }}
              </el-tag>
              <span class="scope-stmt">{{ bizText(h.statement) }}</span>
            </li>
          </ul>
          <div v-if="recheckDlg.scope.excludedHypotheses.length" class="scope-line">
            范围外假设（{{ recheckDlg.scope.excludedHypotheses.length }} 项，状态保持不变）：
          </div>
          <ul v-if="recheckDlg.scope.excludedHypotheses.length" class="scope-list excluded">
            <li v-for="h in recheckDlg.scope.excludedHypotheses" :key="h.hypothesisId">
              <span class="scope-stmt">{{ bizText(h.statement) }}</span>
              <span class="muted">（{{ bizText(h.reason) }}）</span>
            </li>
          </ul>
          <p class="scope-note">{{ recheckDlg.scope.note }}</p>
        </div>
        <el-input
          v-model="recheckDlg.reason" type="textarea" :rows="3"
          placeholder="重查理由（必填，进入审计链），如：依据证据已失效，需重新核实" />
        <template #footer>
          <el-button size="small" @click="recheckDlg.visible = false">取消</el-button>
          <el-button
            size="small" type="primary" :loading="recheckDlg.submitting"
            :disabled="!recheckDlg.reason.trim()"
            @click="doRecheck"
          >创建重查任务</el-button>
        </template>
      </el-dialog>
    </template>
  </div>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { api } from '@/api'
import { useCaseState, riskText, riskTagType, toolText, plainText, contentText, bizText } from '@/composables'
import MarkdownView from '@/components/MarkdownView.vue'

const props = defineProps({ caseId: { type: String, required: true } })
const caseIdRef = computed(() => props.caseId)
const { state, loading } = useCaseState(caseIdRef)

const factors = computed(() => state.value?.risk?.factors || [])
const evidence = computed(() => state.value?.evidence || [])
// MONEY-FACT-r1：本版本摘要/建议的金额核验状态（业务投影已清理，原文在审计）
const riskAmountVerification = computed(() => state.value?.risk?.amountVerification || null)
const riskAmountAlertText = computed(() => {
  const v = riskAmountVerification.value
  return `本版本摘要/建议存在金额未通过核验，业务投影已清理，原始内容见审计：${
    v?.message || '金额未通过核验'}`
})
const versions = ref([])
const deltaVersion = ref(2)
const delta = ref(null)
const reports = ref([])
const reportBasis = ref('live')
const reportVersion = ref(1)
const report = ref(null)
const reportGenerating = ref(false)

/** 报告展示用中文转换（下载文件仍保留机器码，便于追溯） */
const LEVEL_TEXT = { high: '高风险', medium: '中风险', low: '低风险', unknown: '未评估' }
const STAGE_TEXT = {
  intake: '受理', investigating: '调查中', awaiting_materials: '待补充材料',
  approved: '已批复', rejected: '已拒贷', post_loan: '贷后',
  watchlist: '关注名单', closed: '已关闭',
}
const EV_TYPE_TEXT = {
  financial: '财报分析', account_flow: '账户流水', court: '司法记录', news: '行业舆情',
  credit_report: '征信报告', tax: '税务数据', field_visit: '实地走访',
  material: '信贷材料', cross_case: '跨案线索', policy: '政策合规', external: '外部事件',
}
const EV_STATUS_TEXT = { active: '有效', superseded: '已覆盖', invalidated: '已作废' }
const HYP_STATUS_TEXT = { pending: '待验证', verified: '已证实', falsified: '已证伪', inconclusive: '暂无结论' }
const HIT_RESULT_TEXT = {
  hit: '命中', pass: '通过', fail: '不通过', warn: '关注',
  skip: '不适用', manual_review: '转人工',
}
const DECISION_TEXT = { approve: '通过', conditional_approve: '有条件通过', reject: '拒绝' }
const COND_STATUS_TEXT = { pending: '待满足', matched: '一致', mismatch: '不一致', missing: '合同缺失', waived: '已豁免' }
const CONTRACT_STATUS_TEXT = { active: '生效中', superseded: '已替换', terminated: '已终止' }
const ACTION_STATUS_TEXT = { pending: '待接管', assigned: '已指派', done: '已闭环', overdue: '已逾期' }
const RULE_ID_TEXT = {
  blacklist: '失信黑名单', industryCategory: '行业大类', environmentalCompliance: '环评合规',
  taxStatus: '纳税状态', socialSecurityArrears: '社保欠缴', fixedAssetCollateral: '固定资产抵押',
}
const OP_TEXT = { '<=': '不高于', '>=': '不低于', '<': '低于', '>': '高于', '==': '等于', '!=': '不等于' }

function ratioText(v) {
  const n = Number(v)
  if (!Number.isNaN(n) && n >= 0 && n <= 1) return `${Math.round(n * 100)}%`
  return String(v)
}

const REPORT_FIELD_TEXT = { collateral_ratio: '抵押率', guarantee_ratio: '担保比例' }
/** 比对备注中的“合同字段=值 满足/违反 运算符 阈值”转人话 */
function humanizeConditionNote(note) {
  if (!note) return ''
  return String(note).replace(
    /合同\s+([A-Za-z_]+)=([0-9.]+)\s*(满足|违反)\s*(<=|>=|<|>|==|!=)\s*([0-9.]+)/,
    (_, f, v, verb, op, th) =>
      `合同${REPORT_FIELD_TEXT[f] || '要素'} ${ratioText(v)} ${verb}${OP_TEXT[op] || op}${ratioText(th)}`)
}
/** 所有行统一清理：去 Markdown 粗体、去掉冒号后的列表序号、风险等级转中文；
 *  R56/A3：历史报告里按机器结构截断的证据原文不再直接展示，指向可读摘要出口 */
function finishReportLine(line) {
  let out = String(line)
    .replace(/\*\*(.+?)\*\*/g, '$1')
    .replace(/(：)(\d+)[.、]\s*/g, '$1')
    .replace(/\b(high|medium|low|unknown)\b/g, (m) => LEVEL_TEXT[m])
  if (/([：:])\s*[\[{]\s*["{[]/.test(out)) {
    out = out.replace(/([：:])\s*[\[{][\s\S]*$/, '$1（结构化证据原文已按机器结构存档，可读摘要见「证据与假设」页）')
  }
  return out
}

/** 仅用于页面预览：把后端报告中的机器码转成中文，不改动下载原文与历史存档 */
function humanizeReport(md) {
  return String(md || '').split('\n').map((line) => {
    let m
    let out = line
    if ((m = line.match(/^- 当前阶段：([a-z_]+)$/))) {
      out = `- 当前阶段：${STAGE_TEXT[m[1]] || m[1]}`
    } else if ((m = line.match(/^- 风险等级：([a-z]+)（V(\d+)）$/))) {
      out = `- 风险等级：${LEVEL_TEXT[m[1]] || m[1]}（V${m[2]}）`
    } else if ((m = line.match(/^- (.+?)：([a-z]+)｜(.*)$/))) {
      out = `- ${m[1]}：${LEVEL_TEXT[m[2]] || m[2]}｜${m[3]}`
    } else if ((m = line.match(/^- 证据\[([^\]]+)\] ([a-z_]+)（([a-z]+)）：(.*)$/))) {
      out = `- 证据[${m[1]}] ${EV_TYPE_TEXT[m[2]] || '业务证据'}（${EV_STATUS_TEXT[m[3]] || m[3]}）：${contentText(m[4], 120)}`
    } else if ((m = line.match(/^- 假设\[([^\]]+)\]（([a-z]+)）：(.*)$/))) {
      out = `- 假设[${m[1]}]（${HYP_STATUS_TEXT[m[2]] || m[2]}）：${m[3]}`
    } else if ((m = line.match(/^- ([A-Za-z]+)：([a-z_]+)（(.*)）$/))) {
      out = `- ${RULE_ID_TEXT[m[1]] || '政策规则'}：${HIT_RESULT_TEXT[m[2]] || m[2]}（${m[3]}）`
    } else if ((m = line.match(/^- ([a-z_]+)（(.*)）：(.*)$/))) {
      out = `- ${DECISION_TEXT[m[1]] || '人工决定'}（${m[2]}）：${m[3]}`
    } else if ((m = line.match(/^- (.+?) (<=|>=|<|>|==|!=) ([0-9.]+)：([a-z_]+)(（.*）)?$/))) {
      const note = m[5] ? `（${humanizeConditionNote(m[5].slice(1, -1))}）` : ''
      out = `- ${m[1]}${OP_TEXT[m[2]] || m[2]}${ratioText(m[3])}：${COND_STATUS_TEXT[m[4]] || m[4]}${note}`
    } else if ((m = line.match(/^- 合同（rev\.(\d+)）：([a-z_]+)$/))) {
      out = `- 合同（第 ${m[1]} 版）：${CONTRACT_STATUS_TEXT[m[2]] || m[2]}`
    } else if ((m = line.match(/^- (.+?)（([a-z_]+)）$/))) {
      out = `- ${m[1]}（${ACTION_STATUS_TEXT[m[2]] || m[2]}）`
    }
    return finishReportLine(out)
  }).join('\n')
}
const reportDisplayMarkdown = computed(() => humanizeReport(
  (report.value?.amountWarning || '') + (report.value?.markdown || '')))
const recheckDlg = ref({ visible: false, version: 1, reason: '', submitting: false,
                          scope: null, scopeLoading: false })

/** MONEY-FACT-r1：金额核验状态文案（引用有效 ≠ 金额已核验） */
function amountTagText(v) {
  return v?.status === 'MISMATCH' ? '金额待更正' : '金额未核验'
}

/** G10：风险因子引用的证据中已失效（superseded/invalidated）的清单 */
function invalidEvidence(row) {
  const byId = new Map(evidence.value.map((e) => [e.id, e.status]))
  return (row.evidenceIds || []).filter((id) => {
    const st = byId.get(id)
    return st && st !== 'active'
  })
}

function openRecheck(row) {
  const invalid = invalidEvidence(row).join('、')
  recheckDlg.value.version = state.value?.risk?.version || 1
  recheckDlg.value.reason = `风险因子「${row.name}」依据证据 ${invalid} 已失效，需重新核实`
  loadRecheckScope(recheckDlg.value.version)
  recheckDlg.value.visible = true
}

function openRecheckFromVersion(version) {
  recheckDlg.value.version = version
  recheckDlg.value.reason = `以 V${version} 历史报告为基线重新核实`
  loadRecheckScope(version)
  recheckDlg.value.visible = true
}

/** R9/G05：Delta 因子"等级 / 分值"展示（未评估态显示 unknown / —） */
function deltaFactorText(f) {
  if (!f) return '—'
  return `${riskText(f.level)} / ${f.score ?? '—'}${f.score == null ? '' : ' 分'}`
}

function hypText(s) {
  return { pending: '待验证', verified: '已证实', falsified: '已证伪', inconclusive: '暂无结论' }[s] || s
}

/** G04/G05 R4：重查范围预览（与后台执行同口径：基线时点过滤） */
async function loadRecheckScope(version) {
  recheckDlg.value.scope = null
  recheckDlg.value.scopeLoading = true
  try {
    recheckDlg.value.scope = await api.get(
      `/api/cases/${props.caseId}/risk-versions/${version}/recheck-scope`)
  } catch {
    recheckDlg.value.scope = null
  } finally {
    recheckDlg.value.scopeLoading = false
  }
}

async function doRecheck() {
  recheckDlg.value.submitting = true
  try {
    const r = await api.post(
      `/api/cases/${props.caseId}/risk-versions/${recheckDlg.value.version}/recheck`,
      { reason: recheckDlg.value.reason.trim(), operator: '信贷调查岗' },
    )
    ElMessage.success(`重查任务已创建（基于 V${r.basedOnVersion}）：${(r.taskId || '').slice(0, 14)}`)
    recheckDlg.value.visible = false
    window.dispatchEvent(new CustomEvent('go-tab', {
      detail: { tab: 'investigation', caseId: props.caseId },
    }))
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    recheckDlg.value.submitting = false
  }
}

const versionOptions = computed(() => versions.value.map((v) => v.version))

/** R12/G14：仅当实际存在两个及以上版本时才提供 Delta 对比；单版本不默认指向不存在的 V2 */
const hasComparableVersions = computed(() => versionOptions.value.some((v) => v >= 2))

async function loadVersions() {
  try {
    versions.value = await api.get(`/api/cases/${props.caseId}/versions`)
    const latest = versions.value.length ? versions.value[versions.value.length - 1].version : 1
    // R12/G14：默认值只从真实存在的版本中选择；单版本案件不再落到不存在的 V2
    deltaVersion.value = Math.max(2, Math.min(latest, 2)) <= latest
      ? Math.max(2, Math.min(latest, 2))
      : latest
    if (!hasComparableVersions.value) delta.value = null
  } catch {
    versions.value = []
  }
}

async function loadDelta() {
  if (deltaVersion.value < 2) return
  try {
    delta.value = await api.get(`/api/cases/${props.caseId}/versions/${deltaVersion.value}/delta`)
  } catch (e) {
    delta.value = null
    // R12/G14：服务端对不存在版本返回 404/422，页面如实回显错误，不显示假 Delta
    ElMessage.error(e.message)
  }
}

async function loadReports() {
  reports.value = await api.get(`/api/cases/${props.caseId}/reports`).catch(() => [])
}

async function generateReport() {
  if (reportBasis.value === 'version' && !reportVersion.value) {
    ElMessage.warning('请选择历史版本')
    return
  }
  reportGenerating.value = true
  try {
    report.value = await api.post(`/api/cases/${props.caseId}/reports`, {
      basis: reportBasis.value,
      basedOnVersion: reportBasis.value === 'version' ? reportVersion.value : undefined,
    })
    ElMessage.success('报告已生成并固化指纹')
    loadReports()
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    reportGenerating.value = false
  }
}

async function openReport(row) {
  try {
    report.value = await api.get(`/api/cases/${props.caseId}/reports/${row.reportId}`)
  } catch (e) {
    ElMessage.error(e.message)
  }
}

function downloadReport() {
  if (!report.value) return
  const suffix = report.value.basis === 'live'
    ? 'live'
    : `v${report.value.basedOnVersion}`
  // MONEY-FACT-r1：下载件同样带金额核验提示；报告原件 markdown 本身不改写
  const content = (report.value.amountWarning || '') + report.value.markdown
  const blob = new Blob([content], { type: 'text/markdown;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = `report-${props.caseId}-${suffix}-${String(report.value.snapshotHash).slice(0, 8)}.md`
  a.click()
  URL.revokeObjectURL(url)
}

watch(() => props.caseId, () => {
  delta.value = null
  report.value = null
  loadVersions()
  loadReports()
}, { immediate: true })
</script>

<style scoped>
.mono {
  font-family: monospace;
  font-size: 12px;
  color: #909399;
}
/* MONEY-FACT-r1：依据状态列（引用有效 / 金额核验状态并列） */
.status-cell {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
}
.amount-alert {
  margin-bottom: 10px;
}
.muted {
  color: #909399;
  font-size: 13px;
}
.delta-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.delta-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 10px;
  border-radius: 6px;
  margin-bottom: 6px;
  font-size: 13px;
  flex-wrap: wrap;
}
.delta-row.changed { background: #fdf6ec; border: 1px solid #faecd8; }
.delta-row.added { background: #f0f9eb; border: 1px solid #e1f3d8; }
.delta-row.removed { background: #f4f4f5; border: 1px solid #e9e9eb; }
.d-name { font-weight: 600; min-width: 120px; }
.d-old { color: #909399; }
.d-arrow { color: #409eff; font-weight: 600; }
.d-new { color: #303133; font-weight: 600; }
.d-reason { color: #606266; }
.reco-row {
  display: flex;
  align-items: flex-start;
  gap: 10px;
}
.reco-text { line-height: 1.7; }
.waiting {
  margin-top: 8px;
  color: #e6a23c;
  font-size: 13px;
}
.report-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.report-view {
  border-top: 1px dashed #e4e7ed;
  margin-top: 4px;
}
.report-meta {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 10px 4px 6px;
  font-size: 13px;
  color: #606266;
  flex-wrap: wrap;
}
.report-md {
  max-height: 420px;
  overflow: auto;
  background: #fafbfc;
  border: 1px solid #ebeef5;
  border-radius: 6px;
  padding: 12px 14px;
  font-size: 12.5px;
  line-height: 1.7;
  white-space: normal;
  word-break: break-word;
  margin: 0 4px 10px;
}
.clickable :deep(tbody tr) { cursor: pointer; }
.ev-invalid {
  color: #f56c6c;
  text-decoration: line-through;
}
.recheck-target {
  font-size: 13px;
  color: #606266;
  margin: 0 0 10px;
}
.scope-box {
  border: 1px dashed #d9ecff;
  background: #f5f9ff;
  border-radius: 6px;
  padding: 8px 12px;
  margin-bottom: 10px;
  font-size: 13px;
  color: #303133;
}
.scope-line {
  line-height: 1.8;
  font-weight: 600;
}
.scope-list {
  margin: 2px 0 6px;
  padding-left: 18px;
}
.scope-list li {
  list-style: disc;
  line-height: 1.8;
  display: flex;
  align-items: flex-start;
  gap: 6px;
}
.scope-list.excluded li { color: #909399; }
.scope-stmt { word-break: break-all; }
.scope-empty { color: #909399; }
.scope-note {
  margin: 6px 0 0;
  font-size: 12px;
  color: #909399;
  line-height: 1.6;
}
</style>
