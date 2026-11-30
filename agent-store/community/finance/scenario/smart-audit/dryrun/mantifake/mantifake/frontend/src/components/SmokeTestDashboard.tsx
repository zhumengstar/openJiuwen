import { useState, useEffect } from 'react';

interface ExpectedResult {
  expected_ai_risk?: string;
  expected_tamper_risk?: string;
  expected_verdict?: string;
  expected_detectors_ok?: string[];
  expected_fields?: Record<string, string>;
}

interface Testcase {
  id: string;
  name: string;
  image_count: number;
  has_expected: boolean;
}

type ItemStatus = 'idle' | 'running' | 'pass' | 'fail' | 'error';

interface DetectorProgress {
  status: 'running' | 'done' | 'error';
  start_time: number;
  elapsed_ms?: number;
  result?: any;
}

interface TestItem {
  filename: string;
  expected: ExpectedResult;
  status: ItemStatus;
  progressMsg: string;
  resultData?: any;
  errorMsg?: string;
  failReasons: string[];
  local_path: string;
  startTime?: number;
  endTime?: number;
  selected?: boolean;
  detectorProgress?: Record<string, DetectorProgress>;
}

interface Props {
  activeScenario: string;
  enableLlmJudgement: boolean;
}

const RISK_LABELS: Record<string, string> = {
  low: '低风险',
  medium: '中风险',
  high: '高风险',
};

const VERDICT_LABELS: Record<string, string> = {
  pass: '通过',
  tampered_suspected: '疑似篡改',
  ai_suspected: 'AI生成嫌疑',
  review_recommended: '建议复核',
  high_risk: '高风险',
};

function Timer({ startTime, endTime }: { startTime?: number; endTime?: number }) {
  const [now, setNow] = useState(Date.now());

  useEffect(() => {
    if (!startTime || endTime) return;
    const interval = setInterval(() => setNow(Date.now()), 100);
    return () => clearInterval(interval);
  }, [startTime, endTime]);

  if (!startTime) return null;

  const end = endTime || now;
  const elapsed = Math.max(0, end - startTime);
  const seconds = (elapsed / 1000).toFixed(1);

  return (
    <span style={{ fontSize: '12px', color: 'var(--text-secondary)', fontFamily: 'monospace' }}>
      {seconds}s
    </span>
  );
}

function StatusBadge({ status }: { status: ItemStatus }) {
  const map: Record<ItemStatus, { label: string; color: string }> = {
    idle: { label: '等待', color: '#8b949e' },
    running: { label: '运行中', color: '#f0883e' },
    pass: { label: '✅ 通过', color: '#3fb950' },
    fail: { label: '❌ 失败', color: '#f85149' },
    error: { label: '💥 错误', color: '#f85149' },
  };
  const s = map[status];
  return (
    <span style={{
      padding: '2px 10px',
      borderRadius: '12px',
      fontSize: '12px',
      fontWeight: 600,
      background: s.color + '22',
      color: s.color,
      border: `1px solid ${s.color}44`,
    }}>
      {s.label}
    </span>
  );
}


function EditableCompareRow({ 
  label, 
  expected, 
  actual, 
  match, 
  options, 
  onExpectedChange,
  isMultiSelect
}: { 
  label: string; 
  expected?: string; 
  actual?: string; 
  match?: boolean; 
  options: Record<string, string>;
  onExpectedChange: (val: string) => void;
  isMultiSelect?: boolean;
}) {
  const [open, setOpen] = useState(false);
  const vals = expected ? expected.split(',') : [];

  const handleMultiToggle = (k: string) => {
    if (k === 'pass' || k === '') {
      onExpectedChange(k);
    } else {
      let newVals = vals.filter(x => x !== 'pass' && x !== '');
      if (newVals.includes(k)) newVals = newVals.filter(x => x !== k);
      else newVals.push(k);
      onExpectedChange(newVals.join(','));
    }
  };

  const multiLabel = vals.length > 0 ? vals.map(v => options[v] || v).join(', ') : '选择预期';
  const selectableOptions = isMultiSelect ? ['pass', 'tampered_suspected', 'ai_suspected'] : Object.keys(options);

  return (
    <div style={{ display: 'flex', gap: '8px', alignItems: 'center', marginBottom: '4px', fontSize: '12px' }}>
      <span style={{ color: 'var(--text-secondary)', minWidth: '80px' }}>{label}</span>
      {isMultiSelect ? (
        <div style={{ position: 'relative', display: 'inline-block' }}>
          <div 
            onClick={() => setOpen(!open)}
            style={{
              padding: '0 4px 0 8px', borderRadius: '4px', fontWeight: 500,
              background: match === undefined ? '#8b949e22' : match ? '#3fb95022' : '#f8514922',
              color: match === undefined ? '#8b949e' : match ? '#3fb950' : '#f85149',
              border: `1px solid ${match === undefined ? '#8b949e44' : match ? '#3fb95044' : '#f8514944'}`,
              cursor: 'pointer', userSelect: 'none', display: 'flex', alignItems: 'center', justifyContent: 'space-between',
              height: '24px', boxSizing: 'border-box', minWidth: '100px', gap: '8px'
            }}
          >
            <span style={{ lineHeight: '1' }}>{multiLabel}</span>
            <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round"><path d="m6 9 6 6 6-6"/></svg>
          </div>
          {open && (
            <>
              <div style={{ position: 'fixed', inset: 0, zIndex: 9 }} onClick={() => setOpen(false)} />
              <div style={{
                position: 'absolute', top: '100%', left: 0, marginTop: '4px',
                background: 'var(--bg-primary, #ffffff)', border: '1px solid var(--border-color, #d0d7de)',
                borderRadius: '6px', boxShadow: '0 4px 12px rgba(0,0,0,0.15)',
                zIndex: 10, padding: '4px', minWidth: '130px', display: 'flex', flexDirection: 'column', gap: '2px'
              }}>
                <label style={{ display: 'flex', alignItems: 'center', gap: '6px', padding: '4px 8px', cursor: 'pointer', borderRadius: '4px', color: 'var(--text-primary)' }} onClick={(e) => e.stopPropagation()}>
                  <input type="checkbox" checked={vals.length === 0} onChange={() => { onExpectedChange(''); setOpen(false); }} /> 选择预期
                </label>
                {selectableOptions.map(k => (
                  <label key={k} style={{
                    display: 'flex', alignItems: 'center', gap: '6px', padding: '4px 8px', cursor: 'pointer', borderRadius: '4px',
                    background: vals.includes(k) ? 'var(--bg-secondary, #f6f8fa)' : 'transparent', color: 'var(--text-primary)',
                  }} onClick={(e) => e.stopPropagation()}>
                    <input type="checkbox" checked={vals.includes(k)} onChange={() => { handleMultiToggle(k); if (k === 'pass') setOpen(false); }} /> {options[k]}
                  </label>
                ))}
              </div>
            </>
          )}
        </div>
      ) : (
        <select
          value={expected || ''}
          onChange={(e) => onExpectedChange(e.target.value)}
          style={{
            padding: '0 4px', borderRadius: '4px', fontWeight: 500,
            background: match === undefined ? '#8b949e22' : match ? '#3fb95022' : '#f8514922',
            color: match === undefined ? '#8b949e' : match ? '#3fb950' : '#f85149',
            border: `1px solid ${match === undefined ? '#8b949e44' : match ? '#3fb95044' : '#f8514944'}`,
            outline: 'none', cursor: 'pointer',
            height: '24px', boxSizing: 'border-box', minWidth: '100px'
          }}
        >
          <option value="" disabled>选择预期</option>
          {selectableOptions.map(k => (
            <option key={k} value={k}>{options[k]}</option>
          ))}
        </select>
      )}
      <span style={{ color: 'var(--text-secondary)' }}>→</span>
      <span style={{
        padding: '1px 8px', borderRadius: '4px', fontWeight: 500,
        background: match === undefined ? '#8b949e22' : match ? '#3fb95022' : '#f8514922',
        color: match === undefined ? '#8b949e' : match ? '#3fb950' : '#f85149',
        border: `1px solid ${match === undefined ? '#8b949e44' : match ? '#3fb95044' : '#f8514944'}`,
      }}>
        实际: {actual || '-'}
      </span>
      {match !== undefined && (
        <span style={{ fontSize: '14px' }}>{match ? '✅' : '❌'}</span>
      )}
    </div>
  );
}

function TestItemCard({ 
  item, 
  index, 
  onToggleSelect,
  caseId,
  onExpectedUpdate,
  onReload
}: { 
  item: TestItem; 
  index: number; 
  onToggleSelect: () => void;
  caseId: string;
  onExpectedUpdate: (filename: string, newExpected: ExpectedResult) => void;
  onReload: () => void;
}) {
  const [expanded, setExpanded] = useState(false);
  const [isFullscreen, setIsFullscreen] = useState(false);
  const [isRenaming, setIsRenaming] = useState(false);
  const [newFilename, setNewFilename] = useState(item.filename);

  const handleRename = async (e?: React.MouseEvent | React.KeyboardEvent | React.FocusEvent) => {
    if (e) { e.stopPropagation(); }
    if (!newFilename || newFilename === item.filename) {
      setIsRenaming(false);
      setNewFilename(item.filename);
      return;
    }
    
    try {
      const res = await fetch(`/api/smoke_testcases/${caseId}/rename`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ old_filename: item.filename, new_filename: newFilename })
      });
      if (res.ok) {
        setIsRenaming(false);
        onReload();
      } else {
        alert('重命名失败: ' + (await res.json()).error);
        setNewFilename(item.filename);
        setIsRenaming(false);
      }
    } catch (err) {
      alert('重命名出错: ' + String(err));
      setNewFilename(item.filename);
      setIsRenaming(false);
    }
  };
  const cardBg = item.status === 'pass' ? '#3fb95008' : item.status === 'fail' || item.status === 'error' ? '#f8514908' : 'var(--bg-card, white)';
  const borderColor = item.status === 'pass' ? '#3fb95033' : item.status === 'fail' || item.status === 'error' ? '#f8514933' : 'var(--border-color, #e1e4e8)';

  const actualAiRisk = item.resultData?.ai_verdict?.risk_level;
  const actualTamperRisk = item.resultData?.tamper_verdict?.risk_level;
  const actualVerdict = item.resultData?.final_business_verdict?.verdict;
  
  const expectedAiRisk = item.expected?.expected_ai_risk;
  const expectedTamperRisk = item.expected?.expected_tamper_risk;
  const expectedVerdict = item.expected?.expected_verdict;

  const isFinished = item.status === 'pass' || item.status === 'fail' || item.status === 'error';
  
  const aiRiskMatch = isFinished && expectedAiRisk ? actualAiRisk === expectedAiRisk : undefined;
  const tamperRiskMatch = isFinished && expectedTamperRisk ? actualTamperRisk === expectedTamperRisk : undefined;
  const verdictMatch = isFinished && expectedVerdict ? expectedVerdict.split(',').includes(actualVerdict) : undefined;

  const results: any[] = item.resultData?.results || [];

  const handleExpectedChange = async (key: keyof ExpectedResult, value: string) => {
    const newExpected = { ...item.expected, [key]: value };

    // 自动生成研判结论
    if (key === 'expected_ai_risk' || key === 'expected_tamper_risk') {
      const ai = newExpected.expected_ai_risk;
      const tamper = newExpected.expected_tamper_risk;
      
      const verdicts: string[] = [];
      if (ai === 'high' || ai === 'medium') verdicts.push('ai_suspected');
      if (tamper === 'high' || tamper === 'medium') verdicts.push('tampered_suspected');
      
      if (verdicts.length === 0) {
        if (ai === 'low' || tamper === 'low') {
          verdicts.push('pass');
        }
      }
      
      if (verdicts.length > 0) {
        newExpected.expected_verdict = verdicts.join(',');
      } else if (!ai && !tamper) {
        newExpected.expected_verdict = '';
      }
    }

    try {
      const res = await fetch(`/api/smoke_testcases/${caseId}/expected`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ filename: item.filename, expected: newExpected })
      });
      if (res.ok) {
        onExpectedUpdate(item.filename, newExpected);
      }
    } catch (e) {
      console.error('Failed to update expected result:', e);
    }
  };

  const expectedOk = item.expected?.expected_detectors_ok || [];
  const runtimeDetectors = Object.keys(item.detectorProgress || {});
  const allDetectors = Array.from(new Set([...expectedOk, ...runtimeDetectors, ...results.map(r => r.detector)]));

  return (
    <div style={{
      border: `1px solid ${borderColor}`,
      borderRadius: '10px',
      background: cardBg,
      overflow: 'visible',
      marginBottom: '12px',
      transition: 'border-color 0.2s',
    }}>
      {/* 头部 */}
      <div
        style={{ display: 'flex', alignItems: 'center', gap: '12px', padding: '12px 16px', cursor: 'pointer' }}
        onClick={() => setExpanded(e => !e)}
      >
        <span style={{ fontWeight: 700, color: 'var(--text-secondary)', minWidth: '24px' }}>#{index + 1}</span>
        
        <input 
          type="checkbox" 
          checked={item.selected !== false} 
          onChange={() => onToggleSelect()} 
          onClick={e => e.stopPropagation()}
          disabled={item.status === 'running'}
          style={{ width: '16px', height: '16px', cursor: 'pointer' }}
        />

        {/* 图片缩略图 */}
        <div style={{ width: '40px', height: '40px', borderRadius: '4px', overflow: 'hidden', flexShrink: 0, border: '1px solid var(--border-color, #e1e4e8)' }}>
          <img 
            src={item.local_path ? (item.local_path.includes('/test_images/') ? '/api/test_images/file/' + item.local_path.split('/test_images/').pop() : item.local_path) : ''} 
            style={{ width: '100%', height: '100%', objectFit: 'cover' }} 
            alt={item.filename}
          />
        </div>

        <span style={{ fontWeight: 600, color: 'var(--text-primary)', flex: 1, display: 'flex', alignItems: 'center', gap: '8px' }}>
          {isRenaming ? (
            <input 
              autoFocus
              value={newFilename}
              onChange={e => setNewFilename(e.target.value)}
              onClick={e => e.stopPropagation()}
              onKeyDown={e => {
                if (e.key === 'Enter') handleRename(e);
                if (e.key === 'Escape') { setIsRenaming(false); setNewFilename(item.filename); }
              }}
              onBlur={handleRename}
              style={{ padding: '2px 6px', borderRadius: '4px', border: '1px solid var(--accent)', outline: 'none' }}
            />
          ) : (
            <>
              {item.filename}
              <span 
                onClick={(e) => { e.stopPropagation(); setIsRenaming(true); }}
                style={{ cursor: 'pointer', opacity: 0.5, fontSize: '12px' }}
                title="重命名"
              >✏️</span>
            </>
          )}
          {item.expected && (item.expected.expected_verdict || item.expected.expected_ai_risk || item.expected.expected_tamper_risk) && (
            <span style={{ 
              fontSize: '11px', 
              background: 'var(--accent, #2563eb)', 
              color: 'white', 
              padding: '2px 8px', 
              borderRadius: '12px',
              fontWeight: 700,
              boxShadow: '0 2px 4px rgba(37, 99, 235, 0.2)',
              marginLeft: '4px'
            }}>已标注</span>
          )}
        </span>
        
        <Timer startTime={item.startTime} endTime={item.endTime} />
        <StatusBadge status={item.status} />
        {item.status === 'running' && (
          <span style={{ fontSize: '12px', color: 'var(--text-secondary)' }}>{item.progressMsg}</span>
        )}
        {(item.status === 'fail' || item.status === 'error') && item.failReasons.length > 0 && (
          <span style={{ fontSize: '12px', color: '#f85149', maxWidth: '300px', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
            {item.failReasons[0]}
          </span>
        )}
        <span style={{ color: 'var(--text-secondary)', fontSize: '12px' }}>{expanded ? '▲' : '▼'}</span>
      </div>

      {/* 展开详情 */}
      {expanded && (
        <div style={{ padding: '0 16px 16px', display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '16px' }}>
          {/* 左：大图预览 */}
          <div style={{ display: 'flex', alignItems: 'flex-start', justifyContent: 'center' }}>
            <img 
              src={item.local_path ? (item.local_path.includes('/test_images/') ? '/api/test_images/file/' + item.local_path.split('/test_images/').pop() : item.local_path) : ''} 
              style={{ width: '100%', maxHeight: '400px', objectFit: 'contain', borderRadius: '8px', border: '1px solid var(--border-color)', cursor: 'zoom-in', background: '#f6f8fa' }} 
              alt={item.filename}
              title="点击查看全图"
              onClick={() => setIsFullscreen(true)}
            />
          </div>

          {/* 右：预期 vs 实际 */}
          <div>
            <p style={{ fontSize: '12px', fontWeight: 700, color: 'var(--text-secondary)', marginBottom: '8px', textTransform: 'uppercase', letterSpacing: '0.5px' }}>
              结果对比
            </p>
            <EditableCompareRow
              label="AIGC 风险"
              expected={expectedAiRisk}
              actual={actualAiRisk ? RISK_LABELS[actualAiRisk] || actualAiRisk : undefined}
              match={aiRiskMatch}
              options={RISK_LABELS}
              onExpectedChange={(val) => handleExpectedChange('expected_ai_risk', val)}
            />
            <EditableCompareRow
              label="篡改风险"
              expected={expectedTamperRisk}
              actual={actualTamperRisk ? RISK_LABELS[actualTamperRisk] || actualTamperRisk : undefined}
              match={tamperRiskMatch}
              options={RISK_LABELS}
              onExpectedChange={(val) => handleExpectedChange('expected_tamper_risk', val)}
            />
            <EditableCompareRow
              label="研判结论"
              expected={expectedVerdict}
              actual={actualVerdict ? VERDICT_LABELS[actualVerdict] || actualVerdict : undefined}
              match={verdictMatch}
              options={VERDICT_LABELS}
              onExpectedChange={(val) => handleExpectedChange('expected_verdict', val)}
              isMultiSelect
            />

            <div style={{ marginTop: '12px' }}>
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: '8px' }}>
                <p style={{ fontSize: '12px', fontWeight: 700, color: 'var(--text-secondary)', textTransform: 'uppercase', letterSpacing: '0.5px', margin: 0 }}>
                  检测器执行明细
                </p>
                {item.status === 'running' && <span style={{ fontSize: '12px', color: 'var(--accent)' }}>⏳ {item.progressMsg}</span>}
                {item.errorMsg && <span style={{ fontSize: '12px', color: '#f85149' }}>{item.errorMsg}</span>}
              </div>
              {allDetectors.length === 0 && item.status !== 'running' && (
                <div style={{ fontSize: '12px', color: 'var(--text-secondary)' }}>等待执行...</div>
              )}
              {allDetectors.map(det => {
                const res = results.find(r => r.detector === det);
                const dp = item.detectorProgress?.[det];
                const actualStatus = res ? res.status : (dp?.status === 'done' || dp?.status === 'error' ? dp.status : undefined);
                const isRunning = dp?.status === 'running';
                
                let icon = '⏳';
                let text = '(等待结果)';
                let color = 'var(--text-secondary)';
                let elapsedText = '';

                if (isRunning) {
                  icon = '⏳';
                  text = '(运行中...)';
                  elapsedText = '';
                } else if (actualStatus === 'ok' || actualStatus === 'done') {
                  icon = '✅';
                  text = '(成功)';
                  color = '#3fb950';
                  elapsedText = `(${(res?.elapsed_ms || dp?.elapsed_ms || 0) / 1000}s)`;
                } else if (actualStatus === 'error') {
                  icon = '❌';
                  text = '(失败)';
                  color = '#f85149';
                  elapsedText = dp?.elapsed_ms ? `(${(dp.elapsed_ms) / 1000}s)` : '';
                } else if (actualStatus === 'bypassed') {
                  icon = '⏭️';
                  text = '(旁路)';
                } else if (isFinished && !actualStatus) {
                  if (expectedOk.includes(det)) {
                     icon = '❌';
                     text = '(未执行)';
                     color = '#f85149';
                  } else {
                     icon = '❓';
                     text = '(未知)';
                  }
                }

                return (
                  <div key={det} style={{ display: 'flex', alignItems: 'center', gap: '6px', fontSize: '12px', marginBottom: '4px' }}>
                    <span style={{ minWidth: '16px', textAlign: 'center' }}>{icon}</span>
                    <span style={{ color: 'var(--text-primary)', fontWeight: 500 }}>{det}</span>
                    <span style={{ color }}>{text}</span>
                    {isRunning && <Timer startTime={dp.start_time} />}
                    {elapsedText && <span style={{ color: 'var(--text-secondary)', fontFamily: 'monospace' }}>{elapsedText}</span>}
                    {expectedOk.includes(det) && !actualStatus && !isRunning && !isFinished && (
                      <span style={{ color: '#8b949e', fontStyle: 'italic' }}> - 预期中</span>
                    )}
                  </div>
                );
              })}
            </div>

            {/* AI/篡改分数 */}
            {item.resultData && (
              <div style={{ marginTop: '10px', padding: '8px', background: 'var(--bg-secondary, #f6f8fa)', borderRadius: '6px' }}>
                <div style={{ fontSize: '11px', display: 'flex', gap: '16px' }}>
                  <span>AI 生成分: <strong>{item.resultData.ai_ensemble_score ?? '-'}%</strong></span>
                  <span>篡改分: <strong>{item.resultData.tamper_ensemble_score ?? '-'}%</strong></span>
                </div>
              </div>
            )}
          </div>
        </div>
      )}

      {/* 全屏大图预览 */}
      {isFullscreen && (
        <div 
          style={{
            position: 'fixed', top: 0, left: 0, right: 0, bottom: 0,
            backgroundColor: 'rgba(0,0,0,0.85)', zIndex: 9999,
            display: 'flex', alignItems: 'center', justifyContent: 'center',
            cursor: 'zoom-out'
          }}
          onClick={() => setIsFullscreen(false)}
        >
          <img 
            src={item.local_path ? (item.local_path.includes('/test_images/') ? '/api/test_images/file/' + item.local_path.split('/test_images/').pop() : item.local_path) : ''} 
            style={{ maxWidth: '90vw', maxHeight: '90vh', objectFit: 'contain', borderRadius: '4px' }} 
            alt={item.filename}
          />
        </div>
      )}
    </div>
  );
}

export function SmokeTestDashboard({ activeScenario, enableLlmJudgement }: Props) {
  const [testcases, setTestcases] = useState<Testcase[]>([]);
  const [selectedCase, setSelectedCase] = useState<string>('testcase1');
  const [items, setItems] = useState<TestItem[]>([]);
  const [isRunning, setIsRunning] = useState(false);
  const [summary, setSummary] = useState<{ pass: number; fail: number; total: number } | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);

  // 加载测试集列表
  useEffect(() => {
    fetch('/api/smoke_testcases')
      .then(r => r.json())
      .then(data => {
        setTestcases(data);
        if (data.length > 0 && !data.find((c: Testcase) => c.id === 'testcase1')) {
          setSelectedCase(data[0].id);
        }
      })
      .catch(console.error);
  }, []);

  const loadTestcase = () => {
    if (!selectedCase || isRunning) return;
    setLoadError(null);

    fetch(`/api/smoke_testcases/${selectedCase}?t=${Date.now()}`)
      .then(r => r.json())
      .then(data => {
        if (data.error) {
          setLoadError(data.error);
          return;
        }
        if (!data.images) {
          setLoadError('返回的数据中没有 images 列表');
          return;
        }
        const initItems: TestItem[] = data.images.map((img: any) => ({
          filename: img.filename,
          expected: img.expected || {},
          status: 'idle',
          progressMsg: '等待...',
          failReasons: [],
          local_path: img.local_path,
          selected: true,
        }));
        setItems(initItems);
        setSummary(null);
      })
      .catch(err => {
        console.error(err);
        setLoadError(err.toString());
      });
  };

  // 当选中测试集变化时，自动拉取详情并展示用例
  useEffect(() => {
    loadTestcase();
  }, [selectedCase]);

  const handleUpload = async (e: React.ChangeEvent<HTMLInputElement>) => {
    if (!e.target.files || e.target.files.length === 0 || !selectedCase) return;
    const formData = new FormData();
    Array.from(e.target.files).forEach(f => formData.append('file', f));
    
    try {
      const res = await fetch(`/api/smoke_testcases/${selectedCase}/upload`, {
        method: 'POST',
        body: formData,
      });
      if (res.ok) {
        loadTestcase();
        fetch('/api/smoke_testcases').then(r => r.json()).then(data => setTestcases(data));
      } else {
        alert('上传失败: ' + (await res.json()).error);
      }
    } catch (err) {
      alert('上传出错: ' + String(err));
    }
  };

  const handleRun = async () => {
    if (isRunning) return;
    setIsRunning(true);
    setSummary(null);

    // 重置将要运行的项的状态
    setItems(prev => prev.map(item => 
      item.selected !== false 
        ? { ...item, status: 'idle', progressMsg: '等待...', failReasons: [], detectorProgress: undefined, resultData: undefined, errorMsg: undefined, startTime: undefined, endTime: undefined } 
        : item
    ));

    let passCount = 0;
    let failCount = 0;

    // 逐个执行
    for (let i = 0; i < items.length; i++) {
      // 检查当前 item 的选中状态
      if (items[i].selected === false) {
        continue;
      }

      const img = items[i];

      // 标记为运行中
      setItems(prev => {
        const updated = [...prev];
        updated[i] = { 
          ...updated[i], 
          status: 'running', 
          progressMsg: '上传并分析中...',
          startTime: Date.now()
        };
        return updated;
      });

      try {
        const taskId = `smoke-${selectedCase}-${i}-${Date.now()}`;

        const res = await fetch('/api/smoke_run_single', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({
            local_path: img.local_path,
            filename: img.filename,
            scenario_id: activeScenario,
            enable_llm_judgement: enableLlmJudgement,
            task_id: taskId,
          }),
        });

        if (!res.ok) {
          let errTxt = 'Server Error';
          try {
            const errJson = await res.json();
            errTxt = errJson.error || errTxt;
          } catch (e) {}
          throw new Error(errTxt);
        }

        const reader = res.body?.getReader();
        const decoder = new TextDecoder('utf-8');
        let record = null;
        let buffer = '';

        if (reader) {
          while (true) {
            const { done, value } = await reader.read();
            if (done) break;
            
            buffer += decoder.decode(value, { stream: true });
            let newlineIdx;
            while ((newlineIdx = buffer.indexOf('\n')) >= 0) {
              const line = buffer.slice(0, newlineIdx).trim();
              buffer = buffer.slice(newlineIdx + 1);
              
              if (line.startsWith('data: ')) {
                try {
                  const data = JSON.parse(line.substring(6));
                  if (data.type === 'start_detector') {
                    setItems(prev => {
                      const updated = [...prev];
                      updated[i] = {
                        ...updated[i],
                        progressMsg: `正在运行: ${data.detector}`,
                        detectorProgress: {
                          ...(updated[i].detectorProgress || {}),
                          [data.detector]: { status: 'running', start_time: data.timestamp }
                        }
                      };
                      return updated;
                    });
                  } else if (data.type === 'end_detector') {
                    setItems(prev => {
                      const updated = [...prev];
                      const dp = updated[i].detectorProgress?.[data.detector];
                      updated[i] = {
                        ...updated[i],
                        detectorProgress: {
                          ...(updated[i].detectorProgress || {}),
                          [data.detector]: { 
                            status: data.result?.status === 'error' ? 'error' : 'done', 
                            start_time: dp?.start_time || data.timestamp, 
                            elapsed_ms: data.result?.elapsed_ms, 
                            result: data.result 
                          }
                        }
                      };
                      return updated;
                    });
                  } else if (data.type === 'complete') {
                    record = data.record;
                  }
                } catch (e) {
                  console.error('SSE JSON parse error:', e, line);
                }
              }
            }
          }
        }

        if (!record) {
          throw new Error('未能从流中获取完整的测试记录');
        }

        // 校验结果
        const failReasons: string[] = [];
        const results: any[] = record.results || [];

        // 检查是否有任何检测器抛出异常
        for (const r of results) {
          if (r.status === 'error') {
            failReasons.push(`检测器 ${r.detector} 执行异常`);
          }
        }

        // 检查必须成功的检测器
        const expectedOk: string[] = img.expected?.expected_detectors_ok || [];
        for (const name of expectedOk) {
          const r = results.find(x => x.detector === name);
          if (!r) {
            failReasons.push(`检测器 ${name} 未执行`);
          }
        }

        // 检查风险等级
        const actualAiRisk = record.ai_verdict?.risk_level;
        if (img.expected?.expected_ai_risk && actualAiRisk !== img.expected.expected_ai_risk) {
          failReasons.push(`AIGC风险期望 ${img.expected.expected_ai_risk}，实际 ${actualAiRisk}`);
        }
        
        const actualTamperRisk = record.tamper_verdict?.risk_level;
        if (img.expected?.expected_tamper_risk && actualTamperRisk !== img.expected.expected_tamper_risk) {
          failReasons.push(`篡改风险期望 ${img.expected.expected_tamper_risk}，实际 ${actualTamperRisk}`);
        }

        // 检查研判结论
        const actualVerdict = record.final_business_verdict?.verdict;
        if (img.expected?.expected_verdict) {
           const expectedArr = img.expected.expected_verdict.split(',').filter(Boolean);
           if (expectedArr.length > 0 && !expectedArr.includes(actualVerdict)) {
             failReasons.push(`研判结论期望 ${img.expected.expected_verdict}，实际 ${actualVerdict}`);
           }
        }

        const passed = failReasons.length === 0;
        if (passed) passCount++; else failCount++;

        setItems(prev => {
          const updated = [...prev];
          updated[i] = {
            ...updated[i],
            status: passed ? 'pass' : 'fail',
            resultData: record,
            failReasons,
            progressMsg: '完成',
            endTime: Date.now()
          };
          return updated;
        });

      } catch (e: any) {
        const msg = e.message || '网络错误';
        setItems(prev => {
          const updated = [...prev];
          updated[i] = { 
            ...updated[i], 
            status: 'error', 
            errorMsg: msg, 
            failReasons: [msg],
            endTime: Date.now()
          };
          return updated;
        });
        failCount++;
      }
    }

    const totalSelected = items.filter(i => i.selected !== false).length;
    setSummary({ pass: passCount, fail: failCount, total: totalSelected });
    setIsRunning(false);
  };

  const handleReset = () => {
    if (items.length === 0) {
      loadTestcase();
    } else {
      setItems(prev => prev.map(item => ({
        ...item,
        status: 'idle',
        progressMsg: '等待...',
        failReasons: [],
        detectorProgress: undefined,
        resultData: undefined,
        errorMsg: undefined,
        startTime: undefined,
        endTime: undefined,
        selected: true
      })));
      setSummary(null);
    }
  };

  const handleSelectAll = (checked: boolean) => {
    setItems(prev => prev.map(item => ({ ...item, selected: checked })));
  };

  const handleToggleItem = (index: number) => {
    setItems(prev => {
      const updated = [...prev];
      updated[index] = { ...updated[index], selected: updated[index].selected === false ? true : false };
      return updated;
    });
  };

  const selectedCaseInfo = testcases.find(c => c.id === selectedCase);
  const selectedCount = items.filter(item => item.selected !== false).length;
  const allSelected = items.length > 0 && selectedCount === items.length;

  return (
    <div style={{ padding: '16px 0' }}>
      {/* 控制栏 */}
      <div style={{
        display: 'flex', alignItems: 'center', gap: '16px', padding: '16px',
        background: 'var(--bg-card, white)', borderRadius: '10px',
        border: '1px solid var(--border-color, #e1e4e8)',
        marginBottom: '16px', flexWrap: 'wrap',
      }}>
        <div style={{ display: 'flex', flexDirection: 'column', gap: '4px' }}>
          <label style={{ fontSize: '12px', color: 'var(--text-secondary)', fontWeight: 600 }}>选择测试集</label>
          <div style={{ display: 'flex', gap: '8px', alignItems: 'center' }}>
            <select
              value={selectedCase}
              onChange={e => { setSelectedCase(e.target.value); setItems([]); setSummary(null); }}
              disabled={isRunning}
              style={{ padding: '6px 12px', borderRadius: '6px', border: '1px solid var(--border-color, #e1e4e8)', fontSize: '13px' }}
            >
              {testcases.map(c => (
                <option key={c.id} value={c.id}>
                  {c.name} ({c.image_count} 张图片{c.has_expected ? ' · 含预期结果' : ''})
                </option>
              ))}
            </select>
            <label style={{
              cursor: isRunning ? 'not-allowed' : 'pointer',
              padding: '5px 12px',
              borderRadius: '6px',
              border: '1px solid var(--border-color, #e1e4e8)',
              fontSize: '13px',
              background: 'var(--bg-secondary, #f6f8fa)',
              color: isRunning ? 'var(--text-secondary)' : 'var(--text-primary)',
            }}>
              导入图片
              <input 
                type="file" 
                multiple 
                accept="image/*" 
                disabled={isRunning}
                style={{ display: 'none' }}
                onChange={handleUpload}
              />
            </label>
          </div>
        </div>

        <div style={{ display: 'flex', alignItems: 'center', gap: '4px', fontSize: '12px', color: 'var(--text-secondary)' }}>
          <span>分析场景:</span>
          <strong style={{ color: 'var(--text-primary)' }}>{activeScenario}</strong>
        </div>

        <div style={{ marginLeft: 'auto', display: 'flex', alignItems: 'center', gap: '16px' }}>
          {items.length > 0 && (
            <label style={{ display: 'flex', alignItems: 'center', gap: '6px', fontSize: '13px', cursor: 'pointer' }}>
              <input 
                type="checkbox" 
                checked={allSelected} 
                onChange={e => handleSelectAll(e.target.checked)} 
                disabled={isRunning}
              />
              全选 ({selectedCount}/{items.length})
            </label>
          )}

          {items.length > 0 && !isRunning && (
            <button
              onClick={handleReset}
              style={{
                padding: '8px 16px', borderRadius: '6px', border: '1px solid var(--border-color)',
                background: 'transparent', cursor: 'pointer', fontSize: '13px', color: 'var(--text-secondary)',
              }}
            >
              重置
            </button>
          )}
          <button
            onClick={handleRun}
            disabled={isRunning || !selectedCaseInfo || selectedCount === 0}
            style={{
              padding: '8px 20px', borderRadius: '6px', border: 'none',
              background: isRunning || selectedCount === 0 ? '#8b949e' : 'var(--primary, #2563eb)',
              color: 'white', cursor: isRunning || selectedCount === 0 ? 'not-allowed' : 'pointer',
              fontSize: '13px', fontWeight: 600,
              display: 'flex', alignItems: 'center', gap: '6px',
            }}
          >
            {isRunning ? '⏳ 测试运行中...' : `▶ 开始测试集评测 (${selectedCount})`}
          </button>
        </div>
      </div>

      {/* 汇总结果 */}
      {summary && (
        <div style={{
          display: 'flex', gap: '12px', marginBottom: '16px',
        }}>
          <div style={{
            flex: 1, padding: '16px', borderRadius: '10px', textAlign: 'center',
            background: summary.fail === 0 ? '#3fb95015' : '#f8514915',
            border: `1px solid ${summary.fail === 0 ? '#3fb95044' : '#f8514944'}`,
          }}>
            <div style={{ fontSize: '28px', fontWeight: 800, color: summary.fail === 0 ? '#3fb950' : '#f85149' }}>
              {summary.fail === 0 ? '✅ 全部通过' : `❌ ${summary.fail} 项失败`}
            </div>
            <div style={{ fontSize: '13px', color: 'var(--text-secondary)', marginTop: '4px' }}>
              通过 {summary.pass} / 共 {summary.total} 个用例
            </div>
          </div>
        </div>
      )}

      {/* 测试项列表 */}
      {items.length === 0 && !isRunning && (
        <div style={{
          textAlign: 'center', padding: '48px', color: 'var(--text-secondary)',
          background: 'var(--bg-card, white)', borderRadius: '10px',
          border: '1px dashed var(--border-color, #e1e4e8)',
        }}>
          <div style={{ fontSize: '40px', marginBottom: '12px' }}>🧪</div>
          <div style={{ fontSize: '16px', fontWeight: 600 }}>选择测试集并点击"开始测试集评测"</div>
          <div style={{ fontSize: '13px', marginTop: '6px' }}>
            {selectedCaseInfo
              ? `将对 ${selectedCaseInfo.name} 中的 ${selectedCaseInfo.image_count} 张图片逐一执行检测并与预期结果比对`
              : '加载测试集中...'}
          </div>
          
          {loadError && (
            <div style={{ marginTop: '16px', color: '#f85149', fontSize: '13px', background: '#f8514915', padding: '8px', borderRadius: '6px' }}>
              加载用例失败: {loadError}
            </div>
          )}

          {selectedCaseInfo && (
            <button 
              onClick={loadTestcase}
              style={{
                marginTop: '20px', padding: '8px 24px', borderRadius: '6px', border: '1px solid var(--border-color)',
                background: 'white', cursor: 'pointer', fontSize: '13px', fontWeight: 500
              }}
            >
              重新加载用例
            </button>
          )}
        </div>
      )}

      {items.map((item, i) => (
        <TestItemCard 
          key={item.filename} 
          item={item} 
          index={i} 
          onToggleSelect={() => handleToggleItem(i)}
          caseId={selectedCase}
          onExpectedUpdate={(filename, newExpected) => {
            setItems(prev => prev.map(img => 
              img.filename === filename ? { ...img, expected: newExpected } : img
            ));
          }}
          onReload={loadTestcase}
        />
      ))}
    </div>
  );
}
