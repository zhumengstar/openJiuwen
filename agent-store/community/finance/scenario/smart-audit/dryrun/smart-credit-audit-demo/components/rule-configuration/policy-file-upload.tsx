'use client'

import { useState, useEffect, useCallback } from 'react'
import { PolicyFileSelectorDialog } from './policy-file-selector-dialog'
import { parsePolicyFile } from '@/lib/api/rule-configuration'
import { useStreamingLoanRuleGeneration, type LoanRuleResult } from '@/lib/hooks/use-streaming-loan-rule-generation'
import type { UploadStatus, ParseStep, PolicyFile } from '@/lib/types/rule-configuration'

interface PolicyFileUploadProps {
  onParseComplete: (policyId: string, result: import('@/lib/types/rule-configuration').ParseResult) => void
}

// 个人贷款管理办法的 policyId（使用真实API）
const PERSONAL_LOAN_POLICY_ID = 'policy-personal-loan-mgmt'

// 每个步骤对应的思考内容（仅用于mock模式）
const THINKING_CONTENT: Record<number, string[]> = {
  1: [
    '正在读取文件内容...',
    '文件类型: TXT, 编码: UTF-8, 大小: 8.2KB',
    '识别到政策文件《关于实施中小微企业贷款贴息政策的通知》',
    '发布机构: 财政部、发改委、工信部等多部门联合发文',
    '文号: 财金〔2026〕4号',
    '发现 3 大章节, 13 个条款',
  ],
  2: [
    '正在分析文件结构...',
    '一、政策内容 (5个条款)',
    '  ├─ (一) 适用对象',
    '  ├─ (二) 投向领域',
    '  ├─ (三) 贴息标准',
    '  ├─ (四) 经办银行',
    '  └─ (五) 工作机制',
    '二、操作流程 (5个条款)',
    '三、组织实施 (3个条款)',
    '',
    '正在提取关键审核要点...',
    '[要点1] 行业领域归属核实',
    '  ← 引用: 一(二)投向领域 - 新能源汽车、AI、服务器等',
    '[要点2] 主体性质与额度合规性',
    '  ← 引用: 一(三)贴息标准 - 单户上限5000万元',
  ],
  3: [
    '正在生成审批规则...',
    '✓ 规则1: 核实企业经营范围属于投向领域',
    '✓ 规则2: 核对企业信用信息，确认为中小微民营企业',
    '✓ 规则3: 检查单户贴息贷款规模不超过5000万元',
    '',
    '解析完成',
  ],
}

// 计算某个步骤的打字总时间（毫秒）
function calculateTypingDuration(stepNumber: number, speed: number = 25): number {
  const lines = THINKING_CONTENT[stepNumber] || []
  let totalChars = 0
  for (const line of lines) {
    totalChars += line.length + 1 // +1 for moving to next line
  }
  return totalChars * speed + 200 // 额外200ms缓冲
}

// 打字效果Hook - 支持完成回调
function useTypewriter(
  lines: string[],
  isActive: boolean,
  speed: number = 25,
  onComplete?: () => void
) {
  const [displayedLines, setDisplayedLines] = useState<string[]>([])
  const [isComplete, setIsComplete] = useState(false)

  useEffect(() => {
    if (!isActive) {
      setDisplayedLines([])
      setIsComplete(false)
      return
    }

    let lineIndex = 0
    let charIndex = 0
    const currentLines: string[] = []

    const timer = setInterval(() => {
      if (lineIndex >= lines.length) {
        setIsComplete(true)
        clearInterval(timer)
        onComplete?.()
        return
      }

      const currentLine = lines[lineIndex]
      if (charIndex <= currentLine.length) {
        currentLines[lineIndex] = currentLine.slice(0, charIndex)
        setDisplayedLines([...currentLines])
        charIndex++
      } else {
        lineIndex++
        charIndex = 0
      }
    }, speed)

    return () => clearInterval(timer)
  }, [lines, isActive, speed, onComplete])

  return { displayedLines, isComplete }
}

// 单个步骤组件
function StepItem({
  step,
  label,
  status,
  thinkingLines,
  onTypingComplete,
}: {
  step: number
  label: string
  status: 'pending' | 'processing' | 'completed'
  thinkingLines: string[]
  onTypingComplete?: () => void
}) {
  // 只有 processing 状态才使用打字效果
  const { displayedLines, isComplete } = useTypewriter(
    thinkingLines,
    status === 'processing',
    25,
    onTypingComplete
  )

  // 已完成的步骤直接显示全部内容
  const linesToShow = status === 'completed' ? thinkingLines : displayedLines
  const showThinking = status === 'processing' || status === 'completed'

  return (
    <div className="mb-3">
      {/* 步骤标题 */}
      <div className="flex items-center gap-2 text-sm">
        {status === 'pending' && <span className="text-gray-400">○</span>}
        {status === 'processing' && <span className="text-blue-500">◉</span>}
        {status === 'completed' && <span className="text-green-500">✓</span>}
        <span className={status === 'processing' ? 'text-blue-600 font-medium' : 'text-gray-700'}>
          步骤{step}：{label}
        </span>
      </div>

      {/* 思考内容 - 展开在步骤下方 */}
      {showThinking && linesToShow.length > 0 && (
        <div className="ml-6 mt-2 pl-3 border-l-2 border-gray-200">
          {linesToShow.map((line, index) => (
            <div
              key={index}
              className="text-sm text-gray-600 leading-relaxed min-h-[1.5rem]"
            >
              {line}
              {status === 'processing' && index === linesToShow.length - 1 && !isComplete && (
                <span className="inline-block w-0.5 h-4 bg-gray-400 ml-0.5 align-middle" />
              )}
            </div>
          ))}
        </div>
      )}
    </div>
  )
}

/**
 * 流式思考内容展示组件
 * 支持换行符和格式化展示（如1.、2.编号）
 */
function StreamingThinkingContent({ messages }: { messages: string[] }) {
  // 将消息数组合并为一个字符串，然后按换行符分割
  const fullText = messages.join('')
  const lines = fullText.split('\n')

  return (
    <div className="ml-6 mt-2 pl-3 border-l-2 border-gray-200">
      {lines.map((line, index) => (
        <div key={index} className="text-sm text-gray-600 leading-relaxed min-h-[1.5rem] whitespace-pre-wrap">
          {line}
        </div>
      ))}
      {/* 光标效果 */}
      <span className="inline-block w-0.5 h-4 bg-gray-400 ml-0.5 align-middle animate-pulse" />
    </div>
  )
}

/**
 * 将LoanRuleResult转换为ParseResult
 */
function convertToParseResult(result: LoanRuleResult, policyFile: PolicyFile): import('@/lib/types/rule-configuration').ParseResult {
  const auditPoints = result["审核规则与要点"].map((item, index) => ({
    id: `audit-point-${index + 1}`,
    name: item["审核要点"],
    rules: item["审核规则"].map((rule, ruleIndex) => ({
      id: `rule-${index + 1}-${ruleIndex + 1}`,
      content: rule,
      enabled: true,
    })),
    legalReference: item["引用法规"],
    requiredCredentials: item["所需凭证"],
    enabled: true,
  }))

  const totalRulesCount = auditPoints.reduce((sum, ap) => sum + ap.rules.length, 0)

  return {
    policyFileId: policyFile.id,
    policyFileName: policyFile.name,
    policySource: policyFile.source,
    auditPoints,
    totalRulesCount,
    parsedAt: new Date().toISOString(),
  }
}

export function PolicyFileUpload({ onParseComplete }: PolicyFileUploadProps) {
  // Mock模式状态
  const [mockStatus, setMockStatus] = useState<UploadStatus>('idle')
  const [selectedFile, setSelectedFile] = useState<PolicyFile | null>(null)
  const [parseSteps, setParseSteps] = useState<ParseStep[]>([
    { step: 1, label: '解析政策文件', status: 'pending' },
    { step: 2, label: '提取政策要点', status: 'pending' },
    { step: 3, label: '生成审批规则', status: 'pending' }
  ])
  const [auditPointsCount, setAuditPointsCount] = useState(0)
  const [rulesCount, setRulesCount] = useState(0)
  const [currentStep, setCurrentStep] = useState(0)
  const [isTransitioning, setIsTransitioning] = useState(false)
  const [parseResult, setParseResult] = useState<import('@/lib/types/rule-configuration').ParseResult | null>(null)
  const [pendingPolicyId, setPendingPolicyId] = useState<string | null>(null)

  // 流式API Hook
  const streamingApi = useStreamingLoanRuleGeneration({
    onStreamingStart: () => {
      // 流式开始时，立即显示 loading
      setIsTransitioning(true)
    },
    onStreamingComplete: (result) => {
      // 流式完成，转换为ParseResult格式
      const policy = selectedFile!
      const convertedResult = convertToParseResult(result, policy)
      setParseResult(convertedResult)

      // 保持 loading 状态，模拟整理结果的时间（800ms）
      setTimeout(() => {
        setAuditPointsCount(convertedResult.auditPoints.length)
        setRulesCount(convertedResult.totalRulesCount)
        setMockStatus('completed')
        setIsTransitioning(false)
        onParseComplete(policy.id, convertedResult)
      }, 800)
    },
    onError: (error) => {
      console.error('Streaming error:', error)
      setIsTransitioning(false)
    },
  })

  const handleUploadClick = () => {
    setMockStatus('selecting')
  }

  // 处理步骤完成的回调（仅用于mock模式）
  const handleStepTypingComplete = useCallback((stepNumber: number) => {
    setParseSteps(prev =>
      prev.map(s => (s.step === stepNumber ? { ...s, status: 'completed' as const } : s))
    )

    if (stepNumber < 3) {
      setCurrentStep(stepNumber + 1)
      setParseSteps(prev =>
        prev.map(s => (s.step === stepNumber + 1 ? { ...s, status: 'processing' as const } : s))
      )
    } else {
      setIsTransitioning(true)
    }
  }, [])

  // 监听过渡状态（仅用于mock模式）
  useEffect(() => {
    if (isTransitioning && parseResult && pendingPolicyId) {
      const timer = setTimeout(() => {
        setAuditPointsCount(parseResult.auditPoints.length)
        setRulesCount(parseResult.totalRulesCount)
        setMockStatus('completed')
        onParseComplete(pendingPolicyId, parseResult)
        setIsTransitioning(false)
      }, 800)
      return () => clearTimeout(timer)
    }
  }, [isTransitioning, parseResult, pendingPolicyId, onParseComplete])

  const handleFileSelect = async (policyId: string, file: PolicyFile) => {
    setSelectedFile(file)
    setPendingPolicyId(policyId)

    // 判断是否使用真实API
    if (policyId === PERSONAL_LOAN_POLICY_ID) {
      // 使用真实流式API
      setMockStatus('parsing')
      await streamingApi.startStreaming()
    } else {
      // 使用mock数据
      setMockStatus('parsing')
      setCurrentStep(1)
      setParseSteps([
        { step: 1, label: '解析政策文件', status: 'processing' },
        { step: 2, label: '提取政策要点', status: 'pending' },
        { step: 3, label: '生成审批规则', status: 'pending' }
      ])
      const result = await parsePolicyFile(policyId)
      setParseResult(result)
    }
  }

  const handleReupload = () => {
    setMockStatus('idle')
    setSelectedFile(null)
    setCurrentStep(0)
    setParseResult(null)
    setPendingPolicyId(null)
    setIsTransitioning(false)
    streamingApi.reset()
    setParseSteps([
      { step: 1, label: '解析政策文件', status: 'pending' },
      { step: 2, label: '提取政策要点', status: 'pending' },
      { step: 3, label: '生成审批规则', status: 'pending' }
    ])
  }

  // 判断是否使用流式API
  const isUsingStreamingApi = selectedFile?.id === PERSONAL_LOAN_POLICY_ID

  return (
    <>
      <div className="border border-gray-200 rounded-lg p-6 bg-white">
        <h3 className="text-lg font-semibold mb-4">📄 政策文件上传</h3>

        {/* 状态1：空白状态 */}
        {mockStatus === 'idle' && (
          <div
            className="border-2 border-dashed border-gray-300 rounded-lg p-12 text-center cursor-pointer hover:border-blue-400 hover:bg-blue-50 transition-colors"
            onClick={handleUploadClick}
          >
            <div className="text-4xl text-gray-400 mb-3">📁</div>
            <p className="text-base text-gray-700 mb-2">点击或拖拽政策文件到此处</p>
            <p className="text-sm text-gray-500">支持格式：PDF、Word、TXT</p>
          </div>
        )}

        {/* 状态2：解析中 */}
        {(mockStatus === 'parsing' || isTransitioning) && (
          <div className="relative space-y-4">
            <div className="flex items-center gap-2">
              <span className="text-gray-400">📎</span>
              <span className="text-base font-medium text-gray-800">
                {selectedFile?.name || POLICY_FILENAME}
              </span>
            </div>

            <div className="mt-4">
              {/* 过渡状态：显示醒目的 Loading 遮罩 */}
              {isTransitioning && (
                <div className="flex flex-col items-center justify-center py-16">
                  <div className="w-12 h-12 border-4 border-blue-500 border-t-transparent rounded-full animate-spin mb-6" />
                  <p className="text-lg font-semibold text-blue-600 mb-2">✨ 正在解析并整理结果，请稍后...</p>
                  <div className="flex items-center gap-2">
                    <div className="w-3 h-3 bg-blue-500 rounded-full animate-pulse" style={{ animationDelay: '0s' }} />
                    <div className="w-3 h-3 bg-blue-500 rounded-full animate-pulse" style={{ animationDelay: '0.15s' }} />
                    <div className="w-3 h-3 bg-blue-500 rounded-full animate-pulse" style={{ animationDelay: '0.3s' }} />
                  </div>
                </div>
              )}

              {/* 流式API模式：显示真实流式思考内容 */}
              {isUsingStreamingApi ? (
                <div className="space-y-4">
                  {/* 只显示一个步骤：流式解析中 */}
                  <div className="mb-3">
                    <div className="flex items-center gap-2 text-sm">
                      <span className="text-blue-500">◉</span>
                      <span className="text-blue-600 font-medium">
                        AI正在分析{selectedFile?.name.replace('.txt', '') || '政策文件'}...
                      </span>
                    </div>
                    {streamingApi.thinkingMessages.length > 0 && (
                      <StreamingThinkingContent messages={streamingApi.thinkingMessages} />
                    )}
                  </div>
                </div>
              ) : (
                /* Mock模式：显示三个步骤 */
                parseSteps.map(step => (
                  <StepItem
                    key={step.step}
                    step={step.step}
                    label={step.label}
                    status={step.status}
                    thinkingLines={THINKING_CONTENT[step.step] || []}
                    onTypingComplete={() => handleStepTypingComplete(step.step)}
                  />
                ))
              )}
            </div>
          </div>
        )}

        {/* 状态3：解析完成 */}
        {mockStatus === 'completed' && (
          <div className="space-y-4 animate-in fade-in duration-500">
            <div className="flex items-center justify-between">
              <div className="flex items-center gap-2">
                <span className="text-gray-400">📎</span>
                <span className="text-base font-medium text-gray-800">
                  {selectedFile?.name || POLICY_FILENAME}
                </span>
              </div>
              <button
                onClick={handleReupload}
                className="text-sm text-blue-600 hover:text-blue-700"
              >
                [重新上传]
              </button>
            </div>

            <div className="flex items-center gap-2 text-green-600">
              <span>✅</span>
              <span className="text-sm">
                解析完成：提取了 {auditPointsCount} 个审核要点，生成 {rulesCount} 条审批规则
              </span>
            </div>
          </div>
        )}
      </div>

      {/* 文件选择弹窗 */}
      <PolicyFileSelectorDialog
        open={mockStatus === 'selecting'}
        onClose={() => setMockStatus('idle')}
        onSelect={handleFileSelect}
      />
    </>
  )
}

// 保留原有的POLICY_FILENAME常量用于mock模式
const POLICY_FILENAME = '《关于实施中小微企业贷款贴息政策的通知》.txt'
