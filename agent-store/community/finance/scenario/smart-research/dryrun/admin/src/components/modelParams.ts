/**
 * 网关参数前端模型（批2）——接口格式能力数据 + LlmParams 序列化/解析。
 * 与后端对齐：agents/model-gateway format/ApiFormatSpec + route/LlmParams。
 *
 * 三处消费：管理面 ModelConfig.tsx（模型级 model_config.params）、编排页 AdvancedCard.tsx
 * （智能体级 agent-def.model）、用户面写作模型卡（会话级 conversation.params）。
 */

/** 接口格式能力（GET /admin/model-formats 或 /api/user/model-formats 返回的 record 形状）。 */
export interface ApiFormat {
  id: string;
  displayName: string;
  thinkingStyle: 'NONE' | 'THINKING_TYPE' | 'ENABLE_THINKING';
  effortParamPath: string | null;
  budgetParamPath: string | null;
  supportsThinkingToggle: boolean;
  temperatureLockedWhenThinking: number | null;
  temperatureRange: number[];
  topPRange: number[];
  noToggleModelPrefixes: string[];
  noToggleModelContains: string[];
  effortOptions: string[];
  /** 模型族级档位覆盖（模型名前缀 → 该族实际档位；不同型号档位数量不同）。 */
  effortOptionsByModelPrefix?: Record<string, string[]>;
  tokenField: string;
  thinkingRequiresStream: boolean;
}

/** 参数表单值（camelCase，与后端 LlmParams 字段对应；thinking 扁平展开便于受控组件）。 */
export interface ModelParamsValue {
  temperature?: number;
  topP?: number;
  maxTokens?: number;
  thinkingMode?: 'on' | 'off' | 'auto';
  thinkingEffort?: string;
  thinkingBudget?: number;
  extra?: Record<string, unknown>;
}

/** 前端探测兜底：apiBase 域名为主、模型名为辅 → 格式 id（与后端 ApiFormatDetector 同规则，
 *  仅用于参数区滑杆范围/能力判定；运行时推导以后端 forModelConfig 为准）。 */
export function detectFormatByApiBase(apiBase?: string, model?: string): string | null {
  if (apiBase) {
    const b = apiBase.toLowerCase();
    if (b.includes('bigmodel.cn') || b.includes('zhipuai') || b.includes('zhipu')) return 'glm';
    if (b.includes('deepseek')) return 'deepseek';
    if (b.includes('dashscope') || b.includes('aliyuncs') || b.includes('aliyun')) return 'qwen';
    // 硅基流动（SiliconFlow）：thinking 开关=根级 enable_thinking（同 qwen 格式家族），归 qwen 格式。
    if (b.includes('siliconflow')) return 'qwen';
    if (b.includes('volces.com') || b.includes('volcengine') || b.includes('volceapi')) return 'doubao';
    if (b.includes('api.openai.com')) return 'openai';
  }
  if (model) {
    const m = model.trim().toLowerCase();
    if (m.startsWith('glm')) return 'glm';
    if (m.startsWith('deepseek')) return 'deepseek';
    if (m.startsWith('qwen') || m.startsWith('qwq')) return 'qwen';
    if (m.startsWith('doubao')) return 'doubao';
  }
  return null;
}

/** 该模型实际能否关思考：格式级声明 + 模型族特例（与 ApiFormatSpec.supportsThinkingToggle 同规则）。 */
export function supportsThinkingToggle(format: ApiFormat | undefined, model?: string): boolean {
  if (!format || !format.supportsThinkingToggle) return false;
  const m = (model || '').trim().toLowerCase();
  if ((format.noToggleModelPrefixes || []).some((p) => m.startsWith(p))) return false;
  if ((format.noToggleModelContains || []).some((c) => m.includes(c))) return false;
  return true;
}

/** 该模型实际可用的 effort 档位：格式级 + 模型族前缀覆盖（与 ApiFormatSpec.effortOptions(model) 同规则）。
 *  档位收窄是模型族能力：不同型号档位数量不同，档位下拉按此过滤。 */
export function effectiveEffortOptions(format: ApiFormat | undefined, model?: string): string[] {
  if (!format) return [];
  const m = (model || '').trim().toLowerCase();
  const byPrefix = format.effortOptionsByModelPrefix || {};
  for (const prefix of Object.keys(byPrefix)) {
    if (m.startsWith(prefix)) return byPrefix[prefix];
  }
  return format.effortOptions || [];
}

/** LlmParams JSON（model_config.params / conversation.params 列）→ 表单值。脏数据/空 → 空对象。 */
export function parseModelParams(raw: string | null | undefined | object): ModelParamsValue {
  if (raw == null) return {};
  let obj: Record<string, unknown>;
  if (typeof raw === 'string') {
    if (!raw.trim()) return {};
    try {
      obj = JSON.parse(raw) as Record<string, unknown>;
    } catch {
      return {};
    }
  } else if (typeof raw === 'object') {
    obj = raw as Record<string, unknown>;
  } else {
    return {};
  }
  const t = obj.thinking as Record<string, unknown> | undefined;
  const v: ModelParamsValue = {};
  const num = (x: unknown): number | undefined => (typeof x === 'number' ? x : undefined);
  if (obj.temperature != null) v.temperature = num(obj.temperature);
  if (obj.top_p != null) v.topP = num(obj.top_p);
  if (obj.max_tokens != null) v.maxTokens = num(obj.max_tokens);
  if (t != null) {
    const mode = typeof t.mode === 'string' ? t.mode : undefined;
    if (mode === 'on' || mode === 'off' || mode === 'auto') v.thinkingMode = mode;
    if (typeof t.effort === 'string') v.thinkingEffort = t.effort;
    const budget = t.budgetTokens ?? t.budget_tokens;   // 容忍别名
    if (budget != null) v.thinkingBudget = num(budget);
  }
  if (obj.extra && typeof obj.extra === 'object') v.extra = obj.extra as Record<string, unknown>;
  return v;
}

/** 表单值 → LlmParams.toMap 结构 JSON 串（null 字段省略；全空 → null=清空）。 */
export function serializeModelParams(v: ModelParamsValue): string | null {
  const m: Record<string, unknown> = {};
  if (v.temperature != null) m.temperature = v.temperature;
  if (v.topP != null) m.top_p = v.topP;
  if (v.maxTokens != null) m.max_tokens = v.maxTokens;
  const thinking: Record<string, unknown> = {};
  if (v.thinkingMode) thinking.mode = v.thinkingMode;
  // effort/budget 仅 mode=on 才落库：off/auto 下发时 effort 无意义（网关 off 分支不发 effort），
  // 且格式纠正（如硅基流动 deepseek 旧配置按模型名落到 deepseek 格式时设过 effort）会残留矛盾值。
  if (v.thinkingMode === 'on') {
    if (v.thinkingEffort) thinking.effort = v.thinkingEffort;
    if (v.thinkingBudget != null) thinking.budgetTokens = v.thinkingBudget;
  }
  if (Object.keys(thinking).length > 0) m.thinking = thinking;
  if (v.extra && Object.keys(v.extra).length > 0) m.extra = v.extra;
  if (Object.keys(m).length === 0) return null;
  return JSON.stringify(m);
}

/** extra JSON 逃生舱：对象 ⇄ 字符串（编辑框用；脏 JSON 返回原串让用户改）。 */
export function extraToText(extra?: Record<string, unknown>): string {
  if (!extra || Object.keys(extra).length === 0) return '';
  try {
    return JSON.stringify(extra, null, 2);
  } catch {
    return '';
  }
}

export function extraFromText(text: string): Record<string, unknown> | undefined {
  const t = text.trim();
  if (!t) return undefined;
  try {
    const p = JSON.parse(t);
    return p && typeof p === 'object' ? (p as Record<string, unknown>) : undefined;
  } catch {
    return undefined;   // 脏 JSON 提示用户修正（不落库）
  }
}
