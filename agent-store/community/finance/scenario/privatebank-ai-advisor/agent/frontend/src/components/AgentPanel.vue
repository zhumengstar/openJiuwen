<script setup>
// FEAT-05：主Agent助手面板（REQ-0031 右侧）；流式渲染 AG-UI 事件
// FEAT-20261017-10 R02：UX01 显式导入 StateBox；任务状态迁入 agent store（与智能体页同源）；
// UX10 徽章显示真实 model_mode（/api/health），不再硬编码 mock_llm。
// G13/G14 语义在 store 中保持：人工等待提示、取消服务端传播、迟到结果不覆写终态。
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { api } from '../api'
import { useAgentStore } from '../stores/agent'
import { useAuthStore } from '../stores/auth'
import { renderMarkdownSafe } from '../lib/format.js'
import StateBox from './StateBox.vue'

const agent = useAgentStore()
const auth = useAuthStore()
const boxRef = ref(null)
const modelMode = ref('') // 真实模式（/api/health → version.model_mode）
const MODEL_BADGE = { real_llm: '真实模型', mock_llm: '模拟模型' }
// R05 §5：右栏与智能体主页面同一权限合同（agent:run），不再"主页面禁用而右栏可点"
const canRun = computed(() => auth.can('agent:run'))

onMounted(async () => {
  try {
    const h = await api.get('/api/health')
    modelMode.value = h?.version?.model_mode || ''
  } catch {
    modelMode.value = '' // 显示 '—'，不猜测
  }
})

watch(
  () => agent.messages.length + agent.reasoning.length + agent.streamStatus + agent.errorText,
  () => nextTick(() => { if (boxRef.value) boxRef.value.scrollTop = boxRef.value.scrollHeight }),
)

// R05 §5：终态标签——运行中显示"思考中"，结束后切换为"思考过程"（不留"AI 思考中"假活动态）
const reasoningTitle = computed(() => (agent.running ? '🧠 AI 思考中' : '🧠 AI 思考过程'))
</script>

<template>
  <aside class="assistant">
    <header>
      <b>主Agent助手</b>
      <span class="badge" :class="{ real: modelMode === 'real_llm', mock: modelMode === 'mock_llm' }">
        {{ MODEL_BADGE[modelMode] || modelMode || '模式未知' }}
      </span>
    </header>
    <div ref="boxRef" class="msgbox">
      <StateBox v-if="!agent.messages.length" state="empty" detail="输入目标启动主Agent任务；也可在“智能体”页查看任务时间线" />
      <div v-for="(m, i) in agent.messages" :key="i" :class="['msg', m.role]" v-html="renderMarkdownSafe(m.text)"></div>
      <div v-if="agent.reasoning" class="reasoning">
        <button class="rg-toggle" @click="agent.showReasoning = !agent.showReasoning">{{ reasoningTitle }} {{ agent.showReasoning ? '▾' : '▸' }}</button>
        <pre v-show="agent.showReasoning" class="rg-body">{{ agent.reasoning }}<span class="cursor">▌</span></pre>
      </div>
      <div v-if="agent.errorText" class="err">{{ agent.errorText }}</div>
    </div>
    <div v-if="agent.running" class="status">{{ agent.streamStatus || '…' }}</div>
    <div class="inputrow">
      <textarea v-model="agent.objective" rows="2" placeholder="目标（如：分析客户A的持仓集中度）" :disabled="agent.running" @keydown.enter.exact.prevent="agent.run"></textarea>
      <button v-if="!agent.running" class="primary" :disabled="!canRun" :title="canRun ? '' : '运行需 admin/expert 角色'" @click="agent.run">运行</button>
      <button v-else class="danger" @click="agent.cancel">取消</button>
      <span v-if="!canRun" class="deny">⛔ 运行需 admin/expert 角色</span>
    </div>
  </aside>
</template>

<style scoped>
/* FEAT-20261023-24（REQ-0031@r2）：助手面板品牌化——深绿头部+暖白消息区；语义（流式/推理折叠/权限）不变 */
.assistant { display: flex; flex-direction: column; border: 1px solid var(--pba-line, #DFE5E1); border-radius: var(--pba-radius-sm, 10px); background: var(--pba-panel, #fff); height: 100%; min-height: 320px; overflow: hidden; }
header {
  display: flex; justify-content: space-between; align-items: center; padding: 10px 12px;
  border-bottom: 1px solid var(--pba-line, #DFE5E1);
  background: linear-gradient(140deg, var(--pba-navy-2, #183D36), #16463D);
  color: #F5FAF8;
}
header b { font-family: var(--pba-font-title, serif); font-size: 14px; letter-spacing: 1px; }
.badge { font-size: 11px; padding: 2px 8px; border-radius: 10px; background: rgba(255,255,255,.1); color: #D7E9E3; border: 1px solid rgba(255,255,255,.15); }
.badge.mock { background: var(--pba-gold-soft, #F7EFD9); color: #8A6D2A; border-color: var(--pba-gold, #C79A45); }
.badge.real { background: var(--pba-emerald-soft, #E5F4EE); color: var(--pba-emerald, #0E755F); border-color: #9FC7BA; }
.msgbox { flex: 1; overflow-y: auto; padding: 10px 12px; display: flex; flex-direction: column; gap: 8px; }
.msg { padding: 8px 10px; border-radius: 9px; font-size: 13px; white-space: pre-wrap; }
.msg.user { background: var(--pba-emerald-soft, #E5F4EE); align-self: flex-end; max-width: 88%; }
.msg.assistant { background: #F5F8F6; border: 1px solid var(--pba-line, #DFE5E1); align-self: flex-start; max-width: 95%; }
.reasoning { border: 1px dashed #9FC7BA; border-radius: 9px; padding: 6px 8px; }
.rg-toggle { background: none; border: none; color: var(--pba-emerald, #0E755F); font-size: 12px; cursor: pointer; padding: 2px 0; }
.rg-body { margin: 4px 0 0; font-size: 12px; color: var(--pba-muted, #68736F); white-space: pre-wrap; max-height: 160px; overflow-y: auto; }
.cursor { animation: blink 1s step-end infinite; color: var(--pba-emerald, #0E755F); }
@keyframes blink { 50% { opacity: 0; } }
.err { color: var(--pba-red, #B84E43); font-size: 12px; }
.status { padding: 4px 12px; font-size: 12px; color: var(--pba-emerald, #0E755F); }
.deny { font-size: 11px; color: var(--pba-red, #B84E43); align-self: center; }
.msg :deep(p) { margin: 0; }
.msg :deep(.md-h) { font-weight: 600; color: var(--pba-ink, #15221F); margin: 2px 0; }
.msg :deep(.md-ul) { margin: 2px 0; padding-left: 18px; }
.msg :deep(.md-code) { background: #F2F5F3; border: 1px solid var(--pba-line, #DFE5E1); border-radius: 4px; padding: 6px 8px; overflow-x: auto; font-size: 12px; }
.msg :deep(code) { background: #F2F5F3; border-radius: 3px; padding: 0 4px; font-size: 12px; }
/* R16 §6.2：助手消息 Markdown 表格样式 */
.msg :deep(table.md-table) { border-collapse: collapse; margin: 4px 0; font-size: 12px; background: #fff; }
.msg :deep(table.md-table th) { border: 1px solid var(--pba-line, #DFE5E1); background: var(--pba-emerald-soft, #E5F4EE); padding: 3px 6px; text-align: left; }
.msg :deep(table.md-table td) { border: 1px solid var(--pba-line, #DFE5E1); padding: 3px 6px; }
.inputrow { display: flex; gap: 8px; padding: 10px; border-top: 1px solid var(--pba-line, #DFE5E1); background: #FAFBF9; }
textarea { flex: 1; resize: none; font-size: 13px; padding: 6px 8px; border: 1px solid var(--pba-line, #DFE5E1); border-radius: 7px; }
button { padding: 6px 14px; border-radius: 7px; border: 1px solid #CAD3CF; background: var(--pba-panel, #fff); cursor: pointer; }
button.primary { background: var(--pba-emerald, #0E755F); color: #fff; border-color: var(--pba-emerald, #0E755F); }
button.danger { background: var(--pba-panel, #fff); color: var(--pba-red, #B84E43); border-color: #E2C1BC; }
</style>
