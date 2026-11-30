<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { api, errText } from '@/api/client'
import { useSession } from '@/stores/session'

const session = useSession()
const router = useRouter()

interface DemoUser {
  username: string
  display: string
  roles: string[]
}
const users = ref<DemoUser[]>([])
const username = ref('')
const password = ref('')
const error = ref('')
const loading = ref(false)

const roleCn: Record<string, string> = {
  rm: '客户经理',
  lead: '团队长',
  auditor: '合规审计员',
  admin: '管理员'
}

onMounted(async () => {
  try {
    const resp = await api.get<{ users: DemoUser[] }>('/auth/users')
    users.value = resp.users
  } catch {
    users.value = []
  }
})

function pick(u: DemoUser) {
  username.value = u.username
}

async function submit() {
  error.value = ''
  if (!username.value) {
    error.value = '请选择演示用户'
    return
  }
  loading.value = true
  try {
    await session.login(username.value, password.value)
    router.push({ name: 'home' })
  } catch (e) {
    error.value = '登录失败：' + errText(e)
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="login-mask">
    <div class="login-card">
      <div class="login-title">🏦 事件驱动的客户画像智能体平台</div>
      <div class="login-sub">
        选择演示用户并输入口令登录（演示口令见服务端启动日志，可经 CDP_DEMO_PASSWORD 配置；对接企业 SSO
        时替换为 OIDC 认证）
      </div>

      <div class="login-users">
        <button
          v-for="u in users"
          :key="u.username"
          type="button"
          class="login-user"
          :class="{ active: username === u.username }"
          @click="pick(u)"
        >
          <span class="login-avatar">{{ (roleCn[u.roles[0]] ?? u.roles[0] ?? '?').slice(0, 1) }}</span>
          <span class="login-meta">
            <b style="font-size: 14px">{{ u.display }}</b>
            <span style="font-size: 12px; color: #909399">{{ roleCn[u.roles[0]] ?? u.roles.join(',') }}</span>
          </span>
        </button>
        <p v-if="!users.length" class="small muted">用户列表加载失败，可直接输入用户名登录。</p>
      </div>

      <form class="login-form" @submit.prevent="submit">
        <el-input v-model="username" placeholder="用户名" />
        <el-input v-model="password" type="password" placeholder="口令" show-password />
        <el-button type="primary" native-type="submit" :loading="loading" style="height: 40px; font-weight: 600">
          {{ loading ? '验证中…' : '登 录' }}
        </el-button>
      </form>
      <p v-if="error" style="color: #f56c6c; font-size: 12px; margin-top: 10px">{{ error }}</p>
      <p class="login-foot">角色选择仅用于演示，不替代服务器认证；四角色同口令。</p>
    </div>
  </div>
</template>
