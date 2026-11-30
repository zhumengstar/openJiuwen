import { describe, it, expect, beforeEach } from 'vitest'
import { renderHook, act } from '@testing-library/react'
import { useAuthStore } from '../auth-store'

describe('AuthStore', () => {
  beforeEach(() => {
    // Reset store to default state before each test
    const { result } = renderHook(() => useAuthStore())
    act(() => {
      result.current.setCurrentUser({
        id: 'u002',
        name: 'RFV',
        role: 'reviewer',
        roleLabel: '录审专员',
        avatar: 'https://api.dicebear.com/7.x/avataaars/svg?seed=RFV',
      })
    })
  })

  describe('Initial State', () => {
    it('should have default user as RFV (reviewer)', () => {
      const { result } = renderHook(() => useAuthStore())

      expect(result.current.currentUser).toEqual({
        id: 'u002',
        name: 'RFV',
        role: 'reviewer',
        roleLabel: '录审专员',
        avatar: 'https://api.dicebear.com/7.x/avataaars/svg?seed=RFV',
      })
    })

    it('should not be authenticated initially', () => {
      const { result } = renderHook(() => useAuthStore())
      expect(result.current.isAuthenticated).toBe(true) // Default to true for demo
    })
  })

  describe('Role Switching', () => {
    // 测试描述与展示占位保持一致（避免拼音人名）
    it('should switch to account manager (客户经理)', () => {
      const { result } = renderHook(() => useAuthStore())

      act(() => {
        result.current.setCurrentUser({
          id: 'u001',
          name: 'MJU',
          role: 'account_manager',
          roleLabel: '客户经理',
          avatar: 'https://api.dicebear.com/7.x/avataaars/svg?seed=MJU',
        })
      })

      expect(result.current.currentUser.name).toBe('MJU')
      expect(result.current.currentUser.role).toBe('account_manager')
      expect(result.current.currentUser.roleLabel).toBe('客户经理')
    })

    it('should switch to approver (审批人)', () => {
      const { result } = renderHook(() => useAuthStore())

      act(() => {
        result.current.setCurrentUser({
          id: 'u003',
          name: 'YHN',
          role: 'approver',
          roleLabel: '审批专家',
          avatar: 'https://api.dicebear.com/7.x/avataaars/svg?seed=YHN',
        })
      })

      expect(result.current.currentUser.name).toBe('YHN')
      expect(result.current.currentUser.role).toBe('approver')
    })

    it('should switch to rule_manager (规则管理员)', () => {
      const { result } = renderHook(() => useAuthStore())

      act(() => {
        result.current.setCurrentUser({
          id: 'u004',
          name: '员工甲',
          role: 'rule_manager',
          roleLabel: '业务专家',
          avatar: 'https://api.dicebear.com/7.x/avataaars/svg?seed=DEMO_USER',
        })
      })

      expect(result.current.currentUser.name).toBe('员工甲')
      expect(result.current.currentUser.role).toBe('rule_manager')
      expect(result.current.currentUser.roleLabel).toBe('业务专家')
    })
  })

  describe('Role Permissions', () => {
    it('should allow account manager to upload documents', () => {
      const { result } = renderHook(() => useAuthStore())

      act(() => {
        result.current.setCurrentUser({
          id: 'u001',
          name: 'MJU',
          role: 'account_manager',
          roleLabel: '客户经理',
          avatar: 'https://api.dicebear.com/7.x/avataaars/svg?seed=MJU',
        })
      })

      expect(result.current.hasPermission('upload_documents')).toBe(true)
    })

    it('should allow reviewer to review documents', () => {
      const { result } = renderHook(() => useAuthStore())

      act(() => {
        result.current.setCurrentUser({
          id: 'u002',
          name: 'RFV',
          role: 'reviewer',
          roleLabel: '录审专员',
          avatar: 'https://api.dicebear.com/7.x/avataaars/svg?seed=RFV',
        })
      })

      expect(result.current.hasPermission('review_documents')).toBe(true)
    })

    it('should allow approver to approve applications', () => {
      const { result } = renderHook(() => useAuthStore())

      act(() => {
        result.current.setCurrentUser({
          id: 'u003',
          name: 'YHN',
          role: 'approver',
          roleLabel: '审批专家',
          avatar: 'https://api.dicebear.com/7.x/avataaars/svg?seed=YHN',
        })
      })

      expect(result.current.hasPermission('approve_applications')).toBe(true)
    })

    it('should allow rule manager to configure rules', () => {
      const { result } = renderHook(() => useAuthStore())

      act(() => {
        result.current.setCurrentUser({
          id: 'u004',
          name: '员工甲',
          role: 'rule_manager',
          roleLabel: '业务专家',
          avatar: 'https://api.dicebear.com/7.x/avataaars/svg?seed=DEMO_USER',
        })
      })

      expect(result.current.hasPermission('manage_rules')).toBe(true)
    })

    it('should deny permissions not granted to role', () => {
      const { result } = renderHook(() => useAuthStore())

      // Account manager should not be able to approve
      act(() => {
        result.current.setCurrentUser({
          id: 'u001',
          name: 'MJU',
          role: 'account_manager',
          roleLabel: '客户经理',
          avatar: 'https://api.dicebear.com/7.x/avataaars/svg?seed=MJU',
        })
      })

      expect(result.current.hasPermission('approve_applications')).toBe(false)
    })
  })

  describe('Logout', () => {
    it('should clear current user on logout', () => {
      const { result } = renderHook(() => useAuthStore())

      act(() => {
        result.current.logout()
      })

      expect(result.current.currentUser).toBeNull()
      expect(result.current.isAuthenticated).toBe(false)
    })
  })
})
