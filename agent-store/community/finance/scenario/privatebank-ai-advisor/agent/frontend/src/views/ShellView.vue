<script setup>
// FEAT-05：全局工作台外壳（REQ-0031）：顶部状态条 + 左侧导航 + 右侧 Agent 助手
// FEAT-20261017-10 R02：UX01 显式导入 StateBox/AgentPanel；UX02 右栏可收起、窄屏抽屉、minmax 防溢出；UX03 顶栏客户上下文选择器
// FEAT-20261023-24（REQ-0031@r2 / CR-PBA-UI-20261023-01）：恢复深墨绿品牌导航与暖白主区；
// 顶栏以页面/客户/信息截止为主位，数据/模型模式保留短标签，版本/Schema/构建时间折叠为"运行信息"详情；
// 中窄容器（约673px侧栏）导航收为图标轨、顶栏分行，不互相重叠。业务逻辑（健康检查/注销/代际）不变。
import { onMounted, ref, watch, computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAuthStore } from '../stores/auth'
import { useWorkspaceStore } from '../stores/workspace'
import { useAgentStore } from '../stores/agent'
import { api } from '../api'
import StateBox from '../components/StateBox.vue'
import AgentPanel from '../components/AgentPanel.vue'

const auth = useAuthStore()
const ws = useWorkspaceStore()
const agentStore = useAgentStore()
const route = useRoute()
const router = useRouter()
const health = ref(null)
const healthState = ref('loading')
// R05 §5：空助手默认收起（不占约 1/4 屏）；运行中或有历史消息时自动展开
const rightOpen = ref(false)
const BUILD_VERSION = typeof __BUILD_VERSION__ !== 'undefined' ? __BUILD_VERSION__ : 'dev'

// 导航图标：统一线宽内联 SVG（REQ-0031@r2：同一套图标，去掉不一致文字字符图标）
const NAV = [
  { path: '/overview', label: '总览', icon: 'M3 4h8v6H3zM13 4h8v10h-8zM3 12h8v8H3zM13 16h8v4h-8z' },
  { path: '/allocation', label: '战略配置', icon: 'M12 3v18M5 21h14M7 14l3 3 5-8' },
  { path: '/alternatives', label: '另类估值', icon: 'M12 3l8 14H4zM12 10v4' },
  { path: '/liquidity', label: '流动性', icon: 'M12 3c-3 5-6 8-6 12a6 6 0 0012 0c0-4-3-7-6-12z' },
  { path: '/reviews', label: '业务复核', icon: 'M4 20h4L20 8l-4-4L4 16v4zM13 7l4 4' },
  { path: '/agents', label: '智能体', icon: 'M12 3a4 4 0 014 4v1a4 4 0 010 8v1a4 4 0 01-8 0v-1a4 4 0 010-8V7a4 4 0 014-4z' },
  { path: '/evaluation', label: '评测治理', icon: 'M9 12l2 2 4-5M4 5h16v14H4z' },
  { path: '/reports', label: '报告与发布', icon: 'M6 3h9l4 4v14H6zM15 3v4h4M9 12h6M9 16h6' },
]

const MODEL_BADGE = { real_llm: '真实模型', mock_llm: '模拟模型' }
// FEAT-37（R26 §4.4c）：模型与业务数据语义分列——徽章主层同时标注"模型"与
// "业务数据"两层：模型=推理引擎身份；业务数据=当前演示库口径（合成参考数据），
// 避免"真实模型"被理解为生产业务可用
const DATA_BADGE = { reference: '业务数据：合成', mock: '业务数据：模拟', real: '业务数据：真实' }
const routeLabel = computed(() => NAV.find((n) => n.path === route.path)?.label || '')

onMounted(async () => {
  ws.loadClients() // UX03：顶栏客户选择器数据（失败不阻塞外壳）
  try {
    health.value = await api.get('/api/health')
    healthState.value = health.value?.liveness?.ok && health.value?.readiness?.ok ? 'ok' : 'partial'
  } catch (e) {
    healthState.value = e.status === 401 ? 'forbidden' : 'unavailable'
  }
})

watch(
  () => agentStore.running + (agentStore.messages.length > 0 ? 1 : 0),
  (v) => { if (v > 0) rightOpen.value = true },
)

const logoutWarn = ref('')

async function logout() {
  // FEAT-20261020-11（R03/F01）：注销必须清跨客户缓存与会话态，
  // 否则下个账户登录继承上一账户的客户清单/当前客户/任务流。
  // FEAT-20261020-12（R05/F01）：先 reset（中止在途流+代际递增），
  // 再撤销服务端 token，最后跳登录页。
  // R06 §4.6：服务端撤销失败不吞——如实提示"本地已退出但服务端撤销未确认"，
  // 不让用户误以为 token 已在服务端失效。
  ws.reset()
  agentStore.reset()
  logoutWarn.value = ''
  const revoked = await auth.logout()
  if (!revoked) {
    logoutWarn.value = '本地会话已退出，但服务端 token 撤销未确认（网络异常？）；该 token 在服务端可能仍然有效'
  }
  router.push({ name: 'login' })
}
</script>

<template>
  <div class="shell">
    <!-- 左侧深墨绿品牌导航（REQ-0031@r2）：选中浅绿面+金色左标记+文字，不只靠颜色 -->
    <nav class="sidenav" aria-label="主导航">
      <div class="brand">
        <span class="brand-mark" aria-hidden="true"><i>衡</i></span>
        <span class="brand-name">昇衡智投<small>PRIVATE&nbsp;BANK&nbsp;AI</small></span>
      </div>
      <!-- R20/NAV-NAME：导航链接保留稳定中文 aria-label + title——紧凑视图 .lbl 隐藏后
           读屏/键盘仍有可读业务名称（aria-label 参与可访问名称计算，与可见文字一致不重复朗读） -->
      <router-link v-for="n in NAV" :key="n.path" :to="n.path" :class="{ active: route.path === n.path }"
        :aria-label="n.label" :title="`${n.label}（${n.path}）`">
        <svg class="ico" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path :d="n.icon" /></svg>
        <span class="lbl">{{ n.label }}</span>
      </router-link>
      <div class="nav-foot">
        <!-- FEAT-37（R26 §4.4c）：模型与业务数据分列两标签；模型 chip 保留绿点语义
             （real_llm=最近调用可用标识），数据 chip 标注演示库口径 -->
        <span class="mode-chip" :class="health?.version?.model_mode === 'real_llm' ? 'ok' : ''">
          {{ MODEL_BADGE[health?.version?.model_mode] || '模式未知' }}
        </span>
        <span class="mode-chip data-chip" data-testid="data-mode-chip">
          {{ DATA_BADGE[health?.version?.data_mode] || '业务数据：未知' }}
        </span>
        <div class="role-line">
          <span class="avatar" aria-hidden="true">{{ (auth.displayName || '?').slice(0, 1) }}</span>
          <span class="who">
            <b>{{ auth.displayName }}</b>
            <small>{{ auth.role }}</small>
          </span>
          <button class="out" @click="logout">注销</button>
        </div>
        <button class="toggle" :title="rightOpen ? '收起助手，释放右栏宽度' : '展开助手'" @click="rightOpen = !rightOpen">{{ rightOpen ? '⟩ 收起助手' : '⟪ 展开助手' }}</button>
      </div>
    </nav>

    <div class="maincol">
      <!-- 顶栏：页面/客户/信息截止为主位（REQ-0031@r2）；技术身份折叠为"运行信息" -->
      <header class="topbar">
        <div class="tb-left">
          <span class="crumb">{{ routeLabel || '工作台' }}</span>
          <div class="client-ctx" data-testid="topbar-client-select">
            <label for="ws-client">客户</label>
            <select id="ws-client" :value="ws.currentId" @change="ws.setClient($event.target.value)">
              <option value="">未选择（独立试算）</option>
              <option v-for="c in ws.clients" :key="c.client_id" :value="c.client_id">
                {{ c.display_name }}{{ c.data_mode === 'reference' ? '（合成参考）' : '' }}
              </option>
            </select>
            <span v-if="ws.currentId && ws.cutoff" class="cutoff">信息截止 {{ ws.cutoff.slice(0, 10) }}</span>
            <StateBox v-if="ws.loadError" state="error" :detail="ws.loadError" style="padding: 4px 10px" />
          </div>
        </div>
        <div class="tb-right">
          <!-- FEAT-37（R26 §4.4c）：顶栏模型/数据双标签，语义分离 -->
          <span class="mode-tag">{{ MODEL_BADGE[health?.version?.model_mode] || '—' }}</span>
          <span class="mode-tag data-tag" data-testid="topbar-data-tag">{{ DATA_BADGE[health?.version?.data_mode] || '—' }}</span>
          <details class="runinfo">
            <summary>运行信息</summary>
            <div class="runinfo-pop">
              <div>数据模式：{{ health?.version?.data_mode || '—' }}</div>
              <div>Schema：{{ health?.version?.schema || '—' }}</div>
              <div>构建：{{ BUILD_VERSION }}</div>
              <div>服务状态：{{ healthState === 'ok' ? '正常' : healthState === 'partial' ? '部分可用' : healthState === 'unavailable' ? '不可达' : healthState }}</div>
            </div>
          </details>
        </div>
        <div v-if="logoutWarn" class="logout-warn">{{ logoutWarn }}</div>
      </header>

      <div class="body" :class="{ 'no-right': !rightOpen }">
        <main class="content">
          <StateBox v-if="healthState === 'unavailable'" state="unavailable" title="后端不可达"
            detail="请确认后端 8010 已启动；页面功能暂不可用" />
          <router-view v-else />
        </main>
        <aside v-if="rightOpen" class="right" data-testid="assistant-panel"><AgentPanel /></aside>
      </div>
    </div>
  </div>
</template>

<style scoped>
.shell { display: flex; height: 100vh; }

/* ---- 左导航：深墨绿品牌面（原型 sidebar 渐变） ---- */
.sidenav {
  flex: 0 0 232px; width: 232px;
  display: flex; flex-direction: column; gap: 4px;
  padding: 20px 14px 14px;
  color: #EEF4F1;
  background:
    radial-gradient(circle at 15% 10%, rgba(199, 154, 69, .13), transparent 28%),
    linear-gradient(155deg, #0B2420, #133832 72%, #102B27);
}
.brand { display: flex; align-items: center; gap: 11px; padding: 0 6px 16px; }
.brand-mark {
  width: 38px; height: 38px; flex: 0 0 38px;
  display: grid; place-items: center; transform: rotate(45deg);
  border: 1px solid rgba(213, 177, 101, .8); border-radius: 10px;
  background: rgba(255, 255, 255, .04);
}
.brand-mark i { transform: rotate(-45deg); font-style: normal; font-family: var(--pba-font-title); color: #E2BC6D; font-size: 18px; }
.brand-name { font-size: 16px; font-weight: 700; letter-spacing: 2px; line-height: 1.2; }
.brand-name small { display: block; margin-top: 3px; font-size: 8px; letter-spacing: 1.6px; color: rgba(230, 240, 236, .53); font-weight: 400; }
.sidenav a {
  display: flex; align-items: center; gap: 11px;
  padding: 10px 12px; border-radius: 9px;
  color: rgba(238, 244, 241, .68); text-decoration: none; font-size: 13px;
  transition: .18s ease; min-width: 0;
}
.sidenav a:hover { color: #fff; background: rgba(255, 255, 255, .055); }
.sidenav a.active { color: #fff; background: rgba(255, 255, 255, .11); box-shadow: inset 3px 0 #D1A553; font-weight: 700; }
.ico { width: 18px; height: 18px; flex: 0 0 18px; }
.lbl { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }

.nav-foot { margin-top: auto; display: flex; flex-direction: column; gap: 8px; }
.mode-chip {
  padding: 7px 10px; border-radius: 8px; text-align: center;
  font-size: 11px; color: #D7E9E3;
  background: rgba(255, 255, 255, .065); border: 1px solid rgba(255, 255, 255, .08);
}
.mode-chip.ok::before { content: ''; display: inline-block; width: 7px; height: 7px; margin-right: 7px; border-radius: 50%; background: #4FCCA3; box-shadow: 0 0 0 4px rgba(79, 204, 163, .12); vertical-align: 1px; }
.mode-chip.data-chip { color: #E6D5A8; } /* FEAT-37：数据口径 chip 与模型 chip 视觉区分 */
.role-line { display: flex; align-items: center; gap: 9px; padding: 6px; border-radius: 9px; background: rgba(0, 0, 0, .12); }
.avatar { width: 30px; height: 30px; flex: 0 0 30px; border-radius: 50%; display: grid; place-items: center; background: #D2AD65; color: #17332E; font-weight: 700; font-size: 13px; }
.who { min-width: 0; }
.who b { display: block; font-size: 12px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.who small { display: block; color: rgba(255, 255, 255, .5); font-size: 10px; }
.out {
  margin-left: auto; padding: 4px 8px; border-radius: 6px; cursor: pointer;
  background: transparent; color: rgba(255, 255, 255, .6);
  border: 1px solid rgba(255, 255, 255, .2); font-size: 11px; white-space: nowrap;
}
.out:hover { color: #fff; border-color: rgba(255, 255, 255, .4); }
.toggle {
  width: 100%; padding: 7px 8px; border-radius: 8px; cursor: pointer;
  background: transparent; color: rgba(238, 244, 241, .7);
  border: 1px dashed rgba(255, 255, 255, .22); font-size: 11px;
}
.toggle:hover { color: #fff; }

/* ---- 主列：顶栏 + 内容 ---- */
.maincol { flex: 1 1 auto; display: flex; flex-direction: column; min-width: 0; }
.topbar {
  flex: 0 0 auto; position: relative;
  display: flex; align-items: center; justify-content: space-between; gap: 12px;
  min-height: 54px; padding: 0 22px;
  background: rgba(255, 255, 255, .92); border-bottom: 1px solid var(--pba-line);
  backdrop-filter: blur(10px);
}
.tb-left { display: flex; align-items: center; gap: 14px; min-width: 0; }
.crumb { font-family: var(--pba-font-title); font-size: 15px; font-weight: 600; color: var(--pba-ink); white-space: nowrap; }
.client-ctx { display: flex; align-items: center; gap: 8px; font-size: 12px; color: var(--pba-muted); min-width: 0; }
.client-ctx label { white-space: nowrap; }
.client-ctx select { max-width: 200px; font-size: 12px; padding: 4px 6px; border: 1px solid var(--pba-line); border-radius: 6px; background: var(--pba-panel); color: var(--pba-ink); }
.cutoff { white-space: nowrap; color: var(--pba-muted); }
.tb-right { display: flex; align-items: center; gap: 10px; margin-left: auto; flex-shrink: 0; }
.mode-tag { font-size: 11px; color: var(--pba-emerald); background: var(--pba-emerald-soft); border-radius: 9px; padding: 2px 9px; white-space: nowrap; }
.mode-tag.data-tag { color: #8A6D1F; background: #F4E9C8; } /* FEAT-37：数据口径 tag */
.runinfo { position: relative; }
.runinfo summary { cursor: pointer; font-size: 12px; color: var(--pba-muted); list-style: none; white-space: nowrap; }
.runinfo summary::before { content: 'ⓘ '; }
.runinfo-pop {
  position: absolute; right: 0; top: calc(100% + 6px); z-index: 30;
  min-width: 220px; padding: 10px 12px; border-radius: 10px;
  background: var(--pba-panel); border: 1px solid var(--pba-line);
  box-shadow: var(--pba-shadow); font-size: 12px; color: var(--pba-muted);
  display: flex; flex-direction: column; gap: 4px;
}
.logout-warn { position: absolute; left: 0; right: 0; top: 100%; padding: 5px 22px; background: var(--pba-gold-soft); color: #6D562D; font-size: 12px; z-index: 25; }

.body { flex: 1 1 auto; display: grid; grid-template-columns: minmax(0, 1fr) 360px; min-height: 0; }
.body.no-right { grid-template-columns: minmax(0, 1fr); }
.content { overflow-y: auto; overflow-x: hidden; padding: var(--pba-page-pad); min-width: 0; }
.right { border-left: 1px solid var(--pba-line); background: var(--pba-panel); padding: 12px; min-height: 0; min-width: 0; overflow-y: auto; }

/* 助手抽屉：R20/FIELD-WIDTH——断点 1279.98→1359.98px：1280 视口展开助手时
   改覆盖抽屉（UX02 模式），不再常驻 360px 挤压内容区（1280 时四列日期仅约 70px 的根因） */
@media (max-width: 1359.98px) {
  .body, .body.no-right { grid-template-columns: minmax(0, 1fr); }
  .right { position: fixed; top: 0; right: 0; bottom: 0; width: 360px; max-width: 90vw; background: var(--pba-panel); z-index: 40; box-shadow: -16px 0 40px rgba(8, 29, 24, .18); }
}

/* 中窄容器（约673px 侧栏视口，REQ-0031@r2）：导航收为图标轨、顶栏分行——不重叠 */
@media (max-width: 900px) {
  .sidenav { flex-basis: 62px; width: 62px; padding: 16px 8px 10px; }
  .brand-name, .lbl, .mode-chip, .who { display: none; }
  .brand-mark { width: 30px; height: 30px; flex-basis: 30px; margin: 0 auto; }
  .sidenav a { justify-content: center; padding: 11px 0; }
  .role-line { flex-direction: column; gap: 5px; padding: 6px 2px; }
  .out { margin-left: 0; }
  .toggle { font-size: 10px; padding: 5px 2px; }
  .topbar { flex-wrap: wrap; padding: 8px 14px; row-gap: 6px; }
  .tb-left { flex-wrap: wrap; gap: 6px 12px; }
  .client-ctx { flex-wrap: wrap; }
  .tb-right { margin-left: 0; }
  .crumb { font-size: 14px; }
  .content { padding: 14px; }
}
</style>
