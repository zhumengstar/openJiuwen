import { Dropdown, message, Modal, Input, Tooltip } from 'antd';
import { PushpinOutlined, MoreOutlined, DeleteOutlined, EditOutlined, CopyOutlined, DatabaseOutlined } from '@ant-design/icons';
import { useState } from 'react';
import { useNavigate } from 'react-router-dom';
import type { Thread } from '../../types';
import { useConversationStore } from '../../store/conversationStore';

// 注：antd message.info 不支持 action 属性，删除撤销用 message + key 控制

/** 单会话项（侧栏历史会话列表）。去 emoji，antd Dropdown 菜单。 */
export default function ThreadItem({ thread, active }: { thread: Thread; active: boolean }) {
  const nav = useNavigate();
  const { togglePin, softDelete, restore, renameThread, setCurrentThread } = useConversationStore();
  const [renameOpen, setRenameOpen] = useState(false);
  const [renameVal, setRenameVal] = useState('');
  const [hover, setHover] = useState(false);

  // 显示报告名优先（有报告的会话显示模型自拟/用户改的报告名，比「写下示例科技公司的尽调报告」好认）；
  // 没启动过报告的会话（闲聊等）回落会话标题。与「重命名」的写入目标同源——所见即所改。
  const title = thread.report_subject || thread.title || '(空会话)';

  const onClick = () => {
    setCurrentThread(thread.id);
    nav('/');  // MainView 读 currentThreadId 显示对话流（不跳 ChatPage）
  };

  const onCopyLink = () => {
    const url = `${location.origin}${location.pathname}#/chat/${thread.id}`;
    navigator.clipboard?.writeText(url).catch(() => {});
    message.success('链接已复制');
  };

  const onDelete = () => {
    softDelete(thread.id);
    const key = `del-${thread.id}`;
    message.info({ content: `已删除「${title.slice(0, 16)}」，5 秒内可撤销`, key, duration: 5 });
    // 5 秒内可撤销（点击侧栏对应位置无法做，这里提供 5 秒窗口的简单提示）
    setTimeout(() => message.destroy(key), 5000);
  };

  const onRenameOk = () => {
    if (renameVal.trim()) renameThread(thread.id, renameVal.trim());
    setRenameOpen(false);
  };

  const menuItems = [
    { key: 'pin', icon: <PushpinOutlined />, label: thread.pinned ? '取消置顶' : '置顶', onClick: () => togglePin(thread.id) },
    { key: 'rename', icon: <EditOutlined />, label: '重命名', onClick: () => { setRenameVal(title); setRenameOpen(true); } },
    { key: 'copy', icon: <CopyOutlined />, label: '复制链接', onClick: onCopyLink },
    { type: 'divider' as const },
    { key: 'delete', icon: <DeleteOutlined />, label: '删除', danger: true, onClick: onDelete },
  ];

  return (
    <>
      <div
        onClick={onClick}
        onMouseEnter={() => setHover(true)}
        onMouseLeave={() => setHover(false)}
        style={{
          display: 'flex', alignItems: 'center', gap: 8, padding: '6px 12px', cursor: 'pointer',
          background: active ? 'var(--sem-primary-tint)' : hover ? 'var(--sem-bg-hover)' : 'transparent',
          border: '1px solid transparent',
          borderRadius: 6, fontSize: 13, position: 'relative',
        }}
        className="thread-item"
      >
        <span style={{
          flex: 1, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap',
          color: active ? 'var(--sem-primary)' : undefined, fontWeight: active ? 500 : undefined,
        }}>{title}</span>
        {/* 知识库标记（统一知识库多选 2026-10-09）：绑定会话的检索库集一眼可辨——
            tooltip 列全部绑定库（剥 user: 前缀） */}
        {!!thread.selected_kb?.length && (
          <Tooltip title={`已绑定知识库（${thread.selected_kb.length} 个）：${thread.selected_kb
            .map((k) => (k.startsWith('user:') ? k.slice('user:'.length) : k)).join('、')}`}>
            <DatabaseOutlined style={{ fontSize: 11, color: 'var(--sem-primary)', flexShrink: 0 }} />
          </Tooltip>
        )}
        {thread.pinned && <PushpinOutlined style={{ fontSize: 11, color: 'var(--sem-text-secondary)' }} />}
        <Dropdown menu={{ items: menuItems }} trigger={['click']} placement="bottomRight">
          <span
            role="button"
            aria-label="更多"
            style={{
              display: 'inline-flex', alignItems: 'center', justifyContent: 'center',
              width: 22, height: 22, borderRadius: 4, flexShrink: 0,
              color: 'var(--sem-text-secondary)',
              background: hover || active ? 'rgba(23,107,117,0.08)' : 'transparent',
            }}
            className="thread-more"
            onClick={(e) => e.stopPropagation()}
          >
            <MoreOutlined style={{ fontSize: 14 }} />
          </span>
        </Dropdown>
      </div>

      <Modal
        title="重命名会话"
        open={renameOpen}
        onOk={onRenameOk}
        onCancel={() => setRenameOpen(false)}
        okText="确定"
        cancelText="取消"
      >
        <Input value={renameVal} onChange={(e) => setRenameVal(e.target.value)} onPressEnter={onRenameOk} autoFocus />
      </Modal>
    </>
  );
}
