import { useEffect, useState } from 'react';
import { Row, Col, message, Card, Empty, Spin, Segmented, Tooltip, Select, Table, Button } from 'antd';
import {
  RobotOutlined, FileTextOutlined, MessageOutlined, ThunderboltOutlined,
  ApiOutlined, ExperimentOutlined, ClockCircleOutlined, DatabaseOutlined, DownloadOutlined,
} from '@ant-design/icons';
import * as XLSX from 'xlsx';
import ReactECharts from 'echarts-for-react';
import PageContainer from '../components/PageContainer';
import { businessAgentRows } from '../utils/agentLedger';
import { fetchAgents } from '../services/agent';
import {
  fetchMcps, fetchSkills, fetchKnowledgeBases, fetchTokenStats, fetchReportStats,
  fetchReportWritingSessions, fetchReportWritingSummary, fetchReportWritingChapters,
} from '../services/resources';
import type {
  AgentEntry, McpService, SkillItem, KnowledgeBase, TokenStats, ReportStats,
  ReportWritingSession, ReportWritingSummary, ReportWritingChapter,
} from '../types';

type TimeRange = 'today' | '7d' | '30d';
const TIME_RANGE_LABEL: Record<TimeRange, string> = { today: '今日', '7d': '近 7 天', '30d': '近 30 天' };

/** 统一卡片样式 */
const cardStyle: React.CSSProperties = {
  background: '#fff', borderRadius: 10, padding: 20,
  border: '1px solid var(--sem-border)', height: '100%',
};
const sectionTitle: React.CSSProperties = {
  fontSize: 15, fontWeight: 600, margin: '0 0 14px', color: '#202A30',
};

export default function Overview() {
  const [agents, setAgents] = useState<AgentEntry[]>([]);
  const [mcps, setMcps] = useState<McpService[]>([]);
  const [skills, setSkills] = useState<SkillItem[]>([]);
  const [kbs, setKbs] = useState<KnowledgeBase[]>([]);
  const [tokenStats, setTokenStats] = useState<TokenStats | null>(null);
  const [reportStats, setReportStats] = useState<ReportStats | null>(null);
  const [rwSessions, setRwSessions] = useState<ReportWritingSession[]>([]);
  const [rwSessionId, setRwSessionId] = useState<string>();
  const [rwSummary, setRwSummary] = useState<ReportWritingSummary | null>(null);
  const [rwChapters, setRwChapters] = useState<ReportWritingChapter[]>([]);
  const [loading, setLoading] = useState(true);
  const [timeRange, setTimeRange] = useState<TimeRange>('7d');

  const load = async () => {
    setLoading(true);
    try {
      const [a, m, s, k, ts, rs, rws] = await Promise.all([
        fetchAgents(), fetchMcps(), fetchSkills(), fetchKnowledgeBases(),
        fetchTokenStats(timeRange), fetchReportStats(timeRange), fetchReportWritingSessions(timeRange),
      ]);
      setAgents(a); setMcps(m); setSkills(s); setKbs(k); setTokenStats(ts); setReportStats(rs); setRwSessions(rws || []);
      if (a.length === 0) message.warning('未拉取到注册的业务智能体');
    } finally { setLoading(false); }
  };

  useEffect(() => { load(); }, [timeRange]);

  // 报告写作全链路统计（report_writing_stats）：选择会话 → 报告级 5 指标 + 章节明细
  const fmtMs = (ms: number) => { const sec = Math.round(ms / 1000); if (sec < 60) return `${sec}s`; return `${Math.floor(sec / 60)}m${sec % 60}s`; };
  const loadRwDetail = async (sid: string) => {
    setRwSessionId(sid);
    try {
      const [sm, ch] = await Promise.all([fetchReportWritingSummary(sid), fetchReportWritingChapters(sid)]);
      setRwSummary(sm); setRwChapters(ch || []);
    } catch { setRwSummary(null); setRwChapters([]); }
  };
  useEffect(() => {
    if (rwSessions.length === 0) { setRwSummary(null); setRwChapters([]); return; }
    // 未选过，或当前选中会话已被时间范围过滤掉 → 回到列表第一项，避免残留上一时间范围的明细
    if (!rwSessionId || !rwSessions.some((s) => s.sessionId === rwSessionId)) {
      loadRwDetail(rwSessions[0].sessionId);
    }
  }, [rwSessions]);
  const rwKpis = rwSummary ? [
    { label: 'Token 总消耗', value: rwSummary.totalTokens.toLocaleString(), color: '#176B75' },
    { label: '总用时', value: fmtMs(rwSummary.totalDurationMs), color: '#176B75' },
    { label: '轮次（模型调用）', value: rwSummary.modelCalls.toLocaleString(), color: '#176B75' },
    { label: '大模型推理耗时', value: fmtMs(rwSummary.modelDurationMs), color: '#176B75' },
    { label: '工具调用', value: `${rwSummary.toolCalls} 次 / ${fmtMs(rwSummary.toolDurationMs)}`, color: '#176B75' },
  ] : [];
  const rwColumns = [
    { title: '章节', dataIndex: 'chapterName', render: (v: string | undefined, r: ReportWritingChapter) => v || `ch${r.chapterNum}` },
    { title: '模型', dataIndex: 'model', render: (v: string | undefined) => v || '—' },
    { title: 'Token', dataIndex: 'totalTokens', render: (v: number) => v.toLocaleString() },
    { title: '轮次', dataIndex: 'modelCalls', width: 60 },
    { title: '工具', dataIndex: 'toolCalls', width: 60 },
    { title: '推理耗时', dataIndex: 'modelDurationMs', render: (v: number) => fmtMs(v) },
    { title: '工具耗时', dataIndex: 'toolDurationMs', render: (v: number) => fmtMs(v) },
    { title: '总耗时', dataIndex: 'totalDurationMs', render: (v: number) => fmtMs(v) },
  ];

  // 导出 Excel：Sheet1 报告概览 + Sheet2 章节明细 + Sheet3 统计口径说明（给领导直接看）
  const exportRwExcel = () => {
    if (!rwSessionId || !rwSummary) { message.warning('请先选择报告会话'); return; }
    const session = rwSessions.find((s) => s.sessionId === rwSessionId);
    const title = session?.title || rwSessionId.slice(0, 22);
    const wb = XLSX.utils.book_new();

    XLSX.utils.book_append_sheet(wb, XLSX.utils.aoa_to_sheet([
      ['报告写作统计（全链路）', ''],
      ['报告标题', session?.title || '（无标题）'],
      ['会话 ID', rwSessionId],
      ['主模型', rwSummary.model || '—'],
      ['Token 总消耗（含思考）', rwSummary.totalTokens.toLocaleString()],
      ['输入 token', rwSummary.promptTokens.toLocaleString()],
      ['输出 token', rwSummary.completionTokens.toLocaleString()],
      ['推理 token', rwSummary.reasoningTokens.toLocaleString()],
      ['总用时', fmtMs(rwSummary.totalDurationMs)],
      ['轮次（模型调用数）', rwSummary.modelCalls.toLocaleString()],
      ['大模型推理总耗时', fmtMs(rwSummary.modelDurationMs)],
      ['工具调用', `${rwSummary.toolCalls} 次 / ${fmtMs(rwSummary.toolDurationMs)}`],
      [],
      ['说明', '数据来源 report_writing_stats（章节写手+取材收集器的 ReAct 会话打点，报告级按会话聚合）'],
    ]), '报告概览');

    const chapterRows = (rwChapters || []).map((c) => ({
      '章节': c.chapterName || `ch${c.chapterNum}`,
      '模型': c.model || '—',
      'Token': c.totalTokens,
      '轮次': c.modelCalls,
      '工具次数': c.toolCalls,
      '推理耗时(s)': Math.round(c.modelDurationMs / 1000),
      '工具耗时(s)': Math.round(c.toolDurationMs / 1000),
      '总耗时(s)': Math.round(c.totalDurationMs / 1000),
    }));
    XLSX.utils.book_append_sheet(wb, XLSX.utils.json_to_sheet(chapterRows), '章节明细');

    XLSX.utils.book_append_sheet(wb, XLSX.utils.aoa_to_sheet([
      ['统计口径说明（2026-09-12）', ''],
      ['指标', '口径'],
      ['Token（含思考）', '每次模型调用的完整 usage：afterModelCall 在流式消费完后取，每轮一次，不被 SSE 分块放大'],
      ['轮次', '模型调用次数（1 次 afterModelCall = 1 轮）'],
      ['大模型推理耗时', 'beforeModelCall → afterModelCall 墙钟差累加（含网络+生成，每轮一次）'],
      ['工具调用/耗时', 'beforeToolCall → afterToolCall，覆盖全部工具（KB/联网/MCP），一次调用计一次'],
      ['总用时', '本次写操作开始 → 落库的墙钟总时长（含内部重试）'],
      ['覆盖范围', '章节写手 + 取材收集器的 ReAct 会话；取材规划器/DeepAgent 协调层的 LLM 调用不计入'],
      ['同会话多次触发', '同一会话多次触发写作会累加到同一报告（报告级=按会话 SUM 该会话所有写操作）'],
      ['推理 token', '直连通道记 0（agent-core 内核限制）；输出 token 已含思维链，成本记账不受影响'],
      ['历史数据', '仅覆盖统计打点上线（2026-09-10）之后生成/重跑的报告'],
    ]), '口径说明');

    XLSX.writeFile(wb, `报告写作统计-${title.replace(/[\\/:*?"<>|]/g, '_').slice(0, 30)}-${new Date().toISOString().slice(0, 10)}.xlsx`);
    message.success('Excel 已导出');
  };

  // 报告生成数 / 报告平均生成时间：conversation 表报告会话维度（deleted=false 且 agentType 非空）。
  // 报告耗时 = 会话首条 user 消息 → 首条长正文 assistant 消息（首条而非末条，避免用户追问/改写拉成跨天）。
  // avgLatency 仍用 AgentEntry（A2A 往返 EMA）—— 仅柱状图参考，不再是业务指标 KPI。
  // 榜单口径由**后端**权威给出（byBusinessAgent：已剥执行角色前缀 + 只含已注册智能体 + 带
  // displayName）。本平台纯 jar 交付、前端客户自研，这套内部记账约定不该推给前端实现。
  // 旧 jar 无该字段时，才回落到本地归集（utils/agentLedger，与后端 BusinessAgentLedger 同源）。
  const knownAgentIds = new Set(agents.map((a) => a.agentId));
  const agentRows: {
    agentId: string; tokens: number; totalCalls: number; successCalls: number; failedCalls: number;
    displayName?: string;
  }[] = tokenStats?.byBusinessAgent?.length
    ? tokenStats.byBusinessAgent
    : businessAgentRows(tokenStats?.byAgent || [], knownAgentIds);
  const agentCallMap = new Map(agentRows.map((a) => [a.agentId, a]));
  const totalCalls = agents.reduce((s, a) => s + (agentCallMap.get(a.agentId)?.totalCalls || 0), 0);
  const totalReports = reportStats?.reportCount || 0;
  const avgDurationMin = reportStats?.avgDurationMin || 0;
  // 报告耗时按 agentType 映射（柱状图用）
  const reportDurMap = new Map((reportStats?.byAgent || []).map((r) => [r.agentType, r]));

  // KPI 分两组：资源统计（不带时间范围）+ 业务指标（带时间范围）
  type Kpi = { icon: React.ReactNode; label: string; value: React.ReactNode; color: string; tip?: string };
  const resourceKpis: Kpi[] = [
    { icon: <RobotOutlined />, label: '业务智能体', value: agents.length, color: '#176B75' },
    { icon: <ApiOutlined />, label: 'MCP 服务', value: mcps.length, color: '#176B75' },
    { icon: <ExperimentOutlined />, label: '技能总数', value: skills.length, color: '#176B75' },
    { icon: <DatabaseOutlined />, label: '知识库', value: kbs.length, color: '#176B75' },
  ];
  const businessKpis: Kpi[] = [
    { icon: <FileTextOutlined />, label: '报告生成数', value: totalReports, color: '#176B75', tip: '报告会话数（conversation 表，deleted=false 且 agentType 非空=报告会话，空=闲聊）。按当前时间范围过滤（created_at）' },
    { icon: <MessageOutlined />, label: '总会话调用', value: totalCalls, color: '#176B75', tip: '所有业务智能体 LLM 调用次数累计（token_usage 统计，含失败，按当前时间范围）。注意：这是 LLM 调用次数非会话数' },
    { icon: <ClockCircleOutlined />, label: '报告平均生成时间', value: `${avgDurationMin} min`, color: '#176B75', tip: `报告会话首条 user 消息 → 首条长正文 assistant 消息的平均耗时（分钟）。用首条而非末条，避免用户追问/改写把耗时拉成跨天。样本数：${reportStats?.sampleCount || 0} 个有效配对会话` },
    { icon: <ThunderboltOutlined />, label: 'Token 总消耗', value: (tokenStats?.totalTokens || 0).toLocaleString(), color: '#176B75', tip: '所有模型 Token 用量累计（token_usage 统计，按当前时间范围）' },
  ];

  // 业务智能体生成报告柱状图（动态扩展 + 总数标注）— 数据源 reportStats.byAgent（会话维度）
  const totalReportsForChart = agents.reduce((s, a) => s + (reportDurMap.get(a.agentId)?.reportCount || 0), 0);
  const agentChartOption = agents.length ? {
    tooltip: { trigger: 'axis' as const, axisPointer: { type: 'shadow' as const } },
    legend: { data: ['生成报告'], top: 0 },
    title: {
      text: `总报告 ${totalReportsForChart}`,
      right: 10, top: 0, textStyle: { fontSize: 12, color: '#59636A', fontWeight: 'normal' },
    },
    // containLabel 让 grid 自动给轴标签让位；长名称换行（width+overflow:break）+ 加大旋转角度，避免互相重叠/被裁
    grid: { left: 50, right: 20, top: 40, bottom: 10, containLabel: true },
    xAxis: {
      type: 'category' as const,
      data: agents.map((a) => a.displayName || a.agentId),
      axisLabel: {
        interval: 0,
        rotate: agents.length > 4 ? 30 : 0,
        width: 110,
        overflow: 'break' as const,
      },
    },
    yAxis: { type: 'value' as const },
    series: [
      { name: '生成报告', type: 'bar' as const, data: agents.map((a) => reportDurMap.get(a.agentId)?.reportCount || 0), itemStyle: { color: '#176B75', borderRadius: [4, 4, 0, 0] } },
    ],
  } : null;

  // Token 按日期趋势
  const dateOption = tokenStats ? {
    tooltip: { trigger: 'axis' as const },
    grid: { left: 50, right: 20, top: 20, bottom: 30 },
    xAxis: { type: 'category' as const, data: tokenStats.byDate.map((d) => d.date.slice(5)), boundaryGap: false },
    yAxis: { type: 'value' as const },
    series: [{ name: 'Token', type: 'line' as const, smooth: true, data: tokenStats.byDate.map((d) => d.tokens), areaStyle: { opacity: 0.15 }, itemStyle: { color: '#176B75' } }],
  } : null;

  if (loading && agents.length === 0) {
    return <PageContainer title="概览"><div style={{ textAlign: 'center', padding: 80 }}><Spin size="large" /></div></PageContainer>;
  }

  return (
    <PageContainer title="概览" extra={
      <Segmented value={timeRange} onChange={(v) => setTimeRange(v as TimeRange)} options={[
        { label: '今日', value: 'today' }, { label: '近 7 天', value: '7d' }, { label: '近 30 天', value: '30d' },
      ]} />
    }>
      {/* 第一行：资源总览（4 个，不带时间范围） */}
      <div style={{ fontSize: 13, color: '#59636A', marginBottom: 8 }}>资源总览</div>
      <Row gutter={[16, 16]} style={{ marginBottom: 16 }}>
        {resourceKpis.map((k) => (
          <Col key={k.label} xs={12} sm={12} md={6}>
            <div style={cardStyle}>
              <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
                <div style={{ fontSize: 20, color: k.color, background: `${k.color}15`, borderRadius: 8, width: 38, height: 38, display: 'flex', alignItems: 'center', justifyContent: 'center', flexShrink: 0 }}>{k.icon}</div>
                <div style={{ minWidth: 0 }}>
                  <div style={{ fontSize: 22, fontWeight: 700, color: '#202A30', lineHeight: 1.1 }}>{k.value}</div>
                  <div style={{ fontSize: 12, color: '#59636A' }}>{k.label}</div>
                </div>
              </div>
            </div>
          </Col>
        ))}
      </Row>

      {/* 第二行：业务指标（4 个，带时间范围） */}
      <div style={{ fontSize: 13, color: '#59636A', marginBottom: 8 }}>业务指标（{TIME_RANGE_LABEL[timeRange]}）</div>
      <Row gutter={[16, 16]} style={{ marginBottom: 20 }}>
        {businessKpis.map((k) => (
          <Col key={k.label} xs={12} sm={12} md={6}>
            <Tooltip title={k.tip || ''} placement="top">
              <div style={cardStyle}>
                <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
                  <div style={{ fontSize: 20, color: k.color, background: `${k.color}15`, borderRadius: 8, width: 38, height: 38, display: 'flex', alignItems: 'center', justifyContent: 'center', flexShrink: 0 }}>{k.icon}</div>
                  <div style={{ minWidth: 0 }}>
                    <div style={{ fontSize: 22, fontWeight: 700, color: '#202A30', lineHeight: 1.1 }}>{k.value}</div>
                    <div style={{ fontSize: 12, color: '#59636A' }}>{k.label}</div>
                  </div>
                </div>
              </div>
            </Tooltip>
          </Col>
        ))}
      </Row>

      {/* 业务智能体调用情况（柱状图，动态扩展 + 总数） */}
      <Card bordered={false} style={{ borderRadius: 10, marginBottom: 16 }}>
        <div style={sectionTitle}>业务智能体调用情况</div>
        {agentChartOption ? (
          <ReactECharts option={agentChartOption} style={{ height: 280 }} />
        ) : <Empty description="无注册业务智能体" />}
      </Card>

      {/* Token 消耗统计 */}
      <Card bordered={false} style={{ borderRadius: 10, marginBottom: 16 }}>
        <div style={sectionTitle}>Token 消耗统计</div>
        <Row gutter={[16, 16]}>
          <Col xs={24} lg={12}>
            <div style={{ fontSize: 13, color: '#59636A', marginBottom: 8 }}>按日期趋势</div>
            {dateOption ? <ReactECharts option={dateOption} style={{ height: 220 }} /> : <Empty description="无数据" />}
          </Col>
          <Col xs={24} lg={12}>
            <div style={{ fontSize: 13, color: '#59636A', marginBottom: 8 }}>业务智能体 Token 消耗 Top5</div>
            {tokenStats && tokenStats.byAgent.length > 0 ? (
              <div style={{ display: 'flex', flexDirection: 'column', gap: 10, paddingTop: 4 }}>
                {agentRows.slice(0, 5).map((a) => {
                  const pct = Math.round((a.tokens / tokenStats.totalTokens) * 100);
                  // 名字优先用后端给的 displayName（jar 交付形态下客户前端无需再查注册表）
                  const cn = a.displayName || agents.find((x) => x.agentId === a.agentId)?.displayName || a.agentId;
                  return (
                    <div key={a.agentId}>
                      <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: 12, marginBottom: 3 }}>
                        <span>{cn}</span><span style={{ color: '#59636A' }}>{a.tokens.toLocaleString()} ({pct}%)</span>
                      </div>
                      <div style={{ height: 8, background: 'var(--sem-divider)', borderRadius: 4 }}>
                        <div style={{ height: '100%', width: `${pct}%`, background: 'linear-gradient(90deg,#176B75,#1D7E8A)', borderRadius: 4, transition: 'width .3s' }} />
                      </div>
                    </div>
                  );
                })}
              </div>
            ) : <Empty description="无数据" />}
          </Col>
        </Row>
      </Card>

      {/* 报告写作全链路统计（report_writing_stats，MR-2） */}
      <Card bordered={false} style={{ borderRadius: 10, marginBottom: 16 }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 14 }}>
          <div style={sectionTitle}>报告写作统计（全链路）</div>
          <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
            <Select
              size="small" style={{ width: 340 }} placeholder="选择报告会话"
              value={rwSessionId}
              onChange={loadRwDetail}
              options={(rwSessions || []).map((s) => ({
                value: s.sessionId,
                label: `${s.title || s.sessionId.slice(0, 22)}｜${fmtMs(s.totalDurationMs)} / ${(s.totalTokens / 10000).toFixed(1)}万token`,
              }))}
            />
            <Button size="small" type="primary" icon={<DownloadOutlined />} onClick={exportRwExcel} disabled={!rwSummary}>导出 Excel</Button>
          </div>
        </div>
        {rwSummary ? (
          <>
            {rwSummary.model ? (
              <div style={{ fontSize: 12, color: '#59636A', marginBottom: 10 }}>
                模型：<span style={{ color: '#176B75' }}>{rwSummary.model}</span>
              </div>
            ) : null}
            <Row gutter={[12, 12]} style={{ marginBottom: 14 }}>
              {rwKpis.map((k) => (
                <Col key={k.label} xs={12} sm={8} md={8} lg={4}>
                  <div style={{ background: '#fafafa', borderRadius: 8, padding: '12px 14px' }}>
                    <div style={{ fontSize: 16, fontWeight: 700, color: k.color, lineHeight: 1.3 }}>{k.value}</div>
                    <div style={{ fontSize: 12, color: '#59636A', marginTop: 2 }}>{k.label}</div>
                  </div>
                </Col>
              ))}
            </Row>
            <Table size="small" rowKey="chapterNum" pagination={false} dataSource={rwChapters || []} columns={rwColumns} locale={{ emptyText: '暂无章节明细' }} />
          </>
        ) : <Empty description="选择会话查看报告级统计" />}
      </Card>
    </PageContainer>
  );
}
