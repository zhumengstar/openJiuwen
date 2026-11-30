/**
 * Exception Rule Card Component Tests
 *
 * Following TDD Red-Green-Refactor cycle
 */

import { describe, it, expect } from 'vitest'
import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { ExceptionRuleCard } from '@/components/credit-approval/exception-rule-card'
import type { ExceptionRule } from '@/types/credit-approval'

describe('ExceptionRuleCard', () => {
  const mockExceptionWithDataComparison: ExceptionRule = {
    rule_id: 'audit_rule1',
    severity: '严重',
    audit_point: '收入验证',
    rule_description:
      '交叉比对收入证明、流水明细及个税完税证明，三者应该基本一致。如发现数据钩稽关系不符（如收入证明金额远高于流水金额，或个税与收入证明金额严重偏离），判定为异常。',
    conclusion: '异常：数据钩稽关系不符，存在重大造假嫌疑',
    reason:
      '1. 收入与个税测算严重偏离：收入证明显示年薪 410,671 元，但个税完税证明显示实缴税额 19,823.84 元，反推年收入应在 15 万元左右，差额超过 26 万元。\n2. 发放主体不一致：收入证明显示为示例贸易有限公司，流水实际入账显示为示例贸易B有限公司，无法匹配。',
    reference: [
      '收入证明：示例贸易有限公司，月薪34,222.58元，年薪410,671元',
      '流水：2023-09-23入账34,223元，付款方为示例贸易B有限公司，备注工资绩效',
      '个税：2024年度实缴税额19,823.84元',
    ],
    legal_basis:
      '《个人贷款管理办法》第15条第（二）项：调查借款人收入情况；第16条：贷款调查应以现场实地调查与非现场间接调查相结合的形式开展',
    data_comparison: [
      {
        source: '收入证明',
        amount: '410,671元/年',
        issuer: '示例贸易有限公司',
        credibility: '低（企业自行出具）',
      },
      {
        source: '银行流水',
        amount: '34,223元（单笔）',
        issuer: '示例贸易B有限公司',
        credibility: '中（银行记录）',
      },
      {
        source: '个税完税证明',
        amount: '~150,000元（反推）',
        issuer: '税务机关',
        credibility: '高（国家机关出具）',
      },
    ],
  }

  const mockExceptionWithoutDataComparison: ExceptionRule = {
    rule_id: 'audit_rule2',
    severity: '严重',
    audit_point: '收入验证',
    rule_description:
      '依据凭证公信力等级，对差异化数据进行定性处理，以税务/社保数据为准',
    conclusion: '异常：以个税证明为准，认定收入证明不可信',
    reason:
      '国家税务机关出具的个税完税证明公信力优于企业自行出具的收入证明。鉴于金额差异巨大且发放主体无法匹配，判定申请人收入水平不实。',
    reference: [
      '收入证明：示例贸易有限公司，月薪34,222.58元，年薪410,671元',
      '流水：2023-09-23入账34,223元，付款方为示例贸易B有限公司，备注工资绩效',
      '个税：2024年度实缴税额19,823.84元',
    ],
    legal_basis: '《个人贷款管理办法》第15条第（二）项：调查借款人收入情况；第16条：贷款调查应以现场实地调查与非现场间接调查相结合的形式开展',
  }

  describe('Visual Design - Red Highlight', () => {
    it('should have red border and red background', () => {
      const { container } = render(
        <ExceptionRuleCard data={mockExceptionWithDataComparison} />
      )

      // Should have red border and background
      const card = container.firstChild as HTMLElement
      expect(card).toHaveClass('border-2', 'border-red-500', 'bg-white')
    })

    it('should display severity badge with red background', () => {
      render(<ExceptionRuleCard data={mockExceptionWithDataComparison} />)

      // Should show severity badge "⛔ 严重异常"
      const badge = screen.getByText(/严重异常/)
      expect(badge).toBeInTheDocument()
      expect(badge).toHaveClass('bg-red-600', 'text-white')
    })

    it('should display audit point label', () => {
      render(<ExceptionRuleCard data={mockExceptionWithDataComparison} />)

      // Should show audit point "审核要点：收入验证"
      expect(screen.getByText(/审核要点：收入验证/)).toBeInTheDocument()
    })
  })

  describe('Conclusion Highlight Box', () => {
    it('should display conclusion in red highlight box with AI indicator', () => {
      render(<ExceptionRuleCard data={mockExceptionWithDataComparison} />)

      // Should show "🚨 AI判定结论：" prefix
      expect(screen.getByText(/🚨 AI判定结论/)).toBeInTheDocument()

      // Should show the actual conclusion
      expect(
        screen.getByText(/数据钩稽关系不符，存在重大造假嫌疑/)
      ).toBeInTheDocument()

      // The conclusion box should have red background and white text
      const conclusionBox = screen.getByText(/🚨 AI判定结论/).closest('div')
      expect(conclusionBox).toHaveClass('bg-red-600', 'text-white')
    })
  })

  describe('Data Comparison Table', () => {
    it('should display data comparison table when data_comparison exists', () => {
      render(<ExceptionRuleCard data={mockExceptionWithDataComparison} />)

      // Should show table title
      expect(screen.getByText(/数据对比分析/)).toBeInTheDocument()

      // Should show table headers (4 columns)
      expect(screen.getByText('数据来源')).toBeInTheDocument()
      expect(screen.getByText('年收入')).toBeInTheDocument()
      expect(screen.getByText('发放单位')).toBeInTheDocument()
      expect(screen.getByText('公信力等级')).toBeInTheDocument()

      // Should show data rows
      expect(screen.getByText('收入证明')).toBeInTheDocument()
      expect(screen.getByText('410,671元/年')).toBeInTheDocument()
      expect(screen.getByText('示例贸易有限公司')).toBeInTheDocument()
      expect(screen.getByText('低（企业自行出具）')).toBeInTheDocument()

      expect(screen.getByText('银行流水')).toBeInTheDocument()
      expect(screen.getByText('34,223元（单笔）')).toBeInTheDocument()
      expect(screen.getByText('示例贸易B有限公司')).toBeInTheDocument()
      expect(screen.getByText('中（银行记录）')).toBeInTheDocument()

      expect(screen.getByText('个税完税证明')).toBeInTheDocument()
      expect(screen.getByText('~150,000元（反推）')).toBeInTheDocument()
      expect(screen.getByText('税务机关')).toBeInTheDocument()
      expect(screen.getByText('高（国家机关出具）')).toBeInTheDocument()
    })

    it('should not display data comparison table when data_comparison is undefined', () => {
      render(<ExceptionRuleCard data={mockExceptionWithoutDataComparison} />)

      // Should NOT show table
      expect(screen.queryByText(/数据对比分析/)).not.toBeInTheDocument()
      expect(screen.queryByText('数据来源')).not.toBeInTheDocument()
    })
  })

  describe('Collapsible Sections', () => {
    it('should toggle reference section visibility', async () => {
      const user = userEvent.setup()
      render(<ExceptionRuleCard data={mockExceptionWithDataComparison} />)

      // Initially, reference should be collapsed (hidden)
      const referenceButton = screen.getByRole('button', {
        name: /引用凭证/,
      })
      expect(referenceButton).toBeInTheDocument()

      // Reference content should not be visible initially
      expect(
        screen.queryByText(/示例贸易有限公司，月薪34,222.58元/)
      ).not.toBeInTheDocument()

      // Click to expand
      await user.click(referenceButton)

      // Reference content should now be visible
      expect(
        screen.getByText(/示例贸易有限公司，月薪34,222.58元/)
      ).toBeInTheDocument()

      // Click again to collapse
      await user.click(referenceButton)

      // Reference content should be hidden again
      expect(
        screen.queryByText(/示例贸易有限公司，月薪34,222.58元/)
      ).not.toBeInTheDocument()
    })

    it('should toggle legal basis section visibility', async () => {
      const user = userEvent.setup()
      render(<ExceptionRuleCard data={mockExceptionWithDataComparison} />)

      // Initially, legal basis should be collapsed (hidden)
      const legalBasisButton = screen.getByRole('button', {
        name: /法规依据/,
      })
      expect(legalBasisButton).toBeInTheDocument()

      // Legal basis content should not be visible initially
      expect(
        screen.queryByText(/个人贷款管理办法/)
      ).not.toBeInTheDocument()

      // Click to expand
      await user.click(legalBasisButton)

      // Legal basis content should now be visible
      expect(screen.getByText(/个人贷款管理办法/)).toBeInTheDocument()

      // Click again to collapse
      await user.click(legalBasisButton)

      // Legal basis content should be hidden again
      expect(
        screen.queryByText(/个人贷款管理办法/)
      ).not.toBeInTheDocument()
    })
  })

  describe('Content Display', () => {
    it('should display rule description', () => {
      render(<ExceptionRuleCard data={mockExceptionWithDataComparison} />)

      expect(
        screen.getByText(/交叉比对收入证明、流水明细及个税完税证明/)
      ).toBeInTheDocument()
    })

    it('should display judgment reason', () => {
      render(<ExceptionRuleCard data={mockExceptionWithDataComparison} />)

      expect(screen.getByText(/判定理由/)).toBeInTheDocument()
      expect(
        screen.getByText(/收入与个税测算严重偏离/)
      ).toBeInTheDocument()
    })

    it('should handle reference as array', () => {
      render(<ExceptionRuleCard data={mockExceptionWithDataComparison} />)

      const referenceButton = screen.getByRole('button', {
        name: /引用凭证/,
      })
      expect(referenceButton).toBeInTheDocument()
    })

    it('should handle reference as string', async () => {
      const user = userEvent.setup()
      const mockWithStringReference: ExceptionRule = {
        ...mockExceptionWithDataComparison,
        reference: '收入证明、银行流水、个税完税证明',
      }

      render(<ExceptionRuleCard data={mockWithStringReference} />)

      const referenceButton = screen.getByRole('button', {
        name: /引用凭证/,
      })

      // Click to expand
      await user.click(referenceButton)

      // Should show string content
      expect(
        screen.getByText(/收入证明、银行流水、个税完税证明/)
      ).toBeInTheDocument()
    })
  })
})
