<template>
  <div class="login-page">
    <div class="login-card">
      <div class="login-brand">
        <div class="login-logo">信贷</div>
        <div>
          <h1>信贷案件审查智能体</h1>
          <p>Credit Case Investigator · 授权访问</p>
        </div>
      </div>

      <el-form class="login-form" @submit.prevent="submit">
        <el-form-item>
          <el-input
            v-model="username"
            size="large"
            placeholder="用户名"
            autocomplete="username"
            :disabled="loading"
            @keyup.enter="submit"
          />
        </el-form-item>
        <el-form-item>
          <el-input
            v-model="password"
            size="large"
            type="password"
            placeholder="密码"
            autocomplete="current-password"
            show-password
            :disabled="loading"
            @keyup.enter="submit"
          />
        </el-form-item>
        <div v-if="error" class="login-error">{{ error }}</div>
        <el-button
          class="login-btn"
          type="primary"
          size="large"
          native-type="submit"
          :loading="loading"
          @click="submit"
        >登录</el-button>
      </el-form>

      <div class="login-foot">
        仅限授权用户使用。本系统连接真实大模型，未登录无法访问案件与模型能力。
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref } from 'vue'
import { api } from '@/api'

const emit = defineEmits(['logged-in'])
const username = ref('')
const password = ref('')
const loading = ref(false)
const error = ref('')

async function submit() {
  if (loading.value) return
  error.value = ''
  if (!username.value.trim() || !password.value) {
    error.value = '请输入用户名和密码'
    return
  }
  loading.value = true
  try {
    const me = await api.post('/api/auth/login', {
      username: username.value.trim(),
      password: password.value,
    })
    emit('logged-in', me)
  } catch (e) {
    error.value = e.message || '登录失败'
  } finally {
    loading.value = false
  }
}
</script>

<style scoped>
.login-page {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  background:
    radial-gradient(circle at 18% 20%, rgba(64, 158, 255, 0.24), transparent 42%),
    radial-gradient(circle at 82% 78%, rgba(31, 45, 61, 0.18), transparent 46%),
    linear-gradient(135deg, #eef5ff 0%, #f7f9fc 52%, #eaf2fb 100%);
  color: #1f2d3d;
}
.login-card {
  width: 100%;
  max-width: 420px;
  padding: 36px 36px 28px;
  border-radius: 16px;
  background: rgba(255, 255, 255, 0.96);
  border: 1px solid rgba(64, 158, 255, 0.16);
  box-shadow: 0 24px 60px rgba(31, 45, 61, 0.16);
}
.login-brand {
  display: flex;
  align-items: center;
  gap: 14px;
  margin-bottom: 28px;
}
.login-logo {
  width: 48px;
  height: 48px;
  border-radius: 12px;
  display: flex;
  align-items: center;
  justify-content: center;
  font-weight: 700;
  color: #fff;
  background: linear-gradient(135deg, #409eff, #1f6feb);
  letter-spacing: 1px;
}
.login-brand h1 {
  margin: 0;
  font-size: 18px;
  line-height: 1.3;
}
.login-brand p {
  margin: 4px 0 0;
  font-size: 12px;
  color: #7a8899;
}
.login-form :deep(.el-form-item) {
  margin-bottom: 18px;
}
.login-btn {
  width: 100%;
  margin-top: 4px;
  letter-spacing: 4px;
}
.login-error {
  margin: -6px 0 14px;
  min-height: 18px;
  font-size: 13px;
  color: #d93026;
}
.login-foot {
  margin-top: 22px;
  font-size: 12px;
  line-height: 1.7;
  color: #8a97a8;
  border-top: 1px dashed #e3eaf3;
  padding-top: 16px;
}
</style>
