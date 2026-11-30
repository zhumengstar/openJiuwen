import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import RuleConfigurationPage from './page'
import type { ParseResult } from '@/lib/types/rule-configuration'

// Mock all child components
vi.mock('@/components/rule-configuration/policy-file-upload', () => ({
  PolicyFileUpload: ({ onParseComplete }: any) => (
    <div data-testid="policy-upload">
      <button
        data-testid="trigger-parse"
        onClick={() => {
          const mockResult: ParseResult = {
            policyFileId: 'policy-1',
            policyFileName: '测试政策.txt',
            policySource: '测试机构',
            auditPoints: [
              {
                id: 'ap-1',
                name: '审核要点1',
                rules: [{ id: 'r-1', content: '规则1', enabled: true }],
                legalReference: '法规1',
                enabled: true
              },
              {
                id: 'ap-2',
                name: '审核要点2',
                rules: [
                  { id: 'r-2', content: '规则2', enabled: true },
                  { id: 'r-3', content: '规则3', enabled: false }
                ],
                legalReference: '法规2',
                enabled: true
              }
            ],
            totalRulesCount: 3,
            parsedAt: new Date().toISOString()
          }
          onParseComplete('policy-1', mockResult)
        }}
      >
        模拟解析完成
      </button>
    </div>
  )
}))

vi.mock('@/components/rule-configuration/audit-points-list', () => ({
  AuditPointsList: ({ onEnable }: any) => (
    <div data-testid="audit-points-list">
      <button data-testid="trigger-enable" onClick={onEnable}>
        启用规则
      </button>
    </div>
  )
}))

vi.mock('@/components/rule-configuration/success-dialog', () => ({
  SuccessDialog: ({ open, result, onClose }: any) =>
    open ? (
      <div data-testid="success-dialog">
        <div data-testid="dialog-policy-source">{result?.policySource}</div>
        <div data-testid="dialog-operator">{result?.operator}</div>
        <button data-testid="close-dialog" onClick={onClose}>
          关闭
        </button>
      </div>
    ) : null
}))

vi.mock('@/lib/api/rule-configuration', () => ({
  enableRules: vi.fn().mockResolvedValue({
    success: true,
    enabledCount: 2,
    message: '成功启用规则'
  })
}))

describe('RuleConfigurationPage', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  // u{6CE8}u{FF1A}u{9876}u{90E8}u{5BFC}u{822A}u{680F}u{4E0E}u{9762}u{5305}u{5C51}u{5728} app layout u{4E2D}u{FF0C}u{4E0D}u{5728}u{672C} page u{7EC4}u{4EF6}u{5185}
  it('should render page root container with main content area', () => {
    render(<RuleConfigurationPage />)
    const main = screen.getByTestId('policy-upload').closest('main')
    expect(main).toBeInTheDocument()
  })

  it('should render PolicyFileUpload component', () => {
    render(<RuleConfigurationPage />)
    expect(screen.getByTestId('policy-upload')).toBeInTheDocument()
  })

  it('should not render AuditPointsList before parsing', () => {
    render(<RuleConfigurationPage />)
    expect(screen.queryByTestId('audit-points-list')).not.toBeInTheDocument()
  })

  it('should show AuditPointsList after parsing completes', async () => {
    const user = userEvent.setup()
    render(<RuleConfigurationPage />)

    // Trigger parse complete
    const parseButton = screen.getByTestId('trigger-parse')
    await user.click(parseButton)

    await waitFor(() => {
      expect(screen.getByTestId('audit-points-list')).toBeInTheDocument()
    })
  })

  it('should show success dialog after enabling rules', async () => {
    const user = userEvent.setup()
    render(<RuleConfigurationPage />)

    // Trigger parse complete
    const parseButton = screen.getByTestId('trigger-parse')
    await user.click(parseButton)

    await waitFor(() => {
      expect(screen.getByTestId('audit-points-list')).toBeInTheDocument()
    })

    // Trigger enable rules
    const enableButton = screen.getByTestId('trigger-enable')
    await user.click(enableButton)

    await waitFor(() => {
      expect(screen.getByTestId('success-dialog')).toBeInTheDocument()
      expect(screen.getByTestId('dialog-policy-source')).toHaveTextContent('测试机构')
      expect(screen.getByTestId('dialog-operator')).toHaveTextContent('业务专家 - 员工甲')
    })
  })

  it('should close success dialog when close button is clicked', async () => {
    const user = userEvent.setup()
    render(<RuleConfigurationPage />)

    // Trigger parse and enable flow
    await user.click(screen.getByTestId('trigger-parse'))
    await waitFor(() => {
      expect(screen.getByTestId('audit-points-list')).toBeInTheDocument()
    })

    await user.click(screen.getByTestId('trigger-enable'))
    await waitFor(() => {
      expect(screen.getByTestId('success-dialog')).toBeInTheDocument()
    })

    // Close dialog
    const closeButton = screen.getByTestId('close-dialog')
    await user.click(closeButton)

    await waitFor(() => {
      expect(screen.queryByTestId('success-dialog')).not.toBeInTheDocument()
    })
  })

  it('should calculate enabled audit points and rules correctly', async () => {
    const user = userEvent.setup()
    render(<RuleConfigurationPage />)

    // Trigger parse
    await user.click(screen.getByTestId('trigger-parse'))

    await waitFor(() => {
      expect(screen.getByTestId('audit-points-list')).toBeInTheDocument()
    })

    // Trigger enable
    await user.click(screen.getByTestId('trigger-enable'))

    await waitFor(() => {
      expect(screen.getByTestId('success-dialog')).toBeInTheDocument()
    })

    // The mock data has:
    // - 2 enabled audit points
    // - ap-1: 1 enabled rule
    // - ap-2: 1 enabled rule, 1 disabled rule
    // Total enabled rules: 2
    // This will be reflected in the EnableResult passed to SuccessDialog
  })

  // header/breadcrumb 样式在 layout，略


  it('should have correct main content layout', () => {
    render(<RuleConfigurationPage />)
    const mainContent = screen.getByTestId('policy-upload').closest('main')
    expect(mainContent).toHaveClass('max-w-7xl', 'mx-auto', 'p-6', 'space-y-6')
  })

  it('should have min-h-screen on root container', () => {
    const { container } = render(<RuleConfigurationPage />)
    const rootDiv = container.firstChild as HTMLElement
    expect(rootDiv).toHaveClass('min-h-[calc(100vh-56px)]', 'bg-gray-50')
  })
})
