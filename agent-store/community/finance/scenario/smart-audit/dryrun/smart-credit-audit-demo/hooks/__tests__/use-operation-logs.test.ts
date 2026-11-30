import { describe, it, expect, vi, beforeEach } from 'vitest'
import { renderHook, waitFor } from '@testing-library/react'
import { useOperationLogs } from '../use-operation-logs'
import { getOperationLogs } from '@/lib/api/operation-logs'

// Mock the API（vi.mock 会被提升，用 mockImplementation 在各测试内配置行为）
vi.mock('@/lib/api/operation-logs', () => ({
  getOperationLogs: vi.fn(),
}))

const mockGetOperationLogs = vi.mocked(getOperationLogs)

describe('useOperationLogs', () => {
  beforeEach(() => {
    mockGetOperationLogs.mockReset()
  })

  it('should fetch logs when enabled', async () => {
    mockGetOperationLogs.mockResolvedValue([
      {
        id: '1',
        applicationId: 'CR0000000002',
        operatorId: 'user-1',
        operatorName: 'RFV',
        operatorRole: '录审专员',
        operationType: '审核材料',
        operationContent: '银行流水 二次审核通过',
        metadata: {},
        createdAt: '2026-01-26T10:35:22Z',
      },
    ])

    const { result } = renderHook(() => useOperationLogs('CR0000000002', true))

    // Wait for data to load（isLoading 初始为 false，effect 内才置 true，等待数据本身）
    await waitFor(() => {
      expect(result.current.logs).toHaveLength(1)
    })

    expect(result.current.isLoading).toBe(false)
    expect(result.current.logs[0].operatorName).toBe('RFV')
    expect(mockGetOperationLogs).toHaveBeenCalledWith('CR0000000002')
  })

  it('should not fetch logs when disabled', () => {
    const { result } = renderHook(() => useOperationLogs('CR0000000002', false))

    expect(result.current.isLoading).toBe(false)
    expect(result.current.logs).toEqual([])
    expect(mockGetOperationLogs).not.toHaveBeenCalled()
  })

  it('should handle errors gracefully', async () => {
    mockGetOperationLogs.mockRejectedValue(new Error('Network error'))

    const { result } = renderHook(() => useOperationLogs('CR0000000002', true))

    await waitFor(() => {
      expect(result.current.isLoading).toBe(false)
    })

    // Should have error but not crash
    expect(result.current.logs).toEqual([])
    expect(result.current.error).toBeInstanceOf(Error)
  })
})
