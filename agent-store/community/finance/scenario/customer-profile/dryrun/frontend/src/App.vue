<script setup lang="ts">
import { onMounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { getToken } from '@/api/client'
import { useSession } from '@/stores/session'

// 刷新后 token 仍在 localStorage：以 token 判断是否恢复会话
const session = useSession()
const route = useRoute()
const router = useRouter()

onMounted(async () => {
  if (getToken() && !session.status) {
    try {
      await session.loadStatus()
    } catch {
      session.logout()
      router.push({ name: 'login' })
    }
  }
})
</script>

<template>
  <router-view :key="String(route.name)" />
</template>
