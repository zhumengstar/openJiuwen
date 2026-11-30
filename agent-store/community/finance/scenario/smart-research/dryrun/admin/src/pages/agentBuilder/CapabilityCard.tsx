import { useEffect, useState } from 'react';
import type { ReactNode } from 'react';
import { Alert, Button, Checkbox, Input, message, Radio, Select, Switch, Tag } from 'antd';
import { CheckCircleFilled, CloseOutlined, DeleteOutlined, DownOutlined, PlusOutlined, UpOutlined } from '@ant-design/icons';
import type { KnowledgeBase, McpService, SkillItem, DatabaseStatus } from '../../types';
import type { CapabilityState, RetrievalChannel } from './types';
import { getPlatformCaps } from '../../services/agentBuilderApi';
import type { SearchProviderCap } from '../../services/agentBuilderApi';
import {
  ARBITRATION_AUTHORITY, ARBITRATION_SORTS, ARBITRATION_STRATEGIES,
  PLATFORM_DB_KEY,
  RETRIEVAL_CHANNELS, TRACE_MAP, TRUSTED_SITE_GROUPS, TRUSTED_SITE_OPTIONS,
  arbitrationSortsOf, arbitrationStrategyOf, classifyMcp, qualitySkillCandidates,
} from './capabilities';
import type { TrustedSite } from './capabilities';

/** 从 jdbc url 解析库名；失败回落 dbProduct。 */
function dbNameFromStatus(db: DatabaseStatus): string {
  const m = /\/([^/?]+)(\?|$)/.exec(db.url || '');
  return m?.[1] || db.dbProduct || 'MySQL';
}

/**
 * 高级配置 · 扩展能力（与 SDK 能力对齐），节顺序固定：
 * 数据源与检索（渠道勾选 + 子菜单勾选具体资源，至少勾选一项，强校验）→ 多源仲裁 →
 * 可信网站白名单（候选列表可增删：行内添加 + 点击即删）→ 溯源（开关控制，方式由检索渠道自动派生）→
 * 质检（开关 = 工具注册门；技能绑定 → def.commonSkills 注入协调层）→ 可解释性 → 评分。
 */

interface Props {
  cap: CapabilityState;
  kbs: KnowledgeBase[];
  kbNames: string[];
  mcpNames: string[];
  mcps: McpService[];
  skills: SkillItem[];              // 全部 published 技能（质检区候选过滤用）
  qualitySkill?: string;            // 质检技能绑定（WizardState.qualitySkill）
  onQualitySkillChange: (name?: string) => void;
  dbStatus?: DatabaseStatus;  // 系统数据库连接状态（非 MCP）；connected 时在「MCP 数据库」子菜单展示
  trustedOptions: TrustedSite[];       // 可信网站候选列表（可增删，编辑态在 WizardState）
  onTrustedOptionsChange: (sites: TrustedSite[]) => void;
  onChange: (cap: CapabilityState) => void;
  onToggleKb: (name: string) => void;
  /** 清空全部已选公共 KB(取消 rag 渠道时由 toggleChannel 调用;父层 patch({kbNames:[]})) */
  onClearKbs: () => void;
  onToggleMcp: (name: string) => void;
}

function SectionTitle({ title, hint, required }: { title: string; hint?: string; required?: boolean }) {
  return (
    <div style={{ display: 'flex', alignItems: 'baseline', gap: 8, margin: '14px 0 6px' }}>
      <span style={{ fontWeight: 600, fontSize: 13.5 }}>
        {required && <span style={{ color: 'var(--sem-error)', marginRight: 4 }}>*</span>}
        {title}
      </span>
      {hint && <span style={{ fontSize: 12, color: 'var(--sem-text-tertiary)' }}>{hint}</span>}
    </div>
  );
}

/** 渠道子菜单资源行（原 DataSourceCard PickRow 风格：选中蓝框 + ✓，附类型 Tag）。 */
function PickRow({ selected, title, tag, desc, onClick }: {
  selected: boolean; title: string; tag?: ReactNode; desc?: string; onClick: () => void;
}) {
  return (
    <div
      onClick={onClick}
      style={{
        display: 'flex', alignItems: 'center', gap: 10, padding: '7px 10px', marginBottom: 6,
        borderRadius: 8, border: `1px solid ${selected ? 'var(--sem-primary)' : 'var(--sem-border)'}`,
        background: selected ? 'rgba(23,107,117,.05)' : '#fff', cursor: 'pointer', transition: '.15s',
      }}
    >
      {selected
        ? <CheckCircleFilled style={{ color: 'var(--sem-primary)', fontSize: 16, flexShrink: 0 }} />
        : <span style={{ width: 14, height: 14, borderRadius: '50%', border: '1.5px solid #c7c7cc', flexShrink: 0 }} />}
      <span style={{ fontWeight: 500, fontSize: 13, flexShrink: 0 }}>{title}</span>
      {tag}
      <span style={{ flex: 1, fontSize: 12, color: 'var(--sem-text-tertiary)', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{desc}</span>
    </div>
  );
}

/** 可信网站行：hover 显现删除图标，点击即删（低风险操作，免二次确认）。 */
function SiteRow({ site, checked, onToggle, onRemove }: {
  site: TrustedSite; checked: boolean; onToggle: (checked: boolean) => void; onRemove: () => void;
}) {
  const [hover, setHover] = useState(false);
  return (
    <div
      onMouseEnter={() => setHover(true)}
      onMouseLeave={() => setHover(false)}
      style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 4, borderRadius: 6, padding: '2px 4px', background: hover ? 'var(--sem-band-bg)' : 'transparent' }}
    >
      <Checkbox checked={checked} onChange={(e) => onToggle(e.target.checked)} style={{ marginLeft: 0, flex: 1 }}>
        {site.name}
        <span style={{ fontSize: 11.5, color: 'var(--sem-text-tertiary)', marginLeft: 4 }}>{site.domain}</span>
      </Checkbox>
      <Button
        size="small" type="text" danger icon={<DeleteOutlined />}
        onClick={onRemove}
        style={{ visibility: hover ? 'visible' : 'hidden' }}
      />
    </div>
  );
}

export default function CapabilityCard({
  cap, kbs, kbNames, mcpNames, mcps, skills, qualitySkill, onQualitySkillChange, dbStatus,
  trustedOptions, onTrustedOptionsChange, onChange, onToggleKb, onClearKbs, onToggleMcp,
}: Props) {
  const Divider = () => <div style={{ borderTop: '1px solid var(--sem-divider)', margin: '12px 0' }} />;
  const patchCap = (p: Partial<CapabilityState>) => onChange({ ...cap, ...p });

  // 检索源目录（lead /api/platform-caps 聚合 fin-mcp-server /sources）：「检索引擎」下拉数据。
  // 拉取失败/旧 jar 无此键 → 空数组（下拉降级提示，不阻塞编排）；新源按协议接入后自动出现。
  const [searchProviders, setSearchProviders] = useState<SearchProviderCap[]>([]);
  useEffect(() => {
    let alive = true;
    getPlatformCaps()
      .then((caps) => { if (alive) setSearchProviders(caps.searchProviders || []); })
      .catch(() => { /* 源目录不可用：下拉降级，保持默认源语义 */ });
    return () => { alive = false; };
  }, []);

  const toggleChannel = (key: RetrievalChannel, checked: boolean) => {
    patchCap({ retrieval: checked ? [...cap.retrieval, key] : cap.retrieval.filter((c) => c !== key) });
    // 取消 RAG 渠道时同步清空已选公共 KB:KB 选择子菜单随勾选隐藏,kbNames 残留不可见
    // → def.kb stale(先勾 rag 选 KB、后改勾仅 mcp-database 再发布)→ 公共 KB 照发,
    // DB 拉取型场景空召回拒绝写作(审计实证)。后端 agentKbNamesFromDef 已加同口径门兜底。
    if (key === 'rag' && !checked && kbNames.length > 0) {
      onClearKbs();
      message.warning('已取消「RAG 知识库」渠道，已选知识库一并清空（重新勾选后需重新选择）');
    }
  };

  // 仲裁规则编辑（值域与后端 ArbitrationRules.from 对齐）：策略单选替换、排序多选按数组序取首
  const setArbitrationStrategy = (key: string) => {
    const sorts = arbitrationSortsOf(cap.arbitration);
    patchCap({ arbitration: [key, ...sorts] });
  };
  const toggleArbitrationSort = (key: string, checked: boolean) => {
    patchCap({ arbitration: checked ? [...cap.arbitration, key] : cap.arbitration.filter((a) => a !== key) });
  };

  // 质检技能候选：关键词过滤 + 回灌保底（已绑值不在候选时追加，防止历史 def 回灌后在下拉中"消失"）
  const qcCandidates = qualitySkillCandidates(skills);
  const qcOptions = qualitySkill && !qcCandidates.some((s) => s.name === qualitySkill)
    ? [...qcCandidates, { name: qualitySkill, description: '' }]
    : qcCandidates;

  const onTrustedChange = (domain: string, checked: boolean) => {
    patchCap({ trustedSites: checked ? [...cap.trustedSites, domain] : cap.trustedSites.filter((d) => d !== domain) });
  };

  /** 删除候选站点：点击即删；若已勾选，同步移出白名单 */
  const removeSite = (domain: string) => {
    onTrustedOptionsChange(trustedOptions.filter((s) => s.domain !== domain));
    if (cap.trustedSites.includes(domain)) {
      patchCap({ trustedSites: cap.trustedSites.filter((d) => d !== domain) });
    }
    message.success('已删除，可重新添加');
  };

  // 添加站点：行内展开输入行（名称可空默认取域名，域名必填去重；Enter 确认 / Esc 取消）
  const [adding, setAdding] = useState(false);
  const [addName, setAddName] = useState('');
  const [addDomain, setAddDomain] = useState('');
  const dupDomain = trustedOptions.some((s) => s.domain === addDomain.trim() && addDomain.trim() !== '');
  const resetAdd = () => { setAdding(false); setAddName(''); setAddDomain(''); };
  const confirmAdd = () => {
    const domain = addDomain.trim();
    if (!domain || dupDomain) return;
    onTrustedOptionsChange([...trustedOptions, { name: addName.trim() || domain, domain }]);
    patchCap({ trustedSites: [...cap.trustedSites, domain] }); // 新站点自动勾选（即加入白名单）
    resetAdd();
  };

  // 候选列表折叠：收起只显示已勾选（含自定义站点），展开显示全量分组（自定义站点归入「自定义」组）
  const [expanded, setExpanded] = useState(false);
  const constDomains = new Set(TRUSTED_SITE_OPTIONS.map((s) => s.domain));
  const customSites = trustedOptions.filter((s) => !constDomains.has(s.domain));
  const allGroups: { label: string; sites: TrustedSite[] }[] = [
    ...TRUSTED_SITE_GROUPS,
    ...(customSites.length > 0 ? [{ label: '自定义', sites: customSites }] : []),
  ];
  const displayGroups = expanded
    ? allGroups
    : allGroups
        .map((g) => ({ ...g, sites: g.sites.filter((s) => cap.trustedSites.includes(s.domain)) }))
        .filter((g) => g.sites.length > 0);

  return (
    <div>
      {/* 1. 数据源与检索：渠道勾选后子菜单选具体资源，一一对应；至少勾选一项（发布确认「数据源·修改」跳转锚点 ob-data） */}
      <div id="ob-data">
        <SectionTitle title="数据源与检索" required hint="声明启用的数据源和检索渠道（至少勾选一项）" />
        {RETRIEVAL_CHANNELS.map((ch) => {
          const checked = cap.retrieval.includes(ch.key);
          const cat = ch.key === 'mcp-database' ? 'database' as const
            : ch.key === 'mcp-websearch' ? 'websearch' as const : 'api' as const;
          const channelMcps = ch.key === 'rag' ? [] : mcps.filter((m) => classifyMcp(m) === cat);
          return (
            <div key={ch.key} style={{ marginBottom: 10 }}>
              <Checkbox checked={checked} onChange={(e) => toggleChannel(ch.key, e.target.checked)}>
                {ch.label}
                <span style={{ fontSize: 12, color: 'var(--sem-text-tertiary)', marginLeft: 6 }}>{ch.desc}</span>
              </Checkbox>
              {checked && (
                <div style={{ margin: '6px 0 0 24px' }}>
                  {ch.key === 'rag' ? (
                    kbs.length === 0 ? (
                      <div style={{ fontSize: 12, color: 'var(--sem-text-tertiary)' }}>暂无可用知识库，可在「资源管理 → 知识库」中创建。</div>
                    ) : (
                      kbs.map((k) => (
                        <PickRow
                          key={k.id}
                          selected={kbNames.includes(k.name)}
                          title={k.name}
                          tag={<Tag style={{ marginInlineEnd: 0, flexShrink: 0, fontSize: 11, lineHeight: '16px', paddingInline: 6 }}>{k.storeType}</Tag>}
                          desc={k.docCount != null ? `${k.docCount} 篇文档${k.description ? ` · ${k.description}` : ''}` : k.description}
                          onClick={() => onToggleKb(k.name)}
                        />
                      ))
                    )
                  ) : channelMcps.length === 0 ? (
                    dbStatus?.connected && dbStatus.mode === 'mysql' ? (
                      <>
                        <PickRow
                          key={PLATFORM_DB_KEY}
                          selected={mcpNames.includes(PLATFORM_DB_KEY)}
                          title={dbNameFromStatus(dbStatus)}
                          tag={<Tag style={{ marginInlineEnd: 0, flexShrink: 0, fontSize: 11, lineHeight: '16px', paddingInline: 6 }}>系统数据库</Tag>}
                          desc={`${dbStatus.dbProduct || 'MySQL'} · 后端直连（非 MCP 协议）`}
                          onClick={() => onToggleMcp(PLATFORM_DB_KEY)}
                        />
                        <div style={{ fontSize: 11, color: 'var(--sem-text-tertiary)', marginTop: 2 }}>
                          走 REST /api/citations 直查 JDBC，不依赖 MCP 握手；勾选仅作为渠道门控信号。
                        </div>
                      </>
                    ) : (
                      <div style={{ fontSize: 12, color: 'var(--sem-text-tertiary)' }}>暂无此类 MCP 服务，可在「资源管理 → MCP 服务」中登记。</div>
                    )
                  ) : (
                    channelMcps.map((m) => (
                      <PickRow
                        key={m.name}
                        selected={mcpNames.includes(m.name)}
                        title={m.name}
                        tag={<Tag style={{ marginInlineEnd: 0, flexShrink: 0, fontSize: 11, lineHeight: '16px', paddingInline: 6 }}>{m.transport}</Tag>}
                        desc={m.description || m.url}
                        onClick={() => onToggleMcp(m.name)}
                      />
                    ))
                  )}
                </div>
              )}
            </div>
          );
        })}
        {cap.retrieval.length === 0 && (
          <div style={{ fontSize: 12, color: 'var(--sem-error)', marginBottom: 6 }}>请至少勾选一个检索渠道</div>
        )}
        {/* 检索引擎定向（search_provider 能力）：勾选网页搜索渠道后可选源；未选 = 平台默认源。
            白名单/溯源/熔断随所选源自动生效（治理链源无关），无需额外配置 */}
        {cap.retrieval.includes('mcp-websearch') && (
          <div style={{ margin: '6px 0 0 24px' }}>
            <div style={{ fontSize: 12, fontWeight: 500, marginBottom: 4 }}>
              检索引擎
              <span style={{ fontWeight: 400, color: 'var(--sem-text-tertiary)', marginLeft: 6 }}>选定网页搜索使用的源；未选择 = 平台默认源</span>
            </div>
            <Select
              size="small"
              style={{ width: 280 }}
              allowClear
              placeholder="平台默认源"
              value={cap.searchProvider}
              onChange={(v) => patchCap({ searchProvider: v })}
              options={searchProviders.map((p) => ({
                value: p.name,
                label: `${p.name}${p.domains ? '（支持事前定向）' : '（事后过滤兜底）'}`,
              }))}
            />
            {searchProviders.length === 0 && (
              <div style={{ fontSize: 11, color: 'var(--sem-text-tertiary)', marginTop: 2 }}>
                源列表暂不可用（平台默认源可用）；新源接入后自动出现在此下拉。
              </div>
            )}
            <div style={{ fontSize: 11, color: 'var(--sem-text-tertiary)', marginTop: 2 }}>
              新会话生效；白名单/溯源/熔断随所选源自动生效，无需额外配置。
            </div>
          </div>
        )}
        <div style={{ fontSize: 12, color: 'var(--sem-text-tertiary)', lineHeight: 1.7 }}>
          运行时会合并注册中心全部健康 MCP 服务与岗位绑定的知识库，此处勾选作为该智能体的推荐组合与兜底。
        </div>
      </div>

      <Divider />

      {/* 2. 多源仲裁：父项启用 → 策略 Radio 三选一 + 平局排序 Checkbox + 权威等级固定文案。
          未启用 = LLM 自主取用降级语义（冲突仍检测、仍写事件日志，材料不标记） */}
      <SectionTitle title="多源仲裁" hint="多渠道检索结果冲突时按权威等级与规则仲裁取舍；冲突始终写入事件日志可审计" />
      <Checkbox
        checked={cap.arbitration.length > 0}
        onChange={(e) => patchCap({ arbitration: e.target.checked ? ['prefer_authority', 'credibility'] : [] })}
      >
        启用多源仲裁
      </Checkbox>
      {cap.arbitration.length > 0 && (
        <div style={{ margin: '6px 0 0 24px' }}>
          <div style={{ fontSize: 12, fontWeight: 500, marginBottom: 4 }}>冲突处理策略</div>
          <div style={{ fontSize: 12, color: 'var(--sem-warning)', marginBottom: 6, lineHeight: 1.7 }}>
            推荐默认「自动取权威 + 可信度平局」（勾选启用时已预选）：落败值不入正文保持数值干净，冲突事件留痕可审计，质检复核兜底；监管审计重场景可改「标记存疑」保留冲突全程可见。
          </div>
          <Radio.Group
            value={arbitrationStrategyOf(cap.arbitration)}
            onChange={(e) => setArbitrationStrategy(e.target.value)}
          >
            {ARBITRATION_STRATEGIES.map((s) => (
              <div key={s.key} style={{ marginBottom: 2 }}>
                <Radio value={s.key}>
                  {s.label}
                  <span style={{ fontSize: 12, color: 'var(--sem-text-tertiary)', marginLeft: 6 }}>{s.desc}</span>
                </Radio>
              </div>
            ))}
          </Radio.Group>
          <div style={{ fontSize: 12, fontWeight: 500, margin: '8px 0 4px' }}>
            平局排序
            <span style={{ fontWeight: 400, color: 'var(--sem-text-tertiary)', marginLeft: 6 }}>同权威等级内适用；多个勾选按先后取首个生效；推荐可信度（配 source_credibility 档位表生效，未配置时按先入保序）</span>
          </div>
          {ARBITRATION_SORTS.map((s) => (
            <Checkbox
              key={s.key}
              checked={cap.arbitration.includes(s.key)}
              onChange={(e) => toggleArbitrationSort(s.key, e.target.checked)}
              style={{ display: 'flex', alignItems: 'flex-start', marginBottom: 2, marginLeft: 0, whiteSpace: 'nowrap' }}
            >
              {s.label}
              <span style={{ fontSize: 12, color: 'var(--sem-text-tertiary)', marginLeft: 6 }}>{s.desc}</span>
            </Checkbox>
          ))}
          <div style={{ fontSize: 12, color: 'var(--sem-text-tertiary)', marginTop: 8, lineHeight: 1.7 }}>
            权威等级固定不可配：{ARBITRATION_AUTHORITY}。
          </div>
        </div>
      )}

      <Divider />

      {/* 3. 可信网站：候选列表可增删（行内添加 + 点击即删），勾选进白名单（未勾 = 不启用）。
          默认收起只显示已勾选，展开显示全量分组（30 个候选按信源类型分组） */}
      <SectionTitle title="可信网站" hint="勾选白名单后，网页搜索渠道仅在白名单站点内检索（信源收口）；未勾选 = 不启用" />
      <div>
        {displayGroups.length === 0 && (
          <div style={{ fontSize: 12, color: 'var(--sem-text-tertiary)', margin: '2px 0 4px' }}>
            尚未勾选任何站点——展开候选列表勾选后生效。
          </div>
        )}
        {displayGroups.map((g) => (
          <div key={g.label} style={expanded ? { marginBottom: 8 } : undefined}>
            {expanded && (
              <div style={{ fontSize: 11.5, color: 'var(--sem-text-tertiary)', fontWeight: 500, margin: '4px 0 2px' }}>{g.label}</div>
            )}
            {g.sites.map((s) => (
              <SiteRow
                key={s.domain}
                site={s}
                checked={cap.trustedSites.includes(s.domain)}
                onToggle={(checked) => onTrustedChange(s.domain, checked)}
                onRemove={() => removeSite(s.domain)}
              />
            ))}
          </div>
        ))}
        {adding ? (
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginTop: 6 }}>
            <Input
              size="small" placeholder="站点名称（可空）" value={addName}
              onChange={(e) => setAddName(e.target.value)}
              style={{ width: 160 }}
            />
            <Input
              size="small" placeholder="域名，如 www.example.com" value={addDomain} autoFocus
              onChange={(e) => setAddDomain(e.target.value)}
              onPressEnter={confirmAdd}
              onKeyDown={(e) => { if (e.key === 'Escape') resetAdd(); }}
              status={dupDomain ? 'error' : ''}
              style={{ width: 220 }}
            />
            <Button size="small" type="primary" disabled={!addDomain.trim() || dupDomain} onClick={confirmAdd}>确定</Button>
            <Button size="small" type="text" icon={<CloseOutlined />} onClick={resetAdd} />
          </div>
        ) : (
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginTop: 4 }}>
            <Button size="small" type="dashed" icon={<PlusOutlined />} onClick={() => setAdding(true)}>
              添加站点
            </Button>
            <Button
              size="small" type="text"
              icon={expanded ? <UpOutlined /> : <DownOutlined />}
              onClick={() => setExpanded(!expanded)}
            >
              {expanded ? '收起' : `展开全部候选（${trustedOptions.length} 个）`}
            </Button>
          </div>
        )}
        {adding && dupDomain && <div style={{ fontSize: 12, color: 'var(--sem-error)', marginTop: 4 }}>该域名已存在</div>}
      </div>
      {cap.trustedSites.length > 0 && !cap.retrieval.includes('mcp-websearch') && (
        <div style={{ fontSize: 12, color: 'var(--sem-warning)', margin: '4px 0 0 0' }}>
          已启用白名单，但检索渠道未勾选「MCP 网页搜索」，白名单暂不生效。
        </div>
      )}

      <Divider />

      {/* 4. 溯源：开关控制；开启时溯源方式与检索渠道一一对应，自动派生 */}
      <div style={{ display: 'flex', alignItems: 'center', gap: 8, margin: '14px 0 6px' }}>
        <span style={{ fontWeight: 600, fontSize: 13.5 }}>溯源</span>
        <span style={{ fontSize: 12, color: 'var(--sem-text-tertiary)', flex: 1 }}>溯源方式由检索渠道自动派生，可通过开关启用/停用</span>
        <Switch size="small" checked={cap.traceability} onChange={(v) => patchCap({ traceability: v })} />
      </div>
      {!cap.traceability ? (
        <div style={{ fontSize: 12.5, color: 'var(--sem-text-tertiary)' }}>已关闭，报告不生成溯源信息。</div>
      ) : cap.retrieval.length === 0 ? (
        <div style={{ fontSize: 12.5, color: 'var(--sem-text-tertiary)' }}>未启用检索，无溯源。</div>
      ) : (
        <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
          {cap.retrieval.map((c) => (
            <Tag key={c} style={{ borderRadius: 6, paddingInline: 8 }}>{TRACE_MAP[c].label}</Tag>
          ))}
        </div>
      )}

      <Divider />

      {/* 5. 质检：开关 = 报告级质检工具注册门（check_report_quality）；技能绑定 → def.commonSkills 注入协调层。
          MAJOR1 提示（spec §7）：runner 口径=显式 false 才关——存量 def 缺键时平台默认开启，
          此开关读回已对齐（definition.ts ??true），未勾选即显式关闭（保存恒写 false）。 */}
      <SectionTitle title="质检" hint="勾选后注册报告级质检工具；存量智能体未显式关闭时按平台默认开启；绑定质检技能注入跨章词典与质检机制说明" />
      <Checkbox
        checked={cap.qualityCheck}
        onChange={(e) => {
          const v = e.target.checked;
          // 取消勾选时同步清空质检技能绑定：下拉随勾选隐藏，残留 qualitySkill 会让
          // def.commonSkills 悄悄带上隐藏绑定 → 与 kbNames 清空门同款治理
          if (!v && qualitySkill) {
            onQualitySkillChange(undefined);
            message.warning('已取消勾选「质检」，质检技能绑定一并清空（重新勾选后需重新选择）');
          }
          patchCap({ qualityCheck: v });
        }}
      >
        启用质检
      </Checkbox>
      {cap.qualityCheck && (
        <div style={{ margin: '6px 0 0 24px' }}>
          {qcOptions.length === 0 ? (
            <div style={{ fontSize: 12, color: 'var(--sem-text-tertiary)' }}>暂无质检类技能，可在「资源管理 → 技能管理」中上传。</div>
          ) : (
            <Select
              size="small"
              style={{ width: 320 }}
              placeholder="选择质检技能"
              allowClear
              value={qualitySkill}
              onChange={(v) => onQualitySkillChange(v)}
              options={qcOptions.map((s) => ({ value: s.name, label: s.skillNameCn || s.name }))}
            />
          )}
          {!qualitySkill && (
            <Alert type="warning" showIcon style={{ marginTop: 6 }}
              message="未绑定报告级质检技能：章节级质检工具照常可用。建议绑定报告级质检技能，或确认缺省后继续发布。" />
          )}
        </div>
      )}

      <Divider />

      {/* 6. 可解释性（原思维链）：控制用户端报告页思维链页签显隐 */}
      <SectionTitle title="可解释性" hint="勾选后用户端报告页展示思维链页签（写作推理过程可查看）" />
      <Checkbox
        checked={cap.thoughtChain}
        onChange={(e) => patchCap({ thoughtChain: e.target.checked })}
      >
        启用可解释性
      </Checkbox>

      <Divider />

      {/* 7. 评分：SDK 能力开关（能力清单 §五 rating），勾选=check_report_rating 手动触发可用；
          评分引擎随 framework-rating SDK 内置，无需独立服务 */}
      <SectionTitle title="评分" hint="SDK 能力：勾选后用户发「评一下分」，可对当前会话报告跑 6 维质量评分（评分引擎随 SDK 内置，无需独立服务）" />
      <Checkbox
        checked={cap.rating}
        onChange={(e) => patchCap({ rating: e.target.checked })}
      >
        启用评分
      </Checkbox>
    </div>
  );
}
