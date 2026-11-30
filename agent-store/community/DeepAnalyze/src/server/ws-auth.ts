import { randomBytes } from 'node:crypto';
import { Hono } from 'hono';
import type { AuthUser } from './middleware/auth.js';
import { getRepos } from '../store/repos/index.js';

export interface WsPrincipal {
  readonly user: Readonly<AuthUser>;
  readonly tenantId: string;
  readonly expiresAt: number;
}

const TICKET_TTL = 30_000;
const CONNECTION_TTL = 5 * 60_000;
const MAX_TICKETS = 2048;
const tickets = new Map<string, { principal: WsPrincipal; origin: string; expiresAt: number }>();

// Reverse proxies must preserve Origin. Additional public origins are explicit;
// never trust arbitrary X-Forwarded-Host values supplied by an API client.
export function allowedWsOrigin(origin: string | null, requestUrl: string): boolean {
  if (!origin || origin === 'null') { return false; }
  try {
    const parsed = new URL(origin);
    if (!['http:', 'https:'].includes(parsed.protocol) || parsed.origin !== origin) { return false; }
    const allowed = new Set([
      new URL(requestUrl).origin,
      'http://localhost:3000', 'http://127.0.0.1:3000',
      ...(process.env.DA_WS_ALLOWED_ORIGINS ?? '').split(',').map(v => v.trim()).filter(Boolean),
    ]);
    return allowed.has(origin);
  } catch { return false; }
}

export function issueWsTicket(user: AuthUser, origin: string, now = Date.now()): string | null {
  if (process.env.DA_REMOTE_PROFILE === 'setup') { return null; }
  for (const [key, value] of tickets) {
    if (value.expiresAt <= now) { tickets.delete(key); }
  }
  if (!user?.id || tickets.size >= MAX_TICKETS) { return null; }
  const ticket = randomBytes(32).toString('base64url');
  const principal = Object.freeze({
    user: Object.freeze({ ...user }), tenantId: user.orgId ?? 'default-user',
    expiresAt: now + CONNECTION_TTL,
  });
  tickets.set(ticket, { principal, origin, expiresAt: now + TICKET_TTL });
  return ticket;
}

/** Synchronous read/delete makes consumption single use in either server runtime. */
export function consumeWsTicket(request: Request, now = Date.now()): WsPrincipal | null {
  if (process.env.DA_REMOTE_PROFILE === 'setup') { return null; }
  const url = new URL(request.url);
  const key = url.searchParams.get('ticket') ?? '';
  const entry = tickets.get(key);
  tickets.delete(key);
  if (!entry || entry.expiresAt <= now || entry.principal.expiresAt <= now) { return null; }
  const origin = request.headers.get('origin');
  if (origin !== entry.origin || !allowedWsOrigin(origin, request.url)) { return null; }
  return entry.principal;
}

export function createWsTicketRoutes() {
  const routes = new Hono<{ Variables: { user: AuthUser } }>();
  routes.post('/', c => {
    if (!allowedWsOrigin(c.req.header('origin') ?? null, c.req.url)) {
      return c.json({ error: 'forbidden_origin' }, 403);
    }
    const ticket = issueWsTicket(c.get('user') as AuthUser, c.req.header('origin')!);
    c.header('Cache-Control', 'no-store');
    if (!ticket) { return c.json({ error: 'ticket_unavailable' }, 503); }
    return c.json({ ticket, expiresIn: TICKET_TTL / 1000 });
  });
  return routes;
}

export async function canReceiveWsObject(principal: WsPrincipal, kind: 'kb' | 'workflow', id: string): Promise<boolean> {
  if (!principal || principal.expiresAt <= Date.now() || !id || id.length > 256) { return false; }
  const repos = await getRepos();
  const tenant = repos.forTenant(principal.tenantId);
  if (kind === 'kb') { return !!(await tenant.knowledgeBase.get(id)); }
  const workflow = await repos.workflow.get(id);
  return !!workflow?.sessionId && !!(await tenant.session.get(workflow.sessionId));
}
