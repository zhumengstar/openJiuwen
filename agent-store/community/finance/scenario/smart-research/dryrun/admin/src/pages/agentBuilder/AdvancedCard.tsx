import { Collapse, InputNumber, Select, Tag } from 'antd';
import type { ModelConfig } from '../../types';
import ModelParamsFields from '../../components/ModelParamsFields';
import type { ApiFormat, ModelParamsValue } from '../../components/modelParams';
import { detectFormatByApiBase } from '../../components/modelParams';

/**
 * 模型配置卡（编排向导第 ④ 卡「模型配置」，可选，缺省用系统默认）。
 * 批2：模型 Select 下加「高级参数」折叠区——智能体级参数覆盖（agent-def.model），
 * 优先级高于模型级 model_config.params、低于会话级/请求级；格式数据用所选模型的 provider 查。
 */

interface Props {
  models: ModelConfig[];
  modelId?: string;
  onModelChange: (id?: string) => void;
  /** 接口格式能力目录（批2，/admin/model-formats） */
  formats: ApiFormat[];
  /** 智能体级参数覆盖（agent-def.model 的采样/思考参数） */
  params?: ModelParamsValue;
  onParamsChange?: (v: ModelParamsValue) => void;
  /** 智能体级调用超时（agent-def.model.timeout，非生成参数） */
  timeout?: number;
  onTimeoutChange?: (v?: number) => void;
}

export default function AdvancedCard({ models, modelId, onModelChange, formats, params, onParamsChange, timeout, onTimeoutChange }: Props) {
  const selected = models.find((m) => m.id === modelId);
  return (
    <div>
      <div style={{ fontSize: 13.5, fontWeight: 600, marginBottom: 8 }}>写作模型</div>
      <Select
        value={modelId}
        onChange={(v) => onModelChange(v)}
        allowClear
        showSearch
        placeholder="使用系统默认模型"
        style={{ width: 340, maxWidth: '100%' }}
        options={models.map((m) => ({
          value: m.id,
          search: `${m.name} ${m.provider} ${m.model}`,
          label: (
            <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
              {m.name}
              {m.isDefault && <Tag color="blue" style={{ marginInlineEnd: 0, fontSize: 11, lineHeight: '16px', paddingInline: 5 }}>默认</Tag>}
              <span style={{ color: 'var(--sem-text-tertiary)', fontSize: 12 }}>{m.provider}/{m.model}</span>
            </span>
          ),
        }))}
        filterOption={(input, option) => String((option as { search?: string })?.search || '').toLowerCase().includes(input.toLowerCase())}
      />
      <div style={{ fontSize: 12, color: 'var(--sem-text-tertiary)', marginTop: 4 }}>不选则使用系统默认模型写作。</div>

      <Collapse
        ghost
        size="small"
        style={{ marginTop: 8 }}
        items={[{
          key: 'agentParams',
          label: <span style={{ fontSize: 13 }}>高级参数（智能体级覆盖）</span>,
          children: (
            <div>
              <ModelParamsFields
                formats={formats}
                formatId={detectFormatByApiBase(selected?.apiBase, selected?.model) || undefined}
                model={selected?.model}
                value={params}
                onChange={onParamsChange}
              />
              <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginTop: 4 }}>
                <span style={{ width: 92, fontSize: 13, color: 'var(--sem-text-secondary)', flexShrink: 0 }}>超时（秒）</span>
                <InputNumber
                  min={10} max={3600} step={10}
                  value={timeout} onChange={(x) => onTimeoutChange?.(x ?? undefined)}
                  style={{ width: 120 }} size="small"
                  placeholder="跟随系统默认"
                />
              </div>
            </div>
          ),
        }]}
      />
    </div>
  );
}
