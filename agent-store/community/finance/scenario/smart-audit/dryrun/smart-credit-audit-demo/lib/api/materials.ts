import { supabase } from '@/lib/supabase/client';
import type { Application } from '@/types/application'
import type { Material as MaterialType, MaterialStatus, RejectionReason } from '@/types/material'
import { PERSONAL_CREDIT_MATERIALS } from '@/types/material'

export interface Material {
  id: string;
  application_id: string;
  material_type_id: string;
  upload_status: string;
  validation_status: string;
  uploaded_by: string;
  validated_by: string;
  uploaded_at: string;
  validated_at: string;
  material_type?: {
    type_name: string;
  };
}

export interface MaterialFile {
  id: string;
  material_id: string;
  file_name: string;
  file_path: string;
  file_size: number;
  file_type: string;
  page_number: number;
  uploaded_at: string;
}

/**
 * 获取申请的打回原因 (Demo Data)
 */
export async function getRejectionReasons(applicationNumber: string): Promise<RejectionReason[]> {
  // Demo data for Demo Applicant's application
  if (applicationNumber.includes('CR0000000002') || applicationNumber === 'CR0000000002') {
    return [
      {
        id: '1',
        applicationId: 'CR0000000002',
        materialId: 'CR0000000002-bank_statement',
        materialName: '银行流水',
        reason: `【图像质量问题】
银行流水第1页、第2页出现反光，影响字段准确提取。

补件要求：
- 重新拍摄或扫描
- 无遮挡物（如塑料袋）
- 无反光
- 图像清晰可辨`,
        rejectedBy: 'RFV',
        rejectedAt: '2026-01-26T10:15:43Z',
      },
    ];
  }

  return [];
}

/**
 * 获取材料的文件列表
 */
export async function getMaterialFiles(materialId: string): Promise<MaterialFile[]> {
  const USE_LOCAL_DB = process.env.NEXT_PUBLIC_USE_LOCAL_DB === 'true';

  if (USE_LOCAL_DB) {
    // 演示模式：返回客户甲申请的银行流水文件
    if (materialId === 'CR0000000002-bank_statement' || materialId === 'c0000002-0000-0000-0000-000000000002') {
      return [
        {
          id: 'd0000001-0000-0000-0000-000000000001',
          material_id: materialId,
          file_name: '银行流水-第1页.jpg',
          file_path: '/demo-files/bank-statement-page1.jpg',
          file_size: 1024000,
          file_type: 'image/jpeg',
          page_number: 1,
          uploaded_at: '2026-01-20T09:20:00+08:00'
        },
        {
          id: 'd0000002-0000-0000-0000-000000000002',
          material_id: materialId,
          file_name: '银行流水-第2页.jpg',
          file_path: '/demo-files/bank-statement-page2.jpg',
          file_size: 1024000,
          file_type: 'image/jpeg',
          page_number: 2,
          uploaded_at: '2026-01-20T09:20:00+08:00'
        },
        {
          id: 'd0000003-0000-0000-0000-000000000003',
          material_id: materialId,
          file_name: '银行流水-第3页.jpg',
          file_path: '/demo-files/bank-statement-page3.jpg',
          file_size: 1024000,
          file_type: 'image/jpeg',
          page_number: 3,
          uploaded_at: '2026-01-20T09:20:00+08:00'
        }
      ];
    }
    return [];
  }

  try {
    const { data, error } = await supabase
      .from('material_files')
      .select('*')
      .eq('material_id', materialId)
      .order('page_number', { ascending: true });

    if (error) throw error;

    return data || [];
  } catch (error) {
    console.error('Failed to fetch material files:', error);
    throw error;
  }
}

/**
 * 上传文件到 Supabase Storage (Demo: simulated)
 */
export async function uploadFile(
  file: File,
  applicationNumber: string,
  materialType: string
): Promise<string> {
  // Demo: simulate file upload
  // In production, this would upload to Supabase Storage
  await new Promise(resolve => setTimeout(resolve, 500));

  // Return a mock URL
  return `https://demo-storage.supabase.co/materials/${applicationNumber}/${materialType}/${file.name}`;
}

/**
 * 创建材料文件记录 (Demo: simulated)
 */
export async function createMaterialFile(
  materialId: string,
  fileName: string,
  filePath: string,
  fileSize: number,
  fileType: string,
  pageNumber: number
): Promise<MaterialFile> {
  // Demo: simulate creating file record
  await new Promise(resolve => setTimeout(resolve, 200));

  return {
    id: `file-${Date.now()}-${pageNumber}`,
    material_id: materialId,
    file_name: fileName,
    file_path: filePath,
    file_size: fileSize,
    file_type: fileType,
    page_number: pageNumber,
    uploaded_at: new Date().toISOString(),
  };
}

/**
 * 更新材料状态 (Demo: simulated)
 */
export async function updateMaterialStatus(
  materialId: string,
  uploadStatus: string,
  validationStatus: string,
  uploadedBy?: string
): Promise<void> {
  // Demo: simulate updating material status
  await new Promise(resolve => setTimeout(resolve, 200));
  console.log('Demo: Updated material status', {
    materialId,
    uploadStatus,
    validationStatus,
    uploadedBy,
  });
}

/**
 * 提交补件（更新申请状态） (Demo: simulated)
 */
export async function submitSupplement(
  applicationNumber: string,
  operatorId: string,
  materialIds: string[]
): Promise<void> {
  // Demo: simulate submitting supplement
  await new Promise(resolve => setTimeout(resolve, 500));

  console.log('Demo: Submitted supplement', {
    applicationNumber,
    operatorId,
    materialIds,
    timestamp: new Date().toISOString(),
  });

  // In production, this would:
  // 1. Update application status to "材料录入审核 - 待审核"
  // 2. Create operation log
  // 3. Send notification to review officers
}

/**
 * 获取待补件的材料 (Demo Data)
 */
export async function getPendingSupplementMaterials(applicationNumber: string): Promise<Material[]> {
  // Demo data for Demo Applicant's application
  if (applicationNumber.includes('CR0000000002') || applicationNumber === 'CR0000000002') {
    return [
      {
        id: 'material-1',
        application_id: 'CR0000000002',
        material_type_id: 'type-bank-statement',
        upload_status: '待补充',
        validation_status: '待补件',
        uploaded_by: 'user-1',
        validated_by: 'user-2',
        uploaded_at: '2026-01-26T09:30:00Z',
        validated_at: '2026-01-26T10:15:43Z',
        material_type: {
          type_name: '银行流水',
        },
      },
    ];
  }

  return [];
}

/**
 * DEMO DATA FUNCTIONS
 * These functions provide demo data for the material review page
 * In production, these would be replaced with actual Supabase queries
 */

/**
 * Get application by number (demo data)
 */
export async function getApplicationByNumber(applicationNumber: string): Promise<Application> {
  // Demo data - Demo Applicant's application
  if (applicationNumber === 'CR0000000002') {
    return {
      applicationNumber: 'CR0000000002',
      applicantName: '客户甲',
      applicantIdNumber: '000000********0000',
      loanType: '个人信用贷',
      applicationAmount: 600000,
      status: '材料审核中',
      submitTime: '2026-01-26T09:30:00',
      currentHandler: 'RFV',
      isHighlight: true,
    }
  }

  throw new Error('Application not found')
}

/**
 * Get materials by application number (demo data)
 * Returns 8 materials for personal credit, with 7 passed and bank_statement pending
 */
export async function getMaterialsByApplicationNumber(
  applicationNumber: string
): Promise<MaterialType[]> {
  const application = await getApplicationByNumber(applicationNumber)

  // Create materials based on personal credit material types
  const materials: MaterialType[] = PERSONAL_CREDIT_MATERIALS.map((template) => {
    // Default: all materials are passed except bank_statement
    let status: MaterialStatus = 'passed'

    // Bank statement is pending for review (first review scenario)
    if (template.type === 'bank_statement') {
      status = 'pending'
    }

    return {
      id: `${application.applicationNumber}-${template.type}`,
      applicationId: application.applicationNumber,
      materialType: template.type,
      materialName: template.name,
      category: template.category,
      status,
      isRequired: true,
      sortOrder: template.sortOrder,
    }
  })

  return materials
}

/**
 * Get material progress (completed / total)
 */
export function getMaterialProgress(materials: MaterialType[]): { completed: number; total: number } {
  const total = materials.length
  const completed = materials.filter((m) => m.status === 'passed').length

  return { completed, total }
}

/**
 * Approve material - update status to passed (Demo: simulated)
 */
export async function approveMaterial(materialId: string): Promise<void> {
  // Demo: simulate approving material
  await new Promise(resolve => setTimeout(resolve, 300));
  console.log('Demo: Approved material', { materialId, timestamp: new Date().toISOString() });
}
