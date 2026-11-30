/**
 * Unit tests for PassedRuleGroup component
 *
 * Tests the collapsible display of passed rules grouped by audit point.
 *
 * @group unit
 * @group credit-approval
 */

import { describe, it, expect } from 'vitest'
import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { PassedRuleGroup } from '@/components/credit-approval/passed-rule-group'
import type { PassedRuleGroup as PassedRuleGroupType } from '@/types/credit-approval'

describe('PassedRuleGroup', () => {
  const mockGroup: PassedRuleGroupType = {
    auditPoint: '借款人主体资格核实',
    totalRules: 2,
    passedRules: 2,
    rules: [
      {
        rule_id: 'audit_rule1',
        rule_description: '核对身份证姓名、号码与户口本、结婚证、申请表是否完全一致。',
        conclusion: '通过',
        reason: '申请人客户甲的姓名与公民身份号码在所有提供的凭证文件中完全一致。',
        reference: [
          '1. 身份证（人像面）：姓名"客户甲"，公民身份号码"000000********0000"。',
          '2. 户口本（本人页）：姓名"客户甲"，公民身份证件编号"000000********0000"。',
          '3. 结婚证：女方姓名"客户甲"，女方身份证件号"000000********0000"。',
          '4. 贷款申请表：申请人姓名"客户甲"，证件号码"000000********0000"。',
        ],
        legal_basis:
          '《办法》第十二条第（一）项，借款人为具有完全民事行为能力的中华人民共和国公民或符合国家有关规定的境外自然人；',
      },
      {
        rule_id: 'audit_rule2',
        rule_description: '确认申请人为完全民事行为能力人（通常依据年龄判断）。',
        conclusion: '通过',
        reason: '申请人出生于1999年12月22日，至申请日期2025年3月21日已年满18周岁，为完全民事行为能力人。',
        reference: [
          '1. 身份证（人像面）：出生"1999 年 12 月 22 日"。',
          '2. 户口本（本人页）：出生日期"1999年12月22日"。',
          '3. 贷款申请表：申请日期"2025年3月21日"。',
        ],
        legal_basis:
          '《办法》第十二条第（一）项，借款人为具有完全民事行为能力的中华人民共和国公民或符合国家有关规定的境外自然人；',
      },
    ],
  }

  it('should display group title and pass count', () => {
    render(<PassedRuleGroup group={mockGroup} />)

    // Should show audit point and pass count
    expect(screen.getByText(/借款人主体资格核实/)).toBeInTheDocument()
    expect(screen.getByText(/2\/2 通过/)).toBeInTheDocument()
  })

  it('should be collapsed by default', () => {
    render(<PassedRuleGroup group={mockGroup} />)

    // Rule descriptions should not be visible when collapsed
    expect(
      screen.queryByText(/核对身份证姓名、号码与户口本、结婚证、申请表是否完全一致/)
    ).not.toBeInTheDocument()
  })

  it('should expand when title is clicked', async () => {
    const user = userEvent.setup()
    render(<PassedRuleGroup group={mockGroup} />)

    // Click the group title to expand
    const groupButton = screen.getByRole('button', { name: /借款人主体资格核实/ })
    await user.click(groupButton)

    // Rule descriptions should now be visible
    expect(
      screen.getByText(/核对身份证姓名、号码与户口本、结婚证、申请表是否完全一致/)
    ).toBeInTheDocument()
    expect(screen.getByText(/确认申请人为完全民事行为能力人/)).toBeInTheDocument()
  })

  it('should collapse when title is clicked again', async () => {
    const user = userEvent.setup()
    render(<PassedRuleGroup group={mockGroup} />)

    const groupButton = screen.getByRole('button', { name: /借款人主体资格核实/ })

    // Expand
    await user.click(groupButton)
    expect(
      screen.getByText(/核对身份证姓名、号码与户口本、结婚证、申请表是否完全一致/)
    ).toBeInTheDocument()

    // Collapse
    await user.click(groupButton)
    expect(
      screen.queryByText(/核对身份证姓名、号码与户口本、结婚证、申请表是否完全一致/)
    ).not.toBeInTheDocument()
  })

  it('should display all rule details when expanded', async () => {
    const user = userEvent.setup()
    render(<PassedRuleGroup group={mockGroup} />)

    // Expand
    const groupButton = screen.getByRole('button', { name: /借款人主体资格核实/ })
    await user.click(groupButton)

    // Check first rule
    expect(screen.getAllByText(/结论：通过/).length).toBeGreaterThan(0)
    expect(
      screen.getByText(/申请人客户甲的姓名与公民身份号码在所有提供的凭证文件中完全一致/)
    ).toBeInTheDocument()

    // Check second rule
    expect(
      screen.getByText(/申请人出生于1999年12月22日，至申请日期2025年3月21日已年满18周岁/)
    ).toBeInTheDocument()
  })

  it('should display reference as array when expanded', async () => {
    const user = userEvent.setup()
    render(<PassedRuleGroup group={mockGroup} />)

    // Expand group
    const groupButton = screen.getByRole('button', { name: /借款人主体资格核实/ })
    await user.click(groupButton)

    // Expand first rule's reference section
    const referenceButtons = screen.getAllByRole('button', { name: /引用凭证/ })
    await user.click(referenceButtons[0])

    // Check reference items are displayed as list
    expect(screen.getByText(/身份证（人像面）：姓名"客户甲"/)).toBeInTheDocument()
    expect(screen.getByText(/户口本（本人页）/)).toBeInTheDocument()
    expect(screen.getByText(/结婚证：女方姓名"客户甲"/)).toBeInTheDocument()
  })

  it('should display legal basis when expanded', async () => {
    const user = userEvent.setup()
    render(<PassedRuleGroup group={mockGroup} />)

    // Expand group
    const groupButton = screen.getByRole('button', { name: /借款人主体资格核实/ })
    await user.click(groupButton)

    // Expand first rule's legal basis
    const legalBasisButtons = screen.getAllByRole('button', { name: /法规依据/ })
    await user.click(legalBasisButtons[0])

    // Check legal basis is displayed
    expect(screen.getByText(/《办法》第十二条第（一）项/)).toBeInTheDocument()
  })
})
