// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { evidenceCounts, runtimeHitUsable } from './evidencePresentation.js';
import {
  evidenceStatusSeverity,
  normalizeEvidenceStatus,
  parseRuntimeEvidenceOutput,
  PROVIDER_QUERY_KIND,
  readEvidenceReceipts,
} from './evidenceReceipts.js';

export {
  parseOntologyContextOutput,
  parseRuntimeEvidenceOutput,
} from './evidenceReceipts.js';

const EVIDENCE_TOOL_NAME = 'ontology_evidence_search';
const CONTEXT_TOOL_NAME = 'ontology_context';
const BUSINESS_DATA_TOOL_NAME = 'business_data_search';
const NORMALIZED_TOOL_KINDS = ['tool', 'business_data', 'web_search', 'solver'];

const plainObject = (value) =>
  value != null && typeof value === 'object' && !Array.isArray(value);

const decodeJsonString = (source, key) => {
  const escapedKey = String(key).replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const match = new RegExp(
    `"${escapedKey}"\\s*:\\s*("(?:\\\\.|[^"\\\\])*")`,
  ).exec(source);
  if (!match) {
    return '';
  }
  try {
    return JSON.parse(match[1]);
  } catch {
    return '';
  }
};

const extractCompleteHitObjects = (source) => {
  const marker = '"hits":[';
  const markerIndex = source.indexOf(marker);
  if (markerIndex === -1) {
    return [];
  }

  const hits = [];
  let objectStart = -1;
  let depth = 0;
  let inString = false;
  let escaped = false;

  for (
    let index = markerIndex + marker.length;
    index < source.length;
    index += 1
  ) {
    const currentCharacter = source[index];
    if (inString) {
      if (escaped) {
        escaped = false;
      } else if (currentCharacter === '\\') {
        escaped = true;
      } else if (currentCharacter === '"') {
        inString = false;
      } else {
        continue;
      }
      continue;
    }
    if (currentCharacter === '"') {
      inString = true;
      continue;
    }
    if (currentCharacter === '{') {
      if (depth === 0) {
        objectStart = index;
      }
      depth += 1;
      continue;
    }
    if (currentCharacter === '}') {
      if (depth === 0) {
        continue;
      }
      depth -= 1;
      if (depth === 0 && objectStart !== -1) {
        try {
          const hit = JSON.parse(source.slice(objectStart, index + 1));
          if (hit && typeof hit === 'object') {
            hits.push(hit);
          }
        } catch {
          // A historical output preview may end in the middle of the last hit.
        }
        objectStart = -1;
      }
      continue;
    }
    if (currentCharacter === ']' && depth === 0) {
      break;
    }
  }
  return hits;
};

export const parseOntologyEvidenceOutput = (value) => {
  if (plainObject(value)) {
    if (value.contract !== 'OntologyEvidenceSearch/v1') {
      return null;
    }
    return {
      ...value,
      preview_truncated: Boolean(
        value.preview_truncated || value.projection_truncated,
      ),
    };
  }
  const source = typeof value === 'string' ? value.trim() : '';
  if (!source) {
    return null;
  }
  try {
    const parsed = JSON.parse(source);
    if (parsed?.contract !== 'OntologyEvidenceSearch/v1') {
      return null;
    }
    return { ...parsed, preview_truncated: false };
  } catch {
    if (!source.includes('"contract":"OntologyEvidenceSearch/v1"')) {
      return null;
    }
    return {
      contract: 'OntologyEvidenceSearch/v1',
      success: source.includes('"success":true'),
      status: decodeJsonString(source, 'status'),
      result_code: decodeJsonString(source, 'result_code'),
      ontology_id: decodeJsonString(source, 'ontology_id'),
      ontology_version: decodeJsonString(source, 'ontology_version'),
      ontology_epoch: decodeJsonString(source, 'ontology_epoch'),
      index_generation: decodeJsonString(source, 'index_generation'),
      query: decodeJsonString(source, 'query'),
      retrieval: { mode: decodeJsonString(source, 'mode') },
      hits: extractCompleteHitObjects(source),
      preview_truncated: true,
    };
  }
};

const appendToolEvent = (event, events) => {
  if (!event?.toolName) {
    return;
  }
  events.push({
    toolName: event.toolName || '',
    toolCallId: String(event.toolCallId || ''),
    status: normalizeEvidenceStatus(event.status) || 'success',
    input: event.input || {},
    output: event.output || '',
    outputProjection: plainObject(event.outputProjection) ?
      event.outputProjection :
      null,
    outputTruncated: Boolean(event.outputTruncated),
    outputRef: event.outputRef || '',
  });
};

const collectSubagentToolEvents = (group, events) => {
  Object.values(group?.children || {}).forEach((child) => {
    const orderedItems =
      Array.isArray(child?.items) && child.items.length ?
        child.items :
        [...(child?.events || []), ...(child?.childGroups || [])];
    orderedItems.forEach((event) => {
      if (event?.subtype === 'group' || (event?.children && !event?.toolName)) {
        collectSubagentToolEvents(event, events);
        return;
      }
      if (event?.kind === 'tool' || event?.toolName) {
        appendToolEvent(event, events);
      }
    });
  });
};

const rawSegmentToolEvent = (segment) => {
  const meta = segment.meta || {};
  return {
    toolName: meta.tool_name || meta.name || '',
    toolCallId: String(meta.tool_call_id || ''),
    status:
      normalizeEvidenceStatus(
        segment.toolStatus || meta.status || segment.state,
      ) || 'success',
    input: meta.input || {},
    output: meta.output_preview || segment.text || '',
    outputProjection: plainObject(meta.output_projection) ?
      meta.output_projection :
      null,
    outputTruncated: Boolean(meta.output_truncated),
    outputRef: meta.output_ref || '',
  };
};

const collectToolEvents = (segments = []) => {
  const events = [];
  (Array.isArray(segments) ? segments : []).forEach((segment) => {
    if (segment?.type === 'tool') {
      events.push(rawSegmentToolEvent(segment));
    } else if (segment?.type === 'subagent_group') {
      collectSubagentToolEvents(segment, events);
    } else if (
      NORMALIZED_TOOL_KINDS.includes(segment?.kind) &&
      segment?.toolName
    ) {
      appendToolEvent(segment, events);
    } else if (segment?.kind === 'subagent' && segment?.group) {
      collectSubagentToolEvents(segment.group, events);
    } else {
      return;
    }
  });
  return events;
};

const subjectKey = (resource, key) =>
  `${String(resource || '').trim()}:${String(key || '').trim()}`;

export const collectOntologyEvidence = (segments = []) => {
  const toolEvents = collectToolEvents(segments);
  const loadedSubjects = new Set(
    toolEvents
      .filter((event) => event.toolName === CONTEXT_TOOL_NAME)
      .map((event) => subjectKey(event.input?.resource, event.input?.key))
      .filter((key) => key !== ':'),
  );
  const searches = toolEvents
    .filter((event) => event.toolName === EVIDENCE_TOOL_NAME)
    .map((event) => {
      const parsed = parseOntologyEvidenceOutput(
        event.outputProjection || event.output,
      );
      if (!parsed) {
        return null;
      }
      return {
        ...parsed,
        preview_truncated: Boolean(
          parsed.preview_truncated ||
            parsed.projection_truncated ||
            (!event.outputProjection && event.outputTruncated),
        ),
      };
    })
    .filter(Boolean);

  if (searches.length === 0) {
    return null;
  }

  const hitsById = new Map();
  searches.forEach((search, searchIndex) => {
    (Array.isArray(search.hits) ? search.hits : []).forEach((hit) => {
      const evidenceId = String(hit?.evidence_id || '').trim();
      if (!evidenceId) {
        return;
      }
      const nextHit = {
        ...hit,
        ontology_id: hit.ontology_id || search.ontology_id || '',
        ontology_version:
          hit.ontology_version || search.ontology_version || '',
        ontology_epoch: hit.ontology_epoch || search.ontology_epoch || '',
        index_generation:
          hit.index_generation || search.index_generation || '',
        search_index: searchIndex,
        loaded: Boolean(
          hit.loaded_before ||
            loadedSubjects.has(subjectKey(hit.resource, hit.key)),
        ),
      };
      const existing = hitsById.get(evidenceId);
      if (
        !existing ||
        Number(nextHit.relevance_score || 0) >
          Number(existing.relevance_score || 0)
      ) {
        hitsById.set(evidenceId, nextHit);
      }
    });
  });

  const hits = [...hitsById.values()].sort(
    (left, right) =>
      Number(right.relevance_score || 0) - Number(left.relevance_score || 0) ||
      String(left.title || '').localeCompare(
        String(right.title || ''),
        'zh-CN',
      ),
  );
  const [firstSearch] = searches;
  const primary = searches.find((search) => search.success) || firstSearch;

  return {
    searches,
    hits,
    query:
      searches
        .map((search) => search.query)
        .filter(Boolean)
        .at(-1) || '',
    ontologyId: primary.ontology_id || '',
    ontologyVersion: primary.ontology_version || '',
    ontologyEpoch: primary.ontology_epoch || '',
    indexGeneration: primary.index_generation || '',
    retrievalMode: primary.retrieval?.mode || '',
    status: primary.status || '',
    resultCode: primary.result_code || '',
    previewTruncated: searches.some((search) => search.preview_truncated),
  };
};

const mergeEvidenceHit = (hitsById, hit) => {
  const evidenceId = String(hit?.evidence_id || '').trim();
  if (!evidenceId) {
    return;
  }
  const existing = hitsById.get(evidenceId);
  if (!existing) {
    hitsById.set(evidenceId, hit);
    return;
  }
  const merged = {
    ...hit,
    ...existing,
    loaded: Boolean(existing.loaded || hit.loaded),
    snippet: existing.snippet || hit.snippet || '',
    source_path: existing.source_path || hit.source_path || '',
  };
  if (evidenceStatusSeverity(hit.status) > evidenceStatusSeverity(existing.status)) {
    merged.status = hit.status;
    merged.outcome_code = hit.outcome_code ?? existing.outcome_code ?? null;
    merged.snippet = hit.snippet || merged.snippet;
  }
  hitsById.set(evidenceId, merged);
};

const runtimeSummary = (payload, receipt) => {
  if (receipt.status === 'failed') {
    return '本次执行失败，结果不作为回答依据。';
  }
  if (receipt.status === 'cancelled') {
    return '本次执行已取消，结果不作为回答依据。';
  }
  const candidates = [
    payload?.summary,
    payload?.message,
    payload?.result?.summary,
    payload?.data?.summary,
  ];
  return (
    candidates.map((value) => String(value || '').trim()).find(Boolean) ||
    (receipt.kind === PROVIDER_QUERY_KIND ?
      '业务查询结果已固化为可查回的运行事实。' :
      '执行结果已固化为可查回的运行事实。')
  );
};

// Only business_data_search carried a human summary next to its legacy receipt.
const runtimePayload = (event) => {
  if (event.toolName !== BUSINESS_DATA_TOOL_NAME) {
    return null;
  }
  const runtime = parseRuntimeEvidenceOutput(
    event.outputProjection || event.output,
  );
  return runtime?.payload || null;
};

const contextEvidenceHits = (receipt) =>
  receipt.evidence_ids.map((evidenceId, index) => ({
    evidence_id: evidenceId,
    kind: 'ontology_evidence',
    origin: 'context',
    resource: receipt.subject.resource || '',
    key: receipt.subject.key,
    title: receipt.source?.title || receipt.subject.key || '本体依据',
    section: receipt.source?.section || '',
    section_anchor: receipt.source?.section || '',
    source_path: receipt.source?.source_path || '',
    snippet: receipt.source?.snippet || '',
    ontology_id: receipt.subject.ontology_id || '',
    ontology_version: receipt.source?.ontology_version || '',
    ontology_epoch: receipt.source?.ontology_epoch || '',
    index_generation: receipt.source?.index_generation || '',
    relevance_score: Math.max(0.01, 1 - index * 0.01),
    confidence_band: 'high',
    loaded: true,
  }));

const runtimeEvidenceHit = (receipt, event) => {
  const isQuery = receipt.kind === PROVIDER_QUERY_KIND;
  const subject =
    receipt.subject.key ||
    (isQuery ? String(event.input?.entity || '').trim() : '');
  let title = subject || receipt.kind_label || '运行事实';
  if (isQuery) {
    title = subject ? `${subject}查询` : '业务数据查询';
  }
  return {
    evidence_id: receipt.evidence_id,
    kind: receipt.kind,
    kind_label: receipt.kind_label,
    tool_name: receipt.tool_name || event.toolName,
    origin: 'runtime',
    status: receipt.status,
    outcome_code: receipt.outcome_code,
    title,
    subject,
    subject_resource: receipt.subject.resource || '',
    query: isQuery ? String(event.input?.query || '').trim() : '',
    snippet: runtimeSummary(runtimePayload(event), receipt),
    persistence_status: receipt.persistence_status,
    grounding_status: receipt.grounding_status,
    grounding_warnings: receipt.grounding_warnings,
    derived_from: receipt.derived_from,
  };
};

const derivedOntologyHits = (runtimeHit) => {
  const resource = runtimeHit.subject_resource || '';
  return runtimeHit.derived_from
    .filter((evidenceId) => evidenceId.startsWith('ont_ev_'))
    .map((evidenceId, index) => ({
      evidence_id: evidenceId,
      kind: 'ontology_evidence',
      origin: 'runtime_grounding',
      resource,
      key: runtimeHit.subject,
      title:
        runtimeHit.subject ||
        (resource === 'object' ? '业务对象本体依据' : '本体依据'),
      snippet:
        '该本体证据已被当前运行事实引用，可在证据详情中查回原始定义。',
      relevance_score: Math.max(0.01, 0.95 - index * 0.01),
      confidence_band: 'high',
      loaded: true,
    }));
};

const sortOntologyHits = (hits) =>
  hits.sort(
    (left, right) =>
      Number(right.relevance_score || 0) - Number(left.relevance_score || 0) ||
      String(left.title || '').localeCompare(
        String(right.title || ''),
        'zh-CN',
      ),
  );

// Receipts without a lookup ID never become rows; they only reach the counts.
// A failed step stays a failure whatever happened to its write.
const unpersistedTally = (receipts) => {
  const usable = receipts.filter(runtimeHitUsable);
  const withPersistence = (status) =>
    usable.filter((receipt) => receipt.persistence_status === status).length;
  return {
    failed: receipts.length - usable.length,
    pending: withPersistence('pending'),
    persistFailed: withPersistence('persist_failed'),
  };
};

const turnEvidenceScope = (searchEvidence, ontology) => {
  const search = searchEvidence || {};
  const contextMeta =
    ontology.find((hit) => hit.ontology_id || hit.ontology_epoch) || {};
  return {
    searches: search.searches || [],
    query: search.query || '',
    ontologyId: search.ontologyId || contextMeta.ontology_id || '',
    ontologyVersion:
      search.ontologyVersion || contextMeta.ontology_version || '',
    ontologyEpoch: search.ontologyEpoch || contextMeta.ontology_epoch || '',
    indexGeneration:
      search.indexGeneration || contextMeta.index_generation || '',
    retrievalMode:
      search.retrievalMode || (ontology.length ? 'direct_context' : ''),
    status: search.status || (ontology.length ? 'resolved' : ''),
    previewTruncated: Boolean(search.previewTruncated),
  };
};

/**
 * Build the evidence view for one assistant turn.
 *
 * The UI must not depend on the model choosing ontology_evidence_search. Every
 * tool event is read through readEvidenceReceipts: ontology receipts (or a
 * structured ontology_context) carry immutable source evidence IDs, runtime
 * receipts carry Runtime Facts. Failed runtime facts stay visible but neither
 * count as usable evidence nor derive ontology lineage.
 */
export const collectTurnEvidence = (segments = []) => {
  const toolEvents = collectToolEvents(segments);
  const searchEvidence = collectOntologyEvidence(segments);
  const ontologyHitsById = new Map();
  const runtimeHitsById = new Map();
  const receipts = toolEvents.flatMap((event) =>
    readEvidenceReceipts(event).map((receipt) => ({ event, receipt })),
  );
  const runtimeReceipts = receipts.filter(
    ({ receipt }) => receipt.evidence_class === 'runtime',
  );

  (searchEvidence?.hits || []).forEach((hit) =>
    mergeEvidenceHit(ontologyHitsById, {
      ...hit,
      kind: 'ontology_evidence',
      origin: 'search',
    }),
  );

  // Loaded definitions merge before runtime lineage, as they did per tool.
  receipts
    .filter(({ receipt }) => receipt.evidence_class === 'ontology')
    .forEach(({ receipt }) =>
      contextEvidenceHits(receipt).forEach((hit) =>
        mergeEvidenceHit(ontologyHitsById, hit),
      ),
    );

  runtimeReceipts
    .filter(({ receipt }) => receipt.evidence_id)
    .forEach(({ event, receipt }) =>
      mergeEvidenceHit(runtimeHitsById, runtimeEvidenceHit(receipt, event)),
    );
  const unpersisted = unpersistedTally(
    runtimeReceipts
      .filter(({ receipt }) => !receipt.evidence_id)
      .map(({ receipt }) => receipt),
  );

  const runtime = [...runtimeHitsById.values()];
  // Only facts that are still successful after merging derive ontology lineage.
  runtime
    .filter((hit) => hit.status === 'success')
    .forEach((hit) =>
      derivedOntologyHits(hit).forEach((derivedHit) =>
        mergeEvidenceHit(ontologyHitsById, derivedHit),
      ),
    );

  const ontology = sortOntologyHits([...ontologyHitsById.values()]);
  // A turn with only unpersisted receipts shows no panel, as before receipts.
  if (ontology.length === 0 && runtime.length === 0) {
    return null;
  }

  return {
    ontology,
    runtime,
    all: [...ontology, ...runtime],
    counts: evidenceCounts({ ontology, runtime, unpersisted }),
    ...turnEvidenceScope(searchEvidence, ontology),
  };
};
