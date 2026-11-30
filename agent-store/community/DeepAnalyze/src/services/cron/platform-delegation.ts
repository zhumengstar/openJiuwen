import { createHmac, randomUUID } from 'node:crypto';

export const PLATFORM_DELEGATION_HEADER = 'X-Platform-Delegation';
export const PLATFORM_DELEGATION_AUDIENCE = 'tool-platform-main';

function scopeFor(method: string, path: string): string | null {
  if (method === 'GET' && path === '/v1/cron/due') { return 'cron:claim'; }
  if (method === 'POST' && /^\/v1\/cron\/[^/]+\/(renew|result)$/.test(path)) { return 'cron:report'; }
  if (method === 'GET' && (path === '/v1/cron/occurrences' || /^\/v1\/cron\/jobs(?:\/[^/]+)?$/.test(path))) { return 'cron:read'; }
  if ((method === 'POST' && (path === '/v1/cron/jobs' || path === '/v1/cron/embedding-reindex' || /^\/v1\/cron\/jobs\/[^/]+\/run$/.test(path)))
    || (['PUT', 'DELETE'].includes(method) && /^\/v1\/cron\/jobs\/[^/]+$/.test(path))) { return 'cron:manage'; }
  return null;
}

/** Service credential, not a user's bearer token. Tenant and operation stay explicit and signed. */
export function signPlatformDelegation(tenantId: string, method: string, path: string,
  secret = process.env.TOOL_PLATFORM_DELEGATION_SECRET || '', nowSeconds = Math.floor(Date.now() / 1000)): string {
  if (!secret.trim() || secret.length < 32) { throw new Error('TOOL_PLATFORM_DELEGATION_SECRET requires at least 32 characters'); }
  if (!tenantId.trim() || tenantId.length > 256 || /[\u0000-\u001f\u007f]/.test(tenantId)) { throw new Error('Explicit delegation tenant is required'); }
  const scope = scopeFor(method, path);
  if (!scope) { throw new Error('Platform service delegation does not support this operation'); }
  const payload = Buffer.from(JSON.stringify({ v: 1, iss: 'deepanalyze-service', aud: PLATFORM_DELEGATION_AUDIENCE,
    sub: 'ts-cron', tenantId, iat: nowSeconds, exp: nowSeconds + 30,
    scopes: [scope], method, path, nonce: randomUUID() }), 'utf8').toString('base64url');
  return `${payload}.${createHmac('sha256', secret).update(payload).digest('base64url')}`;
}
