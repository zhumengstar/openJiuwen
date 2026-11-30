/** 后端 API 契约类型（P0 子集） */

export interface Customer {
  id: number
  name: string
  phone?: string
  customer_level?: string
  age?: number
  gender?: string
  occupation?: string
  [key: string]: unknown
}

export interface CustomerSummary {
  customer: Record<string, unknown>
  assetInfo?: Record<string, unknown>
  activityInfo?: Record<string, unknown>
  stats: {
    heldCount: number
    recommendedCount: number
    maturedCount: number
    holdingValue: number
  }
  heldProducts: Record<string, unknown>[]
  recommendedProducts: Record<string, unknown>[]
  maturedProducts: Record<string, unknown>[]
}

/** 产品目录条目（GET /api/products） */
export interface Product {
  id: number
  code: string
  name: string
  type?: string
  risk_rating?: string
  status?: string
  [key: string]: unknown
}

export interface ChatSession {
  id: string
  customer_id: number
  title: string
  status: 'active' | 'archived'
  created_at: string
  updated_at: string
}

export interface ChatMessage {
  id?: number
  session_id?: string
  role: 'user' | 'assistant'
  content: string
  reasoning?: string
  tool_calls?: ToolEvent[]
  created_at?: string
  /** 前端流式渲染状态 */
  streaming?: boolean
}

export interface ToolEvent {
  phase: 'start' | 'end'
  name: string
  args?: unknown
  preview?: string
}

/** SSE 事件（后端 app/agent/sse.py 协议） */
export type SseEvent =
  | { type: 'text'; text: string }
  | { type: 'reasoning'; text: string }
  | { type: 'tool_call'; tool: ToolEvent }
  | { type: 'final'; content: string }
  | { type: 'interrupt'; content: string }
  | { type: 'error'; error: string }
  | { type: 'done' }
