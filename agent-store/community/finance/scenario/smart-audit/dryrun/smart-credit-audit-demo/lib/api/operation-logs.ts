/**
 * Operation Logs API
 */

import { supabase } from '@/lib/supabase/client'
import type { OperationLog } from '@/types/operation-log'

const USE_LOCAL_DB = process.env.NEXT_PUBLIC_USE_LOCAL_DB === 'true';

// 演示用硬编码操作日志
const DEMO_LOGS: Record<string, OperationLog[]> = {
  'b0000001-0000-0000-0000-000000000001': [
    {
      id: 'd3000001-0000-0000-0000-000000000001',
      applicationId: 'b0000001-0000-0000-0000-000000000001',
      operatorId: 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
      operatorName: 'MJU',
      operatorRole: '客户经理',
      operationType: '创建申请',
      operationContent: '客户经理MJU创建信贷申请 CR0000000002',
      metadata: {
        application_number: 'CR0000000002',
        applicant_name: '客户甲',
        amount: 50000.00
      },
      createdAt: '2026-01-20T09:00:00+08:00'
    },
    {
      id: 'd3000002-0000-0000-0000-000000000002',
      applicationId: 'b0000001-0000-0000-0000-000000000001',
      operatorId: 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
      operatorName: 'MJU',
      operatorRole: '客户经理',
      operationType: '上传材料',
      operationContent: '上传材料：身份证',
      metadata: {
        material_type: '身份证'
      },
      createdAt: '2026-01-20T09:15:00+08:00'
    },
    {
      id: 'd3000003-0000-0000-0000-000000000003',
      applicationId: 'b0000001-0000-0000-0000-000000000001',
      operatorId: 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
      operatorName: 'MJU',
      operatorRole: '客户经理',
      operationType: '上传材料',
      operationContent: '上传材料：银行流水（3页）',
      metadata: {
        material_type: '银行流水',
        pages: 3
      },
      createdAt: '2026-01-20T09:20:00+08:00'
    }
  ]
};

export async function getOperationLogs(applicationId: string): Promise<OperationLog[]> {
  if (USE_LOCAL_DB) {
    // 演示模式：返回硬编码的操作日志
    return DEMO_LOGS[applicationId] || [];
  }

  const { data, error } = await supabase
    .from('operation_logs')
    .select(`
      id,
      application_id,
      operator_id,
      operation_type,
      operation_content,
      metadata,
      created_at,
      users (
        name,
        roles (
          role_name
        )
      )
    `)
    .eq('application_id', applicationId)
    .order('created_at', { ascending: false })

  if (error) {
    console.error('Error fetching operation logs:', error)
    throw error
  }

  // Transform data to match OperationLog type
  return (data || []).map((log: any) => ({
    id: log.id,
    applicationId: log.application_id,
    operatorId: log.operator_id,
    operatorName: log.users?.name || '系统',
    operatorRole: log.users?.roles?.role_name || '系统',
    operationType: log.operation_type,
    operationContent: log.operation_content,
    metadata: log.metadata,
    createdAt: log.created_at
  }))
}

export async function createOperationLog(log: Omit<OperationLog, 'id' | 'createdAt' | 'operatorName' | 'operatorRole'>): Promise<OperationLog> {
  if (USE_LOCAL_DB) {
    // 演示模式：模拟创建操作日志
    const newLog: OperationLog = {
      id: `log-${Date.now()}`,
      ...log,
      operatorName: '系统',
      operatorRole: '系统',
      createdAt: new Date().toISOString()
    };

    // 将日志添加到内存缓存
    if (!DEMO_LOGS[log.applicationId]) {
      DEMO_LOGS[log.applicationId] = [];
    }
    DEMO_LOGS[log.applicationId].unshift(newLog);

    return newLog;
  }

  const { data, error } = await supabase
    .from('operation_logs')
    .insert({
      application_id: log.applicationId,
      operator_id: log.operatorId,
      operation_type: log.operationType,
      operation_content: log.operationContent,
      metadata: log.metadata
    } as any)
    .select(`
      id,
      application_id,
      operator_id,
      operation_type,
      operation_content,
      metadata,
      created_at,
      users (
        name,
        roles (
          role_name
        )
      )
    `)
    .single()

  if (error) {
    console.error('Error creating operation log:', error)
    throw error
  }

  const logData = data as any

  return {
    id: logData.id,
    applicationId: logData.application_id,
    operatorId: logData.operator_id,
    operatorName: logData.users?.name || '系统',
    operatorRole: logData.users?.roles?.role_name || '系统',
    operationType: logData.operation_type,
    operationContent: logData.operation_content,
    metadata: logData.metadata,
    createdAt: logData.created_at
  }
}
