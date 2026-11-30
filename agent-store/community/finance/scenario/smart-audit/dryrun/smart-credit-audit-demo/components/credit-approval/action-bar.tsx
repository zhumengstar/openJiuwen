/**
 * ActionBar Component
 *
 * Fixed bottom action bar with smart button states based on exception status.
 * Shows AI recommendations and highlights appropriate actions.
 *
 * @component
 */

interface ActionBarProps {
  hasExceptions: boolean
  exceptionCount: number
  onReject: () => void
  onApprove: () => void
  /** 是否显示 AI 建议（四个审核卡片都完成后才显示） */
  showAIRecommendation?: boolean
}

export function ActionBar({
  hasExceptions,
  exceptionCount,
  onReject,
  onApprove,
  showAIRecommendation = false,
}: ActionBarProps) {
  return (
    <div
      className="fixed bottom-0 left-0 right-0 h-[88px] bg-white border-t border-gray-200 z-50"
      data-testid="action-bar"
    >
      <div className="max-w-7xl mx-auto px-6 h-full flex flex-col items-center justify-center">
        {/* AI Recommendation */}
        {showAIRecommendation && (
          <div className="text-sm text-gray-600 mb-3">
            {hasExceptions ? (
              <span>
                AI建议：<span className="font-medium text-red-600">拒绝</span>（基于
                {exceptionCount}条严重异常）
              </span>
            ) : (
              <span>
                AI建议：<span className="font-medium text-green-600">通过</span>
              </span>
            )}
          </div>
        )}

        {/* Action Buttons */}
        <div className="flex items-center gap-4">
          <button
            onClick={onReject}
            className={`h-10 px-6 rounded-md font-medium transition-colors ${
              hasExceptions
                ? 'bg-red-600 hover:bg-red-700 text-white'
                : 'bg-white border border-gray-300 text-gray-700 hover:bg-gray-50'
            }`}
          >
            ✗ 拒绝
            {hasExceptions && (
              <span className="ml-2 text-xs bg-red-100 text-red-600 px-2 py-0.5 rounded-full">
                AI推荐
              </span>
            )}
          </button>

          <button
            onClick={onApprove}
            className={`h-10 px-6 rounded-md font-medium transition-colors ${
              hasExceptions
                ? 'bg-amber-100 text-amber-700 border border-amber-300 hover:bg-amber-200'
                : 'bg-green-600 hover:bg-green-700 text-white'
            }`}
          >
            ✓ {hasExceptions ? '强制通过' : '通过'}
            {hasExceptions && <span className="ml-2 text-xs text-amber-600">需填写理由</span>}
          </button>
        </div>
      </div>
    </div>
  )
}
