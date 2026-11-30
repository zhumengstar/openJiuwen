/**
 * PassedRuleGroup Component
 *
 * Displays a collapsible group of passed rules organized by audit point.
 * Each group shows the pass count and can be expanded to view rule details.
 *
 * @component
 */

'use client'

import { useState } from 'react'
import type { PassedRuleGroup as PassedRuleGroupType, RuleResult } from '@/types/credit-approval'

interface PassedRuleGroupProps {
  group: PassedRuleGroupType
}

export function PassedRuleGroup({ group }: PassedRuleGroupProps) {
  const [isExpanded, setIsExpanded] = useState(false)

  return (
    <div className="border border-gray-200 rounded-lg bg-white">
      {/* Group Header (Clickable to expand/collapse) */}
      <button
        onClick={() => setIsExpanded(!isExpanded)}
        className="w-full px-6 py-4 flex items-center justify-between hover:bg-gray-50 transition-colors"
        aria-expanded={isExpanded}
      >
        <div className="text-base font-semibold text-gray-900">
          <span className="mr-2">{isExpanded ? '▼' : '▶'}</span>
          {group.auditPoint} ({group.passedRules}/{group.totalRules} 通过)
        </div>
      </button>

      {/* Rule Cards (Shown when expanded) */}
      {isExpanded && (
        <div className="px-6 pb-4 space-y-4">
          {group.rules.map((rule) => (
            <PassedRuleCard key={rule.rule_id} rule={rule} />
          ))}
        </div>
      )}
    </div>
  )
}

interface PassedRuleCardProps {
  rule: RuleResult
}

function PassedRuleCard({ rule }: PassedRuleCardProps) {
  const [showReference, setShowReference] = useState(false)
  const [showLegalBasis, setShowLegalBasis] = useState(false)

  // Normalize reference to array
  const referenceArray = Array.isArray(rule.reference) ? rule.reference : [rule.reference]

  return (
    <div className="bg-gray-50 rounded-md p-4">
      {/* Rule Description + Pass Icon */}
      <div className="flex items-start gap-2 mb-3">
        <span className="text-green-600 font-bold flex-shrink-0">✅</span>
        <div className="flex-1">
          <div className="text-sm font-medium text-gray-800">{rule.rule_description}</div>
        </div>
      </div>

      {/* Conclusion and Reason */}
      <div className="mb-3 ml-7">
        <div className="text-sm font-medium text-green-700 mb-1">结论：{rule.conclusion}</div>
        <div className="text-sm text-gray-600">理由：{rule.reason}</div>
      </div>

      {/* Collapsible Reference Section */}
      <div className="ml-7 mb-2">
        <button
          onClick={() => setShowReference(!showReference)}
          className="text-sm text-blue-600 hover:text-blue-700 font-medium flex items-center gap-1"
          aria-expanded={showReference}
        >
          <span>{showReference ? '▼' : '▶'}</span>
          引用凭证
        </button>
        {showReference && (
          <div className="mt-2 space-y-1">
            {referenceArray.map((ref, index) => (
              <div key={index} className="text-sm text-gray-600">
                · {ref}
              </div>
            ))}
          </div>
        )}
      </div>

      {/* Collapsible Legal Basis Section */}
      <div className="ml-7">
        <button
          onClick={() => setShowLegalBasis(!showLegalBasis)}
          className="text-sm text-blue-600 hover:text-blue-700 font-medium flex items-center gap-1"
          aria-expanded={showLegalBasis}
        >
          <span>{showLegalBasis ? '▼' : '▶'}</span>
          法规依据
        </button>
        {showLegalBasis && (
          <div className="mt-2 text-sm text-gray-600">{rule.legal_basis}</div>
        )}
      </div>
    </div>
  )
}
