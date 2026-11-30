// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import {
  businessDataLabel,
  formatDurationMs,
  solverProofKindLabel,
  solverSemanticLabel,
  statusLabel,
} from './chatPresentation.js';
import { formatExportDateTime } from './markdownExport.js';
import {
  formatOutputBytes,
  resolveToolOutputUrl,
  scriptExecutionDisplay,
  scriptReferenceToolLabel,
} from './toolOutput.js';

const TOOL_KINDS = new Set(['tool', 'business_data', 'web_search', 'solver']);
const LIFECYCLE_KINDS = new Set(['status', 'awaiting']);
const STEP_HEADING_LEVEL = 3;
const MAX_TITLE_LENGTH = 60;
const FULL_OUTPUT_LIMITS = {
  maxBytesPerOutput: 2 * 1024 * 1024,
  maxTotalBytes: 16 * 1024 * 1024,
  concurrency: 4,
};
const SOLVER_EVIDENCE_FIELDS = [
  ['knowledge_revision_id', '知识版本'],
  ['fact_snapshot_digest', '事实快照'],
  ['result_artifact_ref', '结果制品'],
  ['verification_evidence_ref', '验证证据'],
  ['candidate_results_artifact_ref', '候选明细'],
  ['candidate_results_artifact_digest', '候选摘要'],
];
const FENCE_OPEN = /^ {0,3}(?<marker>`{3,}|~{3,})/;
const INDENTED_CODE = /^(?: {4}|\t)/;
// `<` that would start raw HTML, but not an autolink such as <https://…>.
const RAW_HTML_START = /<(?=[A-Za-z/!?])(?![A-Za-z][\w+.-]{1,31}:[^\s<>]*>)(?![^\s<>@]+@[^\s<>]+>)/g;

const normalizeLineBreaks = (text) =>
  String(text ?? '').replace(/\r\n?/g, '\n').trim();

// Literal content keeps its indentation and inner blank lines; only the blank
// lines around it are dropped.
const trimBlankEdges = (text) =>
  String(text ?? '')
    .replace(/\r\n?/g, '\n')
    .replace(/^(?:[ \t]*\n)+/, '')
    .replace(/\s+$/, '');

// Tool output, sub-agent text, errors and the question are plain text in the
// chat. A fence longer than any backtick run inside keeps them literal, so
// their own ``` or # cannot swallow or restructure the rest of the document.
export const literalBlock = (text, language = 'text') => {
  const value = trimBlankEdges(text);
  let longestRun = 0;
  for (const match of value.matchAll(/`+/g)) {
    longestRun = Math.max(longestRun, match[0].length);
  }
  const fence = '`'.repeat(Math.max(3, longestRun + 1));
  return [`${fence}${language}`, value, fence];
};

// Single-line text from tools, the model or the web written into headings and
// lists. The chat shows it as plain text, so Markdown and HTML in it are inert.
const escapeInline = (text) =>
  normalizeLineBreaks(text)
    .replace(/\s*\n\s*/g, ' ')
    .replace(/[\\`*[\]]/g, '\\$&')
    .replace(RAW_HTML_START, '\\<')
    .replace(/&(?=#?\w+;)/g, '\\&');

const escapeRawHtml = (line) =>
  line
    .split(/(?<code>`+[^`]*?`+)/)
    .map((part, index) => (index % 2 ? part : part.replace(RAW_HTML_START, '\\<')))
    .join('');

// The chat renders each reasoning and content block as its own Markdown
// document, with raw HTML shown as text. In one exported file an unclosed
// fence or an HTML block in one segment would swallow everything after it, so
// every segment is closed off and its raw HTML neutralised.
const isolateMarkdown = (text) => {
  let fence = null;
  const lines = trimBlankEdges(text).split('\n').map((line) => {
    if (fence) {
      if (fence.close.test(line)) {
        fence = null;
      }
      return line;
    }
    const marker = line.match(FENCE_OPEN)?.groups.marker;
    const isFence = marker && !(marker[0] === '`' && line.slice(line.indexOf(marker) + marker.length).includes('`'));
    if (isFence) {
      fence = {
        marker,
        close: new RegExp(`^ {0,3}${marker[0]}{${marker.length},}\\s*$`),
      };
      return line;
    }
    return INDENTED_CODE.test(line) ? line : escapeRawHtml(line);
  });
  if (fence) {
    lines.push(fence.marker);
  }
  return lines.join('\n');
};

const heading = (level, text) =>
  level <= 6 ? `${'#'.repeat(level)} ${text}` : `**${text}**`;

const withStatus = (title, status, durationMs) => {
  const label = statusLabel(status);
  const duration = formatDurationMs(durationMs);
  if (!label) {
    return title;
  }
  return `${title}（${label}${duration ? ` · ${duration}` : ''}）`;
};

// Sub-agent tasks list their events and nested groups as one ordered stream.
const taskItems = (task) =>
  task.items?.length ? task.items : [...(task.events || []), ...(task.groups || [])];

const shortTitle = (text) => {
  const line = normalizeLineBreaks(text).split('\n').find((item) => item.trim()) || '';
  const chars = Array.from(line.trim());
  return chars.length > MAX_TITLE_LENGTH ?
    `${chars.slice(0, MAX_TITLE_LENGTH).join('')}…` :
    line.trim();
};

const inputJson = (input) => {
  if (input == null || input === '') {
    return '';
  }
  if (typeof input === 'string') {
    return input;
  }
  if (typeof input === 'object' && Object.keys(input).length === 0) {
    return '';
  }
  try {
    return JSON.stringify(input, null, 2);
  } catch {
    return String(input);
  }
};

// Compact JSON is re-indented for reading, but only when re-serialising gives
// back the exact original: large integers or duplicate keys stay untouched.
const readableOutput = (text) => {
  const value = trimBlankEdges(text);
  const compact = value.trim();
  if (!/^[[{]/.test(compact)) {
    return { language: 'text', text: value };
  }
  try {
    const parsed = JSON.parse(compact);
    if (JSON.stringify(parsed) === compact) {
      return { language: 'json', text: JSON.stringify(parsed, null, 2) };
    }
    return { language: 'json', text: value };
  } catch {
    return { language: 'text', text: value };
  }
};

// Web results are listed as sources and a solver verdict replaces its raw
// output, exactly as in the chat; only outputs that are printed are fetched.
const printsOutput = (block) => {
  if (block.kind === 'web_search') {
    return !block.sources?.length;
  }
  if (block.kind === 'solver') {
    return !block.solverResult && !block.solverRejection;
  }
  return true;
};

const progressLines = (progress) => {
  const texts = (Array.isArray(progress) ? progress : [])
    .map((item) => escapeInline(item?.text))
    .filter(Boolean);
  if (!texts.length) {
    return [];
  }
  return ['**进度**', '', ...texts.map((text, index) => `${index + 1}. ${text}`), ''];
};

const inputLines = (input) => {
  const text = inputJson(input);
  return text ? ['**输入**', '', ...literalBlock(text, 'json'), ''] : [];
};

const outputLines = (block, fullOutputs) => {
  const full = fullOutputs.get(block.key);
  const size = formatOutputBytes(block.outputSize);
  let label = `输出${size ? ` · ${size}` : ''}`;
  let text = block.output;
  if (typeof full === 'string') {
    label = `完整输出${size ? ` · ${size}` : ''}`;
    text = full;
  } else if (block.outputTruncated) {
    label = `输出预览 · 已截断${size ? ` · 完整 ${size}` : ''}`;
  }
  if (!trimBlankEdges(text)) {
    return [];
  }
  const readable = readableOutput(text);
  const lines = [`**${label}**`, ''];
  const execution = scriptExecutionDisplay(block.toolName, text);
  if (execution) {
    lines.push(`- 执行结论：${escapeInline(execution.label)}`, '');
  }
  return [...lines, ...literalBlock(readable.text, readable.language), ''];
};

// Failed tools often repeat their error as the output; report it only once.
const errorLines = (block, fullOutputs) => {
  const error = normalizeLineBreaks(block.error);
  if (!error) {
    return [];
  }
  const output = String(fullOutputs.get(block.key) ?? block.output ?? '');
  return output.includes(error) ? [] : ['**错误**', '', ...literalBlock(error), ''];
};

const percentEncode = (char) => `%${char.charCodeAt(0).toString(16).toUpperCase()}`;

const webSourceLines = (sources) => {
  const lines = ['**来源**', ''];
  sources.forEach((source, index) => {
    const title = escapeInline(source.title || source.domain || source.url || '未命名来源');
    const link = source.url ? `[${title}](${String(source.url).replace(/[\s()<>]/g, percentEncode)})` : title;
    const domain = escapeInline(source.domain);
    lines.push(`${index + 1}. ${link}${domain ? ` — ${domain}` : ''}`);
    const snippet = escapeInline(source.snippet);
    if (snippet) {
      lines.push(`   > ${snippet}`);
    }
  });
  return [...lines, ''];
};

const solverResultLines = (result) => {
  const lines = [
    '- 结论：独立校验通过 · 权威结果',
    `- 可行性：${escapeInline(solverSemanticLabel(result.feasibility))}`,
    `- 最优性：${escapeInline(solverSemanticLabel(result.optimality))}`,
    `- 证明方式：${escapeInline(solverProofKindLabel(result.proof_kind))}`,
  ];
  SOLVER_EVIDENCE_FIELDS.forEach(([field, label]) => {
    if (result[field]) {
      lines.push(`- ${label}：\`${String(result[field]).replace(/[`\n]/g, '')}\``);
    }
  });
  return [...lines, ''];
};

function solverBodyLines(block, fullOutputs) {
  const lines = [];
  if (block.solverResult) {
    lines.push(...solverResultLines(block.solverResult));
  }
  if (block.solverRejection) {
    lines.push(`> ${escapeInline(block.solverRejection.message || '求解结果未通过独立校验，未发布为业务结论。')}`, '');
  }
  if (printsOutput(block)) {
    lines.push(...outputLines(block, fullOutputs));
  }
  // Like the chat: protocol phases are not shown, the input only on failure.
  if (block.status === 'error') {
    lines.push(...inputLines(block.input));
  }
  return lines;
}

function toolBodyLines(block, fullOutputs) {
  if (block.kind === 'solver') {
    return solverBodyLines(block, fullOutputs);
  }
  const lines = [...progressLines(block.progress), ...inputLines(block.input)];
  lines.push(...(printsOutput(block) ? outputLines(block, fullOutputs) : webSourceLines(block.sources)));
  return lines;
}

const toolTitle = (block) => {
  if (block.kind === 'business_data') {
    return escapeInline(businessDataLabel(block.input));
  }
  if (block.kind === 'web_search') {
    const query = escapeInline(block.query || block.input?.query);
    return query ? `联网搜索：${query}` : '联网搜索';
  }
  if (block.kind === 'solver') {
    return '求解任务';
  }
  return `工具调用：${escapeInline(scriptReferenceToolLabel(block.toolName))}`;
};

const toolLines = (block, level, title, fullOutputs) => [
  heading(level, withStatus(title, block.status, block.durationMs)),
  '',
  ...toolBodyLines(block, fullOutputs),
  ...errorLines(block, fullOutputs),
];

function subagentItemLines(item, level, fullOutputs) {
  if (item.subtype === 'group') {
    return subagentGroupLines(item, level, fullOutputs);
  }
  if (TOOL_KINDS.has(item.kind)) {
    return toolLines(item, level, toolTitle(item), fullOutputs);
  }
  const text = trimBlankEdges(item.text);
  if (!text && !item.error) {
    return [];
  }
  let label = '步骤';
  if (item.kind === 'reasoning') {
    label = '思考';
  } else if (item.kind === 'content') {
    label = '输出';
  }
  return [
    heading(level, escapeInline(item.toolName) || label),
    '',
    ...(text ? [...literalBlock(text), ''] : []),
    ...errorLines(item, fullOutputs),
  ];
}

function subagentTaskLines(task, index, level, fullOutputs) {
  const title = shortTitle(task.task) || task.subagentId || '子任务';
  const lines = [
    heading(level, withStatus(`子任务 ${index + 1}：${escapeInline(title)}`, task.status, task.durationMs)),
    '',
  ];
  const description = trimBlankEdges(task.task);
  if (description && description !== title) {
    lines.push('**任务**', '', ...literalBlock(description), '');
  }
  taskItems(task).forEach((item) => {
    lines.push(...subagentItemLines(item, level + 1, fullOutputs));
  });
  return lines;
}

function subagentGroupLines(group, level, fullOutputs, prefix = '') {
  const children = Array.isArray(group.children) ? group.children : [];
  const lines = [
    heading(level, withStatus(`${prefix}多智能体协作 · ${children.length} 个子任务`, group.status, group.durationMs)),
    '',
  ];
  children.forEach((child, index) => {
    lines.push(...subagentTaskLines(child, index, level + 1, fullOutputs));
  });
  return lines;
}

function stepLines(block, prefix, context) {
  const { fullOutputs, stoppedReasoningKey } = context;
  const level = STEP_HEADING_LEVEL;
  if (TOOL_KINDS.has(block.kind)) {
    return toolLines(block, level, `${prefix}${toolTitle(block)}`, fullOutputs);
  }
  if (block.kind === 'reasoning') {
    const stopped = block.key === stoppedReasoningKey ? ' · 已被自动停止' : '';
    const title = `${prefix}${escapeInline(block.summary) || '模型思考'}${stopped}`;
    const text = trimBlankEdges(block.text);
    return [
      heading(level, withStatus(title, block.status, block.durationMs)),
      '',
      ...(text ? [isolateMarkdown(text), ''] : []),
    ];
  }
  if (block.kind === 'content') {
    return [heading(level, `${prefix}说明`), '', isolateMarkdown(block.text), ''];
  }
  if (block.kind === 'subagent' && block.group) {
    return subagentGroupLines(block.group, level, fullOutputs, prefix);
  }
  const text = trimBlankEdges(block.text);
  if (!text) {
    return [];
  }
  return [heading(level, `${prefix}${block.kind === 'subagent' ? '子任务' : '步骤'}`), '', ...literalBlock(text), ''];
}

const isProcessBlock = (block) =>
  !LIFECYCLE_KINDS.has(block.kind) &&
  block.kind !== 'artifacts' &&
  !(block.kind === 'content' && !normalizeLineBreaks(block.text));

// The answer is the run of content after the last process step; content
// earlier in the turn is narration between steps and stays in the timeline.
function splitTimeline(blocks) {
  const timeline = blocks.filter(isProcessBlock);
  let answerStart = timeline.length;
  while (answerStart > 0 && timeline[answerStart - 1].kind === 'content') {
    answerStart -= 1;
  }
  return {
    process: timeline.slice(0, answerStart),
    answer: timeline.slice(answerStart),
    artifacts: blocks.filter((block) => block.kind === 'artifacts'),
    lifecycle: blocks.find((block) => LIFECYCLE_KINDS.has(block.kind)) || null,
  };
}

function headerLines(turn, lifecycle, exportedAt) {
  const lines = [];
  const startedText = formatExportDateTime(turn.startedAt);
  const exportedText = formatExportDateTime(exportedAt);
  const isIncomplete = turn.incomplete || turn.errorCode === 'MODEL_OUTPUT_TRUNCATED';
  const duration = formatDurationMs(turn.durationMs);
  if (startedText) {
    lines.push(`- 对话时间：${startedText}`);
  }
  if (exportedText) {
    lines.push(`- 导出时间：${exportedText}`);
  }
  if (turn.status) {
    lines.push(`- 状态：${isIncomplete ? '回答未完成' : escapeInline(statusLabel(turn.status))}`);
  }
  if (duration) {
    lines.push(`- 总耗时：${duration}`);
  }
  let note = '';
  if (turn.status === 'error' || turn.status === 'cancelled') {
    note = turn.errorPresentation?.message || lifecycle?.text || turn.error || '';
  } else if (isIncomplete) {
    note = turn.incompleteMessage || '';
  }
  if (escapeInline(note)) {
    lines.push(`- 运行说明：${escapeInline(note)}`);
  }
  return lines.length ? [...lines, ''] : [];
}

function awaitingLines(turn, lifecycle, answerText) {
  if (turn.status !== 'awaiting' || !lifecycle) {
    return [];
  }
  const interaction = lifecycle.interaction || turn.interaction || {};
  const prompt = normalizeLineBreaks(interaction.prompt || lifecycle.text);
  const options = interaction.options?.length ? interaction.options : turn.options || [];
  const lines = ['## 等待用户输入', ''];
  if (prompt && prompt !== answerText) {
    lines.push(isolateMarkdown(prompt), '');
  }
  options.forEach((option) => {
    const label = escapeInline(typeof option === 'string' ? option : option?.label || option?.text || option?.value);
    if (label) {
      lines.push(`- ${label}`);
    }
  });
  return lines.length > 2 ? [...lines, ''] : [];
}

function artifactLines(artifactBlocks) {
  const artifacts = artifactBlocks.flatMap((block) => block.artifacts || []);
  if (!artifacts.length) {
    return [];
  }
  const lines = [`## 执行制品（${artifacts.length}）`, ''];
  artifacts.forEach((artifact) => {
    const meta = [escapeInline(artifact.mediaType), formatOutputBytes(artifact.size)].filter(Boolean).join(' · ');
    lines.push(`- ${escapeInline(artifact.name)}${meta ? `（${meta}）` : ''}`);
  });
  return [...lines, ''];
}

// Joins sections with single blank lines without touching the content inside
// them, so tool output and answer code keep their own spacing.
const joinLines = (lines) =>
  `${lines.filter((line, index) => line !== '' || lines[index - 1] !== '').join('\n').trimEnd()}\n`;

export function turnHasExportableContent(turn) {
  return (Array.isArray(turn?.blocks) ? turn.blocks : []).some(isProcessBlock) ||
    Boolean(normalizeLineBreaks(turn?.content));
}

export function buildTurnMarkdown({
  question = '',
  turn = {},
  fullOutputs = new Map(),
  exportedAt = null,
} = {}) {
  const blocks = Array.isArray(turn.blocks) ? turn.blocks : [];
  const { process, answer, artifacts, lifecycle } = splitTimeline(blocks);
  // turn.content repeats the content blocks, so it only stands in for a turn
  // that has no blocks at all (history without events).
  const fallbackAnswer = process.length ? '' : normalizeLineBreaks(turn.content);
  const answerText = answer.map((block) => normalizeLineBreaks(block.text)).join('\n\n') || fallbackAnswer;
  const reasoningKeys = blocks.filter((block) => block.kind === 'reasoning').map((block) => block.key);
  const context = {
    fullOutputs,
    stoppedReasoningKey: turn.incomplete ? reasoningKeys.at(-1) : '',
  };
  const lines = ['# 问答记录', '', ...headerLines(turn, lifecycle, exportedAt)];
  const questionText = trimBlankEdges(question);
  if (questionText) {
    lines.push('## 问题', '', ...literalBlock(questionText), '');
  }
  const steps = [];
  process.forEach((block) => {
    const rendered = stepLines(block, `${steps.length + 1}. `, context);
    if (rendered.length) {
      steps.push(rendered);
    }
  });
  if (steps.length) {
    lines.push('## 过程', '', ...steps.flat());
  }
  if (answerText) {
    const answerMarkdown = answer.length ?
      answer.map((block) => isolateMarkdown(block.text)).join('\n\n') :
      isolateMarkdown(fallbackAnswer);
    lines.push('## 回答', '', answerMarkdown, '');
  }
  lines.push(...awaitingLines(turn, lifecycle, answerText), ...artifactLines(artifacts));
  return joinLines(lines);
}

const collectTruncatedOutputs = (items, found = []) => {
  items.forEach((item) => {
    if (item?.subtype === 'group' || item?.group) {
      const group = item.group || item;
      (group.children || []).forEach((task) => {
        collectTruncatedOutputs(taskItems(task), found);
      });
      return;
    }
    if (TOOL_KINDS.has(item?.kind) && item.outputTruncated && item.outputRef && printsOutput(item)) {
      found.push(item);
    }
  });
  return found;
};

// Previews stop at 4096 characters; the stored full output is fetched for the
// export, within a size budget, and any failure simply keeps the preview.
export async function loadFullToolOutputs(turn, { sessionId, fetchText, limits = FULL_OUTPUT_LIMITS } = {}) {
  const fullOutputs = new Map();
  if (typeof fetchText !== 'function') {
    return fullOutputs;
  }
  let budget = limits.maxTotalBytes;
  const queue = collectTruncatedOutputs(Array.isArray(turn?.blocks) ? turn.blocks : [])
    .map((block) => ({
      block,
      url: resolveToolOutputUrl(block.outputRef, sessionId, turn.runId),
      size: Number(block.outputSize) || 0,
    }))
    .filter(({ url, size }) => {
      if (!url || size > limits.maxBytesPerOutput || size > budget) {
        return false;
      }
      budget -= size;
      return true;
    });
  const worker = async () => {
    while (queue.length) {
      const { block, url } = queue.shift();
      try {
        const text = await fetchText(url);
        if (typeof text === 'string') {
          fullOutputs.set(block.key, text);
        }
      } catch {
        // The preview already in the turn is exported instead.
      }
    }
  };
  await Promise.all(Array.from({ length: Math.max(1, limits.concurrency) }, worker));
  return fullOutputs;
}
