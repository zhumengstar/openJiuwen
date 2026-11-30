// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
// EvidenceReceipt/v1 entries are server-built and only trusted from the bounded
// tool output projection. Model-visible output, parsedOutput and script stdout
// are never searched for receipts; older sessions go through the compat reader.
export const EVIDENCE_RECEIPT_CONTRACT = 'EvidenceReceipt/v1';
export const TOOL_EVIDENCE_PROJECTION_CONTRACT = 'ToolEvidenceProjection/v1';
export const PROVIDER_QUERY_KIND = 'provider_query';
// Deterministic runs publish the handler's own structured result as their
// projection, so receipts found there are handler output, not server receipts.
export const DETERMINISTIC_TOOL_CALL_ID = 'deterministic';

const CONTEXT_TOOL_NAME = 'ontology_context';
const BUSINESS_DATA_TOOL_NAME = 'business_data_search';
const MAX_RECEIPTS_PER_CALL = 4;
const MAX_EVIDENCE_IDS = 20;
const MAX_GROUNDING_WARNINGS = 8;
const ONTOLOGY_EVIDENCE_ID_PATTERN = /^ont_ev_[A-Za-z0-9_]{16,120}$/u;
const RUNTIME_EVIDENCE_ID_PATTERN = /^ev_[A-Za-z0-9]{16,64}$/u;
const KIND_PATTERN = /^[a-z][a-z0-9_]{2,47}$/u;
const OUTCOME_CODE_PATTERN = /^[A-Za-z0-9_.:-]{1,80}$/u;
const UNSAFE_SOURCE_PATH_PATTERN = /^[/\\]|^[A-Za-z]:|(?:^|[/\\])\.\.(?:[/\\]|$)/u;
const SUBJECT_RESOURCES = new Set(['object', 'operation', 'rule', 'metric', 'script']);
const PERSISTENCE_BY_CLASS = new Map([
  ['ontology', new Set(['static'])],
  ['runtime', new Set(['persisted', 'pending', 'persist_failed'])],
]);
const GROUNDING_STATUSES = new Set(['grounded', 'unverified', 'not_applicable']);
const EVENT_STATUSES_OVERRIDING_SUCCESS = new Set(['partial', 'failed', 'cancelled']);
const RUNTIME_TAG_OPEN = '<runtime-evidence>';
const RUNTIME_TAG_CLOSE = '</runtime-evidence>';
const STATUS_ALIASES = new Map([
  ['success', 'success'],
  ['succeeded', 'success'],
  ['completed', 'success'],
  ['complete', 'success'],
  ['finished', 'success'],
  ['done', 'success'],
  ['final', 'success'],
  ['ok', 'success'],
  ['partial', 'partial'],
  ['failed', 'failed'],
  ['fail', 'failed'],
  ['error', 'failed'],
  ['cancelled', 'cancelled'],
  ['canceled', 'cancelled'],
  ['aborted', 'cancelled'],
  ['abort', 'cancelled'],
]);
const STATUS_SEVERITY = new Map([
  ['success', 0],
  ['partial', 1],
  ['cancelled', 2],
  ['failed', 3],
]);

const plainObject = (value) =>
  value != null && typeof value === 'object' && !Array.isArray(value);

const textValue = (value) => (value == null ? '' : String(value).trim());

const boundedText = (value, limit) =>
  typeof value === 'string' ? value.trim().slice(0, limit) : '';

/** Map tool/event/receipt status spellings to success, partial, failed or cancelled. */
export const normalizeEvidenceStatus = (value) =>
  STATUS_ALIASES.get(textValue(value).toLowerCase()) || '';

export const evidenceStatusSeverity = (status) =>
  STATUS_SEVERITY.get(normalizeEvidenceStatus(status)) ?? -1;

/** Keep the worse status: failed > cancelled > partial > success. */
export const worseEvidenceStatus = (left, right) =>
  evidenceStatusSeverity(right) > evidenceStatusSeverity(left) ? right : left;

const receiptStatus = ({ declared, eventStatus, payloadFailed = false }) => {
  const explicit = normalizeEvidenceStatus(declared);
  if (explicit) {
    return explicit;
  }
  if (EVENT_STATUSES_OVERRIDING_SUCCESS.has(eventStatus)) {
    return eventStatus;
  }
  return payloadFailed ? 'failed' : 'success';
};

const parseJsonObject = (value) => {
  if (plainObject(value)) {
    return value;
  }
  const source = typeof value === 'string' ? value.trim() : '';
  if (!source) {
    return null;
  }
  try {
    const parsed = JSON.parse(source);
    return plainObject(parsed) ? parsed : null;
  } catch {
    return null;
  }
};

export const parseOntologyContextOutput = (value) => {
  const parsed = parseJsonObject(value);
  if (parsed?.contract !== 'OntologyContext/v2' || parsed?.success !== true) {
    return null;
  }
  return parsed;
};

// The server appends its receipt as the final segment of the model-visible text;
// a tag echoed earlier in the output is not a receipt.
const trailingRuntimeTag = (source) => {
  if (!source.endsWith(RUNTIME_TAG_CLOSE)) {
    return null;
  }
  const closeIndex = source.length - RUNTIME_TAG_CLOSE.length;
  const openIndex = source.lastIndexOf(RUNTIME_TAG_OPEN, closeIndex);
  if (openIndex === -1) {
    return null;
  }
  return source.slice(openIndex + RUNTIME_TAG_OPEN.length, closeIndex).trim();
};

export const parseRuntimeEvidenceOutput = (value) => {
  if (plainObject(value)) {
    if (plainObject(value.runtime_evidence)) {
      return { receipt: value.runtime_evidence, payload: value };
    }
    return null;
  }
  const source = typeof value === 'string' ? value.trim() : '';
  if (!source) {
    return null;
  }

  const payload = parseJsonObject(source);
  if (plainObject(payload?.runtime_evidence)) {
    return { receipt: payload.runtime_evidence, payload };
  }

  const tagged = trailingRuntimeTag(source);
  if (tagged === null) {
    return null;
  }
  const metadata = parseJsonObject(tagged);
  const receipt = metadata?.runtime_evidence;
  if (!plainObject(receipt)) {
    return null;
  }
  return { receipt, payload: metadata };
};

const idMatches = (value, patterns) =>
  typeof value === 'string' && patterns.some((pattern) => pattern.test(value));

const strictIdList = (values, patterns) => [
  ...new Set(
    (Array.isArray(values) ? values : []).filter((value) =>
      idMatches(value, patterns),
    ),
  ),
].slice(0, MAX_EVIDENCE_IDS);

// Historical sessions keep the prefix checks they were rendered with.
const prefixedIdList = (values, prefixes) =>
  (Array.isArray(values) ? values : [])
    .map(textValue)
    .filter((value) => prefixes.some((prefix) => value.startsWith(prefix)));

const enumValue = (value, allowed, fallback) =>
  allowed.has(value) ? value : fallback;

const outcomeCode = (value) =>
  typeof value === 'string' && OUTCOME_CODE_PATTERN.test(value) ? value : null;

const warningList = (values) =>
  (Array.isArray(values) ? values : [])
    .map((value) => boundedText(value, 80))
    .filter(Boolean)
    .slice(0, MAX_GROUNDING_WARNINGS);

const contractSubject = (value) => {
  const subject = plainObject(value) ? value : {};
  const resource = boundedText(subject.resource, 16);
  return {
    ontology_id: boundedText(subject.ontology_id, 160),
    resource: SUBJECT_RESOURCES.has(resource) ? resource : null,
    key: boundedText(subject.key, 256),
  };
};

const relativeSourcePath = (value) => {
  const sourcePath = boundedText(value, 512);
  return UNSAFE_SOURCE_PATH_PATTERN.test(sourcePath) ? '' : sourcePath;
};

const contractSource = (value) => {
  if (!plainObject(value)) {
    return null;
  }
  return {
    source_path: relativeSourcePath(value.source_path),
    source_content_sha256: boundedText(value.source_content_sha256, 96),
    ontology_version: boundedText(value.ontology_version, 160),
    ontology_epoch: boundedText(value.ontology_epoch, 160),
    index_generation: boundedText(value.index_generation, 160),
    title: boundedText(value.title, 120),
    snippet: boundedText(value.snippet, 240),
    section: '',
  };
};

const ontologyIdentity = (value) => {
  const evidenceIds = strictIdList(value.evidence_ids, [
    ONTOLOGY_EVIDENCE_ID_PATTERN,
  ]);
  if (
    normalizeEvidenceStatus(value.status) !== 'success' ||
    evidenceIds.length === 0
  ) {
    return null;
  }
  return { status: 'success', evidence_id: null, evidence_ids: evidenceIds };
};

// Only a persisted fact can be looked up; a persisted receipt without a valid
// ID is malformed, and unpersisted ones never carry an ID.
const runtimeIdentity = (value, eventStatus) => {
  const persisted = value.persistence_status === 'persisted';
  if (persisted && !idMatches(value.evidence_id, [RUNTIME_EVIDENCE_ID_PATTERN])) {
    return null;
  }
  return {
    status: receiptStatus({ declared: value.status, eventStatus }),
    evidence_id: persisted ? value.evidence_id : null,
    evidence_ids: [],
  };
};

// Same admission rules as the backend sanitizer: the raw kind must match and
// the persistence status must belong to the receipt class.
const contractReceipt = (value, eventStatus) => {
  if (!plainObject(value) || value.contract !== EVIDENCE_RECEIPT_CONTRACT) {
    return null;
  }
  const { evidence_class: evidenceClass, kind } = value;
  if (
    !PERSISTENCE_BY_CLASS.get(evidenceClass)?.has(value.persistence_status) ||
    typeof kind !== 'string' ||
    !KIND_PATTERN.test(kind)
  ) {
    return null;
  }
  const ontology = evidenceClass === 'ontology';
  const identity = ontology ?
    ontologyIdentity(value) :
    runtimeIdentity(value, eventStatus);
  if (!identity) {
    return null;
  }
  return {
    contract: EVIDENCE_RECEIPT_CONTRACT,
    evidence_class: evidenceClass,
    kind,
    kind_label: boundedText(value.kind_label, 24),
    tool_name: boundedText(value.tool_name, 120),
    status: identity.status,
    outcome_code: outcomeCode(value.outcome_code),
    persistence_status: value.persistence_status,
    evidence_id: identity.evidence_id,
    evidence_ids: identity.evidence_ids,
    subject: contractSubject(value.subject),
    grounding_status: enumValue(
      value.grounding_status,
      GROUNDING_STATUSES,
      ontology ? 'not_applicable' : 'unverified',
    ),
    grounding_warnings: warningList(value.grounding_warnings),
    derived_from: strictIdList(value.derived_from, [
      ONTOLOGY_EVIDENCE_ID_PATTERN,
      RUNTIME_EVIDENCE_ID_PATTERN,
    ]),
    source: ontology ? contractSource(value.source) : null,
  };
};

const contractReceipts = (projection, eventStatus) =>
  (Array.isArray(projection?.evidence_receipts) ?
    projection.evidence_receipts :
    []
  )
    .slice(0, MAX_RECEIPTS_PER_CALL)
    .map((value) => contractReceipt(value, eventStatus))
    .filter(Boolean);

const legacyOntologyReceipt = (event, projection) => {
  if (event.toolName !== CONTEXT_TOOL_NAME) {
    return null;
  }
  const context = parseOntologyContextOutput(projection || event.output);
  const meta = plainObject(context?.context_meta) ? context.context_meta : {};
  const evidenceIds = prefixedIdList(meta.source_evidence_ids, ['ont_ev_']);
  if (!context || evidenceIds.length === 0) {
    return null;
  }
  return {
    contract: EVIDENCE_RECEIPT_CONTRACT,
    evidence_class: 'ontology',
    kind: 'ontology_definition',
    kind_label: '本体依据',
    tool_name: CONTEXT_TOOL_NAME,
    status: 'success',
    outcome_code: null,
    persistence_status: 'static',
    evidence_id: null,
    evidence_ids: evidenceIds,
    subject: {
      ontology_id: textValue(context.ontology_id),
      resource: textValue(context.resource) || null,
      key: textValue(context.key),
    },
    grounding_status: 'not_applicable',
    grounding_warnings: [],
    derived_from: [],
    source: {
      source_path: textValue(meta.source_path),
      source_content_sha256: textValue(meta.content_hash),
      ontology_version: textValue(meta.ontology_version),
      ontology_epoch: textValue(meta.ontology_epoch),
      index_generation: textValue(meta.index_generation),
      title: textValue(context.key),
      snippet: textValue(context.content).slice(0, 280),
      section: textValue(context.section),
    },
  };
};

const legacyRuntimeReceipt = (event, projection, eventStatus) => {
  if (event.toolName !== BUSINESS_DATA_TOOL_NAME) {
    return null;
  }
  const runtime = parseRuntimeEvidenceOutput(projection || event.output);
  if (!runtime) {
    return null;
  }
  const { receipt, payload } = runtime;
  const evidenceId = textValue(receipt.evidence_id);
  return {
    contract: EVIDENCE_RECEIPT_CONTRACT,
    evidence_class: 'runtime',
    kind: PROVIDER_QUERY_KIND,
    kind_label: '业务查询',
    tool_name: BUSINESS_DATA_TOOL_NAME,
    status: receiptStatus({
      declared: receipt.status,
      eventStatus,
      payloadFailed: payload?.success === false,
    }),
    outcome_code: outcomeCode(payload?.error_code),
    persistence_status: textValue(receipt.persistence_status),
    evidence_id: evidenceId.startsWith('ev_') ? evidenceId : null,
    evidence_ids: [],
    subject: {
      ontology_id: textValue(event.input?.ontology_id),
      resource: 'object',
      key: textValue(event.input?.entity),
    },
    grounding_status: textValue(receipt.grounding_status) || 'unverified',
    grounding_warnings: (Array.isArray(receipt.grounding_warnings) ?
      receipt.grounding_warnings :
      []
    ).filter((warning) => typeof warning === 'string'),
    derived_from: prefixedIdList(receipt.derived_from, ['ont_ev_', 'ev_']),
    source: null,
  };
};

/**
 * Read the evidence receipts carried by one normalized tool event.
 *
 * Contract receipts in outputProjection.evidence_receipts win, except on the
 * deterministic path, whose projection is the handler's own result until the
 * server removes handler-written receipts there. Without contract receipts,
 * the compat reader converts OntologyContext/v2 source IDs and the
 * business_data_search runtime_evidence receipt into the same shape.
 */
export const readEvidenceReceipts = (event) => {
  if (!plainObject(event)) {
    return [];
  }
  const projection = plainObject(event.outputProjection) ?
    event.outputProjection :
    null;
  const eventStatus = normalizeEvidenceStatus(event.status);
  const declared =
    String(event.toolCallId || '') === DETERMINISTIC_TOOL_CALL_ID ?
      [] :
      contractReceipts(projection, eventStatus);
  if (declared.length) {
    return declared;
  }
  const nativeProjection =
    projection?.contract === TOOL_EVIDENCE_PROJECTION_CONTRACT ?
      null :
      projection;
  return [
    legacyOntologyReceipt(event, nativeProjection),
    legacyRuntimeReceipt(event, nativeProjection, eventStatus),
  ].filter(Boolean);
};
