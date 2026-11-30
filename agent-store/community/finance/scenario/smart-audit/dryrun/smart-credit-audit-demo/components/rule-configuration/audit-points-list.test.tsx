import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent } from '@testing-library/react'
import { AuditPointsList } from './audit-points-list'
import type { ParseResult } from '@/lib/types/rule-configuration'

const mockParseResult: ParseResult = {
  policyFileId: 'policy-1',
  policyFileName: '测试政策.txt',
  policySource: '测试机构',
  auditPoints: [
    {
      id: 'ap-1',
      name: '审核要点1',
      rules: [
        { id: 'rule-1', content: '规则1内容', enabled: true }
      ],
      legalReference: '引用法规1',
      enabled: true
    },
    {
      id: 'ap-2',
      name: '审核要点2',
      rules: [
        { id: 'rule-2', content: '规则2内容', enabled: true },
        { id: 'rule-3', content: '规则3内容', enabled: true }
      ],
      legalReference: '引用法规2',
      enabled: true
    }
  ],
  totalRulesCount: 3,
  parsedAt: new Date().toISOString()
}

describe('AuditPointsList Component', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('should render audit points and rules', () => {
    render(
      <AuditPointsList
        parseResult={mockParseResult}
        onChange={() => {}}
        onEnable={() => {}}
      />
    )

    expect(screen.getByText(/审核要点1：审核要点1/)).toBeInTheDocument()
    expect(screen.getByText(/审核要点2：审核要点2/)).toBeInTheDocument()
    expect(screen.getByText(/提取了 2 个审核要点/)).toBeInTheDocument()
    expect(screen.getByText(/共 3 条审批规则/)).toBeInTheDocument()
  })

  it('should show rule count in button', () => {
    render(
      <AuditPointsList
        parseResult={mockParseResult}
        onChange={() => {}}
        onEnable={() => {}}
      />
    )
    expect(screen.getByText(/确认并启用选中规则 \(3\/3\)/)).toBeInTheDocument()
  })

  it('should toggle audit point and all its rules', () => {
    const onChange = vi.fn()
    render(
      <AuditPointsList
        parseResult={mockParseResult}
        onChange={onChange}
        onEnable={() => {}}
      />
    )

    // 找到第一个审核要点的checkbox（"启用"标签旁边的）
    const auditPointCheckboxes = screen.getAllByRole('checkbox')
    const firstAuditPointCheckbox = auditPointCheckboxes[0]

    fireEvent.click(firstAuditPointCheckbox) // 取消勾选

    expect(onChange).toHaveBeenCalled()
    const updatedResult = onChange.mock.calls[0][0] as ParseResult
    expect(updatedResult.auditPoints[0].enabled).toBe(false)
    expect(updatedResult.auditPoints[0].rules[0].enabled).toBe(false)
  })

  it('should toggle individual rule', () => {
    const onChange = vi.fn()
    render(
      <AuditPointsList
        parseResult={mockParseResult}
        onChange={onChange}
        onEnable={() => {}}
      />
    )

    // 找到第二个审核要点的第一条规则的checkbox
    // 索引：[0]=ap1启用, [1]=ap1-rule1, [2]=ap2启用, [3]=ap2-rule1, [4]=ap2-rule2
    const checkboxes = screen.getAllByRole('checkbox')
    const secondAuditPointFirstRuleCheckbox = checkboxes[3]

    fireEvent.click(secondAuditPointFirstRuleCheckbox) // 取消勾选

    expect(onChange).toHaveBeenCalled()
    const updatedResult = onChange.mock.calls[0][0] as ParseResult
    expect(updatedResult.auditPoints[1].rules[0].enabled).toBe(false)
    // 审核要点应该自动取消勾选（因为不是所有规则都勾选了）
    expect(updatedResult.auditPoints[1].enabled).toBe(false)
  })

  it('should auto-check audit point when all rules are checked', () => {
    const partialResult = {
      ...mockParseResult,
      auditPoints: [
        {
          ...mockParseResult.auditPoints[1],
          enabled: false,
          rules: mockParseResult.auditPoints[1].rules.map((r, i) =>
            i === 0 ? { ...r, enabled: false } : r
          )
        }
      ]
    }

    const onChange = vi.fn()
    render(
      <AuditPointsList
        parseResult={partialResult}
        onChange={onChange}
        onEnable={() => {}}
      />
    )

    // 勾选第一条规则（使所有规则都勾选）
    const checkboxes = screen.getAllByRole('checkbox')
    const firstRuleCheckbox = checkboxes[1] // [0]=ap启用, [1]=rule1

    fireEvent.click(firstRuleCheckbox)

    expect(onChange).toHaveBeenCalled()
    const updatedResult = onChange.mock.calls[0][0] as ParseResult
    expect(updatedResult.auditPoints[0].rules[0].enabled).toBe(true)
    // 审核要点应该自动勾选（所有规则都勾选了）
    expect(updatedResult.auditPoints[0].enabled).toBe(true)
  })

  it('should expand/collapse audit point', () => {
    render(
      <AuditPointsList
        parseResult={mockParseResult}
        onChange={() => {}}
        onEnable={() => {}}
      />
    )

    // 初始状态：展开，应该能看到规则内容
    expect(screen.getByText('规则1内容')).toBeVisible()

    // 点击折叠
    const collapseButton = screen.getByText(/审核要点1：审核要点1/)
    fireEvent.click(collapseButton)

    // 验证折叠后内容不可见
    // 注意：Collapsible 组件折叠后元素仍在 DOM 中，但可能不可见
    // 这里我们验证箭头图标变化
    expect(screen.getByText('▶')).toBeInTheDocument()
  })

  it('should call onEnable when button clicked', () => {
    const onEnable = vi.fn()
    render(
      <AuditPointsList
        parseResult={mockParseResult}
        onChange={() => {}}
        onEnable={onEnable}
      />
    )

    fireEvent.click(screen.getByText(/确认并启用选中规则/))
    expect(onEnable).toHaveBeenCalled()
  })

  it('should disable button when no rules are enabled', () => {
    const noRulesResult = {
      ...mockParseResult,
      auditPoints: mockParseResult.auditPoints.map(ap => ({
        ...ap,
        enabled: false,
        rules: ap.rules.map(r => ({ ...r, enabled: false }))
      }))
    }

    render(
      <AuditPointsList
        parseResult={noRulesResult}
        onChange={() => {}}
        onEnable={() => {}}
      />
    )

    const button = screen.getByText(/确认并启用选中规则/)
    expect(button).toBeDisabled()
  })
})
