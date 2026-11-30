<script setup>
// FEAT-20261017-10 R02/UX11：智能体页重写——"本次任务"区置顶（目标/状态徽章/事件时间线/
// 推理折叠/回答摘要/取消），能力目录降为折叠的静态装配信息；与右栏助手共享 agent store，
// 任务状态跨页一致。权限用前端 RBAC 镜像（禁用+小字解释），后端 403 仍为权威门禁；
// 模型徽章如实绑定 /api/agents 实际装配结果（assembled/model_mode），装配失败不冒充可用。
// FEAT-20261023-24（REQ-0036@r2 / CR §5.5）：恢复历史品牌布局——三区结构
// （任务与公开计划 / 真实事件时间线 / 产物与证据）、能力目录为可折叠分层拓扑、
// 历史任务以业务目标为主、ID 次级、乱码目标标"原记录异常"不改写原文；
// 本次真正发生的工具/步骤调用才高亮执行，静态目录不用徽章冒充运行证据。
// 业务数据流与状态机不变，仅新增纯展示辅助（乱码检测/执行高亮）。
import { computed, nextTick, onMounted, reactive, ref, watch } from 'vue'
import { api } from '../api'
import { fmtDateTime, renderMarkdownSafe } from '../lib/format.js'
import StateBox from '../components/StateBox.vue'
import { useAgentStore } from '../stores/agent'
import { useAuthStore } from '../stores/auth'

const agent = useAgentStore()
const auth = useAuthStore()

// ---- 静态装配信息（/api/agents + /api/skills）----
const agents = ref(null)
const skills = ref([])
const skillsError = ref('')
const pageState = ref('loading')
const errorText = ref('')

// ---- 权限（前端镜像，仅用于禁用与解释；以后端 RBAC 为准）----
const canRun = computed(() => auth.can('agent:run'))
const canCancel = computed(() => auth.can('agent:cancel'))

// ---- 模式一致性（实际装配结果）----
const MODEL_BADGE = { real_llm: '真实模型', mock_llm: '模拟模型' }
const assembledOK = computed(() => !!agents.value?.assembled && !!agents.value?.model_mode)

// ---- 本次任务 ----
const hasTask = computed(() => !!(agent.taskId || agent.lastObjective))
const STATUS_META = {
  running: { label: '运行中', cls: 'b-run' },
  waiting: { label: '等待人工答复', cls: 'b-wait' },
  error: { label: '失败', cls: 'b-err' },
  cancelled: { label: '已取消', cls: 'b-cancel' },
  done: { label: '已完成', cls: 'b-done' },
}
const statusMeta = computed(() => STATUS_META[agent.status] || { label: agent.streamStatus || '已结束', cls: 'b-cancel' })
const lastAnswer = computed(() => {
  for (let i = agent.messages.length - 1; i >= 0; i--) {
    if (agent.messages[i].role === 'assistant') return agent.messages[i].text
  }
  return ''
})
// store 实际推送的 kind：start/run/reasoning/wait/warn/step/tool/done/error/cancel
const KIND_ICON = { start: '🚀', run: '▶', reasoning: '🧠', wait: '⏸', warn: '⚠', step: '▸', tool: '🔧', done: '✔', error: '✕', cancel: '⊘' }

// 事件时间线：最新在底部，自动滚动
const timelineRef = ref(null)
function scrollTimeline() {
  if (timelineRef.value) timelineRef.value.scrollTop = timelineRef.value.scrollHeight
}
watch(() => agent.timeline.length, () => nextTick(scrollTimeline))

// ---- R03/F10：任务恢复——刷新/重进页面后从服务端拉最近任务，可恢复时间线 ----
const recentTasks = ref([])
const recentState = ref('idle')
const restoring = ref('')
const TASK_STATE_LABEL = { pending: '排队中', running: '运行中', waiting: '等待答复', succeeded: '已完成', failed: '失败', cancelled: '已取消' }

async function loadRecentTasks() {
  recentState.value = 'loading'
  try {
    const r = await api.get('/api/tasks?limit=10')
    recentTasks.value = r.items || []
    recentState.value = recentTasks.value.length ? 'ok' : 'empty'
  } catch (e) {
    recentTasks.value = []
    recentState.value = e?.status === 403 ? 'forbidden' : 'error'
  }
}

async function restoreTask(taskId) {
  restoring.value = taskId
  const ok = await agent.restoreTask(taskId)
  restoring.value = ''
  if (ok) nextTick(scrollTimeline)
}

// ---- FEAT-20261027-47（R32 §3.1）：waiting 任务答复入口 ----
// R33/HUMAN-WAIT-HANDSHAKE §3.2：交互主键契约统一——API 返回 interaction_id，
// 模板与处理函数都使用同一字段（itxId()）；缺主键不静默 return。
const answerDrafts = reactive({})
const itxStateLabel = { open: '待答', answered: '已答复', cancelled: '已取消', expired: '已失效' }

function itxId(itx) {
  return itx?.interaction_id || itx?.id || ''
}

async function submitAnswer(itx) {
  const id = itxId(itx)
  const draft = (answerDrafts[id] || '').trim()
  if (!id) {
    agent.errorText = '交互缺少主键（interaction_id），无法提交答复'
    return
  }
  if (!draft || agent.answering) return
  const ok = await agent.submitAnswer(id, draft)
  if (ok) answerDrafts[id] = ''
}

async function resumeAfterAnswer() {
  if (agent.running || agent.waiting) return
  await agent.resumeWaitingTask()
}

// Skill 中文用途标签：依据注册表中文 desc 含义的小型映射表（描述原文照实另列，不虚构能力）
const SKILL_CN = {
  'client-information-completeness': '客户资料完整性核查',
  'private-bank-suitability-check': '私行适当性校验',
  'portfolio-holdings-lookthrough': '持仓穿透分析',
  'capital-market-assumption-selection': '资本市场假设选取',
  'strategic-asset-allocation': '战略资产配置',
  'goal-attainment-simulation': '目标达成模拟',
  'alternative-asset-data-quality': '另类资产数据质量',
  'alternative-asset-valuation': '另类资产估值',
  'liquidity-cashflow-stress': '流动性现金流压力',
  'liquidity-alert-triage': '流动性告警分诊',
  'product-eligibility-mapping': '产品资格映射',
  'compliance-precheck': '合规预检',
  'evidence-pack-generation': '证据包生成',
  'investment-committee-memo': '投委会备忘录',
}

// ---- FEAT-20261023-24（REQ-0036@r2）：纯展示辅助，不改任何业务数据流 ----
// 1) 乱码检测：历史任务 objective 含替换字符/控制字符时仅标"原记录异常"，
//    原文照实展示，不自行改写历史目标
function looksGarbled(t) {
  if (!t) return false
  return /[\uFFFD\u0000-\u0008\u000E-\u001F]/.test(String(t))
}
// 2) 执行高亮：仅当任务运行中且时间线出现 tool/step 事件时提取最近一次调用名；
//    能力目录中名称匹配的卡片才高亮——静态目录只代表可用能力，
//    不用静态徽章冒充运行证据
const activeToolName = computed(() => {
  if (!agent.running) return ''
  for (let i = agent.timeline.length - 1; i >= 0; i--) {
    const t = agent.timeline[i]
    if (t.kind === 'tool' || t.kind === 'step') return String(t.label || '').replace(/^(工具|步骤)：/, '')
    if (t.kind === 'done' || t.kind === 'error' || t.kind === 'cancel') return ''
  }
  return ''
})
function nameMatches(active, name) {
  if (!active || !name) return false
  const a = String(active).toLowerCase()
  const n = String(name).toLowerCase()
  return a === n || a.includes(n) || n.includes(a)
}
function isSkillActive(s) {
  return !!activeToolName.value && nameMatches(activeToolName.value, s?.name)
}
function isSubActive(sa) {
  if (!activeToolName.value) return false
  return (
    nameMatches(activeToolName.value, sa?.name) ||
    nameMatches(activeToolName.value, sa?.id) ||
    (sa?.skills || []).some((n) => nameMatches(activeToolName.value, n))
  )
}

onMounted(async () => {
  nextTick(scrollTimeline) // 右栏助手先发起任务再进入本页时，时间线先滚到底部
  loadRecentTasks() // F10：最近任务清单（恢复入口）
  const [aRes, sRes] = await Promise.allSettled([api.get('/api/agents'), api.get('/api/skills')])
  if (aRes.status === 'rejected') {
    const e = aRes.reason
    pageState.value = e?.status === 403 ? 'forbidden' : 'error'
    errorText.value = e?.message || '智能体装配信息加载失败'
    return
  }
  if (!aRes.value) {
    pageState.value = 'error'
    errorText.value = '智能体装配信息响应为空'
    return
  }
  agents.value = aRes.value
  pageState.value = 'ok'
  if (sRes.status === 'fulfilled') {
    skills.value = sRes.value?.skills || []
  } else {
    skillsError.value = sRes.reason?.message || 'Skills 目录加载失败' // 不静默：在能力目录区呈现
  }
})
</script>

<template>
  <div class="pba-page">
    <!-- 页头（REQ-0036@r2：业务标题主；模型徽章如实绑定装配结果，不冒充可用） -->
    <header class="page-head">
      <div>
        <div class="pba-eyebrow">Agent Orchestration · 智能体调度</div>
        <h1 class="pba-h1">智能体</h1>
        <p class="pba-sub">
          发起并跟踪分析任务：查看公开计划、真实事件流与可引用的产物证据；能力目录为静态装配信息，执行以本次任务事件为准。
        </p>
      </div>
      <span
        v-if="agents"
        class="pba-chip"
        :class="agents.model_mode === 'real_llm' ? 'pba-chip-stable' : agents.model_mode === 'mock_llm' ? 'pba-chip-gold' : 'pba-chip-muted'"
      >
        {{ MODEL_BADGE[agents.model_mode] || agents.model_mode || '模式未知' }}
      </span>
    </header>

    <section v-if="pageState === 'loading'" class="pba-card"><StateBox state="loading" title="智能体装配" /></section>
    <section v-else-if="pageState === 'forbidden'" class="pba-card">
      <StateBox state="forbidden" detail="当前角色无权查看智能体装配（以后端 RBAC 为准）" />
    </section>
    <section v-else-if="pageState === 'error'" class="pba-card"><StateBox state="error" :detail="errorText" /></section>

    <template v-else>
      <!-- 三区（REQ-0036@r2）：任务与公开计划 / 真实事件时间线 / 产物与证据 -->
      <div class="zones">
        <!-- 区1：任务与公开计划 -->
        <section class="pba-card zone z-task">
          <h3 class="pba-h3">任务与公开计划</h3>

          <StateBox v-if="!assembledOK" state="partial" detail="模型装配未成功，任务不可用" />

          <template v-else>
            <div v-if="hasTask" class="task">
              <div class="task-meta">
                <div class="meta obj">
                  <span class="k">目标</span>
                  <span class="v">{{ agent.lastObjective || '—' }}</span>
                </div>
                <div class="meta">
                  <span class="k">任务 ID</span>
                  <span class="v mono">{{ agent.taskId || '—' }}</span>
                </div>
                <div class="meta">
                  <span class="k">状态</span>
                  <span class="v"><span class="badge" :class="statusMeta.cls">{{ statusMeta.label }}</span></span>
                </div>
                <div class="meta">
                  <span class="k">开始时间</span>
                  <span class="v">{{ fmtDateTime(agent.startedAt) }}</span>
                </div>
                <div v-if="agent.finishedAt" class="meta">
                  <span class="k">结束时间</span>
                  <span class="v">{{ fmtDateTime(agent.finishedAt) }}</span>
                </div>
              </div>

              <!-- FEAT-20261027-47（R32 §3.1）：waiting 任务答复入口——
                   final=false 语义投影：任务等待人工答复（非完成），
                   待答交互逐条呈现（问题/上下文/选项），受权答复后可续接 -->
              <div v-if="agent.waiting && agent.openInteractions.length" class="itx-list" data-testid="waiting-interactions">
                <h4 class="pba-h4">待答人工交互（{{ agent.openInteractions.length }}）</h4>
                <div v-for="itx in agent.openInteractions" :key="itxId(itx)" class="itx">
                  <div class="itx-q">
                    <span class="badge b-wait">{{ itxStateLabel[itx.state] || itx.state }}</span>
                    <b>{{ itx.question || '（未记录问题）' }}</b>
                  </div>
                  <p v-if="itx.context" class="itx-ctx dim">{{ itx.context }}</p>
                  <div v-if="itx.options?.length" class="itx-opts">
                    <code v-for="(o, i) in itx.options" :key="i">{{ o }}</code>
                  </div>
                  <div class="itx-ans">
                    <textarea
                      v-model="answerDrafts[itxId(itx)]"
                      rows="2"
                      placeholder="输入受权答复内容（analysis:run 权限主体提交；答复后任务回 pending 可续接）"
                      :disabled="agent.answering"
                    ></textarea>
                    <button
                      class="pba-btn pba-btn-primary"
                      :disabled="agent.answering || !(answerDrafts[itxId(itx)] || '').trim()"
                      @click="submitAnswer(itx)"
                    >
                      提交答复
                    </button>
                  </div>
                </div>
                <div class="itx-note dim small">
                  答复需 analysis:run 权限（管理员/专家）且任务对象已授权；任务保持 waiting 直至全部待答交互已答。
                </div>
              </div>

              <!-- 答复后任务回 pending：续接入口（新 run，事件含答复来源）
                   R33 §3.3：按权威任务状态推导 canResume（不再用展示文案当状态机） -->
              <div v-if="agent.canResume" class="itx-resume" data-testid="resume-entry">
                <button class="pba-btn" @click="resumeAfterAnswer()">续接运行 ↻</button>
                <span class="dim small">已答复待续接（任务 pending）；点击以新 run 续接（事件含答复来源）</span>
              </div>

              <div v-if="agent.running && agent.streamStatus" class="status">{{ agent.streamStatus }}</div>
              <div v-if="agent.errorText" class="err">{{ agent.errorText }}</div>

              <div v-if="agent.reasoning" class="reasoning">
                <!-- R05 §5：终态标签与助手面板同合同——结束后不再显示"思考中"假活动态 -->
                <button class="rg-toggle" @click="agent.showReasoning = !agent.showReasoning">{{ agent.running ? '🧠 AI 思考中' : '🧠 AI 思考过程' }} {{ agent.showReasoning ? '▾' : '▸' }}</button>
                <pre v-show="agent.showReasoning" class="rg-body">{{ agent.reasoning }}</pre>
              </div>

              <div v-if="agent.running" class="cancel-row">
                <button class="pba-btn pba-btn-danger" :disabled="!canCancel" @click="agent.cancel()">取消任务</button>
                <span v-if="!canCancel" class="dim small">当前角色无 agent:cancel 权限（管理员、评审员、专家可取消）</span>
              </div>
            </div>

            <StateBox v-else state="empty" detail="尚无任务；在下方输入目标发起，或使用右栏助手" />

            <!-- R03/F10：最近任务恢复——刷新不丢上下文（REQ-0036@r2：业务目标为主，ID 次级，乱码标原记录异常） -->
            <div v-if="!hasTask || !agent.running" class="recent" data-testid="recent-tasks">
              <h4 class="pba-h4">最近任务（服务端记录，点击恢复时间线）</h4>
              <StateBox v-if="recentState === 'loading'" state="loading" />
              <StateBox v-else-if="recentState === 'forbidden'" state="forbidden" detail="当前角色无任务读取权限" />
              <StateBox v-else-if="recentState === 'empty'" state="empty" detail="服务端无历史任务" />
              <div v-else-if="recentState === 'ok'" class="rt-list">
                <button v-for="t in recentTasks" :key="t.id" class="rt" :disabled="restoring === t.id || agent.running" @click="restoreTask(t.id)">
                  <span class="rt-main">
                    <span class="rt-obj" :title="t.objective">{{ t.objective || '（无目标记录）' }}</span>
                    <span v-if="looksGarbled(t.objective)" class="pba-chip pba-chip-warn">原记录异常</span>
                  </span>
                  <span class="rt-sub">
                    <span class="rt-id">ID {{ t.id }}</span>
                    <span class="rt-state">{{ TASK_STATE_LABEL[t.state] || t.state }}</span>
                    <span class="rt-ts">{{ fmtDateTime(t.created_at) }}</span>
                    <span class="rt-act">恢复时间线 ↩</span>
                  </span>
                </button>
              </div>
            </div>

            <div class="launch">
              <textarea
                v-model="agent.objective"
                rows="3"
                placeholder="输入任务目标（如：分析客户 A 的持仓集中度并提示风险）"
                :disabled="agent.running"
              ></textarea>
              <div class="launch-row">
                <button class="pba-btn pba-btn-primary" :disabled="agent.running || !canRun" @click="agent.run()">发起任务</button>
                <span v-if="!canRun" class="dim small">当前角色无 agent:run 权限（仅管理员、专家可发起）</span>
                <span v-else-if="agent.running" class="dim small">任务运行中，可等待完成或取消</span>
              </div>
            </div>
          </template>
        </section>

        <!-- 区2：真实事件时间线 -->
        <section class="pba-card zone z-events">
          <h3 class="pba-h3">真实事件时间线<span v-if="agent.timeline.length" class="count">（{{ agent.timeline.length }}）</span></h3>
          <div ref="timelineRef" class="timeline">
            <div v-if="!agent.timeline.length" class="dim">暂无事件</div>
            <div v-for="(t, i) in agent.timeline" :key="i" :class="['tl-item', t.kind]">
              <span class="tl-icon">{{ KIND_ICON[t.kind] || '·' }}</span>
              <span class="tl-ts">{{ fmtDateTime(t.ts) }}</span>
              <span class="tl-label">{{ t.label }}</span>
            </div>
          </div>
        </section>

        <!-- 区3：产物与证据 -->
        <section class="pba-card zone z-evidence">
          <h3 class="pba-h3">产物与证据</h3>
          <template v-if="lastAnswer">
            <!-- R16 §6.2：回答摘要走安全 Markdown 渲染（表格/标题/列表/粗体），
                 不再纯文本插值输出管道符；先全量转义，仅开放有限语法，内容仍来自模型输出 -->
            <div class="ans-body md" v-html="renderMarkdownSafe(lastAnswer)"></div>
            <details v-if="agent.messages.length" class="conv">
              <summary>完整对话（{{ agent.messages.length }} 条）</summary>
              <div v-for="(m, i) in agent.messages" :key="i" :class="['msg', m.role]">
                <b>{{ m.role === 'user' ? '用户' : '助手' }}：</b>{{ m.text }}
              </div>
            </details>
          </template>
          <StateBox v-else state="empty" detail="暂无产物；任务完成后，回答摘要将在此作为可引用结果展示" />
        </section>
      </div>

      <!-- 可用能力（静态装配目录，可折叠分层拓扑；本次真正发生的调用才高亮执行） -->
      <details class="pba-card catalog">
        <summary>
          可用能力（静态装配目录）
          <span v-if="activeToolName" class="pba-chip pba-chip-blue">本次执行：{{ activeToolName }}</span>
          <span class="dim">1 主 Agent · {{ (agents?.subagents || []).length }} 子 Agent · {{ skills.length }} Skills · 静态目录仅代表可用能力，执行以本次任务事件为准</span>
        </summary>

        <div class="cat-meta">
          <span>运行时：{{ agents?.runtime || '—' }}</span>
          <span>版本：{{ agents?.runtime_version || '—' }}</span>
          <span>装配：{{ agents?.assembled ? '已成功' : '未成功' }}</span>
          <span>模型模式：{{ agents?.model_mode || '—' }}</span>
        </div>

        <div class="topo">
          <div class="main-agent">
            <div class="ma-head">
              <b>{{ agents?.main_agent?.name || '—' }}</b>
              <span class="pba-chip pba-chip-gold">主 Agent</span>
            </div>
            <span class="dim">{{ agents?.main_agent?.role || agents?.main_agent?.description || '' }}</span>
          </div>
          <div class="topo-link" aria-hidden="true"></div>
          <div class="subs">
            <div v-for="sa in agents?.subagents || []" :key="sa.id || sa.name" :class="['sub-card', { active: isSubActive(sa) }]">
              <div class="sa-head">
                <b>{{ sa.id ? sa.id + ' ' : '' }}{{ sa.name }}</b>
                <span v-if="isSubActive(sa)" class="pba-chip pba-chip-stable">执行中</span>
              </div>
              <span class="dim">{{ sa.title || sa.description || '' }}</span>
              <span v-if="sa.skills && sa.skills.length" class="dim tiny">Skills：{{ sa.skills.map((n) => SKILL_CN[n] || n).join('、') }}</span>
            </div>
          </div>
        </div>

        <h4 class="pba-h4">Skills（{{ skills.length }}）</h4>
        <StateBox v-if="skillsError" state="error" :detail="skillsError" />
        <StateBox v-else-if="!skills.length" state="empty" detail="Skills 目录未注册或未返回" />
        <div v-else class="skills">
          <div v-for="s in skills" :key="s.name" :class="['skill', { active: isSkillActive(s) }]">
            <b>{{ SKILL_CN[s.name] || s.title || s.name }}{{ s.skill_md_present === false ? ' ⚠' : '' }}</b>
            <code>{{ s.name }}</code>
            <span class="dim">{{ s.desc || s.description || '' }}</span>
            <span v-if="s.agent" class="dim tiny">归属：{{ s.agent }}</span>
          </div>
        </div>
      </details>
    </template>
  </div>
</template>

<style scoped>
/* FEAT-20261023-24（REQ-0031@r2 / REQ-0036@r2）：品牌 Token 对齐，语义不变 */
.page-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 14px; flex-wrap: wrap; }

/* 三区布局：任务+时间线左右主次，产物横向占满 */
.zones {
  display: grid;
  grid-template-columns: minmax(0, 7fr) minmax(0, 5fr);
  grid-template-areas: 'task events' 'evidence evidence';
  gap: var(--pba-card-gap);
  align-items: start;
}
.z-task { grid-area: task; }
.z-events { grid-area: events; }
.z-evidence { grid-area: evidence; }
@media (max-width: 1100px) {
  .zones { grid-template-columns: minmax(0, 1fr); grid-template-areas: 'task' 'events' 'evidence'; }
}

.dim { color: var(--pba-muted); font-size: 12px; }
.small { font-size: 11px; }
.tiny { font-size: 11px; }
.mono { font-family: var(--pba-font-mono); }
.count { color: var(--pba-muted); font-weight: 400; font-size: 12px; }

/* 状态徽章（STATUS_META cls 原值保留，样式品牌化） */
.badge { font-size: 11px; padding: 2px 9px; border-radius: 10px; background: #EEF1EE; color: var(--pba-muted); border: 1px solid #D6DDD8; font-weight: 700; white-space: nowrap; }
.badge.b-run { background: var(--pba-blue-soft); color: var(--pba-blue); border-color: #C4DAE3; }
.badge.b-wait { background: var(--pba-gold-soft, #FBF3E0); color: var(--pba-gold, #9A6B00); border-color: #E8D5A8; }

/* FEAT-20261027-47：待答人工交互答复入口 */
.itx-list { margin-top: 12px; display: flex; flex-direction: column; gap: 10px; }
.itx { border: 1px solid #E8D5A8; border-radius: 8px; padding: 10px 12px; background: #FFFDF6; display: flex; flex-direction: column; gap: 6px; }
.itx-q { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.itx-ctx { margin: 0; font-size: 12px; }
.itx-opts { display: flex; flex-wrap: wrap; gap: 6px; }
.itx-opts code { font-size: 11px; padding: 2px 6px; background: #F4EAD2; border-radius: 4px; }
.itx-ans { display: flex; gap: 8px; align-items: flex-start; margin-top: 4px; }
.itx-ans textarea { flex: 1; font-size: 12px; }
.itx-ans .pba-btn { flex-shrink: 0; }
.itx-note { margin-top: 2px; }
.itx-resume { margin-top: 12px; display: flex; align-items: center; gap: 10px; }
.badge.b-err { background: var(--pba-red-soft); color: var(--pba-red); border-color: #E2C1BC; }
.badge.b-done { background: var(--pba-emerald-soft); color: var(--pba-emerald); border-color: #BFE0D3; }
.badge.b-cancel { background: #EEF1EE; color: var(--pba-muted); border-color: #D6DDD8; }

/* 区1：任务与公开计划 */
.task { display: flex; flex-direction: column; gap: 10px; }
.task-meta {
  display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px 14px;
  padding: 12px 14px; border: 1px solid var(--pba-line); border-radius: var(--pba-radius-sm); background: #FAFBF9;
}
.meta { display: flex; flex-direction: column; gap: 2px; min-width: 0; }
.meta.obj { grid-column: 1 / -1; }
.meta .k { font-size: 11px; color: var(--pba-muted); }
.meta .v { font-size: 13px; color: var(--pba-ink); word-break: break-all; }
.status { font-size: 12px; color: var(--pba-blue); font-weight: 600; }
.err { font-size: 12px; color: var(--pba-red); }

.reasoning { border: 1px dashed #BFD8CE; border-radius: var(--pba-radius-sm); padding: 6px 12px; background: #F8FBF9; }
.rg-toggle { background: none; border: none; color: var(--pba-emerald); font-size: 12px; font-weight: 700; cursor: pointer; padding: 2px 0; }
.rg-body { margin: 6px 0 2px; font-size: 12px; color: var(--pba-muted); white-space: pre-wrap; max-height: 220px; overflow-y: auto; }

.cancel-row { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }

/* R03/F10：最近任务恢复（REQ-0036@r2：业务目标为主，ID 次级） */
.recent { border-top: 1px dashed var(--pba-line); padding-top: 12px; margin-top: 4px; display: flex; flex-direction: column; gap: 8px; }
.rt-list { display: flex; flex-direction: column; gap: 8px; max-height: 260px; overflow-y: auto; }
.rt { display: flex; flex-direction: column; gap: 5px; text-align: left; padding: 10px 12px; border: 1px solid var(--pba-line); border-radius: var(--pba-radius-sm); background: var(--pba-panel); cursor: pointer; }
.rt:hover:not(:disabled) { border-color: var(--pba-emerald); box-shadow: var(--pba-shadow-sm); }
.rt:disabled { opacity: 0.5; cursor: not-allowed; }
.rt-main { display: flex; align-items: center; gap: 8px; min-width: 0; }
.rt-obj { font-size: 13px; font-weight: 700; color: var(--pba-ink); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; flex: 1; min-width: 0; }
.rt-sub { display: flex; gap: 12px; flex-wrap: wrap; font-size: 11px; color: var(--pba-muted); }
.rt-id { font-family: var(--pba-font-mono); }
.rt-act { color: var(--pba-emerald); font-weight: 700; margin-left: auto; }

.launch { margin-top: 12px; border-top: 1px dashed var(--pba-line); padding-top: 12px; display: flex; flex-direction: column; gap: 8px; }
.launch textarea {
  width: 100%; box-sizing: border-box; resize: vertical; font-size: 13px; padding: 9px 11px;
  border: 1px solid var(--pba-line); border-radius: 8px; font-family: inherit;
  background: var(--pba-panel); color: var(--pba-ink);
}
.launch-row { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }

/* 区2：真实事件时间线 */
.timeline {
  max-height: 380px; overflow-y: auto; border: 1px solid var(--pba-line); border-radius: var(--pba-radius-sm);
  padding: 10px 12px; display: flex; flex-direction: column; gap: 5px; background: #FAFBF9;
}
.tl-item { display: flex; gap: 8px; font-size: 12px; align-items: baseline; min-width: 0; }
.tl-icon { flex: none; }
.tl-ts { flex: none; color: var(--pba-muted); font-size: 11px; font-family: var(--pba-font-mono); }
.tl-label { color: var(--pba-ink); word-break: break-word; }
.tl-item.error .tl-label, .tl-item.error .tl-icon { color: var(--pba-red); }
.tl-item.warn .tl-label, .tl-item.warn .tl-icon { color: var(--pba-orange); }
.tl-item.done .tl-label, .tl-item.done .tl-icon { color: var(--pba-emerald); }

/* 区3：产物与证据 */
.ans-body {
  font-size: 13px; color: var(--pba-ink); background: #FAFBF9;
  border: 1px solid var(--pba-line); border-radius: var(--pba-radius-sm);
  padding: 12px 14px; white-space: pre-wrap; word-break: break-word;
}
/* R16 §6.2：Markdown 表格渲染样式（安全渲染只输出自有标签） */
.ans-body.md { white-space: normal; }
.ans-body.md :deep(p) { margin: 4px 0; }
.ans-body.md :deep(.md-h) { font-weight: 700; color: var(--pba-ink); margin: 8px 0 3px; }
.ans-body.md :deep(.md-ul) { margin: 3px 0; padding-left: 18px; }
.ans-body.md :deep(.md-code) { background: #EEF1EE; border: 1px solid var(--pba-line); border-radius: 6px; padding: 6px 8px; overflow-x: auto; font-size: 12px; white-space: pre; }
.ans-body.md :deep(code) { background: #EEF1EE; border-radius: 3px; padding: 0 4px; font-size: 12px; }
.ans-body.md :deep(table.md-table) { border-collapse: collapse; margin: 8px 0; font-size: 12px; background: var(--pba-panel); }
.ans-body.md :deep(table.md-table th) { border: 1px solid var(--pba-line); background: var(--pba-emerald-soft); color: var(--pba-ink); padding: 5px 9px; text-align: left; }
.ans-body.md :deep(table.md-table td) { border: 1px solid var(--pba-line); padding: 5px 9px; }
.conv { margin-top: 8px; font-size: 12px; }
.conv summary { cursor: pointer; color: var(--pba-emerald); font-weight: 700; }
.conv .msg { margin-top: 6px; padding: 7px 10px; border-radius: 8px; background: #F4F6F2; white-space: pre-wrap; word-break: break-word; }
.conv .msg.user { background: var(--pba-blue-soft); }

/* 能力目录（可折叠分层拓扑，本次执行才高亮） */
.catalog summary { cursor: pointer; font-size: 14px; font-weight: 700; color: var(--pba-ink); display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.catalog summary .dim { font-weight: 400; }
.cat-meta { display: flex; flex-wrap: wrap; gap: 6px 18px; margin: 12px 0 0; font-size: 12px; color: var(--pba-muted); }
.topo { margin-top: 14px; display: flex; flex-direction: column; }
.main-agent {
  border: 0; border-radius: var(--pba-radius-sm); padding: 12px 14px; display: flex; flex-direction: column; gap: 5px;
  background: linear-gradient(135deg, var(--pba-navy-2), #16463D); color: #F5FAF8;
  box-shadow: var(--pba-shadow-sm);
}
.main-agent b { font-size: 14px; }
.main-agent .dim { color: #B9CCC4; }
.ma-head { display: flex; align-items: center; gap: 10px; justify-content: space-between; flex-wrap: wrap; }
.topo-link { width: 2px; height: 18px; background: #B9CFC6; margin: 0 auto; }
.subs { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 10px; }
.sub-card { border: 1px solid var(--pba-line); border-radius: var(--pba-radius-sm); padding: 10px 12px; display: flex; flex-direction: column; gap: 4px; font-size: 12px; min-width: 0; background: var(--pba-panel); }
.sub-card b { color: var(--pba-ink); word-break: break-all; }
.sub-card.active { border-color: var(--pba-emerald); background: var(--pba-emerald-soft); box-shadow: var(--pba-shadow-sm); }
.sa-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.skills { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; }
.skill { border: 1px dashed #C7D6CF; border-radius: var(--pba-radius-sm); padding: 9px 11px; display: flex; flex-direction: column; gap: 3px; font-size: 12px; min-width: 0; align-items: flex-start; background: #FBFCFA; }
.skill b { color: var(--pba-emerald); }
.skill.active { border: 1px solid var(--pba-emerald); background: var(--pba-emerald-soft); }
code { background: #EEF1EE; padding: 1px 5px; border-radius: 3px; font-size: 11px; word-break: break-all; font-family: var(--pba-font-mono); }

@media (max-width: 1000px) { .subs { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 760px) { .subs { grid-template-columns: 1fr; } .skills { grid-template-columns: 1fr; } }
</style>
