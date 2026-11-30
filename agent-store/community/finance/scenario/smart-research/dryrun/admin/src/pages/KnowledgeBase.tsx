import { useEffect, useState } from 'react';
import { Table, Tag, Button, Modal, Form, Input, Select, AutoComplete, message, Space, Popconfirm, Card, InputNumber, List, Typography, Upload, Progress } from 'antd';
import { PlusOutlined, EditOutlined, DeleteOutlined, ReloadOutlined, ThunderboltOutlined, SearchOutlined, FileTextOutlined } from '@ant-design/icons';
import PageContainer from '../components/PageContainer';
import {
  fetchKnowledgeBases, saveKnowledgeBase, deleteKnowledgeBase, testKnowledgeBaseRetrieve,
  fetchRagConnections, saveRagConnection, deleteRagConnection,
  testRagConnection, testRagConnectionById, listExternalDatasets,
  fetchKbDocuments, uploadKbDocument, type KbDocInfo,
} from '../services/resources';
import { activeStatusText } from '../utils/statusMap';
import type { KnowledgeBase, RagConnection, ExternalDataset } from '../types';

const STORE_TYPES = ['in_memory', 'chroma', 'milvus', 'elasticsearch'];
const PROVIDERS = [
  { label: '示例知识库服务A（外部 RAG）', value: 'fastgpt' },
  { label: '示例知识库服务B（适配未实现）', value: 'ragflow' },
  { label: '内置解析管线（上传自动解析→ES，BM25+kNN+Rerank 检索）', value: 'mineru' },
  { label: 'none（未接入）', value: 'none' },
];

/** provider 展示配色：外部 RAG=blue / 内置解析管线=cyan / 其余=default。 */
const providerTagColor = (p?: string) =>
  p === 'fastgpt' ? 'blue' : p === 'mineru' ? 'cyan' : 'default';

export default function KnowledgeBasePage() {
  const [kbs, setKbs] = useState<KnowledgeBase[]>([]);
  const [conns, setConns] = useState<RagConnection[]>([]);
  const [loading, setLoading] = useState(true);
  const [modalOpen, setModalOpen] = useState(false);
  const [editing, setEditing] = useState<KnowledgeBase | null>(null);
  const [form] = Form.useForm();
  const [datasets, setDatasets] = useState<ExternalDataset[]>([]);
  const [datasetsLoading, setDatasetsLoading] = useState(false);
  // 内置解析管线的「外部知识库」是 namespace（隔离键）——可手填新值，不强制从下拉选
  //（listDatasets 的 namespaces 端点缺失/为空时仍可录入）
  const watchConnId = Form.useWatch('ragConnectionId', form);
  const connIsMineru = conns.find((c) => c.id === watchConnId)?.provider === 'mineru';

  // RAG 接入配置 Modal
  const [connModalOpen, setConnModalOpen] = useState(false);
  const [connEditing, setConnEditing] = useState<RagConnection | null>(null);
  const [connForm] = Form.useForm();
  const [connTesting, setConnTesting] = useState(false);

  // 召回测试 Modal
  const [retrieveModalOpen, setRetrieveModalOpen] = useState(false);
  const [retrieveKb, setRetrieveKb] = useState<KnowledgeBase | null>(null);
  const [retrieveForm] = Form.useForm();
  // 后端 /registry/knowledge-bases/{name}/retrieve 返回三维分数（embeddingScore/fullTextScore/rrfScore，
  // 见 KnowledgeRetrieveController + RagClient.RetrievalResult，2026-09-12 混合检索+重排 MR !421 起）。
  // 旧的单一 score 字段已不存在；此处三维均按可选处理，缺失回 0 避免白屏（曾因 item.score.toFixed 崩整页）。
  const [retrieveResults, setRetrieveResults] = useState<Array<{ text: string; embeddingScore?: number; fullTextScore?: number; rrfScore?: number; metadata?: any }>>([]);
  const [retrieveLoading, setRetrieveLoading] = useState(false);

  // 文档管理 Modal（2026-10）：挂了 RAG 连接的 KB 可上传文档/看文档列表。
  // 上传在服务端同步消化异步管线（解析+切块+embedding+ES 轮询至终态，小文件 ~15s 大文件可达数分钟）——
  // timeout 0 + 进度反馈（uploadKbDocument），期间按钮 loading + 进度条，完成按 ok/message 如实提示。
  const [docModalOpen, setDocModalOpen] = useState(false);
  const [docKb, setDocKb] = useState<KnowledgeBase | null>(null);
  const [docs, setDocs] = useState<KbDocInfo[]>([]);
  const [docsLoading, setDocsLoading] = useState(false);
  const [uploading, setUploading] = useState(false);
  const [uploadPct, setUploadPct] = useState(0);

  const load = async () => {
    setLoading(true);
    const [k, c] = await Promise.all([fetchKnowledgeBases(), fetchRagConnections()]);
    setKbs(k); setConns(c);
    setLoading(false);
  };
  useEffect(() => { load(); }, []);

  const connName = (id?: string) => conns.find((c) => c.id === id)?.name || '—';
  const connProviderTag = (id?: string) => {
    const p = conns.find((c) => c.id === id)?.provider;
    return p ? <Tag color={providerTagColor(p)}>{p}</Tag> : <Tag>未接入</Tag>;
  };

  // 知识库 Modal
  const openNew = () => { setEditing(null); form.resetFields(); setDatasets([]); setModalOpen(true); };
  const openEdit = (k: KnowledgeBase) => {
    setEditing(k); form.setFieldsValue(k); setModalOpen(true);
    if (k.ragConnectionId) loadDatasets(k.ragConnectionId); else setDatasets([]);
  };
  const loadDatasets = async (connId?: string) => {
    if (!connId) { setDatasets([]); return; }
    setDatasetsLoading(true);
    setDatasets(await listExternalDatasets(connId));
    setDatasetsLoading(false);
  };
  const onSubmit = async () => {
    const values = await form.validateFields();
    const kb: KnowledgeBase = { ...editing, ...values };
    const r = await saveKnowledgeBase(kb);
    if (r !== null) { message.success(editing ? '已更新' : '已添加'); setModalOpen(false); load(); }
  };

  // RAG 接入配置 Modal
  const openConnNew = () => { connForm.resetFields(); setConnEditing(null); setConnModalOpen(true); };
  const openConnEdit = (c: RagConnection) => {
    // 编辑时不回填 apiKey（脱敏值无意义且会干扰"未改则保留"判断）；
    // 留空 + placeholder 提示"不改留空"，用户要改 key 才填新值。
    connForm.setFieldsValue({ ...c, apiKey: undefined });
    setConnEditing(c); setConnModalOpen(true);
  };
  const onConnSave = async () => {
    const v = await connForm.validateFields();
    const rc: RagConnection = { ...connEditing, ...v, id: connEditing?.id || '' };
    // 表单字段名是 apiKey（明文），显式传给 saveRagConnection；
    // 编辑时若用户未改 key（留空或仍是回显的脱敏值），不传 → 后端保留旧密文。
    const rawKey = typeof v.apiKey === 'string' ? v.apiKey.trim() : '';
    const apiKey = rawKey && !rawKey.includes('****') ? rawKey : undefined;
    const r = await saveRagConnection(rc, apiKey);
    if (r !== null) { message.success('已保存'); setConnModalOpen(false); load(); }
  };
  const onConnTestUnsaved = async () => {
    const v = connForm.getFieldsValue();
    setConnTesting(true);
    // 编辑态 key 字段留空（不改留空约定）——带上 id 让后端回落已存密文，
    // 否则鉴权类 provider 拿空 key 测试恒 401（行内「测试」走 id 故一直正常）。
    const r = await testRagConnection({ provider: v.provider, apiBase: v.apiBase, apiKey: v.apiKey, id: connEditing?.id });
    setConnTesting(false);
    r.ok ? message.success(r.message || '连接成功') : message.error(r.message || '连接失败');
  };
  const onConnTestSaved = async (c: RagConnection) => {
    const r = await testRagConnectionById(c.id);
    r.ok ? message.success(r.message || '连接成功') : message.error(r.message || '连接失败');
  };

  // 知识库召回测试
  const openRetrieveTest = (kb: KnowledgeBase) => {
    setRetrieveKb(kb);
    retrieveForm.resetFields();
    setRetrieveResults([]);
    setRetrieveModalOpen(true);
  };
  const onRetrieveTest = async () => {
    if (!retrieveKb) return;
    const v = await retrieveForm.validateFields();
    setRetrieveLoading(true);
    const r = await testKnowledgeBaseRetrieve(retrieveKb.name, v.query, v.topK || 5);
    setRetrieveLoading(false);
    if (r.error) {
      message.error(r.error);
    } else {
      setRetrieveResults(r.results || []);
      message.success(`召回 ${r.count} 条结果`);
    }
  };

  // 知识库文档管理
  const connProviderOf = (id?: string) => conns.find((c) => c.id === id)?.provider;
  const openDocModal = (kb: KnowledgeBase) => {
    setDocKb(kb);
    setDocs([]);
    setDocModalOpen(true);
    loadDocs(kb.name);
  };
  const loadDocs = async (name?: string) => {
    const n = name || docKb?.name;
    if (!n) return;
    setDocsLoading(true);
    setDocs(await fetchKbDocuments(n));
    setDocsLoading(false);
  };
  const onUploadDoc = async (file: File) => {
    if (!docKb) return;
    setUploading(true);
    setUploadPct(0);
    const r = await uploadKbDocument(docKb.name, file, setUploadPct);
    setUploading(false);
    if (r) {
      // message 如实透传：成功=ok（含超时口径「已提交解析，稍后可检索」）；失败=解析失败原因
      if (r.ok) message.success(r.message || '上传成功');
      else message.error(r.message || r.error || '上传失败');
      loadDocs();
    }
  };

  return (
    <PageContainer
      title="知识库管理"
      extra={<Button icon={<ReloadOutlined />} onClick={load}>刷新</Button>}
    >
      {/* 知识库接入配置卡片 */}
      <Card title="知识库接入" size="small" style={{ marginBottom: 16 }}
        extra={<Button size="small" type="primary" icon={<PlusOutlined />} onClick={openConnNew}>新增接入配置</Button>}>
        <Table size="small" dataSource={conns} rowKey="id" pagination={false}
          columns={[
            // FRC UI A12：配置名列扩宽，表头与名称单行显示；提供方配色走 providerTagColor（新 provider 有专属色）
            { title: '配置名', dataIndex: 'name', width: 160, render: (v: string) => <strong style={{ whiteSpace: 'nowrap' }}>{v}</strong> },
            { title: '提供方', dataIndex: 'provider', width: 110, render: (v: string) => <Tag color={providerTagColor(v)}>{v}</Tag> },
            { title: 'API 地址', dataIndex: 'apiBase', render: (v: string) => <code style={{ fontSize: 12 }}>{v || '—'}</code> },
            { title: 'API Key', dataIndex: 'apiKeyMasked', width: 140, render: (v?: string) => <code style={{ fontSize: 12 }}>{v || '—'}</code> },
            { title: '状态', dataIndex: 'status', width: 80, render: (s?: string) => <Tag color={s === 'active' ? 'green' : 'default'}>{activeStatusText(s || '')}</Tag> },
            { title: '操作', width: 180, render: (_, c: RagConnection) => c && (
              <Space size="small">
                <Button size="small" icon={<ThunderboltOutlined />} onClick={() => onConnTestSaved(c)}>测试</Button>
                <Button size="small" icon={<EditOutlined />} onClick={() => openConnEdit(c)} />
                <Popconfirm title="删除接入配置？" onConfirm={async () => { await deleteRagConnection(c.id); message.success('已删除'); load(); }}>
                  <Button size="small" danger icon={<DeleteOutlined />} />
                </Popconfirm>
              </Space>
            )},
          ]}
        />
      </Card>

      {/* 知识库列表 */}
      <Card title="知识库列表" size="small"
        extra={<Button size="small" type="primary" icon={<PlusOutlined />} onClick={openNew}>添加知识库</Button>}>
        <Table
        loading={loading} dataSource={kbs} rowKey="id" pagination={false}
        columns={[
          // FRC UI A12：名称列扩宽，避免逐字纵排；描述列随剩余宽度自然换行
          { title: '知识库', dataIndex: 'name', width: 180, render: (v: string) => <strong>{v}</strong> },
          { title: '向量库', dataIndex: 'storeType', width: 120, render: (v: string) => <Tag color="purple">{v}</Tag> },
          { title: '接入配置', dataIndex: 'ragConnectionId', width: 160, render: (id?: string) => id ? <span>{connName(id)} {connProviderTag(id)}</span> : <Tag>未接入</Tag> },
          { title: '外部知识库ID', dataIndex: 'externalKbId', width: 160, render: (v?: string) => <code style={{ fontSize: 12 }}>{v || '—'}</code> },
          { title: '文档数', dataIndex: 'docCount', width: 80 },
          { title: '状态', dataIndex: 'status', width: 90, render: (s?: string) => <Tag color={s === 'active' ? 'green' : 'default'}>{activeStatusText(s || '')}</Tag> },
          { title: '描述', dataIndex: 'description', render: (v?: string) => <span style={{ fontSize: 12 }}>{v}</span> },
          {
            title: '操作', width: 230, fixed: 'right',
            render: (_, r) => r && (
              <Space size="small">
                {/* 文档管理：挂了 RAG 连接的 KB 才有意义（未接=Noop 上传必失败），条件显示 */}
                {r.ragConnectionId && (
                  <Button size="small" icon={<FileTextOutlined />} onClick={() => openDocModal(r)}>文档</Button>
                )}
                <Button size="small" icon={<SearchOutlined />} onClick={() => openRetrieveTest(r)}>测试</Button>
                <Button size="small" icon={<EditOutlined />} onClick={() => openEdit(r)} />
                <Popconfirm title="删除知识库？" onConfirm={async () => { await deleteKnowledgeBase(r.id); message.success('已删除'); load(); }}>
                  <Button size="small" danger icon={<DeleteOutlined />} />
                </Popconfirm>
              </Space>
            ),
          },
        ]}
      />
      </Card>

      {/* 添加/编辑知识库 Modal */}
      <Modal title={editing ? '编辑知识库' : '添加知识库'} open={modalOpen} onCancel={() => setModalOpen(false)} onOk={onSubmit} width={560} okText="保存">
        <Form form={form} layout="vertical">
          <Form.Item name="name" label="知识库名" rules={[{ required: true }]}><Input placeholder="如 credit_policies" /></Form.Item>
          <Form.Item name="storeType" label="向量库类型（信息性）">
            <Select options={STORE_TYPES.map((t) => ({ label: t, value: t }))} />
          </Form.Item>
          <Form.Item name="description" label="描述"><Input /></Form.Item>
          <div style={{ fontWeight: 600, marginTop: 8, marginBottom: 8, fontSize: 13 }}>外部 RAG 接入</div>
          <Form.Item name="ragConnectionId" label="接入配置" tooltip="选择已保存的 RAG 接入配置；不选=未接入外部 RAG">
            <Select
              options={conns.map((c) => ({ label: `${c.name} (${c.provider})`, value: c.id }))}
              allowClear placeholder="不选 = 未接入外部 RAG"
              onChange={(v) => { loadDatasets(v); form.setFieldValue('externalKbId', undefined); }}
            />
          </Form.Item>
          <Form.Item
            name="externalKbId"
            label="外部知识库"
            tooltip={connIsMineru
              ? '内置解析管线：此处填 namespace（隔离键，[A-Za-z0-9._-] 1-64 位）——可从已有 namespace 中选，也可输入新值'
              : '选中接入配置后，自动从外部 RAG 拉取知识库列表'}
          >
            {connIsMineru ? (
              <AutoComplete
                options={datasets.map((d) => ({ label: `${d.name} (${d.id})`, value: d.id }))}
                placeholder={datasetsLoading ? '加载中...' : 'namespace（可选已有，或输入新值）'}
              />
            ) : (
              <Select
                options={datasets.map((d) => ({ label: `${d.name} (${d.id})`, value: d.id }))}
                allowClear showSearch optionFilterProp="label"
                placeholder={datasetsLoading ? '加载中...' : (datasets.length ? '选择外部知识库' : '请先选择接入配置')}
                disabled={!datasets.length}
              />
            )}
          </Form.Item>
          <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)' }}>embedding/解析/分片/召回由外部 RAG 产品自管，框架只存接入配置 + 适配层统一接口。</div>
        </Form>
      </Modal>

      {/* 新增/编辑接入配置 Modal */}
      <Modal title={connEditing ? '编辑接入配置' : '新增接入配置'} open={connModalOpen} onCancel={() => setConnModalOpen(false)} onOk={onConnSave} width={520} okText="保存">
        <Form form={connForm} layout="vertical">
          <Form.Item name="name" label="配置名" rules={[{ required: true }]}><Input placeholder="如 示例知识库环境" /></Form.Item>
          <Form.Item name="provider" label="提供方" rules={[{ required: true }]}>
            <Select options={PROVIDERS} />
          </Form.Item>
          <Form.Item name="apiBase" label="API 地址" rules={[{ required: true }]}><Input placeholder="http://localhost:3000" /></Form.Item>
          <Form.Item name="apiKey" label="API Key（保存后脱敏）" rules={[{ required: !connEditing }]}>
            <Input.Password placeholder={connEditing ? '不改留空，保留原 Key' : '__YOUR_API_KEY__'} />
          </Form.Item>
          <Form.Item name="description" label="描述"><Input /></Form.Item>
          <Button icon={<ThunderboltOutlined />} loading={connTesting} onClick={onConnTestUnsaved}>测试连接</Button>
        </Form>
      </Modal>

      {/* 知识库召回测试 Modal */}
      <Modal
        title={`召回测试 - ${retrieveKb?.name || ''}`}
        open={retrieveModalOpen}
        onCancel={() => setRetrieveModalOpen(false)}
        footer={null}
        width={720}
      >
        <Form form={retrieveForm} layout="vertical">
          <Form.Item name="query" label="查询文本" rules={[{ required: true }]}>
            <Input.TextArea rows={3} placeholder="输入查询内容，测试召回效果" />
          </Form.Item>
          <Form.Item name="topK" label="返回条数" initialValue={5}>
            <InputNumber min={1} max={20} style={{ width: 120 }} />
          </Form.Item>
          <Button type="primary" icon={<SearchOutlined />} loading={retrieveLoading} onClick={onRetrieveTest} style={{ marginBottom: 16 }}>
            开始召回
          </Button>
        </Form>

        {retrieveResults.length > 0 && (
          <div>
            <div style={{ fontWeight: 600, marginBottom: 8 }}>召回结果（{retrieveResults.length} 条）</div>
            <List
              size="small"
              dataSource={retrieveResults}
              renderItem={(item, idx) => (
                <List.Item>
                  <Card size="small" style={{ width: '100%' }}>
                    <div style={{ marginBottom: 4 }}>
                      <Tag color="blue">#{idx + 1}</Tag>
                      <Tag color="green">向量: {(item.embeddingScore ?? 0).toFixed(4)}</Tag>
                      <Tag color="orange">全文: {(item.fullTextScore ?? 0).toFixed(4)}</Tag>
                      <Tag color="purple">RRF: {(item.rrfScore ?? 0).toFixed(4)}</Tag>
                    </div>
                    <Typography.Text style={{ fontSize: 13 }}>{item.text}</Typography.Text>
                    {item.metadata && (
                      <div style={{ marginTop: 8, fontSize: 12, color: 'var(--sem-text-secondary)' }}>
                        来源: {item.metadata.sourceName || item.metadata.collectionId || '—'}
                      </div>
                    )}
                  </Card>
                </List.Item>
              )}
            />
          </div>
        )}
      </Modal>
      {/* 知识库文档管理 Modal */}
      <Modal
        title={`文档管理 - ${docKb?.name || ''}`}
        open={docModalOpen}
        onCancel={() => setDocModalOpen(false)}
        footer={null}
        width={640}
      >
        {connProviderOf(docKb?.ragConnectionId) === 'mineru' && (
          <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginBottom: 8 }}>
            内置解析管线：仅支持 PDF；上传后自动解析→切块→向量入库，页面会等待解析完成（大文件可达数分钟）。
          </div>
        )}
        <Space size="small" style={{ marginBottom: uploading ? 8 : 12 }}>
          <Upload
            showUploadList={false}
            accept={connProviderOf(docKb?.ragConnectionId) === 'mineru' ? '.pdf' : undefined}
            beforeUpload={(f) => { onUploadDoc(f); return false; }}
            disabled={uploading}
          >
            <Button icon={<FileTextOutlined />} loading={uploading}>
              {uploading ? `解析中 ${uploadPct}%` : '上传文档'}
            </Button>
          </Upload>
          <Button icon={<ReloadOutlined />} onClick={() => loadDocs()} disabled={uploading}>刷新</Button>
        </Space>
        {uploading && <Progress percent={uploadPct} size="small" style={{ marginBottom: 12 }} />}
        <Table size="small" dataSource={docs} rowKey="docId" loading={docsLoading} pagination={false}
          locale={{ emptyText: '暂无文档（上传后自动解析入库）' }}
          columns={[
            { title: '文件名', dataIndex: 'name', render: (v: string) => <code style={{ fontSize: 12 }}>{v || '—'}</code> },
            { title: '类型', dataIndex: 'type', width: 70, render: (v: string) => <Tag>{v || '—'}</Tag> },
            // null = 投价管线无记数（解析未完成/存量无记录，A 侧 chunk_count null 透传）→ 显示 —
            { title: '分块', dataIndex: 'chunkCount', width: 70, render: (v: number | null) => (v == null ? '—' : v) },
            { title: '时间', dataIndex: 'createdAt', width: 170, render: (v: string) => <span style={{ fontSize: 12 }}>{v || '—'}</span> },
          ]}
        />
      </Modal>
    </PageContainer>
  );
}
