/**
 * Exception Rule Card Component
 *
 * Displays exception rule results with red highlight design.
 * Includes AI conclusion box, optional data comparison table,
 * and collapsible reference/legal basis sections.
 */

'use client'

import { useState } from 'react'
import { ChevronDown, ChevronRight } from 'lucide-react'
import type { ExceptionRule } from '@/types/credit-approval'

interface ExceptionRuleCardProps {
  data: Omit<ExceptionRule, 'audit_point' | 'severity'> & {
    audit_point?: string
    severity?: string
  }
  auditPointName?: string
}

export function ExceptionRuleCard({ data, auditPointName }: ExceptionRuleCardProps) {
  const [showReference, setShowReference] = useState(false)
  const [showLegalBasis, setShowLegalBasis] = useState(false)

  // 使用传入的 auditPointName 或 data 中的 audit_point
  const auditPoint = auditPointName || data.audit_point

  // severity 默认值为 "严重"（适用于真实 API 数据）
  const severity = data.severity || '严重'

  // Parse conclusion to extract the actual message (remove "异常：" prefix if exists)
  const conclusionText = data.conclusion.replace(/^异常[：:]\s*/, '')

  // Normalize reference to always be an array
  const referenceList = Array.isArray(data.reference)
    ? data.reference
    : [data.reference]

  return (
    <div className="border-2 border-red-500 rounded-lg bg-white p-6 space-y-4">
      {/* Header: Severity Badge + Audit Point */}
      <div className="flex items-center justify-between">
        <div className="flex items-center gap-3">
          <span className="bg-red-600 text-white text-xs px-2 py-1 rounded font-medium">
            ⛔ {severity}异常
          </span>
        </div>
        <div className="text-sm text-gray-500">
          审核要点：{auditPoint}
        </div>
      </div>

      {/* Rule Description */}
      <div className="text-sm text-gray-700">
        <span className="font-medium">规则：</span>
        {data.rule_description}
      </div>

      {/* Conclusion Highlight Box */}
      <div className="bg-red-600 text-white font-semibold p-4 rounded-md text-center">
        🚨 AI判定结论：{conclusionText}
      </div>

      {/* Data Comparison Table (if exists) */}
      {data.data_comparison && data.data_comparison.length > 0 && (
        <div className="space-y-2">
          <div className="text-sm font-medium text-gray-700">
            ▼ 数据对比分析
          </div>
          <div className="bg-white border border-red-200 rounded-md overflow-hidden">
            <table className="w-full">
              <thead>
                <tr className="bg-gray-50 border-b border-red-200">
                  <th className="px-4 py-2 text-left text-xs font-medium text-gray-700">
                    数据来源
                  </th>
                  <th className="px-4 py-2 text-left text-xs font-medium text-gray-700">
                    年收入
                  </th>
                  <th className="px-4 py-2 text-left text-xs font-medium text-gray-700">
                    发放单位
                  </th>
                  <th className="px-4 py-2 text-left text-xs font-medium text-gray-700">
                    公信力等级
                  </th>
                </tr>
              </thead>
              <tbody>
                {data.data_comparison.map((item, index) => (
                  <tr
                    key={index}
                    className="border-b border-red-100 last:border-b-0"
                  >
                    <td className="px-4 py-2 text-sm text-gray-700">
                      {item.source}
                    </td>
                    <td className="px-4 py-2 text-sm text-gray-700">
                      {item.amount}
                    </td>
                    <td className="px-4 py-2 text-sm text-gray-700">
                      {item.issuer}
                    </td>
                    <td className="px-4 py-2 text-sm text-gray-700">
                      {item.credibility}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      )}

      {/* Judgment Reason */}
      <div className="space-y-2">
        <div className="text-sm font-medium text-gray-700">▼ 判定理由</div>
        <div className="text-sm text-gray-700 leading-relaxed whitespace-pre-line pl-4 border-l-2 border-red-300">
          {data.reason}
        </div>
      </div>

      {/* Collapsible Reference Section */}
      <div className="space-y-2">
        <button
          onClick={() => setShowReference(!showReference)}
          className="flex items-center gap-2 text-sm font-medium text-gray-700 hover:text-gray-900 transition-colors"
          aria-expanded={showReference}
        >
          {showReference ? (
            <ChevronDown className="w-4 h-4" />
          ) : (
            <ChevronRight className="w-4 h-4" />
          )}
          <span>▼ 引用凭证</span>
        </button>
        {showReference && (
          <div className="text-sm text-gray-700 leading-relaxed pl-4 border-l-2 border-red-300">
            {referenceList.map((ref, index) => (
              <div key={index} className="mb-1">
                · {ref}
              </div>
            ))}
          </div>
        )}
      </div>

      {/* Collapsible Legal Basis Section */}
      <div className="space-y-2">
        <button
          onClick={() => setShowLegalBasis(!showLegalBasis)}
          className="flex items-center gap-2 text-sm font-medium text-gray-700 hover:text-gray-900 transition-colors"
          aria-expanded={showLegalBasis}
        >
          {showLegalBasis ? (
            <ChevronDown className="w-4 h-4" />
          ) : (
            <ChevronRight className="w-4 h-4" />
          )}
          <span>▼ 法规依据</span>
        </button>
        {showLegalBasis && (
          <div className="text-sm text-gray-700 leading-relaxed pl-4 border-l-2 border-red-300">
            {data.legal_basis}
          </div>
        )}
      </div>
    </div>
  )
}
