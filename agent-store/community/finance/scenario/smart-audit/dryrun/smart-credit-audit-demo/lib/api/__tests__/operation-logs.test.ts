import { describe, it, expect, vi, beforeEach } from 'vitest'
import { getOperationLogs, createOperationLog } from '../operation-logs'
import type { OperationLog } from '@/types/operation-log'

// Mock Supabase client
vi.mock('@/lib/supabase/client', () => ({
  supabase: {
    from: vi.fn(() => ({
      select: vi.fn(() => ({
        eq: vi.fn(() => ({
          order: vi.fn(() => ({
            data: [
              {
                id: '1',
                application_id: 'CR0000000002',
                operator_id: 'user-1',
                operation_type: '审核材料',
                operation_content: '银行流水 二次审核通过',
                metadata: {},
                created_at: '2026-01-26T10:35:22Z',
                users: {
                  name: 'RFV',
                  roles: {
                    role_name: '录审专员'
                  }
                }
              }
            ],
            error: null
          }))
        }))
      })),
      insert: vi.fn(() => ({
        select: vi.fn(() => ({
          single: vi.fn(() => ({
            data: {
              id: '2',
              application_id: 'CR0000000002',
              operator_id: 'user-2',
              operation_type: '上传材料',
              operation_content: '银行流水 补件提交',
              metadata: {},
              created_at: '2026-01-26T10:28:15Z',
              users: {
                name: 'MJU',
                roles: {
                  role_name: '客户经理'
                }
              }
            },
            error: null
          }))
        }))
      }))
    }))
  }
}))

describe('Operation Logs API', () => {
  describe('getOperationLogs', () => {
    it('should fetch operation logs for an application', async () => {
      const logs = await getOperationLogs('CR0000000002')

      expect(logs).toHaveLength(1)
      expect(logs[0].operatorName).toBe('RFV')
      expect(logs[0].operationType).toBe('审核材料')
    })

    it('should transform database response to OperationLog type', async () => {
      const logs = await getOperationLogs('CR0000000002')

      expect(logs[0]).toHaveProperty('id')
      expect(logs[0]).toHaveProperty('applicationId')
      expect(logs[0]).toHaveProperty('operatorName')
      expect(logs[0]).toHaveProperty('operatorRole')
      expect(logs[0]).toHaveProperty('operationType')
      expect(logs[0]).toHaveProperty('operationContent')
      expect(logs[0]).toHaveProperty('createdAt')
    })
  })

  describe('createOperationLog', () => {
    it('should create a new operation log', async () => {
      const newLog = {
        applicationId: 'CR0000000002',
        operatorId: 'user-2',
        operationType: '上传材料',
        operationContent: '银行流水 补件提交',
        metadata: {}
      }

      const result = await createOperationLog(newLog)

      expect(result.id).toBe('2')
      expect(result.operatorName).toBe('MJU')
      expect(result.operationType).toBe('上传材料')
    })
  })
})
