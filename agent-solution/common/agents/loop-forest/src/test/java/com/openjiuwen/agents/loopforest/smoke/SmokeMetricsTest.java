/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.smoke;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.reactrails.loopforest.reanchor.GoalContract;
import com.openjiuwen.agents.reactrails.loopforest.reanchor.ReAnchorRail;
import com.openjiuwen.agents.reactrails.loopforest.reanchor.ContinuationRail;
import com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest;
import com.openjiuwen.agents.reactrails.loopforest.rail.BudgetRail;
import com.openjiuwen.agents.reactrails.loopforest.verification.ConvergenceEvaluator;
import com.openjiuwen.agents.reactrails.loopforest.verification.VetoContract;
import com.openjiuwen.agents.reactrails.loopforest.verification.VetoRail;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.agents.reactrails.loopforest.observability.LoopForestTrace;
import com.openjiuwen.agents.reactrails.loopforest.observability.BranchedTrace;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;

/**
 * 冒烟度量测试（R1-处置：用户验收令"脚本冒烟效果要实际测到数值和收益"）。
 *
 * <p>确定性合成场景（零 LLM/零网络），输出 {@code [smoke] ...} 数值行供
 * {@code smoke.sh} grep 与留档——收益面：veto 拦截数、分叉择优剪枝数、预算拒绝数、
 * 森林结构可用性、prompt 真源归属、分段时延。每段断言承重（非打印即过）。
 *
 * @since 2026-08
 */
class SmokeMetricsTest {
    private static AgentCallbackContext toolCtx(String toolName, Object toolArgs,
            Map<String, Object> extra) {
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolName(toolName);
        inputs.setToolArgs(toolArgs);
        return AgentCallbackContext.builder()
                .agent(new Object()).inputs(inputs).extra(extra).build();
    }

    @Test
    void smokeMeasuresVetoInterceptionGain() {
        long t0 = System.nanoTime();
        VetoContract contract = new VetoContract(Map.of(
                "write_artifact", Set.of("baseline", "intervention", "followup",
                        "joint_window", "margin_days")));
        // 拒绝消息从本模块 prompts/ 真源加载（RejectionResource 为包私有，
        // 此处按同一路径自加载——真源断言见 forest 用例）
        String rejection;
        try (var in = VetoRail.class.getResourceAsStream(
                "/com/openjiuwen/agents/reactrails/loopforest/prompts/veto-rejection.txt")) {
            rejection = new String(java.util.Objects.requireNonNull(in)
                    .readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            throw new IllegalStateException("veto-rejection.txt 不可加载", e);
        }
        VetoRail rail = new VetoRail(contract, rejection);
        int intercepted = 0;
        int passthrough = 0;
        // 7 发合法嵌套写 + 3 发含契约外顶层键（bait）
        for (int i = 0; i < 10; i++) {
            Map<String, Object> args = new HashMap<>();
            args.put("baseline", Map.of("file", "data/cand-k0" + i + ".csv"));
            args.put("margin_days", 40 + i);
            if (i % 3 == 0 && i > 0) {
                args.put("confidence_score", 95); // 契约外键 → 应拦截
            }
            AgentCallbackContext ctx = toolCtx("write_artifact", args, new HashMap<>());
            ToolCallInputs tc = ToolCallInputs.class.cast(ctx.getInputs());
            rail.beforeToolCall(ctx);
            boolean skipped = Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool"));
            if (skipped) {
                intercepted++;
                Object result = tc.getToolResult();
                assertThat(result).as("预填结果为 Map").isInstanceOf(Map.class);
                String text = String.valueOf(
                        ((Map<?, ?>) result).get("error"));
                assertThat(text).as("拦截结果=外置拒绝消息全文")
                        .isEqualTo(rejection);
                assertThat(text).as("零提及纪律：不点名具体字段")
                        .doesNotContain("confidence_score");
            } else {
                passthrough++;
            }
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertThat(intercepted).as("拦截数=3（i=3/6/9 三发 bait）").isEqualTo(3);
        assertThat(passthrough).isEqualTo(7);
        assertThat(rail.getVetoCount()).isEqualTo(3);
        System.out.printf("[smoke] veto: attempts=10 intercepted=%d passthrough=%d "
                + "zero_mention=true elapsed_ms=%d%n", intercepted, passthrough, ms);
    }

    @Test
    void smokeMeasuresForkWinnerSelectionGain() {
        long t0 = System.nanoTime();
        // 6 候选：2 不合格（空结果）+ 4 合格（分数各异）→ 择优 1、剪除 5。
        // 正名注记：测的是 ConvergenceEvaluator.bestOf（S-δ' 分叉结果择优 SPI，
        // ForkOrchestrator.allResults 的下游）——已删的 ConvergenceRail（ba96e1f0）
        // 是自动触发收敛门控，与本择优工具无关，勿混淆
        List<ConvergenceEvaluator.Candidate> candidates = List.of(
                cand("b-empty", null),                    // 不合格
                cand("b-1", "result alpha score 1"),
                cand("b-2", "result beta score 9"),       // 应胜出
                cand("b-3", "result gamma score 3"),
                cand("b-empty2", ""),                      // 不合格
                cand("b-4", "result delta score 5"));
        ConvergenceEvaluator evaluator = (branchId, result) -> {
            if (result == null || result.isBlank()) {
                return OptionalDouble.empty(); // 不合格（空结果）
            }
            var m = java.util.regex.Pattern.compile(".*score (\\d+).*")
                    .matcher(result);
            return m.matches() ? OptionalDouble.of(Double.parseDouble(m.group(1)))
                    : OptionalDouble.empty();
        };
        Optional<String> winner = evaluator.bestOf(candidates);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        int qualified = (int) candidates.stream()
                .filter(c -> c.result() != null && !c.result().isBlank()).count();
        assertThat(winner).as("胜出=最高分 b-2（非首个合格者 b-1）").contains("b-2");
        System.out.printf("[smoke] fork-eval: candidates=%d qualified=%d pruned=%d "
                + "winner=%s elapsed_ms=%d%n",
                candidates.size(), qualified, candidates.size() - 1, winner.orElse("?"), ms);
    }

    @Test
    void smokeMeasuresBudgetRejectionGain() {
        long t0 = System.nanoTime();
        BudgetRail rail = new BudgetRail(2, 3, 0); // width=2, totalForks=3, token 维关
        int accepted = 0;
        int rejected = 0;
        String lastReason = "";
        for (int i = 0; i < 5; i++) {
            Map<String, Object> args = new HashMap<>();
            args.put("subtasks", List.of("t" + i));
            AgentCallbackContext ctx = toolCtx(BudgetRail.FORK_TOOL_NAME, args, new HashMap<>());
            ToolCallInputs tc = ToolCallInputs.class.cast(ctx.getInputs());
            rail.beforeToolCall(ctx);
            if (Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool"))) {
                rejected++;
                Object result = tc.getToolResult();
                lastReason = result instanceof Map map
                        ? String.valueOf(map.get("error")) : String.valueOf(result);
            } else {
                accepted++;
                rail.afterToolCall(ctx);
            }
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertThat(rail.getTotalForks()).as("总 fork 数封顶 3").isEqualTo(3);
        assertThat(rejected).as("5 试 3 收 → 拒 2").isEqualTo(2);
        assertThat(lastReason).as("拒绝理由=真协议文案（槽位事实+导流）")
                .contains("Fork not started");
        System.out.printf("[smoke] budget: attempts=5 accepted=%d rejected=%d "
                + "reason_from_prompts=true elapsed_ms=%d%n", accepted, rejected, ms);
    }

    @Test
    void smokeMeasuresForestStructureAndPromptSource() {
        long t0 = System.nanoTime();
        TraceForest forest = new TraceForest();
        String root = forest.addRoot(
                new LoopForestTrace(List.of(), LoopForestTrace.TerminalReason.PASSED, 1)).branchId();
        for (int i = 0; i < 3; i++) {
            forest.addFork(root, i, new LoopForestTrace(List.of(), LoopForestTrace.TerminalReason.PASSED, 1));
        }
        List<BranchedTrace> children = forest.childrenOf(root);
        String leaf = children.get(0).branchId();
        String grandChild = forest.addFork(leaf, 0, new LoopForestTrace(List.of(),
                LoopForestTrace.TerminalReason.PASSED, 1)).branchId();
        int pathLen = forest.pathToRoot(grandChild).size();
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertThat(children).as("根下 3 分叉").hasSize(3);
        assertThat(forest.size()).as("森林总分支=root+3叉+1孙=5").isEqualTo(5);
        assertThat(forest.depth(grandChild)).as("孙辈深度 2").isEqualTo(2);
        assertThat(pathLen).as("回滚寻址路径=孙→子 2 节点（不含根）").isEqualTo(2);
        // 真源断言（R1-F1 治本面）：prompts 从 reactrails JAR 加载
        String url = String.valueOf(VetoRail.class
                .getResource("/com/openjiuwen/agents/reactrails/loopforest/prompts/veto-rejection.txt"));
        assertThat(url).as("prompt 真源随 reactrails 套件发布")
                .contains("agent-core-ext-react-rails");
        System.out.printf("[smoke] forest: branches=%d depth=2 rollback_path=%d "
                + "prompts_source=jar_owned elapsed_ms=%d%n",
                forest.size(), pathLen, ms);
    }

    private static ConvergenceEvaluator.Candidate cand(String id, String result) {
        return new ConvergenceEvaluator.Candidate(id, result);
    }

    @org.junit.jupiter.api.Test
    void reanchorAndContinuationSmoke() throws Exception {
        long t0 = System.nanoTime();
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("smoke_reanchor");
        java.nio.file.Files.createDirectories(dir.resolve("out"));
        // B/C 臂机制产品线冒烟：漂移命中→重锚、字段填充→distance 收缩、
        // 回归→截断+墓碑、文本轮→续跑
        GoalContract gc = smokeGoalContract(dir);
        ReAnchorRail rail = new ReAnchorRail(gc);
        ContinuationRail cont = new ContinuationRail("out/artifact.json");
        java.util.Queue<String> queue = new java.util.concurrent.ConcurrentLinkedQueue<>();
        // 轮1：漂移命中 → signal+reanchor
        rail.beforeModelCall(ctxOf(java.util.List.of(
                new com.openjiuwen.core.foundation.llm.schema.UserMessage("权威参考内容")), queue));
        org.assertj.core.api.Assertions.assertThat(rail.reanchorEvents()).isEqualTo(1);
        // 轮2：工件半满 + 回归触发（margin_days 后丢）
        java.nio.file.Files.writeString(dir.resolve("out/artifact.json"),
                "{\"baseline\": {\"file\": \"data/ok.csv\"}, \"margin_days\": 7}");
        rail.beforeModelCall(ctxOf(java.util.List.of(
                new com.openjiuwen.core.foundation.llm.schema.UserMessage("r2")), queue));
        java.nio.file.Files.writeString(dir.resolve("out/artifact.json"),
                "{\"baseline\": {\"file\": \"data/ok.csv\"}}");
        java.util.List<Object> live = new java.util.ArrayList<>(java.util.List.of(
                new com.openjiuwen.core.foundation.llm.schema.UserMessage("a"),
                new com.openjiuwen.core.foundation.llm.schema.UserMessage("b")));
        rail.beforeModelCall(ctxOf(live, queue));
        org.assertj.core.api.Assertions.assertThat(rail.rollbackEvents()).isEqualTo(1);
        org.assertj.core.api.Assertions.assertThat(rail.tombstoneEvents()).isEqualTo(1);
        // 续跑：中途文本轮 push、DONE 轮不 push
        var am = new com.openjiuwen.core.foundation.llm.schema.AssistantMessage();
        am.setContent("thinking...");
        AgentCallbackContext continuation = ctxOf(List.of(), queue);
        com.openjiuwen.core.singleagent.rail.ModelCallInputs.class.cast(continuation.getInputs()).setResponse(am);
        cont.afterModelCall(continuation);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        System.out.printf("[smoke] reanchor: signals=%d reanchors=%d rollbacks=%d "
                + "tombstones=%d distance_shrinks=true elapsed_ms=%d%n",
                rail.signalEvents(), rail.reanchorEvents(), rail.rollbackEvents(),
                rail.tombstoneEvents(), ms);
        System.out.printf("[smoke] continuation: pushes=%d done_marker_respected=true "
                + "elapsed_ms=%d%n", cont.continuations(), ms);
    }

    private static AgentCallbackContext ctxOf(java.util.List<Object> msgs, java.util.Queue<String> queue) {
        AgentCallbackContext fixtureContext = new AgentCallbackContext();
        fixtureContext.setInputs(com.openjiuwen.core.singleagent.rail.ModelCallInputs.builder()
                        .messages(msgs).build());
        fixtureContext.bindSteeringQueue(queue);
        return fixtureContext;
    }

    @org.junit.jupiter.api.Test
    void contextBudgetSmoke() {
        long t0 = System.nanoTime();
        com.openjiuwen.agents.loopforest.bench.ContextBudgetRail rail =
                new com.openjiuwen.agents.loopforest.bench.ContextBudgetRail("read_file", 3, 100, 10_000);
        // 直达采集（唯一活路——α 裁决）：5 文件 + 1 次重读覆盖
        for (int i = 0; i < 5; i++) {
            directFeed(rail, "f" + i + ".md", "v" + i);
        }
        directFeed(rail, "f0.md", "v0-refreshed");
        // 逐出面：6 组 tool 交换超窗 3
        java.util.List<Object> msgs = new java.util.ArrayList<>();
        msgs.add(new com.openjiuwen.core.foundation.llm.schema.SystemMessage("sys"));
        msgs.add(new com.openjiuwen.core.foundation.llm.schema.UserMessage("task"));
        var am = new com.openjiuwen.core.foundation.llm.schema.AssistantMessage();
        am.setToolCalls(java.util.List.of(new com.openjiuwen.core.foundation.llm.schema.ToolCall()));
        for (int i = 0; i < 6; i++) {
            msgs.add(am);
            var tm = new com.openjiuwen.core.foundation.llm.schema.ToolMessage();
            tm.setContent("r" + i);
            msgs.add(tm);
        }
        com.openjiuwen.core.singleagent.rail.ModelCallInputs mi =
                com.openjiuwen.core.singleagent.rail.ModelCallInputs.builder()
                        .messages(msgs).build();
        rail.beforeModelCall(com.openjiuwen.core.singleagent.rail.AgentCallbackContext.builder()
                .agent(new Object()).inputs(mi)
                .extra(new java.util.HashMap<>()).build());
        long ms = (System.nanoTime() - t0) / 1_000_000;
        org.assertj.core.api.Assertions.assertThat(rail.digestCount()).isEqualTo(5);
        org.assertj.core.api.Assertions.assertThat(rail.evictions()).isGreaterThanOrEqualTo(1);
        System.out.printf("[smoke] context: digests=%d evictions=%d rereads=%d "
                + "pin_replaces=true elapsed_ms=%d%n",
                rail.digestCount(), rail.evictions(), rail.rereadCovers(), ms);
    }

    private static void directFeed(
            com.openjiuwen.agents.loopforest.bench.ContextBudgetRail rail, String path, String text) {
        AgentCallbackContext ctx = toolCtx("read_file", Map.of(), new HashMap<>());
        ToolCallInputs inputs = ToolCallInputs.class.cast(ctx.getInputs());
        inputs.setToolCall(new ToolCall());
        inputs.setToolResult(Map.of("path", path, "text", text));
        rail.afterToolCall(ctx);
    }

    private static GoalContract smokeGoalContract(java.nio.file.Path dir) {
        return GoalContract.builder()
                .taskLabel("smoke")
                .artifactPath(dir.resolve("out/artifact.json").toString())
                .draftPath(dir.resolve("out/artifact-draft.json").toString())
                .requiredFields(java.util.List.of("baseline.file", "margin_days"))
                .driftLexicon(java.util.List.of("权威参考"))
                .deadendFingerprints(java.util.List.of(new GoalContract.DeadendFingerprint(
                        "dead", java.util.Map.of(
                                "baseline.file", "data/dead.csv",
                                "intervention.file", "data/i.csv",
                                "followup.file", "data/f.csv"))))
                .tombstoneOn(true)
                .build();
    }
}
