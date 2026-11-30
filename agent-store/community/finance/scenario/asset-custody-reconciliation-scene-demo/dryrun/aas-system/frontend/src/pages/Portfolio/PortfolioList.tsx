import React, { useEffect, useState } from 'react';
import { Link } from 'react-router-dom';
import { Plus, Eye, Edit, Trash2, Briefcase } from 'lucide-react';
import { portfolioService, Portfolio } from '../../services/portfolioService';
import { useAppStore } from '../../stores/appStore';
import { clsx } from 'clsx';

const PortfolioList: React.FC = () => {
  const { portfolios, setPortfolios } = useAppStore();
  const [loading, setLoading] = useState(true);
  const [searchTerm, setSearchTerm] = useState('');

  useEffect(() => {
    const fetchPortfolios = async () => {
      try {
        setLoading(true);
        const data = await portfolioService.getAll();
        setPortfolios(data);
      } catch (error) {
        console.error('Error fetching portfolios:', error);
      } finally {
        setLoading(false);
      }
    };
    fetchPortfolios();
  }, []);

  const filteredPortfolios = portfolios.filter(
    (portfolio) =>
      portfolio.name.toLowerCase().includes(searchTerm.toLowerCase()) ||
      portfolio.type.toLowerCase().includes(searchTerm.toLowerCase()) ||
      portfolio.manager.toLowerCase().includes(searchTerm.toLowerCase())
  );

  const handleDelete = async (id: string) => {
    if (confirm('确定要删除这个投资组合吗？')) {
      try {
        await portfolioService.delete(id);
        setPortfolios(portfolios.filter((p) => p.id !== id));
      } catch (error) {
        console.error('Error deleting portfolio:', error);
      }
    }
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
          <h1 className="text-3xl font-bold text-gray-900">投资组合管理</h1>
          <p className="text-gray-600 mt-1">管理所有托管投资组合</p>
        </div>
        <Link
          to="/portfolios/new"
          className="inline-flex items-center px-4 py-2 bg-[#1a365d] text-white rounded-lg hover:bg-[#2b6cb0] transition-colors"
        >
          <Plus size={20} className="mr-2" />
          新增投资组合
        </Link>
      </div>

      {/* Search */}
      <div className="bg-white rounded-xl shadow-sm p-4 border border-gray-100">
        <input
          type="text"
          placeholder="搜索投资组合名称、类型或经理..."
          value={searchTerm}
          onChange={(e) => setSearchTerm(e.target.value)}
          className="w-full px-4 py-2 border border-gray-300 rounded-lg focus:outline-none focus:ring-2 focus:ring-[#1a365d] focus:border-transparent"
        />
      </div>

      {/* Portfolio Grid */}
      <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-6">
        {filteredPortfolios.map((portfolio) => (
          <div
            key={portfolio.id}
            className="bg-white rounded-xl shadow-sm hover:shadow-md transition-shadow p-6 border border-gray-100"
          >
            <div className="flex items-start justify-between mb-4">
              <div className="w-12 h-12 bg-[#1a365d] rounded-lg flex items-center justify-center">
                <Briefcase size={24} className="text-white" />
              </div>
              <span
                className={clsx(
                  'inline-flex items-center px-2 py-1 rounded-full text-xs font-medium',
                  portfolio.status === 'active' && 'bg-green-100 text-green-800',
                  portfolio.status === 'inactive' && 'bg-gray-100 text-gray-800'
                )}
              >
                {portfolio.status === 'active' ? '活跃' : '停用'}
              </span>
            </div>

            <h3 className="text-lg font-semibold text-gray-900 mb-2">{portfolio.name}</h3>
            
            <div className="space-y-2 text-sm">
              <div className="flex justify-between">
                <span className="text-gray-600">类型</span>
                <span className="text-gray-900 font-medium">{portfolio.type}</span>
              </div>
              <div className="flex justify-between">
                <span className="text-gray-600">托管人</span>
                <span className="text-gray-900">{portfolio.trustee}</span>
              </div>
              <div className="flex justify-between">
                <span className="text-gray-600">经理</span>
                <span className="text-gray-900">{portfolio.manager}</span>
              </div>
              <div className="flex justify-between">
                <span className="text-gray-600">总资产</span>
                <span className="text-gray-900 font-semibold">
                  ¥{portfolio.total_assets.toLocaleString()}
                </span>
              </div>
            </div>

            <div className="flex items-center justify-between mt-6 pt-4 border-t border-gray-100">
              <Link
                to={`/portfolios/${portfolio.id}`}
                className="inline-flex items-center text-[#1a365d] hover:text-[#2b6cb0] text-sm font-medium"
              >
                <Eye size={16} className="mr-1" />
                详情
              </Link>
              <div className="flex items-center space-x-2">
                <Link
                  to={`/portfolios/${portfolio.id}/edit`}
                  className="p-2 text-gray-600 hover:text-[#1a365d] hover:bg-gray-100 rounded-lg transition-colors"
                >
                  <Edit size={16} />
                </Link>
                <button
                  onClick={() => handleDelete(portfolio.id)}
                  className="p-2 text-gray-600 hover:text-red-600 hover:bg-red-50 rounded-lg transition-colors"
                >
                  <Trash2 size={16} />
                </button>
              </div>
            </div>
          </div>
        ))}
      </div>

      {filteredPortfolios.length === 0 && (
        <div className="bg-white rounded-xl shadow-sm p-12 text-center border border-gray-100">
          <Briefcase size={48} className="mx-auto text-gray-400 mb-4" />
          <h3 className="text-lg font-medium text-gray-900 mb-2">暂无投资组合</h3>
          <p className="text-gray-600 mb-4">点击下方按钮创建第一个投资组合</p>
          <Link
            to="/portfolios/new"
            className="inline-flex items-center px-4 py-2 bg-[#1a365d] text-white rounded-lg hover:bg-[#2b6cb0] transition-colors"
          >
            <Plus size={20} className="mr-2" />
            新增投资组合
          </Link>
        </div>
      )}
    </div>
  );
};

export default PortfolioList;
