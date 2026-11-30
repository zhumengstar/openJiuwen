/**
 * 材料打回 API
 * 处理材料打回和状态更新
 */

export interface RejectMaterialRequest {
  applicationNumber: string
  materialId: string
  materialName: string
  reason: string
  reviewerId: string
  reviewerName: string
}

export interface RejectMaterialResponse {
  success: boolean
  message: string
  applicationNumber: string
}

/**
 * 打回材料
 * In production: this would call Supabase API to:
 * 1. Update application status to "待补件"
 * 2. Create rejection record
 * 3. Trigger notification to customer manager
 */
export async function rejectMaterial(
  request: RejectMaterialRequest
): Promise<RejectMaterialResponse> {
  // For demo: simulate API call
  await new Promise(resolve => setTimeout(resolve, 500))

  // Mock success response
  return {
    success: true,
    message: '材料已打回，已通知客户经理重新上传',
    applicationNumber: request.applicationNumber
  }
}

/**
 * 审核通过材料
 */
export async function approveMaterial(
  applicationNumber: string,
  materialId: string,
  reviewerId: string
): Promise<{ success: boolean; message: string }> {
  // For demo: simulate API call
  await new Promise(resolve => setTimeout(resolve, 500))

  return {
    success: true,
    message: '材料审核通过'
  }
}
