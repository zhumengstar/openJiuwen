import { useEffect, useState } from 'react';
import type { ReactNode } from 'react';
import { Tabs, Tag, Empty, Button, Popconfirm, Upload, message, Spin } from 'antd';
import {
  BankOutlined, DeleteOutlined, DownloadOutlined, FileTextOutlined, FormOutlined,
  LineChartOutlined, PieChartOutlined, PlusOutlined, UploadOutlined,
} from '@ant-design/icons';
import type { TplMeta } from './templates';
import { TPL_META, TPL_TYPE_DESC } from './templates';
import { listTemplates, importTemplate, deleteTemplate, exportTemplate } from '../../services/agentTemplateApi';
import type { AgentTemplateSummary } from '../../services/agentTemplateApi';
import { SEM } from '../../design-tokens';

/**
 * 第 1 步 · 选择起点（模板画廊布局）：
 * 内置模板（大纲固定型 / 模板填空型）+「自定义模板」（已发布框架构建子智能体的快照，支持导入/导出/删除）；
 * 「从空白开始」幽灵卡。右侧 360px sticky 详情面板——选卡即看章节结构。
 * 选择态受控（value/onChange）：「内置模板 key」「user:<templateId>」「blank」。
 */

type TplTab = TplMeta['type'] | 'user';

const TYPE_TABS: { key: TplTab; label: string }[] = [
  { key: 'fixed', label: '大纲固定型' },
  { key: 'fill', label: '模板填空型' },
  { key: 'user', label: '自定义模板' },
];

/** 模板头图：业务域语义图标（FRC UI A02：封面统一浅青绿，图标放白色圆角容器，装饰从简） */
const TPL_ICON: Record<string, ReactNode> = {
  投价报告: <LineChartOutlined />,          // invest
  信贷报告: <BankOutlined />,               // credit
  资产配置报告: <PieChartOutlined />,        // wealth
};

/** 未命中主题（未来新增模板）按类型回退图标 */
const TYPE_FALLBACK_ICON: Record<TplMeta['type'], ReactNode> = {
  fixed: <FileTextOutlined />,
  fill: <FormOutlined />,
};

/** 卡顶头图：浅青绿底 + 白色圆角容器托青绿图标 */
function CardThumb({ icon }: { icon: ReactNode }) {
  return (
    <div style={{
      height: 84, borderRadius: 8, background: SEM.primaryTint,
      display: 'flex', alignItems: 'center', justifyContent: 'center',
    }}>
      <span style={{
        width: 40, height: 40, borderRadius: 10, background: '#fff',
        display: 'inline-flex', alignItems: 'center', justifyContent: 'center',
        color: SEM.primary, fontSize: 20, boxShadow: '0 1px 3px rgba(23,107,117,0.14)',
      }}>{icon}</span>
    </div>
  );
}

/** 从用户模板 definitionJson 取章节名（预览用） */
function userTplChapters(tpl: AgentTemplateSummary): string[] {
  try {
    const def = JSON.parse(tpl.definitionJson);
    return ((def?.template?.sections || []) as Array<{ name: string }>).map((s) => s.name);
  } catch {
    return [];
  }
}

interface Props {
  value: string | 'blank' | null;   // 选中的模板 key / 'user:<id>' / 'blank'
  onChange: (v: string | 'blank' | null) => void;
}

export default function StepStart({ value, onChange }: Props) {
  const selectedTpl = TPL_META.find((t) => t.key === value);
  const [type, setType] = useState<TplTab>(selectedTpl?.type || 'fixed');
  const [userTemplates, setUserTemplates] = useState<AgentTemplateSummary[]>([]);
  const [loadingTpl, setLoadingTpl] = useState(false);
  const [importing, setImporting] = useState(false);

  const selectedUserTpl = value?.startsWith('user:')
    ? userTemplates.find((t) => 'user:' + t.id === value)
    : undefined;

  const loadTemplates = async () => {
    setLoadingTpl(true);
    try {
      setUserTemplates(await listTemplates());
    } catch {
      setUserTemplates([]);
    }
    setLoadingTpl(false);
  };

  useEffect(() => {
    void loadTemplates();
  }, []);

  // 外部选中变化时（返回上一步回显），页签跟随模板类型
  useEffect(() => {
    if (value?.startsWith('user:')) { setType('user'); return; }
    if (selectedTpl && selectedTpl.type !== type) setType(selectedTpl.type);
  }, [value]); // eslint-disable-line react-hooks/exhaustive-deps

  const doImport = async (file: File) => {
    setImporting(true);
    try {
      const res = await importTemplate(file);
      message.success(res.missingSkills?.length
        ? `模板已导入，但引用了 ${res.missingSkills.length} 个当前环境不存在的技能：${res.missingSkills.join('、')}，选用时需重新选择`
        : '模板已导入');
      await loadTemplates();
    } catch (err: any) {
      message.error(err?.response?.data?.error || err?.message || '导入失败');
    } finally {
      setImporting(false);
    }
  };

  const doDelete = async (tpl: AgentTemplateSummary) => {
    try {
      await deleteTemplate(tpl.id);
      message.success('已删除模板');
      if (value === 'user:' + tpl.id) onChange(null);
      await loadTemplates();
    } catch (err: any) {
      message.error(err?.response?.data?.error || err?.message || '删除失败');
    }
  };

  const doExport = async (tpl: AgentTemplateSummary) => {
    try {
      const name = (tpl.templateName || 'agent-template').replace(/[\\/:*?"<>|]/g, '-');
      await exportTemplate(tpl.id, `${name}.agent-template.json`);
    } catch (err: any) {
      message.error(err?.response?.data?.error || err?.message || '导出失败');
    }
  };

  const tpls = TPL_META.filter((t) => t.type === type);

  return (
    <div style={{ padding: '4px 0 8px' }}>
      <div style={{ display: 'flex', gap: 16, alignItems: 'flex-start' }}>
        {/* 左：类型页签 + 模板卡网格 */}
        <div style={{ flex: 1, minWidth: 0 }}>
          <Tabs
            activeKey={type}
            onChange={(k) => {
              setType(k as TplTab);
              // 切换类型时，若当前选中项不属于该页签则取消选中（内置模板按 type，用户模板按 'user:' 前缀；blank 两内置页签共享不清）
              const isUserSelected = !!value && value.startsWith('user:');
              if (k === 'user') {
                if (!isUserSelected) onChange(null);
              } else if (isUserSelected || (selectedTpl && selectedTpl.type !== k)) {
                onChange(null);
              }
            }}
            items={TYPE_TABS.map((t) => ({
              key: t.key,
              label: (
                <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                  {t.key === 'fixed'
                    ? <FileTextOutlined style={{ color: SEM.primary }} />
                    : t.key === 'fill'
                      // FRC UI A02：起点分类图标统一青绿（原填空型橙色）
                      ? <FormOutlined style={{ color: SEM.primary }} />
                      : <UploadOutlined style={{ color: 'var(--sem-text-tertiary)' }} />}
                  <span>{t.label}</span>
                  <span style={{
                    fontSize: 11, background: SEM.divider, borderRadius: 980,
                    padding: '0 7px', lineHeight: '16px', color: SEM.textSecondary,
                  }}>{t.key === 'user' ? userTemplates.length : TPL_META.filter((x) => x.type === t.key).length}</span>
                </span>
              ),
            }))}
          />
          <div style={{ margin: '0 0 12px', fontSize: 12.5, color: SEM.textSecondary, display: 'flex', alignItems: 'center', gap: 12 }}>
            {type === 'user'
              ? <span>从已发布的框架构建智能体派生的模板，可导入 / 导出 / 复用为起点</span>
              : <span>{TPL_TYPE_DESC[type]}</span>}
            {type === 'user' && (
              <Upload
                accept=".json,application/json"
                showUploadList={false}
                beforeUpload={(file) => { void doImport(file); return false; }}
              >
                <Button size="small" icon={<UploadOutlined />} loading={importing}>导入模板</Button>
              </Upload>
            )}
          </div>

          {type === 'user' ? (
            <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fill, minmax(232px, 1fr))', gap: 14 }}>
              {loadingTpl ? (
                <div style={{ gridColumn: '1 / -1', textAlign: 'center', padding: 40 }}><Spin /></div>
              ) : userTemplates.length === 0 ? (
                <div style={{ gridColumn: '1 / -1' }}>
                  <Empty description="暂无模板。可在「智能体列表」把已发布的智能体标记为模板，或点右上角「导入模板」上传文件" />
                </div>
              ) : userTemplates.map((t) => {
                const chn = userTplChapters(t);
                const active = value === 'user:' + t.id;
                return (
                  <div
                    key={t.id}
                    onClick={() => onChange('user:' + t.id)}
                    style={{
                      background: '#fff', border: `1px solid ${active ? SEM.primary : 'var(--sem-border)'}`, borderRadius: 12,
                      padding: 12, cursor: 'pointer', transition: '.15s',
                      boxShadow: active ? `0 0 0 2px ${SEM.primaryRing}` : 'none',
                    }}
                  >
                    <CardThumb icon={<FileTextOutlined />} />
                    <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginTop: 10 }}>
                      <span style={{ fontWeight: 600, fontSize: 13.5, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{t.templateName}</span>
                      <Tag color="purple" style={{ marginInlineEnd: 0, flexShrink: 0 }}>v{t.version}</Tag>
                    </div>
                    <div style={{ fontSize: 12, color: SEM.textSecondary, marginTop: 4, lineHeight: 1.6, height: 38, overflow: 'hidden' }}>
                      {chn.slice(0, 3).join(' · ') || '（无章节）'}
                    </div>
                    <div style={{ fontSize: 11.5, color: SEM.textQuaternary, marginTop: 4 }}>{chn.length} 个章节</div>
                  </div>
                );
              })}
            </div>
          ) : (
            <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fill, minmax(232px, 1fr))', gap: 14 }}>
              {tpls.map((t) => {
                const chn = t.batches.reduce((s, b) => s + b.chapters.length, 0);
                const active = t.key === value;
                return (
                  <div
                    key={t.key}
                    onClick={() => onChange(t.key)}
                    style={{
                      background: '#fff', border: `1px solid ${active ? SEM.primary : 'var(--sem-border)'}`, borderRadius: 12,
                      padding: 12, cursor: 'pointer', transition: '.15s',
                      boxShadow: active ? `0 0 0 2px ${SEM.primaryRing}` : 'none',
                    }}
                  >
                    <CardThumb icon={TPL_ICON[t.key] || TYPE_FALLBACK_ICON[t.type]} />
                    <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginTop: 10 }}>
                      <span style={{ fontWeight: 600, fontSize: 13.5, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{t.key}</span>
                      <Tag color={t.type === 'fill' ? 'orange' : 'blue'} style={{ marginInlineEnd: 0, flexShrink: 0 }}>
                        {t.type === 'fill' ? '填空型' : '固定型'}
                      </Tag>
                    </div>
                    <div style={{ fontSize: 12, color: SEM.textSecondary, marginTop: 4, lineHeight: 1.6, height: 38, overflow: 'hidden' }}>{t.brief}</div>
                    <div style={{ fontSize: 11.5, color: SEM.textQuaternary, marginTop: 4 }}>{chn} 个章节 · {t.batches.length} 批次</div>
                  </div>
                );
              })}

              {/* 幽灵卡：从空白开始 */}
              <div
                onClick={() => onChange('blank')}
                style={{
                  display: 'flex', flexDirection: 'column', alignItems: 'center', justifyContent: 'center', gap: 6,
                  border: `1.5px dashed ${value === 'blank' ? SEM.primary : 'var(--sem-border)'}`,
                  borderRadius: 12, padding: 24, cursor: 'pointer', transition: '.15s',
                  background: value === 'blank' ? SEM.primarySoft : 'transparent',
                  minHeight: 190,
                }}
              >
                <PlusOutlined style={{ fontSize: 20, color: value === 'blank' ? SEM.primary : SEM.textTertiary }} />
                <span style={{ fontWeight: 600, fontSize: 13.5, color: value === 'blank' ? SEM.primary : SEM.textSecondary }}>从空白开始</span>
                <span style={{ fontSize: 12, color: SEM.textTertiary }}>逐章添加章节与技能</span>
              </div>
            </div>
          )}
        </div>

        {/* 右：选中详情（sticky）；空态不渲染、左侧画廊全宽（原 Empty 占位卡纯属多余，选中即现详情） */}
        {(selectedTpl || selectedUserTpl || value === 'blank') && (
        <div style={{ width: 360, flexShrink: 0, position: 'sticky', top: 16 }}>
          {selectedTpl ? (
            <div style={{ background: '#fff', border: `1px solid ${SEM.border}`, borderRadius: 12, overflow: 'hidden' }}>
              <div style={{ padding: '14px 18px', borderBottom: `1px solid ${SEM.border}`, fontWeight: 600, fontSize: 14 }}>
                {selectedTpl.key} · {selectedTpl.type === 'fill' ? '章节结构与填空变量' : '章节结构'}
              </div>
              <div style={{ padding: '4px 18px 14px' }}>
                {selectedTpl.batches.flatMap((b) => b.chapters).map((c, i) => (
                  <div key={i}>
                    <div style={{ display: 'flex', alignItems: 'baseline', gap: 10, padding: '11.5px 0', borderBottom: `1px solid ${SEM.divider}` }}>
                      <span style={{ fontSize: 12, color: SEM.textQuaternary, flexShrink: 0 }}>第{'一二三四五六七八九十'[i] || i + 1}章</span>
                      <span style={{ fontSize: 14, fontWeight: 600, flexShrink: 0 }}>{c.name}</span>
                      <span style={{ flex: 1, fontSize: 12.5, color: SEM.textSecondary, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{c.desc}</span>
                    </div>
                    {selectedTpl.type === 'fill' && c.vars && c.vars.length > 0 && (
                      <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap', padding: '6px 0 12px 42px', borderBottom: `1px solid ${SEM.divider}` }}>
                        <span style={{ fontSize: 11.5, color: SEM.textQuaternary, flexShrink: 0 }}>填空变量</span>
                        {c.vars.map((v) => (
                          <Tag key={v} style={{ borderRadius: 980, paddingInline: 10 }}>{`{${v}}`}</Tag>
                        ))}
                      </div>
                    )}
                  </div>
                ))}
                {selectedTpl.type === 'fixed' && (
                  <div style={{ fontSize: 12.5, color: SEM.textSecondary, padding: '10px 0 2px' }}>
                    大纲固定型：章节结构即最终报告目录，AI 按既定大纲逐章撰写。
                  </div>
                )}
              </div>
            </div>
          ) : selectedUserTpl ? (
            <div style={{ background: '#fff', border: `1px solid ${SEM.border}`, borderRadius: 12, overflow: 'hidden' }}>
              <div style={{ padding: '14px 18px', borderBottom: `1px solid ${SEM.border}`, fontWeight: 600, fontSize: 14 }}>
                {selectedUserTpl.templateName} · 章节结构
              </div>
              <div style={{ padding: '4px 18px 14px' }}>
                {userTplChapters(selectedUserTpl).map((c, i) => (
                  <div key={i} style={{ display: 'flex', alignItems: 'baseline', gap: 10, padding: '11.5px 0', borderBottom: `1px solid ${SEM.divider}` }}>
                    <span style={{ fontSize: 12, color: SEM.textQuaternary, flexShrink: 0 }}>第{'一二三四五六七八九十'[i] || i + 1}章</span>
                    <span style={{ fontSize: 14, fontWeight: 600 }}>{c}</span>
                  </div>
                ))}
                <div style={{ fontSize: 12.5, color: SEM.textSecondary, padding: '10px 0 2px' }}>
                  版本 v{selectedUserTpl.version} · 选用后进入编排工作台，可继续调整后发布为新的智能体。
                </div>
              </div>
              <div style={{ padding: '10px 18px 14px', borderTop: `1px solid ${SEM.border}`, display: 'flex', gap: 8 }}>
                <Button size="small" icon={<DownloadOutlined />} onClick={() => doExport(selectedUserTpl)}>导出</Button>
                <Popconfirm
                  title="删除该模板"
                  description="仅删除模板快照，不影响源智能体。"
                  okText="删除" okType="danger" cancelText="取消"
                  onConfirm={() => doDelete(selectedUserTpl)}
                >
                  <Button size="small" danger icon={<DeleteOutlined />}>删除</Button>
                </Popconfirm>
              </div>
            </div>
          ) : (
            <div style={{ background: SEM.primaryWash, borderRadius: 12, padding: '14px 18px', fontSize: 13, lineHeight: 1.8 }}>
              <div style={{ fontWeight: 600, marginBottom: 4 }}>从空白开始</div>
              下一步将进入<b>编排工作台</b>：先命名智能体，再逐章添加章节、选择写作技能、配置数据源。
              若尚未创建写作技能或知识库，可随时在顶部「资源准备」中补充（不影响当前流程）。
            </div>
          )}
        </div>
        )}
      </div>
    </div>
  );
}
