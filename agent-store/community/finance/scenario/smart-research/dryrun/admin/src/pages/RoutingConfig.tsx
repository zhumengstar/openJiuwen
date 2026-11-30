import { useEffect, useState } from 'react';
import { Tabs, Tag, Button, Input, InputNumber, Slider, Switch, Space, Card, Divider, message } from 'antd';
import { SaveOutlined, ReloadOutlined } from '@ant-design/icons';
import PageContainer from '../components/PageContainer';
import { fetchRoutingConfig, fetchFallbacks, saveFallbacks } from '../services/resources';
import type { RoutingConfig, FallbackScenario } from '../types';

const { TextArea } = Input;

export default function RoutingConfigPage() {
  const [cfg, setCfg] = useState<RoutingConfig | null>(null);
  const [fallbacks, setFallbacks] = useState<FallbackScenario[]>([]);
  const [loading, setLoading] = useState(true);

  const load = async () => {
    setLoading(true);
    const [c, f] = await Promise.all([fetchRoutingConfig(), fetchFallbacks()]);
    setCfg(c); setFallbacks(f);
    setLoading(false);
  };
  useEffect(() => { load(); }, []);

  if (!cfg) return <PageContainer title="路由智能体" desc=""><Card loading={loading} /></PageContainer>;

  const setField = <K extends keyof RoutingConfig>(k: K, v: RoutingConfig[K]) => setCfg({ ...cfg, [k]: v });

  // 兜底编辑 + 保存
  const updFallback = (i: number, template: string) => { const next = [...fallbacks]; next[i] = { ...next[i], template }; setFallbacks(next); };
  const onSaveFallbacks = async () => {
    const r = await saveFallbacks(fallbacks);
    if (r !== null) message.success('兜底话术已保存');
  };

  return (
    <PageContainer
      title="路由智能体"
      extra={<Button icon={<ReloadOutlined />} onClick={load}>重载</Button>}
    >
      <Tabs
        items={[
          {
            key: 'fallback',
            label: '兜底话术',
            children: (
              <div>
                <div style={{ marginBottom: 12, textAlign: 'right' }}>
                  <Button type="primary" icon={<SaveOutlined />} onClick={onSaveFallbacks}>保存全部话术</Button>
                </div>
                <Space direction="vertical" size="middle" style={{ width: '100%' }}>
                  {fallbacks.map((s, i) => (
                    <div key={s.key} style={{ border: '1px solid var(--sem-divider)', borderRadius: 8, padding: 16 }}>
                      <div style={{ marginBottom: 8 }}>
                        <Tag color="orange">{s.key}</Tag><strong style={{ marginLeft: 8 }}>{s.name}</strong>
                      </div>
                      <TextArea value={s.template} onChange={(e) => updFallback(i, e.target.value)} rows={3} style={{ marginBottom: 8 }} />
                      <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)' }}>变量：{s.variables.map((v) => <Tag key={v} style={{ fontSize: 11 }}>{`{${v}}`}</Tag>)}</div>
                    </div>
                  ))}
                </Space>
              </div>
            ),
          },
          {
            key: 'loadbalance',
            label: '负载策略',
            children: (
              <Card size="small">
                <div style={{ marginBottom: 12, padding: 12, background: '#f6f8fa', borderRadius: 6, fontSize: 13 }}>
                  <strong>适用场景</strong>：同一业务智能体存在多个实例（多副本/多版本）时，按下列因子加权随机选一个实例路由。
                  单实例场景直接命中，不涉及加权。
                </div>

                <div style={{ fontSize: 13, fontWeight: 600, marginBottom: 8 }}>路由因子加权</div>
                {cfg.routeFactors.map((f, i) => (
                  <div key={f.name} style={{ marginBottom: 8 }}>
                    <div style={{ display: 'flex', justifyContent: 'space-between', width: 320 }}>
                      <span>{f.name}</span><span>{Math.round(f.weight * 100)}%</span>
                    </div>
                    <Slider min={0} max={100} value={Math.round(f.weight * 100)} style={{ width: 320 }}
                      onChange={(v) => { const factors = [...cfg.routeFactors]; factors[i] = { ...f, weight: v / 100 }; setField('routeFactors', factors); }} />
                  </div>
                ))}

                <Divider style={{ margin: '16px 0' }} />
                <div style={{ fontSize: 13, fontWeight: 600, marginBottom: 12 }}>健康监控与会话（多实例场景）</div>
                <Space wrap size="large">
                  <div>
                    <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginBottom: 4 }}>
                      <span title="响应超过此阈值，实例标记为降权状态，减少路由流量">降权阈值（ms）</span>
                    </div>
                    <InputNumber value={cfg.suspectThresholdMs} onChange={(v) => setField('suspectThresholdMs', v || 0)} /> <span style={{ fontSize: 11, color: 'var(--sem-text-secondary)' }}>超时降权</span>
                  </div>
                  <div>
                    <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginBottom: 4 }}>
                      <span title="响应超过此阈值，实例摘除路由，不再分发新请求">摘除阈值（ms）</span>
                    </div>
                    <InputNumber value={cfg.deadThresholdMs} onChange={(v) => setField('deadThresholdMs', v || 0)} /> <span style={{ fontSize: 11, color: 'var(--sem-text-secondary)' }}>摘除路由</span>
                  </div>
                  <div>
                    <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginBottom: 4 }}>探测间隔（秒）</div>
                    <InputNumber value={cfg.probeIntervalSeconds} onChange={(v) => setField('probeIntervalSeconds', v || 0)} />
                  </div>
                  <div>
                    <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginBottom: 4 }}>会话 TTL（秒）</div>
                    <InputNumber value={cfg.sessionTtlSeconds} onChange={(v) => setField('sessionTtlSeconds', v || 0)} />
                  </div>
                  <div>
                    <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginBottom: 4 }}>灰度开关</div>
                    <Switch checked={cfg.canaryEnabled} onChange={(v) => setField('canaryEnabled', v)} />
                  </div>
                  <div>
                    <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginBottom: 4 }}>默认流量权重（%）</div>
                    <InputNumber value={cfg.defaultTrafficWeight} onChange={(v) => setField('defaultTrafficWeight', v || 0)} />
                  </div>
                </Space>
                <Divider style={{ margin: '16px 0' }} />
                <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)' }}>
                  实例状态机：正常 → 降权（响应超降权阈值，减少流量）→ 摘除（超摘除阈值，不再分发）→ 恢复探测后回正常。
                  负载策略与因子加权后端 <code>/admin/routing-config</code> 待实现持久化，当前本地生效。
                </div>
              </Card>
            ),
          },
        ]}
      />
    </PageContainer>
  );
}
