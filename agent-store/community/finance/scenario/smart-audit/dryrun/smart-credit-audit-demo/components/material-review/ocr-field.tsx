/**
 * OCR Field Component
 *
 * Displays a single OCR field with label and value
 * Supports click interaction for coordinate highlighting
 */

'use client'

import React from 'react'

interface OcrFieldProps {
  label: string
  value: string
  onClick?: () => void
}

export function OcrField({ label, value, onClick }: OcrFieldProps) {
  return (
    <div className="flex flex-col">
      <span className="text-xs text-gray-500 mb-1">{label}</span>
      <span
        className={`text-sm font-medium ${
          onClick ? 'cursor-pointer hover:text-blue-600 transition-colors' : ''
        }`}
        onClick={onClick}
        role={onClick ? 'button' : undefined}
        tabIndex={onClick ? 0 : undefined}
        onKeyDown={
          onClick
            ? (e) => {
                if (e.key === 'Enter' || e.key === ' ') {
                  e.preventDefault()
                  onClick()
                }
              }
            : undefined
        }
      >
        {value}
      </span>
    </div>
  )
}
