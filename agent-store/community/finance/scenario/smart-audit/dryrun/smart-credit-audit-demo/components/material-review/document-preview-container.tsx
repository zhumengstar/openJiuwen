/**
 * Document Preview Container
 *
 * Wraps the DocumentPreview component and connects it to Material data
 * Fetches material files based on the current material ID
 */

'use client'

import { useMaterialFiles } from '@/hooks/use-material-files'
import { useValidationResults } from '@/hooks/use-validation-results'
import { DocumentPreview } from './document-preview'
import { Material } from '@/types/material'

interface DocumentPreviewContainerProps {
  material?: Material
  'data-testid'?: string
  activeTab?: 'parse' | 'validation'
  onUpdateMaterial?: () => void
}

export function DocumentPreviewContainer({
  material,
  'data-testid': testId,
  activeTab = 'parse',
  onUpdateMaterial,
}: DocumentPreviewContainerProps) {
  const {
    files,
    isLoading,
    currentPage,
    setCurrentPage,
  } = useMaterialFiles(material?.id || '')

  const { validationData } = useValidationResults(material?.id || '')

  // Get error pages from validation results
  const errorPages = new Set<number>()
  let hasFailures = false

  validationData?.items.forEach(item => {
    if (item.validationStatus === 'failed') {
      hasFailures = true
      if (item.affectedPages) {
        item.affectedPages.forEach(page => errorPages.add(page))
      }
    }
  })

  // Show update button only when on validation tab AND there are failures
  const showUpdateButton = activeTab === 'validation' && hasFailures

  const handleUpdateMaterial = () => {
    if (onUpdateMaterial) {
      onUpdateMaterial()
    }
  }

  if (!material) {
    return (
      <div
        data-testid={testId}
        className="flex-1 flex items-center justify-center bg-gray-50 border-l border-r border-gray-200"
      >
        <div className="text-center text-gray-500">
          <p className="text-lg font-medium">请选择材料</p>
          <p className="text-sm mt-2">从左侧导航选择要预览的材料</p>
        </div>
      </div>
    )
  }

  return (
    <div
      data-testid={testId}
      className="flex-1 flex flex-col bg-white border-l border-r border-gray-200 overflow-hidden"
    >
      <DocumentPreview
        files={files}
        currentPage={currentPage}
        isLoading={isLoading}
        errorPages={errorPages}
        onPageChange={setCurrentPage}
      />
    </div>
  )
}
