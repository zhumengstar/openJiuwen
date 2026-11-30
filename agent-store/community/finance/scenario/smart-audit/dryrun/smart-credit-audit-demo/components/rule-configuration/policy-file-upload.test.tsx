import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from '@testing-library/react'
import { PolicyFileUpload } from './policy-file-upload'

// Mock PolicyFileSelectorDialog (Task 4 未实现)
vi.mock('./policy-file-selector-dialog', () => ({
  PolicyFileSelectorDialog: ({ open, onSelect }: any) => {
    if (!open) return null
    return (
      <div data-testid="file-selector-dialog">
        <h2>选择政策文件</h2>
        <button onClick={() => onSelect('policy-sme-subsidy-2026')}>
          确认上传
        </button>
      </div>
    )
  }
}))

// Mock API
vi.mock('@/lib/api/rule-configuration', () => ({
  parsePolicyFile: vi.fn().mockResolvedValue({
    policyFileId: 'policy-sme-subsidy-2026',
    policyFileName: '《关于实施中小微企业贷款贴息政策的通知》.txt',
    policySource: '财政部 财金〔2026〕4号',
    auditPoints: [
      { id: 'ap-1', name: '审核要点1', rules: [{ id: 'r1', content: '规则1', enabled: true }], legalReference: '引用1', enabled: true },
      { id: 'ap-2', name: '审核要点2', rules: [{ id: 'r2', content: '规则2', enabled: true }, { id: 'r3', content: '规则3', enabled: true }], legalReference: '引用2', enabled: true }
    ],
    totalRulesCount: 3,
    parsedAt: new Date().toISOString()
  })
}))

// Use fake timers for better control over async operations
beforeEach(() => {
  vi.useFakeTimers()
})

afterEach(() => {
  vi.restoreAllMocks()
  vi.useRealTimers()
})

describe('PolicyFileUpload Component', () => {
  it('should render idle state with upload prompt', () => {
    render(<PolicyFileUpload onParseComplete={() => {}} />)
    expect(screen.getByText(/点击或拖拽政策文件到此处/)).toBeInTheDocument()
    expect(screen.getByText(/支持格式：PDF、Word、TXT/)).toBeInTheDocument()
  })

  it('should open file selection dialog when clicked', () => {
    render(<PolicyFileUpload onParseComplete={() => {}} />)
    const uploadArea = screen.getByText(/点击或拖拽政策文件到此处/)
    fireEvent.click(uploadArea)

    expect(screen.getByText('选择政策文件')).toBeInTheDocument()
  })

  it('should display parsing steps when file is selected', async () => {
    const onParseComplete = vi.fn()
    render(<PolicyFileUpload onParseComplete={onParseComplete} />)

    // 点击上传区域
    fireEvent.click(screen.getByText(/点击或拖拽政策文件到此处/))

    // 确认上传
    const confirmButton = screen.getByText('确认上传')
    fireEvent.click(confirmButton)

    // Fast-forward time to trigger first step
    await vi.advanceTimersByTimeAsync(100)

    // 验证解析步骤显示
    expect(screen.getByText(/步骤1：解析政策文件/)).toBeInTheDocument()
    expect(screen.getByText(/步骤2：提取政策要点/)).toBeInTheDocument()
    expect(screen.getByText(/步骤3：生成审批规则/)).toBeInTheDocument()
  })

  it('should show completion state after parsing', async () => {
    const onParseComplete = vi.fn()
    render(<PolicyFileUpload onParseComplete={onParseComplete} />)

    // 触发文件选择和上传流程
    fireEvent.click(screen.getByText(/点击或拖拽政策文件到此处/))
    const confirmButton = screen.getByText('确认上传')
    fireEvent.click(confirmButton)

    // Fast-forward through all parsing steps (1500 + 1500 + 2000 = 5000ms)
    // u{6253}u{5B57}u{673A}u{6548}u{679C}u{9700}u{8981}u{8DB3}u{591F}u{65F6}u{95F4}u{FF0C}u{5FAA}u{73AF}u{63A8}u{8FDB}u{76F4}u{5230}u{5B8C}u{6210}u{FF08}u{4E0A}u{9650} 60su{FF09}
    for (let i = 0; i < 120; i++) {
      if (screen.queryAllByText(/u{89E3}u{6790}u{5B8C}u{6210}/).length > 0) break
      await vi.advanceTimersByTimeAsync(500)
    }

    // Verify completion state
    expect(screen.getByText(/解析完成/)).toBeInTheDocument()
    expect(screen.getByText(/提取了 2 个审核要点，生成 3 条审批规则/)).toBeInTheDocument()

    // Verify callback was called with both policyId AND result
    expect(onParseComplete).toHaveBeenCalledWith(
      'policy-sme-subsidy-2026',
      expect.objectContaining({
        policyFileId: 'policy-sme-subsidy-2026',
        policyFileName: '《关于实施中小微企业贷款贴息政策的通知》.txt',
        policySource: '财政部 财金〔2026〕4号',
        auditPoints: expect.any(Array),
        totalRulesCount: 3
      })
    )
  })

  it('should allow reupload after completion', async () => {
    render(<PolicyFileUpload onParseComplete={() => {}} />)

    // 完成上传流程
    fireEvent.click(screen.getByText(/点击或拖拽政策文件到此处/))
    const confirmButton = screen.getByText('确认上传')
    fireEvent.click(confirmButton)

    // Fast-forward through all parsing steps
    for (let i = 0; i < 120; i++) {
      if (screen.queryAllByText(/u{89E3}u{6790}u{5B8C}u{6210}/).length > 0) break
      await vi.advanceTimersByTimeAsync(500)
    }

    // Verify completion
    expect(screen.getByText(/解析完成/)).toBeInTheDocument()

    // 点击重新上传
    fireEvent.click(screen.getByText('[重新上传]'))

    // 验证回到空白状态
    expect(screen.getByText(/点击或拖拽政策文件到此处/)).toBeInTheDocument()
  })
})
