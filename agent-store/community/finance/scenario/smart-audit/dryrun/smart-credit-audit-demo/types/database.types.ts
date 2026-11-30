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
      applications: {
        Row: {
          id: string
          application_number: string
          applicant_name: string
          applicant_id_number: string
          application_type: '个人信贷' | '企业信贷'
          amount: number
          stage: '材料上传录入' | '材料录入审核' | '信贷业务审批'
          status: string
          created_at: string
          updated_at: string
          created_by: string
          updated_by: string
        }
        Insert: {
          id?: string
          application_number: string
          applicant_name: string
          applicant_id_number: string
          application_type: '个人信贷' | '企业信贷'
          amount: number
          stage: '材料上传录入' | '材料录入审核' | '信贷业务审批'
          status: string
          created_at?: string
          updated_at?: string
          created_by: string
          updated_by: string
        }
        Update: {
          id?: string
          application_number?: string
          applicant_name?: string
          applicant_id_number?: string
          application_type?: '个人信贷' | '企业信贷'
          amount?: number
          stage?: '材料上传录入' | '材料录入审核' | '信贷业务审批'
          status?: string
          created_at?: string
          updated_at?: string
          created_by?: string
          updated_by?: string
        }
      }
      rules: {
        Row: {
          id: string
          rule_name: string
          rule_type: string
          rule_content: Json
          created_at: string
          updated_at: string
          created_by: string
          updated_by: string
        }
        Insert: {
          id?: string
          rule_name: string
          rule_type: string
          rule_content: Json
          created_at?: string
          updated_at?: string
          created_by: string
          updated_by: string
        }
        Update: {
          id?: string
          rule_name?: string
          rule_type?: string
          rule_content?: Json
          created_at?: string
          updated_at?: string
          created_by?: string
          updated_by?: string
        }
      }
    }
    Views: {
      [_ in never]: never
    }
    Functions: {
      [_ in never]: never
    }
    Enums: {
      [_ in never]: never
    }
  }
}
