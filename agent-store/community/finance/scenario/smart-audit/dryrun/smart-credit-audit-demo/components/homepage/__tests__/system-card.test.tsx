import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent } from '@testing-library/react'
import { SystemCard } from '../system-card'
import { useRouter } from 'next/navigation'
import { useAuthStore } from '@/lib/stores/auth-store'

// Mock dependencies
vi.mock('next/navigation', () => ({
  useRouter: vi.fn(),
}))

vi.mock('@/lib/stores/auth-store', () => ({
  useAuthStore: vi.fn(),
  // 与真实 auth-store 一致的演示用户数据（组件点击时按 name 查找）
  demoUsers: [
    { id: 'u1', name: 'MJU', role: '客户经理', description: '' },
    { id: 'u2', name: 'RFV', role: '录审专员', description: '' },
  ],
}))

describe('SystemCard', () => {
  const mockCard = {
    id: 'customer-manager',
    title: '客户经理工作台',
    systemType: '前台系统',
    systemTypeId: 'frontend',
    icon: 'UserPlus' as const,
    iconBg: 'bg-blue-500',
    badgeColor: 'bg-blue-100 text-blue-700',
    description: '材料录入时即完成智能校验',
    route: '/material-upload',
    roleSwitch: 'MJU',
    disabled: false,
  }

  beforeEach(() => {
    // Setup default mocks（组件实际使用 setCurrentUser，而非 switchRole）
    const mockPush = vi.fn()
    const mockSetCurrentUser = vi.fn()
    vi.mocked(useRouter).mockReturnValue({ push: mockPush } as ReturnType<typeof useRouter>)
    vi.mocked(useAuthStore).mockReturnValue({ setCurrentUser: mockSetCurrentUser } as ReturnType<typeof useAuthStore>)
  })

  it('renders card title', () => {
    render(<SystemCard {...mockCard} />)
    expect(screen.getByText('客户经理工作台')).toBeInTheDocument()
  })

  it('renders system type badge', () => {
    render(<SystemCard {...mockCard} />)
    expect(screen.getByText('前台系统')).toBeInTheDocument()
  })

  it('renders description', () => {
    render(<SystemCard {...mockCard} />)
    expect(screen.getByText(/材料录入时即完成智能校验/)).toBeInTheDocument()
  })

  it('renders enabled button with "进入系统" text', () => {
    render(<SystemCard {...mockCard} />)
    const button = screen.getByRole('button', { name: /进入系统/i })
    expect(button).toBeInTheDocument()
    expect(button).not.toBeDisabled()
  })

  it('renders disabled button with "待开放" text', () => {
    render(<SystemCard {...mockCard} disabled={true} />)
    const button = screen.getByRole('button', { name: /待开放/i })
    expect(button).toBeInTheDocument()
    expect(button).toBeDisabled()
  })

  it('calls router.push and setCurrentUser on button click', () => {
    const mockPush = vi.fn()
    const mockSetCurrentUser = vi.fn()

    vi.mocked(useRouter).mockReturnValue({ push: mockPush } as ReturnType<typeof useRouter>)
    vi.mocked(useAuthStore).mockReturnValue({ setCurrentUser: mockSetCurrentUser } as ReturnType<typeof useAuthStore>)

    render(<SystemCard {...mockCard} />)

    const button = screen.getByRole('button', { name: /进入系统/i })
    fireEvent.click(button)

    // 组件按 roleSwitch 名查找 demoUsers 并调用 setCurrentUser(用户对象)
    expect(mockSetCurrentUser).toHaveBeenCalledTimes(1)
    const calledUser = mockSetCurrentUser.mock.calls[0][0] as { name: string }
    expect(calledUser.name).toBe('MJU')
    expect(mockPush).toHaveBeenCalledWith('/material-upload')
  })

  it('opens external URL in new window', () => {
    const mockOpen = vi.spyOn(window, 'open').mockImplementation()

    render(<SystemCard
      {...mockCard}
      route={null}
      externalUrl="__YOUR_BASE_URL__"
      roleSwitch={null}
    />)

    const button = screen.getByRole('button', { name: /进入系统/i })
    fireEvent.click(button)

    expect(mockOpen).toHaveBeenCalledWith('__YOUR_BASE_URL__', '_blank', 'noopener,noreferrer')
  })

  it('does not trigger actions when disabled', () => {
    const mockPush = vi.fn()
    vi.mocked(useRouter).mockReturnValue({ push: mockPush } as ReturnType<typeof useRouter>)

    render(<SystemCard {...mockCard} disabled={true} />)

    const button = screen.getByRole('button', { name: /待开放/i })
    fireEvent.click(button)

    expect(mockPush).not.toHaveBeenCalled()
  })

  describe('Design Specification Validation', () => {
    it('should use rounded-xl border radius', () => {
      const { container } = render(<SystemCard {...mockCard} />)
      const card = container.querySelector('article')
      expect(card).toHaveClass('rounded-xl')
    })

    it('should have hover effects', () => {
      const { container } = render(<SystemCard {...mockCard} />)
      const card = container.querySelector('article')
      expect(card).toHaveClass('hover:shadow-lg', 'hover:-translate-y-0.5')
    })

    it('should not have hover effects when disabled', () => {
      const { container } = render(<SystemCard {...mockCard} disabled={true} />)
      const card = container.querySelector('article')
      expect(card?.className).not.toContain('hover:shadow-lg')
    })

    it('should have transition animation', () => {
      const { container } = render(<SystemCard {...mockCard} />)
      const card = container.querySelector('article')
      expect(card).toHaveClass('transition-all', 'duration-200')
    })
  })
})
