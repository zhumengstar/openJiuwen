import React, { useEffect, useState } from 'react';
import { Play, Scale, CheckCircle, AlertCircle } from 'lucide-react';
import { reconciliationService, Reconciliation } from '../../services/reconciliationService';
import { portfolioService, Portfolio } from '../../services/portfolioService';
import { useAppStore } from '../../stores/appStore';
import { clsx } from 'clsx';

const ReconciliationList: React.FC = () => {
  const { reconciliations, setReconciliations, portfolios, setPortfolios } = useAppStore();
  const [loading, setLoading] = useState(true);
  const [runningReconciliation, setRunningReconciliation] = useState(false);
  const [selectedPortfolio, setSelectedPortfolio] = useState<string>('');

  useEffect(() => {
    const fetchData = async () => {
      try {
        setLoading(true);
        const [reconciliationsData, portfoliosData] = await Promise.all([
          reconciliationService.getAll(),
          portfolioService.getAll(),
        ]);
        setReconciliations(reconciliationsData);
        setPortfolios(portfoliosData);
      } catch (error) {
        console.error('Error fetching data:', error);
      } finally {
        setLoading(false);
      }
    };
    fetchData();
  }, []);

  const handleRunReconciliation = async () => {
    try {
      setRunningReconciliation(true);
      await reconciliationService.runReconciliation(selectedPortfolio || undefined);
      const [reconciliationsData] = await Promise.all([reconciliationService.getAll()]);
      setReconciliations(reconciliationsData);
      alert('对账任务执行完成！');
    } catch (error) {
      console.error('Error running reconciliation:', error);
      alert('对账任务执行失败');
    } finally {
      setRunningReconciliation(false);
    }
  };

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
          <h1 className="text-3xl font-bold text-gray-900">对账管理</h1>
          <p className="text-gray-600 mt-1">管理投资组合对账任务</p>
        </div>
      </div>

      {/* Run Reconciliation */}
      <div className="bg-white rounded-xl shadow-sm p-6 border border-gray-100">
        <div className="flex items-center justify-between">
          <div className="flex items-center">
            <div className="w-12 h-12 bg-orange-500 rounded-lg flex items-center justify-center mr-4">
              <Scale size={24} className="text-white" />
            </div>
            <div>
              <h2 className="text-lg font-semibold text-gray-900">发起对账</h2>
              <p className="text-sm text-gray-600">核对管理人与托管行数据一致性</p>
            </div>
          </div>
          <div className="flex items-center space-x-4">
            <select
              value={selectedPortfolio}
              onChange={(e) => setSelectedPortfolio(e.target.value)}
              className="px-4 py-2 border border-gray-300 rounded-lg focus:outline-none focus:ring-2 focus:ring-[#1a365d] focus:border-transparent"
            >
              <option value="">全部组合</option>
              {portfolios.map((portfolio) => (
                <option key={portfolio.id} value={portfolio.id}>
                  {portfolio.name}
                </option>
              ))}
            </select>
            <button
              onClick={handleRunReconciliation}
              disabled={runningReconciliation}
              className="inline-flex items-center px-6 py-2 bg-orange-600 text-white rounded-lg hover:bg-orange-700 transition-colors disabled:opacity-50 disabled:cursor-not-allowed"
            >
              <Play size={20} className="mr-2" />
              {runningReconciliation ? '执行中...' : '执行对账'}
            </button>
          </div>
        </div>
      </div>

      {/* Reconciliation List */}
      <div className="bg-white rounded-xl shadow-sm p-6 border border-gray-100">
        <div className="overflow-x-auto">
          <table className="w-full">
            <thead>
              <tr className="border-b border-gray-200">
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">
                  对账编号
                </th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">
                  投资组合
                </th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">
                  对账日期
                </th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">
                  对账类型
                </th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">状态</th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">
                  差异数量
                </th>
              </tr>
            </thead>
            <tbody>
              {reconciliations.map((reconciliation) => (
                <tr
                  key={reconciliation.id}
                  className="border-b border-gray-100 hover:bg-gray-50"
                >
                  <td className="py-3 px-4 text-sm text-gray-900">{reconciliation.id}</td>
                  <td className="py-3 px-4 text-sm text-gray-900">
                    {getPortfolioName(reconciliation.portfolio_id)}
                  </td>
                  <td className="py-3 px-4 text-sm text-gray-600">
                    {reconciliation.reconcile_date}
                  </td>
                  <td className="py-3 px-4">
                    <span className="inline-flex items-center px-2 py-1 rounded-full text-xs font-medium bg-blue-100 text-blue-800">
                      {reconciliation.type === 'daily' ? '日对账' : '月对账'}
                    </span>
                  </td>
                  <td className="py-3 px-4">
                    <span
                      className={clsx(
                        'inline-flex items-center px-2 py-1 rounded-full text-xs font-medium',
                        reconciliation.status === 'matched' && 'bg-green-100 text-green-800',
                        reconciliation.status === 'difference' && 'bg-orange-100 text-orange-800'
                      )}
                    >
                      {reconciliation.status === 'matched' && (
                        <>
                          <CheckCircle size={12} className="mr-1" />
                          已匹配
                        </>
                      )}
                      {reconciliation.status === 'difference' && (
                        <>
                          <AlertCircle size={12} className="mr-1" />
                          存在差异
                        </>
                      )}
                    </span>
                  </td>
                  <td className="py-3 px-4">
                    <span
                      className={clsx(
                        'inline-flex items-center px-2 py-1 rounded-full text-xs font-medium',
                        reconciliation.differences.length === 0
                          ? 'bg-gray-100 text-gray-800'
                          : 'bg-red-100 text-red-800'
                      )}
                    >
                      {reconciliation.differences.length} 项
                    </span>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>

        {reconciliations.length === 0 && (
          <div className="text-center py-12">
            <Scale size={48} className="mx-auto text-gray-400 mb-4" />
            <h3 className="text-lg font-medium text-gray-900 mb-2">暂无对账记录</h3>
            <p className="text-gray-600">点击上方按钮发起对账</p>
          </div>
        )}
      </div>

      {/* Difference Details */}
      {reconciliations.some((r) => r.status === 'difference') && (
        <div className="bg-orange-50 border border-orange-200 rounded-xl p-6">
          <div className="flex items-center mb-4">
            <AlertCircle size={24} className="text-orange-600 mr-2" />
            <h3 className="text-lg font-semibold text-orange-900">差异详情</h3>
          </div>
          <div className="space-y-4">
            {reconciliations
              .filter((r) => r.status === 'difference')
              .map((reconciliation) => (
                <div key={reconciliation.id} className="bg-white rounded-lg p-4">
                  <h4 className="font-medium text-gray-900 mb-2">
                    {getPortfolioName(reconciliation.portfolio_id)} - {reconciliation.reconcile_date}
                  </h4>
                  <div className="space-y-2">
                    {reconciliation.differences.map((diff, index) => (
                      <div
                        key={index}
                        className="flex items-center justify-between text-sm border-b border-gray-100 pb-2"
                      >
                        <span className="text-gray-600">{diff.field}</span>
                        <div className="flex items-center space-x-4">
                          <span className="text-gray-900">
                            管理人: <strong>{String(diff.manager_value)}</strong>
                          </span>
                          <span className="text-gray-900">
                            托管行: <strong>{String(diff.custodian_value)}</strong>
                          </span>
                        </div>
                      </div>
                    ))}
                  </div>
                </div>
              ))}
          </div>
        </div>
      )}
    </div>
  );
};

export default ReconciliationList;
