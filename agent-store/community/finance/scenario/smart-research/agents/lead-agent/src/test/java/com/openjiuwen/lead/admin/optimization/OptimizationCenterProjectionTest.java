/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.optimization;

import com.openjiuwen.framework.quality.QualityFinding;
import com.openjiuwen.framework.quality.QualityOptimizeState;
import com.openjiuwen.framework.quality.finding.QualityFindingsStore;
import com.openjiuwen.framework.quality.Severity;
import com.openjiuwen.framework.rating.RatingEvent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 优化中心读侧投影纯函数锁（C7-T7.1）。
 *
 * <p>锁的四态可批表机器面：①未给值判定栏位在清单投影里<b>不落 ADVISORY</b>（呈现 JUDGED_OVERRIDE
 * + batchable=false，「给值后才可批」）——与执行面 RewritePlanner「缺值即 ADVISORY」分层，
 * 两层各自有锁（执行面锁在 mvp 既有测）。②正文时点提取必排除 outline 行（前缀判别实测锁，
 * 防 P1 误报通道被大纲落库时间污染——大纲每章必落、ts 恒新，混入=永远 STALE 假提醒）。
 */
class OptimizationCenterProjectionTest {
    // ── C7-T7.5 代查候选投影（FACT_CANDIDATE → candidate 键） ──
    private static final String CAND_A =
        "{\"findingId\":\"F-aaaa\",\"ticketNo\":\"T1\",\"chapterId\":\"ch1\",\"sectionId\":\"1.13\","
        + "\"query\":\"证件失效\",\"suggestedValue\":\"20350520\",\"urls\":[\"https://a.example/x\"],"
        + "\"channels\":[{\"name\":\"db\",\"status\":\"OK\"}]}";

    private static QualityFinding finding(String fid, String sid, Severity sev, boolean isPassed, String sug) {
        return new QualityFinding(fid, "ch3", sid, "declarative", isPassed, sev, "不符：" + fid, sug, null, "r1");
    }

    private static QualityOptimizeState.PendingChecklist snapshot(List<QualityFinding> fs) {
        return new QualityOptimizeState.PendingChecklist(
            "TICKET-7", fs, Set.of("3.2"), Set.of("4.8"), System.currentTimeMillis());
    }

    @Test
    void threeStateIntentOrderKept() {
        var p = OptimizationCenterProjection.projectChecklist(snapshot(List.of(
            finding("F-nar", "3.2", Severity.WARNING, false, "重写该叙述段"),
            finding("F-jud", "4.8", Severity.FATAL, false, "核对码值后给出修正"),
            finding("F-src", "9.1", Severity.FATAL, false, "源数据真修"))));
        assertEquals(3, p.items().size());
        assertEquals(0, p.skippedUnmappable());
        Map<String, Object> nar = p.items().get(0);
        assertEquals("NARRATIVE_REWRITE", nar.get("intent"));
        assertEquals(Boolean.TRUE, nar.get("batchable"), "叙述段勾选=确认手术，天然可批");
        Map<String, Object> jud = p.items().get(1);
        assertEquals("JUDGED_OVERRIDE", jud.get("intent"), "③类无值不落 ADVISORY（呈现层与执行层语义分层）");
        assertEquals(Boolean.FALSE, jud.get("batchable"), "边界①：值填了才允许进勾选");
        assertNull(jud.get("overrideValue"), "人给值不进建议契约，读侧恒 null");
        Map<String, Object> src = p.items().get(2);
        assertEquals("ADVISORY", src.get("intent"));
        assertEquals(Boolean.FALSE, src.get("batchable"));
    }

    @Test
    void passedAndSentinelFiltered_blankSuggestionSkipCountedNotSilent() {
        var p = OptimizationCenterProjection.projectChecklist(snapshot(List.of(
            finding("F-ok", "3.2", Severity.WARNING, true, "不该出现的文案"),
            new QualityFinding(QualityFindingsStore.SUMMARY_FINDING_ID, null, null,
                QualityFindingsStore.SUMMARY_RULE_TYPE, false, Severity.WARNING, "批次汇总", "汇总", null, null),
            finding("F-blank", "5.5", Severity.HINT, false, "  "))));
        assertTrue(p.items().isEmpty(), "passed/哨兵/空白都不成条目");
        assertEquals(1, p.skippedUnmappable(), "空白建议 fail-visible 计数（不静默冒充无建议项不存在）");
    }

    @Test
    void noSnapshotEmptyProjection_controllerSurfaceHandlesHonestReason() {
        var p = OptimizationCenterProjection.projectChecklist(null);
        assertTrue(p.items().isEmpty());
        assertEquals(0, p.skippedUnmappable());
    }

    @Test
    void bodyTimestamp_excludesOutlineRowsAndNonNumericTs() {
        OptionalLong max = OptimizationCenterProjection.maxChapterEditMs(List.of(
            Map.of("phase", "chapter_ch1", "ts", 5_000),
            Map.of("phase", "chapter_ch8", "ts", 9_000),
            Map.of("phase", "chapter_outline_ch1", "ts", 99_000),   // 大纲恒新——混入=永远 STALE
            Map.of("phase", "answer", "ts", 88_000),                 // 普通对话消息
            Map.of("phase", "chapter_ch2", "ts", "not-a-number")));
        assertEquals(9_000L, max.getAsLong());
        assertTrue(OptimizationCenterProjection.maxChapterEditMs(List.of()).isEmpty(), "无正文行=空（保守分支输入）");
        assertTrue(OptimizationCenterProjection.maxChapterEditMs(null).isEmpty());
    }

    @Test
    void dbTimestampParseNullSafe() {
        OptionalLong a = OptimizationCenterProjection.parseDbTimestamp("2026-09-22 11:28:15");
        OptionalLong b = OptimizationCenterProjection.parseDbTimestamp("2026-09-22T11:28:15");
        assertEquals(a.getAsLong(), b.getAsLong(), "DATETIME 串与 ISO 串同时基");
        assertTrue(OptimizationCenterProjection.parseDbTimestamp("2026-09-22 11:28:15.0").isPresent());
        assertTrue(OptimizationCenterProjection.parseDbTimestamp("不是时间").isEmpty());
        assertTrue(OptimizationCenterProjection.parseDbTimestamp(null).isEmpty());
    }

    @Test
    void planArtifactPassThrough_nonArrayAndBadJsonBothNullToUpperLayer() {
        assertTrue(OptimizationCenterProjection.parsePlanItems("[{\"source\":\"RATING\"}]").orElseThrow().isArray());
        assertTrue(OptimizationCenterProjection.parsePlanItems("{\"items\":[]}").isEmpty(), "非数组=形态异常");
        assertTrue(OptimizationCenterProjection.parsePlanItems("{{{").isEmpty(), "坏 JSON 不炸只空");
        assertTrue(OptimizationCenterProjection.parsePlanItems(null).isEmpty());
    }

    @Test
    void eventExtraction_takesLastOne_artifactVersionSkipsBlankRows() {
        List<RatingEvent> events = List.of(
            new RatingEvent("r1", "s", RatingEvent.ACTION_GROUND_APPLIED, "b", null, null, null, null, null, "audit"),
            new RatingEvent("r2", "s", RatingEvent.ACTION_REWRITE_PLAN_CREATED, "b", null, null, "  ", null, null,
                    "audit"),
            new RatingEvent("r3", "s", RatingEvent.ACTION_REWRITE_PLAN_CREATED, "b", null, null, "[1]", null, null,
                    "audit"),
            new RatingEvent("r4", "s", RatingEvent.ACTION_GROUND_APPLIED, "b", null, null, null, null, null, "audit"));
        assertEquals("r4", OptimizationCenterProjection
            .lastEvent(events, RatingEvent.ACTION_GROUND_APPLIED).getRunId(), "时间序取最后");
        assertEquals("r3", OptimizationCenterProjection.lastEventWithArtifact(events,
            RatingEvent.ACTION_REWRITE_PLAN_CREATED).getRunId(), "空 artifact 不算有效意见批次");
        assertNull(OptimizationCenterProjection.lastEvent(List.of(), "X"));
        assertNull(OptimizationCenterProjection.lastEvent(events, "NO_SUCH_ACTION"), "无关 action 不命中");
    }

    // ── T7.3 A 链批执行回执投影（projectOptimizeReceipt） ──

    private static com.openjiuwen.framework.eventlog.EventLog optimizeEvent(String artifact, String runId) {
        var e = new com.openjiuwen.framework.eventlog.EventLog("report",
            com.openjiuwen.framework.eventlog.EventLog.TYPE_QA_OPTIMIZE,
            "质检优化：执行 2 项修正", "optimize", "evidence", artifact, "passed", "report_gate", "audit");
        e.setRunId(runId);
        e.setCreatedAt("2026-09-22 12:00:00");
        return e;
    }

    @Test
    void batchReceipt_noEventPresentFalse_splitByItem_takesLatestBatch() {
        assertEquals(Boolean.FALSE, OptimizationCenterProjection.projectOptimizeReceipt(null).get("present"),
            "null 入参=无回执形态（可读性语义由控制器把守）");
        assertEquals(Boolean.FALSE, OptimizationCenterProjection.projectOptimizeReceipt(List.of()).get("present"),
            "空表=本会话尚无批执行回执，如实 note 不冒充错误");

        var one = OptimizationCenterProjection.projectOptimizeReceipt(List.of(
            optimizeEvent("{\"ticketNo\":\"T1\",\"converged\":true,"
                + "\"applied\":\"F-a 叙述段重写 edd-chapter-9-business/9.4；F-b ③类覆盖 edd-chapter-4-business/4.8 → 「1）工资」\","
                + "\"batchTag\":\"OB-1758525000000-a1b2\"}", "run-new")));
        assertEquals(Boolean.TRUE, one.get("present"));
        assertEquals("run-new", one.get("runId"));
        assertEquals(Boolean.TRUE, one.get("converged"));
        assertEquals("OB-1758525000000-a1b2", one.get("batchTag"));
        assertEquals(List.of("F-a 叙述段重写 edd-chapter-9-business/9.4",
            "F-b ③类覆盖 edd-chapter-4-business/4.8 → 「1）工资」"), one.get("items"),
            "applied 按「；」逐项拆（写侧证据串=面板账本行）");
        // 升序流取最后一条=最新批（多批历史不串批）
        var latest = OptimizationCenterProjection.projectOptimizeReceipt(List.of(
            optimizeEvent("{\"ticketNo\":\"T0\",\"converged\":true,\"applied\":\"旧批项\"}", "run-old"),
            optimizeEvent("{\"ticketNo\":\"T1\",\"converged\":true,\"applied\":\"新批项\",\"batchTag\":\"OB-x\"}",
                    "run-new")));
        assertEquals("run-new", latest.get("runId"));
        assertEquals(List.of("新批项"), latest.get("items"));
    }

    /**
     * Phase 3 已修正台账键：applied 项以真 12 位 findingId 开头（写侧契约）→ 前缀抽取；非 F- 开头不猜。 
     */
    @Test
    void findingIdsPrefixNonFExcluded() {
        var r = OptimizationCenterProjection.projectOptimizeReceipt(List.of(
            optimizeEvent("{\"ticketNo\":\"T1\",\"converged\":true,"
                + "\"appliedItems\":[\"F-abc123def456 数字精修 xnum:营业收入:2024 → 26.5\","
                + "\"F-9876543210ab 叙述段重写 9.4（依据问题：…）\","
                + "\"非F头项（形态漂移不猜）\"],"
                + "\"batchTag\":\"OB-1758525000000-a1b2\"}", "run-1")));
        assertEquals(List.of("F-abc123def456", "F-9876543210ab"), r.get("executedFindingIds"),
            "F- 前缀逐项抽取（面板行打「已修正」标的单一事实源）；非 F 头如实缺席");
    }

    /**
     * Phase 3 忽略台账行内打标：record 键=findingId（与「忽略 F-xxx/第n项」消息面同键），旧签名不打的兼容。 
     */
    @Test
    void checklistProjection_dismissedLedgerRowMarkedInline() {
        com.openjiuwen.framework.quality.finding.SessionDismissalLedger.record("s-p3", "F-jud");
        try {
            var p = OptimizationCenterProjection.projectChecklist(snapshot(List.of(
                finding("F-nar", "3.2", Severity.WARNING, false, "重写该叙述段"),
                finding("F-jud", "4.8", Severity.FATAL, false, "核对码值后给出修正"))), "s-p3");
            assertEquals(Boolean.FALSE, p.items().get(0).get("dismissed"), "未忽略行默认 false");
            assertEquals(Boolean.TRUE, p.items().get(1).get("dismissed"), "台账命中行打标（面板灰化+撤操作位）");
            var legacy = OptimizationCenterProjection.projectChecklist(snapshot(List.of(
                finding("F-jud", "4.8", Severity.FATAL, false, "核对码值后给出修正"))));
            assertEquals(Boolean.FALSE, legacy.items().get(0).get("dismissed"),
                "旧签名（无 sessionId）恒不打标——既有单测直调零破坏");
        } finally {
            com.openjiuwen.framework.quality.finding.SessionDismissalLedger.clearSession("s-p3");
        }
    }

    @Test
    void oldBatchNoTagBadJsonVisible() {
        var legacy = OptimizationCenterProjection.projectOptimizeReceipt(List.of(
            optimizeEvent("{\"ticketNo\":\"T1\",\"converged\":true,\"applied\":\"无执行项\"}", "run-legacy")));
        assertEquals(Boolean.TRUE, legacy.get("present"), "T7.3 前的执行史仍是有效回执");
        assertTrue(legacy.containsKey("batchTag") && legacy.get("batchTag") == null,
            "缺 batchTag 键投影为 null（面板据此显「旧批无聚合键」而非报错）");
        assertTrue(((List<?>) legacy.get("items")).isEmpty(), "「无执行项」占位串不成项");

        var bad = OptimizationCenterProjection.projectOptimizeReceipt(List.of(
            optimizeEvent("{{{坏JSON", "run-bad")));
        assertEquals(Boolean.TRUE, bad.get("present"), "回执行在，解析失败是另一维");
        assertEquals(Boolean.TRUE, bad.get("parseFailed"), "解析失败如实呈——不静默冒充「无回执」");
        assertNotNull(bad.get("note"));
    }

    @Test
    void appliedItemsNoFalseSplit() {
        // 评审收编#3：③类修正值可含「；」——数组口径=账本单一事实源，串拆分仅是旧批回退
        String item = "F-1 ③类覆盖 edd-chapter-4-business/4.8 → 「1）工资；2）奖金」";
        var r = OptimizationCenterProjection.projectOptimizeReceipt(List.of(
            optimizeEvent("{\"ticketNo\":\"T1\",\"converged\":true,\"applied\":\"" + item + "\","
                + "\"appliedItems\":[\"" + item + "\"]}", "run-x")));
        assertEquals(List.of(item), r.get("items"), "appliedItems 在场优先，整项不伪拆");
        // 对照：同内容缺 appliedItems（旧批形状）回退「；」拆分=2 伪项——已知回退面，不追改史
        var legacy = OptimizationCenterProjection.projectOptimizeReceipt(List.of(
            optimizeEvent("{\"ticketNo\":\"T1\",\"converged\":true,\"applied\":\"" + item + "\"}", "run-y")));
        assertEquals(2, ((List<?>) legacy.get("items")).size(), "旧批回退拆分行为如实锁");
    }

    @Test
    void ticketNoAnchorRepairScoped() {
        // T7.3 前写侧预存缺陷形状（ticketNo 漏引号=非法 JSON，历史只写无读未暴露）：读侧兜住
        var legacy = OptimizationCenterProjection.projectOptimizeReceipt(List.of(
            optimizeEvent("{\"ticketNo\":TICKET001,\"converged\":true,\"applied\":\"旧批项\"}", "run-legacy2")));
        assertEquals(Boolean.TRUE, legacy.get("present"));
        assertNull(legacy.get("parseFailed"), "锚点内修复成功则不应出 parseFailed");
        assertEquals(List.of("旧批项"), legacy.get("items"));
        // 锚点外的真坏 JSON：修复不误伤，仍如实 parseFailed
        var bad = OptimizationCenterProjection.projectOptimizeReceipt(List.of(
            optimizeEvent("{\"ticketNo\":TICKET001\"broken", "run-x")));
        assertEquals(Boolean.TRUE, bad.get("parseFailed"), "无「,\"converged\"」锚点尾巴=不在修复面");
    }

    // ── C7-T7.4 链 B 执行回执（REWRITE_EXECUTED runId 钉计划 + batchTag 展示面词法复验） ──

    private static RatingEvent ratingEvent(String runId, String action, String artifact, String createdAt) {
        RatingEvent e = new RatingEvent(runId, "sess", action, null, null, null, artifact, null, null, "audit");
        e.setCreatedAt(createdAt);
        return e;
    }

    @Test
    void executedReceiptRunIdPinsPlan_regenerationDetachesOldExecution() {
        var none = OptimizationCenterProjection.projectExecutedReceipt(List.of(
            ratingEvent("plan-1", RatingEvent.ACTION_REWRITE_PLAN_CREATED, "[]", "2026-09-22 10:00:00")), "plan-1");
        assertEquals(Boolean.FALSE, none.get("present"), "无执行事件=本计划未批");
        // 旧计划的执行账不挂新计划（再生成=脱钩重批，面板据此重新开放勾选）
        var decoupled = OptimizationCenterProjection.projectExecutedReceipt(List.of(
            ratingEvent("plan-1", RatingEvent.ACTION_REWRITE_EXECUTED, null, "2026-09-22 10:05:00")), "plan-2");
        assertEquals(Boolean.FALSE, decoupled.get("present"), "runId≠planRunId 的执行不算本计划回执");
        assertNull(decoupled.get("createdAt"));
    }

    @Test
    void samePlanMultipleEntriesTakeLatest_batchTagFromLatestEntry() {
        var r = OptimizationCenterProjection.projectExecutedReceipt(List.of(
            ratingEvent("plan-1", RatingEvent.ACTION_REWRITE_EXECUTED,
                "{\"batchTag\":\"OB-1758500000000-aaaa1111\"}", "2026-09-22 10:05:00"),
            ratingEvent("plan-1", RatingEvent.ACTION_REWRITE_EXECUTED,
                "{\"batchTag\":\"OB-1758500099999-bbbb2222\"}", "2026-09-22 11:00:00")), "plan-1");
        assertEquals(Boolean.TRUE, r.get("present"));
        assertEquals("2026-09-22 11:00:00", r.get("createdAt"), "重跑多条取最新（id 升序=时间序）");
        assertEquals("OB-1758500099999-bbbb2222", r.get("batchTag"));
    }

    @Test
    void dirtyBatchTagNullPresentTrue() {
        var dirty = OptimizationCenterProjection.projectExecutedReceipt(List.of(
            ratingEvent("p", RatingEvent.ACTION_REWRITE_EXECUTED,
                "{\"batchTag\":\"OB-short\"}", "2026-09-22 10:00:00")), "p");
        assertEquals(Boolean.TRUE, dirty.get("present"), "词法外只丢聚合键，不抹执行事实");
        assertNull(dirty.get("batchTag"), "脏批号不透传 UI（与写侧 parseBatchTag 同正则双侧锁）");
        var noArtifact = OptimizationCenterProjection.projectExecutedReceipt(List.of(
            ratingEvent("p", RatingEvent.ACTION_REWRITE_EXECUTED, null, "2026-09-22 10:00:00")), "p");
        assertEquals(Boolean.TRUE, noArtifact.get("present"));
        assertNull(noArtifact.get("batchTag"), "旧对话路径 artifact=null=执行在但无批号");
        var broken = OptimizationCenterProjection.projectExecutedReceipt(List.of(
            ratingEvent("p", RatingEvent.ACTION_REWRITE_EXECUTED, "{oops", "2026-09-22 10:00:00")), "p");
        assertEquals(Boolean.TRUE, broken.get("present"));
        assertNull(broken.get("batchTag"), "artifact 不可解析=批号 null 如实呈（不假造已入账）");
    }
    @Test
    void candidateProjection_sameItemLaterWriteOverridesTakeLatest() {
        var c = OptimizationCenterProjection.projectCandidates(List.of(
            ratingEvent("r1", RatingEvent.ACTION_FACT_CANDIDATE, CAND_A, "2026-09-23 09:00:00"),
            ratingEvent("r1", RatingEvent.ACTION_FACT_CANDIDATE,
                CAND_A.replace("20350520", "20360620"), "2026-09-23 10:00:00")));
        assertEquals(1, c.byFinding().size());
        var v = c.byFinding().get("F-aaaa");
        assertEquals("20360620", v.get("suggestedValue"),
            "id 升序=时间序，后写覆盖（多次代查以最近一次为准）");
        assertEquals("2026-09-23 10:00:00", v.get("createdAt"));
        assertEquals(List.of("https://a.example/x"), v.get("urls"));
        assertEquals(0, c.dirtySkipped());
    }

    @Test
    void candidateDirtySkipNullKept() {
        var c = OptimizationCenterProjection.projectCandidates(List.of(
            ratingEvent("r", RatingEvent.ACTION_FACT_CANDIDATE, "{oops", "2026-09-23 09:00:00"),
            ratingEvent("r", RatingEvent.ACTION_FACT_CANDIDATE, "  ", "2026-09-23 09:10:00"),
            ratingEvent("r", RatingEvent.ACTION_FACT_CANDIDATE,
                "{\"findingId\":\"F-bbbb\",\"sectionId\":\"2.1\",\"suggestedValue\":null,\"urls\":[]}",
                "2026-09-23 09:20:00"),
            ratingEvent("r", RatingEvent.ACTION_FACT_CANDIDATE,
                "{\"suggestedValue\":\"x\"}", "2026-09-23 09:30:00"),
            ratingEvent("r", RatingEvent.ACTION_QA_REFRESHED, CAND_A, "2026-09-23 09:40:00")));
        assertEquals(3, c.dirtySkipped(), "不可解析/空白/缺 findingId 三例计数（fail-visible 不静默）");
        assertEquals(1, c.byFinding().size(), "非 FACT_CANDIDATE action 不进投影；仅证据无候选项保留");
        assertNull(c.byFinding().get("F-bbbb").get("suggestedValue"), "无候选=null 如实（面板只展证据）");
        var empty = OptimizationCenterProjection.projectCandidates(null);
        assertTrue(empty.byFinding().isEmpty());
        assertEquals(0, empty.dirtySkipped(), "事件流不可读=空投影（可用性由 candidateEventsAvailable 分呈）");
    }
}
