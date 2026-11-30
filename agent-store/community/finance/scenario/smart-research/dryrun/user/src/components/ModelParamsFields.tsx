import { Input, InputNumber, Radio, Select, Slider, Space, Tooltip, Typography } from 'antd';
import { ApiFormat, ModelParamsValue, supportsThinkingToggle, effectiveEffortOptions, extraFromText, extraToText } from '../services/userModelParams';

const { Text } = Typography;

interface Props {
  formats: ApiFormat[];
  formatId?: string;
  model?: string;
  value?: ModelParamsValue;
  onChange?: (v: ModelParamsValue) => void;
}

const rowStyle: React.CSSProperties = { display: 'flex', alignItems: 'center', gap: 8, marginBottom: 8 };

function Row({ label, children }: { label: string; children: React.ReactNode }) {
  return (
    <div style={rowStyle}>
      <span style={{ width: 92, fontSize: 13, color: 'var(--sem-text-secondary)', flexShrink: 0 }}>{label}</span>
      {children}
    </div>
  );
}

/**
 * 采样/思考参数折叠内容（批2，用户面）——「我的模型」BYOK 表单用（自建模型同样支持 params，
 * 只作用于本人会话覆盖路径）。写作模型卡走轻量内联（温度+思考开关），不复用本组件。
 * 与 admin 端 ModelParamsFields 同构（独立包无法共享，改契约两处同步）。
 */
export default function ModelParamsFields({ formats, formatId, model, value, onChange }: Props) {
  const v = value || {};
  const format = formats.find((f) => f.id === formatId);
  const tempRange: [number, number] = format?.temperatureRange?.length === 2
    ? [format.temperatureRange[0], format.temperatureRange[1]]
    : [0, 2];
  const topPRange: [number, number] = format?.topPRange?.length === 2
    ? [format.topPRange[0], format.topPRange[1]]
    : [0, 1];
  const tempStep = formatId === 'glm' ? 0.01 : 0.1;
  const thinkingVisible = !!format && format.thinkingStyle !== 'NONE';
  const canToggle = supportsThinkingToggle(format, model);
  const effortOptions = effectiveEffortOptions(format, model);   // 模型族档位（GLM-5.3 收窄）
  const effortVisible = thinkingVisible && effortOptions.length > 0 && v.thinkingMode === 'on';
  const budgetVisible = thinkingVisible && !!format?.budgetParamPath && v.thinkingMode === 'on';
  const extraText = extraToText(v.extra);

  const patch = (p: Partial<ModelParamsValue>) => onChange?.({ ...v, ...p });

  return (
    <div style={{ marginTop: 4 }}>
      <Row label="温度">
        <Slider
          min={tempRange[0]} max={tempRange[1]} step={tempStep}
          value={v.temperature} onChange={(x) => patch({ temperature: x })}
          style={{ flex: 1 }}
        />
        <InputNumber
          min={tempRange[0]} max={tempRange[1]} step={tempStep}
          value={v.temperature} onChange={(x) => patch({ temperature: x ?? undefined })}
          style={{ width: 86 }} size="small"
        />
      </Row>

      <Row label="top_p">
        <Slider
          min={topPRange[0]} max={topPRange[1]} step={0.01}
          value={v.topP} onChange={(x) => patch({ topP: x })}
          style={{ flex: 1 }}
        />
        <InputNumber
          min={topPRange[0]} max={topPRange[1]} step={0.01}
          value={v.topP} onChange={(x) => patch({ topP: x ?? undefined })}
          style={{ width: 86 }} size="small"
        />
      </Row>

      <Row label="最大长度">
        <InputNumber
          min={1} max={131072} step={1024}
          value={v.maxTokens} onChange={(x) => patch({ maxTokens: x ?? undefined })}
          style={{ width: 120 }} size="small"
          placeholder="不设则随上游默认"
        />
      </Row>

      {thinkingVisible && (
        <Row label="思考">
          <Space>
            <Radio.Group
              value={v.thinkingMode || 'auto'}
              onChange={(e) => patch({ thinkingMode: e.target.value })}
              size="small"
            >
              <Tooltip title={!canToggle ? '该模型恒开思考，无法关闭（可用力度档控制强度）' : undefined}>
                <Radio.Button value="on">开</Radio.Button>
              </Tooltip>
              <Tooltip title={!canToggle ? '该模型恒开思考，无法关闭' : undefined}>
                <Radio.Button value="off" disabled={!canToggle}>关</Radio.Button>
              </Tooltip>
              <Radio.Button value="auto">默认</Radio.Button>
            </Radio.Group>
            <Text type="secondary" style={{ fontSize: 12 }}>
              {!canToggle
                ? '该模型恒开思考，可用力度档控制强度'
                : v.thinkingMode === 'auto' ? '默认（多数新模型为开启）' : undefined}
            </Text>
          </Space>
        </Row>
      )}

      {effortVisible && (
        <Row label="思考力度">
          <Select
            value={v.thinkingEffort} onChange={(x) => patch({ thinkingEffort: x })}
            options={effortOptions.map((o) => ({ label: o, value: o }))}
            style={{ width: 140 }} size="small" placeholder="按格式档位"
          />
        </Row>
      )}

      {budgetVisible && (
        <Row label="思考预算">
          <InputNumber
            min={1} max={32768} step={1000}
            value={v.thinkingBudget} onChange={(x) => patch({ thinkingBudget: x ?? undefined })}
            style={{ width: 120 }} size="small"
            placeholder="qwen 默认 4000"
          />
        </Row>
      )}

      <Row label="extra">
        <Input.TextArea
          value={extraText}
          onChange={(e) => {
            const parsed = extraFromText(e.target.value);
            patch({ extra: parsed });
          }}
          placeholder='{"presence_penalty": 0.1, "do_sample": false}'
          rows={2}
          style={{ flex: 1, fontSize: 12, fontFamily: 'monospace' }}
        />
      </Row>
    </div>
  );
}
