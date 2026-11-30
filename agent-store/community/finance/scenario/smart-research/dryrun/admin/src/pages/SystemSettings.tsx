import { useEffect, useState } from 'react';
import { Tabs, Form, Select, Radio, Button, Card, message, Space, Tag, Table, Modal, Input, Popconfirm, Alert, Switch } from 'antd';
import { ReloadOutlined, PlusOutlined, DeleteOutlined, EditOutlined, KeyOutlined } from '@ant-design/icons';
import PageContainer from '../components/PageContainer';
import { fmtTime } from '../utils/fmtTime';
import { fetchSystemSettings, fetchUsers, saveUser, deleteUser, changeUserPassword, fetchDatabaseConfig, saveDatabaseConfig, testMysql, testMinio, testRedis, fetchRagConnections, fetchKbSettings, saveKbSettings } from '../services/resources';
import { fetchAgents } from '../services/agent';
import type { SystemSettings, UserItem, AgentEntry, DatabaseConfig, DatabaseStatus, RagConnection } from '../types';

export default function SystemSettingsPage() {
  const [s, setS] = useState<SystemSettings | null>(null);
  const [users, setUsers] = useState<UserItem[]>([]);
  const [agents, setAgents] = useState<AgentEntry[]>([]);
  const [loading, setLoading] = useState(true);
  const [userModal, setUserModal] = useState<{ open: boolean; editing: UserItem | null }>({ open: false, editing: null });
  const [userForm] = Form.useForm();
  const [pwdModal, setPwdModal] = useState<{ open: boolean; userId: string; username: string }>({ open: false, userId: '', username: '' });
  const [pwdForm] = Form.useForm();
  const [dbForm] = Form.useForm();
  const [dbCfg, setDbCfg] = useState<DatabaseConfig | null>(null);
  const [dbStatus, setDbStatus] = useState<DatabaseStatus | null>(null);
  // RAG 默认接入（2026-10 公司库·会话级隔离）：用户侧新建公司库自动挂的连接。
  // kbDefaultConn：undefined=加载中 / null=未配置（内置优先级）/ string=已配置连接 id
  const [ragConns, setRagConns] = useState<RagConnection[]>([]);
  const [kbDefaultConn, setKbDefaultConn] = useState<string | null | undefined>(undefined);
  const [kbSaving, setKbSaving] = useState(false);

  const load = async () => {
    setLoading(true);
    const [cfg, u, a, db, conns, kbSet] = await Promise.all([
      fetchSystemSettings(), fetchUsers(), fetchAgents(), fetchDatabaseConfig(),
      fetchRagConnections(), fetchKbSettings(),
    ]);
    setS(cfg); setUsers(u); setAgents(a);
    setDbCfg(db.config); setDbStatus(db.status);
    dbForm.setFieldsValue(db.config);
    setRagConns(conns);
    setKbDefaultConn(kbSet.userKbDefaultConnectionId);
    setLoading(false);
  };
  useEffect(() => { load(); }, []);

  /** 保存默认接入（DB 存储运行时热读——即时生效，区别于 datasource 需重启） */
  const saveKbDefault = async (connId: string | null) => {
    setKbSaving(true);
    const ok = await saveKbSettings(connId);
    setKbSaving(false);
    if (!ok) { message.error('保存失败'); return; }
    setKbDefaultConn(connId);
    message.success(connId
      ? `默认接入已设为「${ragConns.find((c) => c.id === connId)?.name || connId}」，即时生效`
      : '已恢复内置优先级（示例知识库服务 → 内置解析管线），即时生效');
  };

  const agentName = (id?: string) => { const a = agents.find((x) => x.agentId === id); return a?.displayName || id || ''; };

  // 用户编辑
  const openUserNew = () => { userForm.resetFields(); setUserModal({ open: true, editing: null }); };
  const openUserEdit = (u: UserItem) => {
    // 岗位已屏蔽：仅保留 管理员/普通 二分（roleIds 含 admin = 管理员）
    const isAdmin = Array.isArray(u.roleIds) ? u.roleIds.includes('admin') : String(u.roleIds || '').includes('admin');
    userForm.setFieldsValue({ ...u, isAdmin });
    setUserModal({ open: true, editing: u });
  };
  const onUserSave = async () => {
    const v = await userForm.validateFields();
    // 岗位信息已屏蔽：管理员 → ['admin']，普通用户 → []（后端全角色视图，可见全部资源）
    const { isAdmin, ...rest } = v;
    const roleIds = isAdmin ? ['admin'] : [];
    const user: UserItem = { ...userModal.editing, ...rest, roleIds, id: userModal.editing?.id || 'u_' + Date.now().toString(36) };
    await saveUser(user);
    message.success('已保存'); setUserModal({ open: false, editing: null }); load();
  };

  // 改密码
  const openPwdModal = (u: UserItem) => { pwdForm.resetFields(); setPwdModal({ open: true, userId: u.id, username: u.username }); };
  const onPwdSave = async () => {
    const v = await pwdForm.validateFields();
    if (v.newPassword !== v.confirm) { message.error('两次密码不一致'); return; }
    const r = await changeUserPassword(pwdModal.userId, v.newPassword);
    if (r?.ok) { message.success(`已修改 ${pwdModal.username} 的密码`); setPwdModal({ open: false, userId: '', username: '' }); }
    else message.error(r?.message || '改密失败');
  };

  if (!s) return <PageContainer title="系统设置" desc=""><Card loading={loading} /></PageContainer>;

  return (
    <PageContainer title="系统设置"
      extra={<Button icon={<ReloadOutlined />} onClick={load}>重载</Button>}>
      <Tabs items={[
        {
          key: 'user', label: '用户管理',
          children: (
            <div>
              <div style={{ marginBottom: 12 }}><Button type="primary" icon={<PlusOutlined />} onClick={openUserNew}>新增用户</Button></div>
              <Table size="small" dataSource={users} rowKey="id" pagination={false}
                columns={[
                  { title: '用户名', dataIndex: 'username' },
                  { title: '状态', dataIndex: 'status', width: 80, render: (s?: string) => <Tag color={s === 'active' ? 'green' : 'default'}>{s === 'active' ? '启用' : '禁用'}</Tag> },
                  { title: '创建时间', dataIndex: 'createdAt', width: 100, render: (v: string) => fmtTime(v) },
                  { title: '操作', width: 160, render: (_, r) => (
                    <Space size="small">
                      <Button size="small" icon={<EditOutlined />} onClick={() => openUserEdit(r)} title="编辑" />
                      <Button size="small" icon={<KeyOutlined />} onClick={() => openPwdModal(r)} title="改密" />
                      <Popconfirm title="删除用户？" onConfirm={async () => { await deleteUser(r.id); message.success('已删除'); load(); }}>
                        <Button size="small" danger icon={<DeleteOutlined />} />
                      </Popconfirm>
                    </Space>
                  )},
                ]}
              />
            </div>
          ),
        },
        {
          key: 'database', label: '数据库配置',
          children: (
            <div>
              <Alert
                type={dbStatus?.mode === 'mysql' ? 'success' : 'warning'} showIcon
                message={dbStatus?.mode === 'mysql'
                  ? `MySQL 已连接：${dbStatus?.dbProduct || ''}`
                  : 'H2 内存模式（未配置 MySQL）— 框架已启动，但数据不持久'}
                description={<span style={{ fontSize: 12 }}>
                  当前数据源：{dbStatus?.url || '—'}。修改配置后需<b>重启 lead-agent</b>生效（datasource 启动时构建，不支持热切换）。
                  优先级：环境变量 &gt; config/database.yml &gt; H2 默认。
                </span>}
                style={{ marginBottom: 16 }}
              />
              <Form form={dbForm} layout="vertical">
                <Card title="MySQL" size="small" style={{ marginBottom: 16 }}>
                  <Form.Item name={['db', 'enabled']} valuePropName="checked" label="启用 MySQL（关 = 走 H2 内存兜底）">
                    <Switch checkedChildren="启用" unCheckedChildren="禁用" />
                  </Form.Item>
                  <Form.Item name={['db', 'url']} label="JDBC URL">
                    <Input placeholder="jdbc:mysql://host:port/db?useUnicode=true&characterEncoding=utf8&useSSL=false&serverTimezone=Asia/Shanghai" />
                  </Form.Item>
                  <div style={{ display: 'flex', gap: 8 }}>
                    <Form.Item name={['db', 'username']} label="用户名" style={{ flex: 2 }}><Input /></Form.Item>
                    <Form.Item name={['db', 'password']} label="密码（不改留 ****）" style={{ flex: 3 }}><Input.Password /></Form.Item>
                  </div>
                  <Button size="small" onClick={async () => {
                    const v = dbForm.getFieldsValue() as DatabaseConfig;
                    const r = await testMysql({ url: v.db?.url || '', username: v.db?.username || '', password: v.db?.password || '' });
                    r.ok ? message.success(r.message || '连接成功') : message.error(r.message || '连接失败');
                  }}>测试 MySQL 连接</Button>
                </Card>

                <Card title="MinIO（Skill 文件存储）" size="small" style={{ marginBottom: 16 }}>
                  <Form.Item name={['minio', 'endpoint']} label="Endpoint"><Input placeholder="http://localhost:9010" /></Form.Item>
                  <div style={{ display: 'flex', gap: 8 }}>
                    <Form.Item name={['minio', 'accessKey']} label="Access Key" style={{ flex: 2 }}><Input /></Form.Item>
                    <Form.Item name={['minio', 'bucket']} label="Bucket" style={{ flex: 1 }}><Input /></Form.Item>
                  </div>
                  <Form.Item name={['minio', 'secretKey']} label="Secret Key（不改留 ****）"><Input.Password /></Form.Item>
                  <Button size="small" onClick={async () => {
                    const v = dbForm.getFieldsValue() as DatabaseConfig;
                    const r = await testMinio({ endpoint: v.minio?.endpoint || '', accessKey: v.minio?.accessKey || '', secretKey: v.minio?.secretKey || '', bucket: v.minio?.bucket || '' });
                    r.ok ? message.success(r.message || '连接成功') : message.error(r.message || '连接失败');
                  }}>测试 MinIO 连接</Button>
                </Card>

                <Card title={<span>Redis <Tag color="orange">预留</Tag></span>} size="small" style={{ marginBottom: 16 }}>
                  <div style={{ display: 'flex', gap: 8 }}>
                    <Form.Item name={['redis', 'host']} label="Host" style={{ flex: 2 }}><Input /></Form.Item>
                    <Form.Item name={['redis', 'port']} label="Port" style={{ flex: 1 }}><Input type="number" /></Form.Item>
                  </div>
                  <Form.Item name={['redis', 'password']} label="密码（预留，不改留 ****）"><Input.Password /></Form.Item>
                  <Button size="small" onClick={async () => {
                    const v = dbForm.getFieldsValue() as DatabaseConfig;
                    const r = await testRedis({ host: v.redis?.host || '', port: Number(v.redis?.port) || 6379 });
                    r.ok ? message.success(r.message || '可达') : message.error(r.message || '不可达');
                  }}>测试 Redis 可达</Button>
                </Card>

                <Button type="primary" onClick={async () => {
                  const v = await dbForm.validateFields() as DatabaseConfig;
                  const r = await saveDatabaseConfig(v);
                  if (r !== null) { message.success('配置已保存，重启 lead-agent 后生效'); load(); }
                }}>保存配置</Button>
              </Form>
            </div>
          ),
        },
        {
          key: 'kb', label: 'RAG 默认接入',
          children: (
            <Card size="small">
              <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginBottom: 12 }}>
                用户在对话栏「新建公司库」时自动挂载的 RAG 接入连接（用户无需理解连接概念）。
                未配置 = 内置优先级（示例知识库服务 → 内置解析管线）；配置<b>即时生效</b>（运行时热读，无需重启）；
                所配连接被删除/停用时自动回落内置优先级，不影响存量公司库。
              </div>
              <Form layout="inline">
                <Form.Item label="默认接入">
                  <Select
                    style={{ width: 340 }}
                    loading={kbDefaultConn === undefined}
                    disabled={kbSaving}
                    value={kbDefaultConn ?? undefined}
                    placeholder="未配置（内置优先级：示例知识库服务 → 内置解析管线）"
                    allowClear
                    options={ragConns.filter((c) => c.status === 'active').map((c) => ({
                      label: `${c.name}（${c.provider}${c.apiBase ? ' · ' + c.apiBase : ''}）`,
                      value: c.id,
                    }))}
                    onChange={(v?: string) => saveKbDefault(v ?? null)}
                  />
                </Form.Item>
              </Form>
              {kbDefaultConn && !ragConns.some((c) => c.id === kbDefaultConn && c.status === 'active') && (
                <Alert type="warning" showIcon style={{ marginTop: 12 }}
                  message="当前配置的连接已删除或停用——新建公司库正回落内置优先级，建议重新选择" />
              )}
            </Card>
          ),
        },
        {
          key: 'tenant', label: '租户管理',
          children: (
            <Card size="small">
              <Form layout="inline">
                <Form.Item label="模式">
                  <Radio.Group value={s.tenant.mode} onChange={(e) => setS({ ...s, tenant: { ...s.tenant, mode: e.target.value } })}>
                    <Radio.Button value="single">单租户</Radio.Button>
                    <Radio.Button value="multi" disabled>多租户（Phase 3）</Radio.Button>
                  </Radio.Group>
                </Form.Item>
                <Form.Item label="默认租户 ID"><Select value={s.tenant.defaultTenantId} options={[{ label: 'default', value: 'default' }]} style={{ width: 160 }} /></Form.Item>
              </Form>
              <div style={{ marginTop: 12 }}>
                <Tag color="orange">预留</Tag>
                <span style={{ fontSize: 12, color: 'var(--sem-text-secondary)' }}>复用 agent-studio space 方案（混合隔离：Agent/KB 独占，Skill/MCP 可共享，基础设施全局共享）。TenantService/UserService/@RequireTenant 接口已预留。</span>
              </div>
            </Card>
          ),
        },
      ]} />

      {/* 用户编辑 Modal */}
      <Modal title={userModal.editing ? '编辑用户' : '新增用户'} open={userModal.open} onCancel={() => setUserModal({ open: false, editing: null })} onOk={onUserSave} okText="保存">
        <Form form={userForm} layout="vertical">
          <Form.Item name="username" label="用户名" rules={[{ required: true }]}><Input /></Form.Item>
          <Form.Item name="isAdmin" label="角色" valuePropName="checked">
            <Switch checkedChildren="管理员" unCheckedChildren="普通用户" />
          </Form.Item>
          <Form.Item name="status" label="状态"><Radio.Group><Radio value="active">启用</Radio><Radio value="disabled">禁用</Radio></Radio.Group></Form.Item>
        </Form>
      </Modal>

      {/* 改密 Modal */}
      <Modal title={`修改密码 - ${pwdModal.username}`} open={pwdModal.open} onCancel={() => setPwdModal({ open: false, userId: '', username: '' })} onOk={onPwdSave} okText="保存" okButtonProps={{ danger: true }}>
        <Form form={pwdForm} layout="vertical">
          <Form.Item name="newPassword" label="新密码" rules={[{ required: true, message: '请输入新密码' }, { min: 4, message: '至少 4 位' }]}>
            <Input.Password placeholder="至少 4 位" autoFocus />
          </Form.Item>
          <Form.Item name="confirm" label="确认密码" rules={[{ required: true, message: '请确认密码' }]}>
            <Input.Password placeholder="再输一次" />
          </Form.Item>
        </Form>
      </Modal>
    </PageContainer>
  );
}