import { defineStore } from 'pinia'

// FEAT-05 F2/F3/F8：会话与角色（UX 层），权限判定以后端 RBAC 为准
// FEAT-20261017-10 R02/UX10：can() 为前端 RBAC 镜像，仅用于隐藏/禁用控件与解释；
// 后端仍是权威门禁（403 → forbidden 态呈现），镜像与后端 rbac.py 不一致时以后端为准。
const PERMS = {
  admin: ['client:read', 'analysis:run', 'analysis:read', 'analysis:pin', 'alert:read', 'alert:action', 'agent:run', 'agent:cancel', 'evaluation:read', 'evaluation:run', 'evaluation:case:write', 'expert-review:submit', 'closed-set:manage', 'pair:collect', 'pair:adjudicate', 'protocol:write', 'report:transition', 'report:publish', 'user:admin'],
  reviewer: ['client:read', 'analysis:read', 'alert:read', 'alert:action', 'agent:cancel', 'evaluation:read', 'closed-set:manage', 'pair:collect', 'pair:adjudicate', 'report:transition'],
  expert: ['client:read', 'analysis:run', 'analysis:read', 'alert:read', 'alert:action', 'agent:run', 'agent:cancel', 'evaluation:read', 'expert-review:submit', 'pair:collect', 'pair:adjudicate', 'report:transition'],
  publisher: ['client:read', 'analysis:read', 'alert:read', 'evaluation:read', 'report:transition', 'report:publish'],
}

export const useAuthStore = defineStore('auth', {
  state: () => ({
    token: localStorage.getItem('pba_token') || '',
    principal: JSON.parse(localStorage.getItem('pba_principal') || 'null'),
  }),
  getters: {
    role: (s) => s.principal?.role || '',
    displayName: (s) => s.principal?.display_name || s.principal?.username || '',
    isLoggedIn: (s) => !!s.token,
  },
  actions: {
    setSession(token, principal) {
      this.token = token
      this.principal = principal
      localStorage.setItem('pba_token', token)
      localStorage.setItem('pba_principal', JSON.stringify(principal))
    },
    // 本地清理（供 401 处理器复用；不发起网络请求，无递归风险）
    clearLocal() {
      this.token = ''
      this.principal = null
      localStorage.removeItem('pba_token')
      localStorage.removeItem('pba_principal')
    },
    // FEAT-20261020-12（R05/F01）：注销必须撤销服务端 token（POST /api/auth/logout），
    // 不只清本地——否则 token 在服务端仍有效。网络失败时仍继续本地清理（尽力而为）。
    // R06 §4.6：返回撤销是否确认（true/false），调用方据此提示，不吞失败。
    // 直接用 fetch 而非 api 封装：避免 401 处理器调 clearLocal 造成递归。
    async logout() {
      const token = this.token
      this.clearLocal()
      if (!token) return true
      try {
        const resp = await fetch('/api/auth/logout', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
          body: '{}',
        })
        return resp.ok
      } catch {
        return false // 后端不可达：本地会话已清，但服务端撤销未确认
      }
    },
    // 前端仅用于隐藏/禁用；后端 403 呈现 forbidden 态
    hasPerm(perm, rolePerms) {
      return (rolePerms[this.role] || []).includes(perm)
    },
    // R02/UX10：基于内置镜像的判定；与 rbac.py 同步维护
    can(perm) {
      return (PERMS[this.role] || []).includes(perm)
    },
  },
})
