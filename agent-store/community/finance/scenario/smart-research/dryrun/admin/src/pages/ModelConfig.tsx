import { useEffect, useState } from 'react';
import { Table, Tag, Button, Modal, Form, Input, Select, Switch, message, Space, Tooltip, Card } from 'antd';
import { PlusOutlined, EditOutlined, DeleteOutlined, ReloadOutlined, ExperimentOutlined } from '@ant-design/icons';
import PageContainer from '../components/PageContainer';
import { fetchModels, saveModel, deleteModel, testModel, fetchModelRoutes, saveModelRoutes, fetchModelFormats } from '../services/resources';
import ModelParamsFields from '../components/ModelParamsFields';
import { detectFormatByApiBase, parseModelParams, serializeModelParams } from '../components/modelParams';
import type { ApiFormat } from '../components/modelParams';
import { KNOWN_ROLES } from '../types';
import type { ModelConfig } from '../types';

const CATEGORY_LABEL: Record<string, string> = { llm: 'LLM 对话', multimodal: '多模态', embedding: '向量化' };
const CATEGORY_COLOR: Record<string, string> = { llm: 'blue', multimodal: 'purple', embedding: 'green' };

export default function ModelConfigPage() {
  const [models, setModels] = useState<ModelConfig[]>([]);
  const [loading, setLoading] = useState(true);
  const [modalOpen, setModalOpen] = useState(false);
  const [editing, setEditing] = useState<ModelConfig | null>(null);
  const [form] = Form.useForm();
  // 测试弹框 state
  const [testOpen, setTestOpen] = useState(false);
  const [testModel_, setTestModel_] = useState<ModelConfig | null>(null);
  const [testPrompt, setTestPrompt] = useState('');
  const [testReply, setTestReply] = useState('');
  const [testing, setTesting] = useState(false);
  // 测试 payload 回显（批2：实际发出的请求体 + 格式翻译告警）
  const [testPayload, setTestPayload] = useState<any>(null);
  const [testWarnings, setTestWarnings] = useState<string[]>([]);
  // 默认模型配置（MR-1 用途路由）：conversation=对话模型 / writer=写作模型 / intent=分类与编排模型，改绑定立即生效
  const [routes, setRoutes] = useState<{ conversation?: string; writer?: string; intent?: string }>({});
  // 接口格式能力目录（批2：滑杆范围/思考区显隐/effort 档/关思考置灰）
  const [formats, setFormats] = useState<ApiFormat[]>([]);
  // 方言运行时按 apiBase+模型名推导（接口格式=协议层，不做方言下拉）
  const apiBaseWatched = Form.useWatch('apiBase', form);
  const modelWatched = Form.useWatch('model', form);

  const load = async () => {
    setLoading(true);
    const [ms, rs] = await Promise.all([fetchModels(), fetchModelRoutes()]);
    setModels(ms);
    const map: { conversation?: string; writer?: string } = {};
    (rs || []).forEach((r) => { (map as any)[r.routeKey] = r.modelConfigId; });
    setRoutes(map);
    setLoading(false);
  };
  useEffect(() => { load(); fetchModelFormats().then((f) => setFormats(f || [])); }, []);

  const saveRoute = async (routeKey: 'conversation' | 'writer' | 'intent', modelId?: string) => {
    setRoutes((prev) => ({ ...prev, [routeKey]: modelId }));
    const r = await saveModelRoutes({ [routeKey]: modelId });
    if (r !== null) message.success('已保存，下一次调用即生效');
  };

  const openNew = () => {
    setEditing(null); form.resetFields();
    // 岗位信息已屏蔽：新模型默认绑定全部业务岗位（保证子智能体可发现），admin 不参与
    form.setFieldsValue({
      roles: KNOWN_ROLES.filter((r) => r.id !== 'admin').map((r) => r.id),
      provider: 'openai',   // 接口格式=协议层：唯一支持 OpenAI 兼容，anthropic 置灰
      params: {},
    });
    setModalOpen(true);
  };
  const openEdit = (m: ModelConfig) => {
    setEditing(m);
    // 接口格式固定协议层（存量方言值归一为 openai）；方言由后端 apiBase+模型名推导
    form.setFieldsValue({ ...m, provider: 'openai', params: parseModelParams(m.params) });
    setModalOpen(true);
  };

  const onSubmit = async () => {
    const values = await form.validateFields();
    const m: ModelConfig = { ...editing, ...values } as ModelConfig;
    m.params = serializeModelParams(values.params) || undefined;   // 空参数 → 清空列（后端 else setParams(null)）
    const r = await saveModel(m);
    if (r !== null) {
      message.success(editing ? '已更新' : '已添加');
      setModalOpen(false); load();
    }
    // 失败时 mutate 已弹错误提示，不关闭弹窗便于修正
  };

  // 打开测试弹框（预填模型信息 + 默认问题）
  const openTest = (m: ModelConfig) => {
    setTestModel_(m);
    setTestPrompt('你好，请介绍一下你自己');
    setTestReply('');
    setTestPayload(null);
    setTestWarnings([]);
    setTestOpen(true);
  };

  // 执行测试：调后端带 prompt，显示完整回复 + 实际发出 payload
  const runTest = async () => {
    if (!testModel_ || !testPrompt.trim()) return;
    setTesting(true);
    setTestReply('');
    setTestPayload(null);
    setTestWarnings([]);
    const r = await testModel(testModel_.id, testPrompt.trim());
    setTesting(false);
    if (r && r.ok) {
      setTestReply(r.reply || '(空回复)');
      setTestPayload(r.payload || null);
      setTestWarnings(r.warnings || []);
      message.success('模型连通正常');
    } else {
      setTestReply(`测试失败：${r?.message || '未知错误'}`);
      message.error('测试失败');
    }
  };

  const toggleStatus = async (m: ModelConfig) => {
    const next = { ...m, status: m.status === 'active' ? 'inactive' : 'active' };
    await saveModel(next);
    message.success(next.status === 'active' ? '已启用' : '已禁用');
    load();
  };

  return (
    <PageContainer
      title="模型配置"
      extra={
        <Space>
          <Button icon={<ReloadOutlined />} onClick={load}>刷新</Button>
          <Button type="primary" icon={<PlusOutlined />} onClick={openNew}>添加模型</Button>
        </Space>
      }
    >
      {/* 默认模型配置：改绑定即生效——每次 LLM 解析现查路由表，无需重启/重新发布 */}
      <Card size="small" style={{ marginBottom: 16 }} title="默认模型配置"
        extra={<span style={{ fontSize: 12, color: 'var(--sem-text-secondary)' }}>按用途绑定模型，改绑定立即生效</span>}>
        {/* FRC UI A11：三个用途并排三列，标签统一放在控件上方，便于横向比较 */}
        <div style={{ display: 'grid', gridTemplateColumns: 'repeat(3, 1fr)', gap: 16 }}>
          <div>
            <div style={{ fontSize: 13, color: 'var(--sem-text-strong)', marginBottom: 6 }}>对话模型</div>
            <Select
              style={{ width: '100%' }} placeholder="选择对话用途的模型"
              value={routes.conversation} allowClear
              options={models.filter((m) => m.status === 'active' && m.category === 'llm' && !m.userId)
                .map((m) => ({ label: `${m.name}（${m.model}）`, value: m.id }))}
              onChange={(v) => saveRoute('conversation', v)}
            />
          </div>
          <div>
            <div style={{ fontSize: 13, color: 'var(--sem-text-strong)', marginBottom: 6 }}>写作模型</div>
            <Select
              style={{ width: '100%' }} placeholder="选择写作链（检索/写作/质检）的模型"
              value={routes.writer} allowClear
              options={models.filter((m) => m.status === 'active' && m.category === 'llm' && !m.userId)
                .map((m) => ({ label: `${m.name}（${m.model}）`, value: m.id }))}
              onChange={(v) => saveRoute('writer', v)}
            />
          </div>
          <div>
            <div style={{ fontSize: 13, color: 'var(--sem-text-strong)', marginBottom: 6 }}>分类与编排</div>
            <Select
              style={{ width: '100%' }} placeholder="选择分类与编排用途的模型"
              value={routes.intent} allowClear
              options={models.filter((m) => m.status === 'active' && m.category === 'llm' && !m.userId)
                .map((m) => ({ label: `${m.name}（${m.model}）`, value: m.id }))}
              onChange={(v) => saveRoute('intent', v)}
            />
          </div>
        </div>
        <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginTop: 10 }}>写作链含检索、章节写作、质检、重写；对话含智能体对话与播报；分类与编排含意图分类、默认助手闲聊与编排向导（agent-builder）</div>
      </Card>

      <Table
        loading={loading} dataSource={models} rowKey="id" pagination={false}
        tableLayout="fixed"
        columns={[
          // FRC UI A11：列宽收拢，操作列在首行完整可见
          { title: '模型名', dataIndex: 'name', width: 230, ellipsis: true, render: (v: string, r?: ModelConfig) => (
            // 模型 ID 并入本列第二行灰色小字（省一列；与「默认模型配置」卡 name（model）展示法一致）
            <div style={{ lineHeight: 1.5 }}>
              <Space size={4}><strong>{v}</strong>{!!r?.isDefault && <Tag color="green">默认</Tag>}</Space>
              <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{r?.model}</div>
            </div>
          ) },
          { title: '类别', dataIndex: 'category', width: 90, ellipsis: true, align: 'center', onHeaderCell: () => ({ style: { textAlign: 'center' } }), render: (v?: string) => <Tag color={CATEGORY_COLOR[v || ''] || 'default'}>{CATEGORY_LABEL[v || ''] || v}</Tag> },
          {
            title: <Tooltip title="总数 / 失败数 · 近1小时">近1h调用</Tooltip>, dataIndex: 'totalCalls', width: 100, align: 'center', onHeaderCell: () => ({ style: { textAlign: 'center' } }),
            render: (v?: number, r?: ModelConfig) => r && r.totalCalls ? <span style={{ whiteSpace: 'nowrap' }}>{r.totalCalls} / {r.failedCalls || 0}</span> : '—',
          },
          {
            title: '成功率', dataIndex: 'successRate', width: 95, align: 'center', onHeaderCell: () => ({ style: { textAlign: 'center' } }),
            render: (v?: number | null, r?: ModelConfig) => {
              if (!r || !r.totalCalls) return <span style={{ color: 'var(--sem-text-secondary)' }}>—</span>;
              const rate = r.successRate ?? 0;
              const color = rate >= 0.95 ? 'green' : rate >= 0.5 ? 'orange' : 'red';
              return <Tag color={color}>{(rate * 100).toFixed(1)}%</Tag>;
            },
          },
          {
            title: '状态', dataIndex: 'status', width: 120, align: 'center', onHeaderCell: () => ({ style: { textAlign: 'center' } }),
            render: (s?: string, r?: ModelConfig) => (
              <Space size={4}>
                <Tag color={s === 'active' ? 'green' : 'default'}>{s === 'active' ? '启用' : '禁用'}</Tag>
                {!!r?.userSelectable && <Tag color="blue">用户可选</Tag>}
              </Space>
            ),
          },
          {
            // M3 边界：系统模型 vs 用户自建模型（属主标注，管理员对用户模型只读）
            title: '来源', width: 150, align: 'center', onHeaderCell: () => ({ style: { textAlign: 'center' } }),
            render: (_, r?: ModelConfig) => r && (r.userId
              ? <Space size={4}><Tag color="purple">用户自建</Tag><span style={{ fontSize: 12, color: 'var(--sem-text-secondary)' }}>{r.ownerUsername || r.userId}</span></Space>
              : <Tag>系统</Tag>),
          },
          {
            title: '操作', width: 220, align: 'center', onHeaderCell: () => ({ style: { textAlign: 'center' } }),
            render: (_, r) => r && (
              <Space size="small">
                <Button size="small" icon={<ExperimentOutlined />} onClick={() => openTest(r)}>测试</Button>
                {r.userId ? (
                  // 用户自建模型：管理员只读（后端同步拦截 update/delete），防误操作置灰
                  <Tooltip title="用户自建模型：仅用户本人可管理，管理员只读">
                    <span style={{ display: 'inline-flex', gap: 4 }}>
                      <Button size="small" disabled>{r.status === 'active' ? '禁用' : '启用'}</Button>
                      <Button size="small" disabled icon={<EditOutlined />} />
                      <Button size="small" danger disabled icon={<DeleteOutlined />} />
                    </span>
                  </Tooltip>
                ) : (
                  <>
                    <Button size="small" onClick={() => toggleStatus(r)}>{r.status === 'active' ? '禁用' : '启用'}</Button>
                    <Button size="small" icon={<EditOutlined />} onClick={() => openEdit(r)} />
                    <Button size="small" danger icon={<DeleteOutlined />} onClick={() => { deleteModel(r.id); message.success('已删除'); load(); }} />
                  </>
                )}
              </Space>
            ),
          },
        ]}
      />

      <Modal title={editing ? '编辑模型' : '添加模型'} open={modalOpen} onCancel={() => setModalOpen(false)} onOk={onSubmit} width={560} okText="保存">
        <Form form={form} layout="vertical">
          <Form.Item name="name" label="模型名" rules={[{ required: true }]}><Input placeholder="示例模型名" /></Form.Item>
          <Form.Item name="category" label="模型类别" rules={[{ required: true }]}>
            <Select options={[{ label: 'LLM 对话', value: 'llm' }, { label: '多模态', value: 'multimodal' }, { label: '向量化', value: 'embedding' }]} />
          </Form.Item>
          <Form.Item name="provider" label="接口格式" rules={[{ required: true }]}
            extra="网关仅实现 OpenAI 兼容协议；参数方言（思考字段/范围）按 API 地址+模型 ID 自动推导，测试弹框可核对实际请求体">
            <Select
              options={[
                { label: 'OpenAI 兼容（支持）', value: 'openai' },
                { label: 'Anthropic（暂不支持）', value: 'anthropic', disabled: true },
              ]}
            />
          </Form.Item>
          <Form.Item name="model" label="模型 ID" rules={[{ required: true }]}><Input placeholder="demo-llm-a" /></Form.Item>
          <Form.Item name="apiBase" label="API Base" rules={[{ required: true }]}><Input placeholder="https://api.example.com/v1" /></Form.Item>
          <Form.Item name="apiKey" label="API Key（保存后脱敏）"><Input.Password placeholder="__YOUR_API_KEY__" /></Form.Item>
          <Form.Item name="isDefault" label="设为默认（该类别下）" valuePropName="checked"><Switch /></Form.Item>
          <Form.Item name="userSelectable" label="开放给用户选用（用户面「我的模型」可见可选用，不可编辑）" valuePropName="checked">
            <Switch />
          </Form.Item>
          <Form.Item name="params" label="高级参数（采样/思考）" style={{ marginBottom: 0 }}>
            <ModelParamsFields formats={formats} formatId={detectFormatByApiBase(apiBaseWatched, modelWatched) || undefined} model={modelWatched} />
          </Form.Item>
        </Form>
      </Modal>

      {/* 测试弹框：输入问题 → 真实调用模型 → 显示完整回复 */}
      <Modal
        title={`模型测试 — ${testModel_?.name || ''} (${testModel_?.model || ''})`}
        open={testOpen}
        onCancel={() => setTestOpen(false)}
        footer={[
          <Button key="cancel" onClick={() => setTestOpen(false)}>关闭</Button>,
          <Button key="test" type="primary" loading={testing} onClick={runTest} disabled={!testPrompt.trim()}>
            发送测试
          </Button>,
        ]}
        width={600}
      >
        <div style={{ marginBottom: 8, fontSize: 13, color: 'var(--sem-text-secondary)' }}>
          输入测试问题，模型真实调用并返回回复（比 ping 连通更可靠）。
          端点：{testModel_?.apiBase}
        </div>
        <Input.TextArea
          value={testPrompt}
          onChange={(e) => setTestPrompt(e.target.value)}
          placeholder="输入测试问题…"
          autoSize={{ minRows: 2, maxRows: 4 }}
          style={{ marginBottom: 12 }}
        />
        {testReply && (
          <div>
            <div style={{ fontSize: 13, fontWeight: 600, marginBottom: 4 }}>模型回复：</div>
            <div style={{
              background: 'var(--sem-bg-subtle)', padding: 12, borderRadius: 6,
              whiteSpace: 'pre-wrap', wordBreak: 'break-word', fontSize: 13, maxHeight: 240, overflow: 'auto',
            }}>
              {testReply}
            </div>
          </div>
        )}
        {(testPayload || testWarnings.length > 0) && (
          <div style={{ marginTop: 12 }}>
            <div style={{ fontSize: 13, fontWeight: 600, marginBottom: 4 }}>
              实际发出的请求体（批2：含格式翻译后的思考字段，格式配错一眼可见）：
            </div>
            {testWarnings.length > 0 && (
              <div style={{ marginBottom: 6 }}>
                {testWarnings.map((w, i) => (
                  <div key={i} style={{ color: 'var(--sem-warning)', fontSize: 12 }}>⚠ {w}</div>
                ))}
              </div>
            )}
            <pre style={{ background: 'var(--sem-bg-subtle)', padding: 12, borderRadius: 6, fontSize: 12, maxHeight: 200, overflow: 'auto', margin: 0 }}>
              {JSON.stringify(testPayload, null, 2)}
            </pre>
          </div>
        )}
      </Modal>
    </PageContainer>
  );
}
