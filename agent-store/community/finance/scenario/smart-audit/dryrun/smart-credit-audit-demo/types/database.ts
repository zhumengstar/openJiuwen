/**
 * 数据库类型定义
 * 从 Supabase Schema 生成
 */

export type Json =
  | string
  | number
  | boolean
  | null
  | { [key: string]: Json | undefined }
  | Json[]

export interface Database {
  public: {
    Tables: {
      roles: {
        Row: {
          id: string
          role_name: string
          description: string | null
          created_at: string
        }
        Insert: {
          id?: string
          role_name: string
          description?: string | null
          created_at?: string
        }
        Update: {
          id?: string
          role_name?: string
          description?: string | null
          created_at?: string
        }
      }
      users: {
        Row: {
          id: string
          role_id: string
          name: string
          username: string
          email: string | null
          created_at: string
        }
        Insert: {
          id?: string
          role_id: string
          name: string
          username: string
          email?: string | null
          created_at?: string
        }
        Update: {
          id?: string
          role_id?: string
          name?: string
          username?: string
          email?: string | null
          created_at?: string
        }
      }
      stages: {
        Row: {
          id: string
          stage_name: string
          sort_order: number
          description: string | null
          created_at: string
        }
        Insert: {
          id?: string
          stage_name: string
          sort_order: number
          description?: string | null
          created_at?: string
        }
        Update: {
          id?: string
          stage_name?: string
          sort_order?: number
          description?: string | null
          created_at?: string
        }
      }
      statuses: {
        Row: {
          id: string
          stage_id: string
          status_name: string
          status_type: '进行中' | '成功' | '失败' | '待处理'
          sort_order: number
          description: string | null
          created_at: string
        }
        Insert: {
          id?: string
          stage_id: string
          status_name: string
          status_type: '进行中' | '成功' | '失败' | '待处理'
          sort_order: number
          description?: string | null
          created_at?: string
        }
        Update: {
          id?: string
          stage_id?: string
          status_name?: string
          status_type?: '进行中' | '成功' | '失败' | '待处理'
          sort_order?: number
          description?: string | null
          created_at?: string
        }
      }
      applications: {
        Row: {
          id: string
          application_number: string
          applicant_name: string
          id_number: string
          bank_account: string | null
          application_amount: number
          application_type: '个人信贷' | '企业信贷'
          current_stage_id: string
          current_status_id: string
          created_by: string
          created_at: string
          updated_at: string
        }
        Insert: {
          id?: string
          application_number: string
          applicant_name: string
          id_number: string
          bank_account?: string | null
          application_amount: number
          application_type: '个人信贷' | '企业信贷'
          current_stage_id: string
          current_status_id: string
          created_by: string
          created_at?: string
          updated_at?: string
        }
        Update: {
          id?: string
          application_number?: string
          applicant_name?: string
          id_number?: string
          bank_account?: string | null
          application_amount?: number
          application_type?: '个人信贷' | '企业信贷'
          current_stage_id?: string
          current_status_id?: string
          created_by?: string
          created_at?: string
          updated_at?: string
        }
      }
      material_types: {
        Row: {
          id: string
          type_name: string
          applicable_type: '个人信贷' | '企业信贷' | '通用'
          is_required: boolean
          sort_order: number
          description: string | null
          created_at: string
        }
        Insert: {
          id?: string
          type_name: string
          applicable_type: '个人信贷' | '企业信贷' | '通用'
          is_required?: boolean
          sort_order: number
          description?: string | null
          created_at?: string
        }
        Update: {
          id?: string
          type_name?: string
          applicable_type?: '个人信贷' | '企业信贷' | '通用'
          is_required?: boolean
          sort_order?: number
          description?: string | null
          created_at?: string
        }
      }
      materials: {
        Row: {
          id: string
          application_id: string
          material_type_id: string
          upload_status: '未上传' | '已上传' | '待补充'
          validation_status: '未校验' | '待审核' | '审核中' | '通过' | '不通过' | '待补件'
          uploaded_by: string | null
          validated_by: string | null
          uploaded_at: string | null
          validated_at: string | null
          created_at: string
          updated_at: string
        }
        Insert: {
          id?: string
          application_id: string
          material_type_id: string
          upload_status?: '未上传' | '已上传' | '待补充'
          validation_status?: '未校验' | '待审核' | '审核中' | '通过' | '不通过' | '待补件'
          uploaded_by?: string | null
          validated_by?: string | null
          uploaded_at?: string | null
          validated_at?: string | null
          created_at?: string
          updated_at?: string
        }
        Update: {
          id?: string
          application_id?: string
          material_type_id?: string
          upload_status?: '未上传' | '已上传' | '待补充'
          validation_status?: '未校验' | '待审核' | '审核中' | '通过' | '不通过' | '待补件'
          uploaded_by?: string | null
          validated_by?: string | null
          uploaded_at?: string | null
          validated_at?: string | null
          created_at?: string
          updated_at?: string
        }
      }
      material_files: {
        Row: {
          id: string
          material_id: string
          file_name: string
          file_path: string
          file_size: number | null
          file_type: string | null
          page_number: number
          uploaded_at: string
        }
        Insert: {
          id?: string
          material_id: string
          file_name: string
          file_path: string
          file_size?: number | null
          file_type?: string | null
          page_number?: number
          uploaded_at?: string
        }
        Update: {
          id?: string
          material_id?: string
          file_name?: string
          file_path?: string
          file_size?: number | null
          file_type?: string | null
          page_number?: number
          uploaded_at?: string
        }
      }
      ocr_results: {
        Row: {
          id: string
          file_id: string
          parsed_data: Json
          confidence_score: number | null
          ocr_engine: string | null
          parsed_at: string
        }
        Insert: {
          id?: string
          file_id: string
          parsed_data: Json
          confidence_score?: number | null
          ocr_engine?: string | null
          parsed_at?: string
        }
        Update: {
          id?: string
          file_id?: string
          parsed_data?: Json
          confidence_score?: number | null
          ocr_engine?: string | null
          parsed_at?: string
        }
      }
      validation_results: {
        Row: {
          id: string
          material_id: string
          rule_name: string
          rule_category: string | null
          rule_result: '通过' | '不通过' | '警告'
          error_message: string | null
          error_details: Json | null
          validated_at: string
        }
        Insert: {
          id?: string
          material_id: string
          rule_name: string
          rule_category?: string | null
          rule_result: '通过' | '不通过' | '警告'
          error_message?: string | null
          error_details?: Json | null
          validated_at?: string
        }
        Update: {
          id?: string
          material_id?: string
          rule_name?: string
          rule_category?: string | null
          rule_result?: '通过' | '不通过' | '警告'
          error_message?: string | null
          error_details?: Json | null
          validated_at?: string
        }
      }
      operation_logs: {
        Row: {
          id: string
          application_id: string
          operator_id: string
          operation_type: string
          operation_content: string
          metadata: Json | null
          created_at: string
        }
        Insert: {
          id?: string
          application_id: string
          operator_id: string
          operation_type: string
          operation_content: string
          metadata?: Json | null
          created_at?: string
        }
        Update: {
          id?: string
          application_id?: string
          operator_id?: string
          operation_type?: string
          operation_content?: string
          metadata?: Json | null
          created_at?: string
        }
      }
      rejection_reasons: {
        Row: {
          id: string
          material_id: string | null
          material_type_id: string | null
          reason_category: string
          reason_text: string
          is_predefined: boolean
          created_by: string | null
          created_at: string
        }
        Insert: {
          id?: string
          material_id?: string | null
          material_type_id?: string | null
          reason_category: string
          reason_text: string
          is_predefined?: boolean
          created_by?: string | null
          created_at?: string
        }
        Update: {
          id?: string
          material_id?: string | null
          material_type_id?: string | null
          reason_category?: string
          reason_text?: string
          is_predefined?: boolean
          created_by?: string | null
          created_at?: string
        }
      }
      notifications: {
        Row: {
          id: string
          recipient_id: string
          application_id: string | null
          notification_type: string
          title: string
          content: string
          is_read: boolean
          created_at: string
        }
        Insert: {
          id?: string
          recipient_id: string
          application_id?: string | null
          notification_type: string
          title: string
          content: string
          is_read?: boolean
          created_at?: string
        }
        Update: {
          id?: string
          recipient_id?: string
          application_id?: string | null
          notification_type?: string
          title?: string
          content?: string
          is_read?: boolean
          created_at?: string
        }
      }
    }
    Views: {}
    Functions: {}
    Enums: {}
  }
}

// 便捷类型导出
export type Role = Database['public']['Tables']['roles']['Row']
export type User = Database['public']['Tables']['users']['Row']
export type Stage = Database['public']['Tables']['stages']['Row']
export type Status = Database['public']['Tables']['statuses']['Row']
export type Application = Database['public']['Tables']['applications']['Row']
export type MaterialType = Database['public']['Tables']['material_types']['Row']
export type Material = Database['public']['Tables']['materials']['Row']
export type MaterialFile = Database['public']['Tables']['material_files']['Row']
export type OcrResult = Database['public']['Tables']['ocr_results']['Row']
export type ValidationResult = Database['public']['Tables']['validation_results']['Row']
export type OperationLog = Database['public']['Tables']['operation_logs']['Row']
export type RejectionReason = Database['public']['Tables']['rejection_reasons']['Row']
export type Notification = Database['public']['Tables']['notifications']['Row']

// 关联查询类型
export type ApplicationWithRelations = Application & {
  stages?: Stage
  statuses?: Status
  users?: User
}

export type MaterialWithRelations = Material & {
  applications?: Application
  material_types?: MaterialType
  users?: User
}

export type UserWithRole = User & {
  roles?: Role
}
