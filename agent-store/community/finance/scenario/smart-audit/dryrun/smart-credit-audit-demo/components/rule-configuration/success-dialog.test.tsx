import { describe, it, expect, vi } from 'vitest'
import { render, screen, fireEvent } from '@testing-library/react'
import { SuccessDialog } from './success-dialog'
import type { EnableResult } from '@/lib/types/rule-configuration'

const mockResult: EnableResult = {
  policySource: '《关于实施中小微企业贷款贴息政策的通知》',
  enabledAt: '2026-01-28T15:30:22.000Z',
  operator: '业务专家 - 员工甲',
  auditPointsCount: 2,
  rulesCount: 3,
  applicableScope: '企业贷款 - 中小微企业贴息贷款'
}

describe('SuccessDialog Component', () => {
  it('should not render when closed', () => {
    const { container } = render(
      <SuccessDialog open={false} result={mockResult} onClose={() => {}} />
    )
    expect(container.querySelector('[role="dialog"]')).not.toBeInTheDocument()
  })

  it('should render success information when open', () => {
    render(<SuccessDialog open={true} result={mockResult} onClose={() => {}} />)

    expect(screen.getByText('✅ 规则启用成功')).toBeInTheDocument()
    expect(screen.getByText(/关于实施中小微企业贷款贴息政策的通知/)).toBeInTheDocument()
    expect(screen.getByText('业务专家 - 员工甲')).toBeInTheDocument()
  })

  it('should display formatted date time', () => {
    render(<SuccessDialog open={true} result={mockResult} onClose={() => {}} />)

    // 验证日期格式：应该包含年月日时分秒
    const dateText = screen.getByText(/2026/).textContent
    expect(dateText).toMatch(/2026/)
    expect(dateText).toMatch(/01/)
    expect(dateText).toMatch(/28/)
  })

  it('should display rule summary', () => {
    render(<SuccessDialog open={true} result={mockResult} onClose={() => {}} />)

    expect(screen.getByText(/审核要点：2 个/)).toBeInTheDocument()
    expect(screen.getByText(/审批规则：3 条/)).toBeInTheDocument()
    expect(screen.getByText(/企业贷款 - 中小微企业贴息贷款/)).toBeInTheDocument()
  })

  it('should display applicable scope', () => {
    render(<SuccessDialog open={true} result={mockResult} onClose={() => {}} />)

    expect(screen.getByText(/适用范围：/)).toBeInTheDocument()
    expect(screen.getByText('企业贷款 - 中小微企业贴息贷款')).toBeInTheDocument()
  })

  it('should call onClose when button clicked', () => {
    const onClose = vi.fn()
    render(<SuccessDialog open={true} result={mockResult} onClose={onClose} />)

    fireEvent.click(screen.getByText('返回工作台'))
    expect(onClose).toHaveBeenCalled()
  })

  it('should return null when result is null', () => {
    const { container } = render(
      <SuccessDialog open={true} result={null} onClose={() => {}} />
    )
    expect(container.firstChild).toBeNull()
  })

  it('should display summary card with border', () => {
    render(<SuccessDialog open={true} result={mockResult} onClose={() => {}} />)

    expect(screen.getByText('📋 已启用规则汇总')).toBeInTheDocument()
    // 验证卡片包含所有信息
    const summaryCard = screen.getByText('📋 已启用规则汇总').closest('div')
    expect(summaryCard).toBeInTheDocument()
    expect(summaryCard).toHaveTextContent('审核要点：2 个')
    expect(summaryCard).toHaveTextContent('审批规则：3 条')
  })
})
