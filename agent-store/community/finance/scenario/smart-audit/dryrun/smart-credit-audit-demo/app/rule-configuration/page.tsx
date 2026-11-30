'use client'

import { useState } from 'react'
import { PolicyFileUpload } from '@/components/rule-configuration/policy-file-upload'
import { AuditPointsList } from '@/components/rule-configuration/audit-points-list'
import { SuccessDialog } from '@/components/rule-configuration/success-dialog'
import { enableRules } from '@/lib/api/rule-configuration'
import type { ParseResult, EnableResult } from '@/lib/types/rule-configuration'

export default function RuleConfigurationPage() {
  const [parseResult, setParseResult] = useState<ParseResult | null>(null)
  const [enableResult, setEnableResult] = useState<EnableResult | null>(null)
  const [showSuccess, setShowSuccess] = useState(false)

  const handleParseComplete = (policyId: string, result: ParseResult) => {
    setParseResult(result)
  }

  const handleEnableRules = async () => {
    if (!parseResult) return

    try {
      const response = await enableRules(parseResult)

      if (response.success) {
        const enabledAuditPoints = parseResult.auditPoints.filter(ap => ap.enabled)
        const enabledRulesCount = enabledAuditPoints.reduce(
          (sum, ap) => sum + ap.rules.filter(r => r.enabled).length,
          0
        )

        setEnableResult({
          policySource: parseResult.policySource,
          enabledAt: new Date().toISOString(),
          operator: '业务专家 - 员工甲',
          auditPointsCount: enabledAuditPoints.length,
          rulesCount: enabledRulesCount,
          applicableScope: '企业贷款 - 中小微企业贴息贷款'
        })
        setShowSuccess(true)
      }
    } catch (error) {
      console.error('启用规则失败:', error)
    }
  }

  const handleSuccessClose = () => {
    setShowSuccess(false)
  }

  return (
    <div className="min-h-[calc(100vh-56px)] bg-gray-50">
      {/* Main Content */}
      <main className="max-w-7xl mx-auto p-6 space-y-6">
        <PolicyFileUpload onParseComplete={handleParseComplete} />

        {parseResult && (
          <AuditPointsList
            parseResult={parseResult}
            onChange={setParseResult}
            onEnable={handleEnableRules}
          />
        )}
      </main>

      <SuccessDialog
        open={showSuccess}
        result={enableResult}
        onClose={handleSuccessClose}
      />
    </div>
  )
}
