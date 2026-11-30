<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { useSession } from '@/stores/session'
import { useCustomer } from '@/stores/customer'
import CustomerList from '@/components/CustomerList.vue'
import AgentView from '@/views/AgentView.vue'
import EventsView from '@/views/EventsView.vue'
import CustomerDetailView from '@/views/CustomerDetailView.vue'
import ActionsView from '@/views/ActionsView.vue'
import GovernanceView from '@/views/GovernanceView.vue'
import CustomersView from '@/views/CustomersView.vue'

const session = useSession()
const customer = useCustomer()
const router = useRouter()

const activeTab = ref('agent')

// 角色可见 Tab（对齐原版权限裁剪：view_profile / action_manage / view_sensitive / audit_view）
const can = computed(() => {
  const roles = session.roles
  const has = (r: string) => roles.includes(r)
  return {
    viewProfile: has('rm') || has('lead') || has('auditor') || has('admin'),
    actionManage: has('rm') || has('lead') || has('admin'),
    // lead 是治理角色（后端 /api/rules、/api/v2/tags 接受 lead 审批），
    // 治理中心入口必须对 lead 可见，团队长才能走页面完成审批/分派/治理流程
    auditView: has('auditor') || has('admin') || has('lead')
  }
})

const roleLabel = computed(() => {
  const r = session.roles[0] ?? ''
  const map: Record<string, string> = {
    admin: '系统管理员',
    auditor: '合规审计员',
    lead: '团队负责人',
    rm: '客户经理'
  }
  return map[r] ?? r
})

const llm = computed(() => {
  // 健康文案区分"连接待验证"与"近期无调用"，
  // 带上次成功时间；行动 assist 是规则模板不产生模型采样，文案不再引用"话术"。
  const h = session.status?.llm_health
  const s = h?.state ?? ''
  const hm = (iso: string | null | undefined) =>
    iso ? new Date(iso).toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' }) : ''
  const model = h?.model ?? ''
  if (s === 'healthy') {
    const at = hm(h?.last_success_at)
    return { type: 'success' as const, text: `LLM 在线 · ${model}${at ? ` · 最近成功 ${at}` : ''}` }
  }
  if (s === 'not_configured') return { type: 'info' as const, text: 'LLM 未配置 · 本地模拟' }
  if (s === 'unsampled') {
    // unsampled 仅表示最近 1 小时无样本；上次成功不限窗口，可区分"从未连上"与"只是没调用"
    return h?.last_success_at
      ? { type: 'success' as const, text: `LLM 正常 · 最近 1 小时无新调用，上次成功 ${hm(h.last_success_at)}` }
      : { type: 'info' as const, text: `LLM 已配置 · 连接待验证（${model}，发起一次查询后自动更新）` }
  }
  if (s === 'degraded') {
    return { type: 'warning' as const, text: `LLM 降级 · 近 1 小时失败 ${h?.samples_last_1h.failed ?? 0} 次` }
  }
  if (s === 'degraded_partial') {
    return { type: 'warning' as const, text: `LLM 部分降级 · 近 1 小时失败 ${h?.samples_last_1h.failed ?? 0} 次` }
  }
  return { type: 'info' as const, text: `LLM 状态：${s || '未知'}` }
})

onMounted(async () => {
  if (!session.status) {
    try {
      await session.loadStatus()
    } catch {
      session.logout()
      router.push({ name: 'login' })
    }
  }
})

// 左侧选客户 → 自动切到 360 视图（对齐原版交互）
watch(
  () => customer.selectedId,
  (id) => {
    if (id && (activeTab.value === 'agent' || activeTab.value === 'events')) activeTab.value = 'c360'
  }
)

function logout() {
  session.logout()
  router.push({ name: 'login' })
}

// 工作台名单点击客户 → 选中并切 360 Tab（主框架内闭环）
function onOpenC360() {
  activeTab.value = 'c360'
}
</script>

<template>
  <el-container class="layout">
    <el-header class="topbar" height="56px">
      <div class="topbar-left">
        <span class="topbar-logo">🏦</span>
        <b class="topbar-title">事件驱动的客户画像智能体平台</b>
        <el-tag size="small" effect="plain" type="success">DeepAgent</el-tag>
        <el-tag size="small" effect="plain" type="warning">AG-UI 协议</el-tag>
        <el-tag size="small" effect="plain" type="danger">事件驱动</el-tag>
      </div>
      <div class="topbar-right">
        <el-tag v-if="session.actor" size="small">{{ session.actor }} · {{ roleLabel }}</el-tag>
        <el-tag
          v-if="session.status"
          size="small"
          type="info"
          effect="plain"
          :title="`记忆 ${session.status.memory.mode}${session.status.memory.degraded ? '（降级）' : ''} · ${session.status.sdk.agent_mode}`"
        >
          v{{ session.status.app.version }} · schema{{ session.status.app.schema }} · D{{ session.status.app.derivation }}
        </el-tag>
        <el-tag v-if="session.status" size="small" :type="llm.type">{{ llm.text }}</el-tag>
        <el-button size="small" text @click="logout">退出</el-button>
      </div>
    </el-header>

    <el-container class="body-wrap">
      <el-aside width="280px" class="aside">
        <CustomerList />
      </el-aside>
      <el-main class="main-area">
        <el-tabs v-model="activeTab" class="ws-tabs">
          <el-tab-pane v-if="can.viewProfile" label="🤖 智能体工作台" name="agent" lazy>
            <div class="ws-page no-page-scroll"><AgentView /></div>
          </el-tab-pane>
          <!-- 工作台名单（客户检索/受控圈选/标签统计）主页面可达 -->
          <el-tab-pane v-if="can.viewProfile" label="📋 工作台名单" name="prospects" lazy>
            <div class="ws-page"><CustomersView @open-c360="onOpenC360" /></div>
          </el-tab-pane>
          <el-tab-pane v-if="can.actionManage" label="⚡ 事件驱动接入" name="events" lazy>
            <div class="ws-page"><EventsView /></div>
          </el-tab-pane>
          <el-tab-pane v-if="can.viewProfile" label="👤 客户 360° 视图" name="c360" lazy>
            <div class="ws-page"><CustomerDetailView /></div>
          </el-tab-pane>
          <el-tab-pane v-if="can.actionManage" label="🎯 行动中心" name="actions" lazy>
            <div class="ws-page"><ActionsView /></div>
          </el-tab-pane>
          <el-tab-pane v-if="can.auditView" label="🛡️ 治理中心" name="gov" lazy>
            <div class="ws-page"><GovernanceView /></div>
          </el-tab-pane>
        </el-tabs>
      </el-main>
    </el-container>
  </el-container>
</template>
