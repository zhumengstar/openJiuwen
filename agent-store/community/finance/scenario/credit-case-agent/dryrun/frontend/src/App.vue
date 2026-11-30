<template>
  <el-config-provider :locale="zhCn">
    <div v-if="!authChecked" class="auth-loading">正在验证登录状态…</div>
    <Login v-else-if="!authed" @logged-in="onLoggedIn" />
    <div v-else class="app-shell">
      <header class="app-header">
        <div class="title">信贷案件审查智能体</div>
        <div class="subtitle">Credit Case Investigator · AG-UI Protocol</div>
        <div class="spacer"></div>
        <!-- r3 REQ-0038：双工作空间切换（业务工作台 / 演示学习空间） -->
        <el-segmented
          v-model="workspaceId"
          :options="workspaceOptions"
          size="small"
          class="workspace-switch"
          @change="onWorkspaceChange"
        />
        <el-tag v-if="health" :type="health.ok ? 'success' : 'danger'" effect="dark" size="small">
          {{ health.mode }} · {{ health.agentReady ? 'Agent 就绪' : 'Agent 未就绪' }}
        </el-tag>
        <span v-if="authUser" class="auth-user">{{ authUser }}</span>
        <el-button v-if="authUser" size="small" text class="logout-btn" @click="logout">退出登录</el-button>
      </header>
      <el-container class="app-body">
        <el-aside width="320px" class="case-aside">
          <div class="aside-head">案件列表</div>
          <div class="case-scroll">
            <div
              v-for="c in cases"
              :key="c.caseId"
              class="item-card"
              :class="{ active: c.caseId === currentCaseId }"
              @click="selectCase(c.caseId)"
            >
              <div class="case-line1">
                <span class="case-id">{{ c.caseId }}</span>
                <el-tag :type="riskTagType(c.riskLevel)" size="small">{{ riskText(c.riskLevel) }}</el-tag>
              </div>
              <div class="case-borrower">{{ c.borrower }}</div>
              <div class="muted">{{ c.industry }}</div>
              <div class="case-line2">
                <span>{{ amountText(c.amount) }} / {{ c.term }} 个月</span>
                <el-tag size="small" type="info">{{ stageText(c.stage) }}</el-tag>
              </div>
              <div v-if="c.activeTask && ['queued','running','paused'].includes(c.activeTask.status)"
                   class="case-task">
                <el-icon class="is-loading"><Loading /></el-icon>
                任务{{ taskStatusText(c.activeTask.status) }} · {{ taskKindText(c.activeTask.kind) }}
              </div>
            </div>

            <!-- R4/A2：运行模式与演示场景区分（评审第一包：按钮只切场景） -->
            <div v-if="workspaceId === 'presentation'" class="side-card">
              <div class="side-card-title">运行环境 · 演示空间</div>
              <div class="mode-row">
                <span class="mode-label">执行方式</span>
                <el-tag size="small" :type="modeTagType" effect="plain">{{ modeText }}</el-tag>
              </div>
              <!-- R13/B5（REQ-0039.4）：首次进入未初始化时显示空态，由用户明确装载 -->
              <template v-if="!presSeeded">
                <div class="scene-sub">演示空间尚未初始化（无案件种子，内置模板可用）</div>
                <div class="side-btn-row">
                  <el-button size="small" type="primary" :disabled="busy" @click="switchScenario('standard-demo')">装载预载演示</el-button>
                  <el-button size="small" :disabled="busy" @click="switchScenario('case-story')">装载九步故事（V0）</el-button>
                </div>
                <div class="side-hint">装载会重建演示空间五案（含 005 无资料对照案）与场景版本；业务空间数据不受影响</div>
              </template>
              <template v-else>
                <div class="scene-sub">演示场景（全量重置演示空间五案，政策包保留）</div>
                <div class="side-btn-row">
                  <el-button
                    size="small"
                    :type="scenario === 'standard-demo' ? 'primary' : 'default'"
                    :disabled="busy"
                    @click="switchScenario('standard-demo')"
                  >预载演示</el-button>
                  <el-button
                    size="small"
                    :type="scenario === 'case-story' ? 'primary' : 'default'"
                    :disabled="busy"
                    @click="switchScenario('case-story')"
                  >九步故事（V0）</el-button>
                </div>
              </template>
              <!-- REQ-0041：演示空间独立选择执行方式；real 未配置时禁用 -->
              <div class="scene-sub">执行方式（仅作用于演示空间，业务引擎不受影响）</div>
              <div class="side-btn-row">
                <el-button
                  size="small"
                  :type="demoMode === 'demo' ? 'primary' : 'default'"
                  :disabled="busy"
                  @click="switchDemoMode('demo')"
                >剧本演示</el-button>
                <el-button
                  size="small"
                  :type="demoMode === 'real' ? 'primary' : 'default'"
                  :disabled="busy || !realConfigured"
                  :title="realConfigured ? '' : 'real 模式未配置 LLM 凭据（backend/.env）'"
                  @click="switchDemoMode('real')"
                >真实 LLM{{ realConfigured ? '' : '（未配置）' }}</el-button>
              </div>
            </div>
            <div v-else class="side-card">
              <div class="side-card-title">运行环境</div>
              <div class="mode-row">
                <span class="mode-label">运行模式</span>
                <el-tag size="small" :type="modeTagType" effect="plain">{{ modeText }}</el-tag>
              </div>
              <div class="side-hint">由 backend/.env 的 AGENT_MODE 决定，重启后端生效；业务空间不允许在线切换执行方式</div>
            </div>

            <!-- G11：快捷操作（正常业务按钮两空间通用；演示重置仅演示空间展示，R13/B1） -->
            <div class="side-card">
              <div class="side-card-title">快捷操作 · {{ currentCaseId }}</div>
              <div class="side-btn-row">
                <el-button size="small" type="primary" plain :disabled="busy" @click="quickInvestigate('initial')">初始调查</el-button>
                <el-button size="small" plain :disabled="busy" @click="quickInvestigate('targeted')">定向核实</el-button>
              </div>
              <div class="side-btn-row">
                <el-button size="small" plain :disabled="busy" @click="goTab('investigation')">调查工作台</el-button>
                <el-button size="small" plain :disabled="busy" @click="goTab('postloan')">贷后监测</el-button>
              </div>
              <el-button
                v-if="workspaceId === 'presentation'"
                size="small" type="warning" plain class="reset-btn" :disabled="busy" @click="resetCurrentCase">
                重置本案（不触碰他案）
              </el-button>
            </div>

            <!-- G17：虚构数据与演示假设声明 -->
            <div class="side-card demo-disclaimer">
              <div class="side-card-title">演示声明</div>
              <div class="side-hint">
                本系统全部案件、企业、金额与事件均为虚构演示数据，不指向任何真实机构；
                政策引擎为确定性 DSL 重放，未知运算符/缺失事实一律转人工，不默认放行。
              </div>
            </div>

            <!-- r3 REQ-0040 + R13/B3：演示学习空间三段教学（约定主题，按真实对象计算进度） -->
            <div v-if="workspaceId === 'presentation'" class="side-card">
              <div class="side-card-title">学习引导 · 三段教学</div>
              <div class="guide-step" :class="{ done: guideDone(1) }">
                <div class="guide-title">① 主案九步主线</div>
                <div class="side-hint">
                  目标：看懂持续案件全链路。观察：首查 V1 → 定向核实 V2 → 人工条件审批 →
                  合同比对阻断 → 修订放款 → 贷后诉讼事件 → 增量 V3 → 处置闭环。
                </div>
                <div class="side-hint">操作：装载"九步故事"场景，按案件总览九步引导逐步执行</div>
                <div class="side-hint">结果：{{ guideDetail(1) }}</div>
                <div class="side-hint">价值：证明持续案件、主动调查和执行约束</div>
                <div class="side-btn-row">
                  <el-button size="small" plain :disabled="busy" @click="goTab('overview')">打开案件总览</el-button>
                </div>
              </div>
              <div class="guide-step" :class="{ done: guideDone(2) }">
                <div class="guide-title">② 非主案资料对照</div>
                <div class="side-hint">
                  目标：知道何时不知道。观察：无资料案因子保留"未评估"、有资料案正常评估、
                  补材料案收到财报后恢复调查——不降低门禁来方便过关。
                </div>
                <div class="side-hint">操作：004 有资料对照初查（因子正常评估）/ 005 无资料对照（因子保留"未评估"，不冒充已评估）</div>
                <div class="side-hint">结果：{{ guideDetail(2) }}</div>
                <div class="side-hint">价值：证明系统不编造结论，缺资料如实显示 unknown</div>
                <div class="side-btn-row">
                  <el-button size="small" plain :disabled="busy" @click="goTab('risk')">去风险状态</el-button>
                </div>
              </div>
              <div class="guide-step" :class="{ done: guideDone(3) }">
                <div class="guide-title">③ Playbook 跨案复用</div>
                <div class="side-hint">
                  目标：复用程序不复制事实。观察：从案件沉淀调查路径 → 跨案采用生成目标计划
                  （经验仅作参考线索）或记录拒绝理由。
                </div>
                <div class="side-hint">操作：在实时驾驶舱 Playbook 目录沉淀并采用/拒绝</div>
                <div class="side-hint">结果：{{ guideDetail(3) }}</div>
                <div class="side-hint">价值：证明程序资产可复用而源案事实不越界</div>
                <div class="side-btn-row">
                  <el-button size="small" plain :disabled="busy" @click="goTab('dashboard')">打开 Playbook 目录</el-button>
                </div>
              </div>
              <div class="side-hint">学习进度：{{ guideProgressText }}</div>
            </div>
          </div>
        </el-aside>
        <el-main class="workbench-main">
          <div class="stage-workbench">
            <nav class="stage-nav">
              <el-segmented v-model="stage" :options="stageOptions" />
            </nav>
            <div class="workbench-tabs">
              <el-tabs v-model="activeTab">
                <el-tab-pane
                  v-for="t in currentTabs"
                  :key="t.name"
                  :label="t.label"
                  :name="t.name"
                  lazy
                >
                  <component :is="t.component" :case-id="currentCaseId" />
                </el-tab-pane>
              </el-tabs>
            </div>
          </div>
        </el-main>
      </el-container>
    </div>
  </el-config-provider>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Loading } from '@element-plus/icons-vue'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import { api, getWorkspace, setUnauthorizedHandler, setWorkspace } from '@/api'
import { taskKindText } from '@/composables'
import Login from '@/views/Login.vue'
import CaseOverview from '@/views/CaseOverview.vue'
import AuditLog from '@/views/AuditLog.vue'
import Investigation from '@/views/Investigation.vue'
import EvidenceHypo from '@/views/EvidenceHypo.vue'
import PolicyCheck from '@/views/PolicyCheck.vue'
import RiskStatus from '@/views/RiskStatus.vue'
import ApprovalContract from '@/views/ApprovalContract.vue'
import PostLoan from '@/views/PostLoan.vue'
import Dashboard from '@/views/Dashboard.vue'
import GraphView from '@/views/GraphView.vue'
import Portfolio from '@/views/Portfolio.vue'

const stage = ref('案件')
const stageOptions = ['案件', '调查', '决策', '贷后', '跨案']
const allTabs = {
  案件: [
    { name: 'overview', label: '案件总览', component: CaseOverview },
    { name: 'audit', label: '审计记录', component: AuditLog },
  ],
  调查: [
    { name: 'investigation', label: '调查工作台', component: Investigation },
    { name: 'evidence', label: '证据与假设', component: EvidenceHypo },
    { name: 'policy', label: '政策检查', component: PolicyCheck },
  ],
  决策: [
    { name: 'risk', label: '风险状态', component: RiskStatus },
    { name: 'approval', label: '审批与合同（要素比对演示）', component: ApprovalContract },
  ],
  贷后: [
    { name: 'postloan', label: '贷后监测', component: PostLoan },
  ],
  跨案: [
    { name: 'dashboard', label: '实时驾驶舱', component: Dashboard },
    { name: 'graph', label: '关联图谱', component: GraphView },
    { name: 'portfolio', label: '组合风险', component: Portfolio },
  ],
}
const currentTabs = computed(() => allTabs[stage.value])
const activeTab = ref('overview')
// G11：切换阶段自动选中该阶段首个合法页签，避免空白
watch(stage, () => {
  const tabs = allTabs[stage.value]
  if (tabs && tabs.length && !tabs.some((t) => t.name === activeTab.value)) {
    activeTab.value = tabs[0].name
  }
})

const cases = ref([])
const health = ref(null)
const currentCaseId = ref('CS-2026-001')
const scenario = ref('standard-demo')
const busy = ref(false)

// 登录授权：未登录只渲染登录页，不加载案件与模型能力
const authChecked = ref(false)
const authed = ref(false)
const authUser = ref('')

// r3 REQ-0038：工作空间状态（localStorage 持久化，刷新恢复选择）
const workspaceId = ref(getWorkspace())
const workspaceOptions = [
  { label: '业务工作台', value: 'business' },
  { label: '演示学习空间', value: 'presentation' },
]
// r3 REQ-0040 + R13/B3：三段教学进度（按真实对象计算，来自后端 guide 投影）
const guideState = ref({ mainNineSteps: false, caseContrast: false, playbookReuse: false, details: { 1: '未评估', 2: '未评估', 3: '未评估' } })
// r3 REQ-0041：演示空间执行方式与 real 可用性
const demoMode = ref('demo')
const realConfigured = ref(false)
// R13/B5（REQ-0039.4）：演示空间初始化状态（未装载显示空态，由用户明确装载）
const presSeeded = ref(true)

let pollTimer = null

// R4/A2：运行模式展示（.env AGENT_MODE），与演示场景正交
const modeText = computed(() => ({
  real: '真实 LLM · DeepSeek',
  demo: '剧本演示 · SDK 真实工具层',
  mock: '极简桩（冒烟）',
}[health.value?.mode] || health.value?.mode || '未知'))
const modeTagType = computed(() => ({
  real: 'success', demo: 'primary', mock: 'info',
}[health.value?.mode] || 'info'))

async function loadHealth() {
  try {
    health.value = await api.get('/api/health')
    if (health.value?.scenario) scenario.value = health.value.scenario
  } catch {
    health.value = null
  }
}

/** r3：加载工作空间状态（两空间数据/执行方式/real 可用性/教学进度投影） */
async function loadWorkspaceStatus() {
  try {
    const st = await api.get('/api/workspace')
    realConfigured.value = !!st.realConfigured
    demoMode.value = st.presentation?.executionMode || 'demo'
    // R13/B5：演示空间初始化状态（未装载显示空态）
    presSeeded.value = !!st.presentation?.seeded
    // R13/B3：三段教学进度来自后端真实对象投影（不做假完成）
    const g = st.presentation?.guide || {}
    guideState.value = {
      mainNineSteps: !!g.mainNineSteps?.done,
      caseContrast: !!g.caseContrast?.done,
      playbookReuse: !!g.playbookReuse?.done,
      details: {
        1: g.mainNineSteps?.detail || '未评估',
        2: g.caseContrast?.detail || '未评估',
        3: g.playbookReuse?.detail || '未评估',
      },
    }
  } catch {
    /* 后端不可用时保留旧状态 */
  }
}

/** r3 REQ-0039：切换工作空间——两侧非终态任务冲突时后端 409，回滚本地选择 */
async function onWorkspaceChange(target) {
  if (target === getWorkspace()) return
  const prev = getWorkspace()
  // R17/B6：记录旧空间案件，切换成功后目标空间同 ID 存在则保留选择，
  // 否则选目标空间首案；空空间保持空选择（视图显示空态）
  const prevCaseId = currentCaseId.value
  busy.value = true
  try {
    await api.post('/api/workspace/switch', { target })
    setWorkspace(target)
    ElMessage.success(target === 'presentation' ? '已进入演示学习空间（数据与业务完全隔离）' : '已回到业务工作台')
    // R17/B6：切换空间即切换观察上下文——先清空当前案件选择与列表，
    // 避免旧空间 state/versions/audit 缓存在新空间残留
    currentCaseId.value = ''
    cases.value = []
    await Promise.all([loadHealth(), loadCases(), loadWorkspaceStatus()])
    if (cases.value.length) {
      currentCaseId.value = (cases.value.some((c) => c.caseId === prevCaseId) ? prevCaseId : cases.value[0].caseId)
    } else {
      // 空间无案件：保持空选择，各视图显示空态（不再回落到 business 案件 ID）
      currentCaseId.value = ''
    }
  } catch (e) {
    workspaceId.value = prev
    setWorkspace(prev)
    ElMessage.error(`切换失败：${e.message}`)
  } finally {
    busy.value = false
  }
}

/** r3 REQ-0041：演示空间切换执行方式（仅 presentation 生效，冲突 409） */
async function switchDemoMode(mode) {
  if (busy.value || mode === demoMode.value) return
  busy.value = true
  try {
    await api.post('/api/demo/execution-mode', { mode })
    demoMode.value = mode
    ElMessage.success(mode === 'real' ? '演示空间已切换为真实 LLM 执行' : '演示空间已切换为剧本演示')
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    busy.value = false
  }
}

/** r3 REQ-0040 + R13/B3：教学步骤完成判定 + 明细 + 进度文案 */
function guideDone(step) {
  if (step === 1) return guideState.value.mainNineSteps
  if (step === 2) return guideState.value.caseContrast
  if (step === 3) return guideState.value.playbookReuse
  return false
}
function guideDetail(step) {
  return guideState.value.details?.[step] || '未评估'
}
const guideProgressText = computed(() => {
  const done = [1, 2, 3].filter(guideDone).length
  return `${done}/3${done === 3 ? ' · 已完成全部学习步骤' : ''}`
})

async function loadCases() {
  try {
    cases.value = await api.get('/api/cases')
  } catch {
    /* 后端不可用时保留旧数据 */
  }
}

function selectCase(id) {
  currentCaseId.value = id
}

function onSelectCaseEvent(e) {
  if (e.detail) selectCase(e.detail)
}

/** R4/B3：全局 go-tab 事件（detail: {tab, caseId?}）：切案件 + 切页签 */
function onGoTabEvent(e) {
  const { tab, caseId } = e.detail || {}
  if (caseId) selectCase(caseId)
  if (tab) goTab(tab)
}

/** G11：快捷入口直达指定页签（自动切换到对应阶段组） */
function goTab(tabName) {
  for (const [stageName, tabs] of Object.entries(allTabs)) {
    if (tabs.some((t) => t.name === tabName)) {
      stage.value = stageName
      activeTab.value = tabName
      return
    }
  }
}

/** G11：场景切换（全量重置，保留政策包；装载即初始化演示空间） */
async function switchScenario(target) {
  if (busy.value || (target === scenario.value && presSeeded.value)) return
  busy.value = true
  try {
    await api.post('/api/demo/reset', { scenario: target })
    ElMessage.success(`已切换到${target === 'case-story' ? '九步故事（V0 起点）' : '预载演示'}场景`)
    await Promise.all([loadHealth(), loadCases(), loadWorkspaceStatus()])
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    busy.value = false
  }
}

/** G11：单案重置（不触碰他案与政策包） */
async function resetCurrentCase() {
  if (busy.value) return
  busy.value = true
  try {
    await api.post('/api/demo/reset', { scenario: scenario.value, caseId: currentCaseId.value })
    ElMessage.success(`案件 ${currentCaseId.value} 已重置`)
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    busy.value = false
  }
}

/** G11：快捷操作——初始调查（一次点击只建一个任务） */
async function quickInvestigate(kind) {
  if (busy.value) return
  busy.value = true
  try {
    const r = await api.post('/api/tasks', {
      caseId: currentCaseId.value, kind, query: kind === 'initial' ? '初始调查' : '定向核实', trigger: 'quick',
    })
    ElMessage.success(`任务已创建：${r.taskId.slice(0, 10)}`)
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    busy.value = false
  }
}

function riskTagType(level) {
  return { high: 'danger', medium: 'warning', low: 'success' }[level] || 'info'
}
function riskText(level) {
  return { high: '高风险', medium: '中风险', low: '低风险', unknown: '未评估' }[level] || level
}
function stageText(stage) {
  return {
    intake: '受理',
    investigating: '调查中',
    awaiting_materials: '待补充材料',
    approved: '已批复',
    rejected: '已拒贷',
    post_loan: '贷后',
    watchlist: '关注名单',
    closed: '已关闭',
  }[stage] || stage
}
function taskStatusText(s) {
  return { queued: '排队中', running: '进行中', paused: '已暂停' }[s] || s
}
function amountText(v) {
  if (v >= 10000) return `${(v / 10000).toFixed(v % 10000 ? 1 : 0)} 万元`
  return `${v} 元`
}

function startApp() {
  loadHealth()
  loadCases()
  loadWorkspaceStatus()
  if (!pollTimer) {
    pollTimer = setInterval(() => {
      loadHealth()
      loadCases()
      loadWorkspaceStatus()
    }, 5000)
  }
}

function stopApp() {
  clearInterval(pollTimer)
  pollTimer = null
}

/** 启动时先确认登录态；未登录不发起任何业务/模型请求 */
async function bootAuth() {
  try {
    const me = await api.get('/api/auth/me')
    authUser.value = me?.username || ''
    authed.value = true
  } catch {
    authed.value = false
  } finally {
    authChecked.value = true
  }
  if (authed.value) startApp()
}

function onLoggedIn(me) {
  authUser.value = me?.username || ''
  authed.value = true
  authChecked.value = true
  startApp()
}

async function logout() {
  try {
    await api.post('/api/auth/logout')
  } catch {
    /* 会话已失效时忽略 */
  }
  stopApp()
  authed.value = false
  authUser.value = ''
  health.value = null
  cases.value = []
}

setUnauthorizedHandler(() => {
  if (authed.value) ElMessage.warning('登录已过期，请重新登录')
  stopApp()
  authed.value = false
  authUser.value = ''
  authChecked.value = true
})

onMounted(() => {
  window.addEventListener('select-case', onSelectCaseEvent)
  window.addEventListener('go-tab', onGoTabEvent)
  bootAuth()
})
onBeforeUnmount(() => {
  stopApp()
  window.removeEventListener('select-case', onSelectCaseEvent)
  window.removeEventListener('go-tab', onGoTabEvent)
})
</script>

<style scoped>
.auth-loading {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  color: #7a8899;
  font-size: 14px;
}
.app-shell {
  height: 100vh;
  display: flex;
  flex-direction: column;
}
.app-header {
  background: linear-gradient(90deg, #409eff, #79bbff);
  color: #fff;
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 0 20px;
  height: 56px;
  box-shadow: 0 2px 8px #409eff40;
  flex-shrink: 0;
}
.app-header .title {
  font-size: 18px;
  font-weight: 600;
  letter-spacing: 1px;
}
.app-header .subtitle {
  font-size: 12px;
  opacity: 0.9;
}
.app-header .spacer {
  flex: 1;
}
.auth-user {
  font-size: 12px;
  opacity: 0.95;
  white-space: nowrap;
}
.logout-btn.el-button {
  color: #fff;
  padding: 0 4px;
}
.logout-btn.el-button:hover {
  color: #1f2d3d;
  background: rgba(255, 255, 255, 0.65);
}
.workspace-switch {
  background: rgba(255, 255, 255, 0.25);
}
.workspace-switch :deep(.el-segmented__item) {
  color: #fff;
}
.workspace-switch :deep(.el-segmented__item.is-selected) {
  /* R54-UI-WORKSPACE-SELECTED-CONTRAST：滑块底色为 #409eff，选中文字
     不得使用同色；深色文字对蓝色滑块对比度 >= 4.5，保持可读。 */
  color: #1f2d3d;
  font-weight: 600;
}
.guide-step {
  border: 1px solid #e4e7ed;
  border-radius: 6px;
  padding: 8px 10px;
  margin-bottom: 8px;
}
.guide-step.done {
  border-color: #67c23a;
  background: #f0f9eb;
}
.guide-step.done .guide-title {
  color: #67c23a;
}
.guide-title {
  font-weight: 600;
  font-size: 13px;
  color: #303133;
  margin-bottom: 4px;
}
.app-body {
  flex: 1;
  min-height: 0;
}
.case-aside {
  border-right: 1px solid #e4e7ed;
  display: flex;
  flex-direction: column;
  background: #fafbfc;
}
.aside-head {
  font-size: 14px;
  font-weight: 600;
  color: #303133;
  padding: 12px 14px 6px;
}
.case-scroll {
  overflow-y: auto;
  padding: 4px 10px 12px;
}
.item-card {
  background: #fff;
  border: 1px solid #e4e7ed;
  border-radius: 8px;
  padding: 10px 12px;
  margin-bottom: 10px;
  font-size: 13px;
  line-height: 1.6;
  cursor: pointer;
}
.item-card:hover {
  border-color: #409eff;
}
.item-card.active {
  border-color: #409eff;
  background: #ecf5ff;
}
.item-card .muted {
  color: #909399;
  font-size: 12px;
}
.case-line1 {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.case-id {
  font-weight: 600;
  color: #303133;
}
.case-borrower {
  color: #303133;
}
.case-line2 {
  display: flex;
  align-items: center;
  justify-content: space-between;
  color: #606266;
  margin-top: 2px;
}
.case-task {
  margin-top: 4px;
  font-size: 12px;
  color: #409eff;
  display: flex;
  align-items: center;
  gap: 4px;
}
.side-card {
  background: #fff;
  border: 1px solid #e4e7ed;
  border-radius: 8px;
  padding: 10px 12px;
  margin-bottom: 10px;
  font-size: 13px;
}
.side-card-title {
  font-weight: 600;
  color: #303133;
  margin-bottom: 8px;
}
.mode-row {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 4px;
}
.mode-label {
  font-size: 12px;
  color: #606266;
}
.scene-sub {
  font-size: 12px;
  color: #606266;
  margin: 8px 0 6px;
}
.side-btn-row {
  display: flex;
  gap: 8px;
  margin-bottom: 8px;
  flex-wrap: wrap;
}
.side-hint {
  font-size: 12px;
  color: #909399;
}
.reset-btn {
  width: 100%;
}
.workbench-main {
  padding: 0;
  overflow: hidden;
}
.stage-workbench {
  height: 100%;
  display: flex;
  flex-direction: column;
}
.stage-nav {
  padding: 8px 12px 4px;
  background: #fff;
  border-bottom: 1px solid #e4e7ed;
  display: flex;
  justify-content: center;
  flex-shrink: 0;
}
.workbench-tabs {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}
.workbench-tabs :deep(.el-tabs) {
  height: 100%;
  display: flex;
  flex-direction: column;
}
.workbench-tabs :deep(.el-tabs__header) {
  margin: 0;
  padding: 0 12px;
}
.workbench-tabs :deep(.el-tabs__content) {
  flex: 1;
  min-height: 0;
  overflow: hidden;
}
.workbench-tabs :deep(.el-tab-pane) {
  height: 100%;
}
</style>
