import { useEffect, useState } from 'react';
import { Table, Tag, Button, Modal, Form, Input, InputNumber, Select, Switch, message, Space } from 'antd';
import { PlusOutlined, EditOutlined, DeleteOutlined, ReloadOutlined, ExperimentOutlined } from '@ant-design/icons';
import PageContainer from '../components/PageContainer';
import { fetchMcps, saveMcp, deleteMcp, toggleMcpEnabled, testMcp } from '../services/resources';
import type { McpService } from '../types';

export default function McpManage() {
  const [mcps, setMcps] = useState<McpService[]>([]);
  const [loading, setLoading] = useState(true);
  const [modalOpen, setModalOpen] = useState(false);
  const [editing, setEditing] = useState<McpService | null>(null);
  const [form] = Form.useForm();
  const [transport, setTransport] = useState<string>('sse');

  const load = async () => { setLoading(true); setMcps(await fetchMcps()); setLoading(false); };
  useEffect(() => { load(); }, []);

  const openNew = () => { setEditing(null); form.resetFields(); setTransport('sse'); setModalOpen(true); };
  const openEdit = (m: McpService) => {
    setEditing(m);
    // 回填脱敏值（让用户看到配过什么）；提交时后端会忽略含 **** 的值不覆盖真密文
    const headersStr = m.headers && typeof m.headers === 'object' ? JSON.stringify(m.headers, null, 2) : (m.headers || '');
    const envStr = m.env && typeof m.env === 'object' ? JSON.stringify(m.env, null, 2) : (m.env || '');
    form.setFieldsValue({ ...m, headers: headersStr, env: envStr });
    setTransport(m.transport);
    setModalOpen(true);
  };

  const onSubmit = async () => {
    const values = await form.validateFields();
    const mcp: McpService = { ...editing, ...values, transport: values.transport || transport };
    const r = await saveMcp(mcp);
    if (r !== null) { message.success(editing ? '已更新' : '已添加'); setModalOpen(false); load(); }
  };

  const toggleEnabled = async (m: McpService) => {
    const r = await toggleMcpEnabled(m.name, !m.enabled);
    if (r !== null) { message.success(!m.enabled ? '已启用' : '已禁用'); load(); }
  };

  const onTest = async (m: McpService) => {
    message.loading({ content: '测试中…', key: 'mcptest', duration: 0 });
    const r = await testMcp(m.name);
    message.destroy('mcptest');
    if (r && r.ok) {
      message.success(r.message || '连通正常');
    } else {
      message.error(r?.message || '测试失败：不可达');
    }
  };

  const isHttp = transport !== 'stdio';

  return (
    <PageContainer
      title="MCP 服务管理"
      extra={
        <Space>
          <Button icon={<ReloadOutlined />} onClick={load}>刷新</Button>
          <Button type="primary" icon={<PlusOutlined />} onClick={openNew}>添加 MCP</Button>
        </Space>
      }
    >
      <Table
        loading={loading} dataSource={mcps} rowKey="name" pagination={false}
        tableLayout="fixed"
        columns={[
          // 传输/鉴权/超时/描述列已隐藏（编辑弹窗仍可见可改，与模型配置页同模式）；5 列定宽合计 1000 等比铺满
          { title: 'MCP 名', dataIndex: 'name', width: 200, ellipsis: true, render: (v: string) => <strong>{v}</strong> },
          {
            title: '地址/命令', width: 400, ellipsis: true,
            render: (_, r) => r.transport === 'stdio'
              ? <span style={{ fontSize: 12 }}>{r.command} {(r.args || []).join(' ')}</span>
              : <span style={{ fontSize: 12, color: 'var(--sem-text-secondary)' }}>{r.url}</span>,
          },
          { title: '共享', dataIndex: 'shared', width: 80, align: 'center', render: (v?: boolean) => (v ? '是' : '否') },
          {
            title: '状态', dataIndex: 'enabled', width: 100, align: 'center',
            render: (v?: boolean) => <Tag color={v ? 'green' : 'default'}>{v ? '启用' : '禁用'}</Tag>,
          },
          {
            title: '操作', width: 220, align: 'center', fixed: 'right',
            render: (_, r) => (
              <Space size="small">
                <Button size="small" icon={<ExperimentOutlined />} onClick={() => onTest(r)}>测试</Button>
                <Button size="small" onClick={() => toggleEnabled(r)}>{r.enabled ? '禁用' : '启用'}</Button>
                <Button size="small" icon={<EditOutlined />} onClick={() => openEdit(r)} />
                <Button size="small" danger icon={<DeleteOutlined />} onClick={() => { deleteMcp(r.name); message.success('已删除'); load(); }} />
              </Space>
            ),
          },
        ]}
      />

      <Modal title={editing ? '编辑 MCP' : '添加 MCP'} open={modalOpen} onCancel={() => setModalOpen(false)} onOk={onSubmit} width={620} okText="保存">
        <Form form={form} layout="vertical">
          <Form.Item name="name" label="MCP 名（唯一，仅英文字母数字下划线横线，不用中文/空格）" rules={[
            { required: true },
            { pattern: /^[a-zA-Z0-9_-]+$/, message: '只能含英文字母、数字、下划线、横线（不能中文/空格），因为用作 URL 路径' },
          ]}><Input disabled={!!editing} placeholder="如 traceability / web-search" /></Form.Item>
          <Form.Item name="transport" label="传输方式" rules={[{ required: true }]}>
            <Select onChange={(v) => setTransport(v)} options={[
              { label: 'SSE', value: 'sse' }, { label: 'HTTP', value: 'http' },
              { label: 'Streamable HTTP', value: 'streamable-http' }, { label: 'stdio', value: 'stdio' },
            ]} />
          </Form.Item>
          <Form.Item name="description" label="描述"><Input placeholder="溯源记录" /></Form.Item>

          {isHttp ? (
            <>
              <Form.Item name="url" label="服务地址" rules={[{ required: true }]}><Input placeholder="http://mcp.example.internal:__YOUR_PORT__/mcp" /></Form.Item>
              <Form.Item name="headers" label="HTTP Headers（鉴权放这，JSON 格式）" tooltip="如 Authorization: Bearer __YOUR_TOKEN__ / X-API-Key: __YOUR_API_KEY__">
                <Input.TextArea rows={3} placeholder={'{\n  "Authorization": "Bearer __YOUR_TOKEN__",\n  "X-API-Key": "__YOUR_API_KEY__"\n}'} />
              </Form.Item>
            </>
          ) : (
            <>
              <Form.Item name="command" label="命令" rules={[{ required: true }]}><Input placeholder="python" /></Form.Item>
              <Form.Item name="args" label="参数（逗号分隔）"><Input placeholder="-m, example.mcp.server" /></Form.Item>
              <Form.Item name="cwd" label="工作目录"><Input placeholder="." /></Form.Item>
              <Form.Item name="env" label="环境变量（鉴权放这，JSON 格式）" tooltip="如 OPENAI_API_KEY，注入子进程">
                <Input.TextArea rows={3} placeholder={'{\n  "OPENAI_API_KEY": "__YOUR_API_KEY__",\n  "LOG_LEVEL": "INFO"\n}'} />
              </Form.Item>
            </>
          )}

          <Form.Item name="timeoutS" label="超时（秒）"><InputNumber min={1} placeholder="30" style={{ width: '100%' }} /></Form.Item>
          <Form.Item name="shared" label="跨 Agent 共享" valuePropName="checked"><Switch /></Form.Item>
          <Form.Item name="enabled" label="启用" valuePropName="checked" initialValue={true}><Switch /></Form.Item>
        </Form>
      </Modal>
    </PageContainer>
  );
}
