import { useState, useEffect } from 'react';
import { X } from 'lucide-react';
import instructionService, { InstructionCreateRequest } from '../../services/instructionService';
import authService from '../../services/authService';
import { portfolioService } from '../../services/portfolioService';

interface InstructionFormProps {
  onClose: () => void;
  onSuccess: () => void;
}

export default function InstructionForm({ onClose, onSuccess }: InstructionFormProps) {
  const currentUser = authService.getCachedUser();
  const [portfolios, setPortfolios] = useState<any[]>([]);
  const [loading, setLoading] = useState(false);
  
  const [formData, setFormData] = useState<InstructionCreateRequest>({
    portfolio_id: '',
    type: 'fund_subscribe',
    direction: 'in',
    business_type: 'fund_subscribe',
    business_stage: 'subscribe_confirm',
    security_name: '',
    security_code: '',
    commission_fee: 0,
    confirm_shares: undefined,
    confirm_amount: undefined,
    security_date: '',
    account_no: '',
    account_name: '',
    bank_name: '',
    security_account: '',
    amount: 0,
    remarks: '',
  });

  useEffect(() => {
    fetchPortfolios();
  }, []);

  const fetchPortfolios = async () => {
    try {
      const data = await portfolioService.getAll();
      setPortfolios(data);
    } catch (error) {
      console.error('获取投资组合失败:', error);
    }
  };

  const handleBusinessTypeChange = (business_type: string) => {
    setFormData({ 
      ...formData, 
      business_type,
      type: business_type,
      // 根据业务类型自动设置默认值
      business_stage: business_type.includes('subscribe') ? 'subscribe_confirm' : 'redeem_confirm',
      direction: 'in',
    });
  };

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setLoading(true);
    try {
      await instructionService.createInstruction({
        ...formData,
        submitter: currentUser?.real_name || '未知用户',
      } as any);
      onSuccess();
    } catch (error) {
      alert('创建失败，请重试');
    } finally {
      setLoading(false);
    }
  };

  return (
    <div className="fixed inset-0 bg-black/50 flex items-center justify-center z-50">
      <div className="bg-white rounded-xl shadow-xl w-full max-w-2xl mx-4 max-h-[90vh] overflow-y-auto">
        <div className="flex items-center justify-between p-6 border-b sticky top-0 bg-white">
          <h2 className="text-xl font-bold">新增指令</h2>
          <button onClick={onClose} className="text-gray-500 hover:text-gray-700">
            <X className="w-6 h-6" />
          </button>
        </div>

        <form onSubmit={handleSubmit} className="p-6 space-y-6">
          {/* 基本信息 */}
          <div>
            <h3 className="text-lg font-semibold mb-3 text-[#1a365d]">基本信息</h3>
            <div className="grid grid-cols-2 gap-4">
              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">投资组合</label>
                <select
                  value={formData.portfolio_id}
                  onChange={(e) => setFormData({ ...formData, portfolio_id: e.target.value })}
                  className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-blue-500"
                  required
                >
                  <option value="">请选择投资组合</option>
                  {portfolios.map((p) => (
                    <option key={p.id} value={p.id}>{p.name}</option>
                  ))}
                </select>
              </div>
              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">证券结算日</label>
                <input
                  type="date"
                  value={formData.security_date || ''}
                  onChange={(e) => setFormData({ ...formData, security_date: e.target.value })}
                  className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-blue-500"
                />
              </div>
            </div>
          </div>

          {/* 业务信息 */}
          <div>
            <h3 className="text-lg font-semibold mb-3 text-[#1a365d]">业务信息</h3>
            <div className="grid grid-cols-2 gap-4">
              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">业务类型</label>
                <select
                  value={formData.business_type}
                  onChange={(e) => handleBusinessTypeChange(e.target.value)}
                  className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-blue-500"
                  required
                >
                  <option value="fund_subscribe">基金与资管计划投资申购</option>
                  <option value="fund_redeem">基金与资管计划投资赎回</option>
                  <option value="insurance_subscribe">保险产品申购</option>
                  <option value="insurance_redeem">保险产品赎回</option>
                </select>
              </div>
              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">业务阶段</label>
                <select
                  value={formData.business_stage || ''}
                  onChange={(e) => setFormData({ ...formData, business_stage: e.target.value })}
                  className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-blue-500"
                >
                  <option value="subscribe_confirm">申购确认</option>
                  <option value="redeem_confirm">赎回确认</option>
                </select>
              </div>
              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">资金方向</label>
                <select
                  value={formData.direction}
                  onChange={(e) => setFormData({ ...formData, direction: e.target.value })}
                  className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-blue-500"
                >
                  <option value="in">非出款</option>
                  <option value="out">出款</option>
                </select>
              </div>
              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">投资名称</label>
                <input
                  type="text"
                  value={formData.security_name || ''}
                  onChange={(e) => setFormData({ ...formData, security_name: e.target.value })}
                  className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-blue-500"
                  placeholder="请输入投资基金/保险产品名称"
                />
              </div>
              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">证券/产品代码</label>
                <input
                  type="text"
                  value={formData.security_code || ''}
                  onChange={(e) => setFormData({ ...formData, security_code: e.target.value })}
                  className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-blue-500"
                  placeholder="请输入证券代码"
                />
              </div>
              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">手续费</label>
                <input
                  type="number"
                  value={formData.commission_fee || 0}
                  onChange={(e) => setFormData({ ...formData, commission_fee: parseFloat(e.target.value) || 0 })}
                  className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-blue-500"
                  step="0.01"
                />
              </div>
              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">确认份额</label>
                <input
                  type="number"
                  value={formData.confirm_shares || ''}
                  onChange={(e) => setFormData({ ...formData, confirm_shares: parseFloat(e.target.value) || undefined })}
                  className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-blue-500"
                  placeholder="请输入确认份额"
                />
              </div>
              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">确认金额</label>
                <input
                  type="number"
                  value={formData.confirm_amount || ''}
                  onChange={(e) => setFormData({ ...formData, confirm_amount: parseFloat(e.target.value) || undefined })}
                  className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-blue-500"
                  placeholder="请输入确认金额"
                />
              </div>
            </div>
          </div>

          {/* 结算信息 */}
          <div>
            <h3 className="text-lg font-semibold mb-3 text-[#1a365d]">结算信息</h3>
            <div className="grid grid-cols-2 gap-4">
              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">基金/证券账号</label>
                <input
                  type="text"
                  value={formData.security_account || ''}
                  onChange={(e) => setFormData({ ...formData, security_account: e.target.value })}
                  className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-blue-500"
                  placeholder="请输入基金账号"
                />
              </div>
              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">银行账号</label>
                <input
                  type="text"
                  value={formData.account_no || ''}
                  onChange={(e) => setFormData({ ...formData, account_no: e.target.value })}
                  className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-blue-500"
                  placeholder="请输入银行账号"
                />
              </div>
              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">户名</label>
                <input
                  type="text"
                  value={formData.account_name || ''}
                  onChange={(e) => setFormData({ ...formData, account_name: e.target.value })}
                  className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-blue-500"
                  placeholder="请输入账户名称"
                />
              </div>
              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">开户行</label>
                <input
                  type="text"
                  value={formData.bank_name || ''}
                  onChange={(e) => setFormData({ ...formData, bank_name: e.target.value })}
                  className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-blue-500"
                  placeholder="请输入开户银行"
                />
              </div>
            </div>
          </div>

          {/* 备注 */}
          <div>
            <label className="block text-sm font-medium text-gray-700 mb-1">备注</label>
            <textarea
              value={formData.remarks || ''}
              onChange={(e) => setFormData({ ...formData, remarks: e.target.value })}
              className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-blue-500"
              rows={3}
              placeholder="可选填写备注信息"
            />
          </div>

          {/* 按钮 */}
          <div className="flex gap-3 pt-4">
            <button
              type="button"
              onClick={onClose}
              className="flex-1 px-4 py-2 border border-gray-300 rounded-lg hover:bg-gray-50 transition-colors"
            >
              取消
            </button>
            <button
              type="submit"
              disabled={loading}
              className="flex-1 px-4 py-2 bg-[#1a365d] text-white rounded-lg hover:bg-[#2b6cb0] transition-colors disabled:opacity-50"
            >
              {loading ? '提交中...' : '提交'}
            </button>
          </div>
        </form>
      </div>
    </div>
  );
}
