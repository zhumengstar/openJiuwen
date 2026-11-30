<template>
  <div class="tab-page">
    <el-skeleton v-if="loading && !state" :rows="6" animated />
    <div v-else-if="!state" class="empty-hint">案件不存在或后端不可用</div>
    <template v-else>
      <div class="panel-card">
        <div class="panel-title">
          当前生效政策包 · {{ pack.packId ? `V${pack.version}（${pack.packId}#）` : '' }}
        </div>
        <div class="panel-body">
          <div class="pack-meta">
            <span>生效时间：{{ pack.packId ? '2026-09-01' : '—' }}</span>
            <span>规则数：{{ rules.length }}</span>
            <span v-if="pack.packId">维护人：政策管理岗</span>
            <el-button size="small" type="primary" plain :loading="checking" @click="checkPolicy">
              执行政策检查（确定性评估）
            </el-button>
          </div>
          <el-table :data="rules" size="small">
            <el-table-column label="规则" width="120">
              <template #default="{ row }">{{ ruleName(row.id) }}</template>
            </el-table-column>
            <el-table-column prop="name" label="名称" width="170" />
            <el-table-column label="严重度" width="80">
              <template #default="{ row }">
                <el-tag :type="sevTagType(row.severity)" size="small">
                  {{ sevText(row.severity) }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="判定条件" width="220">
              <template #default="{ row }">
                <span>{{ ruleExpr(row) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="说明" show-overflow-tooltip>
              <template #default="{ row }">{{ descText(row) }}</template>
            </el-table-column>
          </el-table>
        </div>
      </div>

      <!-- G08/REQ-0034：政策包版本管理（发布切换 + 模拟重放） -->
      <div class="panel-card" style="margin-top: 12px">
        <div class="head-row">
          <div class="panel-title">政策包版本（{{ packs.length }} 个 · 发布即切换活跃包，旧包保留）</div>
          <el-button size="small" type="primary" plain @click="openPublish">发布新政策包</el-button>
        </div>
        <div class="panel-body">
          <div v-if="!packs.length" class="empty-hint">暂无政策包历史</div>
          <el-table v-else :data="packs" size="small">
            <el-table-column prop="packId" label="#" width="50" />
            <el-table-column label="版本" width="130">
              <template #default="{ row }">
                <el-tag v-if="row.active" type="success" size="small">活跃</el-tag>
                <span class="pack-ver">V{{ row.version }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="effectiveFrom" label="生效日期" width="110" />
            <el-table-column label="规则数" width="70">
              <template #default="{ row }">{{ (row.rules || []).length }}</template>
            </el-table-column>
            <el-table-column prop="note" label="说明" show-overflow-tooltip />
            <el-table-column prop="operator" label="维护人" width="100" />
            <el-table-column label="操作" width="110">
              <template #default="{ row }">
                <el-button
                  size="small" text type="primary"
                  :loading="replayLoading === row.packId"
                  :disabled="row.active"
                  @click="replay(row)"
                >模拟重放</el-button>
              </template>
            </el-table-column>
          </el-table>
          <div v-if="replayResult" class="replay-box">
            <div class="replay-head">
              <span>
                模拟重放：V{{ replayResult.version }}（pack #{{ replayResult.packId }}）·
                当前案件事实 × 该版本规则
              </span>
              <el-tag type="info" size="small">纯计算 · 不改写正式命中/决定/风险</el-tag>
            </div>
            <el-table :data="replayResult.hits" size="small">
              <el-table-column label="规则" width="120">
                <template #default="{ row }">{{ ruleName(row.ruleId) }}</template>
              </el-table-column>
              <el-table-column label="结果" width="90">
                <template #default="{ row }">
                  <el-tag :type="hitTagType(row.result)" size="small">{{ hitText(row.result) }}</el-tag>
                </template>
              </el-table-column>
              <el-table-column label="实际值" width="110">
                <template #default="{ row }">{{ inputText(row.inputValue) }}</template>
              </el-table-column>
              <el-table-column label="合格要求" width="130">
                <template #default="{ row }">{{ thresholdText(row.threshold) }}</template>
              </el-table-column>
              <el-table-column prop="detail" label="评估详情" show-overflow-tooltip>
                <template #default="{ row }">{{ policyDetailText(row.detail) }}</template>
              </el-table-column>
            </el-table>
          </div>
        </div>
      </div>

      <div class="panel-card" style="margin-top: 12px">
        <div class="panel-title">本案件命中情况（{{ hits.length }} 条）</div>
        <div class="panel-body">
          <div v-if="!hits.length" class="empty-hint">暂无政策命中记录；审批流会基于当前政策包自动评估</div>
          <el-table v-else :data="hits" size="small">
            <el-table-column label="规则" width="120">
              <template #default="{ row }">{{ ruleName(row.ruleId) }}</template>
            </el-table-column>
            <el-table-column label="结果" width="90">
              <template #default="{ row }">
                <el-tag :type="hitTagType(row.result)" size="small">{{ hitText(row.result) }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="实际值" width="110">
              <template #default="{ row }">{{ inputText(row.inputValue) }}</template>
            </el-table-column>
            <el-table-column label="合格要求" width="130">
              <template #default="{ row }">{{ thresholdText(row.threshold) }}</template>
            </el-table-column>
            <el-table-column prop="detail" label="评估详情" show-overflow-tooltip>
              <template #default="{ row }">{{ policyDetailText(row.detail) }}</template>
            </el-table-column>
            <el-table-column prop="createdAt" label="评估时间" width="165" />
            <el-table-column label="操作" width="90">
              <template #default="{ row }">
                <el-button
                  v-if="row.result === 'hit'"
                  size="small" text type="warning"
                  @click="openException(row)"
                >政策例外</el-button>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </div>

      <!-- G08/REQ-0034：本案政策例外（保留原命中轨迹） -->
      <div class="panel-card" style="margin-top: 12px">
        <div class="panel-title">本案政策例外（{{ exceptions.length }} 条 · 例外保留原命中，不删除轨迹）</div>
        <div class="panel-body">
          <div v-if="!exceptions.length" class="empty-hint">暂无政策例外</div>
          <el-table v-else :data="exceptions" size="small">
            <el-table-column prop="ruleId" label="规则" width="60" />
            <el-table-column prop="reason" label="例外理由" show-overflow-tooltip />
            <el-table-column prop="operator" label="操作者" width="110" />
            <el-table-column prop="createdAt" label="时间" width="165" />
          </el-table>
        </div>
      </div>
    </template>
  </div>

  <!-- 发布政策包对话框 -->
  <el-dialog v-model="publishVisible" title="发布新政策包（即时切换活跃包）" width="640px">
    <el-form label-position="top" size="small">
      <div class="dialog-row">
        <el-form-item label="版本号" required style="width: 200px">
          <el-input v-model="publishForm.version" placeholder="如 2026.10-r2" />
        </el-form-item>
        <el-form-item label="生效日期" style="width: 160px">
          <el-input v-model="publishForm.effectiveFrom" placeholder="YYYY-MM-DD" />
        </el-form-item>
        <el-form-item label="说明" style="flex: 1">
          <el-input v-model="publishForm.note" placeholder="如：新增行业集中度规则" />
        </el-form-item>
      </div>
      <el-form-item label="规则 DSL（JSON，预填当前活跃包）" required>
        <el-input v-model="publishForm.rulesJson" type="textarea" :rows="10" class="mono-input" />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button size="small" @click="publishVisible = false">取消</el-button>
      <el-button size="small" type="primary" :loading="publishing" @click="doPublish">发布并切换</el-button>
    </template>
  </el-dialog>

  <!-- 政策例外对话框 -->
  <el-dialog v-model="exceptionVisible" title="案件政策例外（保留原命中轨迹）" width="460px">
    <el-form label-position="top" size="small">
      <el-form-item label="规则">
        <el-input v-model="exceptionForm.ruleId" disabled style="width: 120px" />
      </el-form-item>
      <el-form-item label="例外理由（必填，进入审计链）" required>
        <el-input v-model="exceptionForm.reason" type="textarea" :rows="3"
          placeholder="如：该命中源于续贷口径差异，已人工复核，准予例外" />
      </el-form-item>
      <el-form-item label="操作者">
        <el-input v-model="exceptionForm.operator" style="width: 200px" />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button size="small" @click="exceptionVisible = false">取消</el-button>
      <el-button size="small" type="warning" @click="doException">登记例外</el-button>
    </template>
  </el-dialog>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { api } from '@/api'
import { useCaseState, useOperator, policyFactText, policyOpText, valueText } from '@/composables'

const props = defineProps({ caseId: { type: String, required: true } })
const caseIdRef = computed(() => props.caseId)
const { state, loading } = useCaseState(caseIdRef)
// 操作者取部署账号，不在代码内硬编码人名
const operator = useOperator('POL-001')

const pack = ref({ packId: null, version: '', rules: [] })
const hits = ref([])
const checking = ref(false)
const packs = ref([])
const exceptions = ref([])
const publishVisible = ref(false)
const publishing = ref(false)
const publishForm = ref({ version: '', note: '', effectiveFrom: '', rulesJson: '' })
const replayLoading = ref(0)
const replayResult = ref(null)
const exceptionVisible = ref(false)
const exceptionForm = ref({ ruleId: '', reason: '', operator: '' })

const rules = computed(() => pack.value.rules || [])

async function checkPolicy() {
  checking.value = true
  try {
    const r = await api.post(`/api/cases/${props.caseId}/policy/check`)
    ElMessage.success(`评估完成：${r.hitCount ?? r.hits.filter((h) => h.result === 'hit').length} 条命中`)
    load()
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    checking.value = false
  }
}

async function load() {
  try {
    pack.value = await api.get('/api/policy/rules')
  } catch {
    pack.value = { packId: null, version: '', rules: [] }
  }
  try {
    hits.value = await api.get(`/api/cases/${props.caseId}/policy/hits`)
  } catch {
    hits.value = []
  }
  packs.value = await api.get('/api/policy/packs').catch(() => [])
  exceptions.value = await api
    .get(`/api/cases/${props.caseId}/policy-exceptions`)
    .catch(() => [])
}
watch(() => props.caseId, load, { immediate: true })

function openPublish() {
  const active = packs.value.find((p) => p.active) || { version: '', rules: [] }
  publishForm.value = {
    version: '',
    note: '',
    effectiveFrom: new Date().toISOString().slice(0, 10),
    rulesJson: JSON.stringify(active.rules || [], null, 2),
  }
  publishVisible.value = true
}

async function doPublish() {
  let rules
  try {
    rules = JSON.parse(publishForm.value.rulesJson)
  } catch {
    ElMessage.error('规则 JSON 解析失败，请检查格式')
    return
  }
  publishing.value = true
  try {
    const r = await api.post('/api/policy/packs', {
      version: publishForm.value.version,
      note: publishForm.value.note,
      effectiveFrom: publishForm.value.effectiveFrom,
      rules,
      operator: '政策管理岗',
    })
    ElMessage.success(`已发布 V${r.version}（${r.ruleCount} 条规则，即时切换为活跃包）`)
    publishVisible.value = false
    load()
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    publishing.value = false
  }
}

async function replay(row) {
  replayLoading.value = row.packId
  try {
    replayResult.value = await api.post('/api/policy/replay', {
      caseId: props.caseId,
      packId: row.packId,
    })
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    replayLoading.value = 0
  }
}

function openException(row) {
  exceptionForm.value.ruleId = row.ruleId
  exceptionForm.value.reason = ''
  exceptionForm.value.operator = operator.value
  exceptionVisible.value = true
}

async function doException() {
  if (!exceptionForm.value.reason.trim()) {
    ElMessage.warning('例外理由必填')
    return
  }
  try {
    await api.post(`/api/cases/${props.caseId}/policy-exception`, {
      ruleId: exceptionForm.value.ruleId,
      reason: exceptionForm.value.reason,
      operator: exceptionForm.value.operator,
    })
    ElMessage.success('政策例外已登记并写入审计')
    exceptionVisible.value = false
    load()
  } catch (e) {
    ElMessage.error(e.message)
  }
}

/** 政策规则 DSL → 中文判定条件（不直接显示字段名与运算符码） */
function ruleExpr(r) {
  const d = r.dsl || {}
  const fact = policyFactText(d.fact)
  if (d.op === 'not_empty') return `${fact}必须已提供`
  if (d.op === 'in') {
    return `${fact}属于「${(d.values || []).map(valueText).join(' / ')}」`
  }
  return `${fact}${policyOpText(d.op)}「${valueText(d.value)}」`
}

/** 审计/结果里的 JSON 字符串安全解析 */
function parseVal(v) {
  if (typeof v !== 'string') return v
  try { return JSON.parse(v) } catch { return v }
}

/** 实际值：null/布尔/JSON 字符串转人话 */
function inputText(v) {
  return valueText(parseVal(v))
}

/** 合格要求：{op,value,values} 结构转人话 */
function thresholdText(v) {
  const x = parseVal(v)
  if (x && typeof x === 'object' && !Array.isArray(x)) {
    if (x.op === 'in') return `属于「${(x.values || []).map(valueText).join(' / ')}」`
    if (x.op === 'not_empty') return '必须已提供'
    return `${policyOpText(x.op)}「${valueText(x.value)}」`
  }
  return valueText(x)
}
/** 规则说明中的字段路径/布尔值转中文 */
function descText(r) {
  return String(r.description || '')
    .replace(/policyFacts\.[A-Za-z]+/g, (f) => policyFactText(f))
    .replace(/\btrue\b/g, '是')
    .replace(/\bfalse\b/g, '否')
}
/** 规则 ID → 中文名称（页面不展示英文规则码） */
const RULE_ID_TEXT = {
  blacklist: '失信黑名单', industryCategory: '行业大类', environmentalCompliance: '环评合规',
  taxStatus: '纳税状态', socialSecurityArrears: '社保欠缴', fixedAssetCollateral: '固定资产抵押',
}
function ruleName(id) {
  return RULE_ID_TEXT[id] || '政策规则'
}
/** 评估详情中的 data_missing 标记转中文 */
function policyDetailText(s) {
  return String(s || '').replace(/（data_missing）/g, '（资料缺失，转人工）')
}
function hitText(r) {
  return {
    hit: '命中', pass: '通过', fail: '不通过', warn: '关注',
    skip: '不适用', manual_review: '转人工',
  }[r] || r
}
function hitTagType(r) {
  return {
    hit: 'danger', pass: 'success', fail: 'danger', warn: 'warning',
    skip: 'info', manual_review: 'warning',
  }[r] || 'info'
}
function sevText(s) {
  return { blocking: '阻断', warning: '提示', high: '高', medium: '中' }[s] || s
}
function sevTagType(s) {
  return { blocking: 'danger', warning: 'warning', high: 'danger', medium: 'warning' }[s] || 'info'
}
</script>

<style scoped>
.mono {
  font-family: monospace;
  font-size: 12px;
  color: #337ecc;
}
.pack-meta {
  display: flex;
  gap: 24px;
  margin-bottom: 10px;
  font-size: 13px;
  color: #606266;
}
.head-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}
.pack-ver { font-weight: 600; margin-left: 6px; }
.replay-box {
  margin-top: 12px;
  border: 1px dashed #c6e2ff;
  background: #f5f9ff;
  border-radius: 6px;
  padding: 8px 12px;
}
.replay-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 13px;
  color: #337ecc;
  margin-bottom: 6px;
}
.dialog-row {
  display: flex;
  gap: 12px;
}
.mono-input :deep(textarea) {
  font-family: monospace;
  font-size: 12px;
}
</style>
