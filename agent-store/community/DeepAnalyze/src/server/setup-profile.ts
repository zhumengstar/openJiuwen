import { Hono, type MiddlewareHandler } from 'hono';
import { checkRemoteReadiness, RemoteReadinessError } from './remote-readiness.js';

export function isSetupProfile(): boolean { return process.env.DA_REMOTE_PROFILE === 'setup'; }

/** Matches the two existing setup wizards and model management, not arbitrary settings mutations. */
export function setupRequestAllowed(method: string, path: string): boolean {
  if (!path.startsWith('/api/')) { return path !== '/ws'; }
  if (method === 'GET' && ['/api/health', '/api/ready'].includes(path)) { return true; }
  if (method === 'GET' && /^\/api\/auth\/(mode|me|sso\/callback)$/.test(path)) { return true; }
  if (method === 'POST' && /^\/api\/auth\/(setup|login|logout|change-password|sso\/logout)$/.test(path)) { return true; }
  if (method === 'GET' && /^\/api\/setup\/(state|environment)$/.test(path)) { return true; }
  if (method === 'POST' && /^\/api\/setup\/(complete|download)$/.test(path)) { return true; }
  if (method === 'GET' && /^\/api\/modules(?:\/[a-z0-9_-]+)?$/.test(path)) { return true; }
  if (method === 'POST' && /^\/api\/modules\/[a-z0-9_-]+\/(install|uninstall|mark-installed|start|stop|reset-error)$/.test(path)) { return true; }
  if (method === 'PUT' && /^\/api\/modules\/[a-z0-9_-]+\/config$/.test(path)) { return true; }
  if (method === 'GET' && /^\/api\/settings(?:\/(registry(?:\/[a-z0-9_-]+)?|providers(?:\/[a-z0-9_-]+)?|defaults|enhanced-models|mineru-config|mineru-status|auth|services))?\/?$/.test(path)) { return true; }
  if (method === 'PUT' && /^\/api\/settings\/(providers\/[a-z0-9_-]+|defaults|enhanced-models|mineru-config|auth)$/.test(path)) { return true; }
  if (method === 'DELETE' && /^\/api\/settings\/providers\/[a-z0-9_-]+$/.test(path)) { return true; }
  return method === 'POST' && /^\/api\/settings\/(providers\/[a-z0-9_-]+\/test|auto-configure)$/.test(path);
}

export const setupExecutionGuard: MiddlewareHandler = async (c, next) => {
  if (isSetupProfile() && !setupRequestAllowed(c.req.method, c.req.path)) {
    return c.json({ error: 'execution_disabled', profile: 'setup', mode: 'setup-control-only',
      message: 'Configure remote dependencies, then explicitly restart with chat or knowledge profile' }, 503);
  }
  await next();
};

/** Coalesced probe: public readiness must not fan out one remote probe per caller. */
export function createReadinessRoutes() {
  const routes = new Hono();
  let cached: Promise<{ body: Record<string, unknown>; status: 200 | 503 }> | null = null;
  let expiresAt = 0;
  routes.get('/', async c => {
    if (!cached || Date.now() >= expiresAt) {
      expiresAt = Date.now() + 5000;
      cached = checkRemoteReadiness().then(report => ({ body: report, status: report.status === 'ready' ? 200 as const : 503 as const }))
        .catch(error => ({ body: { status: 'not_ready', component: error instanceof RemoteReadinessError ? error.component : 'remote' }, status: 503 as const }));
    }
    const report = await cached;
    c.header('Cache-Control', 'no-store');
    return c.json(report.body, report.status);
  });
  return routes;
}
