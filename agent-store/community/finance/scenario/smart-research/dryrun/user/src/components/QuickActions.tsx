import { Button, Tooltip } from 'antd';
import { ThunderboltOutlined } from '@ant-design/icons';
import type { QuickActionData, QuickActionGroup } from '../types';
import { useOptimizationCenterStore } from '../store/optimizationCenterStore';

/**
 * 动线快捷操作按钮行（qa-rating-quick-actions-spec §2/§3）——挂在最新 assistant 气泡下方。
 *
 * 交互形态=「按钮即消息」（用户拍板）：
 *   - send：点击即发送预定义话术（与手打等价，走既有 SSE 通道，无任何免确认新执行路径）；
 *   - draft：点击把话术填入输入框（如"确认 F-xxx，4.8 改成 "），用户补值后手动发送；
 *   - disabled：置灰不可点，Tooltip 说明原因（如 advisory 项真修复点在工单数据）；
 *   - panel：点击开前端只读面板（T7.2 优化中心入口，mode 字面量与后端 QuickAction.panel
 *     互锁跨端契约），不发对话轮、不置 quickActionClick.pending、不清按钮组。
 *
 * 生命周期（参考示例对话框架的 suggested actions 模式：按钮选中即消失，防点旧按钮）：
 *   - 点击 send → 消息发出 → MainView.sendConversation 清除本会话全部未消费按钮组；
 *   - draft 不清除（用户还在补值），用户发出任何消息时统一清除。
 */

/** 动线按钮点击标记（⚡操作气泡用）：点击 send 按钮置位，MainView 追加用户消息时消费。
 *  模块级单标志是安全的：点击→onSend→sendConversation 首个 appendMessage 前无 await，同步消费。 */
const quickActionClick = { pending: false };

/** 读取并复位点击标记（MainView 专用）；true=该消息由动线按钮发出。 */
export function consumeQuickActionClick(): boolean {
  const v = quickActionClick.pending;
  quickActionClick.pending = false;
  return v;
}

interface QuickActionsRowProps {
  group: QuickActionGroup;
  /** 发送预定义话术（即 ChatContainer 的 onSend → sendConversation） */
  onSend: (text: string) => void;
  /** 把预填话术写入输入框（ChatContainer 内部 input state） */
  onDraft: (text: string) => void;
}

/** 锚点 → 分组标签（与后端 QuickActionBuilder/OrchestratorController 的锚点集对齐；未知锚点不显示标签）。
 *  ⚠ 跨栈契约：后端能下发的锚点全集 = qa_result / optimize_list / optimize_done / rating_result /
 *  rewrite_plan / rewrite_done / report_done（七锚）+ optimization_center（并列组，无前缀标签——
 *  按钮 label 自带「🧾 优化中心」）。**每个状态都要能进气泡**：新增锚点必须同步本表，
 *  否则整组渲染无前缀（rewrite_done 曾漏，2026-10-15 补齐）。双向锁见 tests/quickActionFilter.test.ts
 *  「锚点标签全集锁」。 */
export const ANCHOR_LABELS: Record<string, string> = {
  qa_result: '质检：',
  optimize_list: '优化清单：',
  optimize_done: '优化完成：',
  rating_result: '评分：',
  rewrite_plan: '重写计划：',
  rewrite_done: '重写完成：',
  report_done: '报告：',
  // optimization_center 组不设前缀标签：按钮 label 自带「🧾 优化中心」（未知锚点不显标签的回退天然适用）
};

/** 气泡下按钮视觉对齐接下来行 chip（spec《气泡体验增强》V1-A）：圆角 + 12px 字号。
 *  保留 antd 的 disabled/Tooltip 原生语义，仅统一形态。 */
const btnStyle: React.CSSProperties = { fontSize: 12 };

export default function QuickActionsRow({ group, onSend, onDraft }: QuickActionsRowProps) {
  if (!group.actions || group.actions.length === 0) return null;
  return (
    <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, margin: '-8px 0 16px 0', alignItems: 'center' }}>
      {/* 锚点分组标签：清单类动线一次下发多个按钮（逐 finding 确认/忽略），加来源标签避免"一排杂乱按钮"观感 */}
      {ANCHOR_LABELS[group.anchor] && (
        <span style={{ fontSize: 12, color: 'var(--sem-text-secondary)', flexShrink: 0 }}>{ANCHOR_LABELS[group.anchor]}</span>
      )}
      {group.actions.map((a: QuickActionData) => {
        if (a.mode === 'disabled') {
          return (
            <Tooltip key={a.id} title={a.reason || '暂不可用'}>
              <Button size="small" shape="round" style={btnStyle} disabled>{a.label}</Button>
            </Tooltip>
          );
        }
        if (a.mode === 'draft') {
          return (
            <Tooltip key={a.id} title={`填入输入框：${a.message}…（补全修正值后发送）`}>
              <Button size="small" shape="round" style={btnStyle} type="primary" ghost onClick={() => onDraft(a.message)}>{a.label}</Button>
            </Tooltip>
          );
        }
        if (a.mode === 'panel') {
          // 开优化中心面板（查看 + 批执行）：本按钮自身不发消息（message 后端恒空串）、
          // 不置 pending、不清按钮组；面板内的批执行经 MainView 注册的会话发送通道
          // （同用户手敲路径、不新增免确认执行）。
          return (
            <Tooltip key={a.id} title="打开优化中心面板（查看 + 批执行；批执行经会话发送路径确认）">
              <Button
                size="small"
                shape="round"
                style={btnStyle}
                type={a.kind === 'primary' ? 'primary' : 'default'}
                onClick={() => useOptimizationCenterStore.getState().openPanel(group.agentId ?? null)}
              >
                {a.label}
              </Button>
            </Tooltip>
          );
        }
        // send：按钮=消息（点击即发送预定义话术，审计上与用户手打完全等价）
        return (
          <Button
            key={a.id}
            size="small"
            shape="round"
            style={btnStyle}
            type={a.kind === 'primary' ? 'primary' : 'default'}
            onClick={() => { quickActionClick.pending = true; onSend(a.message); }}
          >
            {a.label}
          </Button>
        );
      })}
    </div>
  );
}
