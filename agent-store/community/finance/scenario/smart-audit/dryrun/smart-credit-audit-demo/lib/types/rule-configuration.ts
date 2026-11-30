/**
 * Rule Configuration Types
 * 规则配置管理相关的 TypeScript 类型定义
 */

/**
 * 政策文件
 * Policy file metadata
 */
export interface PolicyFile {
  /** 文件唯一标识 */
  id: string
  /** 文件名 */
  name: string
  /** 发布机构，如"财政部 财金〔2026〕4号" */
  source: string
  /** 适用范围类别 */
  category: '个人贷款' | '企业贷款'
  /** 文件路径 */
  filePath: string
}

/**
 * 审批规则（第二层）
 * Individual audit rule under an audit point
 */
export interface AuditRule {
  /** 规则唯一标识 */
  id: string
  /** 规则内容 */
  content: string
  /** 是否启用 */
  enabled: boolean
}

/**
 * 审核要点（第一层）
 * Audit point containing multiple rules
 */
export interface AuditPoint {
  /** 审核要点唯一标识 */
  id: string
  /** 审核要点名称 */
  name: string
  /** 该要点下的规则列表 */
  rules: AuditRule[]
  /** 引用法规原文 */
  legalReference: string
  /** 所需凭证列表 */
  requiredCredentials?: string[]
  /** 是否启用 */
  enabled: boolean
}

/**
 * AI 解析结果
 * Parse result from AI processing of policy file
 */
export interface ParseResult {
  /** 关联的政策文件ID */
  policyFileId: string
  /** 政策文件名 */
  policyFileName: string
  /** 政策来源机构 */
  policySource: string
  /** 解析出的审核要点列表 */
  auditPoints: AuditPoint[]
  /** 总规则数量 */
  totalRulesCount: number
  /** 解析完成时间（ISO 时间戳） */
  parsedAt: string
}

/**
 * 上传状态
 * Upload and parsing status
 */
export type UploadStatus = 'idle' | 'selecting' | 'parsing' | 'completed'

/**
 * 解析步骤
 * Individual step in the parsing process
 */
export interface ParseStep {
  /** 步骤编号 */
  step: number
  /** 步骤描述标签 */
  label: string
  /** 步骤状态 */
  status: 'pending' | 'processing' | 'completed'
}

/**
 * 启用结果
 * Result of enabling parsed rules
 */
export interface EnableResult {
  /** 政策来源 */
  policySource: string
  /** 启用时间（ISO 时间戳） */
  enabledAt: string
  /** 操作人 */
  operator: string
  /** 审核要点数量 */
  auditPointsCount: number
  /** 规则数量 */
  rulesCount: number
  /** 适用范围 */
  applicableScope: string
}
