'use client';

import { Card, CardContent } from '@/components/ui/card';
import type { StatCardData } from '@/lib/api/dashboard';

interface StatCardProps {
  data: StatCardData;
  testId: string;
}

/**
 * 统计卡片组件
 * 用于首页展示各功能模块的统计数据
 * 注意：卡片仅展示数据，不支持点击跳转
 */
export function StatCard({ data, testId }: StatCardProps) {
  const { title, role, count, label } = data;

  const getRoleBadgeClass = (role: string) => {
    const badgeStyles: Record<string, string> = {
      '客户经理': 'bg-orange-100 text-orange-800',
      '录审专员': 'bg-blue-100 text-blue-800',
      '审批专家': 'bg-green-100 text-green-800',
      '业务专家': 'bg-purple-100 text-purple-800',
    };
    return badgeStyles[role] || 'bg-gray-100 text-gray-800';
  };

  return (
    <div data-testid={testId}>
      <Card className="bg-white border border-gray-200 rounded-lg shadow-sm h-full">
        <CardContent className="p-6 h-full flex flex-col justify-between">
          <div className="flex items-center justify-between mb-4">
            <h3 className="text-lg font-semibold text-gray-900">{title}</h3>
            <span className={`inline-flex items-center px-2.5 py-0.5 rounded-full text-xs font-medium ${getRoleBadgeClass(role)}`}>
              {role}
            </span>
          </div>
          <div className="flex items-baseline justify-center gap-1.5">
            <span className="text-2xl font-bold text-primary">{count}</span>
            <span className="text-sm text-gray-600">{label}</span>
          </div>
        </CardContent>
      </Card>
    </div>
  );
}

interface StatCardsProps {
  reviewData: StatCardData;
  approvalData: StatCardData;
  rulesData: StatCardData;
  uploadData: StatCardData;
}

/**
 * 统计卡片组
 * 展示首页的4个功能统计卡片
 *
 * 响应式布局:
 * - 手机: 1 列
 * - 平板 (md): 2 列
 * - 桌面 (lg): 4 列
 *
 * 间距: gap-4 (16px - 标准组件间距)
 *
 * 卡片顺序: 材料上传录入 → 材料录入审核 → 信贷业务审批 → 规则配置管理
 */
export function StatCards({
  reviewData,
  approvalData,
  rulesData,
  uploadData
}: StatCardsProps) {
  return (
    <div className="grid grid-cols-1 gap-6 md:grid-cols-2 lg:grid-cols-4">
      <StatCard data={uploadData} testId="stat-card-upload" />    {/* 第1个: 材料上传录入 */}
      <StatCard data={reviewData} testId="stat-card-review" />    {/* 第2个: 材料录入审核 */}
      <StatCard data={approvalData} testId="stat-card-approval" /> {/* 第3个: 信贷业务审批 */}
      <StatCard data={rulesData} testId="stat-card-rules" />      {/* 第4个: 规则配置管理 */}
    </div>
  );
}
