import type { Plugin } from 'vite'
import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import svgr from 'vite-plugin-svgr'
import { spawn, spawnSync, type ChildProcess } from 'child_process'
import { createHash, randomUUID } from 'node:crypto'
import { createHmac, timingSafeEqual } from 'node:crypto'
import type { ServerResponse } from 'http'
import path from 'path'
import fs from 'fs'
import os from 'os'

type ConfigWithLogger = { logger?: { error?: (msg: string, opts?: { error?: Error }) => void } }

interface ErrorWithCode {
  code?: string
}

/**
 * 敏感字段键名判断：与后端 jiuwenswarm.common.utils._KV_SENSITIVE_PATTERN +
 * _NAMED_SENSITIVE_KV_PATTERN 的并集语义保持一致。
 *
 * 后端用通用单词边界 ``(?<![A-Za-z0-9])...(?![A-Za-z0-9])``，可正确匹配连字符/
 * 点号等分隔的键名（``my-api-key`` / ``my.token``）。这里采用与之等价的 token 化
 * 方案：将键名按非字母数字切分，若 token 集合命中敏感词即判定为敏感键。该方案
 * 与后端 ``stream_logger._looks_secret`` 思路一致，天然覆盖各种分隔符，且能排除
 * ``context_window_tokens``（``tokens`` 复数 = 计数，非凭证）。
 */
const SECRET_TOKENS = new Set([
  'token', 'password', 'passwd', 'pwd', 'secret', 'apikey', 'authorization',
  'authorisation', 'credential', 'userid',
])
// 显式排除的非凭证键名（含敏感子串但语义非凭证）。
const NON_SENSITIVE_KEY_OVERRIDES = new Set(['context_window_tokens', 'context_window_token'])

function looksSecretKey(keyLower: string): boolean {
  if (!keyLower || NON_SENSITIVE_KEY_OVERRIDES.has(keyLower)) return false
  // 按非字母数字切分（与后端 _looks_secret 一致：_ - . / 等都是分隔符）。
  const tokens = new Set(
    keyLower.split(/[^a-z0-9]+/i).filter((t) => t.length > 0)
  )
  if (tokens.size === 0) return false
  // "tokens" 复数 = 计数字段（tokens_used / total_tokens），非凭证，排除。
  if (tokens.has('tokens')) return false
  if (setIntersect(tokens, SECRET_TOKENS)) return true
  // api_key / api-key → {api, key}；private_key → {private, key}；
  // access_token → {access, token}（token 已覆盖，但显式列出双 token 防漏）；
  // user_id → {user, id}；refresh_token → token 已覆盖。
  if (tokens.has('api') && tokens.has('key')) return true
  if (tokens.has('private') && tokens.has('key')) return true
  if (tokens.has('user') && tokens.has('id')) return true
  return false
}

function setIntersect(a: Set<string>, b: Set<string>): boolean {
  // 用 Array.from 规避 Set 直接迭代在某些 TS target 下的 TS2802。
  for (const x of Array.from(a)) if (b.has(x)) return true
  return false
}

/**
 * 凭证值形态：即便没有敏感键名上下文，值本身是已知前缀的凭证（OpenAI/Bearer/JWT/
 * GitHub/GitLab token）也要脱敏。与后端 _SENSITIVE_PATTERNS 对齐。
 *
 * Bearer 用后行断言只捕获令牌值本体（不含 "Bearer " 前缀），使指纹与后端
 * _BEARER_SENSITIVE_PATTERN 的 group(2)（token 本体）一致，跨端可关联。
 */
const SENSITIVE_VALUE_PATTERNS: { re: RegExp }[] = [
  { re: /\beyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\b/g }, // JWT
  { re: /\bsk-[A-Za-z0-9]{8,}\b/g },                                 // OpenAI 风格
  { re: /\bghp_[A-Za-z0-9]{20,}\b/g },                               // GitHub PAT
  { re: /\bglpat-[A-Za-z0-9_-]{20,}\b/g },                           // GitLab PAT
  { re: /(?<=\bBearer\s+)[A-Za-z0-9\-._~+/]+=*/gi },                // Authorization Bearer（仅 token 本体）
]

/**
 * 对单个敏感值做带指纹的脱敏：``******(fp:xxxxxxxx)``。
 * 指纹 = SHA256(值) 前 4 字节（8 位 hex），与后端 _fingerprint 算法一致，
 * 同一 key 在前后端两套日志中指纹相同，便于跨端关联排查。不可逆。
 *
 * 若 value 本身已是脱敏产物（``******`` 或 ``******(fp:..)``），原样返回不重算，
 * 与后端 _masked_with_fp 的 _is_already_masked 判断一致——避免对"指纹值"再算
 * 指纹导致跨日志关联失效。
 */
const ALREADY_MASKED_RE = new RegExp(
  '^' + '******'.replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + '(\\(fp:[0-9a-f]{8}\\))?$'
)

function isAlreadyMasked(value: string): boolean {
  return !!value && ALREADY_MASKED_RE.test(value)
}

function maskWithFp(value: string): string {
  if (!value) return '******'
  if (isAlreadyMasked(value)) return value
  try {
    const fp = createHash('sha256').update(value, 'utf8').digest('hex').slice(0, 8)
    return `******(fp:${fp})`
  } catch {
    return '******'
  }
}

/**
 * 对值做形态脱敏：把值中出现的凭证片段（sk-/Bearer/JWT 等）原地替换为带指纹掩码。
 * 用于无敏感键名但值含凭证的场景（如一段日志文本里夹带 sk-xxx）。
 */
function maskValueShapes(value: string): string {
  let out = value
  for (const { re } of SENSITIVE_VALUE_PATTERNS) {
    out = out.replace(re, (m) => maskWithFp(m))
  }
  return out
}

/**
 * 递归脱敏任意结构（对象/数组/字符串）。键名命中敏感词的值整体替换为 ``******(fp:..)``；
 * 字符串值再做形态脱敏兜底。与后端 SensitiveDataFilter 行为对齐。
 */
function maskSensitive(payload: unknown): unknown {
  if (payload === null || payload === undefined) return payload
  if (Array.isArray(payload)) {
    return payload.map((item) => maskSensitive(item))
  }
  if (typeof payload === 'object') {
    const result: Record<string, unknown> = {}
    for (const [k, v] of Object.entries(payload as Record<string, unknown>)) {
      if (looksSecretKey(k.toLowerCase())) {
        // 敏感键：整体脱敏（保留指纹）。非字符串值先序列化再算指纹，便于关联。
        const strVal = typeof v === 'string' ? v : safeStringify(v)
        result[k] = maskWithFp(strVal)
      } else {
        result[k] = maskSensitive(v)
      }
    }
    return result
  }
  if (typeof payload === 'string') {
    return maskValueShapes(payload)
  }
  return payload
}

function safeStringify(v: unknown): string {
  try {
    return typeof v === 'string' ? v : JSON.stringify(v)
  } catch {
    return String(v)
  }
}


/**
 * file-api 使用的项目根目录，需与后端 get_root_dir() 一致。
 * 优先级：环境变量 > 已存在的用户工作区 ~/.jiuwenswarm > 仓库根。
 */
function resolveProjectRootDir(): string {
  const envRoot = process.env.JIUWENSWARM_ROOT || process.env.JIUWENSWARM_PROJECT_ROOT
  if (envRoot) {
    const resolved = path.resolve(envRoot)
    console.log('[file-api] 使用环境变量根目录:', resolved)
    return resolved
  }
  const home = process.env.USERPROFILE || process.env.HOME || ''
  if (home) {
    // 优先检查多实例环境变量
    const envWorkspace = process.env.JIUWENSWARM_DATA_DIR
    if (envWorkspace) {
      console.log('[file-api] 使用 JIUWENSWARM_DATA_DIR:', path.resolve(envWorkspace))
      return path.resolve(envWorkspace)
    }
    const userWorkspace = path.join(home, '.jiuwenswarm')
    if (fs.existsSync(userWorkspace)) {
      console.log('[file-api] 使用用户工作区:', path.resolve(userWorkspace))
      return path.resolve(userWorkspace)
    }
  }
  const repoRoot = path.resolve(__dirname, '../../../')
  console.log('[file-api] 使用仓库根目录:', repoRoot)
  return repoRoot
}

const FILE_CONTENT_ENCODING_ALIASES: Record<string, string> = {
  utf8: 'utf-8',
  'utf_8': 'utf-8',
  gb2312: 'gb18030',
  gbk: 'gb18030',
  'shift-jis': 'shift_jis',
  sjis: 'shift_jis',
  euc_kr: 'euc-kr',
  latin1: 'iso-8859-1',
}

function normalizeFileContentEncoding(encoding: string): string {
  const key = encoding.trim().toLowerCase()
  return FILE_CONTENT_ENCODING_ALIASES[key] ?? key
}

function decodeFileContent(raw: Buffer, requestedEncoding: string): { content: string; encoding: string } {
  const normalizedEncoding = normalizeFileContentEncoding(requestedEncoding || 'utf-8')
  if (normalizedEncoding !== 'auto') {
    return {
      content: new TextDecoder(normalizedEncoding, { fatal: true }).decode(raw),
      encoding: normalizedEncoding,
    }
  }

  const candidates = ['utf-8', 'gb18030', 'big5', 'shift_jis', 'euc-kr', 'iso-8859-1']
  for (const candidate of candidates) {
    try {
      return {
        content: new TextDecoder(candidate, { fatal: true }).decode(raw),
        encoding: candidate,
      }
    } catch {
      /* try next encoding */
    }
  }
  throw new Error('Unable to decode file with any known encoding')
}

const DOWNLOAD_CONTENT_TYPES: Record<string, string> = {
  '.md': 'text/markdown; charset=utf-8',
  '.markdown': 'text/markdown; charset=utf-8',
  '.txt': 'text/plain; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.jsonl': 'application/x-ndjson; charset=utf-8',
  '.csv': 'text/csv; charset=utf-8',
  '.html': 'text/html; charset=utf-8',
  '.htm': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.ts': 'text/plain; charset=utf-8',
  '.tsx': 'text/plain; charset=utf-8',
  '.py': 'text/plain; charset=utf-8',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.webp': 'image/webp',
  '.gif': 'image/gif',
  '.svg': 'image/svg+xml',
  '.bmp': 'image/bmp',
  '.avif': 'image/avif',
  '.pdf': 'application/pdf',
  '.docx': 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
  '.xlsx': 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
}

function downloadContentType(filePath: string): string {
  return DOWNLOAD_CONTENT_TYPES[path.extname(filePath).toLowerCase()] || 'application/octet-stream'
}

function handleFileStreamError(res: ServerResponse, error: NodeJS.ErrnoException): void {
  if (res.headersSent) {
    res.destroy(error)
    return
  }

  res.statusCode = error.code === 'EACCES' || error.code === 'EPERM' ? 403 : 500
  res.removeHeader('content-length')
  res.removeHeader('content-disposition')
  res.removeHeader('accept-ranges')
  res.removeHeader('content-range')
  res.setHeader('content-type', 'application/json; charset=utf-8')
  res.end(JSON.stringify({
    error: res.statusCode === 403 ? 'file_access_denied' : 'file_read_failed',
  }))
}

function resolveFileDownloadSecret(): string | null {
  const envSecret = process.env.JIUWENSWARM_FILE_DOWNLOAD_SECRET
  if (envSecret && envSecret.length >= 32) return envSecret

  const workspace = process.env.JIUWENSWARM_WORKSPACE || path.join(process.env.HOME || process.env.USERPROFILE || '', '.jiuwenswarm')
  const secretPath = path.join(workspace, 'config', '.file_download_secret')
  try {
    const secret = fs.readFileSync(secretPath, 'utf8').trim()
    return secret.length >= 32 ? secret : null
  } catch {
    return null
  }
}

function validateFileDownloadToken(token: string): { path: string } | null {
  const parts = token.split('.')
  if (parts.length !== 2) return null
  const [payloadBase64, signature] = parts

  const secret = resolveFileDownloadSecret()
  if (!secret) return null
  const expected = createHmac('sha256', secret).update(payloadBase64).digest('hex')
  const actual = Buffer.from(signature, 'hex')
  const expectedBuffer = Buffer.from(expected, 'hex')
  if (actual.length !== expectedBuffer.length || !timingSafeEqual(actual, expectedBuffer)) return null

  try {
    const payload = JSON.parse(Buffer.from(payloadBase64, 'base64url').toString('utf8')) as Record<string, unknown>
    // 普通 file download token：携带 path 字段
    if (typeof payload.path === 'string' && payload.path && typeof payload.sid === 'string') {
      return { path: payload.path }
    }
    // skill_content_image token：携带 name + relative_path，需解析为绝对路径
    if (String(payload.purpose || '').trim() === 'skill_content_image') {
      const name = String(payload.name || '').trim()
      const relativePath = String(payload.relative_path || '').trim()
      if (!name || !relativePath) return null
      const rootDir = resolveProjectRootDir()
      const skillDir = path.resolve(rootDir, 'agent', 'workspace', 'skills', name)
      const fullPath = path.resolve(skillDir, relativePath)
      // 安全检查：确保路径在 skills 目录下
      const skillsRoot = path.resolve(rootDir, 'agent', 'workspace', 'skills')
      const rel = path.relative(skillsRoot, fullPath)
      if (rel.startsWith('..') || path.isAbsolute(rel)) return null
      return { path: fullPath }
    }
    return null
  } catch {
    return null
  }
}

/** WS proxy 中常见的、可安全忽略的 socket 错误码（跨平台） */
const WS_PROXY_IGNORABLE_CODES = new Set([
  'EPIPE',          // 对端已关闭
  'ECONNRESET',     // 连接被重置
  'ECONNABORTED',   // 连接被中止 (Windows 常见)
  'ECONNREFUSED',   // 后端未启动 / 端口不可达
  'ERR_STREAM_WRITE_AFTER_END',
])

/** 过滤 Vite 内置的 ws proxy socket 报错，避免控制台刷屏 */
function suppressWsProxySocketErrors(): Plugin {
  return {
    name: 'suppress-ws-proxy-socket-errors',
    config(config) {
      const logger = (config as ConfigWithLogger).logger
      if (!logger?.error) return
      const orig = logger.error.bind(logger)
      logger.error = (msg: string, opts?: unknown) => {
        if (typeof msg === 'string' && msg.includes('ws proxy socket error')) {
          const code = (opts as { error?: ErrorWithCode } | undefined)?.error?.code
          if (code && WS_PROXY_IGNORABLE_CODES.has(code)) return
        }
        orig(msg, opts as { error?: Error } | undefined)
      }
    },
  }
}

// https://vitejs.dev/config/
function portFromEnv(name: string, fallback: number): number {
  const value = Number.parseInt(process.env[name] ?? '', 10)
  return Number.isInteger(value) && value > 0 && value <= 65535 ? value : fallback
}

const frontendPort = portFromEnv('FRONTEND_PORT', 5174)
const webPort = portFromEnv('WEB_PORT', 18999)
const webTarget = `http://127.0.0.1:${webPort}`
// In Vite development, reuse the Python OAuth receiver instead of maintaining
// a second in-memory handoff implementation.
const hubOAuthBroker = process.env.JIUWENSWARM_HUB_OAUTH_BROKER_URL

const isElectronBuild = process.env.ELECTRON === 'true'

export default defineConfig({
  base: isElectronBuild ? './' : '/',
  plugins: [suppressWsProxySocketErrors(), react(), svgr()],
  optimizeDeps: {
    include: ['exceljs', 'jszip', 'saxes', 'ssf'],
  },
  resolve: {
    dedupe: ['react', 'react-dom'],
    alias: {
      '@': path.resolve(__dirname, './src'),
      'lucide-react': path.resolve(__dirname, './node_modules/lucide-react'),
      react: path.resolve(__dirname, './node_modules/react'),
      'react-dom': path.resolve(__dirname, './node_modules/react-dom'),
      'react-i18next': path.resolve(__dirname, './node_modules/react-i18next'),
    },
  },
  server: {
    host: '127.0.0.1',
    allowedHosts: ['127.0.0.1'],
    port: frontendPort,
    strictPort: true,
    proxy: {
      '/file-api': { target: webTarget, changeOrigin: true },
      '/ws/git': { target: webTarget, ws: true, changeOrigin: true },
      ...(hubOAuthBroker ? {
        '/marketplace-oauth/hub': { target: hubOAuthBroker },
        '/oauth/hub': { target: hubOAuthBroker },
      } : {}),
      '/api': {
        target: webTarget,
        changeOrigin: true,
      },
      '/skillhub-api': {
        target: 'http://119.8.233.112:8080',
        changeOrigin: true,
        rewrite: (path) => path.replace(/^\/skillhub-api/, '/api/v1'),
      },
      '/ws': {
        target: webTarget, 
        ws: true,
        changeOrigin: true,
        configure: (proxy) => {
          proxy.on('error', (err, _req, _res) => {
            const code = (err as ErrorWithCode).code
            if (code && WS_PROXY_IGNORABLE_CODES.has(code)) {
              return
            }
            console.error('[vite] ws proxy error:', err.message)
          })
        },
      },
    },
  },
})
