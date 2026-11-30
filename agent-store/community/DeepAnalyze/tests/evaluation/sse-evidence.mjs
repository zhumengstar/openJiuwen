export async function collectSse(body, onEvent) {
 const reader=body.getReader(), decoder=new TextDecoder(); let pending='';
 const emit=async(frame)=>{const lines=frame.split(/\r?\n/);const data=lines.filter(x=>x.startsWith('data:')).map(x=>x.slice(5).trimStart()).join('\n');if(!data)return;let value;try{value=JSON.parse(data)}catch{return}await onEvent({event:lines.find(x=>x.startsWith('event:'))?.slice(6).trim()||'message',data:value});};
 try{while(true){const next=await reader.read();pending+=decoder.decode(next.value,{stream:!next.done});let b;while((b=/\r?\n\r?\n/.exec(pending))){await emit(pending.slice(0,b.index));pending=pending.slice(b.index+b[0].length)}if(pending.length>1048576)throw Error('SSE frame exceeds limit');if(next.done){if(pending.trim())await emit(pending);break}}}finally{await reader.cancel().catch(()=>{});reader.releaseLock()}
}
export async function recoverTask(load, taskId, {deadlineMs=30000, intervalMs=500, now=Date.now, sleep=ms=>new Promise(r=>setTimeout(r,ms)), diagnostics=[]}={}) {
 if(!taskId)return undefined; const end=now()+deadlineMs; let task;
 do {
  const remaining=end-now();if(remaining<=0)break;
  const timeout=Math.min(5000,remaining);const controller=new AbortController();let timer;
  try {
   const rows=await Promise.race([Promise.resolve().then(()=>load(timeout,controller.signal)),new Promise((_,reject)=>{timer=setTimeout(()=>{controller.abort();reject(Error('recovery request timeout'))},timeout)})]);
   task=Array.isArray(rows)?rows.find(x=>x.id===taskId):undefined;
   if(task&&['completed','failed','cancelled','awaiting_answer'].includes(task.status))return task;
  } catch(error){diagnostics.push({observedAt:now(),error:error instanceof Error?error.message:String(error)})}
  finally{clearTimeout(timer)}
  await sleep(Math.min(intervalMs,Math.max(0,end-now())));
 }while(now()<end);return task;
}
export function taskMessage(messages,taskId){if(typeof taskId!=='string'||!taskId.trim())return undefined;return [...(Array.isArray(messages)?messages:[])].reverse().find(m=>{let metadata=m.metadata;try{if(typeof metadata==='string')metadata=JSON.parse(metadata)}catch{return false}return m.role==='assistant'&&metadata?.taskId===taskId})}

export async function runEvidenceStream(url, init, onEvent, deadlineMs=120000) {
 const controller=new AbortController();const timer=setTimeout(()=>controller.abort(),deadlineMs);
 try{const response=await fetch(url,{...init,signal:controller.signal});if(!response.ok)throw Error('run-stream failed: '+response.status);await collectSse(response.body,onEvent)}finally{clearTimeout(timer);controller.abort()}
}
export async function recoveryJson(url, signal) {const response=await fetch(url,{signal});if(!response.ok)throw Error('recovery HTTP '+response.status);return response.json()}
