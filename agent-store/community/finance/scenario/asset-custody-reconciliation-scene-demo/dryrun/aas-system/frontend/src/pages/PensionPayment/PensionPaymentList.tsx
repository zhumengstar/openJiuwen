import React, { useEffect, useState } from 'react';
import { Link } from 'react-router-dom';
import { Plus, Wallet, CheckCircle, XCircle, Clock } from 'lucide-react';
import { pensionPaymentService, PensionPayment } from '../../services/pensionPaymentService';
import { useAppStore } from '../../stores/appStore';
import { clsx } from 'clsx';

const PensionPaymentList: React.FC = () => {
  const { pensionPayments, setPensionPayments } = useAppStore();
  const [loading, setLoading] = useState(true);
  const [filterStatus, setFilterStatus] = useState<string>('');

  useEffect(() => {
    const fetchData = async () => {
      try {
        setLoading(true);
        const data = await pensionPaymentService.getAll();
        setPensionPayments(data);
      } catch (error) {
        console.error('Error fetching pension payments:', error);
      } finally {
        setLoading(false);
      }
    };
    fetchData();
  }, []);

  const handleApprove = async (id: string) => {
    try {
      await pensionPaymentService.approve(id);
      setPensionPayments(
        pensionPayments.map((p) =>
          p.id === id ? { ...p, status: 'approved' } : p
        )
      );
    } catch (error) {
      console.error('Error approving payment:', error);
    }
  };

  const handleReject = async (id: string) => {
    try {
      await pensionPaymentService.reject(id);
      setPensionPayments(
        pensionPayments.map((p) =>
          p.id === id ? { ...p, status: 'rejected' } : p
        )
      );
    } catch (error) {
      console.error('Error rejecting payment:', error);
    }
  };

  const filteredPayments = pensionPayments.filter((p) => {
    if (filterStatus && p.status !== filterStatus) return false;
    return true;
  });

  const statusCounts = {
    pending: pensionPayments.filter((p) => p.status === 'pending').length,
    approved: pensionPayments.filter((p) => p.status === 'approved').length,
    paid: pensionPayments.filter((p) => p.status === 'paid').length,
    rejected: pensionPayments.filter((p) => p.status === 'rejected').length,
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
          <h1 className="text-3xl font-bold text-gray-900">养老金支付</h1>
          <p className="text-gray-600 mt-1">管理养老金计划支付</p>
        </div>
        <Link
          to="/pension-payments/new"
          className="inline-flex items-center px-4 py-2 bg-[#1a365d] text-white rounded-lg hover:bg-[#2b6cb0] transition-colors"
        >
          <Plus size={20} className="mr-2" />
          新增支付
        </Link>
      </div>

      {/* Status Summary */}
      <div className="grid grid-cols-1 md:grid-cols-4 gap-4">
        <div className="bg-white rounded-xl shadow-sm p-4 border border-gray-100">
          <div className="flex items-center justify-between">
            <div>
              <p className="text-sm text-gray-600">待处理</p>
              <p className="text-2xl font-bold text-yellow-600 mt-1">{statusCounts.pending}</p>
            </div>
            <div className="w-10 h-10 bg-yellow-100 rounded-lg flex items-center justify-center">
              <Clock size={20} className="text-yellow-600" />
            </div>
          </div>
        </div>

        <div className="bg-white rounded-xl shadow-sm p-4 border border-gray-100">
          <div className="flex items-center justify-between">
            <div>
              <p className="text-sm text-gray-600">已批准</p>
              <p className="text-2xl font-bold text-blue-600 mt-1">{statusCounts.approved}</p>
            </div>
            <div className="w-10 h-10 bg-blue-100 rounded-lg flex items-center justify-center">
              <CheckCircle size={20} className="text-blue-600" />
            </div>
          </div>
        </div>

        <div className="bg-white rounded-xl shadow-sm p-4 border border-gray-100">
          <div className="flex items-center justify-between">
            <div>
              <p className="text-sm text-gray-600">已支付</p>
              <p className="text-2xl font-bold text-green-600 mt-1">{statusCounts.paid}</p>
            </div>
            <div className="w-10 h-10 bg-green-100 rounded-lg flex items-center justify-center">
              <Wallet size={20} className="text-green-600" />
            </div>
          </div>
        </div>

        <div className="bg-white rounded-xl shadow-sm p-4 border border-gray-100">
          <div className="flex items-center justify-between">
            <div>
              <p className="text-sm text-gray-600">已拒绝</p>
              <p className="text-2xl font-bold text-red-600 mt-1">{statusCounts.rejected}</p>
            </div>
            <div className="w-10 h-10 bg-red-100 rounded-lg flex items-center justify-center">
              <XCircle size={20} className="text-red-600" />
            </div>
          </div>
        </div>
      </div>

      {/* Filter */}
      <div className="bg-white rounded-xl shadow-sm p-4 border border-gray-100">
        <select
          value={filterStatus}
          onChange={(e) => setFilterStatus(e.target.value)}
          className="px-4 py-2 border border-gray-300 rounded-lg focus:outline-none focus:ring-2 focus:ring-[#1a365d] focus:border-transparent"
        >
          <option value="">所有状态</option>
          <option value="pending">待处理</option>
          <option value="approved">已批准</option>
          <option value="paid">已支付</option>
          <option value="rejected">已拒绝</option>
        </select>
      </div>

      {/* Payments Table */}
      <div className="bg-white rounded-xl shadow-sm p-6 border border-gray-100">
        <div className="overflow-x-auto">
          <table className="w-full">
            <thead>
              <tr className="border-b border-gray-200">
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">
                  支付编号
                </th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">
                  参与者
                </th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">
                  支付类型
                </th>
                <th className="text-right py-3 px-4 text-sm font-semibold text-gray-600">金额</th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">
                  支付日期
                </th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">状态</th>
                <th className="text-left py-3 px-4 text-sm font-semibold text-gray-600">操作</th>
              </tr>
            </thead>
            <tbody>
              {filteredPayments.map((payment) => (
                <tr key={payment.id} className="border-b border-gray-100 hover:bg-gray-50">
                  <td className="py-3 px-4 text-sm text-gray-900">{payment.id}</td>
                  <td className="py-3 px-4 text-sm text-gray-900">
                    <div>
                      <div className="font-medium">{payment.participant_name}</div>
                      <div className="text-xs text-gray-500">{payment.participant_id}</div>
                    </div>
                  </td>
                  <td className="py-3 px-4">
                    <span className="inline-flex items-center px-2 py-1 rounded-full text-xs font-medium bg-purple-100 text-purple-800">
                      {payment.type === 'retirement' && '退休'}
                      {payment.type === 'disability' && '残疾'}
                      {payment.type === 'death' && '死亡'}
                      {payment.type === 'other' && '其他'}
                    </span>
                  </td>
                  <td className="py-3 px-4 text-sm font-semibold text-gray-900 text-right">
                    ¥{payment.amount.toLocaleString()}
                  </td>
                  <td className="py-3 px-4 text-sm text-gray-600">{payment.payment_date}</td>
                  <td className="py-3 px-4">
                    <span
                      className={clsx(
                        'inline-flex items-center px-2 py-1 rounded-full text-xs font-medium',
                        payment.status === 'pending' && 'bg-yellow-100 text-yellow-800',
                        payment.status === 'approved' && 'bg-blue-100 text-blue-800',
                        payment.status === 'paid' && 'bg-green-100 text-green-800',
                        payment.status === 'rejected' && 'bg-red-100 text-red-800'
                      )}
                    >
                      {payment.status === 'pending' && <Clock size={12} className="mr-1" />}
                      {payment.status === 'approved' && <CheckCircle size={12} className="mr-1" />}
                      {payment.status === 'paid' && <Wallet size={12} className="mr-1" />}
                      {payment.status === 'rejected' && <XCircle size={12} className="mr-1" />}
                      {payment.status === 'pending' && '待处理'}
                      {payment.status === 'approved' && '已批准'}
                      {payment.status === 'paid' && '已支付'}
                      {payment.status === 'rejected' && '已拒绝'}
                    </span>
                  </td>
                  <td className="py-3 px-4">
                    {payment.status === 'pending' && (
                      <div className="flex items-center space-x-2">
                        <button
                          onClick={() => handleApprove(payment.id)}
                          className="px-3 py-1 text-xs bg-green-600 text-white rounded hover:bg-green-700 transition-colors"
                        >
                          批准
                        </button>
                        <button
                          onClick={() => handleReject(payment.id)}
                          className="px-3 py-1 text-xs bg-red-600 text-white rounded hover:bg-red-700 transition-colors"
                        >
                          拒绝
                        </button>
                      </div>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>

        {filteredPayments.length === 0 && (
          <div className="text-center py-12">
            <Wallet size={48} className="mx-auto text-gray-400 mb-4" />
            <h3 className="text-lg font-medium text-gray-900 mb-2">暂无支付记录</h3>
            <p className="text-gray-600">点击上方按钮新增支付</p>
          </div>
        )}
      </div>
    </div>
  );
};

export default PensionPaymentList;
