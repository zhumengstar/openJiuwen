// components/material-review/__tests__/validation-summary.test.tsx
import { describe, it, expect } from 'vitest'
import { render, screen } from '@testing-library/react'
import { ValidationSummary } from '../validation-summary'

describe('ValidationSummary', () => {
  it('should show warning status when has failures', () => {
    render(<ValidationSummary summary={{ passed: 2, failed: 1, total: 3 }} />)

    expect(screen.getByText(/部分异常/i)).toBeInTheDocument()
  })

  it('should show success status when all passed', () => {
    render(<ValidationSummary summary={{ passed: 3, failed: 0, total: 3 }} />)

    expect(screen.getByText(/全部通过/i)).toBeInTheDocument()
  })

  it('should display material name in the title', () => {
    render(<ValidationSummary summary={{ passed: 2, failed: 1, total: 3 }} materialName="银行流水" />)

    expect(screen.getByText('银行流水校验结果')).toBeInTheDocument()
  })

  it('should display default material name when not provided', () => {
    render(<ValidationSummary summary={{ passed: 3, failed: 0, total: 3 }} />)

    expect(screen.getByText('银行流水校验结果')).toBeInTheDocument()
  })
})
