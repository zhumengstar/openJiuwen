import { create } from 'zustand'
import { persist } from 'zustand/middleware'

export type UserRole = 'account_manager' | 'reviewer' | 'approver' | 'rule_manager'

export type Permission =
  | 'upload_documents'
  | 'review_documents'
  | 'approve_applications'
  | 'manage_rules'
  | 'view_applications'

export interface User {
  id: string
  name: string
  role: UserRole
  roleLabel: string
  avatar: string
}

interface AuthState {
  currentUser: User | null
  isAuthenticated: boolean
  setCurrentUser: (user: User) => void
  switchRole: (role: UserRole) => void
  logout: () => void
  hasPermission: (permission: Permission) => boolean
}

// Define role permissions
const rolePermissions: Record<UserRole, Permission[]> = {
  account_manager: ['upload_documents', 'view_applications'],
  reviewer: ['review_documents', 'view_applications'],
  approver: ['approve_applications', 'view_applications'],
  rule_manager: ['manage_rules', 'view_applications'],
}

// Default users for demo - 使用专业金融风格头像
export const demoUsers: User[] = [
  {
    id: 'u001',
    name: 'MJU',
    role: 'account_manager',
    roleLabel: '客户经理',
    avatar: 'https://api.dicebear.com/7.x/initials/svg?seed=MJU&backgroundColor=3b82f6&fontFamily=Arial&fontSize=40',
  },
  {
    id: 'u002',
    name: 'RFV',
    role: 'reviewer',
    roleLabel: '录审专员',
    avatar: 'https://api.dicebear.com/7.x/initials/svg?seed=RFV&backgroundColor=10b981&fontFamily=Arial&fontSize=40',
  },
  {
    id: 'u003',
    name: 'YHN',
    role: 'approver',
    roleLabel: '审批专家',
    avatar: 'https://api.dicebear.com/7.x/initials/svg?seed=YHN&backgroundColor=8b5cf6&fontFamily=Arial&fontSize=40',
  },
  {
    id: 'u004',
    name: '员工甲',
    role: 'rule_manager',
    roleLabel: '业务专家',
    avatar: 'https://api.dicebear.com/7.x/initials/svg?seed=DEMO_EMP&backgroundColor=f97316&fontFamily=Arial&fontSize=40',
  },
]

export const useAuthStore = create<AuthState>()(
  persist(
    (set, get) => ({
      // Default to RFV (reviewer)
      currentUser: demoUsers[1],
      isAuthenticated: true,

      setCurrentUser: (user: User) => {
        set({ currentUser: user, isAuthenticated: true })
      },

      switchRole: (role: UserRole) => {
        const user = demoUsers.find((u) => u.role === role)
        if (user) {
          set({ currentUser: user, isAuthenticated: true })
        }
      },

      logout: () => {
        set({ currentUser: null, isAuthenticated: false })
      },

      hasPermission: (permission: Permission) => {
        const { currentUser } = get()
        if (!currentUser) return false

        const permissions = rolePermissions[currentUser.role]
        return permissions.includes(permission)
      },
    }),
    {
      name: 'auth-storage',
    }
  )
)
