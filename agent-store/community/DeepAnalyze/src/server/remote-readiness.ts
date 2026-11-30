/** Remote dependency checks are diagnostics; startup keeps TS and Java isolated. */
export type RemoteProfile = 'setup' | 'chat' | 'knowledge';
export interface RemotePolicy {
  profile: RemoteProfile;
  engineUrl: string;
  engineSecret: string;
  knowledgeUrl: string;
  knowledgeSecret: string;
  platformUrl: string;
  platformDelegationSecret: string;
}
type Json = Record<string, unknown>;
export class RemoteReadinessError extends Error {
  constructor(public readonly component: string, message: string) {
    super(`Remote readiness: ${component}: ${message}`);
    this.name = 'RemoteReadinessError';
  }
}
function isJsonObject(value: unknown): value is Json {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}
function serviceUrl(value: string | undefined, name: string, required: boolean): string {
  if (!value?.trim()) {
    if (required) { throw new RemoteReadinessError(name, 'explicit URL is required'); }
    return '';
  }
  let url: URL;
  try { url = new URL(value); } catch { throw new RemoteReadinessError(name, 'invalid URL'); }
  if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password || url.search || url.hash) {
    throw new RemoteReadinessError(name, 'expected HTTP(S) service URL without credentials, query or fragment');
  }
  return url.toString().replace(/\/+$/, '');
}
export function remotePolicy(env: NodeJS.ProcessEnv = process.env): RemotePolicy {
  const profile = env.DA_REMOTE_PROFILE || 'knowledge';
  if (profile !== 'chat' && profile !== 'knowledge' && profile !== 'setup') {
    throw new RemoteReadinessError('profile', 'DA_REMOTE_PROFILE must be setup, chat or knowledge');
  }
  if (profile === 'setup') {
    return { profile, engineUrl: '', engineSecret: '', knowledgeUrl: '', knowledgeSecret: '', platformUrl: '',
      platformDelegationSecret: '' };
  }
  const policy = {
    profile,
    engineUrl: serviceUrl(env.AGENT_ENGINE_URL, 'java', true),
    engineSecret: env.AGENT_ENGINE_SECRET || '',
    knowledgeUrl: serviceUrl(env.KNOWLEDGE_SERVICE_URL, 'knowledge', profile === 'knowledge'),
    knowledgeSecret: env.KNOWLEDGE_SERVICE_SECRET || '',
    platformUrl: serviceUrl(env.TOOL_PLATFORM_URL, 'platform', profile === 'knowledge'),
    platformDelegationSecret: env.TOOL_PLATFORM_DELEGATION_SECRET || '',
  };
  if (!policy.engineSecret.trim()) {
    throw new RemoteReadinessError('java', 'service credential is required');
  }
  if (profile === 'knowledge' && !policy.knowledgeSecret.trim()) {
    throw new RemoteReadinessError('knowledge', 'service credential is required');
  }
  if (profile === 'knowledge' && (!policy.platformDelegationSecret.trim() || policy.platformDelegationSecret.length < 32)) {
    throw new RemoteReadinessError('platform delegation', 'independent service credential requires at least 32 characters');
  }
  return policy as RemotePolicy;
}
function object(value: unknown): Json {
  return isJsonObject(value) ? value : {};
}
function parseToolCatalog(payload: unknown): Json[] {
  const tools = Array.isArray(payload) ? payload : object(payload).tools;
  if (!Array.isArray(tools)) {
    throw new RemoteReadinessError('java catalog', 'missing or incompatible tool catalog');
  }
  return tools.map((tool, index) => {
    if (!isJsonObject(tool)) {
      throw new RemoteReadinessError('java catalog', `tool at index ${index} is not an object`);
    }
    if (typeof tool.name !== 'string' || !tool.name.trim()) {
      throw new RemoteReadinessError('java catalog', `tool at index ${index} has no valid name`);
    }
    return tool;
  });
}
export function engineReady(payload: unknown): boolean {
  const body = object(payload);
  if (body.ready === false || (body.status !== undefined && body.status !== 'ready' && body.status !== 'UP')) { return false; }
  if (body.requiredFailures !== undefined && !Array.isArray(body.requiredFailures)) { return false; }
  return (body.status === 'ready' || body.status === 'UP' || body.ready === true)
    && !(Array.isArray(body.requiredFailures) && body.requiredFailures.length > 0);
}
export async function checkRemoteReadiness(
  policy = remotePolicy(), request: (input: string | URL | Request, init?: RequestInit) => Promise<Response> = fetch,
): Promise<{ status: 'ready' | 'not_ready'; profile: RemoteProfile; mode?: 'setup-control-only'; unverified: string[] }> {
  if (policy.profile === 'setup') {
    return { status: 'not_ready', profile: 'setup', mode: 'setup-control-only', unverified: ['remoteExecutionDisabled'] };
  }
  async function jsonValue(component: string, url: string, headers: Record<string, string> = {}): Promise<unknown> {
    try {
      const response = await request(url, { headers: { Accept: 'application/json', ...headers },
        redirect: 'error', signal: AbortSignal.timeout(5000) });
      if (!response.ok) {
        const failure = response.status === 401 || response.status === 403
          ? `service rejected authentication (HTTP ${response.status})`
          : `HTTP ${response.status}`;
        throw new RemoteReadinessError(component, failure);
      }
      return await response.json();
    } catch (error) {
      if (error instanceof RemoteReadinessError) { throw error; }
      // Neither URL nor remote response bodies are logged: they can contain credentials or topology.
      throw new RemoteReadinessError(component, 'probe failed or returned invalid JSON');
    }
  }
  async function json(component: string, url: string, headers: Record<string, string> = {}): Promise<Json> {
    const payload = await jsonValue(component, url, headers);
    if (!isJsonObject(payload)) { throw new RemoteReadinessError(component, 'expected a JSON object response'); }
    return payload;
  }
  const ready = await json('java', `${policy.engineUrl}/ready`);
  if (!engineReady(ready)) { throw new RemoteReadinessError('java', 'required components are not ready'); }
  if (policy.profile === 'knowledge') {
    const tools = parseToolCatalog(await jsonValue('java catalog', `${policy.engineUrl}/api/agents/tools`,
      policy.engineSecret ? { 'X-Engine-Secret': policy.engineSecret } : {}));
    const toolNames = tools.map(tool => tool.name);
    if (new Set(toolNames).size !== toolNames.length) {
      throw new RemoteReadinessError('java catalog', 'duplicate tool names');
    }
    // deferred/readOnly describe runtime dispatch; catalog readiness only proves required names are exposed.
    for (const name of ['reprocess_document', 'cron_create']) {
      if (!toolNames.includes(name)) {
        throw new RemoteReadinessError('java catalog', `required tool ${name} is missing`);
      }
    }
    const platform = await json('platform', `${policy.platformUrl}/readyz`);
    if (platform.status !== 'ready' && platform.status !== 'ok') {
      throw new RemoteReadinessError('platform', 'required dependencies are not ready');
    }
  }
  return { status: 'ready', profile: policy.profile,
    unverified: ['modelInvocation', 'sharedVolumeContent', 'externalDelivery'] };
}
