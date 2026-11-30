import { describe, it, expect } from 'vitest'
import type {
  PolicyFile,
  AuditPoint,
  AuditRule,
  ParseResult,
  UploadStatus,
  ParseStep,
  EnableResult
} from './rule-configuration'

describe('RuleConfiguration Types', () => {
  describe('PolicyFile', () => {
    it('should define PolicyFile type correctly', () => {
      const policy: PolicyFile = {
        id: 'test-policy-001',
        name: '测试政策文件.txt',
        source: '财政部 财金〔2026〕4号',
        category: '企业贷款',
        filePath: 'test/path/policy.txt'
      }
      expect(policy).toBeDefined()
      expect(policy.id).toBe('test-policy-001')
      expect(policy.name).toBe('测试政策文件.txt')
      expect(policy.source).toBe('财政部 财金〔2026〕4号')
      expect(policy.category).toMatch(/^(个人贷款|企业贷款)$/)
      expect(policy.filePath).toBe('test/path/policy.txt')
    })

    it('should accept 个人贷款 category', () => {
      const policy: PolicyFile = {
        id: 'personal-policy',
        name: '个人贷款政策.txt',
        source: '测试机构',
        category: '个人贷款',
        filePath: 'test/path.txt'
      }
      expect(policy.category).toBe('个人贷款')
    })

    it('should accept 企业贷款 category', () => {
      const policy: PolicyFile = {
        id: 'business-policy',
        name: '企业贷款政策.txt',
        source: '测试机构',
        category: '企业贷款',
        filePath: 'test/path.txt'
      }
      expect(policy.category).toBe('企业贷款')
    })
  })

  describe('AuditRule', () => {
    it('should define AuditRule type correctly', () => {
      const rule: AuditRule = {
        id: 'rule-001',
        content: '申请人需提供身份证正反面',
        enabled: true
      }
      expect(rule).toBeDefined()
      expect(rule.id).toBe('rule-001')
      expect(rule.content).toBe('申请人需提供身份证正反面')
      expect(rule.enabled).toBe(true)
    })

    it('should support disabled rules', () => {
      const rule: AuditRule = {
        id: 'rule-002',
        content: '测试规则',
        enabled: false
      }
      expect(rule.enabled).toBe(false)
    })
  })

  describe('AuditPoint', () => {
    it('should define AuditPoint with nested rules', () => {
      const auditPoint: AuditPoint = {
        id: 'ap-001',
        name: '身份信息审核',
        rules: [
          { id: 'rule-001', content: '申请人需提供身份证正反面', enabled: true },
          { id: 'rule-002', content: '身份证需在有效期内', enabled: true }
        ],
        legalReference: '《个人贷款管理暂行办法》第十二条',
        enabled: true
      }
      expect(auditPoint).toBeDefined()
      expect(auditPoint.id).toBe('ap-001')
      expect(auditPoint.name).toBe('身份信息审核')
      expect(auditPoint.rules).toHaveLength(2)
      expect(auditPoint.rules[0].enabled).toBe(true)
      expect(auditPoint.legalReference).toBe('《个人贷款管理暂行办法》第十二条')
      expect(auditPoint.enabled).toBe(true)
    })

    it('should support empty rules array', () => {
      const auditPoint: AuditPoint = {
        id: 'ap-002',
        name: '空审核要点',
        rules: [],
        legalReference: '无',
        enabled: false
      }
      expect(auditPoint.rules).toHaveLength(0)
      expect(auditPoint.enabled).toBe(false)
    })

    it('should support disabled audit point with enabled rules', () => {
      const auditPoint: AuditPoint = {
        id: 'ap-003',
        name: '测试审核要点',
        rules: [
          { id: 'rule-003', content: '规则内容', enabled: true }
        ],
        legalReference: '测试引用',
        enabled: false
      }
      expect(auditPoint.enabled).toBe(false)
      expect(auditPoint.rules[0].enabled).toBe(true)
    })
  })

  describe('ParseResult', () => {
    it('should define ParseResult type correctly', () => {
      const parseResult: ParseResult = {
        policyFileId: 'policy-001',
        policyFileName: '财政部政策文件.txt',
        policySource: '财政部 财金〔2026〕4号',
        auditPoints: [
          {
            id: 'ap-001',
            name: '身份信息审核',
            rules: [
              { id: 'rule-001', content: '身份证审核', enabled: true }
            ],
            legalReference: '法规引用',
            enabled: true
          }
        ],
        totalRulesCount: 1,
        parsedAt: '2026-01-28T10:30:00.000Z'
      }
      expect(parseResult).toBeDefined()
      expect(parseResult.policyFileId).toBe('policy-001')
      expect(parseResult.policyFileName).toBe('财政部政策文件.txt')
      expect(parseResult.policySource).toBe('财政部 财金〔2026〕4号')
      expect(parseResult.auditPoints).toHaveLength(1)
      expect(parseResult.totalRulesCount).toBe(1)
      expect(parseResult.parsedAt).toMatch(/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}/)
    })

    it('should calculate totalRulesCount correctly', () => {
      const parseResult: ParseResult = {
        policyFileId: 'policy-002',
        policyFileName: '测试文件.txt',
        policySource: '测试机构',
        auditPoints: [
          {
            id: 'ap-001',
            name: '审核要点1',
            rules: [
              { id: 'rule-001', content: '规则1', enabled: true },
              { id: 'rule-002', content: '规则2', enabled: true }
            ],
            legalReference: '引用1',
            enabled: true
          },
          {
            id: 'ap-002',
            name: '审核要点2',
            rules: [
              { id: 'rule-003', content: '规则3', enabled: true }
            ],
            legalReference: '引用2',
            enabled: true
          }
        ],
        totalRulesCount: 3,
        parsedAt: '2026-01-28T10:30:00.000Z'
      }
      expect(parseResult.totalRulesCount).toBe(3)
      // Verify manual calculation matches
      const calculatedTotal = parseResult.auditPoints.reduce(
        (sum, point) => sum + point.rules.length,
        0
      )
      expect(parseResult.totalRulesCount).toBe(calculatedTotal)
    })
  })

  describe('UploadStatus', () => {
    it('should support all upload status values', () => {
      const statuses: UploadStatus[] = ['idle', 'selecting', 'parsing', 'completed']
      expect(statuses).toHaveLength(4)

      statuses.forEach(status => {
        const testStatus: UploadStatus = status
        expect(testStatus).toBeDefined()
      })
    })

    it('should assign idle status', () => {
      const status: UploadStatus = 'idle'
      expect(status).toBe('idle')
    })

    it('should assign selecting status', () => {
      const status: UploadStatus = 'selecting'
      expect(status).toBe('selecting')
    })

    it('should assign parsing status', () => {
      const status: UploadStatus = 'parsing'
      expect(status).toBe('parsing')
    })

    it('should assign completed status', () => {
      const status: UploadStatus = 'completed'
      expect(status).toBe('completed')
    })
  })

  describe('ParseStep', () => {
    it('should define ParseStep type correctly', () => {
      const step: ParseStep = {
        step: 1,
        label: 'OCR 识别中...',
        status: 'processing'
      }
      expect(step).toBeDefined()
      expect(step.step).toBe(1)
      expect(step.label).toBe('OCR 识别中...')
      expect(step.status).toBe('processing')
    })

    it('should support all step statuses', () => {
      const pendingStep: ParseStep = {
        step: 1,
        label: '等待解析',
        status: 'pending'
      }
      const processingStep: ParseStep = {
        step: 2,
        label: '解析中',
        status: 'processing'
      }
      const completedStep: ParseStep = {
        step: 3,
        label: '解析完成',
        status: 'completed'
      }

      expect(pendingStep.status).toBe('pending')
      expect(processingStep.status).toBe('processing')
      expect(completedStep.status).toBe('completed')
    })

    it('should support multiple steps in sequence', () => {
      const steps: ParseStep[] = [
        { step: 1, label: 'OCR 识别中...', status: 'completed' },
        { step: 2, label: 'LLM 规则提取中...', status: 'processing' },
        { step: 3, label: '规则归类与结构化...', status: 'pending' }
      ]
      expect(steps).toHaveLength(3)
      expect(steps[0].step).toBe(1)
      expect(steps[1].step).toBe(2)
      expect(steps[2].step).toBe(3)
    })
  })

  describe('EnableResult', () => {
    it('should define EnableResult type correctly', () => {
      const result: EnableResult = {
        policySource: '财政部 财金〔2026〕4号',
        enabledAt: '2026-01-28T10:30:00.000Z',
        operator: '员工甲',
        auditPointsCount: 8,
        rulesCount: 47,
        applicableScope: '企业贷款'
      }
      expect(result).toBeDefined()
      expect(result.policySource).toBe('财政部 财金〔2026〕4号')
      expect(result.enabledAt).toMatch(/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}/)
      expect(result.operator).toBe('员工甲')
      expect(result.auditPointsCount).toBe(8)
      expect(result.rulesCount).toBe(47)
      expect(result.applicableScope).toBe('企业贷款')
    })

    it('should support individual loan scope', () => {
      const result: EnableResult = {
        policySource: '测试政策',
        enabledAt: '2026-01-28T10:30:00.000Z',
        operator: '业务专家',
        auditPointsCount: 5,
        rulesCount: 20,
        applicableScope: '个人贷款'
      }
      expect(result.applicableScope).toBe('个人贷款')
    })
  })

  describe('Type Integration', () => {
    it('should work together in a complete workflow', () => {
      // 1. Policy file uploaded
      const policyFile: PolicyFile = {
        id: 'policy-workflow-001',
        name: '完整流程测试.txt',
        source: '测试机构 〔2026〕1号',
        category: '个人贷款',
        filePath: 'test/workflow.txt'
      }

      // 2. Upload status tracking
      let uploadStatus: UploadStatus = 'idle'
      uploadStatus = 'selecting'
      uploadStatus = 'parsing'

      // 3. Parse steps
      const parseSteps: ParseStep[] = [
        { step: 1, label: 'OCR 识别', status: 'completed' },
        { step: 2, label: 'LLM 提取', status: 'completed' },
        { step: 3, label: '规则归类', status: 'completed' }
      ]

      // 4. Parse result
      const parseResult: ParseResult = {
        policyFileId: policyFile.id,
        policyFileName: policyFile.name,
        policySource: policyFile.source,
        auditPoints: [
          {
            id: 'ap-workflow-001',
            name: '身份审核',
            rules: [
              { id: 'rule-w-001', content: '身份证审核', enabled: true },
              { id: 'rule-w-002', content: '户口本审核', enabled: true }
            ],
            legalReference: '法规引用',
            enabled: true
          }
        ],
        totalRulesCount: 2,
        parsedAt: '2026-01-28T10:30:00.000Z'
      }

      // 5. Enable result
      const enableResult: EnableResult = {
        policySource: parseResult.policySource,
        enabledAt: '2026-01-28T10:35:00.000Z',
        operator: '员工甲',
        auditPointsCount: parseResult.auditPoints.length,
        rulesCount: parseResult.totalRulesCount,
        applicableScope: policyFile.category
      }

      uploadStatus = 'completed'

      // Verify the complete workflow
      expect(policyFile.id).toBe(parseResult.policyFileId)
      expect(policyFile.name).toBe(parseResult.policyFileName)
      expect(parseSteps.every(s => s.status === 'completed')).toBe(true)
      expect(enableResult.rulesCount).toBe(parseResult.totalRulesCount)
      expect(enableResult.applicableScope).toBe(policyFile.category)
      expect(uploadStatus).toBe('completed')
    })
  })
})
