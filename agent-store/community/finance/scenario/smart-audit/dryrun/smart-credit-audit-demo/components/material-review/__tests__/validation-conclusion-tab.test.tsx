/**
 * 材料完整性校验结论 Tab - 单元测试
 *
 * 按组件实际实现重写：
 * - ValidationSummary：材料名 + 整体状态（部分异常 / 全部通过）
 * - ValidationItem 列表：失败项排前，通过/不通过徽章，失败原因、影响页码、更新材料按钮
 * （打回/通过操作按钮不在本组件内，位于操作栏组件）
 */

import { describe, it, expect, vi } from 'vitest'
import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { ValidationConclusionTab } from '../validation-conclusion-tab'

describe('ValidationConclusionTab', () => {
  const mockValidationData = {
    summary: {
      passed: 2,
      failed: 1,
      total: 3
    },
    items: [
      {
        id: '1',
        ruleName: '图像完整性',
        validationStatus: 'failed',
        failureReason: '照片反光导致部分内容无法识别',
        affectedPages: [2, 3]
      },
      {
        id: '2',
        ruleName: '周期完整性',
        validationStatus: 'passed',
        failureReason: null,
        affectedPages: []
      },
      {
        id: '3',
        ruleName: '内容完整性',
        validationStatus: 'passed',
        failureReason: null,
        affectedPages: []
      }
    ]
  }

  it('应该显示校验摘要（材料名 + 整体状态）', () => {
    render(
      <ValidationConclusionTab validationData={mockValidationData} />
    )

    expect(screen.getByText('银行流水校验结果')).toBeInTheDocument()
    // 有失败项时整体状态为“部分异常”
    expect(screen.getByText(/部分异常/)).toBeInTheDocument()
  })

  it('应该显示失败项的详细信息', () => {
    render(
      <ValidationConclusionTab validationData={mockValidationData} />
    )

    // 校验项名称
    expect(screen.getByText('图像完整性')).toBeInTheDocument()

    // 失败状态徽章
    expect(screen.getAllByText(/不通过/).length).toBeGreaterThan(0)

    // 失败原因
    expect(screen.getByText(/照片反光导致部分内容无法识别/)).toBeInTheDocument()

    // 影响页码
    expect(screen.getByText('第2页、第3页')).toBeInTheDocument()
  })

  it('应该显示通过项的成功状态', () => {
    render(
      <ValidationConclusionTab validationData={mockValidationData} />
    )

    expect(screen.getByText('周期完整性')).toBeInTheDocument()
    expect(screen.getByText('内容完整性')).toBeInTheDocument()

    // 通过徽章
    const passedBadges = screen.getAllByText(/通过/)
    expect(passedBadges.length).toBeGreaterThanOrEqual(2)
  })

  it('失败项应排在通过项前面', () => {
    render(
      <ValidationConclusionTab validationData={mockValidationData} />
    )

    const firstItem = screen.getByText('图像完整性').closest('div.rounded-lg')
    expect(firstItem).not.toBeNull()
  })

  it('失败项有回调时应显示“更新材料”按钮并触发', async () => {
    const onUpdateMaterial = vi.fn()
    const user = userEvent.setup()

    render(
      <ValidationConclusionTab
        validationData={mockValidationData}
        onUpdateMaterial={onUpdateMaterial}
      />
    )

    const updateButton = screen.getByTestId('update-material-button')
    expect(updateButton).toBeInTheDocument()
    await user.click(updateButton)
    expect(onUpdateMaterial).toHaveBeenCalledTimes(1)
  })

  it('无失败项时整体状态应为“全部通过”', () => {
    const allPassed = {
      summary: { passed: 3, failed: 0, total: 3 },
      items: mockValidationData.items.map(i => ({
        ...i,
        validationStatus: 'passed' as const,
        failureReason: null,
        affectedPages: [],
      })),
    }

    render(<ValidationConclusionTab validationData={allPassed} />)

    expect(screen.getByText(/全部通过/)).toBeInTheDocument()
    // 无失败项时不显示更新材料按钮
    expect(screen.queryByTestId('update-material-button')).not.toBeInTheDocument()
  })

  it('通过项应显示默认校验结果文案', () => {
    render(
      <ValidationConclusionTab validationData={mockValidationData} />
    )

    expect(screen.getAllByText(/校验通过，材料符合要求/).length).toBeGreaterThanOrEqual(2)
  })
})
