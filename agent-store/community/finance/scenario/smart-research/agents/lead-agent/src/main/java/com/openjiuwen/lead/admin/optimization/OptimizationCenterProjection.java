/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.optimization;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.framework.quality.QualityFinding;
import com.openjiuwen.framework.quality.QualityOptimizeState;
import com.openjiuwen.framework.quality.finding.QualityFindingsStore;
import com.openjiuwen.framework.rating.RatingEvent;
import com.openjiuwen.framework.rewrite.RewriteKind;
import com.openjiuwen.framework.rewrite.SuggestionRecord;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * 优化中心读侧投影纯函数集（C7-T7.1，实施方案 §四.1「三源投影、零新存储」）。
 * 
 * <p>与 {@link OptimizationCenterController} 分离的原因：全部映射/判定逻辑无 IO，单测直接构造
 * 输入验证（本仓纯函数+红绿锁惯例）；控制器只做取数与 fail-open 包装。
 * 
 * <p><b>口径纪律</b>：
 * <ul>
 *   <li>A 链条目仅从 {@link QualityOptimizeState} 阶段1 快照投影（叙述段/③类栏位判别依赖快照
 *       携带的 sid 集；无快照时全判 ADVISORY 会误标，宁缺勿错 → 条目空 + 如实 reason）；
 *       passed 行与 QA-SUMMARY 哨兵滤除——与 {@link QualityFindingsStore#countSeverity} 同口径。</li>
 *   <li>③类判定栏位在读侧呈 JUDGED_OVERRIDE（给值后才可批，边界①），修正值恒 null 由清单视图层
 *       携带——SuggestionRecord 契约不含人给值（值不是建议的成分）。</li>
 *   <li>正文时点=会话消息 phase 前缀 {@code chapter_ch} 行的 ts；outline 行
 *       （chapter_outline_chN）不匹配前缀天然排除（P1 时间源契约，GroundFreshness javadoc 同源声明）。</li>
 * </ul>
 *
 * @since v1.0.0
 */
public final class OptimizationCenterProjection {
    /** 章正文消息 phase 前缀（ChapterContentSaver.saveChapter 落库形态="chapter_ch"+N）。 */
    static final String CHAPTER_PHASE_PREFIX = "chapter_ch";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** applied 逐项文案头部的 findingId（写侧契约：项文案以「F-xxx 」开头）。 */
    private static final java.util.regex.Pattern EXECUTED_FID_HEAD =
        java.util.regex.Pattern.compile("^(F-[0-9a-f]{12})\\b");

    private OptimizationCenterProjection() {}

    /**
     * A 链投影结果：可批表条目 + 无法诚实投影被跳过的条数（fail-visible，不静默）。
     * 计数语义=「映射拒绝」（建议文本空白等 IAE），不承诺单一原因（评审收编：勿以偏概数为 NoSuggestion）。
     */
    public record AProjection(List<Map<String, Object>> items, int skippedUnmappable) {}

    /**
     * 阶段1 快照 → A 链条目（四态可批表机器面）。
     * snapshot=null（无未过期清单）→ 空投影（控制器侧带 reason）。
     * sessionId 非空时逐行标 dismissed（Phase 3 台账语义：与「忽略 F-xxx/第n项」消息面
     * record 键同源=findingId，SessionDismissalLedger.isDismissed 直查）。
     *
     * @param snapshot 快照。
     * @param sessionId 会话ID。
     * @return 返回处理结果。
     */
    public static AProjection projectChecklist(QualityOptimizeState.PendingChecklist snapshot, String sessionId) {
        List<Map<String, Object>> items = new ArrayList<>();
        int skipped = 0;
        if (snapshot == null || snapshot.findings() == null) {
            return new AProjection(items, 0);
        }
        for (QualityFinding f : snapshot.findings()) {
            if (f == null || f.passed() || QualityFindingsStore.SUMMARY_FINDING_ID.equals(f.findingId())) {
                continue;
            }
            RewriteKind kind = intentKindOf(f.sectionId(), snapshot);
            SuggestionRecord record;
            try {
                record = SuggestionRecord.forQaFinding(f.findingId(), kind, f.sectionId(), f.suggestion());
            } catch (IllegalArgumentException e) {
                skipped++;   // suggestion 空白：无建议文本可呈，跳过计数（不构造假文案）
                continue;
            }
            items.add(itemView(f, kind, record, null,
                sessionId != null && com.openjiuwen.framework.quality.finding.SessionDismissalLedger
                    .isDismissed(sessionId, f.findingId())));
        }
        return new AProjection(items, skipped);
    }

    /**
     * 旧签名保留（sessionId=null=不打忽略标——既有单测直调零破坏）。 
     *
     * @param snapshot 快照。
     * @return 返回处理结果。
     */
    public static AProjection projectChecklist(QualityOptimizeState.PendingChecklist snapshot) {
        return projectChecklist(snapshot, null);
    }

    /**
     * 四态可批表的意图态：叙述段→可批；判定栏位→给值后可批；其余→不可批（源数据真修）。 
     *
     * @param sectionId 章节ID。
     * @param snapshot 快照。
     * @return 返回处理结果。
     */
    static RewriteKind intentKindOf(String sectionId, QualityOptimizeState.PendingChecklist snapshot) {
        if (sectionId != null && snapshot.narrativeSids() != null
                && snapshot.narrativeSids().contains(sectionId)) {
            return RewriteKind.NARRATIVE_REWRITE;
        }
        if (sectionId != null && snapshot.judgmentSids() != null
                && snapshot.judgmentSids().contains(sectionId)) {
            return RewriteKind.JUDGED_OVERRIDE;
        }
        return RewriteKind.ADVISORY;
    }

    /**
     * 条目视图（契约 record + 清单层附加字段的组合壳；前端 T7.2 消费形态）：
     * batchable=勾选资格预置（NARRATIVE 恒真；OVERRIDE 待面板给值后由前端置真，边界①）；
     * overrideValue 读侧恒 null（人给值不进建议契约）；
     * dismissed=会话忽略台账命中（Phase 3——面板灰化+撤操作位）。
     *
     * @param f 质量发现。
     * @param kind 改写种类。
     * @param record 建议记录。
     * @param overrideValue 人工覆盖值（读侧恒 null）。
     * @param isDismissed 会话忽略台账是否命中（true=面板灰化）。
     * @return 返回处理结果。
     */
    static Map<String, Object> itemView(QualityFinding f, RewriteKind kind,
                                        SuggestionRecord record, String overrideValue, boolean isDismissed) {
        Map<String, Object> v = new java.util.LinkedHashMap<>();
        v.put("findingId", f.findingId());
        v.put("chapterId", f.chapterId());
        v.put("sectionId", f.sectionId());
        v.put("severity", f.severity() == null ? null : f.severity().name());
        v.put("failMsg", f.failMsg());
        v.put("intent", kind.name());
        v.put("batchable", kind == RewriteKind.NARRATIVE_REWRITE);
        v.put("overrideValue", overrideValue);
        v.put("dismissed", isDismissed);
        v.put("suggestion", record);
        return v;
    }

    /**
     * 事件流里最新一条指定 action 且 artifact 非空的事件（readBySession 按 id 升序=时间序）。 
     *
     * @param events 事件。
     * @param action 动作。
     * @return 返回处理结果。
     */
    public static RatingEvent lastEventWithArtifact(List<RatingEvent> events, String action) {
        RatingEvent latest = null;
        if (events != null) {
            for (RatingEvent e : events) {
                if (e == null || !action.equals(e.getAction())) {
                    continue;
                }
                if (e.getArtifact() == null || e.getArtifact().isBlank()) {
                    continue;
                }
                latest = e;
            }
        }
        return latest;
    }

    /**
     * 事件流里最新一条指定 action 的事件（不要求 artifact——GROUND_APPLIED 取时间戳用）。 
     *
     * @param events 事件。
     * @param action 动作。
     * @return 返回处理结果。
     */
    public static RatingEvent lastEvent(List<RatingEvent> events, String action) {
        RatingEvent latest = null;
        if (events != null) {
            for (RatingEvent e : events) {
                if (e == null || !action.equals(e.getAction())) {
                    continue;
                }
                latest = e;
            }
        }
        return latest;
    }

    /**
     * B 链 artifact（SuggestionRecord 契约 JSON，写侧已机械校验）→  JsonNode 数组透传。
     * 不重新反序列化 record（免二次构造校验；读侧零加工=防投影面引入新漂移）。
     * 解析失败/非数组 → 空 Optional（控制器置 parseFailed 如实呈，不静默当空清单）。
     *
     * @param artifactJson 产物JSON。
     * @return 返回解析计划条目的结果。
     */
    public static Optional<JsonNode> parsePlanItems(String artifactJson) {
        if (artifactJson == null || artifactJson.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode node = MAPPER.readTree(artifactJson);
            return node.isArray() ? Optional.of(node) : Optional.empty();
        } catch (JsonProcessingException e) {
            return Optional.empty();
        }
    }

    /**
     * B 链执行回执（C7-T7.4 读侧）：REWRITE_EXECUTED <b>沿用计划 runId</b>（账本关联不互挂，
     * 实施方案 §四.3）——故只认 runId==planRunId 的最新一条（计划再生成换新 runId 后旧执行
     * 天然脱钩，本计划回执=present:false，面板才可重新批）。artifact 尾键 {@code {"batchTag":"OB-…"}}
     * （写侧 StartReportTool.markRewriteExecutedIfPlanned 契约；旧对话路径 artifact=null=执行在但无批号）。
     * batchTag 展示面严格词法复验（与写侧 parseBatchTag 同正则，防脏值透传 UI——两处字面量=契约，改动双侧扫）。
     *
     * @param events 事件。
     * @param planRunId 计划运行ID。
     * @return 返回处理结果。
     */
    public static Map<String, Object> projectExecutedReceipt(List<RatingEvent> events, String planRunId) {
        RatingEvent latest = null;
        if (events != null && planRunId != null) {
            for (RatingEvent e : events) {
                if (e == null || !RatingEvent.ACTION_REWRITE_EXECUTED.equals(e.getAction())
                        || !planRunId.equals(e.getRunId())) {
                    continue;
                }
                latest = e;
            }
        }
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("present", latest != null);
        m.put("createdAt", latest == null ? null : latest.getCreatedAt());
        String tag = null;
        if (latest != null && latest.getArtifact() != null && !latest.getArtifact().isBlank()) {
            try {
                String raw = MAPPER.readTree(latest.getArtifact()).path("batchTag").asText("");
                if (raw.matches("OB-\\d{13}-[0-9a-f]{4,8}")) {
                    tag = raw;
                }
            } catch (JsonProcessingException ignored) {
                // artifact 不可解析：批号=null 如实呈（present 仍真——执行账在，聚合键缺）
            }
        }
        m.put("batchTag", tag);
        return m;
    }

    /**
     * A 链最近批执行回执（T7.3 逐项账本，spec §四.3）：入参=event_log 中 QA_OPTIMIZE 事件流
     * （{@code EventLogRecorder.readBySessionAndType} 按 id 升序）。取最新一条，artifact JSON
     * （{@code WriteChapterTool.optimizeArtifactJson} 写侧契约）→ 展示视图。
     * 
     * <p>三态如实：<b>无事件</b>={@code present:false}+note「尚无批执行回执」；<b>artifact 解析失败</b>=
     * {@code parseFailed:true} 不静默当无；<b>旧批无 batchTag 键</b>=回执在但无聚合键（T7.3 前执行史）。
     * 逐项=优先 {@code appliedItems} 数组（新批，值含「；」不伪拆），缺键旧批回退 applied 串「；」拆分；
     * unreadable≠真为零由控制器走 Strict 读回按「未配置/异常」分呈（T7.3 评审收编后语义真实可达）。
     *
     * @param optimizeEvents 优化事件。
     * @return 返回处理结果。
     */
    public static Map<String, Object> projectOptimizeReceipt(
            List<com.openjiuwen.framework.eventlog.EventLog> optimizeEvents) {
        Map<String, Object> v = new java.util.LinkedHashMap<>();
        Optional<com.openjiuwen.framework.eventlog.EventLog> last = lastEvent(optimizeEvents);
        if (last.isEmpty()) {
            v.put("present", false);
            v.put("note", "本会话尚无批执行回执（未执行过 quality_optimize 阶段2 批，或事件库不可读时由控制器分呈）。");
            return v;
        }
        com.openjiuwen.framework.eventlog.EventLog ev = last.get();
        v.put("present", true);
        v.put("runId", ev.getRunId());
        v.put("createdAt", ev.getCreatedAt());
        v.put("status", ev.getStatus());
        String raw = ev.getArtifact() == null ? "" : ev.getArtifact();
        Optional<JsonNode> parsed = parseArtifact(raw);
        if (parsed.isEmpty()) {
            v.put("parseFailed", true);
            v.put("note", "回执 artifact 解析失败——不静默当无，请查 event_log 原文。");
            return v;
        }
        JsonNode a = parsed.get();
        v.put("converged", a.path("converged").asBoolean(false));
        v.put("batchTag", a.hasNonNull("batchTag") ? a.get("batchTag").asText() : null);
        List<String> items = extractItems(a);
        v.put("items", items);
        v.put("executedFindingIds", extractExecutedIds(items));
        return v;
    }

    /**
     * 取最后一条非空事件。
     *
     * @param optimizeEvents 优化事件。
     * @return 最后一条事件；无事件时为空。
     */
    private static Optional<com.openjiuwen.framework.eventlog.EventLog> lastEvent(
            List<com.openjiuwen.framework.eventlog.EventLog> optimizeEvents) {
        com.openjiuwen.framework.eventlog.EventLog last = null;
        if (optimizeEvents != null) {
            for (com.openjiuwen.framework.eventlog.EventLog e : optimizeEvents) {
                if (e != null) {
                    last = e;
                }
            }
        }
        return Optional.ofNullable(last);
    }

    /**
     * 解析 artifact，严格解析失败时按 T7.3 前的坏形状兜底重试一次。
     *
     * @param raw artifact 原文。
     * @return 解析结果；两次均失败时为空。
     */
    private static Optional<JsonNode> parseArtifact(String raw) {
        try {
            return Optional.of(MAPPER.readTree(raw));
        } catch (JsonProcessingException first) {
            try {
                return Optional.of(MAPPER.readTree(repairLegacyArtifact(raw)));   // T7.3 前的坏形状兜底
            } catch (JsonProcessingException e) {
                return Optional.empty();
            }
        }
    }

    /**
     * 抽取逐项回执：优先 appliedItems 数组，缺键旧批回退 applied 串「；」拆分。
     *
     * @param a artifact 根节点。
     * @return 逐项文案。
     */
    private static List<String> extractItems(JsonNode a) {
        List<String> items = new ArrayList<>();
        JsonNode arr = a.get("appliedItems");
        if (arr != null && arr.isArray()) {
            // 新批（T7.3 评审收编#3）：逐项数组=账本单一事实源——修正值含「；」也不伪拆
            for (JsonNode n : arr) {
                String s = n.asText("").strip();
                if (!s.isEmpty() && !"无执行项".equals(s)) {
                    items.add(s);
                }
            }
            return items;
        }
        // 缺键=旧批：回退「；」拆分 applied 串（值含「；」的旧批可能伪拆，如实兜底不追改史）
        String applied = a.path("applied").asText("");
        if (!applied.isBlank() && !"无执行项".equals(applied)) {
            for (String s : applied.split("；")) {
                if (!s.isBlank()) {
                    items.add(s.strip());
                }
            }
        }
        return items;
    }

    /**
     * 从逐项文案前缀抽取已修正 findingId。
     * <p>Phase 3 已修正台账键：applied 逐项文案以 findingId 开头是写侧既有契约
     * （WriteChapterTool optimizeReport 阶段2 applied.add(j.findingId() + " " + …)）——
     * 前缀抽取零写侧改动；抽取不到（非 F- 开头）不猜，executedFindingIds 缺该项。
     *
     * @param items 逐项文案。
     * @return 已修正 findingId 列表。
     */
    private static List<String> extractExecutedIds(List<String> items) {
        List<String> executedIds = new ArrayList<>();
        java.util.regex.Matcher fm = EXECUTED_FID_HEAD.matcher("");
        for (String s : items) {
            fm.reset(s);
            if (fm.find()) {
                executedIds.add(fm.group(1));
            }
        }
        return executedIds;
    }

    /**
     * legacy 坏形状修复（T7.3 预存缺陷读侧兜底）：T7.3 前写侧 QA_OPTIMIZE artifact 的 ticketNo
     * 漏引号（{@code {"ticketNo":TICKET001,...} }=非法 JSON；历史只写无读故从未暴露）。
     * 只对严格锚点 {@code "ticketNo":<工单字符集>,"converged"} 补引号重试，锚点外不改——
     * applied 段经写侧 jsonEscape，内部不可能出现未转义的该锚点，无误伤面。
     *
     * @param raw 原始。
     * @return 返回处理结果。
     */
    static String repairLegacyArtifact(String raw) {
        return raw.replaceFirst("\"ticketNo\":(?!\")([0-9A-Za-z_\\-]+),\"converged\"",
            "\"ticketNo\":\"$1\",\"converged\"");
    }

    /**
     * A 链代查候选投影（C7-T7.5 读侧）：FACT_CANDIDATE 事件（refresh_fact_evidence 写侧契约，
     * artifact=候选 JSON）按 findingId 聚合，<b>同项取最新</b>（事件流 id 升序=时间序，后写覆盖
     * 前写——多次代查以最近一次为准）。artifact 不可解析/缺 findingId → 跳过并计数（fail-visible，
     * 不静默、不半解析）。返回视图键=面板 candidate 消费形态（suggestedValue null=仅证据无候选）。
     */
    public record CandidatesProjection(Map<String, Map<String, Object>> byFinding, int dirtySkipped) {}

    /**
     * 执行 projectCandidates 相关逻辑。
     *
     * @param events 事件。
     * @return 返回处理结果。
     */
    public static CandidatesProjection projectCandidates(List<RatingEvent> events) {
        Map<String, Map<String, Object>> out = new java.util.LinkedHashMap<>();
        int dirty = 0;
        if (events == null) {
            return new CandidatesProjection(out, 0);
        }
        for (RatingEvent e : events) {
            if (e == null || !RatingEvent.ACTION_FACT_CANDIDATE.equals(e.getAction())) {
                continue;
            }
            if (e.getArtifact() == null || e.getArtifact().isBlank()) {
                dirty++;
                continue;
            }
            JsonNode a;
            try {
                a = MAPPER.readTree(e.getArtifact());
            } catch (JsonProcessingException ex) {
                dirty++;
                continue;
            }
            String fid = a.path("findingId").asText("");
            if (fid.isBlank()) {
                dirty++;
                continue;
            }
            Map<String, Object> v = new java.util.LinkedHashMap<>();
            v.put("findingId", fid);
            v.put("sectionId", a.hasNonNull("sectionId") ? a.get("sectionId").asText() : null);
            v.put("query", a.hasNonNull("query") ? a.get("query").asText() : null);
            v.put("suggestedValue", a.hasNonNull("suggestedValue") ? a.get("suggestedValue").asText() : null);
            v.put("urls", a.path("urls").isArray() ? MAPPER.convertValue(a.get("urls"),
                new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {}) : List.of());
            v.put("channels", a.path("channels").isArray() ? MAPPER.convertValue(a.get("channels"),
                new com.fasterxml.jackson.core.type.TypeReference<List<Map<String, Object>>>() {}) : List.of());
            v.put("createdAt", e.getCreatedAt());
            out.put(fid, v);   // 时间序后写覆盖=最新候选视图
        }
        return new CandidatesProjection(out, dirty);
    }

    /**
     * 章正文最后编辑时点（epoch ms）：phase 以 {@code chapter_ch} 开头的消息 ts 最大值。
     * 无章正文行/入参 null → 空 OptionalLong（GroundFreshness 判定按「证明不了即保守」处理）。
     *
     * @param messages 消息。
     * @return 返回处理结果。
     */
    public static OptionalLong maxChapterEditMs(List<Map<String, Object>> messages) {
        Long max = null;
        if (messages == null) {
            return OptionalLong.empty();
        }
        for (Map<String, Object> m : messages) {
            if (m == null) {
                continue;
            }
            Object phase = m.get("phase");
            if (!(phase instanceof String p) || !p.startsWith(CHAPTER_PHASE_PREFIX)) {
                continue;
            }
            Object ts = m.get("ts");
            if (!(ts instanceof Number n)) {
                continue;
            }
            long v = n.longValue();
            if (max == null || v > max) {
                max = v;
            }
        }
        return max == null ? OptionalLong.empty() : OptionalLong.of(max);
    }

    /**
     * rating_event.created_at（DATETIME 字符串，DEFAULT CURRENT_TIMESTAMP，格式
     * "yyyy-MM-dd HH:mm:ss"，可能带小数秒）→ epoch ms（系统时区，与 msg ts 同源时基）。
     * 不可解析 → 空 OptionalLong（EMPTY 保守分支，宁多提示勿假新鲜）。
     *
     * @param dbTs 参数 dbTs。
     * @return 返回处理结果。
     */
    public static OptionalLong parseDbTimestamp(String dbTs) {
        if (dbTs == null || dbTs.isBlank()) {
            return OptionalLong.empty();
        }
        try {
            LocalDateTime t = LocalDateTime.parse(dbTs.trim().replace(' ', 'T'));
            return OptionalLong.of(t.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli());
        } catch (DateTimeParseException e) {
            return OptionalLong.empty();
        }
    }
}
