import http from 'node:http';

/** Deterministic OpenAI-compatible fixture; no credentials or Internet requests. */
export function startModel(port = 0) {
  const requests = [];
  const server = http.createServer(async (req, res) => {
    if (req.url === '/health') { res.end('ready'); return; }
    if (req.method === 'GET' && req.url === '/requests') {
      res.setHeader('Content-Type','application/json');
      res.end(JSON.stringify(requests)); return;
    }
    let input = '';
    for await (const chunk of req) input += chunk;
    let request;
    try { request = JSON.parse(input); } catch { res.writeHead(400).end(); return; }
    requests.push(request);
    const messages = request.messages ?? [];
    const lastUser = messages.findLastIndex(message => message.role === 'user');
    const prompt = JSON.stringify(messages[lastUser]?.content ?? '');
    const outputs = messages.slice(lastUser + 1).filter(message => message.role === 'tool');
    const tools = request.tools?.map(tool => tool.function.name) ?? [];
    let content = 'LOCAL_STREAM_OK';
    let call;
    const memberWrite = prompt.includes('fixture:member-write');
    const write = prompt.includes('fixture:write') || memberWrite;
    if (prompt.includes('fixture:search') && tools.includes('web_free_search')) {
      const kind=['empty','network','limited','jina','bing'].find(value=>prompt.includes(value))??'success';
      if(outputs.length===0)call={id:`search-${kind}`,type:'function',function:{name:'web_free_search',arguments:JSON.stringify({query:`fixture-${kind}`,max_results:2})}};
      else content=`LOCAL_SEARCH_${kind.toUpperCase()}_COMPLETE`;
    } else if (prompt.includes('fixture:verify-member') && tools.includes('read_file')) {
      if(outputs.length===0)call={id:'leader-verify',type:'function',function:{name:'read_file',arguments:'{"path":"member.md"}'}};
      else content='LOCAL_LEADER_VERIFIED';
    } else if (prompt.includes('fixture:command') && outputs.length === 0 && tools.includes('bash')) {
      call={id:'command-one',type:'function',function:{name:'bash',arguments:JSON.stringify({command:"bash -c 'printf LOCAL_APPROVED > approval.txt'",timeout_seconds:10})}};
    } else if (prompt.includes('fixture:team') && tools.includes('spawn_teammate')) {
      const operations = [
        ['spawn_teammate',{member_name:'fixture-worker',display_name:'Fixture Worker',desc:'Write fixture files',prompt:'Complete the assigned local fixture task.'}],
        ['create_task',{tasks:[{task_id:'fixture-task',title:'Fixture file task',content:'fixture:member-write',assignee:'fixture-worker'}]}],
        ['send_message',{to:'fixture-worker',content:'Complete your assigned fixture:member-write task.'}],
      ];
      if (outputs.length < operations.length) {
        const [name,args] = operations[outputs.length];
        call={id:`team-${outputs.length}`,type:'function',function:{name,arguments:JSON.stringify(args)}};
      } else content='LOCAL_TEAM_LEADER_OK';
    } else if (write && outputs.length === 0 && tools.includes('write_file')) {
      call = { id: 'call-write', type: 'function', function: { name: 'write_file',
        arguments: JSON.stringify({ path: memberWrite ? 'member.md' : 'fixture.md', content: 'LOCAL_FILE_OK', overwrite: true }) } };
    } else if (write && outputs.length === 1 && tools.includes('read_file')) {
      call = { id: 'call-read', type: 'function', function: { name: 'read_file', arguments: '{"path":"fixture.md"}' } };
      call.function.arguments=JSON.stringify({path:memberWrite?'member.md':'fixture.md'});
    } else if (write) content = 'LOCAL_FILE_OK';
    if (!request.stream) {
      res.setHeader('Content-Type', 'application/json');
      res.end(JSON.stringify({ id: 'local', object: 'chat.completion', model: request.model,
        choices: [{ index: 0, message: { role: 'assistant', content, ...(call ? {tool_calls:[call]} : {}) },
          finish_reason: call ? 'tool_calls' : 'stop' }], usage: { prompt_tokens: 200, completion_tokens: 10, total_tokens: 210 } }));
      return;
    }
    res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache' });
    const chunk = (delta, finish = null) => res.write(`data: ${JSON.stringify({ id:'local', object:'chat.completion.chunk',
      model: request.model, choices:[{index:0,delta,finish_reason:finish}] })}\n\n`);
    if (call) { chunk({ tool_calls: [{index:0,...call}] }); chunk({},'tool_calls'); }
    else {
      chunk({ reasoning_content: 'Fixture reasoning, separate from the visible answer.' });
      chunk({ content: content.slice(0,6) });
      await new Promise(resolve => setTimeout(resolve, prompt.includes('fixture:slow') ? 10_000 : 150));
      if (res.destroyed) return;
      chunk({ content: content.slice(6) }); chunk({},'stop');
    }
    res.end('data: [DONE]\n\n');
  });
  return new Promise(resolve => server.listen(port,'127.0.0.1',()=>resolve({server,requests,port:server.address().port})));
}
if (process.argv[1]?.endsWith('fake-model.mjs')) {
  const model = await startModel(Number(process.env.FIXTURE_MODEL_PORT ?? 18394));
  console.log(`Local fixture model listening on ${model.port}`);
}
