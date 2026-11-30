import { useEffect, useState } from 'react';
import { Table, Tag, Button, Modal, Form, Input, Select, message, Space, Typography } from 'antd';
import { PlusOutlined, ExperimentOutlined, EditOutlined, DeleteOutlined, ReloadOutlined } from '@ant-design/icons';
import { listUserModels, createUserModel, updateUserModel, deleteUserModel, testUserModel, fetchUserModelFormats } from '../services/userModels';
import type { UserModel } from '../services/userModels';
import ModelParamsFields from '../components/ModelParamsFields';
import type { ApiFormat } from '../services/userModelParams';
import { detectFormatByApiBase, parseModelParams, serializeModelParams } from '../services/userModelParams';

const { Title } = Typography;

/**
 * 我的模型页——用户自建模型（可编辑/删除/连通测试）+ 平台共享模型（只读可选用）。
 * 自定义 API 地址仅校验 http/https 与 host 格式，错误原样提示。
 * 选用入口在写作页「工作区 → 写作模型」，本页负责管理与验证。
 */
export default function MyModelsPage() {
  const [models, setModels] = useState<UserModel[]>([]);
  const [loading, setLoading] = useState(true);
  const [modalOpen, setModalOpen] = useState(false);
  const [editing, setEditing] = useState<UserModel | null>(null);
  const [form] = Form.useForm();
  // 批2 接口格式能力目录（参数区滑杆范围/思考区显隐数据源）
  const [formats, setFormats] = useState<ApiFormat[]>([]);
  // 方言按 apiBase+模型名推导（接口格式=协议层，不做方言下拉）
  const apiBaseWatched = Form.useWatch('apiBase', form);
  const modelWatched = Form.useWatch('model', form);
  // 测试弹框
  const [testOpen, setTestOpen] = useState(false);
  const [testTarget, setTestTarget] = useState<UserModel | null>(null);
  const [testPrompt, setTestPrompt] = useState('你好，请介绍一下你自己');
  const [testReply, setTestReply] = useState('');
  const [testing, setTesting] = useState(false);
  const [testPayload, setTestPayload] = useState<any>(null);
  const [testWarnings, setTestWarnings] = useState<string[]>([]);

  const load = async () => {
    setLoading(true);
    try {
      setModels(await listUserModels());
    } catch {
      message.error('模型列表加载失败');
    } finally {
      setLoading(false);
    }
  };
  useEffect(() => { load(); fetchUserModelFormats().then((f) => setFormats(f)); }, []);

  const openNew = () => {
    setEditing(null);
    form.resetFields();
    form.setFieldsValue({ provider: 'openai', params: {} });   // 接口格式=协议层：唯一支持 OpenAI 兼容
    setModalOpen(true);
  };
  const openEdit = (m: UserModel) => {
    setEditing(m);
    // 接口格式固定协议层（存量方言值归一为 openai）；方言由后端 apiBase+模型名推导
    form.setFieldsValue({ ...m, provider: 'openai', apiKey: undefined, params: parseModelParams(m.params) });
    setModalOpen(true);
  };

  const onSubmit = async () => {
    const values = await form.validateFields();
    // 批2：params 表单值 → LlmParams.toMap JSON（空 → null 清空）
    values.params = serializeModelParams(values.params);
    try {
      if (editing) {
        await updateUserModel(editing.id, values);
        message.success('已更新');
      } else {
        await createUserModel(values);
        message.success('已添加');
      }
      setModalOpen(false);
      load();
    } catch (err: any) {
      // 端点格式校验/参数错误的中文原因原样透出
      message.error(err?.response?.data?.message || err?.message || '保存失败');
    }
  };

  const onDelete = (m: UserModel) => {
    Modal.confirm({
      title: `删除模型「${m.name}」？`,
      content: '已绑定该模型的会话将自动回落系统默认模型，不影响进行中的报告。',
      okText: '删除', okType: 'danger', cancelText: '取消',
      onOk: async () => {
        try {
          await deleteUserModel(m.id);
          message.success('已删除');
          load();
        } catch (err: any) {
          message.error(err?.message || '删除失败');
        }
      },
    });
  };

  const runTest = async () => {
    if (!testTarget || !testPrompt.trim()) return;
    setTesting(true);
    setTestReply('');
    setTestPayload(null);
    setTestWarnings([]);
    try {
      const r = await testUserModel(testTarget.id, testPrompt.trim());
      if (r.ok) {
        setTestReply(r.reply || '(空回复)');
        setTestPayload(r.payload || null);
        setTestWarnings(r.warnings || []);
        message.success('模型连通正常');
      } else {
        setTestReply(`测试失败：${r.message || '未知错误'}`);
        message.error('测试失败');
      }
    } catch (err: any) {
      setTestReply(`测试失败：${err?.message || '网络错误'}`);
    } finally {
      setTesting(false);
    }
  };

  return (
    <div style={{ height: '100%', boxSizing: 'border-box', overflowY: 'auto', padding: '24px 32px' }}>
      <div style={{ maxWidth: 1100, margin: '0 auto' }}>
        <div style={{ display: 'flex', alignItems: 'center', marginBottom: 16 }}>
          <Title level={4} style={{ margin: 0 }}>
            我的模型 <span style={{ fontSize: 13, color: 'var(--sem-text-secondary)', fontWeight: 400 }}>（自建 {models.filter((m) => m.own).length} · 管理员发布 {models.filter((m) => m.shared).length}）</span>
          </Title>
          <span style={{ flex: 1 }} />
          <Space>
            <Button icon={<ReloadOutlined />} onClick={load}>刷新</Button>
            {/* FRC UI U06：主操作统一青绿、加高 */}
            <Button type="primary" size="large" icon={<PlusOutlined />} onClick={openNew}>添加模型</Button>
          </Space>
        </div>

        {/* FRC UI U06/G01：说明纳入白色细边框卡片，文字加深自然换行 */}
        <div style={{
          fontSize: 12.5, color: 'var(--sem-text-secondary)', marginBottom: 16, lineHeight: 1.7,
          background: '#fff', border: '1px solid var(--sem-border)', borderRadius: 8, padding: '10px 14px',
        }}>
          在写作页右侧「工作区 → 写作模型」选用；选中后对本会话下一章即生效。自定义 API 地址需为合法 http/https 地址（API Key 加密存储、仅脱敏显示）。
        </div>

        <Table
          loading={loading} dataSource={models} rowKey="id" pagination={false}
          columns={[
            // FRC UI U06：名称与发布标签分两行，标签完整可读
            { title: '名称', dataIndex: 'name', width: 180, render: (v: string, r?: UserModel) => (
              <div style={{ lineHeight: 1.5 }}>
                <strong>{v}</strong>
                {(r?.shared || (r?.own && r?.isDefault)) && (
                  <div style={{ marginTop: 4, display: 'flex', gap: 4 }}>
                    {r?.shared && <Tag color="blue" style={{ marginInlineEnd: 0 }}>管理员发布</Tag>}
                    {r?.own && r?.isDefault && <Tag color="green" style={{ marginInlineEnd: 0 }}>系统默认</Tag>}
                  </div>
                )}
              </div>
            ) },
            { title: 'Provider', dataIndex: 'provider', width: 100, ellipsis: true },
            { title: '模型 ID', dataIndex: 'model', width: 140, ellipsis: true },
            { title: 'API Base', dataIndex: 'apiBase', ellipsis: true, render: (v: string) => <span style={{ fontSize: 12, color: 'var(--sem-text-secondary)' }}>{v}</span> },
            { title: 'apiKey', dataIndex: 'apiKeyMasked', width: 110, render: (v?: string) => v ? <code style={{ fontSize: 12 }}>{v}</code> : <span style={{ color: 'var(--sem-text-tertiary)' }}>系统托管</span> },
            {
              title: '操作', width: 180, render: (_, r) => r && (
                <Space size="small">
                  <Button size="small" icon={<ExperimentOutlined />} onClick={() => { setTestTarget(r); setTestOpen(true); setTestReply(''); setTestPayload(null); setTestWarnings([]); }}>测试</Button>
                  {r.own && <Button size="small" icon={<EditOutlined />} onClick={() => openEdit(r)} />}
                  {r.own && <Button size="small" danger icon={<DeleteOutlined />} onClick={() => onDelete(r)} />}
                </Space>
              ),
            },
          ]}
        />
      </div>

      <Modal title={editing ? '编辑模型' : '添加模型'} open={modalOpen} onCancel={() => setModalOpen(false)}
        onOk={onSubmit} width={560} okText="保存" destroyOnClose>
        <Form form={form} layout="vertical" preserve={false}>
          <Form.Item name="name" label="名称" rules={[{ required: true, message: '请输入名称' }]}>
            <Input placeholder="如：我的 GLM-5.2" />
          </Form.Item>
          <Form.Item name="provider" label="接口格式" rules={[{ required: true, message: '请选择接口格式' }]}
            extra="网关仅实现 OpenAI 兼容协议；参数方言（思考字段/范围）按 API 地址+模型 ID 自动推导，测试可核对实际请求体">
            <Select
              options={[
                { label: 'OpenAI 兼容（支持）', value: 'openai' },
                { label: 'Anthropic（暂不支持）', value: 'anthropic', disabled: true },
              ]}
            />
          </Form.Item>
          <Form.Item name="model" label="模型 ID" rules={[{ required: true, message: '请输入模型 ID' }]}>
            <Input placeholder="如 glm-4-flash" />
          </Form.Item>
          <Form.Item name="apiBase" label="API 地址（http/https 地址）" rules={[{ required: true, message: '请输入 API 地址' }]}>
            <Input placeholder="https://api.example.com/v1" />
          </Form.Item>
          <Form.Item name="apiKey" label={editing ? 'API Key（留空不修改）' : 'API Key'} rules={editing ? [] : [{ required: true, message: '请输入 API Key' }]}>
            <Input.Password placeholder="__YOUR_API_KEY__" />
          </Form.Item>
          <Form.Item name="params" label="高级参数（采样/思考，本模型会话生效）" style={{ marginBottom: 0 }}>
            <ModelParamsFields formats={formats} formatId={detectFormatByApiBase(apiBaseWatched, modelWatched) || undefined} model={modelWatched} />
          </Form.Item>
          <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginTop: 4 }}>
            Key 加密存储，页面仅显示脱敏值；地址仅校验 http/https 与 host 格式，请勿填写内网地址。
          </div>
        </Form>
      </Modal>

      <Modal
        title={`模型测试 — ${testTarget?.name || ''}（${testTarget?.model || ''}）`}
        open={testOpen}
        onCancel={() => setTestOpen(false)}
        footer={[
          <Button key="cancel" onClick={() => setTestOpen(false)}>关闭</Button>,
          <Button key="test" type="primary" loading={testing} onClick={runTest} disabled={!testPrompt.trim()}>发送测试</Button>,
        ]}
        width={600}
      >
        <Input.TextArea
          value={testPrompt} onChange={(e) => setTestPrompt(e.target.value)} rows={2}
          placeholder="输入测试问题" style={{ marginBottom: 12 }}
        />
        {testReply && (
          <div style={{ background: 'var(--sem-band-bg)', border: '1px solid var(--sem-divider)', borderRadius: 8, padding: 12, fontSize: 13, whiteSpace: 'pre-wrap' }}>
            {testReply}
          </div>
        )}
        {(testPayload || testWarnings.length > 0) && (
          <div style={{ marginTop: 12 }}>
            <div style={{ fontSize: 13, fontWeight: 600, marginBottom: 4 }}>实际发出的请求体（含格式翻译后的思考字段）：</div>
            {testWarnings.map((w, i) => (
              <div key={i} style={{ color: 'var(--sem-warning)', fontSize: 12 }}>⚠ {w}</div>
            ))}
            <pre style={{ background: 'var(--sem-band-bg)', padding: 12, borderRadius: 8, fontSize: 12, maxHeight: 200, overflow: 'auto', margin: '4px 0 0' }}>
              {JSON.stringify(testPayload, null, 2)}
            </pre>
          </div>
        )}
      </Modal>
    </div>
  );
}
