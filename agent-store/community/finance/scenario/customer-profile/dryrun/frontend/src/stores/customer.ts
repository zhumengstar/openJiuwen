import { defineStore } from 'pinia'
import { api } from '@/api/client'
import type { CustomerBrief } from '@/api/types'

// 全局选中客户：驱动右侧五 Tab（对齐原版"左侧选客户 → 右侧 Tab 内容随动"结构）
export const useCustomer = defineStore('customer', {
  state: () => ({
    list: [] as CustomerBrief[],
    total: 0,
    selectedId: '' as string,
    loadError: '' as string
  }),
  getters: {
    selected(state): CustomerBrief | null {
      return state.list.find((c) => c.id === state.selectedId) ?? null
    }
  },
  actions: {
    async load() {
      try {
        const resp = await api.get<{ total: number; items: CustomerBrief[] }>('/api/customers')
        this.list = resp.items
        this.total = resp.total
        this.loadError = ''
      } catch (e) {
        this.loadError = String((e as Error).message)
      }
    },
    select(id: string) {
      this.selectedId = id
    },
    // 登出/角色切换必须清理选中、缓存与错误，
    // 不能让上一个角色残留的 selectedId 使发送/流式按钮保持可点。
    clear() {
      this.list = []
      this.total = 0
      this.selectedId = ''
      this.loadError = ''
    }
  }
})
