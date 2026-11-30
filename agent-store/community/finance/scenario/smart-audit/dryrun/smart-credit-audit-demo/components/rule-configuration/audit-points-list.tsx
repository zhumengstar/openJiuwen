'use client'

import { useState } from 'react'
import {
  Collapsible,
  CollapsibleContent,
  CollapsibleTrigger
} from '@/components/ui/collapsible'
import { Checkbox } from '@/components/ui/checkbox'
import { Button } from '@/components/ui/button'
import { Textarea } from '@/components/ui/textarea'
import { Pencil, Check, X, Trash2 } from 'lucide-react'
import type { ParseResult } from '@/lib/types/rule-configuration'

interface AuditPointsListProps {
  parseResult: ParseResult
  onChange: (updatedResult: ParseResult) => void
  onEnable: () => void
}

// 记录正在编辑的规则
interface EditingRule {
  auditPointId: string
  ruleId: string
}

export function AuditPointsList({ parseResult, onChange, onEnable }: AuditPointsListProps) {
  const [expandedIds, setExpandedIds] = useState<string[]>(
    parseResult.auditPoints.map(ap => ap.id) // 默认全部展开
  )
  const [editingRule, setEditingRule] = useState<EditingRule | null>(null)
  const [editingContent, setEditingContent] = useState('')

  const toggleAuditPoint = (auditPointId: string, enabled: boolean) => {
    const updatedAuditPoints = parseResult.auditPoints.map(ap =>
      ap.id === auditPointId
        ? { ...ap, enabled, rules: ap.rules.map(r => ({ ...r, enabled })) }
        : ap
    )
    onChange({ ...parseResult, auditPoints: updatedAuditPoints })
  }

  const toggleRule = (auditPointId: string, ruleId: string, enabled: boolean) => {
    const updatedAuditPoints = parseResult.auditPoints.map(ap => {
      if (ap.id === auditPointId) {
        const updatedRules = ap.rules.map(r =>
          r.id === ruleId ? { ...r, enabled } : r
        )
        const allRulesEnabled = updatedRules.every(r => r.enabled)
        return { ...ap, rules: updatedRules, enabled: allRulesEnabled }
      }
      return ap
    })
    onChange({ ...parseResult, auditPoints: updatedAuditPoints })
  }

  const toggleExpand = (auditPointId: string) => {
    setExpandedIds(prev =>
      prev.includes(auditPointId)
        ? prev.filter(id => id !== auditPointId)
        : [...prev, auditPointId]
    )
  }

  const startEditing = (auditPointId: string, ruleId: string, content: string) => {
    setEditingRule({ auditPointId, ruleId })
    setEditingContent(content)
  }

  const cancelEditing = () => {
    setEditingRule(null)
    setEditingContent('')
  }

  const saveEditing = () => {
    if (!editingRule) return

    const updatedAuditPoints = parseResult.auditPoints.map(ap => {
      if (ap.id === editingRule.auditPointId) {
        const updatedRules = ap.rules.map(r =>
          r.id === editingRule.ruleId ? { ...r, content: editingContent } : r
        )
        return { ...ap, rules: updatedRules }
      }
      return ap
    })
    onChange({ ...parseResult, auditPoints: updatedAuditPoints })
    cancelEditing()
  }

  const deleteRule = (auditPointId: string, ruleId: string) => {
    const updatedAuditPoints = parseResult.auditPoints.map(ap => {
      if (ap.id === auditPointId) {
        const updatedRules = ap.rules.filter(r => r.id !== ruleId)
        const allRulesEnabled = updatedRules.length > 0 && updatedRules.every(r => r.enabled)
        return { ...ap, rules: updatedRules, enabled: allRulesEnabled }
      }
      return ap
    })

    // 更新 totalRulesCount
    const newTotalRulesCount = updatedAuditPoints.reduce(
      (sum, ap) => sum + ap.rules.length,
      0
    )

    onChange({ ...parseResult, auditPoints: updatedAuditPoints, totalRulesCount: newTotalRulesCount })
  }

  const enabledRulesCount = parseResult.auditPoints.reduce(
    (sum, ap) => sum + ap.rules.filter(r => r.enabled).length,
    0
  )

  return (
    <div className="border border-blue-200 rounded-lg p-6 bg-blue-50">
      <div className="flex items-center justify-between mb-4">
        <h3 className="text-lg font-semibold">🤖 AI解析结果</h3>
        <span className="text-sm text-gray-500">
          来源：{parseResult.policySource}
        </span>
      </div>

      <p className="text-sm text-gray-600 mb-6">
        从政策文件中提取了 {parseResult.auditPoints.length} 个审核要点，
        共 {parseResult.totalRulesCount} 条审批规则：
      </p>

      <div className="space-y-4">
        {parseResult.auditPoints.map((auditPoint, index) => (
          <div key={auditPoint.id} className="bg-white border border-gray-200 rounded-md">
            <Collapsible
              open={expandedIds.includes(auditPoint.id)}
              onOpenChange={() => toggleExpand(auditPoint.id)}
            >
              <div className="p-4 flex items-center justify-between">
                <CollapsibleTrigger asChild>
                  <button className="flex items-center gap-3 flex-1 text-left hover:opacity-70 transition-opacity">
                    <span className="text-sm text-gray-500">
                      {expandedIds.includes(auditPoint.id) ? '▼' : '▶'}
                    </span>
                    <span className="font-semibold text-gray-800">
                      审核要点{index + 1}：{auditPoint.name}
                    </span>
                  </button>
                </CollapsibleTrigger>
                <div className="flex items-center gap-2">
                  <Checkbox
                    checked={auditPoint.enabled}
                    onCheckedChange={(checked) =>
                      toggleAuditPoint(auditPoint.id, checked as boolean)
                    }
                    onClick={(e) => e.stopPropagation()}
                  />
                  <span className="text-sm text-blue-600">启用</span>
                </div>
              </div>

              <CollapsibleContent className="px-4 pb-4">
                <div className="space-y-3">
                  <div>
                    <h4 className="text-sm font-medium mb-2">
                      审批规则（{auditPoint.rules.length}条）：
                    </h4>
                    <div className="space-y-2">
                      {auditPoint.rules.map((rule) => {
                        const isEditing = editingRule?.auditPointId === auditPoint.id && editingRule?.ruleId === rule.id

                        return (
                          <div key={rule.id} className="flex items-start gap-2">
                            <Checkbox
                              checked={rule.enabled}
                              onCheckedChange={(checked) =>
                                toggleRule(auditPoint.id, rule.id, checked as boolean)
                              }
                              className="mt-0.5"
                            />
                            <div className="flex-1">
                              {isEditing ? (
                                <div className="space-y-2">
                                  <Textarea
                                    value={editingContent}
                                    onChange={(e) => setEditingContent(e.target.value)}
                                    className="min-h-[60px] text-sm"
                                    autoFocus
                                  />
                                  <div className="flex gap-2">
                                    <Button
                                      size="sm"
                                      variant="default"
                                      onClick={saveEditing}
                                      className="h-7 px-2"
                                    >
                                      <Check className="h-3 w-3 mr-1" />
                                      保存
                                    </Button>
                                    <Button
                                      size="sm"
                                      variant="outline"
                                      onClick={cancelEditing}
                                      className="h-7 px-2"
                                    >
                                      <X className="h-3 w-3 mr-1" />
                                      取消
                                    </Button>
                                  </div>
                                </div>
                              ) : (
                                <div className="flex items-start justify-between group">
                                  <span className="text-sm text-gray-700 flex-1 pr-4">
                                    {rule.content}
                                  </span>
                                  <div className="flex gap-1 opacity-0 group-hover:opacity-100 transition-opacity">
                                    <button
                                      onClick={() => startEditing(auditPoint.id, rule.id, rule.content)}
                                      className="p-1 hover:bg-gray-100 rounded"
                                      title="编辑"
                                    >
                                      <Pencil className="h-3 w-3 text-gray-500" />
                                    </button>
                                    <button
                                      onClick={() => deleteRule(auditPoint.id, rule.id)}
                                      className="p-1 hover:bg-red-100 rounded"
                                      title="删除"
                                    >
                                      <Trash2 className="h-3 w-3 text-red-500" />
                                    </button>
                                  </div>
                                </div>
                              )}
                            </div>
                          </div>
                        )
                      })}
                    </div>
                  </div>

                  {/* 所需凭证 */}
                  {auditPoint.requiredCredentials && auditPoint.requiredCredentials.length > 0 && (
                    <div>
                      <h4 className="text-sm font-medium mb-2">
                        所需凭证（{auditPoint.requiredCredentials.length}项）：
                      </h4>
                      <div className="flex flex-wrap gap-2">
                        {auditPoint.requiredCredentials.map((credential, index) => (
                          <span
                            key={index}
                            className="inline-flex items-center px-3 py-1 rounded-full text-xs font-medium bg-blue-50 text-blue-700 border border-blue-200"
                          >
                            <span className="mr-1">📄</span>
                            {credential}
                          </span>
                        ))}
                      </div>
                    </div>
                  )}

                  <div className="mt-4">
                    <h4 className="text-sm font-medium mb-2">引用法规：</h4>
                    <div className="text-xs text-gray-500 bg-gray-50 p-3 rounded whitespace-pre-wrap">
                      {auditPoint.legalReference}
                    </div>
                  </div>
                </div>
              </CollapsibleContent>
            </Collapsible>
          </div>
        ))}
      </div>

      <div className="mt-6 flex justify-end gap-3">
        <Button variant="outline" size="sm">
          取消
        </Button>
        <Button
          onClick={onEnable}
          size="sm"
          disabled={enabledRulesCount === 0}
        >
          ✓ 确认并启用选中规则 ({enabledRulesCount}/{parseResult.totalRulesCount})
        </Button>
      </div>
    </div>
  )
}
