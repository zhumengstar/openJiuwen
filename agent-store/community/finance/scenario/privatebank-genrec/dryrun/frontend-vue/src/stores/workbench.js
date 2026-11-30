import { defineStore } from 'pinia'
import { fetchUsers, fetchCurrentUser, fetchSessionContext, postRecommend } from '../api/client'

export const useWorkbenchStore = defineStore('workbench', {
  state: () => ({
    users: [],
    currentUserId: sessionStorage.getItem('wb_currentUserId') || null,
    profile: null,            // GET /user/current response
    session: null,             // GET /session/context response (for behavior labels)
    recommendations: JSON.parse(sessionStorage.getItem('wb_recommendations') || '[]'),
    source: sessionStorage.getItem('wb_source') || '',
    latencyMs: Number(sessionStorage.getItem('wb_latencyMs') || 0),
    promptText: sessionStorage.getItem('wb_promptText') || '',
    rawResponse: sessionStorage.getItem('wb_rawResponse') || '',
    trace: JSON.parse(sessionStorage.getItem('wb_trace') || '[]'),
    loading: false,
    recommending: false,
    error: '',
  }),
  getters: {
    currentUser: (state) => state.users.find(u => u.customer_id === state.currentUserId) || null,
  },
  actions: {
    async loadUsers() {
      try {
        this.users = await fetchUsers()
      } catch (e) {
        this.error = '加载用户列表失败'
      }
    },
    async selectUser(customerId) {
      const userChanged = this.currentUserId !== customerId
      this.currentUserId = customerId
      sessionStorage.setItem('wb_currentUserId', customerId)
      this.loading = true
      this.error = ''
      if (userChanged) {
        this.recommendations = []
        this.source = ''
        this.promptText = ''
        this.rawResponse = ''
        this.trace = []
        this._clearSession()
      }
      try {
        const [profile, session] = await Promise.all([
          fetchCurrentUser(customerId),
          fetchSessionContext(customerId),
        ])
        this.profile = profile
        this.session = session
      } catch (e) {
        this.error = '加载客户数据失败'
      } finally {
        this.loading = false
      }
    },
    async generateRecommendation(instruction = '') {
      if (!this.currentUserId) return
      this.recommending = true
      this.error = ''
      this.recommendations = []  // 清空旧数据，避免加载态时残留上一轮卡片
      this.promptText = ''
      this.rawResponse = ''
      this.trace = []
      try {
        const result = await postRecommend(this.currentUserId, instruction)
        this.recommendations = result.recommendations || []
        this.source = result.source || ''
        this.latencyMs = result.latency_ms || 0
        this.promptText = result.prompt_text || ''
        this.rawResponse = result.raw_response || ''
        this.trace = result.trace || []
        this._persistSession()
      } catch (e) {
        this.error = '推荐生成失败，请重试'
        this.recommendations = []
        this._clearSession()
      } finally {
        this.recommending = false
      }
    },
    _persistSession() {
      sessionStorage.setItem('wb_currentUserId', this.currentUserId)
      sessionStorage.setItem('wb_recommendations', JSON.stringify(this.recommendations))
      sessionStorage.setItem('wb_source', this.source)
      sessionStorage.setItem('wb_latencyMs', String(this.latencyMs))
      sessionStorage.setItem('wb_promptText', this.promptText)
      sessionStorage.setItem('wb_rawResponse', this.rawResponse)
      sessionStorage.setItem('wb_trace', JSON.stringify(this.trace))
    },
    _clearSession() {
      const keys = ['wb_recommendations', 'wb_source', 'wb_latencyMs', 'wb_promptText', 'wb_rawResponse', 'wb_trace']
      keys.forEach(k => sessionStorage.removeItem(k))
    },
  },
})
