import React from 'react';
import { FileText, Download, BarChart3, PieChart, TrendingUp, Users } from 'lucide-react';
import { clsx } from 'clsx';

const ReportCenter: React.FC = () => {
  const reportTypes = [
    {
      id: 'daily-valuation',
      title: '每日估值报告',
      description: '生成各投资组合的每日净值和资产情况',
      icon: TrendingUp,
      color: 'bg-blue-500',
    },
    {
      id: 'transaction-summary',
      title: '交易汇总报表',
      description: '统计一定周期内的所有交易记录',
      icon: BarChart3,
      color: 'bg-green-500',
    },
    {
      id: 'reconciliation-report',
      title: '对账差异报告',
      description: '展示管理人与托管行数据差异',
      icon: PieChart,
      color: 'bg-orange-500',
    },
    {
      id: 'participant-report',
      title: '参与者报告',
      description: '养老金参与者的账户和支付情况',
      icon: Users,
      color: 'bg-purple-500',
    },
    {
      id: 'asset-allocation',
      title: '资产配置报告',
      description: '展示投资组合的资产配置情况',
      icon: PieChart,
      color: 'bg-teal-500',
    },
    {
      id: 'cash-flow',
      title: '现金流报告',
      description: '记录资金的流入和流出情况',
      icon: BarChart3,
      color: 'bg-indigo-500',
    },
  ];

  const handleGenerateReport = (reportId: string) => {
    alert(`正在生成 ${reportId} 报表...`);
  };

  return (
    <div className="space-y-6">
      {/* Header */}
      <div>
        <h1 className="text-3xl font-bold text-gray-900">报表中心</h1>
        <p className="text-gray-600 mt-1">生成和管理各类业务报表</p>
      </div>

      {/* Report Types */}
      <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-6">
        {reportTypes.map((report) => (
          <div
            key={report.id}
            className="bg-white rounded-xl shadow-sm hover:shadow-md transition-shadow p-6 border border-gray-100"
          >
            <div className="flex items-start justify-between mb-4">
              <div className={clsx('w-12 h-12 rounded-lg flex items-center justify-center', report.color)}>
                <report.icon size={24} className="text-white" />
              </div>
            </div>

            <h3 className="text-lg font-semibold text-gray-900 mb-2">{report.title}</h3>
            <p className="text-sm text-gray-600 mb-4">{report.description}</p>

            <div className="flex items-center space-x-2">
              <button
                onClick={() => handleGenerateReport(report.id)}
                className="flex-1 inline-flex items-center justify-center px-4 py-2 bg-[#1a365d] text-white rounded-lg hover:bg-[#2b6cb0] transition-colors"
              >
                <FileText size={16} className="mr-2" />
                生成报表
              </button>
              <button
                onClick={() => handleGenerateReport(report.id)}
                className="px-4 py-2 border border-gray-300 text-gray-700 rounded-lg hover:bg-gray-50 transition-colors"
              >
                <Download size={16} />
              </button>
            </div>
          </div>
        ))}
      </div>

      {/* Recent Reports */}
      <div className="bg-white rounded-xl shadow-sm p-6 border border-gray-100">
        <h2 className="text-lg font-semibold text-gray-900 mb-4">最近生成的报表</h2>
        <div className="overflow-x-auto">
          <table className="w-full">
            <thead>
              <tr className="border-b border-gray-200">
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">
                  报表名称
                </th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">
                  生成时间
                </th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">
                  报表类型
                </th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">
                  操作
                </th>
              </tr>
            </thead>
            <tbody>
              <tr className="border-b border-gray-100">
                <td className="py-3 px-4 text-sm text-gray-900">2026-07-16 每日估值报告</td>
                <td className="py-3 px-4 text-sm text-gray-600">2026-07-16 18:30</td>
                <td className="py-3 px-4">
                  <span className="inline-flex items-center px-2 py-1 rounded-full text-xs font-medium bg-blue-100 text-blue-800">
                    每日估值
                  </span>
                </td>
                <td className="py-3 px-4">
                  <button className="text-[#1a365d] hover:text-[#2b6cb0] text-sm font-medium">
                    下载
                  </button>
                </td>
              </tr>
              <tr className="border-b border-gray-100">
                <td className="py-3 px-4 text-sm text-gray-900">2026年6月交易汇总</td>
                <td className="py-3 px-4 text-sm text-gray-600">2026-07-01 09:00</td>
                <td className="py-3 px-4">
                  <span className="inline-flex items-center px-2 py-1 rounded-full text-xs font-medium bg-green-100 text-green-800">
                    交易汇总
                  </span>
                </td>
                <td className="py-3 px-4">
                  <button className="text-[#1a365d] hover:text-[#2b6cb0] text-sm font-medium">
                    下载
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <div className="text-center py-8 text-gray-500">
          暂无最近生成的报表
        </div>
      </div>
    </div>
  );
};

export default ReportCenter;
