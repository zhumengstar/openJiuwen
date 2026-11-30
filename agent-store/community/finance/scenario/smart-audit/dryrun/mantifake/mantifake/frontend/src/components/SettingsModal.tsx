import { useState, useEffect } from 'react';
import type { AppSettings } from '../types';

interface SettingsModalProps {
  onClose: () => void;
  onSave: (settings: AppSettings) => void;
}

type TabKey = 'service' | 'detectors' | 'prompt' | 'scope' | 'strategy';

export function SettingsModal({ onClose, onSave }: SettingsModalProps) {
  const [activeTab, setActiveTab] = useState<TabKey>('service');
  const [settings, setSettings] = useState<AppSettings>({
    llm_provider: '__YOUR_LLM_PROVIDER__',
    llm_base_url: '__YOUR_BASE_URL__',
    llm_api_key: '',
    llm_model: '__YOUR_MODEL_ID__',
    llm_temperature: 0.2,
  });
  const [testResult, setTestResult] = useState('');
  const [testColor, setTestColor] = useState('');
  const [isTesting, setIsTesting] = useState(false);
  const [showKey, setShowKey] = useState(false);
  const [detectors, setDetectors] = useState<{ name: string; ready: boolean; dimension: string }[]>([]);
  const [defaultPrompt, setDefaultPrompt] = useState('');
  const [serialModelTab, setSerialModelTab] = useState<'all' | 'aide' | 'doctamper'>('all');

  useEffect(() => {
    fetch('/api/detectors').then(r => r.json()).then(setDetectors).catch(console.error);
    fetch('/api/settings')
      .then(res => res.json())
      .then(data => {
        setSettings(prev => ({
          ...prev,
          llm_provider: data.llm_provider || '__YOUR_LLM_PROVIDER__',
          llm_base_url: data.llm_base_url || '__YOUR_BASE_URL__',
          llm_api_key: data.llm_api_key || '',
          llm_model: data.llm_model || '__YOUR_MODEL_ID__',
          llm_temperature: data.llm_temperature ?? 0.2,
          llm_timeout: data.llm_timeout ?? 600,
          llm_max_retries: data.llm_max_retries ?? 2,
          llm_prompt: data.llm_prompt || undefined,
          enabled_detectors: data.enabled_detectors || undefined,
          ai_high_threshold: data.ai_high_threshold ?? 0.6,
          ai_medium_threshold: data.ai_medium_threshold ?? 0.4,
          tamper_strong_threshold: data.tamper_strong_threshold ?? 0.25,
          tamper_medium_threshold: data.tamper_medium_threshold ?? 0.45,
          tamper_fake_threshold: data.tamper_fake_threshold ?? 0.65,
          tamper_strong_evidence_threshold: data.tamper_strong_evidence_threshold ?? 0.80,
          mvss_max_tampered_ratio: data.mvss_max_tampered_ratio ?? 0.15,
          verdict_strategy: data.verdict_strategy || 'strict',
          paddleocr_crop_enabled: data.paddleocr_crop_enabled ?? true,
          vlm_scope_rules: data.vlm_scope_rules ?? '',
          scope_rules: data.scope_rules ?? data.vlm_scope_rules ?? '',
          scope_rules_apply_to_aide: data.scope_rules_apply_to_aide ?? true,
          merge_scope_rules_into_prompt: data.merge_scope_rules_into_prompt ?? true,
          judgement_mode: data.judgement_mode || 'parallel',
          serial_thresholds: data.serial_thresholds || {
            all: { fake: 0.60, real: 0.30 },
            aide: { fake: 0.60, real: 0.30 },
            doctamper: { fake: 0.55, real: 0.25 },
          },
          post_filter_enabled: data.post_filter_enabled ?? true,
          post_filter_mean_threshold: data.post_filter_mean_threshold ?? 0.50,
          post_filter_max_threshold: data.post_filter_max_threshold ?? 0.80,
        }));
      })
      .catch(console.error);
    fetch('/api/default_prompt').then(r => r.json()).then(data => setDefaultPrompt(data.prompt || '')).catch(console.error);
  }, []);

  const handleTest = async () => {
    if (!settings.llm_api_key) {
      setTestResult('请先输入 API Key');
      setTestColor('var(--red)');
      return;
    }
    setIsTesting(true);
    setTestResult('');
    try {
      const res = await fetch('/api/test_llm', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ api_key: settings.llm_api_key, base_url: settings.llm_base_url, model: settings.llm_model }),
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
    try {
      await fetch('/api/settings', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(settings),
      });
      onSave(settings);
      onClose();
    } catch (e) {
      console.error(e);
    }
  };

  const aiDetectors = detectors.filter(d => d.dimension !== 'tampered');
  const tamperDetectors = detectors.filter(d => d.dimension === 'tampered');

  const renderDetectorGroup = (title: string, items: typeof detectors) => (
    <div style={{ marginBottom: '20px' }}>
      <div style={{ fontSize: '13px', fontWeight: '600', color: 'var(--text-muted)', marginBottom: '12px', textTransform: 'uppercase', letterSpacing: '0.5px' }}>
        {title}
      </div>
      <div style={{ display: 'flex', flexDirection: 'column', gap: '10px' }}>
        {items.map(d => {
          const isEnabled = settings.enabled_detectors === undefined || settings.enabled_detectors.includes(d.name);
          return (
            <label key={d.name} style={{ display: 'flex', alignItems: 'center', gap: '10px', cursor: 'pointer', fontSize: '14px', padding: '6px 8px', borderRadius: '8px', background: isEnabled ? 'var(--bg-secondary)' : 'transparent', transition: 'background 0.15s' }}>
              <input
                type="checkbox"
                checked={isEnabled}
                style={{ width: 'auto', margin: 0 }}
                onChange={e => {
                  const checked = e.target.checked;
                  let newEnabled = settings.enabled_detectors;
                  if (newEnabled === undefined) newEnabled = detectors.map(det => det.name);
                  if (checked) {
                    if (!newEnabled.includes(d.name)) newEnabled = [...newEnabled, d.name];
                  } else {
                    newEnabled = newEnabled.filter(name => name !== d.name);
                  }
                  setSettings({ ...settings, enabled_detectors: newEnabled });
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

  const currentPrompt = settings.llm_prompt || defaultPrompt;
  const judgementMode = settings.judgement_mode || 'parallel';

  // 串行模式 serial_thresholds 编辑器
  const updateSerialThreshold = (key: 'all' | 'aide' | 'doctamper', field: 'fake' | 'real', value: number) => {
    const cur = settings.serial_thresholds || { all: { fake: 0.6, real: 0.3 }, aide: { fake: 0.6, real: 0.3 }, doctamper: { fake: 0.55, real: 0.25 } };
    setSettings({
      ...settings,
      serial_thresholds: {
        ...cur,
        [key]: { ...cur[key], [field]: value },
      },
    });
  };

  return (
    <div className="modal-overlay active" style={{ display: 'flex' }}>
      <div className="modal-content active" style={{ maxWidth: '720px', maxHeight: '90vh', display: 'flex', flexDirection: 'column' }}>
        <div className="modal-header" style={{ paddingBottom: 0, borderBottom: 'none' }}>
          <div style={{ fontSize: '18px', fontWeight: '600', marginBottom: '16px' }}>主系统设置</div>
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
          {/* Tab1: Maas配置 */}
          {activeTab === 'service' && (
            <>
              <div className="form-group" style={{ marginBottom: '16px' }}>
                <label style={{ display: 'block', marginBottom: '8px' }}>LLM Provider</label>
                <select style={{ width: '100%' }} value={settings.llm_provider} onChange={e => setSettings({ ...settings, llm_provider: e.target.value })}>
                  <option value="openai">OpenAI 兼容接口</option>
                </select>
              </div>
              <div className="form-group" style={{ marginBottom: '16px' }}>
                <label style={{ display: 'block', marginBottom: '8px' }}>Base URL</label>
                <input style={{ width: '100%' }} type="text" value={settings.llm_base_url} onChange={e => setSettings({ ...settings, llm_base_url: e.target.value })} />
              </div>
              <div className="form-group" style={{ marginBottom: '16px' }}>
                <label style={{ display: 'block', marginBottom: '8px' }}>API Key</label>
                <div style={{ position: 'relative', display: 'flex', alignItems: 'center', width: '100%' }}>
                  <input type={showKey ? 'text' : 'password'} value={settings.llm_api_key} onChange={e => setSettings({ ...settings, llm_api_key: e.target.value })} style={{ width: '100%', fontFamily: 'monospace' }} placeholder="请输入 API Key" />
                  <span style={{ position: 'absolute', right: '12px', cursor: 'pointer', color: 'var(--text-muted)' }} onClick={() => setShowKey(!showKey)}>👁️</span>
                </div>
              </div>
              <div className="form-group" style={{ marginBottom: '16px' }}>
                <label style={{ display: 'block', marginBottom: '8px' }}>模型名称 (Model)</label>
                <input style={{ width: '100%' }} type="text" value={settings.llm_model} onChange={e => setSettings({ ...settings, llm_model: e.target.value })} />
              </div>
              <div className="form-group" style={{ marginBottom: '16px' }}>
                <label style={{ display: 'block', marginBottom: '8px' }}>温度 (Temperature)</label>
                <div style={{ display: 'flex', alignItems: 'center', gap: '12px' }}>
                  <input style={{ flex: 1 }} type="range" min="0" max="2" step="0.1" value={settings.llm_temperature ?? 0.2} onChange={e => setSettings({ ...settings, llm_temperature: parseFloat(e.target.value) })} />
                  <span style={{ minWidth: '40px', fontFamily: 'monospace', fontSize: '14px' }}>{settings.llm_temperature ?? 0.2}</span>
                </div>
                <p style={{ fontSize: '12px', color: 'var(--text-muted)', marginTop: '4px' }}>默认 0.2。较低值输出更确定，较高值输出更创造性。</p>
              </div>
              <div className="form-group" style={{ marginBottom: '16px' }}>
                <label style={{ display: 'block', marginBottom: '8px' }}>超时时长 (秒)</label>
                <input type="number" min="10" step="10" value={settings.llm_timeout ?? 600} onChange={e => setSettings({ ...settings, llm_timeout: parseInt(e.target.value) || 600 })} />
                <p style={{ fontSize: '12px', color: 'var(--text-muted)', marginTop: '4px' }}>默认 600。每次调用超过此时长即视为超时并立即重试。</p>
              </div>
              <div className="form-group" style={{ marginBottom: '16px' }}>
                <label style={{ display: 'block', marginBottom: '8px' }}>重试次数</label>
                <input type="number" min="0" step="1" value={settings.llm_max_retries ?? 2} onChange={e => setSettings({ ...settings, llm_max_retries: parseInt(e.target.value) || 0 })} />
                <p style={{ fontSize: '12px', color: 'var(--text-muted)', marginTop: '4px' }}>默认 2。超时/失败后立即重试的次数，超过则终止大模型调用。</p>
              </div>
            </>
          )}

          {/* Tab2: 小模型配置 */}
          {activeTab === 'detectors' && (
            <div className="form-group" style={{ marginBottom: '16px' }}>
              {/* 检测范围配置合成到提示词（与小模型页便捷同步） */}
              <label style={{ display: 'flex', alignItems: 'center', gap: '10px', marginBottom: '16px', padding: '12px 14px', background: 'var(--bg-secondary)', border: '1px solid var(--border)', borderRadius: '8px', cursor: 'pointer' }}>
                <input
                  type="checkbox"
                  checked={settings.merge_scope_rules_into_prompt ?? true}
                  style={{ width: 'auto', margin: 0 }}
                  onChange={e => setSettings({ ...settings, merge_scope_rules_into_prompt: e.target.checked })}
                />
                <div>
                  <div style={{ fontSize: '13px', fontWeight: '500' }}>将检测范围配置合成到提示词中</div>
                  <div style={{ fontSize: '12px', color: 'var(--text-muted)', marginTop: '2px' }}>
                    开启后，「检测范围配置」中的规则将自动插入大模型提示词模板 <code>{'{vlm_scope_rules}'}</code> 变量位置。完整规则编辑请见「检测范围配置」Tab。
                  </div>
                </div>
              </label>

              {/* PaddleOCR 字段裁剪 */}
              <div style={{ marginBottom: '20px', padding: '14px', background: 'var(--bg-secondary)', borderRadius: '8px', border: '1px solid var(--border)' }}>
                <div style={{ display: 'flex', alignItems: 'center', gap: '10px', marginBottom: '6px' }}>
                  <label style={{ display: 'flex', alignItems: 'center', gap: '8px', cursor: 'pointer', fontSize: '14px', fontWeight: '600' }}>
                    <input
                      type="checkbox"
                      checked={settings.paddleocr_crop_enabled ?? true}
                      style={{ width: 'auto', margin: 0 }}
                      onChange={e => setSettings({ ...settings, paddleocr_crop_enabled: e.target.checked })}
                    />
                    ✂️ PaddleOCR 字段裁剪
                  </label>
                </div>
                <p style={{ fontSize: '12px', color: 'var(--text-muted)', lineHeight: '1.5' }}>
                  开启后，检测前先对图片 OCR 定位，逐字段裁剪后再送小模型检测（方案5 串行模式必填）。关闭则直接对全图检测。<br />
                  依赖 <code>rapidocr_onnxruntime</code>，未安装时自动禁用。
                </p>
              </div>

              {renderDetectorGroup('🧬 AI 篡改检测', aiDetectors)}
              <div style={{ borderTop: '1px solid var(--border)', margin: '8px 0' }} />
              {renderDetectorGroup('🔍 PS 篡改检测', tamperDetectors)}
              <div style={{ marginTop: '16px', fontSize: '12px', color: 'var(--text-muted)', lineHeight: '1.5' }}>
                💡 未勾选的模型将被跳过，可减少计算资源消耗。
              </div>
            </div>
          )}

          {/* Tab3: 大模型配置 */}
          {activeTab === 'prompt' && (
            <div className="form-group" style={{ marginBottom: '16px' }}>
              {/* 诊断提示词 */}
              <h4 style={{ fontSize: '15px', marginBottom: '12px', color: 'var(--text-primary)' }}>📝 诊断提示词</h4>
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: '12px' }}>
                <div style={{ fontSize: '12px', color: 'var(--text-muted)' }}>
                  模板变量：<code>{'{scenario}'}</code> <code>{'{ai_score_pct}'}</code> <code>{'{tamper_score_pct}'}</code> <code>{'{tamper_verdict_json}'}</code> <code>{'{ocr_layout_json}'}</code> <code>{'{detector_results_json}'}</code> <code>{'{vlm_scope_rules}'}</code>
                </div>
                <button className="btn btn-ghost" style={{ fontSize: '12px', padding: '4px 10px' }} onClick={() => setSettings({ ...settings, llm_prompt: undefined })}>
                  恢复默认
                </button>
              </div>
              <textarea
                value={currentPrompt}
                onChange={e => setSettings({ ...settings, llm_prompt: e.target.value })}
                style={{ width: '100%', minHeight: '200px', fontFamily: 'monospace', fontSize: '12px', lineHeight: '1.6', padding: '12px', borderRadius: '8px', border: '1px solid var(--border)', background: 'var(--bg-secondary)', color: 'var(--text)', resize: 'vertical' }}
              />
              <p style={{ fontSize: '12px', color: 'var(--text-muted)', marginTop: '6px', lineHeight: '1.5' }}>
                提示词模板中的 <code>{'{vlm_scope_rules}'}</code> 变量将由「检测范围配置」Tab 的内容填充（受该 Tab 的「对 VLM 提示词生效」开关控制）。
              </p>
            </div>
          )}

          {/* Tab: 检测范围配置 */}
          {activeTab === 'scope' && (
            <div className="form-group">
              <h4 style={{ fontSize: '15px', marginBottom: '12px', color: 'var(--text-primary)' }}>检测范围配置</h4>
              <p style={{ fontSize: '12px', color: 'var(--text-muted)', marginBottom: '12px', lineHeight: '1.5' }}>
                定义各场景下应重点校验的字段范围。每行一个场景，格式：<code>票根类型：检测字段1，检测字段2</code>。
                该规则<b>同时对 AIDE 字段过滤和大模型提示词生效</b>，是全局配置。
              </p>
              <textarea
                value={settings.scope_rules || ''}
                onChange={e => setSettings({ ...settings, scope_rules: e.target.value, vlm_scope_rules: e.target.value })}
                placeholder={'足球票：姓名，座位号，比赛时间，比赛场地，参赛双方，赛区，球票编码\n发票：发票代码，发票号码，开票日期，金额，购方名称，销方名称'}
                style={{ width: '100%', minHeight: '120px', fontSize: '13px', lineHeight: '1.6', padding: '12px', borderRadius: '8px', border: '1px solid var(--border)', background: 'var(--bg-secondary)', color: 'var(--text)', resize: 'vertical', fontFamily: 'monospace' }}
              />

              <h4 style={{ fontSize: '14px', marginTop: '24px', marginBottom: '10px', color: 'var(--text-primary)' }}>生效范围</h4>

              <label style={{ display: 'flex', alignItems: 'center', gap: '10px', padding: '12px 14px', background: 'var(--bg-secondary)', border: '1px solid var(--border)', borderRadius: '8px', cursor: 'pointer', marginBottom: '10px' }}>
                <input
                  type="checkbox"
                  checked={settings.scope_rules_apply_to_aide ?? true}
                  style={{ width: 'auto', margin: 0 }}
                  onChange={e => setSettings({ ...settings, scope_rules_apply_to_aide: e.target.checked })}
                />
                <div>
                  <div style={{ fontSize: '13px', fontWeight: '500' }}>对 AIDE 字段过滤生效</div>
                  <div style={{ fontSize: '12px', color: 'var(--text-muted)', marginTop: '2px' }}>
                    开启后，AIDE 字段级检测将剔除广告/赞助商/温馨提示等非关键篡改字段，只对关键文字字段计算 mean/max，避免误报。
                  </div>
                </div>
              </label>

              <label style={{ display: 'flex', alignItems: 'center', gap: '10px', padding: '12px 14px', background: 'var(--bg-secondary)', border: '1px solid var(--border)', borderRadius: '8px', cursor: 'pointer' }}>
                <input
                  type="checkbox"
                  checked={settings.merge_scope_rules_into_prompt ?? true}
                  style={{ width: 'auto', margin: 0 }}
                  onChange={e => setSettings({ ...settings, merge_scope_rules_into_prompt: e.target.checked })}
                />
                <div>
                  <div style={{ fontSize: '13px', fontWeight: '500' }}>对 VLM 提示词生效</div>
                  <div style={{ fontSize: '12px', color: 'var(--text-muted)', marginTop: '2px' }}>
                    开启后，本规则将插入大模型提示词模板中 <code>{'{vlm_scope_rules}'}</code> 变量位置，引导大模型聚焦关键字段。
                  </div>
                </div>
              </label>

              <p style={{ fontSize: '12px', color: 'var(--text-muted)', marginTop: '14px', lineHeight: '1.5' }}>
                场景配置中可覆盖此处的默认范围。未被覆盖的场景将沿用上方定义。
              </p>
            </div>
          )}

          {/* Tab4: 判定策略配置 */}
          {activeTab === 'strategy' && (
            <div className="form-group">
              {/* 判定策略选择 */}
              <h4 style={{ fontSize: '15px', marginBottom: '12px', color: 'var(--text-primary)' }}>🧭 判定策略选择</h4>
              <p style={{ fontSize: '12px', color: 'var(--text-muted)', marginBottom: '16px', lineHeight: '1.5' }}>
                选择综合判定的策略。不同策略决定了小模型和大模型如何协同工作。
              </p>
              <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '12px', marginBottom: '20px' }}>
                <div
                  onClick={() => setSettings({ ...settings, judgement_mode: 'parallel' })}
                  style={{ padding: '14px', background: judgementMode === 'parallel' ? 'color-mix(in srgb, var(--accent) 6%, var(--bg-secondary))' : 'var(--bg-secondary)', border: `2px solid ${judgementMode === 'parallel' ? 'var(--accent)' : 'var(--border)'}`, borderRadius: '10px', cursor: 'pointer' }}
                >
                  <div style={{ fontSize: '14px', fontWeight: '700', marginBottom: '6px' }}>方案1：并行判定</div>
                  <div style={{ fontSize: '12px', color: 'var(--text-muted)', lineHeight: '1.5' }}>小模型和大模型各自独立判定，结果综合汇总。适用于通用场景。</div>
                  <div style={{ marginTop: '10px', fontSize: '11px', color: 'var(--text-muted)', fontFamily: 'monospace', background: 'var(--bg)', padding: '8px', borderRadius: '6px' }}>小模型分 + 大模型分 → 综合判定</div>
                </div>
                <div
                  onClick={() => setSettings({ ...settings, judgement_mode: 'serial' })}
                  style={{ padding: '14px', background: judgementMode === 'serial' ? 'color-mix(in srgb, var(--accent) 6%, var(--bg-secondary))' : 'var(--bg-secondary)', border: `2px solid ${judgementMode === 'serial' ? 'var(--accent)' : 'var(--border)'}`, borderRadius: '10px', cursor: 'pointer', position: 'relative' }}
                >
                  <div style={{ fontSize: '14px', fontWeight: '700', marginBottom: '6px' }}>方案2：串行判定</div>
                  <div style={{ fontSize: '12px', color: 'var(--text-muted)', lineHeight: '1.5' }}>小模型先分流：高分直接判篡改，低分直接判正常，灰区才送大模型回捞。回捞结果需二次校验。</div>
                  <div style={{ marginTop: '10px', fontSize: '11px', color: 'var(--text-muted)', fontFamily: 'monospace', background: 'var(--bg)', padding: '8px', borderRadius: '6px' }}>小模型分流 → FAKE/REAL/灰区<br />灰区 → 大模型回捞 → 后置校验</div>
                </div>
              </div>

              {/* 方案1 并行配置 */}
              {judgementMode === 'parallel' && (
                <>
                  <h4 style={{ fontSize: '15px', marginBottom: '12px', color: 'var(--text-primary)' }}>⚖️ 并行判定配置</h4>
                  <div className="form-group" style={{ marginBottom: '20px' }}>
                    <label>判定策略</label>
                    <select style={{ width: '100%' }} value={settings.verdict_strategy || 'strict'} onChange={e => setSettings({ ...settings, verdict_strategy: e.target.value })}>
                      <option value="strict">从严判定（只升不降）</option>
                      <option value="lenient">从宽判定（只降不升）</option>
                      <option value="llm_based">以大模型结果为准</option>
                    </select>
                    <p className="form-hint">控制「大模型诊断结论」如何调整「综合业务结论」的风险等级。</p>
                  </div>

                  <h4 style={{ fontSize: '15px', marginBottom: '12px', color: 'var(--text-primary)' }}>🧬 AI 篡改判定阈值-小模型</h4>
                  <p style={{ fontSize: '12px', color: 'var(--text-muted)', marginBottom: '12px' }}>并行判定下，AI 生成检测（MVSS-Net / UnisS）结果的判定阈值。</p>
                  <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '16px', marginBottom: '12px' }}>
                    <div className="form-group">
                      <label>高风险阈值 (High)</label>
                      <input type="number" step="0.05" value={settings.ai_high_threshold ?? 0.6} onChange={e => setSettings({ ...settings, ai_high_threshold: parseFloat(e.target.value) })} />
                      <p className="form-hint">置信度 ≥ 此值 → 判定 AI 生成</p>
                    </div>
                    <div className="form-group">
                      <label>疑似阈值 (Medium)</label>
                      <input type="number" step="0.05" value={settings.ai_medium_threshold ?? 0.4} onChange={e => setSettings({ ...settings, ai_medium_threshold: parseFloat(e.target.value) })} />
                      <p className="form-hint">置信度在此区间 → 建议人工复核</p>
                    </div>
                  </div>

                  <h4 style={{ fontSize: '15px', marginTop: '24px', marginBottom: '12px', color: 'var(--text-primary)' }}>📊 PS 篡改判定阈值-小模型</h4>
                  <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '16px', marginBottom: '12px' }}>
                    <div className="form-group">
                      <label>篡改判定阈值 (Fake)</label>
                      <input type="number" step="0.05" value={settings.tamper_fake_threshold ?? 0.65} onChange={e => setSettings({ ...settings, tamper_fake_threshold: parseFloat(e.target.value) })} />
                      <p className="form-hint">tamper_score_pct ≥ 此值 → 判定篡改</p>
                    </div>
                    <div className="form-group">
                      <label>疑似判定阈值 (Suspect)</label>
                      <input type="number" step="0.05" value={settings.tamper_medium_threshold ?? 0.45} onChange={e => setSettings({ ...settings, tamper_medium_threshold: parseFloat(e.target.value) })} />
                      <p className="form-hint">tamper_score_pct 在此区间 → 建议人工复核</p>
                    </div>
                  </div>
                  <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '16px', marginBottom: '12px' }}>
                    <div className="form-group">
                      <label>正常判定阈值 (Real)</label>
                      <input type="number" step="0.05" value={settings.tamper_strong_threshold ?? 0.25} onChange={e => setSettings({ ...settings, tamper_strong_threshold: parseFloat(e.target.value) })} />
                      <p className="form-hint">tamper_score_pct &lt; 此值 → 判定正常</p>
                    </div>
                    <div className="form-group">
                      <label>强证据阈值 (Strong)</label>
                      <input type="number" step="0.05" value={settings.tamper_strong_evidence_threshold ?? 0.80} onChange={e => setSettings({ ...settings, tamper_strong_evidence_threshold: parseFloat(e.target.value) })} />
                      <p className="form-hint">区域局部峰值 ≥ 此值 → 强证据支持篡改</p>
                    </div>
                  </div>

                  <div className="form-group" style={{ marginTop: '16px' }}>
                    <label>MVSS 篡改面积上限 (Max Area Ratio)</label>
                    <input type="number" step="0.01" value={settings.mvss_max_tampered_ratio ?? 0.15} onChange={e => setSettings({ ...settings, mvss_max_tampered_ratio: parseFloat(e.target.value) })} />
                    <p className="form-hint">默认 0.15。MVSS-Net 检测到的篡改面积占比超过此阈值时，判定为篡改。</p>
                  </div>
                </>
              )}

              {/* 方案2 串行配置 */}
              {judgementMode === 'serial' && (
                <>
                  <h4 style={{ fontSize: '15px', marginBottom: '12px', color: 'var(--text-primary)' }}>📊 AI 篡改判定阈值-小模型</h4>
                  <p style={{ fontSize: '12px', color: 'var(--text-muted)', marginBottom: '12px' }}>
                    串行判定下，小模型先按以下阈值做三区间分流：高分直接判篡改，低分直接判正常，灰区进入大模型回捞。
                  </p>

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
                    const th = settings.serial_thresholds?.[key] || { fake: 0.6, real: 0.3 };
                    const fakePct = Math.max(0, Math.min(100, th.fake * 100));
                    const realPct = Math.max(0, Math.min(fakePct, th.real * 100));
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

                  {/* 二次后置过滤 */}
                  <h4 style={{ fontSize: '15px', marginTop: '24px', marginBottom: '12px', color: 'var(--text-primary)' }}>🛡️ 二次后置过滤</h4>
                  <p style={{ fontSize: '12px', color: 'var(--text-muted)', marginBottom: '12px' }}>
                    大模型在灰区回捞判 high 后，用小模型证据二次校验，减少大模型误报。
                  </p>

                  {/* pf-flow 可视化 */}
                  <div style={{ padding: '16px', background: 'var(--bg-secondary)', border: '1px solid var(--border)', borderRadius: '10px', marginBottom: '16px', fontSize: '12px', lineHeight: '2' }}>
                    <div style={{ color: 'var(--red)', fontWeight: 700 }}>触发条件：VLM 判定 = "high"</div>
                    <div style={{ margin: '4px 0 4px 20px' }}>├─ 条件 1：小模型 均值（目标字段）&lt; <strong>{(settings.post_filter_mean_threshold ?? 0.5).toFixed(2)}</strong></div>
                    <div style={{ margin: '4px 0 4px 20px' }}>├─ 条件 2：小模型 峰值（目标字段）&lt; <strong>{(settings.post_filter_max_threshold ?? 0.8).toFixed(2)}</strong></div>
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
                    <input type="checkbox" checked={settings.post_filter_enabled ?? true} style={{ width: 'auto', margin: 0 }} onChange={e => setSettings({ ...settings, post_filter_enabled: e.target.checked })} />
                    <span style={{ fontSize: '13px', fontWeight: '500' }}>启用二次后置过滤</span>
                  </label>

                  <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '16px' }}>
                    <div className="form-group">
                      <label>小模型 均值阈值 (Mean)</label>
                      <div style={{ display: 'flex', alignItems: 'center', gap: '12px' }}>
                        <input type="range" min="0" max="1" step="0.05" value={settings.post_filter_mean_threshold ?? 0.5} onChange={e => setSettings({ ...settings, post_filter_mean_threshold: parseFloat(e.target.value) })} style={{ flex: 1 }} />
                        <span style={{ minWidth: '44px', textAlign: 'center', fontFamily: 'monospace', fontWeight: '600', color: 'var(--accent)' }}>{(settings.post_filter_mean_threshold ?? 0.5).toFixed(2)}</span>
                      </div>
                      <p className="form-hint">VLM 判 high 后，小模型 mean &lt; 此值 → 疑似误报</p>
                    </div>
                    <div className="form-group">
                      <label>小模型 峰值阈值 (Max Crop)</label>
                      <div style={{ display: 'flex', alignItems: 'center', gap: '12px' }}>
                        <input type="range" min="0" max="1" step="0.05" value={settings.post_filter_max_threshold ?? 0.8} onChange={e => setSettings({ ...settings, post_filter_max_threshold: parseFloat(e.target.value) })} style={{ flex: 1 }} />
                        <span style={{ minWidth: '44px', textAlign: 'center', fontFamily: 'monospace', fontWeight: '600', color: 'var(--accent)' }}>{(settings.post_filter_max_threshold ?? 0.8).toFixed(2)}</span>
                      </div>
                      <p className="form-hint">所有裁剪区 max &lt; 此值 → 疑似误报</p>
                    </div>
                  </div>
                  <p style={{ fontSize: '12px', color: 'var(--text-muted)', marginTop: '8px' }}>
                    判定逻辑：<strong>mean &lt; 均值阈值 AND max &lt; 峰值阈值</strong> → 两个条件同时满足时回退为正常；任一不满足则维持篡改。
                  </p>
                </>
              )}
            </div>
          )}
        </div>

        <div className="modal-footer" style={{ display: 'flex', justifyContent: 'space-between', marginTop: '24px' }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: '10px' }}>
            {activeTab === 'service' && (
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
            <button className="btn btn-primary" onClick={handleSave}>保存设置</button>
          </div>
        </div>
      </div>
    </div>
  );
}
