import { backfillFinalToolCalls, finalizeIncompleteToolCalls } from '../agent-tool-calls.js';
import { isToolResultError } from '../../services/agent/tool-result-status.js';
import { createHash } from 'node:crypto';
import { buildTimelineFromBuffer } from '../event-builder.js';
import { buildPushedContentCard, buildPushedFileCard, parseJsonRecord, PushedContentPairer, pushedContentPairKey, type PushedContentRecord } from './agent-push-content.js';

export interface ReplayFrame { id: string; event: string; data: Record<string, any>; timestamp: number }

export const REPLAY_METADATA_ORDER_VERSION = 1;

/**
 * Allocate stable fallback IDs for Java frames that have no SSE cursor.
 * Full replays reuse their earlier identities; cursor-based increments start
 * after the occurrences already persisted for the same frame payload.
 */
export function createReplayFrameIdAllocator(previousFrames: ReplayFrame[], fullReplay: boolean) {
  const reusableIds = new Map<string, Array<{ occurrence: number; id: string }>>();
  const nextOccurrences = new Map<string, number>();
  for (const frame of previousFrames) {
    const match = /^(frame:[a-f0-9]{64})(?::(\d+))?$/.exec(frame.id);
    if (!match) { continue; }
    const [, baseId, rawOccurrence] = match;
    const occurrence = Number(rawOccurrence ?? 0);
    nextOccurrences.set(baseId, Math.max(nextOccurrences.get(baseId) ?? 0, occurrence + 1));
    if (fullReplay) {
      const ids = reusableIds.get(baseId) ?? [];
      ids.push({ occurrence, id: frame.id });
      reusableIds.set(baseId, ids);
    }
  }
  for (const ids of reusableIds.values()) { ids.sort((left, right) => left.occurrence - right.occurrence); }

  return (javaId: string | undefined, event: string, data: unknown): string => {
    if (javaId !== undefined) { return replayFrameId(javaId, event, data); }
    const baseId = replayFrameId(undefined, event, data);
    const reusable = reusableIds.get(baseId)?.shift();
    if (reusable) { return reusable.id; }
    const occurrence = nextOccurrences.get(baseId) ?? 0;
    nextOccurrences.set(baseId, occurrence + 1);
    return replayFrameId(undefined, event, data, occurrence);
  };
}

function pushedContentIdentity(push: Partial<PushedContentRecord>): string {
  return JSON.stringify([
    push.type || 'text', push.title || '', push.data || '', push.dataLength,
    push.format, push.timestamp, push.filePath, push.fileName, push.fileSize,
    push.mimeType, push.downloadUrl, push.autoPushed,
  ]);
}

function pushesFromReplay(frames: ReplayFrame[]): PushedContentRecord[] {
  const pushes: PushedContentRecord[] = [];
  const pairer = new PushedContentPairer();
  for (const frame of frames) {
    pairer.beginFrame();
    const data = frame.data;
    if (frame.event === 'tool_result') {
      const result = parseJsonRecord(data.result ?? data.output);
      const card = data.toolName === 'push_content' && result
        ? buildPushedContentCard(result)
        : data.toolName === 'push_file' && result
          ? buildPushedFileCard(result)
          : null;
      if (card && pairer.shouldEmitSynthetic(card)) { pushes.push(card); }
    } else if (frame.event === 'push_content') {
      const card = data as PushedContentRecord;
      if (pairer.shouldEmitNative(card)) { pushes.push(card); }
    }
  }
  return pushes;
}

function orderReplayFramesByJavaCursor(frames: ReplayFrame[]): ReplayFrame[] {
  const ordered = [...frames];
  const cursorGroups = new Map<string, Array<{ slot: number; cursor: number; frame: ReplayFrame }>>();
  for (const [slot, frame] of ordered.entries()) {
    const match = /^java:(.+)-(\d+)$/.exec(frame.id);
    if (!match) { continue; }
    const [, engineTaskId, rawCursor] = match;
    const group = cursorGroups.get(engineTaskId) ?? [];
    group.push({ slot, cursor: Number(rawCursor), frame });
    cursorGroups.set(engineTaskId, group);
  }

  // Reorder only slots owned by the same engine task. Frames without Java SSE
  // IDs retain their positions, and unrelated engine IDs cannot affect each other.
  for (const group of cursorGroups.values()) {
    const sorted = [...group].sort((left, right) => left.cursor - right.cursor || left.slot - right.slot);
    for (const [index, entry] of group.entries()) {
      ordered[entry.slot] = sorted[index]!.frame;
    }
  }
  return ordered;
}

/** Reproject legacy overlapping replays once; newer metadata is already ordered. */
export function repairPersistedReplayMetadata(previous: Record<string, any>): {
  metadata: Record<string, any>;
  changed: boolean;
  targetVersion: number;
} {
  const frames = Array.isArray(previous.remoteReplayFrames) ? previous.remoteReplayFrames as ReplayFrame[] : [];
  const version = Number(previous.remoteReplayOrderVersion ?? 0);
  if (!frames.some(frame => /^java:(.+)-(\d+)$/.test(frame.id))
      || (Number.isFinite(version) && version >= REPLAY_METADATA_ORDER_VERSION)) {
    return { metadata: previous, changed: false, targetVersion: REPLAY_METADATA_ORDER_VERSION };
  }

  const ordered = orderReplayFramesByJavaCursor(frames);
  const needsReprojection = ordered.some((frame, index) => frame !== frames[index]);
  const metadata = needsReprojection
    ? mergeReplayMetadata(previous, [], false)
    : { ...previous, remoteReplayOrderVersion: REPLAY_METADATA_ORDER_VERSION };
  return { metadata, changed: true, targetVersion: REPLAY_METADATA_ORDER_VERSION };
}

/** Merge by Java cursor, so replaying an overlapping segment is idempotent. */
export function mergeReplayMetadata(previous: Record<string, any>, incoming: ReplayFrame[], _fullReplay: boolean): Record<string, any> {
  const frames = new Map<string, ReplayFrame>();
  for (const frame of [...(Array.isArray(previous.remoteReplayFrames) ? previous.remoteReplayFrames : []), ...incoming]) { frames.set(frame.id, frame); }
  const replay = orderReplayFramesByJavaCursor(Array.from(frames.values()));
  // A no-cursor Java replay still cannot reproduce TS-synthesized cards or
  // historical metadata. Merge every replay into the persisted presentation.
  const tools = new Map<string, Record<string, any>>((previous.toolCalls ?? []).map((tool: any) => [tool.id, tool]));
  const replayedPushes: PushedContentRecord[] = [];
  const pushPairer = new PushedContentPairer();
  const timelineFrames: ReplayFrame[] = [];
  const workflowEvents: Record<string, any>[] = [];
  const subagents = new Map<string, any>();
  const receivedToolResultIds = new Set<string>();
  const addPush = (push: PushedContentRecord, frame: ReplayFrame) => {
    replayedPushes.push(push);
    timelineFrames.push({ ...frame, id: frame.id + ':push', event: 'push_content', data: push });
  };
  for (const frame of replay) {
    pushPairer.beginFrame();
    const data = { ...frame.data };
    let type = frame.event;
    let includeInTimeline = true;
    if (type === 'text_delta') { type = 'content_delta'; }
    if (type === 'tool_call') {
      const id = String(data.toolCallId ?? data.id ?? `replay-tool-${frame.id}`);
      data.id = id;
      tools.set(id, { ...tools.get(id), id, toolName: data.toolName, input: data.input, inputSummary: JSON.stringify(data.input ?? {}), status: 'running' });
    } else if (type === 'tool_result') {
      const id = String(data.toolCallId ?? data.id ?? Array.from(tools.values()).find(tool => tool.toolName === data.toolName && tool.status === 'running')?.id ?? `replay-tool-${frame.id}`);
      const result = data.result ?? data.output;
      const output = typeof result === 'string' ? result : JSON.stringify(result ?? '');
      data.id = id; data.output = output; data.status = isToolResultError(result, data.status, data.isError) ? 'error' : 'complete';
      tools.set(id, { ...tools.get(id), id, toolName: data.toolName ?? tools.get(id)?.toolName, status: isToolResultError(result, data.status, data.isError) ? 'error' : 'completed', output, outputSummary: output });
      receivedToolResultIds.add(id);
      // A resumed result can finish a tool whose call was in the initial segment.
      if (!timelineFrames.some(item => item.event === 'tool_call' && item.data.id === id)) {
        timelineFrames.push({ ...frame, id: frame.id + ':call', event: 'tool_call', data: { ...tools.get(id), input: tools.get(id)?.input } });
      }
      const specialResult = parseJsonRecord(result);
      const card = data.toolName === 'push_content' && specialResult
        ? buildPushedContentCard(specialResult)
        : data.toolName === 'push_file' && specialResult
          ? buildPushedFileCard(specialResult)
          : null;
      if (card && pushPairer.shouldEmitSynthetic(card)) { addPush(card, frame); }
    } else if (type === 'push_content') {
      const card = data as PushedContentRecord;
      if (pushPairer.shouldEmitNative(card)) { replayedPushes.push(card); }
      else { includeInTimeline = false; }
    }
    if (type === 'done' || type === 'task_complete' || type === 'complete') {
      const taskStatus = typeof data.status === 'string' ? data.status : 'completed';
      const finalToolCalls = backfillFinalToolCalls(
        Array.from(tools.values()) as any,
        Array.isArray(data.toolCalls) ? data.toolCalls : [],
        receivedToolResultIds,
      );
      finalizeIncompleteToolCalls(Array.from(tools.values()) as any, taskStatus, receivedToolResultIds);
      for (const call of finalToolCalls) {
        timelineFrames.push({ ...frame, id: frame.id + ':tool:' + call.id, event: 'tool_result', data: { id: call.id, toolName: call.toolName, output: call.output ?? '', status: call.status === 'error' ? 'error' : 'complete' } });
      }
    }
    if (type.startsWith('workflow_')) { workflowEvents.push(data); }
    if (type === 'subagent_start' || type === 'subagent_end') {
      const id = String(data.subAgentId ?? data.agentId ?? frame.id);
      const previousAgent = subagents.get(id);
      subagents.set(id, { id: `remote-subagent-${id}`, type: 'subagent', text: data.summary ?? data.goal ?? previousAgent?.text ?? '', status: type === 'subagent_end' ? 'complete' : 'streaming', startedAt: previousAgent?.startedAt ?? frame.timestamp, ...(type === 'subagent_end' ? { completedAt: frame.timestamp } : {}), meta: { ...previousAgent?.meta, subAgentId: id, subAgentType: data.subAgentType ?? previousAgent?.meta?.subAgentType } });
    }
    if (includeInTimeline) { timelineFrames.push({ ...frame, event: type, data }); }
  }
  const timeline = buildTimelineFromBuffer(timelineFrames).map(event => ({ ...event, id: `remote-replay-${event.id}` }));
  const previousPushes = new Map<string, PushedContentRecord[]>();
  for (const push of previous.pushedContents ?? []) {
    const key = pushedContentPairKey(push);
    previousPushes.set(key, [...(previousPushes.get(key) ?? []), push]);
  }
  // Replace only cards owned by the earlier Java replay. A TS-only card with
  // identical content is an independent delivery and must survive new frames.
  for (const push of pushesFromReplay(previous.remoteReplayFrames ?? [])) {
    const candidates = previousPushes.get(pushedContentPairKey(push));
    if (!candidates?.length) { continue; }
    const identity = pushedContentIdentity(push);
    const exactIndex = candidates.findIndex(candidate => pushedContentIdentity(candidate) === identity);
    // Older metadata may not contain every normalized field. Retain the
    // content-key fallback for that data, but never prefer it over an exact twin.
    candidates.splice(exactIndex >= 0 ? exactIndex : 0, 1);
  }
  const pushes = [...replayedPushes];
  for (const unmatched of previousPushes.values()) { pushes.push(...unmatched); }

  const events = new Map<string, any>();
  const eventKey = (event: any) => event.meta?.toolCallId ? `${event.type}:${event.meta.toolCallId}` : event.id;
  const pushedEventKey = (event: any) => JSON.stringify([event.meta?.pushType, event.meta?.title, event.text, event.meta?.metadata?.fileName, event.meta?.metadata?.downloadUrl]);
  const previousPushedEvents = new Map<string, any[]>();
  for (const event of previous.events ?? []) {
    if (String(event.id).startsWith('remote-replay-')) { continue; }
    if (event.type === 'pushed') {
      const key = pushedEventKey(event);
      previousPushedEvents.set(key, [...(previousPushedEvents.get(key) ?? []), event]);
    } else { events.set(eventKey(event), event); }
  }
  for (const event of [...timeline, ...subagents.values()]) {
    events.set(event.type === 'pushed' ? event.id : eventKey(event), event);
  }
  for (const unmatched of previousPushedEvents.values()) {
    for (const event of unmatched) { events.set(`previous-pushed:${event.id}:${events.size}`, event); }
  }
  return {
    ...previous,
    draft: false,
    ...(replay.length > 0 ? { remoteReplayOrderVersion: REPLAY_METADATA_ORDER_VERSION } : {}),
    remoteReplayFrames: replay,
    toolCalls: Array.from(tools.values()),
    pushedContents: pushes,
    events: Array.from(events.values()),
    workflowEvents,
  };
}

export function replayFrameId(javaId: string | undefined, event: string, data: unknown, occurrence = 0): string {
  if (javaId !== undefined) { return `java:${javaId}`; }
  const digest = createHash('sha256').update(JSON.stringify([event, data])).digest('hex');
  return `frame:${digest}${occurrence > 0 ? `:${occurrence}` : ''}`;
}
