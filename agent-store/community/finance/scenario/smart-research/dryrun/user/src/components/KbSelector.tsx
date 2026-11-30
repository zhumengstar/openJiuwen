import { useState } from 'react';
import { Select, Tag, Tooltip, Button, Divider, Modal, Input, message, Drawer, Spin, Empty } from 'antd';
import { LockOutlined, PlusOutlined, FileTextOutlined } from '@ant-design/icons';
import type { KbCandidates, KbDoc } from '../services/userKb';
import { fetchKbCandidates, createUserKb, fetchUserKbs, fetchKbDocs } from '../services/userKb';

/**
 * 知识库选择器（统一知识库多选 2026-10-09）——对话页输入栏内联，不弹窗。
 *
 * 两态：
 *   - 未绑定：多选下拉（mode="multiple"）——统一知识库列表（不分组：私有在前、平台在后，
 *     按需勾选可多选、可跨私有/平台混选）+「新建知识库」即建即选（下拉菜单底部按钮）。
 *     不勾任何库=仅智能体自带知识（后端拍板语义）。选择随首条携带它的消息绑定会话
 *     （fill-if-empty，闲聊几轮后补发也能绑上）。
 *   - 已绑定（thread.selected_kb 非空）：🔒 只读 Tag 集——同篇报告前后章必须检索同一组库，
 *     换库组合=新开对话（D2 禁换）。>2 个折叠为「+N」。私有库 Tag 可点开文档抽屉
 *     （📎 补传的资料可见）。
 *
 * 仅 def 勾选了知识库（rag）能力的智能体显示本选择器（MainView 按 outline.kbEnabled 门控）。
 * 候选懒加载：首次展开下拉才拉 /candidates（未打开选择器前零请求）。
 */
interface KbSelectorProps {
  /** 会话已绑定的 KB 路由名集（thread.selected_kb）；非空=锁定态 */
  boundKbs: string[];
  /** 待选集（未绑定时的当前选择；[]=不绑定=仅智能体自带库） */
  pendingKbs: string[];
  onPendingChange: (v: string[]) => void;
  disabled?: boolean;
}

/** KB 路由名 → 显示名（剥 "user:" 前缀） */
export function kbDisplayName(routingName: string): string {
  return routingName.startsWith('user:') ? routingName.slice('user:'.length) : routingName;
}

export default function KbSelector({ boundKbs, pendingKbs, onPendingChange, disabled }: KbSelectorProps) {
  const [cands, setCands] = useState<KbCandidates | null>(null);
  const [loading, setLoading] = useState(false);
  // 新建知识库（即建即选）
  const [createOpen, setCreateOpen] = useState(false);
  const [createName, setCreateName] = useState('');
  const [creating, setCreating] = useState(false);
  // 文档抽屉（绑定私有库 Tag 点开）
  const [drawerKb, setDrawerKb] = useState<string | null>(null);
  const [docs, setDocs] = useState<KbDoc[] | null>(null);
  const [docsLoading, setDocsLoading] = useState(false);
  const [docsError, setDocsError] = useState<string | null>(null);

  const loadCandidates = async () => {
    setLoading(true);
    const c = await fetchKbCandidates();
    setCands(c);
    setLoading(false);
  };

  const handleCreate = async () => {
    const name = createName.trim();
    if (!name) { message.warning('请输入知识库名称'); return; }
    setCreating(true);
    const kb = await createUserKb(name, '');
    setCreating(false);
    if (!kb) {
      message.error('创建失败：可能与已有知识库重名，或平台未配置默认接入连接');
      return;
    }
    setCreateOpen(false);
    setCreateName('');
    await loadCandidates();  // 刷新候选让新库入列
    onPendingChange([...pendingKbs, 'user:' + name]);  // 即建即选（并入已选集）
    message.success(`知识库「${name}」已创建并勾选，发送消息后绑定本会话`);
  };

  const openDocs = async (routingName: string) => {
    if (!routingName.startsWith('user:')) return;
    setDrawerKb(routingName);
    setDocsLoading(true);
    setDocsError(null);
    setDocs(null);
    // 绑定值是路由名（user:库名），文档端点要库 id → 按名反查
    const name = kbDisplayName(routingName);
    const kbs = await fetchUserKbs();
    const kb = kbs.find((k) => k.name === name);
    if (!kb) {
      setDocsLoading(false);
      setDocsError(`未找到知识库「${name}」（可能已被删除）`);
      return;
    }
    setDocs(await fetchKbDocs(kb.id));
    setDocsLoading(false);
  };

  // ── 锁定态：🔒 只读 Tag 集（D2 绑定后禁换，换库组合=新开对话；>2 折叠 +N） ──
  if (boundKbs.length > 0) {
    const shown = boundKbs.slice(0, 2);
    const rest = boundKbs.slice(2);
    return (
      <>
        <Tooltip title={`已绑定知识库（${boundKbs.length} 个）：${boundKbs.map(kbDisplayName).join('、')}。本会话检索=智能体自带库+绑定库；换库请新开对话。私有库点击查看库内文档`}>
          <span style={{ display: 'inline-flex', gap: 4, alignItems: 'center' }}>
            {shown.map((kb) => (
              <Tag
                key={kb}
                color="geekblue"
                icon={<LockOutlined />}
                style={{ marginInlineEnd: 0, cursor: kb.startsWith('user:') ? 'pointer' : 'default', userSelect: 'none' }}
                onClick={kb.startsWith('user:') ? () => void openDocs(kb) : undefined}
              >
                {kbDisplayName(kb)}
              </Tag>
            ))}
            {rest.length > 0 && (
              <Tag color="geekblue" icon={<LockOutlined />} style={{ marginInlineEnd: 0, userSelect: 'none' }}>
                +{rest.length}
              </Tag>
            )}
          </span>
        </Tooltip>
        <Drawer
          title={`知识库「${drawerKb ? kbDisplayName(drawerKb) : ''}」文档`}
          open={!!drawerKb}
          onClose={() => setDrawerKb(null)}
          width={420}
        >
          {docsLoading ? (
            <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'center', gap: 8, padding: 40, color: 'var(--sem-text-secondary)' }}>
              <Spin /> 加载中…
            </div>
          ) : docsError ? (
            <div style={{ color: 'var(--sem-text-secondary)', fontSize: 13 }}>{docsError}</div>
          ) : !docs || docs.length === 0 ? (
            <Empty description="暂无文档" image={Empty.PRESENTED_IMAGE_SIMPLE} />
          ) : (
            <>
              <div style={{ color: 'var(--sem-text-secondary)', fontSize: 12, marginBottom: 12 }}>
                📎 在对话栏补传的资料直接入此库，下一章写作生效
              </div>
              {docs.map((d) => (
                <div key={d.docId} style={{
                  display: 'flex', alignItems: 'center', gap: 8, padding: '8px 4px',
                  borderBottom: '1px solid var(--sem-divider)', fontSize: 13,
                }}>
                  <FileTextOutlined style={{ color: 'var(--sem-primary)', flexShrink: 0 }} />
                  <span style={{ flex: 1, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{d.name}</span>
                  <span style={{ color: 'var(--sem-text-tertiary)', fontSize: 12, flexShrink: 0 }}>{d.chunkCount || 0} 块</span>
                </div>
              ))}
            </>
          )}
        </Drawer>
      </>
    );
  }

  // ── 未绑定：多选下拉（统一知识库列表不分组：私有在前平台在后；不勾=仅智能体自带库；新建即建即选） ──
  return (
    <>
      <Tooltip title="选择本会话检索的知识库（可多选，可混选你的库与平台库）：不勾=仅智能体自带知识；随首条消息绑定后🔒不可换，换库请新开对话">
        <Select
          mode="multiple"
          size="small"
          variant="borderless"
          style={{ minWidth: 130, maxWidth: 260 }}
          placeholder="知识库"
          value={pendingKbs}
          disabled={disabled}
          loading={loading}
          maxTagCount="responsive"
          popupMatchSelectWidth={false}
          onOpenChange={(open) => { if (open && !cands && !loading) void loadCandidates(); }}
          onChange={(v: string[]) => onPendingChange(v)}
          options={[
            ...(cands ? cands.private.map((c) => ({
              label: `${c.name}（${c.docCount}篇）`,
              value: c.routingName,
            })) : []),
            ...(cands ? cands.platform.map((c) => ({
              label: `${c.name}（${c.docCount}篇）`,
              value: c.routingName,
            })) : []),
          ]}
          dropdownRender={(menu) => (
            <>
              {menu}
              <Divider style={{ margin: '4px 0' }} />
              <Button
                block type="text" size="small" icon={<PlusOutlined />}
                onClick={() => setCreateOpen(true)}
                style={{ justifyContent: 'flex-start', paddingLeft: 12 }}
              >
                新建知识库
              </Button>
            </>
          )}
        />
      </Tooltip>
      <Modal
        title="新建知识库"
        open={createOpen}
        onOk={handleCreate}
        onCancel={() => setCreateOpen(false)}
        okText="创建并勾选"
        cancelText="取消"
        confirmLoading={creating}
        destroyOnClose
      >
        <div style={{ color: 'var(--sem-text-secondary)', fontSize: 13, marginBottom: 12 }}>
          存放报告资料（PDF 等）。创建后自动挂平台默认接入连接并勾选，发送消息后绑定本会话；📎 补传的资料将直接入此库。
        </div>
        <Input
          placeholder="知识库名称，如：示例生物医药公司资料库"
          value={createName}
          onChange={(e) => setCreateName(e.target.value)}
          onPressEnter={handleCreate}
          maxLength={64}
          autoFocus
        />
      </Modal>
    </>
  );
}
