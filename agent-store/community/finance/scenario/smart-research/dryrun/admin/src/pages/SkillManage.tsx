import { useEffect, useState } from 'react';
import { useSearchParams } from 'react-router-dom';
import { Table, Tag, Button, Modal, Form, Input, Select, message, Space, Upload, Checkbox, Tooltip, Empty } from 'antd';
import { PlusOutlined, DownloadOutlined, DeleteOutlined, EditOutlined, ReloadOutlined, InboxOutlined, ThunderboltOutlined } from '@ant-design/icons';
import PageContainer from '../components/PageContainer';
import { fetchSkills, uploadSkillFile, updateSkill, deleteSkill, downloadSkillFile, publishSkill, unpublishSkill, parseSkillFile, importSkillsFromWorkbench, fetchWorkbenchConfig } from '../services/resources';
import type { WorkbenchImportResult } from '../services/resources';
import { fetchAgents } from '../services/agent';
import { skillStatusText } from '../utils/statusMap';
import { fmtTime } from '../utils/fmtTime';
import type { SkillItem, AgentEntry } from '../types';

const { Dragger } = Upload;

/** workbench postMessage 回传的已生成技能。 */
interface WbSkill { id: string; name?: string; description?: string; }

export default function SkillManage() {
  const [skills, setSkills] = useState<SkillItem[]>([]);
  const [agents, setAgents] = useState<AgentEntry[]>([]);
  const [loading, setLoading] = useState(true);
  const [modalOpen, setModalOpen] = useState(false);
  const [editing, setEditing] = useState<SkillItem | null>(null);
  const [form] = Form.useForm();
  const [fileName, setFileName] = useState<string>('');
  const [fileObj, setFileObj] = useState<File | null>(null);
  /** skill-workbench 生成页地址（后端 /api/skills/workbench-config 下发，env SKILL_WORKBENCH_BASE_URL 可配）。 */
  const [workbenchOrigin, setWorkbenchOrigin] = useState('');
  /** 深链参数：?create=1 时 load 完成后自动打开「Skill 创建」弹窗。 */
  const [searchParams, setSearchParams] = useSearchParams();
  /** workbench 地址有效性：仅认 http(s) 绝对地址——空串与后端占位 __YOUR_BASE_URL__ 一律视为「未配置」，防 iframe 退化成同源无效地址。 */
  const wbReady = /^https?:\/\//.test(workbenchOrigin);

  const load = async () => {
    setLoading(true);
    const [s, a, wb] = await Promise.all([fetchSkills(), fetchAgents(), fetchWorkbenchConfig()]);
    setSkills(s); setAgents(a);
    if (wb?.baseUrl) setWorkbenchOrigin(wb.baseUrl);
    setLoading(false);
    // 深链 ?create=1（向导「去创建写作技能」直跳）：等 workbench 地址就绪后再开窗，避免 iframe src 空值；随后剥掉参数防刷新复弹
    if (searchParams.get('create') === '1') {
      openCreate();
      const sp = new URLSearchParams(searchParams);
      sp.delete('create');
      setSearchParams(sp, { replace: true });
    }
  };
  useEffect(() => { load(); }, []);

  // agentId → 中文 displayName
  const agentName = (id?: string) => {
    if (!id) return '共享';
    const a = agents.find((x) => x.agentId === id);
    return a?.displayName || a?.agentId || id;
  };
  // agentIds 数组 → 中文名列表（空=共享）
  const agentNames = (ids?: string[]) => (!ids || ids.length === 0 ? '共享' : ids.map(agentName).join('、'));

  const openNew = () => { setEditing(null); form.resetFields(); setFileName(''); setFileObj(null); setModalOpen(true); };
  const openEdit = (s: SkillItem) => { setEditing(s); form.setFieldsValue(s); setFileName(''); setFileObj(null); setModalOpen(true); };

  const onSubmit = async () => {
    const values = await form.validateFields();
    if (editing) {
      // 编辑：只更新元数据
      const skill: SkillItem = { ...editing, ...values };
      const r = await updateSkill(skill);
      if (r !== null) { message.success('已更新'); setModalOpen(false); load(); }
    } else {
      // 新建：必须有压缩包
      if (!fileObj) { message.warning('请上传 Skill 压缩包'); return; }
      const r = await uploadSkillFile(fileObj, {
        name: values.name,
        description: values.description,
        skillNameCn: values.skillNameCn,
        agentIds: values.agentIds || [],
        publishNow: values.publishNow,
      });
      if (r !== null) { message.success(r.status === 'published' ? '已上传并发布' : '已上传（草稿状态，需手动发布）'); setModalOpen(false); load(); }
    }
  };

  // 发布 / 取消发布
  const togglePublish = async (s: SkillItem) => {
    const r = s.status === 'published'
      ? await unpublishSkill(s.name)
      : await publishSkill(s.name);
    if (r !== null) {
      message.success(s.status === 'published' ? `已取消发布「${s.name}」` : `已发布「${s.name}」（按 Agent 绑定生效）`);
      load();
    }
  };

  const onDelete = async (name: string) => { await deleteSkill(name); message.success('已删除'); load(); };

  // ── Skill 创建（iframe 嵌入 workbench 生成页；生成落库 postMessage 回传 → 确认后一键导入发布）──
  const [createOpen, setCreateOpen] = useState(false);
  const [confirmView, setConfirmView] = useState(false);          // false=iframe 生成页 / true=导入确认视图
  const [pendingSkills, setPendingSkills] = useState<WbSkill[]>([]);
  const [importing, setImporting] = useState(false);
  const [importResults, setImportResults] = useState<WorkbenchImportResult[] | null>(null);
  const [wbForm] = Form.useForm();

  const openCreate = () => {
    setConfirmView(false); setPendingSkills([]); setImportResults(null);
    wbForm.resetFields(); wbForm.setFieldsValue({ agentIds: [], publish: true });
    setCreateOpen(true);
  };
  const closeCreate = () => { setCreateOpen(false); setConfirmView(false); setPendingSkills([]); setImportResults(null); };

  // 仅弹窗打开期间监听 workbench 回传消息（校验 origin+source 防伪造；按 skill.id 去重累积）
  useEffect(() => {
    if (!createOpen) return;
    const onMsg = (e: MessageEvent) => {
      if (e.origin !== workbenchOrigin) return;
      const d = e.data;
      if (!d || d.source !== 'skill-workbench' || d.type !== 'skill-generated' || !d.skill?.id) return;
      setPendingSkills((prev) => (prev.some((s) => s.id === d.skill.id) ? prev
        : [...prev, { id: d.skill.id, name: d.skill.name, description: d.skill.description }]));
    };
    window.addEventListener('message', onMsg);
    return () => window.removeEventListener('message', onMsg);
  }, [createOpen]);

  const doImport = async () => {
    const values = await wbForm.validateFields();
    setImporting(true);
    const results = await importSkillsFromWorkbench({
      skills: pendingSkills.map((s) => ({ id: s.id, name: s.name })),
      skillNameCn: pendingSkills.length === 1 ? values.skillNameCn : undefined,
      agentIds: values.agentIds || [],
      publish: !!values.publish,
    });
    setImporting(false);
    if (results === null) return;   // 整体失败（网络/400）已弹错误提示
    setImportResults(results);
    const okCount = results.filter((r) => r.ok).length;
    if (okCount === results.length) {
      message.success(`已导入 ${okCount} 个技能${values.publish ? '并发布' : '（草稿）'}`);
      closeCreate(); load();
    } else {
      message.warning(`成功 ${okCount} / ${results.length}，失败项见列表原因`);
    }
  };

  const draggerProps = {
    beforeUpload: (file: File) => {
      const isZip = file.name.endsWith('.zip') || file.name.endsWith('.tar.gz') || file.name.endsWith('.tgz');
      if (!isZip) { message.error('请上传压缩包（.zip / .tar.gz）'); return Upload.LIST_IGNORE; }
      setFileName(file.name);
      setFileObj(file);
      message.success(`已选择 ${file.name}（${(file.size / 1024).toFixed(0)} KB），正在解析 SKILL.md...`);
      // 自动解析 SKILL.md frontmatter 回填 name/description（仍可手改）
      parseSkillFile(file).then((parsed) => {
        if (parsed?.name) {
          form.setFieldsValue({ name: parsed.name, description: parsed.description || '' });
          const exists = skills.some((s) => s.name === parsed.name);
          message.info(exists
            ? `已自动解析：Skill「${parsed.name}」已存在，提交将覆盖`
            : `已自动解析：${parsed.name}`);
        } else {
          message.warning('未解析到 SKILL.md frontmatter，请手动填写 name/description');
        }
      });
      return false;
    },
    maxCount: 1,
    onRemove: () => { setFileName(''); setFileObj(null); return true; },
  };

  return (
    <PageContainer
      title="Skill 管理"
      extra={
        <Space>
          <Button icon={<ReloadOutlined />} onClick={load}>刷新</Button>
          <Tooltip title={loading ? '配置加载中…' : (!wbReady ? '技能生成服务未配置或未部署（SKILL_WORKBENCH_BASE_URL），请联系管理员' : '')}>
            <Button icon={<ThunderboltOutlined />} onClick={openCreate} disabled={loading || !wbReady}>Skill 创建</Button>
          </Tooltip>
          <Button type="primary" icon={<PlusOutlined />} onClick={openNew}>上传 Skill</Button>
        </Space>
      }
    >
      <Table
        loading={loading} dataSource={skills} rowKey="name" pagination={false}
        columns={[
          // FRC UI A09：名称列扩宽单行显示；时间「月日 时分」单行
          { title: 'Skill 名', dataIndex: 'name', width: 220, render: (v: string) => <strong style={{ whiteSpace: 'nowrap' }}>{v}</strong> },
          {
            title: '中文名', dataIndex: 'skillNameCn', width: 200,
            // 长描述不占列：hover [描述] 查看全文（触发句式约150字，限宽560+换行保证可读）；
            // 中文名为空时链接照常显示（描述挂在技能上）；无描述不渲染链接
            render: (v?: string, r?: SkillItem) => (
              // [描述] 右对齐（marginLeft:auto）：各行链接对齐列右缘，视觉整齐
              <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
                <span style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                  {v || <span style={{ color: 'var(--sem-text-secondary)' }}>—</span>}
                </span>
                {!!r?.description && (
                  <Tooltip title={<div style={{ whiteSpace: 'pre-wrap' }}>{r.description}</div>}
                           overlayStyle={{ maxWidth: 560 }} placement="topLeft">
                    <a style={{ marginLeft: 'auto', fontSize: 12, whiteSpace: 'nowrap' }}>[描述]</a>
                  </Tooltip>
                )}
              </div>
            ),
          },
          {
            title: '归属 Agent', dataIndex: 'agentIds', width: 200,
            render: (ids?: string[]) => {
              if (!ids || ids.length === 0) return <Tag color="green">共享（全部）</Tag>;
              return <span>{ids.map((id) => <Tag key={id} color="blue">{agentName(id)}</Tag>)}</span>;
            },
          },
          {
            title: '状态', dataIndex: 'status', width: 90,
            render: (s?: string, r?: SkillItem) => (
              <Tag color={s === 'published' ? 'green' : 'default'}>{skillStatusText(s || '')}</Tag>
            ),
          },
          { title: '更新', dataIndex: 'updatedAt', width: 100, render: (v: string) => fmtTime(v) },
          {
            title: '操作', width: 240, fixed: 'right',
            render: (_, r) => (
              <Space size="small">
                <Button size="small" type={r?.status === 'published' ? 'default' : 'primary'} onClick={() => r && togglePublish(r)}>
                  {r?.status === 'published' ? '取消发布' : '发布'}
                </Button>
                <Button size="small" icon={<DownloadOutlined />} onClick={() => r && downloadSkillFile(r.name)}>下载</Button>
                <Button size="small" icon={<EditOutlined />} onClick={() => r && openEdit(r)} />
                <Button size="small" danger icon={<DeleteOutlined />} onClick={() => r && onDelete(r.name)} />
              </Space>
            ),
          },
        ]}
      />

      <Modal title={editing ? '编辑 Skill' : '上传 Skill'} open={modalOpen} onCancel={() => setModalOpen(false)} onOk={onSubmit} width={600} okText="保存">
        <Form form={form} layout="vertical">
          <Form.Item name="name" label="Skill 名" rules={[{ required: true }]}><Input disabled={!!editing} placeholder="如 financial_analysis" /></Form.Item>
          <Form.Item name="skillNameCn" label="技能中文名"><Input placeholder="如 投价估值分析章节技能包" /></Form.Item>
          <Form.Item name="description" label="描述" rules={[{ required: true }]}><Input placeholder="财务报表分析" /></Form.Item>
          <Form.Item name="agentIds" label="归属 Agent（可多选，不选=所有 Agent 共享）">
            <Select mode="multiple" allowClear placeholder="选择绑定的 Agent（不选=共享）" options={agents.map((a) => ({ label: a.displayName || a.agentId, value: a.agentId }))} />
          </Form.Item>
          {!editing && (
            <Form.Item label="Skill 压缩包（SKILL.md + 脚本）" required>
              <Dragger {...draggerProps}>
                <p className="ant-upload-drag-icon"><InboxOutlined /></p>
                <p className="ant-upload-text">点击或拖拽压缩包到此</p>
                <p className="ant-upload-hint">支持 .zip / .tar.gz，提交时校验结构（含 SKILL.md）</p>
              </Dragger>
              {fileName && <div style={{ marginTop: 8, fontSize: 12, color: 'var(--sem-primary)' }}>已选择：{fileName}（提交后校验）</div>}
            </Form.Item>
          )}
          {!editing && (
            <Form.Item name="publishNow" valuePropName="checked" initialValue={true}
              extra="覆盖上传已发布技能时，无论是否勾选均保持发布状态并推送子 Agent 热加载">
              <Checkbox>上传后立即发布</Checkbox>
            </Form.Item>
          )}
        </Form>
      </Modal>

      {/* Skill 创建：iframe 嵌入 workbench 生成页；生成落库回传后切「导入确认」视图一键导入发布 */}
      <Modal
        title={
          <Space size={8}>
            <span>Skill 创建</span>
            {pendingSkills.length > 0 && !confirmView && <Tag color="blue">已生成 {pendingSkills.length} 个待导入</Tag>}
          </Space>
        }
        open={createOpen} onCancel={closeCreate} footer={null} width="92vw"
        styles={{ body: { height: '78vh', display: 'flex', flexDirection: 'column' } }}
      >
        {confirmView ? (
          <div style={{ overflow: 'auto', flex: 1 }}>
            <Table
              size="small" rowKey="id" pagination={false} dataSource={pendingSkills}
              columns={[
                { title: '技能名', dataIndex: 'name', width: 320, render: (v?: string) => <strong>{v || '—'}</strong> },
                { title: '描述', dataIndex: 'description', ellipsis: true },
                ...(importResults ? [{
                  title: '导入结果', width: 260,
                  render: (_: unknown, r: WbSkill) => {
                    const res = importResults.find((x) => x.id === r.id);
                    if (!res) return '—';
                    return res.ok
                      ? <Tag color="green">{res.status === 'published' ? '已导入并发布' : '已导入（草稿）'}</Tag>
                      : <Tooltip title={res.message}><Tag color="red">失败：{(res.message || '').slice(0, 24)}</Tag></Tooltip>;
                  },
                }] : []),
              ]}
            />
            <Form form={wbForm} layout="vertical" style={{ marginTop: 12 }}>
              {pendingSkills.length === 1 && (
                <Form.Item name="skillNameCn" label="技能中文名（可选）"><Input placeholder="如 投标章节写作技能包" /></Form.Item>
              )}
              <Form.Item name="agentIds" label="归属 Agent（可多选，不选=所有 Agent 共享）">
                <Select mode="multiple" allowClear placeholder="选择绑定的 Agent（不选=共享）" options={agents.map((a) => ({ label: a.displayName || a.agentId, value: a.agentId }))} />
              </Form.Item>
              <Form.Item name="publish" valuePropName="checked" style={{ marginBottom: 8 }}>
                <Checkbox>导入后立即发布</Checkbox>
              </Form.Item>
            </Form>
            <Space>
              <Button onClick={() => setConfirmView(false)}>返回继续生成</Button>
              <Button type="primary" loading={importing} onClick={doImport} disabled={pendingSkills.length === 0}>
                确认导入{pendingSkills.length > 0 ? `（${pendingSkills.length}）` : ''}
              </Button>
              {importResults && <Button onClick={() => { closeCreate(); load(); }}>完成</Button>}
            </Space>
          </div>
        ) : (
          <>
            <div style={{ marginBottom: 8, display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
              <span style={{ fontSize: 12, color: 'var(--sem-text-secondary)' }}>在下方生成页完成技能生成，生成落库后此处自动累计待导入项</span>
              <Button type="primary" disabled={pendingSkills.length === 0} onClick={() => setConfirmView(true)}>
                去导入{pendingSkills.length > 0 ? `（${pendingSkills.length}）` : ''}
              </Button>
            </div>
            {wbReady ? (
              <iframe
                src={`${workbenchOrigin}/generator`} title="Skill 生成"
                style={{ flex: 1, border: '1px solid var(--sem-divider)', borderRadius: 8, background: '#fff' }}
              />
            ) : (
              <Empty
                style={{ flex: 1, display: 'flex', flexDirection: 'column', justifyContent: 'center', border: '1px dashed var(--sem-divider)', borderRadius: 8 }}
                description="技能生成服务不可用：未配置 SKILL_WORKBENCH_BASE_URL 或服务未部署，请联系管理员"
              />
            )}
          </>
        )}
      </Modal>
    </PageContainer>
  );
}
