import { useState, useEffect, useRef } from 'react';
import { Modal, Button, Select, Card, Upload, List, Popconfirm, message, Spin, Empty } from 'antd';
import {
  FileTextOutlined,
  ApiOutlined,
  GlobalOutlined,
  UploadOutlined,
  DeleteOutlined,
  ReloadOutlined,
  SyncOutlined,
  EditOutlined,
  LoadingOutlined,
} from '@ant-design/icons';
import type { KbDoc } from '../services/userKb';
import { fetchUserKbs, createUserKb, fetchKbDocs, uploadToKb, deleteKbDoc } from '../services/userKb';

interface WritingConfigModalProps {
  open: boolean;
  onClose: () => void;
  onStartWriting: () => void;
  isWriting: boolean;
}

type TabKey = 'docs' | 'mcp' | 'sites';

interface TabDef {
  key: TabKey;
  title: string;
  icon: React.ReactNode;
  description: string;
  disabled?: boolean;
}

const TABS: TabDef[] = [
  { key: 'docs', title: '文档解析', icon: <FileTextOutlined />, description: '上传文档到知识库，写作时自动检索' },
  { key: 'mcp', title: 'MCP', icon: <ApiOutlined />, description: '敬请期待', disabled: true },
  { key: 'sites', title: '可信网站', icon: <GlobalOutlined />, description: '敬请期待', disabled: true },
];

/** 格式化日期到 YYYY-MM-DD */
function fmtDate(d?: string | number): string {
  if (!d) return '';
  const dt = new Date(typeof d === 'string' && /^\d+$/.test(d) ? Number(d) : d);
  if (isNaN(dt.getTime())) return String(d).slice(0, 10);
  return dt.toISOString().slice(0, 10);
}

export default function WritingConfigModal({ open, onClose, onStartWriting, isWriting }: WritingConfigModalProps) {
  const [activeTab, setActiveTab] = useState<TabKey>('docs');
  const [kbId, setKbId] = useState<string | null>(null);
  const [docs, setDocs] = useState<KbDoc[]>([]);
  const [loading, setLoading] = useState(false);
  const [uploading, setUploading] = useState(false);
  const [selectedProject, setSelectedProject] = useState<string>('default');
  const reparseInputRef = useRef<HTMLInputElement>(null);
  const reparseDocIdRef = useRef<string | null>(null);

  // 打开弹窗时自动加载已有 KB 和文档列表
  useEffect(() => {
    if (open) {
      loadKbAndDocs();
    }
  }, [open]);

  /** 加载用户 KB 和文档列表 */
  async function loadKbAndDocs() {
    setLoading(true);
    try {
      const kbs = await fetchUserKbs();
      if (kbs.length > 0) {
        const kb = kbs[0];
        setKbId(kb.id);
        const docList = await fetchKbDocs(kb.id);
        setDocs(docList);
      } else {
        setKbId(null);
        setDocs([]);
      }
    } finally {
      setLoading(false);
    }
  }

  /** 上传文件：首次自动创建 KB */
  async function handleUpload(file: File): Promise<boolean> {
    let id = kbId;
    if (!id) {
      const kb = await createUserKb(`写作知识库 ${fmtDate(Date.now())}`, '自动创建');
      if (!kb) {
        message.error('创建知识库失败');
        return false;
      }
      id = kb.id;
      setKbId(id);
    }

    setUploading(true);
    const result = await uploadToKb(id, file);
    setUploading(false);

    if (result.ok) {
      message.success(`已上传 ${file.name}`);
      await loadKbAndDocs();
      return true;
    } else {
      message.error(result.error || '上传失败');
      return false;
    }
  }

  /** 删除文档 */
  async function handleDelete(docId: string) {
    if (!kbId) return;
    const ok = await deleteKbDoc(kbId, docId);
    if (ok) {
      message.success('已删除');
      setDocs((prev) => prev.filter((d) => d.docId !== docId));
    } else {
      message.error('删除失败');
    }
  }

  /** 重新解析：记录待替换的 docId，触发隐藏文件选择器 */
  function handleReParse(docId: string) {
    reparseDocIdRef.current = docId;
    reparseInputRef.current?.click();
  }

  /** 重新解析文件选择后的处理：删旧文档 → 上传新文件 */
  async function handleReParseFile(e: React.ChangeEvent<HTMLInputElement>) {
    const file = e.target.files?.[0];
    const oldDocId = reparseDocIdRef.current;
    if (!file || !oldDocId || !kbId) return;

    await deleteKbDoc(kbId, oldDocId);
    setDocs((prev) => prev.filter((d) => d.docId !== oldDocId));
    await handleUpload(file);
    reparseDocIdRef.current = null;
    // 重置 input 以便同一文件可被重新选择
    e.target.value = '';
  }

  return (
    <Modal
      title="写作配置"
      open={open}
      onCancel={onClose}
      footer={null}
      width={720}
      destroyOnClose={false}
    >
      {/* 项目选择（预留，后续对接 project API） */}
      <div style={{ marginBottom: 16 }}>
        <span style={{ fontSize: 13, color: 'var(--sem-text-secondary)', marginRight: 8 }}>关联项目：</span>
        <Select
          value={selectedProject}
          onChange={setSelectedProject}
          style={{ width: 200 }}
          options={[{ value: 'default', label: '默认项目' }]}
        />
      </div>

      {/* 三卡片 */}
      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(3, 1fr)', gap: 12, marginBottom: 20 }}>
        {TABS.map((tab) => {
          const isActive = activeTab === tab.key;
          const docCount = tab.key === 'docs' ? docs.length : 0;
          return (
            <Card
              key={tab.key}
              size="small"
              hoverable={!tab.disabled}
              onClick={() => !tab.disabled && setActiveTab(tab.key)}
              style={{
                cursor: tab.disabled ? 'not-allowed' : 'pointer',
                opacity: tab.disabled ? 0.5 : 1,
                border: isActive ? '2px solid var(--sem-primary)' : '1px solid var(--sem-border)',
                textAlign: 'center',
              }}
              bodyStyle={{ padding: '16px 12px' }}
            >
              <div style={{ fontSize: 28, color: isActive ? 'var(--sem-primary)' : 'var(--sem-text-secondary)', marginBottom: 8 }}>
                {tab.icon}
              </div>
              <div style={{ fontSize: 14, fontWeight: 600, color: 'var(--sem-text-strong)', marginBottom: 4 }}>
                {tab.title}
              </div>
              <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)' }}>
                {tab.key === 'docs' && docCount > 0 ? `已上传 ${docCount} 个` : tab.description}
              </div>
            </Card>
          );
        })}
      </div>

      {/* 文档列表（仅 docs tab 展示） */}
      {activeTab === 'docs' && (
        <div style={{ marginBottom: 20 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 12 }}>
            <span style={{ fontSize: 14, fontWeight: 600, color: 'var(--sem-text-strong)' }}>文档列表</span>
            <div style={{ display: 'flex', gap: 8 }}>
              <Button icon={<ReloadOutlined />} size="small" onClick={loadKbAndDocs} loading={loading}>
                刷新
              </Button>
              <Upload
                beforeUpload={(file) => { handleUpload(file); return false; }}
                showUploadList={false}
                accept=".pdf,.doc,.docx,.txt,.md,.csv,.xlsx,.pptx"
              >
                <Button type="primary" icon={<UploadOutlined />} size="small" loading={uploading}>
                  上传
                </Button>
              </Upload>
              {/* 隐藏的原生文件选择器，用于重新解析 */}
              <input
                ref={reparseInputRef}
                type="file"
                style={{ display: 'none' }}
                accept=".pdf,.doc,.docx,.txt,.md,.csv,.xlsx,.pptx"
                onChange={handleReParseFile}
              />
            </div>
          </div>

          {loading ? (
            <div style={{ textAlign: 'center', padding: 40 }}>
              <Spin />
            </div>
          ) : docs.length === 0 ? (
            <Empty description="暂无文档，请上传" image={Empty.PRESENTED_IMAGE_SIMPLE} />
          ) : (
            <List
              dataSource={docs}
              renderItem={(doc) => (
                <List.Item
                  actions={[
                    <Button
                      key="reparse"
                      type="link"
                      size="small"
                      icon={<SyncOutlined />}
                      onClick={() => handleReParse(doc.docId)}
                    >
                      重新解析
                    </Button>,
                    <Popconfirm
                      key="delete"
                      title="确认删除此文档？"
                      onConfirm={() => handleDelete(doc.docId)}
                      okText="确认"
                      cancelText="取消"
                    >
                      <Button type="link" size="small" danger icon={<DeleteOutlined />}>
                        删除
                      </Button>
                    </Popconfirm>,
                  ]}
                >
                  <List.Item.Meta
                    avatar={<FileTextOutlined style={{ fontSize: 20, color: 'var(--sem-primary)' }} />}
                    title={doc.name}
                    description={
                      <span>
                        分块数: {doc.chunkCount ?? '—'}
                        {doc.createdAt && <> · {fmtDate(doc.createdAt)}</>}
                      </span>
                    }
                  />
                </List.Item>
              )}
              style={{ maxHeight: 240, overflow: 'auto' }}
            />
          )}
        </div>
      )}

      {/* MCP 占位 */}
      {activeTab === 'mcp' && (
        <div style={{ textAlign: 'center', padding: 40, color: 'var(--sem-text-tertiary)', marginBottom: 20 }}>
          <ApiOutlined style={{ fontSize: 48, marginBottom: 12 }} />
          <div>MCP 配置功能开发中，敬请期待</div>
        </div>
      )}

      {/* 可信网站占位 */}
      {activeTab === 'sites' && (
        <div style={{ textAlign: 'center', padding: 40, color: 'var(--sem-text-tertiary)', marginBottom: 20 }}>
          <GlobalOutlined style={{ fontSize: 48, marginBottom: 12 }} />
          <div>可信网站配置功能开发中，敬请期待</div>
        </div>
      )}

      {/* 固定底部按钮 */}
      <Button
        type="primary"
        block
        size="large"
        disabled={isWriting}
        icon={isWriting ? <LoadingOutlined /> : <EditOutlined />}
        onClick={onStartWriting}
      >
        {isWriting ? '写作中...' : '开始写作'}
      </Button>
    </Modal>
  );
}