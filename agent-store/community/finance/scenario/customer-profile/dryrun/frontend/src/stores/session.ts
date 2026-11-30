import { defineStore } from 'pinia'
import { api, clearToken, getToken, setToken } from '@/api/client'
import type { StatusResponse } from '@/api/types'
import { useCustomer } from '@/stores/customer'

interface SessionState {
  actor: string
  roles: string[]
  status: StatusResponse | null
  ready: boolean
}

export const useSession = defineStore('session', {
  state: (): SessionState => ({ actor: '', roles: [], status: null, ready: false }),
  getters: {
    authenticated: (s) => Boolean(s.actor),
    isLead: (s) => s.roles.includes('lead'),
    isAuditor: (s) => s.roles.includes('auditor'),
    isAdmin: (s) => s.roles.includes('admin')
  },
  actions: {
    async login(username: string, password: string) {
      // 登录（含角色切换路径）先清上一身份残留的客户选中/缓存
      useCustomer().clear()
      const resp = await api.post<{ access_token: string; actor: string; roles: string[] }>('/auth/token', {
        username,
        password
      })
      setToken(resp.access_token)
      this.actor = resp.actor
      this.roles = resp.roles
      await this.loadStatus()
    },
    async loadStatus() {
      if (!getToken()) return
      this.status = await api.get<StatusResponse>('/api/status')
      this.actor = this.status.auth.actor
      this.roles = this.status.auth.roles
      this.ready = true
    },
    logout() {
      clearToken()
      this.actor = ''
      this.roles = []
      this.status = null
      this.ready = false
      // 登出同时清理客户选中与缓存，角色切换不残留
      useCustomer().clear()
    }
  }
})
