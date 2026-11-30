import { Input, InputNumber, Radio, Select, Slider, Space, Tooltip, Typography } from 'antd';
import { useEffect, useState } from 'react';
import { ApiFormat, ModelParamsValue, supportsThinkingToggle, effectiveEffortOptions, extraFromText, extraToText } from './modelParams';

const { Text } = Typography;

interface Props {
  formats: ApiFormat[];
  /** 当前接口格式 id（provider 字段值）；未知 → 按通用 [0,2] 渲染，运行时网关按探测钳制。 */
  formatId?: string;
  /** 模型名（关思考置灰判定：格式级 + 模型族特例）。 */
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
 * 采样/思考参数折叠内容（批2）——三处表单共用：管理面模型级 model_config.params、
 * 编排页智能体级 agent-def.model、用户面会话级（用户面单写温度+思考开关，不复用此组件）。
 *
 * 格式感知：滑杆范围按接口格式收窄（部分格式温度 ≤1 两位小数）、思考区按 thinkingStyle 显隐、
 * effort/budget 按格式能力显隐、关思考按格式+模型族特例置灰。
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
  const effortOptions = effectiveEffortOptions(format, model);   // 模型族档位（部分模型族收窄）
  const effortVisible = thinkingVisible && effortOptions.length > 0 && v.thinkingMode === 'on';
  const budgetVisible = thinkingVisible && !!format?.budgetParamPath && v.thinkingMode === 'on';

  // extra 编辑草稿（本地 state）：输入过程中 JSON 必然不完整（中间态），若直接受控于
  // extraToText(v.extra) 会在非法 JSON 时被清空 → 每敲一个字符输入框重置为空（线上 bug）。
  // 草稿保留用户当前输入（无论是否合法），仅在合法 JSON 时同步到表单 extra；
  // 外部 value.extra 变化（如重置/重新加载）时用 useEffect 回写草稿。
  const [extraDraft, setExtraDraft] = useState<string>(() => extraToText(value?.extra));
  useEffect(() => {
    setExtraDraft(extraToText(value?.extra));
  }, [value?.extra]);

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
              onChange={(e) => {
                const mode = e.target.value as 'on' | 'off' | 'auto';
                // 切到 off/auto：effort/budget 仅 mode=on 才有意义，立即清掉避免残留矛盾值
                //（网关 off 分支不发 effort/budget；残留会让存的 params 看起来自相矛盾）
                patch(mode === 'on'
                  ? { thinkingMode: mode }
                  : { thinkingMode: mode, thinkingEffort: undefined, thinkingBudget: undefined });
              }}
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
            placeholder="默认 4000"
          />
        </Row>
      )}

      <Row label="extra">
        <Input.TextArea
          value={extraDraft}
          onChange={(e) => {
            const text = e.target.value;
            setExtraDraft(text);                 // 始终保留用户输入（含非法 JSON 中间态）
            const parsed = extraFromText(text);  // 合法 → 同步表单 extra；非法 → 不落库但保留草稿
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
