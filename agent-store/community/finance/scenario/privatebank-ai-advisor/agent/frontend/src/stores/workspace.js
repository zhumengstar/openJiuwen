import { defineStore } from 'pinia'
import { api } from '../api'

// FEAT-20261017-10 R02/UX03：工作区上下文（当前客户 + 信息截止）。
// epoch 是"上下文/参数过期"版本号：切换客户、参数变更时递增；
// 各分析页记录取数时的 epoch，与当前 epoch 不一致即显示"结果已过期"。
// currentId 为空串表示未选客户（独立试算），页面须显式标注。
// FEAT-20261020-12（R05/F01）：generation 是"会话代际"——注销/切换账户时递增；
// 在途请求捕获发起时的代际，响应回来若代际已变（会话被 reset）则丢弃，不污染新会话。
export const useWorkspaceStore = defineStore('workspace', {
  state: () => ({ clients: [], currentId: '', loaded: false, loadError: '', epoch: 0, generation: 0 }),
  getters: {
    current: (s) => s.clients.find((c) => c.client_id === s.currentId) || null,
    cutoff: (s) => s.clients.find((c) => c.client_id === s.currentId)?.as_of || '',
  },
  actions: {
    async loadClients() {
      if (this.loaded) return
      const gen = this.generation // F01：捕获会话代际，迟到响应据此丢弃
      try {
        const r = await api.get('/api/clients')
        if (gen !== this.generation) return // 迟到响应：会话已 reset（注销），不写入新会话
        this.clients = r.items || []
        this.loaded = true
        this.loadError = ''
      } catch (e) {
        if (gen !== this.generation) return
        this.loadError = e.message || '客户清单加载失败'
      }
    },
    setClient(id) {
      if (id !== this.currentId) {
        this.currentId = id
        this.epoch += 1
      }
    },
    bumpEpoch() {
      this.epoch += 1
    },
    // FEAT-20261020-11（R03/F01）：注销时清空跨客户缓存——不清理则下个账户
    // 登录后看到上一账户的客户清单/当前客户与数据（R03 实测复发根因）。
    reset() {
      this.generation += 1 // F01：代际递增，在途 loadClients 响应失去写入资格
      this.clients = []
      this.currentId = ''
      this.loaded = false
      this.loadError = ''
      this.epoch += 1
    },
  },
})
