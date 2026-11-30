import React, { useEffect, useState } from 'react';
import { Link } from 'react-router-dom';
import {
  TrendingUp,
  Briefcase,
  ArrowLeftRight,
  Scale,
  Plus,
  Eye,
  CheckCircle,
  Clock,
} from 'lucide-react';
import { useAppStore } from '../../stores/appStore';
import { portfolioService } from '../../services/portfolioService';
import { transactionService } from '../../services/transactionService';
import { reconciliationService } from '../../services/reconciliationService';
import { clsx } from 'clsx';

const Dashboard: React.FC = () => {
  const { portfolios, transactions, reconciliations, setPortfolios, setTransactions, setReconciliations } = useAppStore();
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    const fetchData = async () => {
      try {
        setLoading(true);
        const [portfoliosData, transactionsData, reconciliationsData] = await Promise.all([
          portfolioService.getAll(),
          transactionService.getAll(),
          reconciliationService.getAll(),
        ]);
        setPortfolios(portfoliosData);
        setTransactions(transactionsData);
        setReconciliations(reconciliationsData);
      } catch (error) {
        console.error('Error fetching dashboard data:', error);
      } finally {
        setLoading(false);
      }
    };
    fetchData();
  }, []);

  const totalAssets = portfolios.reduce((sum, p) => sum + p.total_assets, 0);
  const todayTransactions = transactions.filter(
    (t) => t.transaction_date === new Date().toISOString().split('T')[0]
  ).length;
  // 后端对账状态仅生成 "matched"，非 matched 即为差异/待处理
  const pendingReconciliations = reconciliations.filter(
    (r) => r.status !== 'matched'
  ).length;
  const recentTransactions = transactions.slice(0, 10);

  const statCards = [
    {
      title: '总资产规模',
      value: `${(totalAssets / 100000000).toFixed(2)}亿元`,
      icon: TrendingUp,
      color: 'bg-blue-500',
    },
    {
      title: '投资组合数量',
      value: `${portfolios.length}个`,
      icon: Briefcase,
      color: 'bg-green-500',
    },
    {
      title: '今日交易笔数',
      value: `${todayTransactions}笔`,
      icon: ArrowLeftRight,
      color: 'bg-purple-500',
    },
    {
      title: '待处理对账任务',
      value: `${pendingReconciliations}个`,
      icon: Scale,
      color: 'bg-orange-500',
    },
  ];

  const quickActions = [
    { label: '新增投资组合', icon: Plus, path: '/portfolios/new', color: 'bg-[#1a365d] hover:bg-[#2b6cb0]' },
    { label: '交易录入', icon: ArrowLeftRight, path: '/transactions/new', color: 'bg-green-600 hover:bg-green-700' },
    { label: '执行每日估值', icon: TrendingUp, path: '/valuations', color: 'bg-purple-600 hover:bg-purple-700' },
    { label: '发起对账', icon: Scale, path: '/reconciliations', color: 'bg-orange-600 hover:bg-orange-700' },
  ];

  if (loading) {
    return (
      <div className="flex items-center justify-center h-96">
        <div className="animate-spin rounded-full h-12 w-12 border-4 border-[#1a365d] border-t-transparent"></div>
      </div>
    );
  }

  return (
    <div className="space-y-6">
      {/* Header */}
      <div>
        <h1 className="text-3xl font-bold text-gray-900">首页仪表盘</h1>
        <p className="text-gray-600 mt-1">欢迎使用AAS托管账务管理系统</p>
      </div>

      {/* Statistics Cards */}
      <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-4 gap-6">
        {statCards.map((card, index) => (
          <div
            key={index}
            className="bg-white rounded-xl shadow-sm hover:shadow-md transition-shadow p-6 border border-gray-100"
          >
            <div className="flex items-center justify-between">
              <div>
                <p className="text-sm font-medium text-gray-600">{card.title}</p>
                <p className="text-2xl font-bold text-gray-900 mt-2">{card.value}</p>
              </div>
              <div className={clsx('w-12 h-12 rounded-lg flex items-center justify-center', card.color)}>
                <card.icon size={24} className="text-white" />
              </div>
            </div>
          </div>
        ))}
      </div>

      {/* Quick Actions */}
      <div className="bg-white rounded-xl shadow-sm p-6 border border-gray-100">
        <h2 className="text-lg font-semibold text-gray-900 mb-4">快捷功能</h2>
        <div className="grid grid-cols-2 md:grid-cols-4 gap-4">
          {quickActions.map((action, index) => (
            <Link
              key={index}
              to={action.path}
              className={clsx(
                'flex flex-col items-center justify-center p-4 rounded-lg text-white transition-all duration-200',
                action.color,
                'hover:scale-105 hover:shadow-lg'
              )}
            >
              <action.icon size={32} className="mb-2" />
              <span className="text-sm font-medium">{action.label}</span>
            </Link>
          ))}
        </div>
      </div>

      {/* Recent Transactions */}
      <div className="bg-white rounded-xl shadow-sm p-6 border border-gray-100">
        <div className="flex items-center justify-between mb-4">
          <h2 className="text-lg font-semibold text-gray-900">近期交易</h2>
          <Link
            to="/transactions"
            className="text-sm text-[#1a365d] hover:text-[#2b6cb0] font-medium flex items-center"
          >
            查看全部 <Eye size={16} className="ml-1" />
          </Link>
        </div>
        <div className="overflow-x-auto">
          <table className="w-full">
            <thead>
              <tr className="border-b border-gray-200">
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">交易编号</th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">类型</th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">资产</th>
                <th className="text-right py-3 px-4 text-sm font-semibold text-gray-600">金额</th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">日期</th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">状态</th>
              </tr>
            </thead>
            <tbody>
              {recentTransactions.map((transaction) => (
                <tr key={transaction.id} className="border-b border-gray-100 hover:bg-gray-50">
                  <td className="py-3 px-4 text-sm text-gray-900">{transaction.id}</td>
                  <td className="py-3 px-4">
                    <span
                      className={clsx(
                        'inline-flex items-center px-2 py-1 rounded-full text-xs font-medium',
                        transaction.type === 'buy' && 'bg-green-100 text-green-800',
                        transaction.type === 'sell' && 'bg-red-100 text-red-800',
                        transaction.type === 'deposit' && 'bg-blue-100 text-blue-800',
                        transaction.type === 'withdraw' && 'bg-orange-100 text-orange-800'
                      )}
                    >
                      {transaction.type === 'buy' && '买入'}
                      {transaction.type === 'sell' && '卖出'}
                      {transaction.type === 'deposit' && '存入'}
                      {transaction.type === 'withdraw' && '提取'}
                    </span>
                  </td>
                  <td className="py-3 px-4 text-sm text-gray-900">{transaction.asset_name}</td>
                  <td className="py-3 px-4 text-sm text-gray-900 text-right">
                    ¥{transaction.amount.toLocaleString()}
                  </td>
                  <td className="py-3 px-4 text-sm text-gray-600">{transaction.transaction_date}</td>
                  <td className="py-3 px-4">
                    <span
                      className={clsx(
                        'inline-flex items-center px-2 py-1 rounded-full text-xs font-medium',
                        transaction.status === 'completed' && 'bg-green-100 text-green-800',
                        transaction.status === 'pending' && 'bg-yellow-100 text-yellow-800',
                        transaction.status === 'cancelled' && 'bg-gray-100 text-gray-800'
                      )}
                    >
                      {transaction.status === 'completed' && <CheckCircle size={12} className="mr-1" />}
                      {transaction.status === 'pending' && <Clock size={12} className="mr-1" />}
                      {transaction.status === 'completed' && '已完成'}
                      {transaction.status === 'pending' && '待处理'}
                      {transaction.status === 'cancelled' && '已取消'}
                    </span>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          {recentTransactions.length === 0 && (
            <div className="text-center py-8 text-gray-500">
              暂无交易记录
            </div>
          )}
        </div>
      </div>
    </div>
  );
};

export default Dashboard;
