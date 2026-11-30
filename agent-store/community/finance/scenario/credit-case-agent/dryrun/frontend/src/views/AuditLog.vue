<template>
  <div class="tab-page">
    <div class="panel-card">
      <div class="panel-title">
        里程碑事件日志（最近 {{ events.length }} 条）
        <span style="margin-left: auto">
          <el-button size="small" @click="load">刷新</el-button>
          <el-button size="small" type="primary" :loading="checking" @click="verify">校验审计链</el-button>
        </span>
      </div>
      <div class="panel-body">
        <el-alert
          v-if="chainResult"
          :type="chainResult.valid ? 'success' : 'error'"
          :title="chainResult.valid
            ? `审计链完整（${chainResult.total} 条事件，哈希链校验通过）`
            : `审计链断裂于 ${chainResult.brokenAt}（共 ${chainResult.total} 条）`"
          :closable="false"
          style="margin-bottom: 10px"
        />
        <el-table :data="events" size="small" max-height="560">
          <el-table-column prop="createdAt" label="时间" width="180" />
          <el-table-column prop="eventType" label="事件" width="150">
            <template #default="{ row }">{{ auditEventText(row.eventType) }}</template>
          </el-table-column>
          <el-table-column label="上下文" min-width="300">
            <template #default="{ row }">
              <span class="mono">
                {{ row.taskId ? `任务 ${String(row.taskId).slice(0, 12)}` : (row.runId ? `运行 ${String(row.runId).slice(0, 12)}` : '—') }}
              </span>
              <span v-if="row.versionId" style="color: #409eff"> · V{{ row.versionId }}</span>
            </template>
          </el-table-column>
          <el-table-column label="详情" min-width="380">
            <template #default="{ row }">
              <span style="word-break: break-all">{{ detailText(row.payload, row.eventType) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="哈希" width="130">
            <template #default="{ row }">
              <span class="mono muted">{{ row.hash?.slice(0, 10) }}</span>
            </template>
          </el-table-column>
        </el-table>
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref, watch } from 'vue'
import { api, getWorkspace } from '@/api'
import {
  auditEventText, candidateKindText, dispositionTypeText, eventTypeText, evidenceTypeText,
  factorText, rejectReasonText, riskText, stageText, taskKindText, toolText, valueText, bizText,
} from '@/composables'

const props = defineProps({ caseId: { type: String, required: true } })
const events = ref([])
const chainResult = ref(null)
const checking = ref(false)

// R18/B6 请求代际守卫：晚到响应不可回写当前视图
let reqGen = 0
function reqKey() {
  return `${getWorkspace()}::${props.caseId || ''}`
}

async function load() {
  // R17/B6：空 caseId（空演示空间/切换中）→ 清空旧空间审计数据
  if (!props.caseId) {
    reqGen += 1 // 使在途旧请求全部失效
    events.value = []
    chainResult.value = null
    return
  }
  const gen = ++reqGen
  const key = reqKey()
  try {
    const data = await api.get(`/api/cases/${props.caseId}/audit`)
    if (gen !== reqGen || key !== reqKey()) return
    events.value = data
  } catch {
    if (gen !== reqGen || key !== reqKey()) return
    events.value = []
  }
}
async function verify() {
  checking.value = true
  try {
    chainResult.value = await api.get('/api/audit/chain', { caseId: props.caseId })
  } catch {
    chainResult.value = null
  } finally {
    checking.value = false
  }
}
/** 审计载荷 → 中文人话摘要（不直接输出 JSON 或英文枚举） */
const RESULT_TEXT = {
  approve: '通过', conditional_approve: '有条件通过', reject: '拒绝',
  hit: '命中', pass: '通过', fail: '不通过', warn: '关注',
  skip: '不适用', manual_review: '转人工',
  matched: '一致', mismatch: '不一致', missing: '合同缺失', waived: '已豁免',
  added: '新增', existing: '已存在',
}
const STATUS_TEXT = {
  queued: '排队中', running: '进行中', paused: '已暂停', interrupted: '已中断',
  completed: '已完成', failed: '失败', cancelled: '已取消',
  active: '有效', superseded: '已覆盖', invalidated: '已作废',
  pending: '待处理', open: '开放', closed: '已关闭', done: '已完成',
  assigned: '已指派',
}
const HYP_STATUS_TEXT = { pending: '待验证', verified: '已证实', falsified: '已证伪', inconclusive: '暂无结论' }
/** 自由文本中的英文枚举/工具码/字段名转中文 */
function cnText(s) {
  return bizText(s)
}
const RULE_TEXT = {
  blacklist: '失信黑名单', industryCategory: '行业大类',
  environmentalCompliance: '环评合规', taxStatus: '纳税状态',
  socialSecurityArrears: '社保欠缴', fixedAssetCollateral: '固定资产抵押',
}
const FIELD_TEXT = { collateral_ratio: '抵押率', guarantee_ratio: '担保比例' }

function fieldValueText(field, v) {
  if (v == null) return '未提供'
  if (field === 'collateral_ratio' && typeof v === 'number') {
    return `${(v * 100).toFixed(v * 100 % 1 ? 1 : 0)}%`
  }
  return valueText(v)
}

/** R56-UI-SEMANTICS/B2：payload.type 按审计事件上下文选择字典。
 *
 * evidence.added 的 type 是证据类型（财报/流水/司法…），不能送进
 * 只处理外部事件类型的 eventTypeText；未知类型给中性提示，不伪装外部事件。
 */
function payloadTypeText(eventType, type) {
  if (!type) return ''
  const ev = String(eventType || '')
  if (ev.startsWith('evidence.')) {
    const text = evidenceTypeText(type)
    return text === '其他证据' ? `未知证据类型（原值 ${type}）` : text
  }
  if (ev === 'disposition.suggested' || ev === 'postloan.plan_created') {
    const text = dispositionTypeText(type)
    return text === '其他处置' ? `未知处置类型（原值 ${type}）` : text
  }
  if (ev.startsWith('candidate.')) return candidateKindText(type)
  if (ev.startsWith('event.')) return eventTypeText(type)
  return `未识别类型（原值 ${type}）`
}

function detailText(p, eventType = '') {
  if (!p || typeof p !== 'object') return '—'
  const parts = []
  const push = (t) => { if (t && !parts.includes(t)) parts.push(t) }
  if (p.detail) push(cnText(String(p.detail).slice(0, 160)))
  if (p.note) push(cnText(p.note))
  if (p.rationale) push(`理由：${cnText(String(p.rationale)).slice(0, 60)}`)
  if (p.reason) {
    const r = String(p.reason)
    push(`原因：${/[\u4e00-\u9fa5]/.test(r) ? cnText(r) : rejectReasonText(r)}`)
  }
  if (p.result) push(`结果：${RESULT_TEXT[p.result] || cnText(p.result)}`)
  if (p.status) {
    const map = String(eventType).includes('hypothesis') ? HYP_STATUS_TEXT : STATUS_TEXT
    push(`状态：${map[p.status] || cnText(p.status)}`)
  }
  if (p.kind) {
    // task.* 的 kind 是任务类型（initial/targeted/…），候选事件才是候选对象类型
    const isTask = String(eventType || '').startsWith('task.')
    push(`类型：${isTask ? taskKindText(p.kind) : candidateKindText(p.kind)}`)
  }
  if (p.factorKey) push(`风险因子：${factorText(p.factorKey)}`)
  if (p.riskLevel) push(`风险等级：${riskText(p.riskLevel)}`)
  if (p.level) push(`等级：${riskText(p.level)}`)
  if (p.tool) push(`工具：${toolText(p.tool)}`)
  if (p.sourceTool) push(`工具：${toolText(p.sourceTool)}`)
  if (p.ruleId) push(`规则：${RULE_TEXT[p.ruleId] || '政策规则'}`)
  if (p.type) push(`类型：${payloadTypeText(eventType, p.type)}`)
  if (p.summary) push(cnText(String(p.summary)).slice(0, 120))
  if (p.version != null) push(`V${p.version}`)
  if (p.evidenceCount != null) push(`证据 ${p.evidenceCount} 条`)
  if (p.factorCount != null) push(`风险因子 ${p.factorCount} 个`)
  if (p.conditionCount != null) push(`审批条件 ${p.conditionCount} 项`)
  if (p.revision != null) push(`合同修订第 ${p.revision} 版`)
  if (p.contractRevision != null) push(`合同第 ${p.contractRevision} 版`)
  if (p.total != null) push(`比对 ${p.total} 项`)
  if (p.mismatch != null) push(`不一致 ${p.mismatch} 项`)
  if (p.mismatchCount != null) push(`不一致 ${p.mismatchCount} 项`)
  if (p.fields && typeof p.fields === 'object') {
    push(Object.entries(p.fields)
      .map(([k, v]) => `${FIELD_TEXT[k] || '合同要素'} ${fieldValueText(k, v)}`)
      .join('、'))
  }
  if (p.from || p.to) push(`阶段：${stageText(p.from) || '—'} → ${stageText(p.to) || '—'}`)
  if (p.scenario) push(`场景：${p.scenario === 'case-story' ? '九步故事' : '预载演示'}`)
  if (p.query) push(`指令：${String(p.query).slice(0, 40)}`)
  if (p.amount != null) push(`金额 ${Number(p.amount).toLocaleString('zh-CN')} 元`)
  if (!parts.length) return '已完成（无附加说明）'
  return parts.join(' · ').slice(0, 200)
}
watch(() => props.caseId, load, { immediate: true })
</script>

<style scoped>
.mono {
  font-family: Consolas, 'Courier New', monospace;
  font-size: 12px;
  color: #909399;
}
.muted {
  color: #c0c4cc;
}
</style>
