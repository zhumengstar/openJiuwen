import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen } from '@testing-library/react'
import { SystemCards } from '../system-cards'
import { useRouter } from 'next/navigation'
import { useAuthStore } from '@/lib/stores/auth-store'

// Mock dependencies
vi.mock('next/navigation', () => ({
  useRouter: vi.fn(),
}))

vi.mock('@/lib/stores/auth-store', () => ({
  useAuthStore: vi.fn(),
}))

describe('SystemCards', () => {
  beforeEach(() => {
    // Setup default mocks
    const mockPush = vi.fn()
    const mockSwitchRole = vi.fn()
    vi.mocked(useRouter).mockReturnValue({ push: mockPush } as ReturnType<typeof useRouter>)
    vi.mocked(useAuthStore).mockReturnValue({ switchRole: mockSwitchRole } as ReturnType<typeof useAuthStore>)
  })

  it('renders all 5 cards when activeTab is "all"', () => {
    render(<SystemCards activeTab="all" />)
    expect(screen.getByText('客户经理工作台')).toBeInTheDocument()
    expect(screen.getByText('审核专员工作台')).toBeInTheDocument()
    expect(screen.getByText('业务专家工作台')).toBeInTheDocument()
    expect(screen.getByText('智能体平台')).toBeInTheDocument()
    expect(screen.getByText('后台管理')).toBeInTheDocument()
  })

  it('renders only frontend cards when activeTab is "frontend"', () => {
    render(<SystemCards activeTab="frontend" />)
    expect(screen.getByText('客户经理工作台')).toBeInTheDocument()
    expect(screen.getByText('审核专员工作台')).toBeInTheDocument()
    expect(screen.getByText('业务专家工作台')).toBeInTheDocument()
    expect(screen.queryByText('智能体平台')).not.toBeInTheDocument()
    expect(screen.queryByText('后台管理')).not.toBeInTheDocument()
  })

  it('renders only midend card when activeTab is "midend"', () => {
    render(<SystemCards activeTab="midend" />)
    expect(screen.queryByText('客户经理工作台')).not.toBeInTheDocument()
    expect(screen.getByText('智能体平台')).toBeInTheDocument()
  })

  it('renders only backend card when activeTab is "backend"', () => {
    render(<SystemCards activeTab="backend" />)
    expect(screen.queryByText('客户经理工作台')).not.toBeInTheDocument()
    expect(screen.getByText('后台管理')).toBeInTheDocument()
  })

  it('applies responsive grid classes', () => {
    const { container } = render(<SystemCards activeTab="all" />)
    const grid = container.querySelector('.grid')
    expect(grid).toHaveClass('grid-cols-1', 'md:grid-cols-3', 'lg:grid-cols-5')
  })

  it('applies correct gap spacing', () => {
    const { container } = render(<SystemCards activeTab="all" />)
    const grid = container.querySelector('.grid')
    expect(grid).toHaveClass('gap-6')
  })

  describe('Content Validation', () => {
    it('should render section title', () => {
      render(<SystemCards activeTab="all" />)
      expect(screen.getByText('选择您的工作台')).toBeInTheDocument()
    })

    it('should render all workbench names', () => {
      render(<SystemCards activeTab="all" />)
      expect(screen.getByText('客户经理工作台')).toBeInTheDocument()
      expect(screen.getByText('审核专员工作台')).toBeInTheDocument()
      expect(screen.getByText('业务专家工作台')).toBeInTheDocument()
    })

    it('should render external platforms', () => {
      render(<SystemCards activeTab="all" />)
      expect(screen.getByText('智能体平台')).toBeInTheDocument()
      expect(screen.getByText('后台管理')).toBeInTheDocument()
    })
  })

  describe('Design Specification', () => {
    it('should use correct section padding', () => {
      const { container } = render(<SystemCards activeTab="all" />)
      const section = container.querySelector('section')
      expect(section).toHaveClass('py-6')
    })

    it('should use correct title styling', () => {
      render(<SystemCards activeTab="all" />)
      const title = screen.getByText('选择您的工作台')
      expect(title).toHaveClass('text-2xl', 'font-bold', 'text-foreground', 'text-center', 'mb-6')
    })

    it('should have max-width container', () => {
      const { container } = render(<SystemCards activeTab="all" />)
      const containerDiv = container.querySelector('.max-w-6xl')
      expect(containerDiv).toBeInTheDocument()
    })
  })
})
