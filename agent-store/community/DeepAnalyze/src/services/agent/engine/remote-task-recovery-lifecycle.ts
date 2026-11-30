import { PgAgentTaskRepo } from '../../../store/repos/agent-task.js';
import type pg from 'pg';
import { projectRemoteTerminal } from './remote-terminal-projection.js';
import { getPool } from '../../../store/pg.js';
import { getRepos } from '../../../store/repos/index.js';
import { RemoteTaskRecoveryRepo } from '../../../store/repos/remote-task-recovery.js';
import { AgentEngineClient } from './agent-engine-client.js';
import { RemoteTaskRecoveryWorker, type RecoveryTask } from './remote-task-recovery-worker.js';
export type RemoteTerminalProjection = (task: RecoveryTask, tenant: string) => Promise<void>;
export async function startRemoteTaskRecovery(): Promise<RemoteTaskRecoveryWorker> {
 const queue = new RemoteTaskRecoveryRepo(await getPool());
 const repos = await getRepos();
 await queue.bootstrap();
 const worker = new RemoteTaskRecoveryWorker({ queue, tasks: (tenant, client) => client ? new PgAgentTaskRepo({ query: client.query.bind(client), connect: async () => ({query: client.query.bind(client),release: () => {}}) } as unknown as pg.Pool) : repos.forTenant(tenant).agentTask, remote: new AgentEngineClient(), onTerminal: (async (task, tenant, client) => projectRemoteTerminal(await getPool(), task, tenant, client)) });
 worker.start();
 return worker;
}
