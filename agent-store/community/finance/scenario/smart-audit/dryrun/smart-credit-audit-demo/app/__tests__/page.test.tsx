import { describe, it, expect, vi } from 'vitest'
import { render, screen } from '@testing-library/react'
import Home from '../page'

// Mock Next.js router
vi.mock('next/navigation', () => ({
  useRouter: vi.fn(() => ({
    push: vi.fn(),
    replace: vi.fn(),
    prefetch: vi.fn(),
  })),
}))

// Mock auth store
vi.mock('@/lib/stores/auth-store', () => ({
  useAuthStore: vi.fn(() => ({
    switchRole: vi.fn(),
    currentRole: 'customer-manager',
  })),
}))

// Mock API calls (homepage may have async data fetching)
vi.mock('@/lib/api/dashboard', () => ({
  getStatistics: vi.fn().mockResolvedValue({
    review: { total: 100 },
    approval: { total: 50 },
    rules: { total: 20 },
    upload: { total: 80 },
  }),
}))

describe('Homepage', () => {
  it('renders NavigationHeader', async () => {
    render(await Home())
    expect(screen.getByText('智能信贷审核系统')).toBeInTheDocument()
  })

  it('renders TitleSection with main title', async () => {
    render(await Home())
    expect(screen.getByText('智能信贷审核系统')).toBeInTheDocument()
    expect(screen.getByText('从材料录入到审批完成，AI全程护航')).toBeInTheDocument()
  })

  it('renders FlowHighlights section', async () => {
    render(await Home())
    expect(screen.getByText('AI辅助录入')).toBeInTheDocument()
    expect(screen.getByText('AI预审')).toBeInTheDocument()
    expect(screen.getByText('AI辅助审核')).toBeInTheDocument()
    expect(screen.getByText('AI规则生成')).toBeInTheDocument()
  })

  it('renders SystemCards section', async () => {
    render(await Home())
    expect(screen.getByText('客户经理工作台')).toBeInTheDocument()
    expect(screen.getByText('审核专员工作台')).toBeInTheDocument()
  })
})
