import { useState, useEffect } from 'react';
import type { AppSettings, RoutingScenario } from '../types';

interface ScenarioConfigModalProps {
  scenario: RoutingScenario;
  onClose: () => void;
  onSaved: () => void;
}

type Mode = 'inherit' | 'custom';
type TabKey = 'service' | 'detectors' | 'prompt' | 'scope' | 'strategy';

const DEFAULT_SERIAL_THRESHOLDS = {
  all: { fake: 0.6, real: 0.3 },
  aide: { fake: 0.6, real: 0.3 },
  doctamper: { fake: 0.55, real: 0.25 },
};

export function ScenarioConfigModal({ scenario, onClose, onSaved }: ScenarioConfigModalProps) {
  const [mode, setMode] = useState<Mode>('inherit');
  const [config, setConfig] = useState<Partial<AppSettings>>({});
  const [mainSettings, setMainSettings] = useState<AppSettings | null>(null);
  const [activeTab, setActiveTab] = useState<TabKey>('service');
  const [detectors, setDetectors] = useState<{ name: string; ready: boolean; dimension: string }[]>([]);
  const [defaultPrompt, setDefaultPrompt] = useState('');
  const [showKey, setShowKey] = useState(false);
  const [testResult, setTestResult] = useState('');
  const [testColor, setTestColor] = useState('');
  const [isTesting, setIsTesting] = useState(false);
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [serialModelTab, setSerialModelTab] = useState<'all' | 'aide' | 'doctamper'>('all');

  useEffect(() => {
    fetch('/api/detectors').then(r => r.json()).then(setDetectors).catch(console.error);
    fetch('/api/default_prompt').then(r => r.json()).then(d => setDefaultPrompt(d.prompt || '')).catch(console.error);

    fetch(`/api/scenarios/${scenario.id}/config`)
      .then(r => r.json())
      .then(data => {
        setMode(data.mode === 'custom' ? 'custom' : 'inherit');
        setConfig(data.config || {});
        setMainSettings(data.main_settings || null);
        setLoading(false);
      })
      .catch(e => { console.error(e); setLoading(false); });
  }, [scenario.id]);

  const effective = (key: keyof AppSettings): any => {
    if (mode === 'custom' && config[key] !== undefined && config[key] !== null && config[key] !== '') {
      return config[key];
    }
    return mainSettings ? (mainSettings as any)[key] : undefined;
  };

  const updateField = (key: keyof AppSettings, value: any) => {
    setConfig(prev => ({ ...prev, [key]: value }));
  };

  const clearField = (key: keyof AppSettings) => {
    setConfig(prev => {
      const next = { ...prev };
      delete (next as any)[key];
      return next;
    });
  };

  const updateSerialThreshold = (key: 'all' | 'aide' | 'doctamper', field: 'fake' | 'real', value: number) => {
    const base = (config.serial_thresholds as any) || (mainSettings?.serial_thresholds as any) || DEFAULT_SERIAL_THRESHOLDS;
    const next = {
      ...base,
      [key]: { ...base[key], [field]: value },
    };
    updateField('serial_thresholds', next);
  };

  const handleTest = async () => {
    const api_key = effective('llm_api_key');
    if (!api_key) {
      setTestResult('请先配置 API Key');
      setTestColor('var(--red)');
      return;
    }
    setIsTesting(true);
    setTestResult('');
    try {
      const res = await fetch('/api/test_llm', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          api_key,
          base_url: effective('llm_base_url'),
          model: effective('llm_model'),
        }),
      });
      const data = await res.json();
      if (res.ok) {
        setTestResult(data.message || '连接成功！');
        setTestColor('var(--green)');
      } else {
        setTestResult(data.message || '连接失败');
        setTestColor('var(--red)');
      }
    } catch {
      setTestResult('网络异常');
      setTestColor('var(--red)');
    } finally {
      setIsTesting(false);
    }
  };

  const handleSave = async () => {
    setSaving(true);
    try {
      await fetch(`/api/scenarios/${scenario.id}/config`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ mode, config }),
      });
      onSaved();
      onClose();
    } catch (e) {
      console.error(e);
    } finally {
      setSaving(false);
    }
  };

  const aiDetectors = detectors.filter(d => d.dimension !== 'tampered');
  const tamperDetectors = detectors.filter(d => d.dimension === 'tampered');

  const isOverridden = (key: keyof AppSettings): boolean => {
    return mode === 'custom' && config[key] !== undefined && config[key] !== null && config[key] !== '';
  };

  const overrideToggle = (key: keyof AppSettings, label: string) => {
    if (mode !== 'custom') return null;
    const overridden = isOverridden(key);
    return (
      <div style={{ display: 'flex', alignItems: 'center', gap: '8px', marginBottom: '6px', fontSize: '12px' }}>
        <span style={{ color: overridden ? 'var(--green)' : 'var(--text-muted)' }}>
          {overridden ? `✓ 已覆盖主设置` : `沿用主设置 (${label})`}
        </span>
        {overridden && (
          <button className="btn btn-ghost" style={{ fontSize: '11px', padding: '2px 8px' }} onClick={() => clearField(key)}>
            恢复继承
          </button>
        )}
      </div>
    );
  };

  const renderDetectorGroup = (title: string, items: typeof detectors) => {
    const effEnabled = effective('enabled_detectors');
    const enabledList: string[] | undefined = (effEnabled === undefined || effEnabled === null)
      ? undefined
      : effEnabled as string[];
    return (
      <div style={{ marginBottom: '20px' }}>
        <div style={{ fontSize: '13px', fontWeight: '600', color: 'var(--text-muted)', marginBottom: '12px', textTransform: 'uppercase', letterSpacing: '0.5px' }}>
          {title}
        </div>
        <div style={{ display: 'flex', flexDirection: 'column', gap: '10px' }}>
          {items.map(d => {
            const isEnabled = enabledList === undefined || enabledList.includes(d.name);
            return (
              <label key={d.name} style={{ display: 'flex', alignItems: 'center', gap: '10px', cursor: 'pointer', fontSize: '14px', padding: '6px 8px', borderRadius: '8px', background: isEnabled ? 'var(--bg-secondary)' : 'transparent', transition: 'background 0.15s' }}>
                <input
                  type="checkbox"
                  checked={isEnabled}
                  disabled={mode === 'inherit'}
                  style={{ width: 'auto', margin: 0 }}
                  onChange={e => {
                    const checked = e.target.checked;
                    let newEnabled = config.enabled_detectors !== undefined
                      ? [...(config.enabled_detectors as string[])]
                      : (enabledList === undefined ? detectors.map(det => det.name) : [...enabledList]);
                    if (checked) {
                      if (!newEnabled.includes(d.name)) newEnabled = [...newEnabled, d.name];
                    } else {
                      newEnabled = newEnabled.filter(name => name !== d.name);
                    }
                    updateField('enabled_detectors', newEnabled);
                  }}
                />
                <span style={{ color: d.ready ? 'var(--text)' : 'var(--text-muted)' }}>
                  {d.name} {d.ready ? '' : '(未就绪)'}
                </span>
              </label>
            );
          })}
        </div>
      </div>
    );
  };

  const currentPrompt = (mode === 'custom' && config.llm_prompt !== undefined) ? (config.llm_prompt || '') : (mainSettings?.llm_prompt || defaultPrompt);
  const judgementMode = effective('judgement_mode') || 'parallel';

  if (loading) {
    return (
      <div className="modal-overlay active" style={{ display: 'flex' }}>
        <div className="modal-content active" style={{ maxWidth: '560px' }}>
          <div className="modal-header"><div style={{ fontSize: '18px', fontWeight: '600' }}>加载中...</div></div>
        </div>
      </div>
    );
  }

  return (
    <div className="modal-overlay active" style={{ display: 'flex' }}>
      <div className="modal-content active" style={{ maxWidth: '720px', maxHeight: '90vh', display: 'flex', flexDirection: 'column' }}>
        <div className="modal-header" style={{ paddingBottom: 0, borderBottom: 'none' }}>
          <div style={{ fontSize: '18px', fontWeight: '600', marginBottom: '8px' }}>
            场景配置 · {scenario.name}
          </div>
          <div style={{ fontSize: '12px', color: 'var(--text-muted)', marginBottom: '16px' }}>
            场景 ID: <code>{scenario.id}</code>
          </div>

          <div style={{ marginBottom: '12px', display: 'flex', alignItems: 'center', gap: '16px', padding: '8px 12px', background: 'var(--bg-secondary)', borderRadius: '8px', border: '1px solid var(--border)', flexWrap: 'wrap' }}>
            <span style={{ fontSize: '13px', fontWeight: '600', color: 'var(--text)' }}>配置模式:</span>
            <label style={{ display: 'flex', alignItems: 'center', gap: '6px', cursor: 'pointer', fontSize: '13px' }}>
              <input type="radio" name="config-mode" checked={mode === 'inherit'} onChange={() => setMode('inherit')} style={{ width: 'auto', margin: 0, accentColor: 'var(--accent)' }} />
              <span>沿用主系统设置</span>
            </label>
            <label style={{ display: 'flex', alignItems: 'center', gap: '6px', cursor: 'pointer', fontSize: '13px' }}>
              <input type="radio" name="config-mode" checked={mode === 'custom'} onChange={() => setMode('custom')} style={{ width: 'auto', margin: 0, accentColor: 'var(--accent)' }} />
              <span>使用场景独立配置</span>
            </label>
            <span style={{ fontSize: '12px', color: 'var(--text-muted)', flex: 1, minWidth: '200px' }}>
              {mode === 'inherit'
                ? '当前场景完全使用主系统设置，不维护独立配置。'
                : '各字段默认沿用主设置，仅显式修改的字段会覆盖主设置。'}
            </span>
          </div>

          <div className="tabs" style={{ padding: 0, marginBottom: 0, justifyContent: 'flex-start', borderBottom: '1px solid var(--border)' }}>
            {([
              ['service', 'Maas配置'],
              ['detectors', '小模型配置'],
              ['prompt', '大模型配置'],
              ['scope', '检测范围配置'],
              ['strategy', '判定策略配置'],
            ] as [TabKey, string][]).map(([k, label]) => (
              <button key={k} className={`tab-btn ${activeTab === k ? 'active' : ''}`} onClick={() => setActiveTab(k)} style={{ padding: '8px 16px' }}>
                {label}
              </button>
            ))}
          </div>
        </div>

        <div className="modal-body" style={{ paddingTop: '24px', flex: 1, minHeight: 0, overflowY: 'auto' }}>
          {mode === 'inherit' && (
            <div style={{ fontSize: '14px', color: 'var(--text-muted)', textAlign: 'center', padding: '40px 20px' }}>
              当前为"沿用主系统设置"模式，无需配置独立字段。<br />
              如需独立配置，请切换到"使用当前场景独立配置"模式。
            </div>
          )}

          {/* Tab1: Maas配置 */}
          {mode === 'custom' && activeTab === 'service' && (
            <>
              <div className="form-group" style={{ marginBottom: '16px' }}>
                <label style={{ display: 'block', marginBottom: '8px' }}>LLM Provider</label>
                {overrideToggle('llm_provider', String(mainSettings?.llm_provider || 'openai'))}
                <select style={{ width: '100%' }} value={effective('llm_provider') || 'openai'} onChange={e => updateField('llm_provider', e.target.value)}>
                  <option value="openai">OpenAI 兼容接口</option>
                </select>
              </div>
              <div className="form-group" style={{ marginBottom: '16px' }}>
                <label style={{ display: 'block', marginBottom: '8px' }}>Base URL</label>
                {overrideToggle('llm_base_url', String(mainSettings?.llm_base_url || ''))}
                <input style={{ width: '100%' }} type="text" value={effective('llm_base_url') || ''} onChange={e => updateField('llm_base_url', e.target.value)} />
              </div>
              <div className="form-group" style={{ marginBottom: '16px' }}>
                <label style={{ display: 'block', marginBottom: '8px' }}>API Key</label>
                {overrideToggle('llm_api_key', mainSettings?.llm_api_key ? '已设置' : '未设置')}
                <div style={{ position: 'relative', display: 'flex', alignItems: 'center', width: '100%' }}>
                  <input type={showKey ? 'text' : 'password'} value={effective('llm_api_key') || ''} onChange={e => updateField('llm_api_key', e.target.value)} style={{ width: '100%', fontFamily: 'monospace' }} placeholder="留空则沿用主设置" />
                  <span style={{ position: 'absolute', right: '12px', cursor: 'pointer', color: 'var(--text-muted)' }} onClick={() => setShowKey(!showKey)}>👁️</span>
                </div>
              </div>
              <div className="form-group" style={{ marginBottom: '16px' }}>
                <label style={{ display: 'block', marginBottom: '8px' }}>模型名称 (Model)</label>
                {overrideToggle('llm_model', String(mainSettings?.llm_model || ''))}
                <input style={{ width: '100%' }} type="text" value={effective('llm_model') || ''} onChange={e => updateField('llm_model', e.target.value)} />
              </div>
              <div className="form-group" style={{ marginBottom: '16px' }}>
                <label style={{ display: 'block', marginBottom: '8px' }}>温度 (Temperature)</label>
                {overrideToggle('llm_temperature', String(mainSettings?.llm_temperature ?? 0.2))}
                <div style={{ display: 'flex', alignItems: 'center', gap: '12px' }}>
                  <input style={{ flex: 1 }} type="range" min="0" max="2" step="0.1" value={effective('llm_temperature') ?? 0.2} onChange={e => updateField('llm_temperature', parseFloat(e.target.value))} />
                  <span style={{ minWidth: '40px', fontFamily: 'monospace', fontSize: '14px' }}>{effective('llm_temperature') ?? 0.2}</span>
                </div>
              </div>
              <div className="form-group" style={{ marginBottom: '16px' }}>
                <label style={{ display: 'block', marginBottom: '8px' }}>超时时长 (Timeout, 秒)</label>
                {overrideToggle('llm_timeout', String(mainSettings?.llm_timeout ?? 600))}
                <input type="number" min="10" step="10" value={effective('llm_timeout') ?? 600} onChange={e => updateField('llm_timeout', parseInt(e.target.value) || 600)} />
              </div>
              <div className="form-group" style={{ marginBottom: '16px' }}>
                <label style={{ display: 'block', marginBottom: '8px' }}>超时重试次数 (Max Retries)</label>
                {overrideToggle('llm_max_retries', String(mainSettings?.llm_max_retries ?? 2))}
                <input type="number" min="0" step="1" value={effective('llm_max_retries') ?? 2} onChange={e => updateField('llm_max_retries', parseInt(e.target.value) || 0)} />
              </div>
            </>
          )}

          {/* Tab2: 小模型配置 */}
          {mode === 'custom' && activeTab === 'detectors' && (
            <div className="form-group" style={{ marginBottom: '16px' }}>
              <div style={{ marginBottom: '20px', padding: '14px', background: 'var(--bg-secondary)', borderRadius: '8px', border: '1px solid var(--border)' }}>
                <div style={{ display: 'flex', alignItems: 'center', gap: '10px', marginBottom: '6px' }}>
                  {overrideToggle('paddleocr_crop_enabled', mainSettings?.paddleocr_crop_enabled === false ? '关闭' : '开启')}
                  <label style={{ display: 'flex', alignItems: 'center', gap: '8px', cursor: 'pointer', fontSize: '14px', fontWeight: '600' }}>
                    <input
                      type="checkbox"
                      checked={effective('paddleocr_crop_enabled') ?? true}
                      onChange={e => updateField('paddleocr_crop_enabled', e.target.checked)}
                      style={{ width: 'auto', margin: 0 }}
                    />
                    ✂️ PaddleOCR 字段裁剪
                  </label>
                </div>
                <p style={{ fontSize: '12px', color: 'var(--text-muted)', lineHeight: '1.5' }}>
                  开启后，检测前先对图片 OCR 定位，逐字段裁剪后再送小模型检测（方案5 串行模式必填）。
                </p>
              </div>

              <div style={{ marginBottom: '20px' }}>
                {overrideToggle('merge_scope_rules_into_prompt', mainSettings?.merge_scope_rules_into_prompt === false ? '关闭' : '开启')}
                <label style={{ display: 'flex', alignItems: 'center', gap: '10px', padding: '12px 14px', background: 'var(--bg-secondary)', border: '1px solid var(--border)', borderRadius: '8px', cursor: 'pointer' }}>
                  <input
                    type="checkbox"
                    checked={effective('merge_scope_rules_into_prompt') ?? true}
                    onChange={e => updateField('merge_scope_rules_into_prompt', e.target.checked)}
                    style={{ width: 'auto', margin: 0 }}
                  />
                  <span style={{ fontSize: '13px', fontWeight: '500' }}>将检测范围配置合成到提示词中</span>
                </label>
                <p style={{ fontSize: '12px', color: 'var(--text-muted)', marginTop: '6px', lineHeight: '1.5' }}>
                  开启后，"检测范围配置"中的规则将自动合成到大模型提示词中（参见"检测范围配置"页签）。
                </p>
              </div>

              {overrideToggle('enabled_detectors', mainSettings?.enabled_detectors === undefined ? '全部启用' : `${mainSettings.enabled_detectors.length} 个`)}
              {renderDetectorGroup('🧬 AI 篡改检测', aiDetectors)}
              <div style={{ borderTop: '1px solid var(--border)', margin: '8px 0' }} />
              {renderDetectorGroup('🔍 PS 篡改检测', tamperDetectors)}
              <div style={{ marginTop: '16px', fontSize: '12px', color: 'var(--text-muted)', lineHeight: '1.5' }}>
                💡 未勾选的模型将被跳过。配置将仅作用于当前场景。
              </div>
            </div>
          )}

          {/* Tab3: 大模型配置 */}
          {mode === 'custom' && activeTab === 'prompt' && (
            <div className="form-group" style={{ marginBottom: '16px' }}>
              <h4 style={{ fontSize: '15px', marginBottom: '12px', color: 'var(--text-primary)' }}>📝 诊断提示词</h4>
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: '12px' }}>
                <div style={{ fontSize: '12px', color: 'var(--text-muted)' }}>
                  模板变量：<code>{'{scenario}'}</code> <code>{'{ai_score_pct}'}</code> <code>{'{tamper_score_pct}'}</code> <code>{'{tamper_verdict_json}'}</code> <code>{'{ocr_layout_json}'}</code> <code>{'{detector_results_json}'}</code> <code>{'{vlm_scope_rules}'}</code>
                </div>
                <button className="btn btn-ghost" style={{ fontSize: '12px', padding: '4px 10px' }} onClick={() => clearField('llm_prompt')}>
                  恢复继承
                </button>
              </div>
              {overrideToggle('llm_prompt', mainSettings?.llm_prompt ? '已自定义' : '默认模板')}
              <textarea
                value={currentPrompt}
                onChange={e => updateField('llm_prompt', e.target.value)}
                style={{ width: '100%', minHeight: '200px', fontFamily: 'monospace', fontSize: '12px', lineHeight: '1.6', padding: '12px', borderRadius: '8px', border: '1px solid var(--border)', background: 'var(--bg-secondary)', color: 'var(--text)', resize: 'vertical' }}
              />
            </div>
          )}

          {/* Tab: 检测范围配置 */}
          {mode === 'custom' && activeTab === 'scope' && (
            <div className="form-group" style={{ marginBottom: '16px' }}>
              <h4 style={{ fontSize: '15px', marginBottom: '12px', color: 'var(--text-primary)' }}>🎯 检测范围配置</h4>
              <p style={{ fontSize: '12px', color: 'var(--text-muted)', marginBottom: '12px', lineHeight: '1.5' }}>
                每行一个场景，格式：<code>票根类型：检测字段1，检测字段2</code>
                <br />
                该配置为<strong>全局配置</strong>，可同时作用于 AIDE 字段过滤 和 大模型提示词合成。
              </p>
              {overrideToggle('scope_rules', mainSettings?.scope_rules ? '已自定义' : '未配置')}
              <textarea
                value={effective('scope_rules') || ''}
                onChange={e => {
                  updateField('scope_rules', e.target.value);
                  updateField('vlm_scope_rules', e.target.value);
                }}
                placeholder={'足球票：姓名，座位号，比赛时间，比赛场地，参赛双方，赛区，球票编码\n发票：发票代码，发票号码，开票日期，金额，购方名称，销方名称'}
                style={{ width: '100%', minHeight: '120px', fontSize: '13px', lineHeight: '1.6', padding: '12px', borderRadius: '8px', border: '1px solid var(--border)', background: 'var(--bg-secondary)', color: 'var(--text)', resize: 'vertical', fontFamily: 'monospace' }}
              />

              <div style={{ marginTop: '20px', display: 'flex', flexDirection: 'column', gap: '12px' }}>
                <div>
                  {overrideToggle('scope_rules_apply_to_aide', mainSettings?.scope_rules_apply_to_aide === false ? '关闭' : '开启')}
                  <label style={{ display: 'flex', alignItems: 'center', gap: '10px', padding: '12px 14px', background: 'var(--bg-secondary)', border: '1px solid var(--border)', borderRadius: '8px', cursor: 'pointer' }}>
                    <input
                      type="checkbox"
                      checked={effective('scope_rules_apply_to_aide') ?? true}
                      onChange={e => updateField('scope_rules_apply_to_aide', e.target.checked)}
                      style={{ width: 'auto', margin: 0 }}
                    />
                    <span style={{ fontSize: '13px', fontWeight: '500' }}>对 AIDE 字段过滤生效</span>
                  </label>
                  <p style={{ fontSize: '12px', color: 'var(--text-muted)', marginTop: '6px', lineHeight: '1.5' }}>
                    开启后，AIDE 检测的 mean/max 统计会剔除广告、赞助商、温馨提示等非关键篡改字段，避免误报。
                  </p>
                </div>

                <div>
                  {overrideToggle('merge_scope_rules_into_prompt', mainSettings?.merge_scope_rules_into_prompt === false ? '关闭' : '开启')}
                  <label style={{ display: 'flex', alignItems: 'center', gap: '10px', padding: '12px 14px', background: 'var(--bg-secondary)', border: '1px solid var(--border)', borderRadius: '8px', cursor: 'pointer' }}>
                    <input
                      type="checkbox"
                      checked={effective('merge_scope_rules_into_prompt') ?? true}
                      onChange={e => updateField('merge_scope_rules_into_prompt', e.target.checked)}
                      style={{ width: 'auto', margin: 0 }}
                    />
                    <span style={{ fontSize: '13px', fontWeight: '500' }}>对 VLM 提示词生效（合成到提示词中）</span>
                  </label>
                  <p style={{ fontSize: '12px', color: 'var(--text-muted)', marginTop: '6px', lineHeight: '1.5' }}>
                    开启后，匹配当前场景的规则会自动注入大模型提示词，引导 VLM 只关注目标字段。
                  </p>
                </div>
              </div>
            </div>
          )}

          {/* Tab4: 判定策略配置 */}
          {mode === 'custom' && activeTab === 'strategy' && (
            <div className="form-group">
              <h4 style={{ fontSize: '15px', marginBottom: '12px', color: 'var(--text-primary)' }}>🧭 判定策略选择</h4>
              {overrideToggle('judgement_mode', String(mainSettings?.judgement_mode || 'parallel'))}
              <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '12px', marginBottom: '20px' }}>
                <div
                  onClick={() => updateField('judgement_mode', 'parallel')}
                  style={{ padding: '14px', background: judgementMode === 'parallel' ? 'color-mix(in srgb, var(--accent) 6%, var(--bg-secondary))' : 'var(--bg-secondary)', border: `2px solid ${judgementMode === 'parallel' ? 'var(--accent)' : 'var(--border)'}`, borderRadius: '10px', cursor: 'pointer' }}
                >
                  <div style={{ fontSize: '14px', fontWeight: '700', marginBottom: '6px' }}>方案1：并行判定</div>
                  <div style={{ fontSize: '12px', color: 'var(--text-muted)', lineHeight: '1.5' }}>小模型和大模型各自独立判定，结果综合汇总。</div>
                </div>
                <div
                  onClick={() => updateField('judgement_mode', 'serial')}
                  style={{ padding: '14px', background: judgementMode === 'serial' ? 'color-mix(in srgb, var(--accent) 6%, var(--bg-secondary))' : 'var(--bg-secondary)', border: `2px solid ${judgementMode === 'serial' ? 'var(--accent)' : 'var(--border)'}`, borderRadius: '10px', cursor: 'pointer' }}
                >
                  <div style={{ fontSize: '14px', fontWeight: '700', marginBottom: '6px' }}>方案2：串行判定</div>
                  <div style={{ fontSize: '12px', color: 'var(--text-muted)', lineHeight: '1.5' }}>小模型分流 → 灰区大模型回捞 → 后置过滤。</div>
                </div>
              </div>

              {judgementMode === 'parallel' && (
                <>
                  <h4 style={{ fontSize: '15px', marginBottom: '12px', color: 'var(--text-primary)' }}>⚖️ 并行判定配置</h4>
                  <div className="form-group" style={{ marginBottom: '20px' }}>
                    <label>判定策略</label>
                    {overrideToggle('verdict_strategy', String(mainSettings?.verdict_strategy || 'strict'))}
                    <select style={{ width: '100%' }} value={effective('verdict_strategy') || 'strict'} onChange={e => updateField('verdict_strategy', e.target.value)}>
                      <option value="strict">从严判定（只升不降）</option>
                      <option value="lenient">从宽判定（只降不升）</option>
                      <option value="llm_based">以大模型结果为准</option>
                    </select>
                  </div>

                  <h4 style={{ fontSize: '15px', marginBottom: '12px', color: 'var(--text-primary)' }}>🧬 AI 篡改判定阈值-小模型</h4>
                  <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '16px', marginBottom: '12px' }}>
                    <div className="form-group">
                      <label>高风险阈值 (High)</label>
                      {overrideToggle('ai_high_threshold', String(mainSettings?.ai_high_threshold ?? 0.6))}
                      <input type="number" step="0.05" value={effective('ai_high_threshold') ?? 0.6} onChange={e => updateField('ai_high_threshold', parseFloat(e.target.value))} />
                    </div>
                    <div className="form-group">
                      <label>疑似阈值 (Medium)</label>
                      {overrideToggle('ai_medium_threshold', String(mainSettings?.ai_medium_threshold ?? 0.4))}
                      <input type="number" step="0.05" value={effective('ai_medium_threshold') ?? 0.4} onChange={e => updateField('ai_medium_threshold', parseFloat(e.target.value))} />
                    </div>
                  </div>

                  <h4 style={{ fontSize: '15px', marginTop: '24px', marginBottom: '12px', color: 'var(--text-primary)' }}>📊 PS 篡改判定阈值-小模型</h4>
                  <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '16px', marginBottom: '12px' }}>
                    <div className="form-group">
                      <label>篡改判定阈值 (Fake)</label>
                      {overrideToggle('tamper_fake_threshold', String(mainSettings?.tamper_fake_threshold ?? 0.65))}
                      <input type="number" step="0.05" value={effective('tamper_fake_threshold') ?? 0.65} onChange={e => updateField('tamper_fake_threshold', parseFloat(e.target.value))} />
                    </div>
                    <div className="form-group">
                      <label>疑似判定阈值 (Suspect)</label>
                      {overrideToggle('tamper_medium_threshold', String(mainSettings?.tamper_medium_threshold ?? 0.45))}
                      <input type="number" step="0.05" value={effective('tamper_medium_threshold') ?? 0.45} onChange={e => updateField('tamper_medium_threshold', parseFloat(e.target.value))} />
                    </div>
                  </div>
                  <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '16px', marginBottom: '12px' }}>
                    <div className="form-group">
                      <label>正常判定阈值 (Real)</label>
                      {overrideToggle('tamper_strong_threshold', String(mainSettings?.tamper_strong_threshold ?? 0.25))}
                      <input type="number" step="0.05" value={effective('tamper_strong_threshold') ?? 0.25} onChange={e => updateField('tamper_strong_threshold', parseFloat(e.target.value))} />
                    </div>
                    <div className="form-group">
                      <label>强证据阈值 (Strong)</label>
                      {overrideToggle('tamper_strong_evidence_threshold', String(mainSettings?.tamper_strong_evidence_threshold ?? 0.8))}
                      <input type="number" step="0.05" value={effective('tamper_strong_evidence_threshold') ?? 0.8} onChange={e => updateField('tamper_strong_evidence_threshold', parseFloat(e.target.value))} />
                    </div>
                  </div>

                  <div className="form-group" style={{ marginTop: '16px' }}>
                    <label>MVSS 篡改面积上限 (Max Area Ratio)</label>
                    {overrideToggle('mvss_max_tampered_ratio', String(mainSettings?.mvss_max_tampered_ratio ?? 0.15))}
                    <input type="number" step="0.01" value={effective('mvss_max_tampered_ratio') ?? 0.15} onChange={e => updateField('mvss_max_tampered_ratio', parseFloat(e.target.value))} />
                  </div>
                </>
              )}

              {judgementMode === 'serial' && (
                <>
                  <h4 style={{ fontSize: '15px', marginBottom: '12px', color: 'var(--text-primary)' }}>📊 AI 篡改判定阈值-小模型</h4>
                  {overrideToggle('serial_thresholds', mainSettings?.serial_thresholds ? '已配置' : '默认')}

                  {/* 小模型切换 pills */}
                  <div style={{ display: 'flex', gap: 0, borderRadius: '8px', overflow: 'hidden', border: '1px solid var(--border)', marginBottom: '14px' }}>
                    {([
                      ['all', '全部小模型'],
                      ['aide', 'AIDE'],
                      ['doctamper', 'DocTamper'],
                    ] as ['all' | 'aide' | 'doctamper', string][]).map(([key, label]) => (
                      <button
                        key={key}
                        onClick={() => setSerialModelTab(key)}
                        style={{
                          padding: '7px 14px',
                          fontSize: '12px',
                          fontWeight: 600,
                          cursor: 'pointer',
                          background: serialModelTab === key ? 'var(--accent)' : 'var(--bg-secondary)',
                          color: serialModelTab === key ? '#fff' : 'var(--text-muted)',
                          border: 'none',
                          borderLeft: key === 'all' ? 'none' : '1px solid var(--border)',
                          transition: 'all .15s',
                        }}
                      >
                        {label}
                      </button>
                    ))}
                  </div>

                  {(() => {
                    const key = serialModelTab;
                    const th = (effective('serial_thresholds')?.[key]) || DEFAULT_SERIAL_THRESHOLDS[key];
                    const realPct = Math.max(0, Math.min(100, th.real * 100));
                    const fakePct = Math.max(0, Math.min(100, th.fake * 100));
                    const grayPct = Math.max(0, fakePct - realPct);
                    const realWidth = realPct;
                    const grayWidth = grayPct;
                    const fakeWidth = 100 - realPct - grayPct;
                    const hints: Record<typeof key, string> = {
                      all: '均值',
                      aide: 'AIDE 均值',
                      doctamper: 'DocTamper 均值',
                    };
                    return (
                      <div style={{ padding: '12px', background: 'var(--bg-secondary)', borderRadius: '8px', border: '1px solid var(--border)' }}>
                        <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '12px' }}>
                          <div className="form-group">
                            <label>判定为篡改的阈值 (FAKE)</label>
                            <div style={{ display: 'flex', alignItems: 'center', gap: '12px' }}>
                              <input type="range" min="0" max="1" step="0.05" value={th.fake} onChange={e => updateSerialThreshold(key, 'fake', parseFloat(e.target.value))} style={{ flex: 1 }} />
                              <span style={{ minWidth: '44px', textAlign: 'center', fontFamily: 'monospace', fontWeight: '600', color: 'var(--accent)' }}>{th.fake.toFixed(2)}</span>
                            </div>
                            <p className="form-hint">{hints[key]} ≥ 此值 → 直接判定为篡改</p>
                          </div>
                          <div className="form-group">
                            <label>判定为正常的阈值 (REAL)</label>
                            <div style={{ display: 'flex', alignItems: 'center', gap: '12px' }}>
                              <input type="range" min="0" max="1" step="0.05" value={th.real} onChange={e => updateSerialThreshold(key, 'real', parseFloat(e.target.value))} style={{ flex: 1 }} />
                              <span style={{ minWidth: '44px', textAlign: 'center', fontFamily: 'monospace', fontWeight: '600', color: 'var(--accent)' }}>{th.real.toFixed(2)}</span>
                            </div>
                            <p className="form-hint">{hints[key]} &lt; 此值 → 压制为正常</p>
                          </div>
                        </div>

                        {/* 三区间可视化 bar */}
                        <div style={{ display: 'flex', height: '24px', borderRadius: '6px', overflow: 'hidden', fontSize: '10px', fontWeight: 600, color: '#fff', marginTop: '8px', marginBottom: '4px' }}>
                          <div style={{ width: `${realWidth}%`, background: 'var(--green)', display: 'flex', alignItems: 'center', justifyContent: 'center', transition: 'width .3s' }}>REAL &lt;{th.real.toFixed(2)}</div>
                          <div style={{ width: `${grayWidth}%`, background: 'var(--yellow)', color: '#1a1a2e', display: 'flex', alignItems: 'center', justifyContent: 'center', transition: 'width .3s' }}>灰区 → 回捞</div>
                          <div style={{ width: `${fakeWidth}%`, background: 'var(--red)', display: 'flex', alignItems: 'center', justifyContent: 'center', transition: 'width .3s' }}>FAKE ≥{th.fake.toFixed(2)}</div>
                        </div>
                        <p style={{ fontSize: '12px', color: 'var(--yellow)', marginTop: '4px' }}>
                          ⚠️ 真实阈值必须 &lt; 篡改阈值。中间灰区将进入大模型回捞。
                        </p>
                      </div>
                    );
                  })()}

                  <h4 style={{ fontSize: '15px', marginTop: '24px', marginBottom: '12px', color: 'var(--text-primary)' }}>🛡️ 二次后置过滤</h4>
                  {overrideToggle('post_filter_enabled', mainSettings?.post_filter_enabled === false ? '关闭' : '开启')}
                  <div style={{ padding: '16px', background: 'var(--bg-secondary)', border: '1px solid var(--border)', borderRadius: '10px', marginBottom: '16px', fontSize: '12px', lineHeight: '2' }}>
                    <div style={{ color: 'var(--red)', fontWeight: 700 }}>触发条件：VLM 判定 = "high"</div>
                    <div style={{ margin: '4px 0 4px 20px' }}>├─ 条件 1：小模型 均值（目标字段）&lt; <strong>{(effective('post_filter_mean_threshold') ?? 0.5).toFixed(2)}</strong></div>
                    <div style={{ margin: '4px 0 4px 20px' }}>├─ 条件 2：小模型 峰值（目标字段）&lt; <strong>{(effective('post_filter_max_threshold') ?? 0.8).toFixed(2)}</strong></div>
                    <div style={{ margin: '4px 0 4px 20px', fontWeight: 700, color: 'var(--yellow)' }}>└─ 两个条件<strong>同时满足</strong>（AND 逻辑）</div>
                    <div style={{ display: 'flex', gap: '24px', margin: '8px 0 0 20px' }}>
                      <div style={{ padding: '6px 12px', borderRadius: '6px', fontSize: '12px', fontWeight: 600, background: 'color-mix(in srgb, var(--green) 10%, transparent)', color: 'var(--green)', border: '1px solid color-mix(in srgb, var(--green) 20%, transparent)' }}>
                        ✅ 是 → 回退为「正常」<br />VLM 误报被纠正
                      </div>
                      <div style={{ padding: '6px 12px', borderRadius: '6px', fontSize: '12px', fontWeight: 600, background: 'color-mix(in srgb, var(--red) 10%, transparent)', color: 'var(--red)', border: '1px solid color-mix(in srgb, var(--red) 20%, transparent)' }}>
                        ❌ 否 → 维持「篡改」<br />VLM 判定被采信
                      </div>
                    </div>
                  </div>

                  <label style={{ display: 'flex', alignItems: 'center', gap: '10px', marginBottom: '12px', cursor: 'pointer' }}>
                    <input type="checkbox" checked={effective('post_filter_enabled') ?? true} onChange={e => updateField('post_filter_enabled', e.target.checked)} style={{ width: 'auto', margin: 0 }} />
                    <span style={{ fontSize: '13px', fontWeight: '500' }}>启用二次后置过滤</span>
                  </label>

                  <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '16px' }}>
                    <div className="form-group">
                      {overrideToggle('post_filter_mean_threshold', String(mainSettings?.post_filter_mean_threshold ?? 0.5))}
                      <label>小模型 均值阈值 (Mean)</label>
                      <div style={{ display: 'flex', alignItems: 'center', gap: '12px' }}>
                        <input type="range" min="0" max="1" step="0.05" value={effective('post_filter_mean_threshold') ?? 0.5} onChange={e => updateField('post_filter_mean_threshold', parseFloat(e.target.value))} style={{ flex: 1 }} />
                        <span style={{ minWidth: '44px', textAlign: 'center', fontFamily: 'monospace', fontWeight: '600', color: 'var(--accent)' }}>{(effective('post_filter_mean_threshold') ?? 0.5).toFixed(2)}</span>
                      </div>
                    </div>
                    <div className="form-group">
                      {overrideToggle('post_filter_max_threshold', String(mainSettings?.post_filter_max_threshold ?? 0.8))}
                      <label>小模型 峰值阈值 (Max Crop)</label>
                      <div style={{ display: 'flex', alignItems: 'center', gap: '12px' }}>
                        <input type="range" min="0" max="1" step="0.05" value={effective('post_filter_max_threshold') ?? 0.8} onChange={e => updateField('post_filter_max_threshold', parseFloat(e.target.value))} style={{ flex: 1 }} />
                        <span style={{ minWidth: '44px', textAlign: 'center', fontFamily: 'monospace', fontWeight: '600', color: 'var(--accent)' }}>{(effective('post_filter_max_threshold') ?? 0.8).toFixed(2)}</span>
                      </div>
                    </div>
                  </div>
                </>
              )}
            </div>
          )}
        </div>

        <div className="modal-footer" style={{ display: 'flex', justifyContent: 'space-between', marginTop: '24px' }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: '10px' }}>
            {mode === 'custom' && activeTab === 'service' && (
              <>
                <button className="btn btn-ghost" onClick={handleTest} disabled={isTesting}>
                  {isTesting ? '测试中...' : '测试连接'}
                </button>
                <span style={{ color: testColor, fontSize: '12px' }}>{testResult}</span>
              </>
            )}
          </div>
          <div style={{ display: 'flex', gap: '8px' }}>
            <button className="btn btn-ghost" onClick={onClose}>取消</button>
            <button className="btn btn-primary" onClick={handleSave} disabled={saving}>
              {saving ? '保存中...' : '保存配置'}
            </button>
          </div>
        </div>
      </div>
    </div>
  );
}
