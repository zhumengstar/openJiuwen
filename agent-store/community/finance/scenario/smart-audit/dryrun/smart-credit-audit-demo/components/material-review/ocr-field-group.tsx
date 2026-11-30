/**
 * OCR Field Group Component
 *
 * Groups related OCR fields together with a title
 */

'use client'

import React from 'react'

interface OcrFieldGroupProps {
  title: string
  children: React.ReactNode
}

export function OcrFieldGroup({ title, children }: OcrFieldGroupProps) {
  return (
    <div className="space-y-3">
      <h4 className="text-sm font-medium text-gray-700">{title}</h4>
      <div className="grid grid-cols-2 gap-4 p-4 bg-gray-50 rounded-lg">
        {children}
      </div>
    </div>
  )
}
