import { useState, useEffect, useCallback } from 'react';
import { 
  Plus, Search, Filter, CheckCircle, XCircle, 
  Clock, FileText, RefreshCw, ArrowRight, Eye,
  UserCheck, Edit3, Zap, Upload, ChevronDown, CheckSquare, Square, Paperclip, Download, Loader2
} from 'lucide-react';
import instructionService, { Instruction } from '../../services/instructionService';
import { portfolioService, Portfolio } from '../../services/portfolioService';
import authService from '../../services/authService';
import InstructionForm from './InstructionForm';

// 解析附件字段（后端存储为 JSON 字符串）
function parseAttachment(att: string | null | undefined): { filename: string; url: string } | null {
  if (!att) return null;
  try {
    if (typeof att === 'string') {
      return JSON.parse(att);
    }
    return att as any;
  } catch {
    return null;
  }
}

export default function InstructionList() {
  const [instructions, setInstructions] = useState<Instruction[]>([]);
  const [portfolios, setPortfolios] = useState<Portfolio[]>([]);
  const [loading, setLoading] = useState(true);
  const [showForm, setShowForm] = useState(false);
  const [selectedInstruction, setSelectedInstruction] = useState<Instruction | null>(null);
  const [showDetail, setShowDetail] = useState(false);
  const [showFillForm, setShowFillForm] = useState(false);
  const [selectedIds, setSelectedIds] = useState<Set<string>>(new Set());
  const [editingCell, setEditingCell] = useState<{ id: string; field: string } | null>(null);
  const [editValue, setEditValue] = useState<string>('');
  const [editingTimeId, setEditingTimeId] = useState<string | null>(null);
  const [editTimeValue, setEditTimeValue] = useState<string>('');
  const [uploadingAttachment, setUploadingAttachment] = useState(false);
  const [editingStatusId, setEditingStatusId] = useState<string | null>(null);
  const [fillData, setFillData] = useState({
    confirm_shares: '',
    confirm_amount: '',
    commission_fee: '',
    security_date: '',
    security_account: '',
    remarks: '',
  });
  
  const [filters, setFilters] = useState({
    business_type: '',
    status: '',
    direction: '',
    keyword: '',
  });

  const currentUser = authService.getCachedUser();

  // 投资组合 id -> name 映射
  const portfolioMap = new Map(portfolios.map(p => [p.id, p.name]));
  const getPortfolioName = (id: string) => portfolioMap.get(id) || id || '-';

  // 使用 useCallback 避免闭包问题
  const fetchInstructions = useCallback(async () => {
    try {
      setLoading(true);
      const data = await instructionService.getInstructions({
        business_type: filters.business_type || undefined,
        status: filters.status || undefined,
        direction: filters.direction || undefined,
        keyword: filters.keyword || undefined,
      });
      setInstructions(data);
    } catch (error) {
      console.error('获取指令列表失败:', error);
    } finally {
      setLoading(false);
    }
  }, [filters.business_type, filters.status, filters.direction, filters.keyword]);

  // 加载投资组合列表（用于名称映射）
  const fetchPortfolios = useCallback(async () => {
    try {
      const data = await portfolioService.getAll();
      setPortfolios(data);
    } catch (error) {
      console.error('获取投资组合失败:', error);
    }
  }, []);

  useEffect(() => {
    fetchInstructions();
    fetchPortfolios();
  }, [fetchInstructions, fetchPortfolios]);

  // 全选/取消全选
  const toggleSelectAll = () => {
    if (selectedIds.size === instructions.length) {
      setSelectedIds(new Set());
    } else {
      setSelectedIds(new Set(instructions.map(i => i.id)));
    }
  };

  // 单选/取消单选
  const toggleSelect = (id: string) => {
    const newSelected = new Set(selectedIds);
    if (newSelected.has(id)) {
      newSelected.delete(id);
    } else {
      newSelected.add(id);
    }
    setSelectedIds(newSelected);
  };

  // 批量认领
  const handleBatchClaim = async () => {
    if (selectedIds.size === 0) {
      alert('请先选择要认领的指令');
      return;
    }
    if (!confirm(`确定认领选中的 ${selectedIds.size} 条指令吗？`)) return;
    
    const handler = currentUser?.real_name || '管理员';
    const ids = Array.from(selectedIds);
    
    // 显示进度
    setLoading(true);
    
    // 并行处理所有请求
    const results = await Promise.all(
      ids.map(id => 
        instructionService.claimInstruction(id, handler)
          .then(() => ({ id, success: true }))
          .catch(() => ({ id, success: false }))
      )
    );
    
    const success = results.filter(r => r.success).length;
    const failed = results.filter(r => !r.success).length;
    
    setLoading(false);
    alert(`批量认领完成：成功 ${success} 条${failed > 0 ? `，失败 ${failed} 条` : ''}`);
    setSelectedIds(new Set());
    fetchInstructions();
  };

  // 批量审核
  const handleBatchApprove = async () => {
    if (selectedIds.size === 0) {
      alert('请先选择要审核的指令');
      return;
    }
    if (!confirm(`确定审核选中的 ${selectedIds.size} 条指令吗？`)) return;
    
    const reviewer = currentUser?.real_name || '管理员';
    const ids = Array.from(selectedIds);
    
    // 显示进度
    setLoading(true);
    
    // 并行处理所有请求
    const results = await Promise.all(
      ids.map(id => 
        instructionService.approveInstruction(id, reviewer)
          .then(() => ({ id, success: true }))
          .catch(() => ({ id, success: false }))
      )
    );
    
    const success = results.filter(r => r.success).length;
    const failed = results.filter(r => !r.success).length;
    
    setLoading(false);
    alert(`批量审核完成：成功 ${success} 条${failed > 0 ? `，失败 ${failed} 条` : ''}`);
    setSelectedIds(new Set());
    fetchInstructions();
  };

  // 打开填写数据表单
  const openFillForm = (instruction: Instruction) => {
    setSelectedInstruction(instruction);
    setFillData({
      confirm_shares: instruction.confirm_shares?.toString() || '',
      confirm_amount: instruction.confirm_amount?.toString() || '',
      commission_fee: instruction.commission_fee?.toString() || '',
      security_date: instruction.security_date || '',
      security_account: instruction.security_account || '',
      remarks: instruction.remarks || '',
    });
    setShowFillForm(true);
  };

  // 提交填写数据
  const handleFillData = async () => {
    if (!selectedInstruction) return;
    try {
      await instructionService.fillInstruction(selectedInstruction.id, {
        confirm_shares: fillData.confirm_shares ? parseFloat(fillData.confirm_shares) : null,
        confirm_amount: fillData.confirm_amount ? parseFloat(fillData.confirm_amount) : null,
        commission_fee: fillData.commission_fee ? parseFloat(fillData.commission_fee) : null,
        security_date: fillData.security_date || null,
        security_account: fillData.security_account || null,
        remarks: fillData.remarks || null,
      });
      alert('数据填写成功');
      setShowFillForm(false);
      fetchInstructions();
    } catch (error: any) {
      const msg = error?.response?.data?.detail || '填写失败';
      alert(msg);
    }
  };

  // 一键完成处理
  const handleAutoComplete = async (id: string) => {
    if (!confirm('确定一键完成该指令吗？\n包括：认领 + 填写数据 + 提交审核')) return;
    try {
      await instructionService.autoCompleteInstruction(id);
      alert('一键完成处理成功');
      fetchInstructions();
    } catch (error: any) {
      const msg = error?.response?.data?.detail || '处理失败';
      alert(msg);
    }
  };

  const handleClaim = async (id: string) => {
    if (!confirm('确定认领该指令吗？')) return;
    try {
      await instructionService.claimInstruction(id, currentUser?.real_name || '管理员');
      fetchInstructions();
      alert('认领成功');
    } catch (error) {
      alert('操作失败');
    }
  };

  const handleSubmit = async (id: string) => {
    // 前端校验：附件和手续费不能为空
    const ins = instructions.find(i => i.id === id);
    if (ins) {
      const missing: string[] = [];
      if (!ins.attachment) missing.push('附件');
      if (!ins.commission_fee || ins.commission_fee === 0) missing.push('手续费');
      if (missing.length > 0) {
        alert(`提交失败，以下信息不能为空：${missing.join('、')}\n请在详情中补充后再提交。`);
        return;
      }
    }
    if (!confirm('确定提交该指令吗？提交后将进入审核环节')) return;
    try {
      await instructionService.submitInstruction(id);
      fetchInstructions();
      alert('提交成功');
    } catch (error: any) {
      const msg = error?.response?.data?.detail || '操作失败';
      alert(msg);
    }
  };

  // 修改指令状态
  const handleStatusChange = async (id: string, newStatus: string) => {
    setEditingStatusId(null);
    try {
      await instructionService.updateStatus(id, newStatus);
      fetchInstructions();
    } catch (error: any) {
      const msg = error?.response?.data?.detail || '状态修改失败';
      alert(msg);
    }
  };

  const handleApprove = async (id: string) => {
    if (!confirm('确定审核通过该指令吗？')) return;
    try {
      await instructionService.approveInstruction(id, currentUser?.real_name || '管理员');
      fetchInstructions();
      alert('审核成功');
    } catch (error) {
      alert('操作失败');
    }
  };

  const handleReject = async (id: string) => {
    const reason = prompt('请输入拒绝原因：');
    if (!reason) return;
    try {
      await instructionService.rejectInstruction(id, currentUser?.real_name || '管理员', reason);
      fetchInstructions();
      alert('已拒绝');
    } catch (error) {
      alert('操作失败');
    }
  };

  const handleExecute = async (id: string) => {
    if (!confirm('确定执行该指令吗？')) return;
    try {
      await instructionService.executeInstruction(id);
      fetchInstructions();
      alert('执行成功');
    } catch (error) {
      alert('操作失败');
    }
  };

  const handleCancel = async (id: string) => {
    if (!confirm('确定撤销该指令吗？')) return;
    try {
      await instructionService.cancelInstruction(id);
      fetchInstructions();
      alert('已撤销');
    } catch (error) {
      alert('操作失败');
    }
  };

  const formatAmount = (amount?: number) => {
    if (!amount && amount !== 0) return '-';
    if (amount >= 10000) {
      return (amount / 10000).toFixed(2) + ' 万';
    }
    return amount.toFixed(2);
  };

  const formatDate = (dateStr: string) => {
    return new Date(dateStr).toLocaleString('zh-CN');
  };

  // 开始编辑单元格
  const startEditCell = (id: string, field: string, value: number | undefined) => {
    setEditingCell({ id, field });
    setEditValue(value?.toString() || '');
  };

  // 保存单元格编辑
  const saveEditCell = async () => {
    if (!editingCell) return;
    
    const { id, field } = editingCell;
    const updateData: Record<string, any> = {};
    updateData[field] = editValue ? parseFloat(editValue) : null;
    
    try {
      await instructionService.fillInstruction(id, updateData);
      // 重新从后端获取最新数据，确保本地状态与后端一致
      await fetchInstructions();
      alert('保存成功');
    } catch (error: any) {
      const msg = error?.response?.data?.detail || '保存失败';
      alert(msg);
    }
    
    setEditingCell(null);
    setEditValue('');
  };

  // 取消编辑
  const cancelEditCell = () => {
    setEditingCell(null);
    setEditValue('');
  };

  // ISO -> datetime-local 格式
  const toDatetimeLocal = (isoStr: string) => {
    if (!isoStr) return '';
    const d = new Date(isoStr);
    const pad = (n: number) => String(n).padStart(2, '0');
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`;
  };

  // 开始编辑提交时间
  const startEditTime = (id: string, createdAt: string) => {
    setEditingTimeId(id);
    setEditTimeValue(toDatetimeLocal(createdAt));
  };

  // 保存提交时间
  const saveEditTime = async () => {
    if (!editingTimeId) return;
    const isoValue = editTimeValue ? new Date(editTimeValue).toISOString() : null;
    try {
      await instructionService.fillInstruction(editingTimeId, { created_at: isoValue });
      await fetchInstructions();
    } catch (error: any) {
      const msg = error?.response?.data?.detail || '保存失败';
      alert(msg);
    }
    setEditingTimeId(null);
    setEditTimeValue('');
  };

  // 上传附件
  const handleUploadAttachment = async (instructionId: string, file: File) => {
    try {
      setUploadingAttachment(true);
      const updated = await instructionService.uploadAttachment(instructionId, file);
      // 更新本地状态
      setInstructions(prev => prev.map(inst => inst.id === instructionId ? { ...inst, attachment: updated.attachment } : inst));
      setSelectedInstruction(updated);
      alert('附件上传成功');
    } catch (error: any) {
      const msg = error?.response?.data?.detail || '上传失败';
      alert(msg);
    } finally {
      setUploadingAttachment(false);
    }
  };

  // 检查是否在编辑状态
  const isEditing = (id: string, field: string) => {
    return editingCell?.id === id && editingCell?.field === field;
  };

  if (loading) {
    return (
      <div className="flex items-center justify-center h-64">
        <div className="animate-spin rounded-full h-12 w-12 border-b-2 border-[#1a365d]"></div>
      </div>
    );
  }

  return (
    <div className="space-y-6">
      <div className="flex items-center justify-between">
        <h1 className="text-2xl font-bold text-gray-800">我的指令</h1>
        <button
          onClick={() => setShowForm(true)}
          className="flex items-center gap-2 bg-[#1a365d] text-white px-4 py-2 rounded-lg hover:bg-[#2b6cb0] transition-colors"
        >
          <Plus className="w-5 h-5" />
          新增指令
        </button>
      </div>

      {/* 筛选 */}
      <div className="bg-white rounded-xl shadow-sm p-4">
        <div className="flex flex-wrap gap-4">
          <div className="flex items-center gap-2">
            <Filter className="w-4 h-4 text-gray-400" />
            <span className="text-sm text-gray-600">筛选：</span>
          </div>
          <select
            value={filters.business_type}
            onChange={(e) => setFilters({ ...filters, business_type: e.target.value })}
            className="px-3 py-1.5 border border-gray-300 rounded-lg text-sm"
          >
            <option value="">全部业务类型</option>
            <option value="fund_subscribe">基金与资管计划投资申购</option>
            <option value="fund_redeem">基金与资管计划投资赎回</option>
            <option value="insurance_subscribe">保险产品申购</option>
            <option value="insurance_redeem">保险产品赎回</option>
          </select>
          <select
            value={filters.status}
            onChange={(e) => setFilters({ ...filters, status: e.target.value })}
            className="px-3 py-1.5 border border-gray-300 rounded-lg text-sm"
          >
            <option value="">全部状态</option>
            <option value="pending">待认领</option>
            <option value="pending_submit">待提交</option>
            <option value="pending_review">待审核</option>
            <option value="approved">已审核</option>
            <option value="executed">已执行</option>
            <option value="rejected">已拒绝</option>
            <option value="cancelled">已撤销</option>
          </select>
          <select
            value={filters.direction}
            onChange={(e) => setFilters({ ...filters, direction: e.target.value })}
            className="px-3 py-1.5 border border-gray-300 rounded-lg text-sm"
          >
            <option value="">全部方向</option>
            <option value="in">非出款</option>
            <option value="out">出款</option>
          </select>
          <input
            type="text"
            placeholder="搜索指令编号..."
            value={filters.keyword}
            onChange={(e) => setFilters({ ...filters, keyword: e.target.value })}
            className="px-3 py-1.5 border border-gray-300 rounded-lg text-sm flex-1"
          />
          <button
            onClick={fetchInstructions}
            className="flex items-center gap-1 px-3 py-1.5 text-[#1a365d] border border-[#1a365d] rounded-lg hover:bg-blue-50 transition-colors"
          >
            <RefreshCw className="w-4 h-4" />
            刷新
          </button>
        </div>
      </div>

      {/* 批量操作栏 */}
      {instructions.length > 0 && (
        <div className="bg-white rounded-xl shadow-sm p-3 mb-4 flex items-center justify-between">
          <div className="flex items-center gap-2">
            <span className="text-sm text-gray-600">已选择 <span className="font-medium text-[#1a365d]">{selectedIds.size}</span> 条指令</span>
          </div>
          <div className="flex gap-2">
            <button
              onClick={handleBatchClaim}
              disabled={selectedIds.size === 0}
              className="flex items-center gap-1 px-3 py-1.5 text-sm text-green-600 border border-green-600 rounded-lg hover:bg-green-50 disabled:opacity-50 disabled:cursor-not-allowed transition-colors"
            >
              <UserCheck className="w-4 h-4" />
              批量认领
            </button>
            <button
              onClick={handleBatchApprove}
              disabled={selectedIds.size === 0}
              className="flex items-center gap-1 px-3 py-1.5 text-sm text-blue-600 border border-blue-600 rounded-lg hover:bg-blue-50 disabled:opacity-50 disabled:cursor-not-allowed transition-colors"
            >
              <CheckCircle className="w-4 h-4" />
              批量审核
            </button>
          </div>
        </div>
      )}

      {/* 指令列表 */}
      <div className="bg-white rounded-xl shadow-sm overflow-hidden">
        <div className="overflow-x-auto">
          <table className="w-full">
            <thead>
              <tr className="bg-gray-50 border-b">
                <th className="text-left py-3 px-4 font-medium text-gray-600 w-10">
                  <button onClick={toggleSelectAll} className="text-[#1a365d] hover:text-blue-600">
                    {selectedIds.size === instructions.length && instructions.length > 0 ? (
                      <CheckSquare className="w-5 h-5" />
                    ) : (
                      <Square className="w-5 h-5" />
                    )}
                  </button>
                </th>
                <th className="text-left py-3 px-4 font-medium text-gray-600">指令编号</th>
                <th className="text-left py-3 px-4 font-medium text-gray-600">投资组合</th>
                <th className="text-left py-3 px-4 font-medium text-gray-600">业务类型</th>
                <th className="text-left py-3 px-4 font-medium text-gray-600">业务阶段</th>
                <th className="text-left py-3 px-4 font-medium text-gray-600">金额/份额</th>
                <th className="text-left py-3 px-4 font-medium text-gray-600">资金方向</th>
                <th className="text-left py-3 px-4 font-medium text-gray-600">状态</th>
                <th className="text-left py-3 px-4 font-medium text-gray-600">提交人</th>
                <th className="text-left py-3 px-4 font-medium text-gray-600">时间</th>
                <th className="text-left py-3 px-4 font-medium text-gray-600">操作</th>
              </tr>
            </thead>
            <tbody>
              {instructions.length === 0 ? (
                <tr>
                  <td colSpan={11} className="py-8 text-center text-gray-500">
                    暂无指令数据
                  </td>
                </tr>
              ) : (
                instructions.map((instruction) => (
                  <tr key={instruction.id} className="border-b hover:bg-gray-50">
                    <td className="py-3 px-4">
                      <button onClick={() => toggleSelect(instruction.id)} className="text-[#1a365d] hover:text-blue-600">
                        {selectedIds.has(instruction.id) ? (
                          <CheckSquare className="w-5 h-5" />
                        ) : (
                          <Square className="w-5 h-5" />
                        )}
                      </button>
                    </td>
                    <td className="py-3 px-4">
                      <div className="flex items-center gap-2">
                        <FileText className="w-4 h-4 text-[#1a365d]" />
                        <span className="font-medium">{instruction.instruction_no}</span>
                      </div>
                    </td>
                    <td className="py-3 px-4 text-sm text-gray-700">
                      {getPortfolioName(instruction.portfolio_id)}
                    </td>
                    <td className="py-3 px-4 text-sm">
                      {instruction.business_type === 'fund_subscribe' && (
                        <span className="px-2 py-1 rounded bg-green-100 text-green-800 text-xs">
                          基金与资管计划投资申购
                        </span>
                      )}
                      {instruction.business_type === 'fund_redeem' && (
                        <span className="px-2 py-1 rounded bg-red-100 text-red-800 text-xs">
                          基金与资管计划投资赎回
                        </span>
                      )}
                      {instruction.business_type === 'insurance_subscribe' && (
                        <span className="px-2 py-1 rounded bg-blue-100 text-blue-800 text-xs">
                          保险产品申购
                        </span>
                      )}
                      {instruction.business_type === 'insurance_redeem' && (
                        <span className="px-2 py-1 rounded bg-purple-100 text-purple-800 text-xs">
                          保险产品赎回
                        </span>
                      )}
                    </td>
                    <td className="py-3 px-4 text-sm text-gray-600">
                      {instruction.business_stage === 'subscribe_confirm' && '申购确认'}
                      {instruction.business_stage === 'redeem_confirm' && '赎回确认'}
                      {!instruction.business_stage && '-'}
                    </td>
                    <td className="py-3 px-4">
                      <div className="text-sm space-y-1">
                        {/* 确认金额 */}
                        <div className="font-medium text-[#1a365d] flex items-center gap-1">
                          ¥ {formatAmount(instruction.confirm_amount || instruction.amount)}
                          {instruction.status === 'pending_review' && (
                            <button
                              onClick={() => startEditCell(instruction.id, 'confirm_amount', instruction.confirm_amount)}
                              className="ml-1 text-blue-500 hover:text-blue-700"
                              title="编辑金额"
                            >
                              <Edit3 className="w-3 h-3" />
                            </button>
                          )}
                          {(instruction.status === 'pending' || instruction.status === 'pending_submit') && (
                            <button
                              onClick={() => startEditCell(instruction.id, 'confirm_amount', instruction.confirm_amount)}
                              className="ml-1 text-blue-500 hover:text-blue-700"
                              title="编辑金额"
                            >
                              <Edit3 className="w-3 h-3" />
                            </button>
                          )}
                        </div>
                        {/* 确认份额 - 可编辑 */}
                        <div className="flex items-center gap-1">
                          {isEditing(instruction.id, 'confirm_shares') ? (
                            <div className="flex items-center gap-1">
                              <input
                                type="number"
                                value={editValue}
                                onChange={(e) => setEditValue(e.target.value)}
                                className="w-24 px-1 py-0.5 text-xs border border-blue-400 rounded"
                                autoFocus
                              />
                              <button
                                onClick={saveEditCell}
                                className="text-green-500 hover:text-green-700"
                                title="保存"
                              >
                                <CheckCircle className="w-4 h-4" />
                              </button>
                              <button
                                onClick={cancelEditCell}
                                className="text-gray-400 hover:text-gray-600"
                                title="取消"
                              >
                                <XCircle className="w-4 h-4" />
                              </button>
                            </div>
                          ) : (
                            <button
                              onClick={() => startEditCell(instruction.id, 'confirm_shares', instruction.confirm_shares)}
                              className="flex items-center gap-1 text-xs text-gray-500 hover:text-gray-700"
                              title="点击编辑份额"
                              disabled={instruction.status !== 'pending' && instruction.status !== 'pending_submit' && instruction.status !== 'pending_review'}
                            >
                              <span>份额: {instruction.confirm_shares ? instruction.confirm_shares.toLocaleString() : '-'}</span>
                              {(instruction.status === 'pending_review' || instruction.status === 'pending' || instruction.status === 'pending_submit') && <Edit3 className="w-3 h-3" />}
                            </button>
                          )}
                        </div>
                        {/* 手续费 - 可编辑 */}
                        <div className="flex items-center gap-1">
                          {isEditing(instruction.id, 'commission_fee') ? (
                            <div className="flex items-center gap-1">
                              <input
                                type="number"
                                value={editValue}
                                onChange={(e) => setEditValue(e.target.value)}
                                className="w-20 px-1 py-0.5 text-xs border border-blue-400 rounded"
                                autoFocus
                              />
                              <button
                                onClick={saveEditCell}
                                className="text-green-500 hover:text-green-700"
                                title="保存"
                              >
                                <CheckCircle className="w-4 h-4" />
                              </button>
                              <button
                                onClick={cancelEditCell}
                                className="text-gray-400 hover:text-gray-600"
                                title="取消"
                              >
                                <XCircle className="w-4 h-4" />
                              </button>
                            </div>
                          ) : (
                            <button
                              onClick={() => startEditCell(instruction.id, 'commission_fee', instruction.commission_fee)}
                              className="flex items-center gap-1 text-xs text-orange-500 hover:text-orange-700"
                              title="点击编辑手续费"
                              disabled={instruction.status !== 'pending' && instruction.status !== 'pending_submit' && instruction.status !== 'pending_review'}
                            >
                              <span>手续费: {instruction.commission_fee?.toLocaleString() || '0'}</span>
                              {(instruction.status === 'pending_review' || instruction.status === 'pending' || instruction.status === 'pending_submit') && <Edit3 className="w-3 h-3" />}
                            </button>
                          )}
                        </div>
                      </div>
                    </td>
                    <td className="py-3 px-4">
                      <span className={`px-2 py-1 rounded text-xs ${
                        instruction.direction === 'in' ? 'bg-gray-100 text-gray-700' : 'bg-orange-100 text-orange-700'
                      }`}>
                        {instruction.direction === 'in' ? '非出款' : '出款'}
                      </span>
                    </td>
                    <td className="py-3 px-4">
                      {editingStatusId === instruction.id ? (
                        <select
                          autoFocus
                          value={instruction.status}
                          onChange={(e) => handleStatusChange(instruction.id, e.target.value)}
                          onBlur={() => setEditingStatusId(null)}
                          className="text-xs border border-blue-400 rounded px-1 py-1 focus:outline-none focus:ring-1 focus:ring-blue-500"
                        >
                          <option value="pending">待认领</option>
                          <option value="pending_submit">待提交</option>
                          <option value="pending_review">待审核</option>
                          <option value="approved">已审核</option>
                          <option value="executed">已执行</option>
                          <option value="rejected">已拒绝</option>
                          <option value="cancelled">已撤销</option>
                        </select>
                      ) : (
                        <button
                          onClick={() => setEditingStatusId(instruction.id)}
                          className="inline-flex items-center px-2 py-1 rounded-full text-xs font-medium hover:ring-2 hover:ring-blue-300 transition-all cursor-pointer group"
                          title="点击修改状态"
                        >
                          <span className={`inline-flex items-center px-2 py-1 rounded-full text-xs font-medium ${instructionService.getStatusColor(instruction.status)}`}>
                            {instruction.status === 'pending' && <Clock className="w-3 h-3 mr-1" />}
                            {instruction.status === 'pending_submit' && <Clock className="w-3 h-3 mr-1" />}
                            {instruction.status === 'pending_review' && <Clock className="w-3 h-3 mr-1" />}
                            {instruction.status === 'approved' && <CheckCircle className="w-3 h-3 mr-1" />}
                            {instruction.status === 'executed' && <CheckCircle className="w-3 h-3 mr-1" />}
                            {instruction.status === 'rejected' && <XCircle className="w-3 h-3 mr-1" />}
                            {instruction.status === 'cancelled' && <XCircle className="w-3 h-3 mr-1" />}
                            {instructionService.getStatusName(instruction.status)}
                          </span>
                          <Edit3 className="w-3 h-3 ml-1 text-gray-400 opacity-0 group-hover:opacity-100" />
                        </button>
                      )}
                    </td>
                    <td className="py-3 px-4 text-gray-600">{instruction.submitter}</td>
                    <td className="py-3 px-4 text-gray-500 text-sm">
                      {editingTimeId === instruction.id ? (
                        <div className="flex items-center gap-1">
                          <input
                            type="datetime-local"
                            autoFocus
                            value={editTimeValue}
                            onChange={(e) => setEditTimeValue(e.target.value)}
                            onKeyDown={(e) => { if (e.key === 'Enter') saveEditTime(); if (e.key === 'Escape') setEditingTimeId(null); }}
                            className="text-xs border border-blue-400 rounded px-1 py-0.5 focus:outline-none focus:ring-1 focus:ring-blue-500"
                          />
                          <button onClick={saveEditTime} className="text-green-600 hover:bg-green-50 rounded p-0.5" title="保存">
                            <CheckCircle className="w-4 h-4" />
                          </button>
                          <button onClick={() => setEditingTimeId(null)} className="text-red-500 hover:bg-red-50 rounded p-0.5" title="取消">
                            <XCircle className="w-4 h-4" />
                          </button>
                        </div>
                      ) : (
                        <button
                          onClick={() => startEditTime(instruction.id, instruction.created_at)}
                          className="group inline-flex items-center hover:text-blue-600"
                          title="点击修改提交时间"
                        >
                          {formatDate(instruction.created_at)}
                          <Edit3 className="w-3 h-3 ml-1 text-gray-400 opacity-0 group-hover:opacity-100" />
                        </button>
                      )}
                    </td>
                    <td className="py-3 px-4">
                      <div className="flex items-center gap-1">
                        <button
                          onClick={() => { setSelectedInstruction(instruction); setShowDetail(true); }}
                          className="p-1.5 text-blue-600 hover:bg-blue-50 rounded transition-colors"
                          title="查看详情"
                        >
                          <Eye className="w-4 h-4" />
                        </button>
                        
                        {/* 待认领状态 */}
                        {instruction.status === 'pending' && (
                          <>
                            <button
                              onClick={() => handleClaim(instruction.id)}
                              className="p-1.5 text-green-600 hover:bg-green-50 rounded transition-colors"
                              title="认领"
                            >
                              <UserCheck className="w-4 h-4" />
                            </button>
                            <button
                              onClick={() => handleAutoComplete(instruction.id)}
                              className="p-1.5 text-purple-600 hover:bg-purple-50 rounded transition-colors"
                              title="一键完成"
                            >
                              <Zap className="w-4 h-4" />
                            </button>
                          </>
                        )}
                        
                        {/* 待提交状态 */}
                        {instruction.status === 'pending_submit' && (
                          <>
                            <button
                              onClick={() => openFillForm(instruction)}
                              className="p-1.5 text-blue-600 hover:bg-blue-50 rounded transition-colors"
                              title="补充信息"
                            >
                              <Edit3 className="w-4 h-4" />
                            </button>
                            <button
                              onClick={() => handleSubmit(instruction.id)}
                              className="p-1.5 text-orange-600 hover:bg-orange-50 rounded transition-colors"
                              title="提交"
                            >
                              <ArrowRight className="w-4 h-4" />
                            </button>
                          </>
                        )}
                        
                        {/* 待审核状态 */}
                        {instruction.status === 'pending_review' && (
                          <>
                            <button
                              onClick={() => openFillForm(instruction)}
                              className="p-1.5 text-blue-600 hover:bg-blue-50 rounded transition-colors"
                              title="填写数据"
                            >
                              <Edit3 className="w-4 h-4" />
                            </button>
                            <button
                              onClick={() => handleApprove(instruction.id)}
                              className="p-1.5 text-green-600 hover:bg-green-50 rounded transition-colors"
                              title="审核通过"
                            >
                              <CheckCircle className="w-4 h-4" />
                            </button>
                            <button
                              onClick={() => handleReject(instruction.id)}
                              className="p-1.5 text-red-600 hover:bg-red-50 rounded transition-colors"
                              title="拒绝"
                            >
                              <XCircle className="w-4 h-4" />
                            </button>
                          </>
                        )}
                        
                        {/* 已审核状态 */}
                        {instruction.status === 'approved' && (
                          <button
                            onClick={() => handleExecute(instruction.id)}
                            className="p-1.5 text-green-600 hover:bg-green-50 rounded transition-colors"
                            title="执行"
                          >
                            <ArrowRight className="w-4 h-4" />
                          </button>
                        )}
                        
                        {/* 可撤销状态 */}
                        {(instruction.status === 'pending' || instruction.status === 'pending_submit' || instruction.status === 'pending_review' || instruction.status === 'approved') && (
                          <button
                            onClick={() => handleCancel(instruction.id)}
                            className="p-1.5 text-gray-600 hover:bg-gray-100 rounded transition-colors"
                            title="撤销"
                          >
                            <XCircle className="w-4 h-4" />
                          </button>
                        )}
                      </div>
                    </td>
                  </tr>
                ))
              )}
            </tbody>
          </table>
        </div>
      </div>

      {/* 新增表单 */}
      {showForm && (
        <InstructionForm
          onClose={() => setShowForm(false)}
          onSuccess={() => { setShowForm(false); fetchInstructions(); }}
        />
      )}

      {/* 填写数据表单 */}
      {showFillForm && selectedInstruction && (
        <div className="fixed inset-0 bg-black/50 flex items-center justify-center z-50">
          <div className="bg-white rounded-xl shadow-xl w-full max-w-lg mx-4">
            <div className="flex items-center justify-between p-6 border-b sticky top-0 bg-white">
              <h2 className="text-xl font-bold">填写指令数据</h2>
              <button
                onClick={() => setShowFillForm(false)}
                className="text-gray-500 hover:text-gray-700 text-2xl"
              >
                ×
              </button>
            </div>
            <div className="p-6 space-y-4">
              <div className="bg-blue-50 p-3 rounded-lg">
                <div className="text-sm text-gray-600">指令编号</div>
                <div className="font-medium">{selectedInstruction.instruction_no}</div>
              </div>
              
              <div className="grid grid-cols-2 gap-4">
                <div>
                  <label className="block text-sm font-medium text-gray-700 mb-1">确认份额</label>
                  <input
                    type="number"
                    value={fillData.confirm_shares}
                    onChange={(e) => setFillData({ ...fillData, confirm_shares: e.target.value })}
                    className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-blue-500"
                    placeholder="请输入确认份额"
                  />
                </div>
                <div>
                  <label className="block text-sm font-medium text-gray-700 mb-1">确认金额</label>
                  <input
                    type="number"
                    value={fillData.confirm_amount}
                    onChange={(e) => setFillData({ ...fillData, confirm_amount: e.target.value })}
                    className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-blue-500"
                    placeholder="请输入确认金额"
                  />
                </div>
                <div>
                  <label className="block text-sm font-medium text-gray-700 mb-1">手续费</label>
                  <input
                    type="number"
                    value={fillData.commission_fee}
                    onChange={(e) => setFillData({ ...fillData, commission_fee: e.target.value })}
                    className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-blue-500"
                    placeholder="请输入手续费"
                  />
                </div>
                <div>
                  <label className="block text-sm font-medium text-gray-700 mb-1">证券结算日</label>
                  <input
                    type="date"
                    value={fillData.security_date}
                    onChange={(e) => setFillData({ ...fillData, security_date: e.target.value })}
                    className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-blue-500"
                  />
                </div>
                <div className="col-span-2">
                  <label className="block text-sm font-medium text-gray-700 mb-1">基金账号</label>
                  <input
                    type="text"
                    value={fillData.security_account}
                    onChange={(e) => setFillData({ ...fillData, security_account: e.target.value })}
                    className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-blue-500"
                    placeholder="请输入基金账号"
                  />
                </div>
              </div>
              
              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">备注</label>
                <textarea
                  value={fillData.remarks}
                  onChange={(e) => setFillData({ ...fillData, remarks: e.target.value })}
                  className="w-full px-3 py-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-blue-500"
                  rows={3}
                  placeholder="可选填写备注信息"
                />
              </div>
            </div>
            <div className="flex gap-3 p-6 border-t">
              <button
                onClick={() => setShowFillForm(false)}
                className="flex-1 px-4 py-2 border border-gray-300 rounded-lg hover:bg-gray-50 transition-colors"
              >
                取消
              </button>
              <button
                onClick={handleFillData}
                className="flex-1 px-4 py-2 bg-[#1a365d] text-white rounded-lg hover:bg-[#2b6cb0] transition-colors"
              >
                确认填写
              </button>
            </div>
          </div>
        </div>
      )}

      {/* 详情弹窗 */}
      {showDetail && selectedInstruction && (
        <div className="fixed inset-0 bg-black/50 flex items-center justify-center z-50">
          <div className="bg-white rounded-xl shadow-xl w-full max-w-3xl mx-4 max-h-[90vh] overflow-y-auto">
            <div className="flex items-center justify-between p-6 border-b sticky top-0 bg-white">
              <h2 className="text-xl font-bold">指令详情</h2>
              <button
                onClick={() => setShowDetail(false)}
                className="text-gray-500 hover:text-gray-700 text-2xl"
              >
                ×
              </button>
            </div>
            <div className="p-6">
              {/* 基本信息 */}
              <div className="mb-6">
                <h3 className="text-lg font-semibold mb-3 text-[#1a365d] border-b pb-2">基本信息</h3>
                <div className="grid grid-cols-2 md:grid-cols-4 gap-4">
                  <div>
                    <label className="text-sm text-gray-500">指令编号</label>
                    <div className="font-medium">{selectedInstruction.instruction_no}</div>
                  </div>
                  <div>
                    <label className="text-sm text-gray-500">投资组合</label>
                    <div className="font-medium">{getPortfolioName(selectedInstruction.portfolio_id)}</div>
                  </div>
                  <div>
                    <label className="text-sm text-gray-500">业务类型</label>
                    <div className="font-medium">{instructionService.getBusinessTypeName(selectedInstruction.business_type)}</div>
                  </div>
                  <div>
                    <label className="text-sm text-gray-500">业务阶段</label>
                    <div className="font-medium">
                      {selectedInstruction.business_stage ? instructionService.getBusinessStageName(selectedInstruction.business_stage) : '-'}
                    </div>
                  </div>
                  <div>
                    <label className="text-sm text-gray-500">资金方向</label>
                    <div className="font-medium">{instructionService.getDirectionName(selectedInstruction.direction)}</div>
                  </div>
                </div>
              </div>

              {/* 业务信息 */}
              <div className="mb-6">
                <h3 className="text-lg font-semibold mb-3 text-[#1a365d] border-b pb-2">业务信息</h3>
                <div className="grid grid-cols-2 md:grid-cols-4 gap-4">
                  <div>
                    <label className="text-sm text-gray-500">投资名称</label>
                    <div className="font-medium">{selectedInstruction.security_name || '-'}</div>
                  </div>
                  <div>
                    <label className="text-sm text-gray-500">证券代码</label>
                    <div className="font-medium">{selectedInstruction.security_code || '-'}</div>
                  </div>
                  <div>
                    <label className="text-sm text-gray-500">手续费</label>
                    <div className="font-medium text-orange-600">
                      {selectedInstruction.commission_fee?.toLocaleString() || '0.00'}
                    </div>
                  </div>
                  <div>
                    <label className="text-sm text-gray-500">确认份额</label>
                    <div className="font-medium">{selectedInstruction.confirm_shares?.toLocaleString() || '-'}</div>
                  </div>
                  <div>
                    <label className="text-sm text-gray-500">确认金额</label>
                    <div className="font-medium text-[#1a365d]">
                      ¥ {selectedInstruction.confirm_amount?.toLocaleString() || selectedInstruction.amount?.toLocaleString() || '0.00'}
                    </div>
                  </div>
                  <div>
                    <label className="text-sm text-gray-500">证券结算日</label>
                    <div className="font-medium">{selectedInstruction.security_date || '-'}</div>
                  </div>
                </div>
              </div>

              {/* 结算信息 */}
              <div className="mb-6">
                <h3 className="text-lg font-semibold mb-3 text-[#1a365d] border-b pb-2">结算信息</h3>
                <div className="grid grid-cols-2 md:grid-cols-4 gap-4">
                  <div>
                    <label className="text-sm text-gray-500">基金/证券账号</label>
                    <div className="font-medium">{selectedInstruction.security_account || '-'}</div>
                  </div>
                  <div>
                    <label className="text-sm text-gray-500">银行账号</label>
                    <div className="font-medium">{selectedInstruction.account_no || '-'}</div>
                  </div>
                  <div>
                    <label className="text-sm text-gray-500">户名</label>
                    <div className="font-medium">{selectedInstruction.account_name || '-'}</div>
                  </div>
                  <div>
                    <label className="text-sm text-gray-500">开户行</label>
                    <div className="font-medium">{selectedInstruction.bank_name || '-'}</div>
                  </div>
                </div>
              </div>

              {/* 状态和流程 */}
              <div className="mb-6">
                <h3 className="text-lg font-semibold mb-3 text-[#1a365d] border-b pb-2">流程状态</h3>
                <div className="grid grid-cols-2 md:grid-cols-4 gap-4">
                  <div>
                    <label className="text-sm text-gray-500">当前状态</label>
                    <div>
                      <span className={`inline-flex items-center px-2 py-1 rounded-full text-xs font-medium ${instructionService.getStatusColor(selectedInstruction.status)}`}>
                        {instructionService.getStatusName(selectedInstruction.status)}
                      </span>
                    </div>
                  </div>
                  <div>
                    <label className="text-sm text-gray-500">提交人</label>
                    <div className="font-medium">{selectedInstruction.submitter}</div>
                  </div>
                  <div>
                    <label className="text-sm text-gray-500">审核人</label>
                    <div className="font-medium">{selectedInstruction.reviewer || '-'}</div>
                  </div>
                  <div>
                    <label className="text-sm text-gray-500">执行时间</label>
                    <div className="font-medium">
                      {selectedInstruction.execute_time ? formatDate(selectedInstruction.execute_time) : '-'}
                    </div>
                  </div>
                </div>
              </div>

              {/* 附件 */}
              <div className="mb-6">
                <h3 className="text-lg font-semibold mb-3 text-[#1a365d] border-b pb-2">附件</h3>
                {(() => {
                  const att = parseAttachment(selectedInstruction.attachment);
                  return (
                    <div className="space-y-3">
                      {att ? (
                        <div className="flex items-center justify-between p-3 bg-gray-50 rounded-lg">
                          <div className="flex items-center gap-2 min-w-0">
                            <Paperclip className="w-4 h-4 text-gray-500 flex-shrink-0" />
                            <span className="text-sm font-medium truncate">{att.filename}</span>
                          </div>
                          <a
                            href={instructionService.getAttachmentUrl(selectedInstruction.id)}
                            download
                            className="flex items-center gap-1 px-3 py-1 text-sm text-[#1a365d] border border-[#1a365d] rounded-lg hover:bg-blue-50 transition-colors flex-shrink-0"
                          >
                            <Download className="w-4 h-4" />
                            下载
                          </a>
                        </div>
                      ) : (
                        <p className="text-sm text-gray-400">暂无附件</p>
                      )}
                      {/* 上传/替换附件 */}
                      <label className="flex items-center justify-center gap-2 px-4 py-2 border border-dashed border-gray-300 rounded-lg cursor-pointer hover:bg-gray-50 transition-colors text-sm text-gray-600">
                        {uploadingAttachment ? (
                          <>
                            <Loader2 className="w-4 h-4 animate-spin" />
                            上传中...
                          </>
                        ) : (
                          <>
                            <Upload className="w-4 h-4" />
                            {att ? '替换附件' : '上传附件'}
                          </>
                        )}
                        <input
                          type="file"
                          className="hidden"
                          accept=".pdf,.png,.jpg,.jpeg,.xlsx,.xls,.doc,.docx,.zip"
                          disabled={uploadingAttachment}
                          onChange={(e) => {
                            const file = e.target.files?.[0];
                            if (file) handleUploadAttachment(selectedInstruction.id, file);
                            e.target.value = '';
                          }}
                        />
                      </label>
                    </div>
                  );
                })()}
              </div>

              {/* 备注 */}
              {selectedInstruction.remarks && (
                <div className="mb-6">
                  <h3 className="text-lg font-semibold mb-3 text-[#1a365d] border-b pb-2">备注</h3>
                  <div className="p-3 bg-gray-50 rounded-lg">
                    {selectedInstruction.remarks}
                  </div>
                </div>
              )}
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
