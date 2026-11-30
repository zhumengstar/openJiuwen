'use client'

import { useState, useEffect, useCallback, useRef } from 'react'

interface ThinkingDisplayProps {
  thinkingMessages: string[]
  isOpen?: boolean
  onClose?: () => void
  onThinkingComplete?: () => void
  isThinkingComplete?: boolean
}

export function ThinkingDisplay({
  thinkingMessages,
  isOpen = true,
  onClose,
  onThinkingComplete,
  isThinkingComplete = false
}: ThinkingDisplayProps) {
  const [isTyping, setIsTyping] = useState(false)
  const [isComplete, setIsComplete] = useState(false)
  const containerRef = useRef<HTMLDivElement>(null)
  const [isVisible, setIsVisible] = useState(isOpen)

  // 直接显示所有消息拼接的内容，不做打字效果
  const fullText = thinkingMessages.filter(m => m != null).join('')

  // 根据外部传入的完成状态更新本地状态
  useEffect(() => {
    if (isThinkingComplete && !isComplete) {
      setIsComplete(true)
      setIsTyping(false)
      onThinkingComplete?.()
    }
  }, [isThinkingComplete, isComplete, onThinkingComplete])

  // 自动滚动到底部
  const scrollToBottom = useCallback(() => {
    if (containerRef.current) {
      containerRef.current.scrollTop = containerRef.current.scrollHeight
    }
  }, [])

  // 当显示文本更新时自动滚动
  useEffect(() => {
    scrollToBottom()
  }, [fullText, scrollToBottom])

  // 显示/隐藏动画
  useEffect(() => {
    if (isOpen !== isVisible) {
      setIsVisible(isOpen)
    }
  }, [isOpen, isVisible])

  // 关闭面板
  const handleClose = useCallback(() => {
    onClose?.()
  }, [onClose])

  if (!isVisible) return null

  return (
    <div className="bg-white border border-gray-200 rounded-lg shadow-sm transition-all duration-300">
      {/* 头部 */}
      <div className="flex items-center justify-between p-4 border-b border-gray-200">
        <div className="flex items-center gap-2">
          <div className={`w-2 h-2 rounded-full ${isTyping ? 'bg-blue-500 animate-pulse' : isComplete ? 'bg-green-500' : 'bg-gray-300'}`} />
          <h3 className="text-sm font-medium text-gray-800">AI 思考过程</h3>
        </div>

        <div className="flex items-center gap-2">
          {/* 状态指示 */}
          {isTyping && (
            <span className="text-xs text-blue-500">思考中...</span>
          )}
          {isComplete && !isTyping && (
            <span className="text-xs text-green-600">思考完成</span>
          )}

          {/* 关闭按钮 */}
          <button
            onClick={handleClose}
            className="p-1 hover:bg-gray-100 rounded transition-colors"
            title="关闭"
          >
            <svg
              className="w-4 h-4 text-gray-500"
              fill="none"
              stroke="currentColor"
              viewBox="0 0 24 24"
            >
              <path
                strokeLinecap="round"
                strokeLinejoin="round"
                strokeWidth={2}
                d="M6 18L18 6M6 6l12 12"
              />
            </svg>
          </button>
        </div>
      </div>

      {/* 思考内容 - 拼接显示 */}
      <div
        ref={containerRef}
        className="p-4 max-h-96 overflow-y-auto bg-gray-50"
      >
        {fullText && (
          <div className="text-sm text-gray-700 leading-relaxed whitespace-pre-wrap">
            {fullText}
            {isTyping && (
              <span className="inline-block w-0.5 h-4 bg-gray-400 ml-0.5 align-middle animate-pulse" />
            )}
          </div>
        )}

        {/* 空状态 */}
        {!fullText && !isTyping && (
          <div className="text-center py-8 text-gray-500">
            <p>暂无思考内容</p>
          </div>
        )}
      </div>

      {/* 底部状态栏 */}
      <div className="px-4 py-2 bg-gray-50 border-t border-gray-200">
        <div className="flex items-center justify-between text-xs text-gray-500">
          <div className="flex items-center gap-2">
            {isTyping && (
              <span className="flex items-center gap-1">
                <span className="w-2 h-2 bg-blue-500 rounded-full animate-pulse" />
                思考中
              </span>
            )}
            {isComplete && !isTyping && (
              <span className="flex items-center gap-1 text-green-600">
                <span>✓</span>
                思考完成
              </span>
            )}
          </div>

          <button
            onClick={handleClose}
            className="text-blue-600 hover:text-blue-700 transition-colors"
          >
            收起
          </button>
        </div>
      </div>
    </div>
  )
}