/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.citation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.framework.citation.ApiCallCitationProvider;
import com.openjiuwen.framework.citation.BankDbCitationProvider;
import com.openjiuwen.framework.citation.CitationRecord;
import com.openjiuwen.framework.citation.CitationService;
import com.openjiuwen.framework.citation.KbCitationProvider;
import com.openjiuwen.framework.citation.StaticDbCitationProvider;
import com.openjiuwen.framework.citation.WebCitationProvider;
import com.openjiuwen.mvp.runtime.citation.EddRealTableCitationProvider;
import com.openjiuwen.lead.admin.agentbuilder.AgentDefinitionEntity;
import com.openjiuwen.lead.admin.agentbuilder.AgentDefinitionRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 四源溯源 REST 端点(展示层门控,EDD/尽调/IVR 共用;2026-09-25 自 EDD 场景遗留路径硬切而来)。
 * 
 * <p>⚠️ <b>临时 demo</b>:不动 mvp 的 A4 挂载过滤,改为展示层门控——读 agent-def 的
 * capabilities.traceability,含 "db_field"(编排页勾了 mcp-database 检索渠道派生)才返溯源数据,
 * 否则空。用户可见效果「勾选才有 DB 溯源、不勾选没有」成立。
 * 
 * <p>溯源数据由 CitationService 聚合现算:平台库(REPORT_DB_URL 或旧名 EDD_DB_URL)已配置 → {@code JdbcDbCitationProvider}
 * 真连 edd_mock 反查;未配置 → 静态映射回落(ensureRegistered 内按 env 选择)。
 * 后续 SDK 统一时收进标准机制。
 *
 * @author framework-sdk
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/citations")
public class CitationController {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final AgentDefinitionRepository agentDefRepo;

    public CitationController(AgentDefinitionRepository agentDefRepo) {
        this.agentDefRepo = agentDefRepo;
    }

    /**
     * 取某工单的溯源记录(展示层门控,四源)。
     *
     * <p>DB 源(db_field 门控):按 ticketNo 从 CitationService 聚合反查——平台库(REPORT_DB_URL 或旧名 EDD_DB_URL)已配置
     * 真连 edd_mock,未配置静态映射回落。
     *
     * <p>Web/API/KB 源(web_link/api_source/kb_cid 门控):按 sessionId 从
     * runtime_citation 表读回生成期间落库的 websearch 结果/接口调用记录/KB 检索片段
     * (chunk 级 cid)——非 EDD 场景没有 ticketNo,会话 id(前端 thread.id =
     * lead conversationId)是 run 级关联键。
     *
     * @param ticketNo  工单号(如 TICKET001)
     * @param agentId   智能体 id(读其 agent-def 的 traceability 判断各源是否启用)
     * @param sessionId 会话 id(可选;有 web_link/api_source 勾选时按它读运行时溯源)
     * @return 溯源记录列表(未勾选/无 agent-def 时对应源为空)
     */
    @GetMapping("/{ticketNo}")
    public Map<String, Object> citations(
            @PathVariable String ticketNo,
            @RequestParam(required = false) String agentId,
            @RequestParam(required = false) String sessionId) {
        List<String> traceabilityKeys = enabledTraceabilityKeys(agentId);
        boolean isEnabled = traceabilityKeys.contains("db_field");
        List<Map<String, Object>> items = new ArrayList<>();
        if (isEnabled) {
            StaticDbCitationProvider.ensureRegistered();
            // EDD_REAL_TABLES=true 时注册场景层真实业务表反查 Provider（L3 注入 L2 SPI，
            // 查 7 张真实表；未配置为 no-op，回落 L2 JdbcDbCitationProvider/mock 表）。
            // N5 注册门控：EDD_BANK_DB_URL 已配置时本类不注册（双保险防双源混出）。
            EddRealTableCitationProvider.ensureRegistered();
            // EDD_BANK_DB_URL 配置时注册 bank 链路 Provider（Q13 统一链路，N5 二维路由：
            // 32 位数字 TSK_ID 走 bank、TICKET 形态走旧 mock；未配置为 no-op）。
            BankDbCitationProvider.ensureRegistered();
            List<CitationRecord> records = CitationService.getInstance().resolveAll(ticketNo);
            for (CitationRecord r : records) {
                items.add(toCard(r));
            }
        }
        // Web/API/KB 运行时溯源:勾了对应 key 且有会话 id 才读(runtime_citation 按会话存)
        boolean isWebEnabled = traceabilityKeys.contains("web_link");
        boolean isApiEnabled = traceabilityKeys.contains("api_source");
        boolean isKbEnabled = traceabilityKeys.contains("kb_cid");
        if (sessionId != null && !sessionId.isBlank()) {
            if (isWebEnabled) {
                WebCitationProvider.ensureRegistered();
                for (CitationRecord r : WebCitationProvider.get().resolveBySession(sessionId)) {
                    items.add(toCard(r));
                }
            }
            if (isApiEnabled) {
                ApiCallCitationProvider.ensureRegistered();
                for (CitationRecord r : ApiCallCitationProvider.get().resolveBySession(sessionId)) {
                    items.add(toCard(r));
                }
            }
            if (isKbEnabled) {
                KbCitationProvider.ensureRegistered();
                for (CitationRecord r : KbCitationProvider.get().resolveBySession(sessionId)) {
                    items.add(toCard(r));
                }
            }
        }
        return Map.of(
                "ticketNo", ticketNo,
                "agentId", agentId == null ? "" : agentId,
                "dbCitationEnabled", isEnabled,
                // 编排页勾选的全部溯源 key(rag→kb_cid / mcp-database→db_field /
                // mcp-websearch→web_link / mcp-api→api_source),前端区分"勾了但暂无数据"的源
                "traceabilityKeys", traceabilityKeys,
                "sources", items
        );
    }

    /**
     * 读 agent-def 的 capabilities.traceability 是否含 db_field(编排页勾 mcp-database 派生)。
     * 
     * <p>匹配规则:先精确 agentId;未启用时按 {@code agentId_} 前缀取最新注册实例兜底——
     * 编排页保存能力勾选落在注册实例 id(基础id_时间戳)上,而用户端 thread.agent_type
     * 存基础 id,只精确匹配会永远查不到勾选。
     *
     * @param agentId 智能体ID。
     * @return 返回布尔结果。
     */
    private boolean isDbCitationEnabled(String agentId) {
        return enabledTraceabilityKeys(agentId).contains("db_field");
    }

    /**
     * 读 agent-def 的 capabilities.traceability 全量 key(精确 agentId 优先,前缀兜底)。 
     *
     * @param agentId 智能体ID。
     * @return 返回处理结果。
     */
    private List<String> enabledTraceabilityKeys(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return List.of();
        }
        List<String> keys = agentDefRepo.findByAgentId(agentId)
                .map(AgentDefinitionEntity::getDefinitionJson)
                .map(this::traceabilityKeysOf)
                .orElse(List.of());
        if (!keys.isEmpty()) {
            return keys;
        }
        return agentDefRepo.findFirstByAgentIdStartingWithOrderByUpdatedAtDesc(agentId + "_")
                .map(AgentDefinitionEntity::getDefinitionJson)
                .map(this::traceabilityKeysOf)
                .orElse(List.of());
    }

    private List<String> traceabilityKeysOf(String definitionJson) {
        try {
            JsonNode root = MAPPER.readTree(definitionJson);
            JsonNode trace = root.path("capabilities").path("traceability");
            if (!trace.isArray()) {
                return List.of();
            }
            List<String> keys = new ArrayList<>();
            for (JsonNode t : trace) {
                String v = t.asText();
                if (v != null && !v.isBlank()) {
                    keys.add(v);
                }
            }
            return keys;
        } catch (JsonProcessingException ignored) {
            // definition_json 解析失败视为未启用(不阻断)
            return List.of();
        }
    }

    /**
     * CitationRecord → 前端溯源卡片字段(四源统一平铺,对齐 dryrun/user trace/contract.ts
     * CitationItem 的 payload 字段名):citeId 直传(web/api/kb 是 hash 或 chunkId,前端无法
     * 自拼);db 带 table/column/ticketNo;web 带 title/domain/fetchedAt(url 即 link);
     * api 带 method/endpoint/reqDigest/respDigest/status/durationMs;
     * kb 带 docName/chunkId(sourceName 即文档名,snippet 为片段摘要)。
     *
     * @param r 参数 r。
     * @return 返回处理结果。
     */
    private static Map<String, Object> toCard(CitationRecord r) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("citeId", r.citeId() == null ? "" : r.citeId());
        m.put("source", r.source() == null ? "" : r.source().name().toLowerCase());
        m.put("title", r.sourceName() == null ? "" : r.sourceName());
        String subtitle = r.table() != null
                ? r.table() + "." + r.column() + " · " + r.ticketNo()
                : "";
        m.put("snippet", (r.snippet() == null ? "" : r.snippet()) + (subtitle.isEmpty() ? "" : "  〔" + subtitle + "〕"));
        m.put("link", r.link() == null ? "" : r.link());
        m.put("sectionId", r.sectionId() == null ? "" : r.sectionId());
        m.put("table", r.table() == null ? "" : r.table());
        m.put("column", r.column() == null ? "" : r.column());
        m.put("ticketNo", r.ticketNo() == null ? "" : r.ticketNo());
        Map<String, Object> payload = r.payload() == null ? Map.of() : r.payload();
        for (String key : List.of("title", "domain", "fetchedAt",
                "method", "endpoint", "reqDigest", "respDigest", "status", "durationMs",
                "docName", "chunkId")) {
            Object v = payload.get(key);
            if (v != null) {
                m.put(key, v);
            }
        }
        return m;
    }
}
