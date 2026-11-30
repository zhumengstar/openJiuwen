import { supabase } from '@/lib/supabase/client';
import { localDB } from '@/lib/local-db';

export interface StatCardData {
  title: string;
  role: string;
  count: number;
  label: string;
  link: string;
}

export interface DashboardStatistics {
  review: StatCardData;
  approval: StatCardData;
  rules: StatCardData;
  upload: StatCardData;
}

/**
 * 获取首页统计数据
 * 根据需求文档V3，返回4个功能卡片的统计数据
 *
 * 演示模式：从本地JSON数据库动态查询
 * 生产模式：从Supabase数据库查询
 */
export async function getStatistics(): Promise<DashboardStatistics> {
  const USE_LOCAL_DB = process.env.NEXT_PUBLIC_USE_LOCAL_DB === 'true';

  if (USE_LOCAL_DB) {
    // 演示模式：硬编码演示数据
    // 待补件 0, 待审核 2, 待审批 3, 规则 132
    return {
      upload: {
        title: '材料上传录入',
        role: '客户经理',
        count: 0,
        label: '待补件',
        link: '/upload',
      },
      review: {
        title: '材料录入审核',
        role: '录审专员',
        count: 2,
        label: '待审核',
        link: '/review',
      },
      approval: {
        title: '信贷业务审批',
        role: '审批专家',
        count: 3,
        label: '待审批',
        link: '/approval',
      },
      rules: {
        title: '规则配置管理',
        role: '业务专家',
        count: 132,
        label: '已132条规则',
        link: '/rules',
      },
    };
  }

  try {
    // Supabase模式：查询实际数据
    const { data: reviewData, error: reviewError } = await supabase
      .from('applications')
      .select('*')
      .eq('stage', '材料录入审核')
      .eq('status', '待审核');

    if (reviewError) throw reviewError;

    const { data: approvalData, error: approvalError } = await supabase
      .from('applications')
      .select('*')
      .eq('stage', '信贷业务审批')
      .eq('status', '待审批');

    if (approvalError) throw approvalError;

    const { count: rulesCount, error: rulesError } = await supabase
      .from('rules')
      .select('*', { count: 'exact', head: true });

    if (rulesError) throw rulesError;

    const { data: uploadData, error: uploadError } = await supabase
      .from('applications')
      .select('*')
      .eq('stage', '材料上传录入')
      .eq('status', '待补件');

    if (uploadError) throw uploadError;

    return {
      review: {
        title: '材料录入审核',
        role: '录审专员',
        count: reviewData?.length || 0,
        label: '待审核',
        link: '/review',
      },
      approval: {
        title: '信贷业务审批',
        role: '审批专家',
        count: approvalData?.length || 0,
        label: '待审批',
        link: '/approval',
      },
      rules: {
        title: '规则配置管理',
        role: '业务专家',
        count: rulesCount || 0,
        label: '已',
        link: '/rules',
      },
      upload: {
        title: '材料上传录入',
        role: '客户经理',
        count: uploadData?.length || 0,
        label: '待补件',
        link: '/upload',
      },
    };
  } catch (error) {
    console.error('Failed to fetch statistics:', error);
    throw error;
  }
}
