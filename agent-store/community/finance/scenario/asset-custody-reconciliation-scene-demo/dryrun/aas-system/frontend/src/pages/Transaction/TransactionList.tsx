import React, { useEffect, useState } from 'react';
import { Link } from 'react-router-dom';
import { Plus, Filter, Eye } from 'lucide-react';
import { transactionService, Transaction } from '../../services/transactionService';
import { portfolioService, Portfolio } from '../../services/portfolioService';
import { useAppStore } from '../../stores/appStore';
import { clsx } from 'clsx';

const TransactionList: React.FC = () => {
  const { transactions, setTransactions, portfolios, setPortfolios } = useAppStore();
  const [loading, setLoading] = useState(true);
  const [filterStatus, setFilterStatus] = useState<string>('');
  const [filterPortfolio, setFilterPortfolio] = useState<string>('');
  const [currentPage, setCurrentPage] = useState(1);
  const itemsPerPage = 10;

  useEffect(() => {
    const fetchData = async () => {
      try {
        setLoading(true);
        const [transactionsData, portfoliosData] = await Promise.all([
          transactionService.getAll(),
          portfolioService.getAll(),
        ]);
        setTransactions(transactionsData);
        setPortfolios(portfoliosData);
      } catch (error) {
        console.error('Error fetching data:', error);
      } finally {
        setLoading(false);
      }
    };
    fetchData();
  }, []);

  const filteredTransactions = transactions.filter((t) => {
    if (filterStatus && t.status !== filterStatus) return false;
    if (filterPortfolio && t.portfolio_id !== filterPortfolio) return false;
    return true;
  });

  const totalPages = Math.ceil(filteredTransactions.length / itemsPerPage);
  const paginatedTransactions = filteredTransactions.slice(
    (currentPage - 1) * itemsPerPage,
    currentPage * itemsPerPage
  );

  const getPortfolioName = (portfolioId: string) => {
    const portfolio = portfolios.find((p) => p.id === portfolioId);
    return portfolio?.name || '未知';
  };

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
      <div className="flex items-center justify-between">
        <div>
          <h1 className="text-3xl font-bold text-gray-900">交易管理</h1>
          <p className="text-gray-600 mt-1">管理所有交易记录</p>
        </div>
        <Link
          to="/transactions/new"
          className="inline-flex items-center px-4 py-2 bg-[#1a365d] text-white rounded-lg hover:bg-[#2b6cb0] transition-colors"
        >
          <Plus size={20} className="mr-2" />
          新增交易
        </Link>
      </div>

      {/* Filters */}
      <div className="bg-white rounded-xl shadow-sm p-4 border border-gray-100">
        <div className="flex items-center space-x-4">
          <Filter size={20} className="text-gray-600" />
          <select
            value={filterStatus}
            onChange={(e) => setFilterStatus(e.target.value)}
            className="px-4 py-2 border border-gray-300 rounded-lg focus:outline-none focus:ring-2 focus:ring-[#1a365d] focus:border-transparent"
          >
            <option value="">所有状态</option>
            <option value="pending">待处理</option>
            <option value="completed">已完成</option>
            <option value="cancelled">已取消</option>
          </select>
          <select
            value={filterPortfolio}
            onChange={(e) => setFilterPortfolio(e.target.value)}
            className="px-4 py-2 border border-gray-300 rounded-lg focus:outline-none focus:ring-2 focus:ring-[#1a365d] focus:border-transparent"
          >
            <option value="">所有组合</option>
            {portfolios.map((portfolio) => (
              <option key={portfolio.id} value={portfolio.id}>
                {portfolio.name}
              </option>
            ))}
          </select>
          {(filterStatus || filterPortfolio) && (
            <button
              onClick={() => {
                setFilterStatus('');
                setFilterPortfolio('');
              }}
              className="text-sm text-[#1a365d] hover:text-[#2b6cb0]"
            >
              清除筛选
            </button>
          )}
        </div>
      </div>

      {/* Table */}
      <div className="bg-white rounded-xl shadow-sm p-6 border border-gray-100">
        <div className="overflow-x-auto">
          <table className="w-full">
            <thead>
              <tr className="border-b border-gray-200">
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">交易编号</th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">投资组合</th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">类型</th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">资产</th>
                <th className="text-right py-3 px-4 text-sm font-semibold text-gray-600">数量</th>
                <th className="text-right py-3 px-4 text-sm font-semibold text-gray-600">价格</th>
                <th className="text-right py-3 px-4 text-sm font-semibold text-gray-600">金额</th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">交易日期</th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">状态</th>
              </tr>
            </thead>
            <tbody>
              {paginatedTransactions.map((transaction) => (
                <tr key={transaction.id} className="border-b border-gray-100 hover:bg-gray-50">
                  <td className="py-3 px-4 text-sm text-gray-900">{transaction.id}</td>
                  <td className="py-3 px-4 text-sm text-gray-600">
                    {getPortfolioName(transaction.portfolio_id)}
                  </td>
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
                  <td className="py-3 px-4 text-sm text-gray-900">
                    <div>
                      <div className="font-medium">{transaction.asset_name}</div>
                      <div className="text-xs text-gray-500">{transaction.asset_code}</div>
                    </div>
                  </td>
                  <td className="py-3 px-4 text-sm text-gray-900 text-right">
                    {transaction.quantity.toLocaleString()}
                  </td>
                  <td className="py-3 px-4 text-sm text-gray-900 text-right">
                    ¥{transaction.price.toLocaleString()}
                  </td>
                  <td className="py-3 px-4 text-sm font-semibold text-gray-900 text-right">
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
                      {transaction.status === 'completed' && '已完成'}
                      {transaction.status === 'pending' && '待处理'}
                      {transaction.status === 'cancelled' && '已取消'}
                    </span>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>

        {/* Pagination */}
        {totalPages > 1 && (
          <div className="flex items-center justify-between mt-6 pt-4 border-t border-gray-100">
            <p className="text-sm text-gray-600">
              显示 {(currentPage - 1) * itemsPerPage + 1} 到{' '}
              {Math.min(currentPage * itemsPerPage, filteredTransactions.length)} 条， 共{' '}
              {filteredTransactions.length} 条
            </p>
            <div className="flex items-center space-x-2">
              <button
                onClick={() => setCurrentPage((p) => Math.max(1, p - 1))}
                disabled={currentPage === 1}
                className="px-3 py-1 border border-gray-300 rounded-lg hover:bg-gray-50 disabled:opacity-50 disabled:cursor-not-allowed"
              >
                上一页
              </button>
              {Array.from({ length: totalPages }, (_, i) => i + 1)
                .slice(Math.max(0, currentPage - 3), Math.min(totalPages, currentPage + 2))
                .map((page) => (
                  <button
                    key={page}
                    onClick={() => setCurrentPage(page)}
                    className={clsx(
                      'px-3 py-1 rounded-lg',
                      page === currentPage
                        ? 'bg-[#1a365d] text-white'
                        : 'border border-gray-300 hover:bg-gray-50'
                    )}
                  >
                    {page}
                  </button>
                ))}
              <button
                onClick={() => setCurrentPage((p) => Math.min(totalPages, p + 1))}
                disabled={currentPage === totalPages}
                className="px-3 py-1 border border-gray-300 rounded-lg hover:bg-gray-50 disabled:opacity-50 disabled:cursor-not-allowed"
              >
                下一页
              </button>
            </div>
          </div>
        )}

        {filteredTransactions.length === 0 && (
          <div className="text-center py-12">
            <p className="text-gray-600">暂无交易记录</p>
          </div>
        )}
      </div>
    </div>
  );
};

export default TransactionList;
