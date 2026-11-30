<script setup>
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { useAuthStore } from '../stores/auth'
import { useWorkspaceStore } from '../stores/workspace'
import { useAgentStore } from '../stores/agent'
import { api } from '../api'

const auth = useAuthStore()
const ws = useWorkspaceStore()
const agentStore = useAgentStore()
const router = useRouter()
const username = ref('admin')
const password = ref('')
const errorText = ref('')
const loading = ref(false)
const health = ref(null)
// FEAT-37（R26 §4.4d）：health 检测状态机 checking→online/unknown——
// 加载中显示"检查中"，失败一次不直接判"后端不可达"（瞬时网络抖动），
// 静默重试一次；登录请求本身仍走 /api/auth/login（失败按 401/网络分开报错）
const healthState = ref('checking') // checking/online/unknown

async function probeHealth(retry = true) {
  healthState.value = 'checking'
  try {
    health.value = await api.get('/api/health')
    healthState.value = health.value?.liveness?.ok ? 'online' : 'degraded'
  } catch {
    health.value = null
    if (retry) {
      // 短暂抖动：1.5s 后静默重试一次，仍失败才标 unknown（不判死）
      setTimeout(() => { if (healthState.value !== 'online') probeHealth(false) }, 1500)
    } else {
      healthState.value = 'unknown'
    }
  }
}

onMounted(() => { probeHealth() })

async function login() {
  errorText.value = ''
  loading.value = true
  try {
    const r = await api.post('/api/auth/login', { username: username.value, password: password.value })
    // FEAT-20261020-11（R03/F01）：登录成功即从干净工作区开始——
    // 覆盖 401 过期直跳登录的路径（该路径只清 token，不清跨客户缓存）。
    ws.reset()
    agentStore.reset()
    auth.setSession(r.token, r.principal)
    router.push(router.currentRoute.value.query.redirect || '/overview')
  } catch (e) {
    // REQ-0038@r2：登录失败与后端不可达分开（401=凭据错误；网络/5xx=服务不可达）
    errorText.value = e.status === 401 ? '用户名或密码错误' : `登录失败：${e.message}`
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <!-- FEAT-20261023-24（REQ-0038@r2）：品牌化登录——深墨绿底+金色品牌标记+暖白卡片；
       四角色选择保留（开发环境），密码不回显/不硬编码/不写入截图（r1 合同不变） -->
  <div class="login-wrap">
    <form class="login-card" @submit.prevent="login">
      <div class="brand-row">
        <span class="brand-mark" aria-hidden="true"><i>衡</i></span>
        <div class="brand-text">
          <h1>昇衡智投 PBA</h1>
          <p class="sub">私银AI战略资产配置 · 另类资产估值 · 流动性预警</p>
        </div>
      </div>
      <label>账户
        <select v-model="username">
          <option value="admin">admin（管理员）</option>
          <option value="reviewer01">reviewer01（复核）</option>
          <option value="expert01">expert01（专家）</option>
          <option value="publisher01">publisher01（发布）</option>
        </select>
      </label>
      <label>密码
        <input v-model="password" type="password" autocomplete="current-password" placeholder="初始密码见 .secrets/initial_passwords.json 或环境变量" />
      </label>
      <div v-if="errorText" class="err">{{ errorText }}</div>
      <button class="primary" :disabled="loading || !password">{{ loading ? '登录中…' : '登 录' }}</button>
      <div class="health" data-testid="login-health">
        <template v-if="healthState === 'checking'">后端连接检查中…</template>
        <template v-else-if="healthState === 'online'">后端在线 · 数据模式 {{ health.version?.data_mode || 'mock' }} · 模型模式 {{ health.version?.model_mode || 'mock_llm' }}</template>
        <template v-else-if="healthState === 'degraded'">后端部分可用</template>
        <template v-else>后端连接未知（可能是短暂网络抖动；登录时将再次尝试，失败会区分凭据错误与服务不可达）</template>
      </div>
    </form>
  </div>
</template>

<style scoped>
.login-wrap {
  min-height: 100vh; display: flex; align-items: center; justify-content: center;
  background:
    radial-gradient(circle at 15% 10%, rgba(199, 154, 69, .10), transparent 30%),
    linear-gradient(155deg, #0B2420, #133832 72%, #102B27);
  padding: 20px;
}
.login-card {
  width: 400px; max-width: 92vw;
  background: var(--pba-panel, #fff); border: 1px solid var(--pba-line, #DFE5E1);
  border-radius: var(--pba-radius, 16px); box-shadow: 0 24px 60px rgba(7, 28, 23, .35);
  padding: 34px 34px 26px; display: flex; flex-direction: column; gap: 15px;
}
.brand-row { display: flex; align-items: center; gap: 14px; }
.brand-mark {
  width: 48px; height: 48px; flex: 0 0 48px;
  display: grid; place-items: center; transform: rotate(45deg);
  border: 1px solid var(--pba-gold, #C79A45); border-radius: 12px;
  background: var(--pba-gold-soft, #F7EFD9);
}
.brand-mark i { transform: rotate(-45deg); font-style: normal; font-family: var(--pba-font-title, serif); color: #C79A45; font-size: 22px; }
h1 { margin: 0; font-family: var(--pba-font-title, serif); font-size: 23px; color: var(--pba-ink, #15221F); letter-spacing: 2px; }
.sub { margin: 3px 0 0; font-size: 12px; color: var(--pba-muted, #68736F); }
label { display: flex; flex-direction: column; gap: 6px; font-size: 13px; color: var(--pba-ink, #15221F); font-weight: 600; }
select, input {
  padding: 9px 10px; border: 1px solid var(--pba-line, #DFE5E1); border-radius: 8px;
  font-size: 14px; font-weight: 400; background: var(--pba-panel, #fff); color: var(--pba-ink, #15221F);
}
button.primary {
  padding: 11px; background: var(--pba-emerald, #0E755F); color: #fff;
  border: none; border-radius: 9px; font-size: 15px; font-weight: 700; cursor: pointer;
  letter-spacing: 6px; transition: .18s ease;
}
button.primary:hover { box-shadow: 0 8px 20px rgba(14, 117, 95, .3); }
button.primary:disabled { background: #9DBBB2; cursor: not-allowed; box-shadow: none; }
.err { color: var(--pba-red, #B84E43); font-size: 13px; background: var(--pba-red-soft, #FBE9E6); border-radius: 7px; padding: 7px 10px; }
.health { font-size: 12px; color: var(--pba-muted, #68736F); border-top: 1px dashed var(--pba-line, #DFE5E1); padding-top: 11px; }
</style>
