/**
 * Material Upload API
 *
 * Handles material file upload and validation revalidation workflow
 * Demo environment: Uses good case files for demonstration
 */

import type { MaterialFile } from './materials'

/**
 * Upload files and update material (Demo: switches to good case)
 *
 * In production, this would:
 * 1. Upload files to Supabase Storage
 * 2. Create material_files records
 * 3. Update material status
 * 4. Trigger revalidation
 *
 * In demo:
 * 1. Simulate upload delay
 * 2. Return good case file paths
 * 3. Update status to indicate success
 */
export async function uploadMaterialFiles(
  applicationNumber: string,
  materialType: string,
  files: File[]
): Promise<MaterialFile[]> {
  // Simulate upload delay
  await new Promise((resolve) => setTimeout(resolve, 1000))

  // Demo: Return good case file paths
  // In real app, files would be uploaded to storage and paths returned
  const goodCaseFiles: MaterialFile[] = [
    {
      id: `file-good-${Date.now()}-1`,
      material_id: `${applicationNumber}-${materialType}`,
      file_name: '正常流水第一页.jpg',
      file_path: '/demo-files/bank-statement-good-page1.jpg',
      file_size: 1024000,
      file_type: 'image/jpeg',
      page_number: 1,
      uploaded_at: new Date().toISOString(),
    },
    {
      id: `file-good-${Date.now()}-2`,
      material_id: `${applicationNumber}-${materialType}`,
      file_name: '正常流水第二页.jpg',
      file_path: '/demo-files/bank-statement-good-page2.jpg',
      file_size: 1024000,
      file_type: 'image/jpeg',
      page_number: 2,
      uploaded_at: new Date().toISOString(),
    },
    {
      id: `file-good-${Date.now()}-3`,
      material_id: `${applicationNumber}-${materialType}`,
      file_name: '正常流水第三页.jpg',
      file_path: '/demo-files/bank-statement-good-page3.jpg',
      file_size: 1024000,
      file_type: 'image/jpeg',
      page_number: 3,
      uploaded_at: new Date().toISOString(),
    },
  ]

  console.log('Demo: Uploaded material files', {
    applicationNumber,
    materialType,
    fileCount: files.length,
    timestamp: new Date().toISOString(),
  })

  return goodCaseFiles
}

/**
 * Revalidate material after file update (Demo: returns all passed)
 *
 * In production, this would:
 * 1. Trigger OCR service
 * 2. Run validation rules
 * 3. Update validation status
 *
 * In demo:
 * 1. Simulate validation delay
 * 2. Return "all passed" validation result
 */
export async function revalidateMaterial(
  applicationNumber: string,
  materialType: string
): Promise<{
  summary: {
    passed: number
    failed: number
    total: number
  }
  items: Array<{
    id: string
    ruleName: string
    validationStatus: 'passed' | 'failed'
    failureReason: string | null
    affectedPages: number[]
  }>
}> {
  // Simulate validation delay
  await new Promise((resolve) => setTimeout(resolve, 800))

  // Demo: Return all passed validation
  const allPassedValidation = {
    summary: {
      passed: 3,
      failed: 0,
      total: 3,
    },
    items: [
      {
        id: 'image_quality',
        ruleName: '图像完整性',
        validationStatus: 'passed' as const,
        failureReason: null,
        affectedPages: [],
      },
      {
        id: 'content_completeness',
        ruleName: '内容完整性',
        validationStatus: 'passed' as const,
        failureReason: null,
        affectedPages: [],
      },
      {
        id: 'period_completeness',
        ruleName: '周期完整性',
        validationStatus: 'passed' as const,
        failureReason: null,
        affectedPages: [],
      },
    ],
  }

  console.log('Demo: Revalidated material', {
    applicationNumber,
    materialType,
    result: 'all_passed',
    timestamp: new Date().toISOString(),
  })

  return allPassedValidation
}

/**
 * Update material status after upload and validation
 */
export async function updateMaterialStatusAfterUpload(
  materialId: string,
  validationStatus: 'passed' | 'pending' | 'failed'
): Promise<void> {
  // Demo: Simulate status update
  await new Promise((resolve) => setTimeout(resolve, 300))

  console.log('Demo: Updated material status', {
    materialId,
    uploadStatus: 'completed',
    validationStatus,
    timestamp: new Date().toISOString(),
  })
}
