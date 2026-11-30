// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
// Pure display rules for the evidence panel, kept out of JSX so node --test can
// cover labels and counts.
import {
  normalizeEvidenceStatus,
  PROVIDER_QUERY_KIND,
  worseEvidenceStatus,
} from './evidenceReceipts.js';

const MAX_PROVIDER_EVIDENCE_LINES = 16;
const PENDING_LABEL = '证据落库超时，未能确认';
const PERSIST_FAILED_LABEL = '证据未落库';
const PERSISTENCE_LABELS = new Map([
  ['pending', PENDING_LABEL],
  ['persist_failed', PERSIST_FAILED_LABEL],
]);
const UNUSABLE_STATUSES = new Set(['failed', 'cancelled']);
const STATUS_LABELS = new Map([
  ['failed', '失败'],
  ['cancelled', '已取消'],
  ['partial', '部分结果'],
]);
const RUNTIME_KIND_LABELS = new Map([
  [PROVIDER_QUERY_KIND, '业务查询'],
  ['script_execution', '脚本计算'],
  ['deterministic_execution', '确定性计算'],
  ['authoritative_result', '权威结果'],
]);
const QUERY_DETAIL_LABELS = Object.freeze({
  subject: '业务对象',
  provider: 'Provider',
  time: '读取时间',
});
const EXECUTION_DETAIL_LABELS = Object.freeze({
  subject: '业务操作',
  provider: '执行工具',
  time: '执行时间',
});

const plainObject = (value) =>
  value != null && typeof value === 'object' && !Array.isArray(value);

// Sessions recorded before kinds were projected only carried business queries.
const isQueryKind = (kind) => !kind || kind === PROVIDER_QUERY_KIND;

const runtimeGroundingLabel = (kind, groundingStatus) => {
  if (groundingStatus === 'grounded') {
    return isQueryKind(kind) ? 'Grounded' : '依据已定位';
  }
  return groundingStatus === 'not_applicable' ? '已记录' : '待核验';
};

export const runtimeHitUsable = (hit) =>
  !UNUSABLE_STATUSES.has(normalizeEvidenceStatus(hit?.status));

/** Type label for a runtime fact; the resolved record kind wins over the hit. */
export const runtimeKindLabel = (hit = {}, record = null) =>
  RUNTIME_KIND_LABELS.get(String(record?.kind || hit?.kind || '')) ||
  String(hit?.kind_label || '').trim() ||
  '运行事实';

/** Detail meta row labels: queries read business objects, executions run operations. */
export const runtimeDetailLabels = (kind) =>
  isQueryKind(kind) ? QUERY_DETAIL_LABELS : EXECUTION_DETAIL_LABELS;

/** Row label in the turn panel and inspector list; failure wins over grounding. */
export const evidenceStateLabel = (hit = {}, runtime = false) => {
  if (!runtime) {
    return hit.loaded ? '已查回' : '已命中';
  }
  const status = normalizeEvidenceStatus(hit.status);
  if (STATUS_LABELS.has(status)) {
    return STATUS_LABELS.get(status);
  }
  if (PERSISTENCE_LABELS.has(hit.persistence_status)) {
    return PERSISTENCE_LABELS.get(hit.persistence_status);
  }
  return runtimeGroundingLabel(hit.kind, hit.grounding_status);
};

const countValue = (value) => Number(value) || 0;

/**
 * Counts shared by the turn panel, the inspector and the "证据 N" button.
 *
 * The unpersisted tally covers receipts without a lookup ID: a failed step
 * still counts as a failure, the others only as a timed-out or failed write.
 */
export const evidenceCounts = (evidence) => {
  if (plainObject(evidence?.counts)) {
    return evidence.counts;
  }
  const ontology = Array.isArray(evidence?.ontology) ? evidence.ontology : [];
  const runtime = Array.isArray(evidence?.runtime) ? evidence.runtime : [];
  const unpersisted = plainObject(evidence?.unpersisted) ?
    evidence.unpersisted :
    {};
  const usableRuntime = runtime.filter(runtimeHitUsable);
  return {
    ontologyChunks: ontology.length,
    runtime: runtime.length,
    runtimeUsable: usableRuntime.length,
    runtimeFailed:
      runtime.length - usableRuntime.length + countValue(unpersisted.failed),
    runtimeGrounded: usableRuntime.filter(
      (hit) => hit.grounding_status === 'grounded',
    ).length,
    pending: countValue(unpersisted.pending),
    persistFailed: countValue(unpersisted.persistFailed),
    usable: ontology.length + usableRuntime.length,
  };
};

/** Footer text: the Grounded ratio only covers usable runtime facts. */
export const groundedFooterText = (evidence) => {
  const counts = evidenceCounts(evidence);
  const parts = [];
  if (counts.runtimeUsable > 0) {
    parts.push(`${counts.runtimeGrounded}/${counts.runtimeUsable} Grounded`);
  }
  if (counts.runtimeFailed > 0) {
    parts.push(`${counts.runtimeFailed} 条失败`);
  }
  if (counts.pending > 0) {
    parts.push(`${counts.pending} 条未确认`);
  }
  if (counts.persistFailed > 0) {
    parts.push(`${counts.persistFailed} 条未落库`);
  }
  return parts.join(' · ');
};

export const turnEvidenceStatusText = (evidence) => {
  const counts = evidenceCounts(evidence);
  if (counts.ontologyChunks && counts.runtimeUsable) {
    return '本体依据与运行证据已分层';
  }
  if (counts.ontologyChunks) {
    return '本体依据已查回';
  }
  if (!counts.runtimeUsable && counts.runtimeFailed) {
    return '运行步骤失败，未形成可用依据';
  }
  if (!counts.runtimeUsable && counts.pending) {
    return PENDING_LABEL;
  }
  if (!counts.runtimeUsable && counts.persistFailed) {
    return PERSIST_FAILED_LABEL;
  }
  return '运行证据已固化';
};

/** Detail status chip: a failed record or hit beats any grounding signal. */
export const evidenceRecordStatus = ({
  record = null,
  hit = {},
  isRuntime = false,
} = {}) => {
  const groundingStatus =
    record?.grounding_status || hit.grounding_status || '';
  const validityActive = record?.validity?.active;
  const tone =
    (validityActive === false && 'inactive') ||
    (groundingStatus === 'unverified' && 'warning') ||
    'active';
  if (!record) {
    return { label: '校验中', tone };
  }
  if (!isRuntime) {
    return { label: validityActive === false ? '已失效' : '当前有效', tone };
  }
  const status = worseEvidenceStatus(
    normalizeEvidenceStatus(record.status),
    normalizeEvidenceStatus(hit.status),
  );
  if (STATUS_LABELS.has(status)) {
    return {
      label: STATUS_LABELS.get(status),
      tone: status === 'partial' ? 'warning' : 'inactive',
    };
  }
  return {
    label: runtimeGroundingLabel(record.kind || hit.kind, groundingStatus),
    tone,
  };
};

/**
 * Plain-text "kind: ref" lines for provenance.provider_evidence of execution facts.
 *
 * Business query refs are raw provider strings that the model-visible receipt
 * leaves out as well, so query facts render none.
 */
export const providerEvidenceLines = (record) => {
  if (isQueryKind(record?.kind)) {
    return [];
  }
  return (Array.isArray(record?.provenance?.provider_evidence) ?
    record.provenance.provider_evidence :
    []
  )
    .filter(plainObject)
    .map((item) => {
      const ref = String(item.provider_evidence_ref ?? '').trim();
      const kind = String(item.kind ?? '').trim() || '执行凭据';
      return ref ? `${kind}: ${ref}`.slice(0, 240) : '';
    })
    .filter(Boolean)
    .slice(0, MAX_PROVIDER_EVIDENCE_LINES);
};
