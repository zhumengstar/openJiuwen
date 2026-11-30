import { useEffect, useState } from 'react';
import type { Message, Thread } from '@/types';
import { request } from '@/services/request';
import type { CitationItem } from '@/components/trace/contract';
import { toCitationItems } from '@/components/trace/backendSources';
import { getFragment } from '@/fragmentRegistry';
import {
  cacheIfSucceeded,
  cachedGet,
  DEFAULT_EMPTY,
  MAX_FETCH_RETRIES,
  RETRY_INTERVAL,
  statusOf,
  type CitationStatus,
  type CitationsResp,
  type FetchResult,
} from './citationsCache';

/**
 * writingKit 四源溯源取数 hook(溯源卡 TraceCard + 正文角标渲染 CitedReportBody 共用)。
 *
 * 取参口径:sessionId = thread.id(= lead conversationId,run 级关联键);agentId =
 * thread.agent_type(读 agent-def 门控);ticketNo 优先读后端会话级持久化的
 * thread.ticket_no（首条 user 消息识别落库的 EDD 工单号，权威口径），降级正则扫
 * TICKET\d+（兼容老会话）/ 32 位纯数字 TSK_ID（仅 EDD profile 碎片启用，见 extractTicketNo），
 * 无工单号场景(信贷/投价)用 sessionId 占位——
 * web/api/kb 源本就按 sessionId 读回,ticketNo 仅作路径段。
 *   GET /api/citations/{ticketNo}?agentId=&sessionId= → 后端按 agent-def 的
 *   capabilities.traceability 门控读回 runtime_citation。
 *
 * 请求收敛:正文渲染器每章一个实例、溯源卡每次切页签重挂载,共用本 hook 时以模块级
 * TTL 缓存去重——8s 内同 URL 复用响应,生成期间超时自动重拉,溯源页签仍可见增量落库。
 *
 * 2026-09-23 池空/失败根治(用户定案「点不开的溯源」):走 request.get 直调区分成败,
 * **失败结果不进缓存**(核心语义在 citationsCache.cacheIfSucceeded)——渲染期内空池不再
 * 被静默缓存 8s,注记裸显问题从源头断掉。暴露 status 供正文渲染器切换占位角标模式:
 * loading/failed/empty 时注记渲染成「点不开的溯源」占位角标(不裸显);ready 后自动变真角标。
 * failed 时组件内轻量自动重试(≤3 次,间隔 5s,effect cleanup 清理),成功即恢复真角标。
 *
 * refreshKey(2026-09-24):外部自增触发重拉(镜像 useExplainability 页签刷新语义)——
 * 溯源页签 badge(TraceTabBadge)常驻页签条,不随溯源卡切页签重挂载重拉,不刷新会一直
 * 停在挂载时点旧值;切页签/生成结束时自增保持计数新鲜。正文渲染器/溯源卡不传,零变化。
 */

/** 直调统一 request(自动注入 Bearer;失败返回 { ok:false } 而非吞异常回落空池) */
async function fetchCitations(url: string): Promise<FetchResult> {
  try {
    const { data } = await request.get<CitationsResp>(url);
    return { ok: true, data: data ?? DEFAULT_EMPTY };
  } catch {
    return { ok: false };
  }
}

export function useWritingCitations(messages: Message[], thread?: Thread | null, refreshKey?: number) {
  // sessionId = 前端 thread.id = lead conversationId:采集层按它落库,后端按它读回
  const sessionId = thread?.id || '';
  const agentId = thread?.agent_type || '';
  // 有工单号场景优先读 thread.ticket_no（后端会话级持久化，权威）；降级正则扫 TICKET\d+；
  // 无工单号场景(信贷/投价)用 sessionId 占位
  const ticketNo = extractTicketNo(messages, thread) ?? sessionId;

  const [loading, setLoading] = useState(false);
  const [items, setItems] = useState<CitationItem[]>([]);
  const [traceabilityKeys, setTraceabilityKeys] = useState<string[]>([]);
  const [status, setStatus] = useState<CitationStatus>('loading');

  useEffect(() => {
    if (!sessionId) return;
    let cancelled = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let retries = 0;
    const apply = (d: CitationsResp) => {
      setTraceabilityKeys(Array.isArray(d.traceabilityKeys) ? d.traceabilityKeys : []);
      setItems(toCitationItems(Array.isArray(d.sources) ? d.sources : [], ticketNo));
    };
    const url = `/api/citations/${encodeURIComponent(ticketNo)}?agentId=${encodeURIComponent(agentId)}`
      + (sessionId ? `&sessionId=${encodeURIComponent(sessionId)}` : '');
    const cached = cachedGet(url);
    if (cached) {
      apply(cached);
      setStatus(statusOf({ ok: true, data: cached }));
      setLoading(false);
      return;
    }
    const run = async () => {
      setLoading(true);
      setStatus('loading');
      const result = await fetchCitations(url);
      if (cancelled) return;
      if (cacheIfSucceeded(url, result)) {
        apply(result.data ?? DEFAULT_EMPTY);
        setStatus(statusOf(result));
        setLoading(false);
      } else if (retries < MAX_FETCH_RETRIES) {
        retries += 1;
        // 失败期间:占位角标模式(不裸显);短定时器重拉,成功即恢复真角标
        setStatus('failed');
        setLoading(false);
        timer = setTimeout(run, RETRY_INTERVAL);
      } else {
        setStatus('failed');
        setLoading(false);
      }
    };
    run();
    return () => {
      cancelled = true;
      if (timer !== undefined) clearTimeout(timer);
    };
  }, [ticketNo, agentId, sessionId, refreshKey]);

  return { sessionId, agentId, ticketNo, loading, items, traceabilityKeys, status };
}

/** 工单号提取:优先读后端会话级持久化的 thread.ticket_no(权威,首条 user 消息识别落库);
 *  降级正则扫 messages/title:TICKET\d+ 兼容老会话;32 位纯数字 TSK_ID(定界 \b\d{32}\b,
 *  与后端 两处同口径,全程字符串防丢前导零)仅在 EDD profile 碎片启用——
 *  manifest.writing.tskIdTicketFallback 由 gen-fragment 按 def 技能判定注入,防非 EDD 场景
 *  正文的账号/流水号等 32 位数字误触发 citations 请求(方案 S0.2③/R4);无则返回 null(调用方回落 sessionId)。 */
function extractTicketNo(messages: Message[], thread?: Thread | null): string | null {
  if (thread?.ticket_no) return thread.ticket_no;
  const allowTskId = !!(
    thread?.agent_type &&
    getFragment(thread.agent_type)?.writing?.tskIdTicketFallback
  );
  const re = allowTskId ? /TICKET\d+|\b\d{32}\b/i : /TICKET\d+/i;
  for (const m of messages) {
    const hit = re.exec(m.content || '');
    if (hit) return hit[0].toUpperCase();
  }
  if (thread?.title) {
    const hit = re.exec(thread.title);
    if (hit) return hit[0].toUpperCase();
  }
  return null;
}
