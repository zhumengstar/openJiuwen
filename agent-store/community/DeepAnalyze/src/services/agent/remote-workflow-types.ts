// Remote workflow event contract extracted from the deep-analyze branch. No TS execution runtime.
export interface WorkflowStartEvent {
  type: "workflow_start";
  workflowId: string;
  sessionId?: string;
  parentTaskId?: string;
  mode: "pipeline" | "graph" | "council" | "parallel" | "single";
  goal: string;
  teamName?: string;
  agentCount?: number;
}

export interface WorkflowCompleteEvent {
  type: "workflow_complete";
  workflowId: string;
  sessionId?: string;
  parentTaskId?: string;
  status: "completed" | "partial" | "failed" | "cancelled";
  totalDuration: number;
}

export interface WorkflowAgentStartEvent {
  type: "workflow_agent_start";
  workflowId: string;
  agentId: string;
  role: string;
  task?: string;
}

export interface WorkflowAgentCompleteEvent {
  type: "workflow_agent_complete";
  workflowId: string;
  agentId: string;
  role: string;
  status: "completed" | "failed" | "cancelled";
  duration: number;
}

export interface WorkflowAgentChunkEvent {
  type: "workflow_agent_chunk";
  workflowId: string;
  agentId: string;
  content: string;
  /** Alias for content — matches WsServerMessage field name */
  chunk: string;
}

export interface WorkflowAgentToolCallEvent {
  type: "workflow_agent_tool_call";
  workflowId: string;
  agentId: string;
  toolName: string;
  /** Alias for toolName — matches WsServerMessage field name */
  tool: string;
  input: Record<string, unknown>;
  /** Alias for input — matches WsServerMessage field name */
  args: Record<string, unknown>;
}

export interface WorkflowAgentToolResultEvent {
  type: "workflow_agent_tool_result";
  workflowId: string;
  agentId: string;
  toolName: string;
  /** Alias for toolName — matches WsServerMessage field name */
  tool: string;
  result: unknown;
}

/** Union of all workflow event types. */
export type WorkflowEvent =
  | WorkflowStartEvent
  | WorkflowCompleteEvent
  | WorkflowAgentStartEvent
  | WorkflowAgentCompleteEvent
  | WorkflowAgentChunkEvent
  | WorkflowAgentToolCallEvent
  | WorkflowAgentToolResultEvent;
