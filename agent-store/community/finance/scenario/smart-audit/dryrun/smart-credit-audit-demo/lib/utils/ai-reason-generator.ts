/**
 * AI 打回原因生成器
 * 根据校验失败项生成结构化的打回原因
 */

import type { ValidationItem } from '@/types/validation'

export function generateAiRejectionReason(
  validationItems: ValidationItem[],
  materialName: string = '材料'
): string {
  const failedItems = validationItems.filter(
    item => item.validationStatus === 'failed'
  )

  if (failedItems.length === 0) {
    return '材料完整性校验通过'
  }

  let reason = `根据材料完整性校验，发现以下问题：\n\n`

  failedItems.forEach((item, index) => {
    reason += `${index + 1}. ${item.ruleName}不合格\n`

    if (item.failureReason) {
      reason += `   - 问题：${item.failureReason}\n`
    }

    if (item.affectedPages && item.affectedPages.length > 0) {
      const pageList = item.affectedPages.map(p => `第${p}页`).join('、')
      reason += `   - 涉及页面：${pageList}\n`
    }

    // 添加建议
    const suggestion = getSuggestionForRule(item.ruleName)
    if (suggestion) {
      reason += `   - 建议：${suggestion}\n`
    }

    reason += '\n'
  })

  reason += `请重新上传符合要求的${materialName}。`

  return reason
}

/**
 * 根据校验规则名称返回改进建议
 */
function getSuggestionForRule(ruleName: string): string {
  const suggestions: Record<string, string> = {
    '图像完整性': '请在自然光下重新拍摄，避免高光反射、遮挡和模糊',
    '周期完整性': '请提供完整的连续时间段材料',
    '内容完整性': '请确保材料包含所有必需字段和信息',
    '字段完整性': '请确保所有必填字段都已填写完整',
    '一致性校验': '请核对材料中的信息是否一致',
    '时效性校验': '请提供符合时效要求的最新材料',
    '有效性校验': '请确保材料在有效期内且符合规范'
  }

  return suggestions[ruleName] || '请按照要求重新准备材料'
}

/**
 * 简化版：生成简短的打回原因（用于通知）
 */
export function generateShortRejectionReason(
  validationItems: ValidationItem[]
): string {
  const failedItems = validationItems.filter(
    item => item.validationStatus === 'failed'
  )

  if (failedItems.length === 0) {
    return '校验通过'
  }

  if (failedItems.length === 1) {
    return failedItems[0].failureReason || `${failedItems[0].ruleName}不合格`
  }

  const reasons = failedItems.map(item => item.ruleName).join('、')
  return `${reasons}不合格`
}
