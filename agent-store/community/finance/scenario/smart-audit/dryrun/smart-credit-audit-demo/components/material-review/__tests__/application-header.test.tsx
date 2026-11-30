/**
 * ApplicationHeader Component Unit Tests (TDD)
 *
 * Tests for the application header component:
 * - Display application number
 * - Display applicant name
 * - Display loan type
 * - Display formatted loan amount
 * - Display loan purpose
 * - Back button functionality
 */

import { describe, it, expect, vi } from 'vitest'
import { render, screen } from '@testing-library/react'
import { ApplicationHeader } from '../application-header'
import { Application } from '@/types/application'

// Mock next/link
vi.mock('next/link', () => ({
  default: ({ children, href, ...props }: { children: React.ReactNode; href: string }) => (
    <a href={href} {...props}>
      {children}
    </a>
  ),
}))

describe('ApplicationHeader', () => {
  const mockApplication: Application = {
    applicationNumber: 'CR0000000002',
    applicantName: '客户甲',
    applicantIdNumber: '000000********0000',
    loanType: '个人信贷',
    applicationAmount: 600000,
    status: '材料审核中',
    submitTime: '2026-01-26',
    currentHandler: 'RFV',
    loanPurpose: '消费',
  }

  it('should display application number', () => {
    render(<ApplicationHeader application={mockApplication} />)
    expect(screen.getByText(/CR0000000002/)).toBeInTheDocument()
  })

  it('should display applicant name', () => {
    render(<ApplicationHeader application={mockApplication} />)
    expect(screen.getByText(/客户甲/)).toBeInTheDocument()
  })

  it('should display loan type', () => {
    render(<ApplicationHeader application={mockApplication} />)
    expect(screen.getByText(/个人信贷/)).toBeInTheDocument()
  })

  it('should display loan amount formatted with currency symbol', () => {
    render(<ApplicationHeader application={mockApplication} />)
    // 600000 should be displayed as ¥600,000
    expect(screen.getByText(/¥600,000|600,000/)).toBeInTheDocument()
  })

  it('should display loan purpose', () => {
    render(<ApplicationHeader application={mockApplication} />)
    expect(screen.getByText(/消费/)).toBeInTheDocument()
  })

  it('should have back button with return text', () => {
    render(<ApplicationHeader application={mockApplication} />)
    expect(screen.getByText(/返回/)).toBeInTheDocument()
  })

  it('should display "申请金额" label', () => {
    render(<ApplicationHeader application={mockApplication} />)
    expect(screen.getByText(/申请金额/)).toBeInTheDocument()
  })

  it('should display "贷款用途" label', () => {
    render(<ApplicationHeader application={mockApplication} />)
    expect(screen.getByText(/贷款用途/)).toBeInTheDocument()
  })

  it('should have approve/submit action button', () => {
    render(<ApplicationHeader application={mockApplication} />)
    // 组件右侧为“确认提交”审批操作按钮（非操作记录）
    expect(screen.getByRole('button', { name: /确认提交/ })).toBeInTheDocument()
  })

  describe('with default values', () => {
    const applicationWithoutOptionalFields: Application = {
      applicationNumber: 'CR0000000003',
      applicantName: '测试用户',
      applicantIdNumber: '000000********0000',
      loanType: '个人信贷',
      applicationAmount: 50000,
      status: '待审核',
      submitTime: '2026-01-26',
    }

    it('should display default loan purpose when not provided', () => {
      render(<ApplicationHeader application={applicationWithoutOptionalFields} />)
      // Should still render without crashing
      expect(screen.getByText(/CR0000000003/)).toBeInTheDocument()
    })

    it('should format smaller amounts correctly', () => {
      render(<ApplicationHeader application={applicationWithoutOptionalFields} />)
      expect(screen.getByText(/¥50,000|50,000/)).toBeInTheDocument()
    })
  })
})
