import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen } from '@testing-library/react'
import HomePage from '@/app/page'

// Mock Next.js router
vi.mock('next/navigation', () => ({
  useRouter: () => ({
    push: vi.fn(),
    replace: vi.fn(),
    back: vi.fn(),
  }),
  usePathname: () => '/',
}))

// Mock auth store
vi.mock('@/lib/stores/auth-store', () => ({
  useAuthStore: () => ({
    currentRole: 'admin',
    switchRole: vi.fn(),
  }),
}))

describe('HomePage Integration', () => {
  it('应该渲染完整的首页', () => {
    render(<HomePage />)

    // 验证标题区
    expect(screen.getByText('智能信贷审核系统')).toBeInTheDocument()
    expect(screen.getByText('从材料录入到审批完成，AI全程护航')).toBeInTheDocument()

    // 验证四大 AI 能力区（新版文案）
    expect(screen.getByText('AI辅助录入')).toBeInTheDocument()
    expect(screen.getByText('AI预审')).toBeInTheDocument()
    expect(screen.getByText('AI辅助审核')).toBeInTheDocument()
    expect(screen.getByText('AI规则生成')).toBeInTheDocument()

    // 验证核心数据亮点
    expect(screen.getByText(/减少90%人工录入工作量/)).toBeInTheDocument()
    expect(screen.getByText(/打回率从50%/)).toBeInTheDocument()
    expect(screen.getByText(/从3天降至1小时/)).toBeInTheDocument()
  })

  it('应该渲染管理员标识', () => {
    render(<HomePage />)
    expect(screen.getByText('系统管理员')).toBeInTheDocument()
  })

  it('应该渲染工作台选择区', () => {
    render(<HomePage />)
    expect(screen.getByText(/选择您的工作台/)).toBeInTheDocument()
  })

  it('应该按正确顺序渲染页面区域', () => {
    const { container } = render(<HomePage />)
    const sections = container.querySelectorAll('section')

    // 至少应该有标题区和能力区
    expect(sections.length).toBeGreaterThanOrEqual(2)
  })

  it('应该渲染能力区技术要点', () => {
    render(<HomePage />)

    // AI辅助录入要点
    expect(screen.getByText(/多模态增强AI/)).toBeInTheDocument()

    // AI预审要点
    expect(screen.getByText(/资料退回率直降30%/)).toBeInTheDocument()

    // AI辅助审核要点
    expect(screen.getByText(/大模型深度推理/)).toBeInTheDocument()

    // AI规则生成要点
    expect(screen.getByText(/政策文档一键解析/)).toBeInTheDocument()
  })
  it('应该渲染工作台卡片', () => {
    render(<HomePage />)

    expect(screen.getByText('客户经理工作台')).toBeInTheDocument()
    expect(screen.getByText('审核专员工作台')).toBeInTheDocument()
    expect(screen.getByText('业务专家工作台')).toBeInTheDocument()
    expect(screen.getByText('智能体平台')).toBeInTheDocument()
  })

  it('应该渲染卡片分类标签', () => {
    render(<HomePage />)

    // 前台/中台/后台系统分类
    const frontendBadges = screen.getAllByText('前台系统')
    expect(frontendBadges.length).toBeGreaterThanOrEqual(3)
  })
  it('应该有正确的背景颜色', () => {
    const { container } = render(<HomePage />)
    const mainDiv = container.firstChild as HTMLElement
    expect(mainDiv).toHaveClass('min-h-screen', 'bg-background')
  })
})
