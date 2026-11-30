import React, { useEffect, useState } from 'react';
import { useParams, Link } from 'react-router-dom';
import { ArrowLeft, Briefcase, TrendingUp, Calendar } from 'lucide-react';
import { portfolioService, Portfolio } from '../../services/portfolioService';
import { transactionService, Transaction } from '../../services/transactionService';
import { valuationService, Valuation } from '../../services/valuationService';
import { clsx } from 'clsx';

const PortfolioDetail: React.FC = () => {
  const { id } = useParams<{ id: string }>();
  const [portfolio, setPortfolio] = useState<Portfolio | null>(null);
  const [transactions, setTransactions] = useState<Transaction[]>([]);
  const [valuations, setValuations] = useState<Valuation[]>([]);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    const fetchData = async () => {
      try {
        setLoading(true);
        const [portfolioData, transactionsData, valuationsData] = await Promise.all([
          portfolioService.getById(id!),
          transactionService.getAll({ portfolio_id: id }),
          valuationService.getAll({ portfolio_id: id }),
        ]);
        setPortfolio(portfolioData);
        setTransactions(transactionsData);
        setValuations(valuationsData);
      } catch (error) {
        console.error('Error fetching portfolio detail:', error);
      } finally {
        setLoading(false);
      }
    };
    fetchData();
  }, [id]);

  if (loading) {
    return (
      <div className="flex items-center justify-center h-96">
        <div className="animate-spin rounded-full h-12 w-12 border-4 border-[#1a365d] border-t-transparent"></div>
      </div>
    );
  }

  if (!portfolio) {
    return (
      <div className="text-center py-12">
        <p className="text-gray-600">投资组合不存在</p>
        <Link to="/portfolios" className="text-[#1a365d] hover:text-[#2b6cb0] mt-2 inline-block">
          返回列表
        </Link>
      </div>
    );
  }

  const latestValuation = valuations[0];
  const recentTransactions = transactions.slice(0, 5);

  return (
    <div className="space-y-6">
      {/* Header */}
      <div className="flex items-center space-x-4">
        <button
          onClick={() => history.back()}
          className="p-2 text-gray-600 hover:text-[#1a365d] hover:bg-gray-100 rounded-lg transition-colors"
        >
          <ArrowLeft size={24} />
        </button>
        <div className="flex-1">
          <div className="flex items-center justify-between">
            <div>
              <h1 className="text-3xl font-bold text-gray-900">{portfolio.name}</h1>
              <p className="text-gray-600 mt-1">投资组合详情</p>
            </div>
            <span
              className={clsx(
                'inline-flex items-center px-3 py-1 rounded-full text-sm font-medium',
                portfolio.status === 'active' && 'bg-green-100 text-green-800',
                portfolio.status === 'inactive' && 'bg-gray-100 text-gray-800'
              )}
            >
              {portfolio.status === 'active' ? '活跃' : '停用'}
            </span>
          </div>
        </div>
      </div>

      {/* Basic Info */}
      <div className="bg-white rounded-xl shadow-sm p-6 border border-gray-100">
        <div className="flex items-center mb-6">
          <div className="w-12 h-12 bg-[#1a365d] rounded-lg flex items-center justify-center mr-4">
            <Briefcase size={24} className="text-white" />
          </div>
          <div>
            <h2 className="text-xl font-semibold text-gray-900">基本信息</h2>
          </div>
        </div>

        <div className="grid grid-cols-1 md:grid-cols-3 gap-6">
          <div>
            <p className="text-sm text-gray-600 mb-1">组合类型</p>
            <p className="text-lg font-semibold text-gray-900">{portfolio.type}</p>
          </div>
          <div>
            <p className="text-sm text-gray-600 mb-1">托管人</p>
            <p className="text-lg font-semibold text-gray-900">{portfolio.trustee}</p>
          </div>
          <div>
            <p className="text-sm text-gray-600 mb-1">投资经理</p>
            <p className="text-lg font-semibold text-gray-900">{portfolio.manager}</p>
          </div>
          <div>
            <p className="text-sm text-gray-600 mb-1">计划编号</p>
            <p className="text-lg font-semibold text-gray-900">{portfolio.plan_id}</p>
          </div>
          <div>
            <p className="text-sm text-gray-600 mb-1">币种</p>
            <p className="text-lg font-semibold text-gray-900">{portfolio.currency}</p>
          </div>
          <div>
            <p className="text-sm text-gray-600 mb-1">总资产</p>
            <p className="text-lg font-semibold text-[#1a365d]">
              ¥{portfolio.total_assets.toLocaleString()}
            </p>
          </div>
        </div>
      </div>

      {/* Valuation Info */}
      {latestValuation && (
        <div className="bg-white rounded-xl shadow-sm p-6 border border-gray-100">
          <div className="flex items-center mb-6">
            <div className="w-12 h-12 bg-green-500 rounded-lg flex items-center justify-center mr-4">
              <TrendingUp size={24} className="text-white" />
            </div>
            <div>
              <h2 className="text-xl font-semibold text-gray-900">最新估值</h2>
              <p className="text-sm text-gray-600">日期: {latestValuation.valuation_date}</p>
            </div>
          </div>

          <div className="grid grid-cols-2 md:grid-cols-4 gap-6">
            <div>
              <p className="text-sm text-gray-600 mb-1">净值 (NAV)</p>
              <p className="text-2xl font-bold text-[#1a365d]">¥{latestValuation.nav.toFixed(4)}</p>
            </div>
            <div>
              <p className="text-sm text-gray-600 mb-1">单位净值</p>
              <p className="text-2xl font-bold text-gray-900">¥{latestValuation.unit_value.toFixed(4)}</p>
            </div>
            <div>
              <p className="text-sm text-gray-600 mb-1">总资产</p>
              <p className="text-2xl font-bold text-gray-900">
                ¥{latestValuation.total_assets.toLocaleString()}
              </p>
            </div>
            <div>
              <p className="text-sm text-gray-600 mb-1">份额</p>
              <p className="text-2xl font-bold text-gray-900">
                {latestValuation.share_count.toLocaleString()}
              </p>
            </div>
          </div>
        </div>
      )}

      {/* Recent Transactions */}
      <div className="bg-white rounded-xl shadow-sm p-6 border border-gray-100">
        <div className="flex items-center justify-between mb-4">
          <div className="flex items-center">
            <Calendar size={24} className="text-[#1a365d] mr-3" />
            <h2 className="text-xl font-semibold text-gray-900">近期交易</h2>
          </div>
          <Link
            to="/transactions"
            className="text-sm text-[#1a365d] hover:text-[#2b6cb0] font-medium"
          >
            查看全部
          </Link>
        </div>

        <div className="overflow-x-auto">
          <table className="w-full">
            <thead>
              <tr className="border-b border-gray-200">
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">类型</th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">资产</th>
                <th className="text-right py-3 px-4 text-sm font-semibold text-gray-600">金额</th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">日期</th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">状态</th>
              </tr>
            </thead>
            <tbody>
              {recentTransactions.map((transaction) => (
                <tr key={transaction.id} className="border-b border-gray-100">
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
                        transaction.status === 'pending' && 'bg-yellow-100 text-yellow-800'
                      )}
                    >
                      {transaction.status === 'completed' ? '已完成' : '待处理'}
                    </span>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          {recentTransactions.length === 0 && (
            <div className="text-center py-8 text-gray-500">暂无交易记录</div>
          )}
        </div>
      </div>
    </div>
  );
};

export default PortfolioDetail;
