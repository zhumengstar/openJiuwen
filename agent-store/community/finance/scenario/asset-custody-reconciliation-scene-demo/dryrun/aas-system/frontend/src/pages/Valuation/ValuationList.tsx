import React, { useEffect, useState } from 'react';
import { Play, TrendingUp, Calendar } from 'lucide-react';
import { valuationService, Valuation } from '../../services/valuationService';
import { portfolioService, Portfolio } from '../../services/portfolioService';
import { useAppStore } from '../../stores/appStore';
import { clsx } from 'clsx';

const ValuationList: React.FC = () => {
  const { valuations, setValuations, portfolios, setPortfolios } = useAppStore();
  const [loading, setLoading] = useState(true);
  const [runningValuation, setRunningValuation] = useState(false);
  const [selectedPortfolio, setSelectedPortfolio] = useState<string>('');

  useEffect(() => {
    const fetchData = async () => {
      try {
        setLoading(true);
        const [valuationsData, portfoliosData] = await Promise.all([
          valuationService.getAll(),
          portfolioService.getAll(),
        ]);
        setValuations(valuationsData);
        setPortfolios(portfoliosData);
      } catch (error) {
        console.error('Error fetching data:', error);
      } finally {
        setLoading(false);
      }
    };
    fetchData();
  }, []);

  const handleRunValuation = async () => {
    try {
      setRunningValuation(true);
      await valuationService.runDailyValuation(selectedPortfolio || undefined);
      const [valuationsData] = await Promise.all([valuationService.getAll()]);
      setValuations(valuationsData);
      alert('估值任务执行完成！');
    } catch (error) {
      console.error('Error running valuation:', error);
      alert('估值任务执行失败');
    } finally {
      setRunningValuation(false);
    }
  };

  const getPortfolioName = (portfolioId: string) => {
    const portfolio = portfolios.find((p) => p.id === portfolioId);
    return portfolio?.name || '未知';
  };

  // Group valuations by date
  const valuationsByDate = valuations.reduce((acc, valuation) => {
    const date = valuation.valuation_date;
    if (!acc[date]) {
      acc[date] = [];
    }
    acc[date].push(valuation);
    return acc;
  }, {} as Record<string, Valuation[]>);

  const sortedDates = Object.keys(valuationsByDate).sort((a, b) =>
    new Date(b).getTime() - new Date(a).getTime()
  );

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
          <h1 className="text-3xl font-bold text-gray-900">估值管理</h1>
          <p className="text-gray-600 mt-1">管理投资组合每日估值</p>
        </div>
      </div>

      {/* Run Valuation */}
      <div className="bg-white rounded-xl shadow-sm p-6 border border-gray-100">
        <div className="flex items-center justify-between">
          <div className="flex items-center">
            <div className="w-12 h-12 bg-green-500 rounded-lg flex items-center justify-center mr-4">
              <TrendingUp size={24} className="text-white" />
            </div>
            <div>
              <h2 className="text-lg font-semibold text-gray-900">执行每日估值</h2>
              <p className="text-sm text-gray-600">为所有投资组合计算最新净值</p>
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
              onClick={handleRunValuation}
              disabled={runningValuation}
              className="inline-flex items-center px-6 py-2 bg-green-600 text-white rounded-lg hover:bg-green-700 transition-colors disabled:opacity-50 disabled:cursor-not-allowed"
            >
              <Play size={20} className="mr-2" />
              {runningValuation ? '执行中...' : '执行估值'}
            </button>
          </div>
        </div>
      </div>

      {/* Valuations Timeline */}
      <div className="space-y-6">
        {sortedDates.map((date) => (
          <div key={date} className="bg-white rounded-xl shadow-sm p-6 border border-gray-100">
            <div className="flex items-center mb-4">
              <Calendar size={20} className="text-[#1a365d] mr-2" />
              <h3 className="text-lg font-semibold text-gray-900">{date}</h3>
            </div>

            <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-4">
              {valuationsByDate[date].map((valuation) => (
                <div
                  key={valuation.id}
                  className="p-4 border border-gray-200 rounded-lg hover:border-[#1a365d] transition-colors"
                >
                  <div className="flex items-center justify-between mb-3">
                    <h4 className="font-medium text-gray-900">
                      {getPortfolioName(valuation.portfolio_id)}
                    </h4>
                  </div>

                  <div className="space-y-2 text-sm">
                    <div className="flex justify-between">
                      <span className="text-gray-600">净值 (NAV)</span>
                      <span className="font-semibold text-[#1a365d]">
                        ¥{valuation.nav.toFixed(4)}
                      </span>
                    </div>
                    <div className="flex justify-between">
                      <span className="text-gray-600">单位净值</span>
                      <span className="font-medium text-gray-900">
                        ¥{valuation.unit_value.toFixed(4)}
                      </span>
                    </div>
                    <div className="flex justify-between">
                      <span className="text-gray-600">总资产</span>
                      <span className="font-medium text-gray-900">
                        ¥{valuation.total_assets.toLocaleString()}
                      </span>
                    </div>
                    <div className="flex justify-between">
                      <span className="text-gray-600">份额</span>
                      <span className="font-medium text-gray-900">
                        {valuation.share_count.toLocaleString()}
                      </span>
                    </div>
                  </div>
                </div>
              ))}
            </div>
          </div>
        ))}
      </div>

      {sortedDates.length === 0 && (
        <div className="bg-white rounded-xl shadow-sm p-12 text-center border border-gray-100">
          <TrendingUp size={48} className="mx-auto text-gray-400 mb-4" />
          <h3 className="text-lg font-medium text-gray-900 mb-2">暂无估值记录</h3>
          <p className="text-gray-600">点击上方按钮执行每日估值</p>
        </div>
      )}
    </div>
  );
};

export default ValuationList;
