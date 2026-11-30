/**
 * 校验项组件 - 单元测试
 *
 * 测试场景：
 * 1. 失败项显示"更新材料"按钮
 * 2. 通过项不显示按钮
 * 3. 点击按钮调用 onUpdateMaterial 回调
 * 4. 不提供回调时不显示按钮
 */

import { describe, it, expect, vi } from 'vitest'
import { render, screen, fireEvent } from '@testing-library/react'
import { ValidationItem } from '../validation-item'

describe('ValidationItem', () => {
  const failedItem = {
    id: '1',
    ruleName: '图像完整性',
    validationStatus: 'failed' as const,
    failureReason: '反光问题',
    affectedPages: [2, 3]
  }

  const passedItem = {
    id: '2',
    ruleName: '内容完整性',
    validationStatus: 'passed' as const,
    failureReason: null,
    affectedPages: []
  }

  it('should show update button for failed items', () => {
    const onUpdate = vi.fn()
    render(<ValidationItem item={failedItem} onUpdateMaterial={onUpdate} />)

    const button = screen.getByRole('button', { name: /更新材料/i })
    expect(button).toBeInTheDocument()
  })

  it('should not show update button for passed items', () => {
    const onUpdate = vi.fn()
    render(<ValidationItem item={passedItem} onUpdateMaterial={onUpdate} />)

    const button = screen.queryByRole('button', { name: /更新材料/i })
    expect(button).not.toBeInTheDocument()
  })

  it('should call onUpdateMaterial when button clicked', () => {
    const onUpdate = vi.fn()
    render(<ValidationItem item={failedItem} onUpdateMaterial={onUpdate} />)

    const button = screen.getByRole('button', { name: /更新材料/i })
    fireEvent.click(button)

    expect(onUpdate).toHaveBeenCalledTimes(1)
  })

  it('should not show update button when onUpdateMaterial is not provided', () => {
    render(<ValidationItem item={failedItem} />)

    const button = screen.queryByRole('button', { name: /更新材料/i })
    expect(button).not.toBeInTheDocument()
  })

  // Additional tests for existing functionality
  it('should display rule name', () => {
    render(<ValidationItem item={failedItem} />)
    expect(screen.getByText('图像完整性')).toBeInTheDocument()
  })

  it('should display failure reason for failed items', () => {
    render(<ValidationItem item={failedItem} />)
    expect(screen.getByText('反光问题')).toBeInTheDocument()
  })

  it('should display affected pages for failed items', () => {
    render(<ValidationItem item={failedItem} />)
    expect(screen.getByText('第2页、第3页')).toBeInTheDocument()
  })

  it('should display passed status message for passed items', () => {
    render(<ValidationItem item={passedItem} />)
    expect(screen.getByText('校验通过，材料符合要求')).toBeInTheDocument()
  })
})
