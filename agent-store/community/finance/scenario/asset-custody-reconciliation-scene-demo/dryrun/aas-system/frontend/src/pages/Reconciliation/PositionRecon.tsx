import React, { useEffect, useState } from 'react';
import { Scale, Download, Search, Filter } from 'lucide-react';
import positionReconService, { PositionRow, FilterOptions } from '../../services/positionReconService';
import { clsx } from 'clsx';

const PositionRecon: React.FC = () => {
  const [loading, setLoading] = useState(true);
  const [positions, setPositions] = useState<PositionRow[]>([]);
  const [filterOptions, setFilterOptions] = useState<FilterOptions>({
    asset_type: [],
    portfolio_status: [],
    biz_type: [],
  });
  
  // 筛选条件状态
  const [filters, setFilters] = useState({
    recon_date: new Date().toISOString().slice(0, 10).replace(/-/g, ''),
    biz_type: '清算-投资组合存款',
    asset_type: '',
    portfolio_name: '',
    recon_result: '',
    account_no: '',
    domestic_flag: '',
    merge_annuity: '',
  });

  useEffect(() => {
    fetchData();
  }, []);

  const fetchData = async () => {
    try {
      setLoading(true);
      const [filterOpts] = await Promise.all([
        positionReconService.getFilterOptions(),
      ]);
      setFilterOptions(filterOpts);
      await fetchPositions();
    } catch (error) {
      console.error('Error fetching data:', error);
    } finally {
      setLoading(false);
    }
  };

  const fetchPositions = async () => {
    try {
      setLoading(true);
      const params: any = {};
      if (filters.recon_date) params.recon_date = filters.recon_date;
      if (filters.biz_type) params.biz_type = filters.biz_type;
      if (filters.asset_type) params.asset_type = filters.asset_type;
      if (filters.portfolio_name) params.portfolio_name = filters.portfolio_name;
      if (filters.recon_result) params.recon_result = filters.recon_result;
      if (filters.account_no) params.account_no = filters.account_no;
      if (filters.domestic_flag) params.domestic_flag = filters.domestic_flag;
      if (filters.merge_annuity) params.merge_annuity = filters.merge_annuity;

      const data = await positionReconService.getPositions(params);
      setPositions(data);
    } catch (error) {
      console.error('Error fetching positions:', error);
    } finally {
      setLoading(false);
    }
  };

  const handleSearch = () => {
    fetchPositions();
  };

  const handleExport = async () => {
    try {
      const params: any = {};
      if (filters.recon_date) params.recon_date = filters.recon_date;
      if (filters.biz_type) params.biz_type = filters.biz_type;
      if (filters.asset_type) params.asset_type = filters.asset_type;
      if (filters.portfolio_name) params.portfolio_name = filters.portfolio_name;
      if (filters.recon_result) params.recon_result = filters.recon_result;
      if (filters.account_no) params.account_no = filters.account_no;
      if (filters.domestic_flag) params.domestic_flag = filters.domestic_flag;
      if (filters.merge_annuity) params.merge_annuity = filters.merge_annuity;

      const data = await positionReconService.exportPositions(params);
      
      // 创建下载
      const blob = new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' });
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = `position_recon_${filters.recon_date}.json`;
      document.body.appendChild(a);
      a.click();
      document.body.removeChild(a);
      URL.revokeObjectURL(url);
    } catch (error) {
      console.error('Error exporting:', error);
      alert('导出失败');
    }
  };

  const handleFilterChange = (key: string, value: string) => {
    setFilters(prev => ({ ...prev, [key]: value }));
  };

  const formatNumber = (num: number) => {
    return new Intl.NumberFormat('zh-CN', {
      minimumFractionDigits: 2,
      maximumFractionDigits: 2,
    }).format(num);
  };

  const stats = {
    total: positions.length,
    matched: positions.filter(p => p.recon_result === '一致').length,
    unmatched: positions.filter(p => p.recon_result === '不一致').length,
  };

  if (loading && positions.length === 0) {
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
          <h1 className="text-3xl font-bold text-gray-900">三方对账 - 头寸核对</h1>
          <p className="text-gray-600 mt-1">核对核算账头寸与清算账头寸的一致性</p>
        </div>
      </div>

      {/* Stats Cards */}
      <div className="grid grid-cols-3 gap-4">
        <div className="bg-white rounded-xl shadow-sm p-6 border border-gray-100">
          <div className="flex items-center">
            <div className="w-12 h-12 bg-blue-500 rounded-lg flex items-center justify-center mr-4">
              <Scale size={24} className="text-white" />
            </div>
            <div>
              <p className="text-sm text-gray-600">总记录数</p>
              <p className="text-2xl font-bold text-gray-900">{stats.total}</p>
            </div>
          </div>
        </div>
        <div className="bg-white rounded-xl shadow-sm p-6 border border-gray-100">
          <div className="flex items-center">
            <div className="w-12 h-12 bg-green-500 rounded-lg flex items-center justify-center mr-4">
              <span className="text-white text-xl">✓</span>
            </div>
            <div>
              <p className="text-sm text-gray-600">一致</p>
              <p className="text-2xl font-bold text-green-600">{stats.matched}</p>
            </div>
          </div>
        </div>
        <div className="bg-white rounded-xl shadow-sm p-6 border border-gray-100">
          <div className="flex items-center">
            <div className="w-12 h-12 bg-red-500 rounded-lg flex items-center justify-center mr-4">
              <span className="text-white text-xl">✗</span>
            </div>
            <div>
              <p className="text-sm text-gray-600">不一致</p>
              <p className="text-2xl font-bold text-red-600">{stats.unmatched}</p>
            </div>
          </div>
        </div>
      </div>

      {/* Filter Panel */}
      <div className="bg-white rounded-xl shadow-sm p-6 border border-gray-100">
        <div className="flex items-center mb-4">
          <Filter size={20} className="text-gray-600 mr-2" />
          <h2 className="text-lg font-semibold text-gray-900">筛选条件</h2>
        </div>
        <div className="grid grid-cols-4 gap-4">
          <div>
            <label className="block text-sm font-medium text-gray-700 mb-1">
              <span className="text-red-500">*</span> 核对日期
            </label>
            <input
              type="text"
              value={filters.recon_date}
              onChange={(e) => handleFilterChange('recon_date', e.target.value)}
              placeholder="YYYYMMDD"
              className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:outline-none focus:ring-2 focus:ring-[#1a365d] focus:border-transparent"
            />
          </div>
          <div>
            <label className="block text-sm font-medium text-gray-700 mb-1">
              <span className="text-red-500">*</span> 业务类型
            </label>
            <input
              type="text"
              value={filters.biz_type}
              onChange={(e) => handleFilterChange('biz_type', e.target.value)}
              list="biz_type_list"
              className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:outline-none focus:ring-2 focus:ring-[#1a365d] focus:border-transparent"
            />
            <datalist id="biz_type_list">
              {filterOptions.biz_type.map((v) => (
                <option key={v} value={v} />
              ))}
            </datalist>
          </div>
          <div>
            <label className="block text-sm font-medium text-gray-700 mb-1">资产类型</label>
            <select
              value={filters.asset_type}
              onChange={(e) => handleFilterChange('asset_type', e.target.value)}
              className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:outline-none focus:ring-2 focus:ring-[#1a365d] focus:border-transparent"
            >
              <option value="">全部</option>
              {filterOptions.asset_type.map((v) => (
                <option key={v} value={v}>{v}</option>
              ))}
            </select>
          </div>
          <div>
            <label className="block text-sm font-medium text-gray-700 mb-1">组合名称</label>
            <input
              type="text"
              value={filters.portfolio_name}
              onChange={(e) => handleFilterChange('portfolio_name', e.target.value)}
              placeholder="输入组合名称"
              className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:outline-none focus:ring-2 focus:ring-[#1a365d] focus:border-transparent"
            />
          </div>
          <div>
            <label className="block text-sm font-medium text-gray-700 mb-1">对账结果</label>
            <select
              value={filters.recon_result}
              onChange={(e) => handleFilterChange('recon_result', e.target.value)}
              className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:outline-none focus:ring-2 focus:ring-[#1a365d] focus:border-transparent"
            >
              <option value="">全部</option>
              <option value="一致">一致</option>
              <option value="不一致">不一致</option>
            </select>
          </div>
          <div>
            <label className="block text-sm font-medium text-gray-700 mb-1">账号</label>
            <input
              type="text"
              value={filters.account_no}
              onChange={(e) => handleFilterChange('account_no', e.target.value)}
              placeholder="券商账号"
              className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:outline-none focus:ring-2 focus:ring-[#1a365d] focus:border-transparent"
            />
          </div>
          <div>
            <label className="block text-sm font-medium text-gray-700 mb-1">境内外标志</label>
            <select
              value={filters.domestic_flag}
              onChange={(e) => handleFilterChange('domestic_flag', e.target.value)}
              className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:outline-none focus:ring-2 focus:ring-[#1a365d] focus:border-transparent"
            >
              <option value="">全部</option>
              <option value="境内">境内</option>
              <option value="境外">境外</option>
            </select>
          </div>
          <div>
            <label className="block text-sm font-medium text-gray-700 mb-1">合并年金</label>
            <select
              value={filters.merge_annuity}
              onChange={(e) => handleFilterChange('merge_annuity', e.target.value)}
              className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:outline-none focus:ring-2 focus:ring-[#1a365d] focus:border-transparent"
            >
              <option value="">全部</option>
              <option value="否">否</option>
              <option value="是">是</option>
            </select>
          </div>
        </div>
        <div className="flex items-center justify-between mt-4">
          <div className="text-sm text-gray-500">
            <span className="text-red-500">*</span> 标记的字段为必填项。
            账号列格式为<code className="mx-1 px-2 py-0.5 bg-gray-100 rounded">券商账号 --组合名称</code>，
            用" --"截取左侧即券商账号（10位或20位）
          </div>
          <div className="flex space-x-2">
            <button
              onClick={handleSearch}
              className="inline-flex items-center px-4 py-2 bg-[#1a365d] text-white rounded-lg hover:bg-[#2d4a8c] transition-colors"
            >
              <Search size={18} className="mr-2" />
              查询
            </button>
            <button
              onClick={handleExport}
              className="inline-flex items-center px-4 py-2 bg-gray-100 text-gray-700 rounded-lg hover:bg-gray-200 transition-colors"
            >
              <Download size={18} className="mr-2" />
              导出
            </button>
          </div>
        </div>
      </div>

      {/* Data Table */}
      <div className="bg-white rounded-xl shadow-sm p-6 border border-gray-100">
        <div className="overflow-x-auto">
          <table className="w-full">
            <thead>
              <tr className="border-b border-gray-200 bg-gray-50">
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">对账日期</th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">组合名称</th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">账号</th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">币种</th>
                <th className="text-right py-3 px-4 text-sm font-semibold text-gray-600">核算账头寸</th>
                <th className="text-right py-3 px-4 text-sm font-semibold text-gray-600">清算账头寸</th>
                <th className="text-center py-3 px-4 text-sm font-semibold text-gray-600">对账结果</th>
                <th className="text-right py-3 px-4 text-sm font-semibold text-gray-600">差额</th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">操作人员</th>
              </tr>
            </thead>
            <tbody>
              {positions.map((pos, index) => (
                <tr key={index} className="border-b border-gray-100 hover:bg-gray-50">
                  <td className="py-3 px-4 text-sm text-gray-900">{pos.recon_date}</td>
                  <td className="py-3 px-4 text-sm text-gray-900 max-w-xs truncate" title={pos.portfolio_name}>
                    {pos.portfolio_name}
                  </td>
                  <td className="py-3 px-4 text-sm text-gray-900 font-mono" title={pos.account_no}>
                    {pos.account_display || pos.account_no}
                  </td>
                  <td className="py-3 px-4 text-sm text-gray-600">{pos.currency}</td>
                  <td className="py-3 px-4 text-sm text-gray-900 text-right font-mono">
                    {formatNumber(pos.accounting_position)}
                  </td>
                  <td className="py-3 px-4 text-sm text-gray-900 text-right font-mono">
                    {formatNumber(pos.settlement_position)}
                  </td>
                  <td className="py-3 px-4 text-center">
                    <span
                      className={clsx(
                        'inline-flex items-center px-2 py-1 rounded-full text-xs font-medium',
                        pos.recon_result === '一致' ? 'bg-green-100 text-green-800' : 'bg-red-100 text-red-800'
                      )}
                    >
                      {pos.recon_result}
                    </span>
                  </td>
                  <td className={clsx(
                    'py-3 px-4 text-sm text-right font-mono',
                    pos.diff > 0 ? 'text-red-600' : pos.diff < 0 ? 'text-blue-600' : 'text-gray-900'
                  )}>
                    {formatNumber(pos.diff)}
                  </td>
                  <td className="py-3 px-4 text-sm text-gray-600">{pos.operator}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>

        {positions.length === 0 && (
          <div className="text-center py-12">
            <Scale size={48} className="mx-auto text-gray-400 mb-4" />
            <h3 className="text-lg font-medium text-gray-900 mb-2">暂无数据</h3>
            <p className="text-gray-600">请调整筛选条件后重新查询</p>
          </div>
        )}

        {positions.length > 0 && (
          <div className="mt-4 text-sm text-gray-500">
            共 {positions.length} 条记录
          </div>
        )}
      </div>
    </div>
  );
};

export default PositionRecon;
