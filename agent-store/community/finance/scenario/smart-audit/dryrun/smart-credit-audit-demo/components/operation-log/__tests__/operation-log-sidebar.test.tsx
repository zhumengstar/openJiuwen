import { describe, it, expect, vi } from 'vitest'
import { render, screen } from '@testing-library/react'
import { OperationLogSidebar } from '../operation-log-sidebar'
import type { OperationLog } from '@/types/operation-log'

// Mock supabase client：组件链中 lib/supabase/client 在无环境变量时抛错
vi.mock('@/lib/supabase/client', () => ({
  supabase: {
    from: vi.fn(() => ({
      select: vi.fn(() => ({ order: vi.fn(() => ({ data: [], error: null })) })),
    })),
  },
}))

describe('OperationLogSidebar', () => {
  const mockLogs: OperationLog[] = [
    {
      id: '1',
      applicationId: 'CR0000000002',
      operatorId: 'user-1',
      operatorName: 'RFV',
      operatorRole: '录审专员',
      operationType: '审核材料',
      operationContent: '银行流水 二次审核通过',
      metadata: { materialType: '银行流水', result: '通过' },
      createdAt: '2026-01-26T10:35:22Z'
    },
    {
      id: '2',
      applicationId: 'CR0000000002',
      operatorId: 'user-2',
      operatorName: 'MJU',
      operatorRole: '客户经理',
      operationType: '上传材料',
      operationContent: '银行流水 补件提交',
      metadata: { materialType: '银行流水', fileCount: 3 },
      createdAt: '2026-01-26T10:28:15Z'
    }
  ]

  it('should render operation logs when open', () => {
    render(<OperationLogSidebar applicationId="CR0000000002" open={true} onClose={vi.fn()} logs={mockLogs} />)

    // Check title
    expect(screen.getByText('操作记录')).toBeInTheDocument()

    // Check operator names
    expect(screen.getByText(/RFV/)).toBeInTheDocument()
    expect(screen.getByText(/MJU/)).toBeInTheDocument()

    // Check operation types
    expect(screen.getByText(/审核材料/)).toBeInTheDocument()
    expect(screen.getByText(/上传材料/)).toBeInTheDocument()

    // Check operation content
    expect(screen.getByText(/银行流水 二次审核通过/)).toBeInTheDocument()
    expect(screen.getByText(/银行流水 补件提交/)).toBeInTheDocument()
  })

  it('should not render when closed', () => {
    render(<OperationLogSidebar applicationId="CR0000000002" open={false} onClose={vi.fn()} logs={mockLogs} />)

    // Sheet should not be visible when closed
    expect(screen.queryByText('操作记录')).not.toBeInTheDocument()
  })

  it('should display time information', () => {
    render(<OperationLogSidebar applicationId="CR0000000002" open={true} onClose={vi.fn()} logs={mockLogs} />)

    // Should display time in some format
    // UTC 时间在本地时区（Asia/Shanghai +8）显示为 18:35/18:28
    expect(screen.getByText(/18:35/)).toBeInTheDocument()
    expect(screen.getByText(/18:28/)).toBeInTheDocument()
  })

  it('should display operator roles', () => {
    render(<OperationLogSidebar applicationId="CR0000000002" open={true} onClose={vi.fn()} logs={mockLogs} />)

    expect(screen.getByText(/录审专员/)).toBeInTheDocument()
    expect(screen.getByText(/客户经理/)).toBeInTheDocument()
  })

  it('should call onClose when close button clicked', () => {
    const onClose = vi.fn()
    render(<OperationLogSidebar applicationId="CR0000000002" open={true} onClose={onClose} logs={mockLogs} />)

    // Find and click close button
    const closeButton = screen.getByRole('button', { name: /关闭|close/i })
    closeButton.click()

    expect(onClose).toHaveBeenCalled()
  })

  it('should display empty state when no logs', () => {
    render(<OperationLogSidebar applicationId="CR0000000002" open={true} onClose={vi.fn()} logs={[]} />)

    expect(screen.getByText(/暂无操作记录/)).toBeInTheDocument()
  })

  it('should display logs in chronological order (newest first)', () => {
    render(<OperationLogSidebar applicationId="CR0000000002" open={true} onClose={vi.fn()} logs={mockLogs} />)

    const logItems = screen.getAllByText(/RFV|MJU/)
    // First log should be RFV (newer timestamp)
    expect(logItems[0].textContent).toContain('RFV')
  })
})
