import React, { useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { ArrowLeft, Save } from 'lucide-react';
import { pensionPaymentService } from '../../services/pensionPaymentService';
import { useAppStore } from '../../stores/appStore';

const PensionPaymentForm: React.FC = () => {
  const navigate = useNavigate();
  const { pensionPayments, setPensionPayments } = useAppStore();
  const [loading, setLoading] = useState(false);
  const [formData, setFormData] = useState({
    plan_id: '',
    participant_id: '',
    participant_name: '',
    type: 'retirement' as const,
    amount: 0,
    payment_date: new Date().toISOString().split('T')[0],
    status: 'pending' as const,
  });

  const handleChange = (
    e: React.ChangeEvent<HTMLInputElement | HTMLSelectElement | HTMLTextAreaElement>
  ) => {
    const { name, value } = e.target;
    setFormData((prev) => ({
      ...prev,
      [name]: name === 'amount' ? parseFloat(value) || 0 : value,
    }));
  };

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    try {
      setLoading(true);
      const newPayment = await pensionPaymentService.create(formData);
      setPensionPayments([...pensionPayments, newPayment]);
      navigate('/pension-payments');
    } catch (error) {
      console.error('Error creating pension payment:', error);
    } finally {
      setLoading(false);
    }
  };

  return (
    <div className="space-y-6">
      {/* Header */}
      <div className="flex items-center space-x-4">
        <button
          onClick={() => navigate('/pension-payments')}
          className="p-2 text-gray-600 hover:text-[#1a365d] hover:bg-gray-100 rounded-lg transition-colors"
        >
          <ArrowLeft size={24} />
        </button>
        <div>
          <h1 className="text-3xl font-bold text-gray-900">新增养老金支付</h1>
          <p className="text-gray-600 mt-1">创建新的养老金支付记录</p>
        </div>
      </div>

      {/* Form */}
      <div className="bg-white rounded-xl shadow-sm p-6 border border-gray-100">
        <form onSubmit={handleSubmit} className="space-y-6">
          <div className="grid grid-cols-1 md:grid-cols-2 gap-6">
            <div>
              <label className="block text-sm font-medium text-gray-700 mb-2">
                计划编号 <span className="text-red-500">*</span>
              </label>
              <input
                type="text"
                name="plan_id"
                value={formData.plan_id}
                onChange={handleChange}
                required
                className="w-full px-4 py-2 border border-gray-300 rounded-lg focus:outline-none focus:ring-2 focus:ring-[#1a365d] focus:border-transparent"
                placeholder="请输入计划编号"
              />
            </div>

            <div>
              <label className="block text-sm font-medium text-gray-700 mb-2">
                参与者编号 <span className="text-red-500">*</span>
              </label>
              <input
                type="text"
                name="participant_id"
                value={formData.participant_id}
                onChange={handleChange}
                required
                className="w-full px-4 py-2 border border-gray-300 rounded-lg focus:outline-none focus:ring-2 focus:ring-[#1a365d] focus:border-transparent"
                placeholder="请输入参与者编号"
              />
            </div>

            <div>
              <label className="block text-sm font-medium text-gray-700 mb-2">
                参与者姓名 <span className="text-red-500">*</span>
              </label>
              <input
                type="text"
                name="participant_name"
                value={formData.participant_name}
                onChange={handleChange}
                required
                className="w-full px-4 py-2 border border-gray-300 rounded-lg focus:outline-none focus:ring-2 focus:ring-[#1a365d] focus:border-transparent"
                placeholder="请输入参与者姓名"
              />
            </div>

            <div>
              <label className="block text-sm font-medium text-gray-700 mb-2">
                支付类型 <span className="text-red-500">*</span>
              </label>
              <select
                name="type"
                value={formData.type}
                onChange={handleChange}
                required
                className="w-full px-4 py-2 border border-gray-300 rounded-lg focus:outline-none focus:ring-2 focus:ring-[#1a365d] focus:border-transparent"
              >
                <option value="retirement">退休</option>
                <option value="disability">残疾</option>
                <option value="death">死亡</option>
                <option value="other">其他</option>
              </select>
            </div>

            <div>
              <label className="block text-sm font-medium text-gray-700 mb-2">
                支付金额 <span className="text-red-500">*</span>
              </label>
              <input
                type="number"
                name="amount"
                value={formData.amount}
                onChange={handleChange}
                required
                min="0"
                step="0.01"
                className="w-full px-4 py-2 border border-gray-300 rounded-lg focus:outline-none focus:ring-2 focus:ring-[#1a365d] focus:border-transparent"
                placeholder="0.00"
              />
            </div>

            <div>
              <label className="block text-sm font-medium text-gray-700 mb-2">
                支付日期 <span className="text-red-500">*</span>
              </label>
              <input
                type="date"
                name="payment_date"
                value={formData.payment_date}
                onChange={handleChange}
                required
                className="w-full px-4 py-2 border border-gray-300 rounded-lg focus:outline-none focus:ring-2 focus:ring-[#1a365d] focus:border-transparent"
              />
            </div>

            <div>
              <label className="block text-sm font-medium text-gray-700 mb-2">
                状态 <span className="text-red-500">*</span>
              </label>
              <select
                name="status"
                value={formData.status}
                onChange={handleChange}
                required
                className="w-full px-4 py-2 border border-gray-300 rounded-lg focus:outline-none focus:ring-2 focus:ring-[#1a365d] focus:border-transparent"
              >
                <option value="pending">待处理</option>
                <option value="approved">已批准</option>
                <option value="paid">已支付</option>
                <option value="rejected">已拒绝</option>
              </select>
            </div>
          </div>

          <div className="flex items-center justify-end space-x-4 pt-6 border-t border-gray-100">
            <button
              type="button"
              onClick={() => navigate('/pension-payments')}
              className="px-6 py-2 border border-gray-300 text-gray-700 rounded-lg hover:bg-gray-50 transition-colors"
            >
              取消
            </button>
            <button
              type="submit"
              disabled={loading}
              className="inline-flex items-center px-6 py-2 bg-[#1a365d] text-white rounded-lg hover:bg-[#2b6cb0] transition-colors disabled:opacity-50"
            >
              <Save size={20} className="mr-2" />
              {loading ? '保存中...' : '保存'}
            </button>
          </div>
        </form>
      </div>
    </div>
  );
};

export default PensionPaymentForm;
