/**
 * 全局类型定义（与后端 lead-agent API 契约对齐）。
 */

/** 登录会话（localStorage 持久化） */
export interface Session {
  id: string;          // sys_user.id
  username: string;
  roleId: string;      // 活动岗位（DB role id，进 JWT，登录/切换时定）
  roleIds: string[];   // 全量分配岗位（多岗位选择/切换用，来自登录响应）
  role?: Role;
  token: string;       // JWT（请求头 Authorization: Bearer）
  ts: number;
}

/** 岗位（GET /api/user/roles 返回，UI 合并 display_name/color_family） */
export interface Role {
  id: string;
  name: string;
  desc?: string;
  icon?: string | null;
  agentIds: string[];
  isSystem: boolean;
  // UI 合并字段
  display_name?: string;
  role_desc?: string;
  color_family?: string;
}

/** 智能体（GET /api/user/agents 返回 + AGENT_UI 合并） */
export interface Agent {
  agentId: string;
  displayName: string;
  role?: string;
  status?: string;
  description?: string | null;
  tags?: string[];
  capabilities?: string[];
  dataSources?: string[];
  // UI 合并字段（fetchAgents 时由 agentWithUi 从碎片 getAgentMeta 合并）
  agent_type?: string;        // = agentId（兼容原逻辑）
  color_family?: string;
  short_desc?: string;        // 碎片呈现:一句话描述
  starters?: string[];        // 碎片呈现:典型任务
  view?: 'chat' | 'split' | 'writing';  // 碎片呈现:视图类型(chat=单栏对话流;split=两栏结果+对话;writing=三栏二期)
  // 以下已弃用(路由后端驱动,不再赋值),保留 optional 兼容旧引用
  /** @deprecated 路由后端驱动 */
  route?: string;
  /** @deprecated 路由后端驱动 */
  form?: string;
  /** @deprecated 路由后端驱动 */
  keywords?: string[];
}

/** 对话会话（GET /api/conversations 返回，对齐原型 thread 结构） */
export interface Thread {
  id: string;
  agent_type?: string | null;   // DB agentId
  agent_name?: string | null;
  title?: string | null;
  /** 报告名（2026-10-10）：模型自拟（专业写作 start_report 受理 / 自由写作 confirm_outline）或用户改名。
   *  侧栏会话列表显示它（优先于 title=用户原话），也是侧栏「重命名」的写入目标。null=未启动过报告。 */
  report_subject?: string | null;
  pinned?: boolean;
  created_at?: number;         // epoch ms
  model_config_id?: string | null;  // M3 会话覆盖模型（写作模型卡）
  params?: string | null;   // 批2 会话级采样/思考参数 JSON（写作模型卡高级参数折叠区，LlmParams.toMap 结构）
  ticket_no?: string | null;   // 业务场景键（EDD 工单号等），后端首条 user 消息识别落库，溯源按它反查
  selected_kb?: string[] | null;  // 统一知识库多选（2026-10-09）：KB 路由名数组（"user:库名"/平台裸库名
                                  // 混选），null/空数组=未绑定（仅智能体自带库）；绑定只经
                                  // ensureConversation 单通道（PUT 改不了，D2 禁换）
  messages?: Message[];
  _deleted_at?: number;        // 软删除标记（前端 cache 用）
  stage?: string;              // 写作视图阶段（二期）
}

/**
 * 动线快捷操作按钮（SSE quick_actions 事件载荷，qa-rating-quick-actions-spec §2）。
 * findingId 只由后端下发，前端零正则解析；按钮=消息（send 直接发预定义话术）。
 */
export interface QuickActionData {
  id: string;
  label: string;
  /** send=点击即发送；draft=点击填入输入框（用户补值后手发）；disabled=置灰不可点（reason 说明）；
   *  panel=点击开前端只读面板，不开对话轮（T7.2 优化中心入口，message 恒空串） */
  message: string;
  mode: 'send' | 'draft' | 'disabled' | 'panel';
  kind: 'primary' | 'ghost';
  findingId?: string | null;
  reason?: string | null;
}

/** 一组按钮（anchor 挂到最新 assistant 气泡下；同 anchor 新事件替换旧组）。
 *  agentId=T7.2 组级新增（后端 sink 处 def 权威注入；能力路由会话前端 thread 未必绑 agent）。 */
export interface QuickActionGroup {
  anchor: string;
  actions: QuickActionData[];
  agentId?: string | null;
}

/** 消息（thread.messages 元素） */
export interface Message {
  role: 'user' | 'assistant' | 'system';
  content: string;
  agent?: string | null;       // 注意:存的是 displayName 不是 agentId
  agentId?: string | null;     // 预留:消息归属 agentId(@提及切 agent 时未来按消息渲染,一期不用)
  ts: number;
  streaming?: boolean;         // 前端流式渲染标记
  stopped?: boolean;           // 被用户手动停止（内容不完整）
  phase?: string | null;       // 阶段标识（retrieval/report），子 Agent 多阶段输出时按 phase 拆气泡
  phase_event?: string | null; // 子智能体生命周期信号（"done"=节点完成），碎片自行判断渲染
  stale?: boolean;             // 重写轮"待重写"标记（上一轮完成、本轮还没轮到，灰态非绿✓）
  roundClosed?: boolean;       // 前端本地标记：已被新轮次写作"关回合"的旧气泡（流式期间用，不落库）
  quickActions?: QuickActionGroup[]; // 前端本地标记：挂在该气泡下的动线按钮组（仅渲染态，不落库，刷新后消失）
  isAction?: boolean;          // 前端本地标记：该用户消息由动线按钮发出（⚡操作气泡，不落库）
}

/** Agent 自定义 SSE 命名事件（2026-10 M3 A2A 碎片，资产配置智能体接入引入）。
 *  lead 对子 Agent 自定义 type 事件（interaction_pending / report_charts / stage_* / system_notice 等）
 *  以 event:{type} + 完整 payload 透传（OrchestratorController extractEvent）。
 *  chat.ts 白名单外命名事件 + interaction_pending 载荷经 onAgentEvent 进 store 线程级列表；
 *  渲染态不落库（刷新即清，恢复走重发——子 Agent pending 分支对新消息必回卡）。 */
export interface AgentEvent {
  event: string;      // SSE event 名（interaction_pending / report_charts / system_notice / …）
  data: any;          // 事件载荷（自定义事件为 {type, payload} 结构）
  ts: number;         // 到达时间（epoch ms，碎片按序消费）
}

/** routeMessage 返回 */
export interface RouteResult {
  agent_type: string | 'none';
  confidence: number;
  reason: string;
  should_switch: boolean;
  agent?: Agent;
}
