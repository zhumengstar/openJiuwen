/**
 * Workflow Stream Proxy API Route
 *
 * Proxies SSE streaming requests to Example Cloud ModelArts workflow API.
 * Server-side requests bypass CORS restrictions.
 *
 * For development with self-signed certificates, set NODE_TLS_REJECT_UNAUTHORIZED=0
 */

import { NextRequest } from 'next/server'
import { WORKFLOW_CONFIG } from '@/lib/api/workflow/mock-workflow-data'
import https from 'https'
import http from 'http'
import { Readable } from 'stream'

export const runtime = 'nodejs' // Use Node.js runtime for streaming

export async function POST(request: NextRequest) {
  try {
    // Parse request body
    const reqBody = await request.json()
    const { inputs, token, workflow_id, conversation_id } = reqBody

    // Also check URL query parameters
    const urlWorkflowId = request.nextUrl.searchParams.get('workflow_id')
    const urlConversationId = request.nextUrl.searchParams.get('conversation_id')

    // Use URL params if provided, otherwise use body params
    const finalWorkflowId = urlWorkflowId || workflow_id
    const finalConversationId = urlConversationId || conversation_id

    // 调试日志已按评审要求移除：发布包不携带 IAM Token / 参数抓包日志；
    // 如需调试请自行加回并用环境变量门控，如 if (process.env.DEBUG_API_PROXY) console.log(...)

    if (!token) {
      console.error('[API Proxy] 错误：请求体中缺少 token')
      return new Response(
        JSON.stringify({ error: 'Missing IAM token' }),
        { status: 400, headers: { 'Content-Type': 'application/json' } }
      )
    }

    // Use provided workflow_id/conversation_id or fall back to default config
    const actualWorkflowId = finalWorkflowId || WORKFLOW_CONFIG.workflowId
    const actualConversationId = finalConversationId || WORKFLOW_CONFIG.conversationId

    // Construct workflow URL with dynamic parameters
    // 脱敏：ModelArts 基址走环境变量 MODELARTS_BASE_URL，默认占位符（见 .env.local，已 gitignore）
    const originalBaseUrl = process.env.MODELARTS_BASE_URL ?? 'https://__YOUR_MODELARTS_HOST__/v1'
    const url = `${originalBaseUrl}/${WORKFLOW_CONFIG.projectId}/workflows/${actualWorkflowId}/conversations/${actualConversationId}?version=latest`

    // （调试日志已移除：Token 前20字符、inputs 明文、云端请求体等抓包输出不入发布包）

    // Make request using https module with rejectUnauthorized: false for dev
    const urlObj = new URL(url)
    const isHttps = urlObj.protocol === 'https:'

    const options = {
      hostname: urlObj.hostname,
      port: urlObj.port || (isHttps ? 443 : 80),
      path: urlObj.pathname + urlObj.search,
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'X-Auth-Token': token,
      },
      // Demo/Testing environment: disable SSL verification for self-signed certificate
      ...(isHttps ? {
        rejectUnauthorized: false,
      } : {}),
    }

    // （调试日志已移除：hostname/path/token 长度等不入发布包）

    // Create a promise wrapper for the request
    const streamResponse = await new Promise<{ response: http.IncomingMessage; bodyStream: Readable }>((resolve, reject) => {
      const req = (isHttps ? https : http).request(options, (res) => {
        resolve({ response: res, bodyStream: res as unknown as Readable })
      })

      req.on('error', reject)
      req.write(JSON.stringify({ inputs }))
      req.end()
    })

    const { response, bodyStream } = streamResponse

    if (response.statusCode !== 200) {
      let errorText = ''
      bodyStream.on('data', chunk => { errorText += chunk })

      await new Promise(resolve => {
        bodyStream.on('end', resolve)
        bodyStream.on('error', resolve)
      })

      // 错误日志默认精简（不打印响应头/完整响应体/完整 URL，与发布包清洁度要求一致）
      if (process.env.DEBUG_API_PROXY) {
        console.error('='.repeat(80))
        console.error('[API Proxy] 上游请求失败')
        console.error('[API Proxy] 状态码:', response.statusCode)
        console.error('[API Proxy] 状态描述:', response.statusMessage)
        console.error('[API Proxy] 响应 Header keys:', Object.keys(response.headers).join(', '))
        console.error('[API Proxy] 错误响应体:', errorText.slice(0, 200))
        console.error('[API Proxy] 请求 pathname:', new URL(url).pathname)
        console.error('[API Proxy] 请求方法:', options.method)
        console.error('='.repeat(80))
      } else {
        console.error('[API Proxy] 上游请求失败，状态码:', response.statusCode, '（设置 DEBUG_API_PROXY=1 查看详情）')
      }
      return new Response(
        JSON.stringify({ error: 'Workflow request failed', status: response.statusCode, details: errorText }),
        { status: response.statusCode || 500, headers: { 'Content-Type': 'application/json' } }
      )
    }

    // Convert Node.js Readable to Web ReadableStream
    // （SSE 事件逐条抓包日志已按评审要求移除，仅保留流错误日志）
    const webStream = new ReadableStream({
      start(controller) {
        bodyStream.on('data', (chunk: Buffer) => {
          controller.enqueue(chunk)
        })

        bodyStream.on('end', () => {
          controller.close()
        })

        bodyStream.on('error', (err) => {
          console.error('[API Proxy] 流错误:', err)
          controller.error(err)
        })
      },
    })

    // Return the SSE stream with proper headers
    return new Response(webStream, {
      status: 200,
      headers: {
        'Content-Type': 'text/event-stream',
        'Cache-Control': 'no-cache',
        'Connection': 'keep-alive',
        'Access-Control-Allow-Origin': '*',
      },
    })
  } catch (error) {
    console.error('Error in stream proxy:', error)
    return new Response(
      JSON.stringify({
        error: 'Internal server error',
        message: error instanceof Error ? error.message : 'Unknown error'
      }),
      { status: 500, headers: { 'Content-Type': 'application/json' } }
    )
  }
}

// OPTIONS handler for CORS preflight
export async function OPTIONS() {
  return new Response(null, {
    status: 200,
    headers: {
      'Access-Control-Allow-Origin': '*',
      'Access-Control-Allow-Methods': 'POST, OPTIONS',
      'Access-Control-Allow-Headers': 'Content-Type, X-Auth-Token',
    },
  })
}
