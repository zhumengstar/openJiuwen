// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
// All ontology ids, queries and outputs below are synthetic test data.
import assert from 'node:assert/strict';
import test from 'node:test';

import { buildConversationViewModel } from './conversationModel.js';
import {
  LEGACY_AGENT_STREAM_EVENT,
  LEGACY_AGENT_STREAM_PROTOCOL,
} from './legacyAgentEvent.js';
import { buildMessagesFromEvents } from './messageBuilder.js';
import {
  buildTurnMarkdown,
  literalBlock,
  loadFullToolOutputs,
  turnHasExportableContent,
} from './turnMarkdown.js';

const OUTPUT_REF = '0123456789abcdef0123456789abcdef';
const EXPORTED_AT = new Date(2026, 9, 20, 15, 30, 0);
const ANSWER = '## 结论\n\n订单应在 48 小时内履约。';

const envelope = (type, seq, payload = {}) => ({
  event: LEGACY_AGENT_STREAM_EVENT,
  data: {
    protocol: LEGACY_AGENT_STREAM_PROTOCOL,
    type,
    run_id: 'run-demo',
    turn_id: 1,
    seq,
    ts: 1000 + seq * 100,
    payload,
  },
});

const replayedTurn = () => {
  const messages = buildMessagesFromEvents([
    envelope('turn.started', 1, { turn_id: 1 }),
    envelope('reasoning.delta', 2, { text: '先检索本体依据，再读取规则正文。' }),
    envelope('token.delta', 3, { text: '我先检索相关依据。' }),
    envelope('tool.started', 4, {
      name: 'ontology_evidence_search',
      tool_call_id: 'call-search',
      message: '检索本体依据 订单履约时限',
      input_preview: { ontology_id: 'demo-ontology', query: '订单履约时限', limit: 5 },
    }),
    envelope('tool.finished', 5, {
      name: 'ontology_evidence_search',
      tool_call_id: 'call-search',
      status: 'completed',
      output_preview: '{"success":true,"hits":[{"evidence_id":"ont_ev_demo","title":"履约时限规则"}]}',
      output_size: 80,
      elapsed_ms: 820,
    }),
    envelope('tool.started', 6, {
      name: 'ontology_context',
      tool_call_id: 'call-context',
      input_preview: { ontology_id: 'demo-ontology', resource: 'rule', key: 'fulfillment_deadline' },
    }),
    envelope('tool.finished', 7, {
      name: 'ontology_context',
      tool_call_id: 'call-context',
      status: 'completed',
      output_preview: 'rule_key: fulfillment_deadline\n\ncontent:\n# 履约时限\n订单应在',
      output_truncated: true,
      output_ref: OUTPUT_REF,
      output_size: 9000,
      elapsed_ms: 310,
    }),
    envelope('token.delta', 8, { text: ANSWER }),
    envelope('turn.finished', 9, { status: 'completed', content: ANSWER }),
  ]);
  const model = buildConversationViewModel(messages);
  return model.messages.find((message) => message.role === 'assistant');
};

const positions = (text, needles) => needles.map((needle) => {
  const index = text.indexOf(needle);
  assert.notEqual(index, -1, `missing: ${needle}`);
  return index;
});

test('a replayed turn exports its question, every process step in order and the answer once', () => {
  const turn = replayedTurn();
  const contextBlock = turn.blocks.find((block) => block.toolName === 'ontology_context');
  const markdown = buildTurnMarkdown({
    question: '订单多久内必须履约？',
    turn,
    fullOutputs: new Map([[contextBlock.key, 'rule_key: fulfillment_deadline\n\ncontent:\n# 履约时限\n订单应在 48 小时内履约。']]),
    exportedAt: EXPORTED_AT,
  });

  const order = positions(markdown, [
    '# 问答记录',
    '- 导出时间：2026-10-20 15:30:00',
    '- 状态：已完成',
    '## 问题',
    '订单多久内必须履约？',
    '## 过程',
    '### 1. 模型思考（已完成 · 0 ms）',
    '先检索本体依据，再读取规则正文。',
    '### 2. 说明',
    '我先检索相关依据。',
    '### 3. 工具调用：ontology_evidence_search（已完成 · 820 ms）',
    '"query": "订单履约时限"',
    '**输出 · 80 B**',
    '    {\n      "evidence_id": "ont_ev_demo",',
    '### 4. 工具调用：ontology_context（已完成 · 310 ms）',
    '"resource": "rule"',
    '**完整输出 · 8.8 KB**',
    '```text\nrule_key: fulfillment_deadline',
    '## 回答\n\n## 结论\n\n订单应在 48 小时内履约。\n',
  ]);
  assert.deepEqual(order, [...order].sort((left, right) => left - right));
  assert.equal(markdown.split('订单应在 48 小时内履约。').length - 1, 2, 'full output + answer, no duplicate answer');
  assert.match(
    markdown,
    /```text\nrule_key: fulfillment_deadline\n\ncontent:\n# 履约时限\n订单应在 48 小时内履约。\n```/,
    'tool output headings stay inside the fence',
  );
});

test('without the full output the truncated preview is exported and labelled like the chat', () => {
  const markdown = buildTurnMarkdown({ turn: replayedTurn() });

  assert.match(markdown, /\*\*输出预览 · 已截断 · 完整 8\.8 KB\*\*\n\n```text\nrule_key: fulfillment_deadline\n\ncontent:\n# 履约时限\n订单应在\n```/);
});

test('full tool outputs are fetched for truncated previews only, within the size budget', async () => {
  const turn = replayedTurn();
  const requested = [];
  const fullOutputs = await loadFullToolOutputs(turn, {
    sessionId: 'session-demo',
    fetchText: async (url) => {
      requested.push(url);
      return 'full text';
    },
  });

  assert.deepEqual(requested, [
    `/agentic/sessions/session-demo/runs/run-demo/tool-outputs/${OUTPUT_REF}`,
  ]);
  assert.deepEqual([...fullOutputs.values()], ['full text']);

  const skipped = await loadFullToolOutputs(turn, {
    sessionId: 'session-demo',
    fetchText: async () => 'never',
    limits: { maxBytesPerOutput: 1000, maxTotalBytes: 10_000, concurrency: 2 },
  });
  assert.equal(skipped.size, 0);

  const failed = await loadFullToolOutputs(turn, {
    sessionId: 'session-demo',
    fetchText: async () => {
      throw new Error('offline');
    },
  });
  assert.equal(failed.size, 0);
  assert.equal((await loadFullToolOutputs(turn, { sessionId: '' , fetchText: async () => 'x' })).size, 0);
});

test('sub-agent tasks, their tools and nested groups are exported and their truncated outputs fetched', async () => {
  const nestedTool = {
    key: 'nested-tool',
    kind: 'tool',
    toolName: 'ontology_context',
    status: 'finished',
    input: { key: 'demo_rule' },
    output: 'preview',
    outputTruncated: true,
    outputRef: OUTPUT_REF,
  };
  const turn = {
    runId: 'run-demo',
    status: 'finished',
    blocks: [
      {
        key: 'group-block',
        kind: 'subagent',
        group: {
          status: 'finished',
          durationMs: 4200,
          children: [{
            task: '整理履约规则\n只看公开规则',
            status: 'finished',
            durationMs: 3000,
            items: [
              { key: 'reason', kind: 'reasoning', text: '先读规则' },
              nestedTool,
              { key: 'out', kind: 'content', text: '子任务结论：48 小时' },
              {
                subtype: 'group',
                status: 'finished',
                children: [{
                  task: '复核', status: 'error', items: [], events: [], groups: []
                }],
              },
            ],
          }],
        },
      },
      { key: 'answer', kind: 'content', text: '最终回答' },
    ],
  };
  const markdown = buildTurnMarkdown({ turn });

  const order = positions(markdown, [
    '### 1. 多智能体协作 · 1 个子任务（已完成 · 4.20 s）',
    '#### 子任务 1：整理履约规则（已完成 · 3.00 s）',
    '```text\n整理履约规则\n只看公开规则\n```',
    '##### 思考',
    '##### 工具调用：ontology_context（已完成）',
    '"key": "demo_rule"',
    '**输出预览 · 已截断**',
    '##### 输出',
    '```text\n子任务结论：48 小时\n```',
    '##### 多智能体协作 · 1 个子任务（已完成）',
    '###### 子任务 1：复核（出错）',
    '## 回答\n\n最终回答',
  ]);
  assert.deepEqual(order, [...order].sort((left, right) => left - right));
  const fullOutputs = await loadFullToolOutputs(turn, {
    sessionId: 'session-demo',
    fetchText: async () => 'nested full',
  });
  assert.equal(fullOutputs.get('nested-tool'), 'nested full');
});

test('business data, web search, solver and artifacts use the chat labels', () => {
  const turn = {
    status: 'finished',
    blocks: [
      {
        key: 'bd',
        kind: 'business_data',
        status: 'finished',
        durationMs: 1500,
        input: { action: 'lookup_values', query: '订单状态' },
        progress: [{ text: '解析查询' }, { text: '返回 3 个值' }],
        output: '{"success":true,"values":["待发货","已发货","已签收"]}',
      },
      {
        key: 'web',
        kind: 'web_search',
        status: 'finished',
        query: '公开资料',
        output: '{"results":[]}',
        sources: [{
          title: '示例 [文档]',
          url: 'https://example.com/a',
          domain: 'example.com',
          snippet: '第一行\n第二行',
        }],
      },
      {
        key: 'solve',
        kind: 'solver',
        status: 'finished',
        solverResult: {
          feasibility: 'feasible',
          optimality: 'proven_optimal',
          proof_kind: 'verifier_exhaustive_check',
          knowledge_revision_id: 'rev-demo',
        },
      },
      { key: 'answer', kind: 'content', text: '回答正文' },
      {
        key: 'files',
        kind: 'artifacts',
        artifacts: [{ name: 'result.csv', mediaType: 'text/csv', size: 2048 }],
      },
    ],
  };
  const markdown = buildTurnMarkdown({ turn });

  positions(markdown, [
    '### 1. 字段值域：订单状态（已完成 · 1.50 s）',
    '**进度**\n\n1. 解析查询\n2. 返回 3 个值',
    '"action": "lookup_values"',
    '"values": [\n    "待发货",',
    '### 2. 联网搜索：公开资料（已完成）',
    '1. [示例 \\[文档\\]](https://example.com/a) — example.com\n   > 第一行 第二行',
    '### 3. 求解任务（已完成）',
    '- 结论：独立校验通过 · 权威结果',
    '- 可行性：可行',
    '- 最优性：已证明最优',
    '- 证明方式：全候选独立校验',
    '- 知识版本：`rev-demo`',
    '## 回答\n\n回答正文',
    '## 执行制品（1）\n\n- result.csv（text/csv · 2.0 KB）',
  ]);
  assert.doesNotMatch(markdown, /"results": \[\]/, 'web sources replace the raw search output');
});

test('errors are reported once and lossy JSON is kept verbatim', () => {
  const turn = {
    status: 'error',
    errorPresentation: { message: '工具连续失败，已停止。' },
    blocks: [
      {
        key: 'a', kind: 'tool', toolName: 'demo_tool', status: 'error', output: 'Error: boom', error: 'Error: boom'
      },
      {
        key: 'b', kind: 'tool', toolName: 'demo_tool', status: 'error', output: '', error: '超时'
      },
      {
        key: 'c', kind: 'tool', toolName: 'demo_tool', status: 'finished', output: '{"id":12345678901234567890}'
      },
      { key: 'status', kind: 'status', text: 'raw error' },
    ],
  };
  const markdown = buildTurnMarkdown({ turn });

  assert.equal(markdown.split('Error: boom').length - 1, 1);
  assert.match(markdown, /\*\*错误\*\*\n\n```text\n超时\n```/);
  assert.match(markdown, /```json\n\{"id":12345678901234567890\}\n```/);
  assert.match(markdown, /- 状态：出错\n- 运行说明：工具连续失败，已停止。/);
  assert.doesNotMatch(markdown, /## 回答/);
  assert.equal(turnHasExportableContent(turn), true);
});

test('awaiting turns list the interaction without repeating the prompt', () => {
  const turn = {
    status: 'awaiting',
    blocks: [
      { key: 'prompt', kind: 'content', text: '请选择发货方式' },
      {
        key: 'lifecycle',
        kind: 'awaiting',
        text: '请选择发货方式',
        interaction: { prompt: '请选择发货方式', options: [{ label: '快递' }, { label: '自提' }] },
      },
    ],
  };
  const markdown = buildTurnMarkdown({ turn });

  assert.match(markdown, /## 回答\n\n请选择发货方式\n\n## 等待用户输入\n\n- 快递\n- 自提\n$/);
  assert.equal(markdown.split('请选择发货方式').length - 1, 1);
});

test('turns with nothing but a lifecycle block are not exportable', () => {
  assert.equal(turnHasExportableContent({ blocks: [{ kind: 'status', text: '' }] }), false);
  assert.equal(turnHasExportableContent(null), false);
});

test('literal blocks outgrow any backtick run inside', () => {
  assert.deepEqual(literalBlock('a ```` b'), ['`````text', 'a ```` b', '`````']);
  assert.deepEqual(literalBlock('{}', 'json'), ['```json', '{}', '```']);
});

// Headings outside any fence, and whether a fence is left open at the end.
const outline = (markdown) => {
  let open = '';
  const headings = [];
  markdown.split('\n').forEach((line) => {
    const marker = line.match(/^ {0,3}(?<fence>`{3,}|~{3,})/)?.groups.fence;
    if (open) {
      const rest = marker ? line.slice(line.indexOf(marker) + marker.length) : '';
      if (marker && marker[0] === open[0] && marker.length >= open.length && !rest.trim()) {
        open = '';
      }
      return;
    }
    if (marker) {
      open = marker;
    } else if (/^#{1,6} /.test(line)) {
      headings.push(line);
    }
  });
  return { headings, open: Boolean(open) };
};

test('unclosed fences and raw HTML in reasoning or narration cannot swallow later sections', () => {
  const answer = '<style> 放在 head 里。\n\n行内 `<div>` 与 <https://example.com> 保持原样。';
  const messages = buildMessagesFromEvents([
    envelope('turn.started', 1, { turn_id: 1 }),
    envelope('reasoning.delta', 2, { text: '写个脚本：\n\n```python\nfor row in rows:\n    total += row' }),
    envelope('token.delta', 3, { text: '先按如下参数查询：\n\n~~~~json\n{"query": 1}' }),
    envelope('tool.started', 4, {
      name: 'business_data_search',
      tool_call_id: 'call-data',
      input_preview: { query: '订单数量' },
    }),
    envelope('tool.finished', 5, {
      name: 'business_data_search',
      tool_call_id: 'call-data',
      status: 'completed',
      output_preview: '{"success":true}',
    }),
    envelope('token.delta', 6, { text: answer }),
    envelope('turn.finished', 7, { status: 'completed', content: answer }),
  ]);
  const [turn] = buildConversationViewModel(messages).messages;
  const markdown = buildTurnMarkdown({ turn });
  const { headings, open } = outline(markdown);

  assert.equal(open, false);
  assert.deepEqual(headings.map((line) => line.replace(/（.*）$/, '')), [
    '# 问答记录',
    '## 过程',
    '### 1. 模型思考',
    '### 2. 说明',
    '### 3. 业务数据：订单数量',
    '## 回答',
  ]);
  assert.match(markdown, /```python\nfor row in rows:\n {4}total \+= row\n```/);
  assert.match(markdown, /~~~~json\n\{"query": 1\}\n~~~~/);
  assert.match(markdown, /^\\<style> 放在 head 里。$/m);
  assert.match(markdown, /行内 `<div>` 与 <https:\/\/example\.com> 保持原样。/);
});

test('literal content keeps its indentation and inner blank lines', () => {
  const output = '   名称  数量\n0    A   1\n\n\n\n1    B   2';
  const answer = '```python\na = 1\n\n\n\nb = 2\n```';
  const markdown = buildTurnMarkdown({
    turn: {
      blocks: [
        {
          key: 'script', kind: 'tool', toolName: 'execute_script', status: 'finished', output
        },
        { key: 'answer', kind: 'content', text: answer },
      ],
    },
  });

  assert.ok(markdown.includes(`\`\`\`text\n${output}\n\`\`\``));
  assert.ok(markdown.includes(`## 回答\n\n${answer}\n`));
});

test('outputs with very many backtick runs are fenced without overflowing the stack', () => {
  const [open, , close] = literalBlock('`a'.repeat(200_000));
  assert.equal(open, '```text');
  assert.equal(close, '```');
});

test('only outputs the export prints are fetched in full', async () => {
  const truncated = { outputTruncated: true, outputRef: OUTPUT_REF, status: 'finished', output: 'preview' };
  const turn = {
    runId: 'run-demo',
    blocks: [
      { ...truncated, key: 'web', kind: 'web_search', sources: [{ title: '来源', url: 'https://example.com' }] },
      { ...truncated, key: 'solve', kind: 'solver', solverResult: { feasibility: 'feasible' } },
      { ...truncated, key: 'tool', kind: 'tool', toolName: 'ontology_context' },
    ],
  };
  const fetched = [];
  await loadFullToolOutputs(turn, {
    sessionId: 'session-demo',
    fetchText: async (url) => {
      fetched.push(url);
      return 'full';
    },
  });

  assert.equal(fetched.length, 1);
});

test('untrusted single-line text is written inert, errors stay literal', () => {
  const markdown = buildTurnMarkdown({
    turn: {
      blocks: [
        {
          key: 'web',
          kind: 'web_search',
          status: 'finished',
          query: '样式 *教程*',
          sources: [{
            title: 'CSS 入门：<style> 元素 *重点*',
            url: 'https://example.com/a (b)',
            domain: 'example.com',
            snippet: '<img src="https://example.com/t.png"> &amp; 说明',
          }],
        },
        {
          key: 'broken',
          kind: 'tool',
          toolName: 'execute_script',
          status: 'error',
          error: 'File "demo.py", line 1, in <module>',
        },
        { key: 'files', kind: 'artifacts', artifacts: [{ name: '<b>x</b>.csv', size: 10 }] },
      ],
    },
  });

  positions(markdown, [
    '### 1. 联网搜索：样式 \\*教程\\*（已完成）',
    '1. [CSS 入门：\\<style> 元素 \\*重点\\*](https://example.com/a%20%28b%29) — example.com',
    '   > \\<img src="https://example.com/t.png"> \\&amp; 说明',
    '**错误**\n\n```text\nFile "demo.py", line 1, in <module>\n```',
    '- \\<b>x\\</b>.csv（10 B）',
  ]);
});

test('turn content does not repeat narration as an answer', () => {
  const markdown = buildTurnMarkdown({
    turn: {
      content: '我先检索相关依据。',
      blocks: [
        { key: 'narration', kind: 'content', text: '我先检索相关依据。' },
        {
          key: 'tool', kind: 'tool', toolName: 'demo_tool', status: 'finished', output: 'ok'
        },
      ],
    },
  });

  assert.equal(markdown.split('我先检索相关依据。').length - 1, 1);
  assert.doesNotMatch(markdown, /## 回答/);
});
