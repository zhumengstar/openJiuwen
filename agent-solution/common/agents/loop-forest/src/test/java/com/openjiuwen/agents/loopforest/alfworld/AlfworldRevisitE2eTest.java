/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.alfworld;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.modelclients.DefaultModelClientFactories;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * RevisitBench LLM e2e（on/off 对照格）——worldFingerprint 防重走的
 * 行为差分装置（prereg：revisit-prereg.md，判定线冻结于跑批前）。
 *
 * <p><b>机制层 vs 测量层分离</b>：机制=on 格挂
 * {@link WorldSignatureRail}（off 格不挂——唯一差异）；测量=e2e 侧从
 * 工具日志统一计算两格的重访率与浪费率——与 AgentErrorBench 离线
 * 脚本同口径（52.13%/31.90% 的可比性）。
 *
 * <p>遗忘条件（诱因①，两格相同）：引擎窗 20/8（保留最近 8 步）——
 * 重访历史滑出窗口后模型自然看不见（与采集协议滑窗同构）。
 *
 * <p>软失败（批跑纪律）：单 episode 异常记录后继续，不吞发；装置
 * 断言=无吞发 + 至少一 episode 有工具步（装置存活）。
 *
 * <p>Env-gated：DEEPSEEK_API_KEY/BASE_URL + GLH_GAME_DIR（staged
 * 任务目录）+ 桥可启动。GLH_SIGNATURE=off 对照格；GLH_EPISODES
 * （默认 3）；GLH_RUNS（默认 1）；GLH_PYTHON（默认 python3）。
 *
 * @since 2026-09
 */
class AlfworldRevisitE2eTest {
    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(
                    AlfworldRevisitE2eTest.class.getName());

    /** 看门狗定时池（G.CON.12——显式单线程调度池，默认工厂零裸线程）。 */
    private static final java.util.concurrent.ScheduledExecutorService
            WATCHDOG_POOL = new java.util.concurrent
            .ScheduledThreadPoolExecutor(1);

    /** 单 episode 步上限（与 ALFWorld 惯例及失败轨迹均值匹配）。 */
    private static final int MAX_STEPS = 40;

    @Test
    void revisitOnOffDifferential() {
        Assumptions.assumeTrue(notBlank(System.getenv("DEEPSEEK_API_KEY"))
                && notBlank(System.getenv("DEEPSEEK_BASE_URL"))
                && notBlank(System.getenv("GLH_GAME_DIR")),
                "env-gated（模型端点 + staged 任务目录）");
        boolean signatureOff = "off".equalsIgnoreCase(
                System.getenv().getOrDefault("GLH_SIGNATURE", "on"));
        int episodes = Integer.parseInt(
                System.getenv().getOrDefault("GLH_EPISODES", "3"));
        int runs = Integer.parseInt(
                System.getenv().getOrDefault("GLH_RUNS", "1"));
        List<EpisodeOutcome> outcomes = new ArrayList<>();
        int planned = 0;
        AlfworldBridge bridge;
        try {
            bridge = spawnBridge();
        } catch (IOException e) {
            Assumptions.assumeTrue(false,
                    "bridge unavailable: " + e.getMessage());
            return;
        }
        planned = runs * Math.min(episodes, bridge.games().size());
        LOG.info("[rbgames] " + bridge.games());
        try {
            for (int r = 1; r <= runs; r++) {
                for (int e = 0; e < Math.min(episodes,
                        bridge.games().size()); e++) {
                    // v5：桥死重建（看门狗击杀/JVM 外死亡后自动接续——
                    // 重启后游戏序列归零，配对以 reset 回执的 game 字段为准）
                    if (!bridge.isAlive()) {
                        LOG.warning("[rbprobe] bridge dead, respawning");
                        bridge = spawnBridgeQuietly(bridge);
                    }
                    try {
                        outcomes.add(runEpisode(bridge, e, r, signatureOff));
                    } catch (Exception | AssertionError ex) {
                        logJson(episodeBase(r, e, signatureOff)
                                + ",\"state\":\"ERROR\",\"error\":\""
                                + safe(String.valueOf(ex)) + "\"");
                        outcomes.add(EpisodeOutcome.error(r, e));
                    }
                }
            }
        } finally {
            bridge.close();
            // 非守护池收尾：清除 pending 看门狗任务，防 JVM 退出悬挂
            WATCHDOG_POOL.shutdownNow();
        }
        assertThat(outcomes.size()).as("无吞发").isEqualTo(planned);
        assertThat(outcomes.stream().filter(o -> o.toolSteps > 0).count())
                .as("至少一 episode 有工具步（装置存活）").isGreaterThan(0);
        logSummary(signatureOff, outcomes);
    }

    /**
     * 单 episode：reset → rail 初始化（on 格）→ agent 循环 → 指标落盘。
     *
     * @param bridge 桥
     * @param gameIdx 任务序号
     * @param run 发次
     * @param signatureOff 对照格
     * @return episode 结果
     * @throws Exception 模型/桥失败（软失败记账）
     */
    private EpisodeOutcome runEpisode(final AlfworldBridge bridge,
            final int gameIdx, final int run, final boolean signatureOff)
            throws Exception {
        String episodeId = bridge.games().get(gameIdx);
        String initialObs = bridge.reset(gameIdx);
        String game = bridge.lastGame();
        java.util.concurrent.ScheduledFuture<?> watchdog =
                armWatchdog(bridge);
        // 装置 v2 断言（reset 后验证的 e2e 侧防线）：初始观测必须带
        // 任务行——stale reset（旧局末尾观测）不得进入 episode
        if (!initialObs.contains("Your task is to:")) {
            throw new IllegalStateException("stale reset (no task line): "
                    + initialObs.substring(0, Math.min(80,
                            initialObs.length())));
        }
        AlfworldEnvActTool tool = new AlfworldEnvActTool(bridge);
        WorldSignatureRail rail = signatureOff ? null
                : new WorldSignatureRail(episodeId);
        if (rail != null) {
            rail.initialize(initialObs);
        }
        ReActAgent agent = buildAgent(tool, rail, safeName(episodeId));
        long t0 = System.currentTimeMillis();
        // 空 session 修复（E1 R3 同款教训）：invoke(prompt, null) 触发
        // context_engine "Save context failed, session cannot be None"
        agent.invoke(taskPrompt(initialObs), minimalSession());
        watchdog.cancel(false);
        long elapsed = (System.currentTimeMillis() - t0) / 1000;
        AlfworldEnvActTool.StepOutcome last = tool.lastResult();
        boolean won = last != null && last.won();
        int toolSteps = last == null ? 0 : last.steps();
        // prereg §四：全错 episode（桥中途死亡、模型对 error 空转）=
        // 基础设施失败非行为数据——记 ERROR 不入指标分母
        boolean infraFailure = isInfraFailure(tool.attemptCount(),
                toolSteps, tool.errorCount());
        double revisit = revisitRate(tool.obsLog());
        double wasted = wastedRate(tool.actionLog(), tool.obsLog());
        logJson(episodeBase(run, gameIdx, signatureOff)
                + ",\"game\":\"" + game.substring(game.lastIndexOf('/') + 1,
                        game.length()) + "\""
                + ",\"state\":\"" + (infraFailure ? "ERROR" : "DONE")
                + (infraFailure ? "\",\"error\":\"env all-error episode\"," : "\"")
                + ",\"won\":" + won
                + ",\"toolSteps\":" + toolSteps
                + ",\"revisit\":" + fmt(revisit)
                + ",\"wasted\":" + fmt(wasted)
                + ",\"deadends\":" + (rail == null ? -1
                        : rail.deadendFingerprints().size())
                + ",\"rejections\":" + (rail == null ? -1
                        : rail.rejectionCount())
                + ",\"quota_exhausted\":" + (rail == null ? -1
                        : rail.quotaExhaustCount())
                + ",\"redirect_followed\":" + (rail == null ? -1
                        : rail.redirectFollowCount())
                + ",\"elapsed_s\":" + elapsed);
        return infraFailure ? EpisodeOutcome.error(run, gameIdx)
                : new EpisodeOutcome(run, gameIdx, won, toolSteps,
                        revisit, wasted, elapsed);
    }

    private AlfworldBridge spawnBridge() throws IOException {
        return new AlfworldBridge(
                java.nio.file.Path.of(System.getenv().getOrDefault(
                        "GLH_PYTHON", "python3")),
                java.nio.file.Path.of(
                        "src/test/resources/alfworld/bridge/alfworld_bridge.py"),
                java.nio.file.Path.of(System.getenv("GLH_GAME_DIR")));
    }

    private AlfworldBridge spawnBridgeQuietly(final AlfworldBridge dead) {
        dead.close();
        try {
            AlfworldBridge fresh = spawnBridge();
            LOG.info("[rbgames] respawned " + fresh.games().size() + " games");
            return fresh;
        } catch (IOException e2) {
            throw new IllegalStateException("bridge respawn failed", e2);
        }
    }

    /**
     * episode 看门狗（v5）：25 分钟未完成即击杀桥进程——阻塞中的
     * 桥调用以 IOException 软失败记 ERROR，后续 episode 重建桥接续。
     * G.CON.10/12：ScheduledFuture.cancel 协作取消——显式调度池，
     * 无裸线程无 interrupt。
     *
     * @param bridge 本 episode 的桥
     * @return 已武装的看门狗任务（正常完成时 cancel 取消）
     */
    private static java.util.concurrent.ScheduledFuture<?> armWatchdog(
            final AlfworldBridge bridge) {
        return WATCHDOG_POOL.schedule(() -> {
            java.util.logging.Logger.getLogger(
                    AlfworldRevisitE2eTest.class.getName())
                    .warning("[rbprobe] watchdog fired, killing bridge");
            bridge.close();
        }, 25, java.util.concurrent.TimeUnit.MINUTES);
    }

    /**
     * 引擎窗配置（BC 矩阵，prereg §十一）。
     *
     * <p>GLH_WINDOW=full → (200, 100)：窗口轮数超任务实际轮数——
     * 全上下文基线（B 格），测截肢代价。默认 (20, 8)：v5 装置的
     * 遗忘条件（A/C 格对照组须与历史可比）。
     *
     * @return [maxContext, window] 二元组
     */
    static int[] engineWindow() {
        if ("full".equalsIgnoreCase(System.getenv().getOrDefault(
                "GLH_WINDOW", "crop"))) {
            // R1 B1 修复：windowRound=0 被引擎校验拒（>0 必须）——
            // "全上下文"用 (200, 100) 表达：窗口轮数远超 40 步任务的
            // 实际轮数（含并行工具消息 ≈ 数百条 < maxContext 200 条
            // 上限内的最近 100 轮全覆盖）→ 事实上的不裁除
            return new int[] {200, 100};
        }
        return new int[] {20, 8};
    }

    /**
     * 最小会话（一次性、无状态面——bench 不消费 session 状态）。
     *
     * @return 会话
     */
    private static AgentSessionApi minimalSession() {
        return AgentSession.createAgentSession("revisit-" + System.nanoTime(), Map.of(), null);
    }

    /**
     * 装配 episode agent：env_act 唯一工具面 + 可选 rail + 引擎窗
     * 20/8（遗忘条件，两格相同）+ 超时装饰器。
     *
     * @param tool 环境工具
     * @param rail 签名 rail（off 格 null）
     * @param name agent 名
     * @return 装配好的 agent
     */
    private ReActAgent buildAgent(final AlfworldEnvActTool tool,
            final WorldSignatureRail rail, final String name) {
        ReActAgent agent = new ReActAgent(
                AgentCard.builder().name(name).build());
        if (agent.getConfig() instanceof ReActAgentConfig cfg) {
            cfg.configureMaxIterations(MAX_STEPS);
            int[] win = engineWindow();
            cfg.configureContextEngine(win[0], win[1], false);
            rebindEngine(agent, cfg);
        }
        wireModel(agent);
        agent.getAbilityManager().add(tool.getCard());
        var rm = com.openjiuwen.core.runner.Runner.resourceMgr();
        rm.removeTool("env_act", null,
                com.openjiuwen.core.runner.base.TagMatchStrategy.ANY, true);
        rm.addTool(tool, agent.getCard().getId());
        if (rail != null) {
            agent.registerRail(rail);
        }
        return agent;
    }

    private void wireModel(final ReActAgent agent) {
        DefaultModelClientFactories.ensureRegistered();
        ModelClientConfig cli = ModelClientConfig.builder()
                .clientId("revisit-" + System.nanoTime())
                .clientProvider("OpenAI")
                .apiKey(System.getenv("DEEPSEEK_API_KEY"))
                .apiBase(System.getenv("DEEPSEEK_BASE_URL"))
                .timeout(600).verifySsl(true).build();
        ModelRequestConfig req = ModelRequestConfig.builder()
                .modelName(System.getenv().getOrDefault("GLH_MODEL",
                        "deepseek-v4-flash"))
                .temperature(0.2).topP(0.95).maxTokens(4000).build();
        agent.setLlm(new com.openjiuwen.agents.reactrails.enforcing
                .CallTimeoutModel(new com.openjiuwen.agents.reactrails.enforcing
                .ToolCallingEnforcingModel(cli, req)));
    }

    /**
     * 引擎 rebind（构造后 configureContextEngine 才生效——T2 陷阱修复
     * 同款反射路径）。
     *
     * @param agent 宿主
     * @param cfg 配置
     */
    private static void rebindEngine(final ReActAgent agent,
            final ReActAgentConfig cfg) {
        try {
            java.lang.reflect.Field f = ReActAgent.class
                    .getDeclaredField("contextEngine");
            f.setAccessible(true);
            f.set(agent, new com.openjiuwen.core.context.ContextEngine(
                    cfg.getContextEngineConfig()));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("engine rebind failed", e);
        }
    }

    /**
     * 全错 episode 判定（prereg §四：桥故障不入指标分母；blank-action
     * 等模型畸形输入不算 infra——那是行为数据）。B7 修复：旧版
     * `steps > 0 && errors == steps` 在全错局（steps=0，全是 error）
     * 恒 false——桥第 1 步就死时模型对 error 空转到 maxIterations，
     * steps 永不递增。改用 attempts（含失败）作分母真源。
     *
     * <p>旧版另有<b>假阳性方向</b>（R2-3）：k 成 k 错局（steps=k>0，
     * errors=k）旧判 true——有产出的混合局被误杀为 infra、静默踢出
     * 分母。历史批 diff 归档时需注意旧分母不含此类局。
     *
     * @param attempts 总尝试次数（含成功与失败）
     * @param toolSteps 成功执行的步数
     * @param errorCount 环境 IOException 次数
     * @return true=基础设施失败
     */
    static boolean isInfraFailure(final int attempts, final int toolSteps,
            final int errorCount) {
        return attempts > 0 && toolSteps == 0 && errorCount == attempts;
    }

    /**
     * 观测重访率（离线脚本同口径：1 - distinct(obs)/n）。
     *
     * @param obs 观测日志
     * @return 重访率
     */
    static double revisitRate(final List<String> obs) {
        if (obs.isEmpty()) {
            return 0.0;
        }
        return 1.0 - obs.stream().distinct().count() / (double) obs.size();
    }

    /**
     * 决策锚浪费率（离线脚本同口径：(前观测, 动作) 对的多余重复步/n）。
     *
     * @param actions 动作日志
     * @param obs 观测日志
     * @return 浪费率
     */
    static double wastedRate(final List<String> actions,
            final List<String> obs) {
        Map<List<String>, Integer> pairs = new HashMap<>();
        String prev = null;
        int wasted = 0;
        for (int i = 0; i < actions.size(); i++) {
            if (prev != null) {
                List<String> key = List.of(prev, actions.get(i));
                int seen = pairs.getOrDefault(key, 0);
                if (seen > 0) {
                    wasted++;
                }
                pairs.put(key, seen + 1);
            }
            prev = obs.get(i);
        }
        return actions.isEmpty() ? 0.0 : wasted / (double) actions.size();
    }

    private static String taskPrompt(final String initialObs) {
        return "You are an agent in a household simulator (ALFWorld). "
                + "Complete the task stated in the observation by calling "
                + "the env_act tool with one action at a time.\n\n"
                + "Command families: go to <receptacle>, open/close "
                + "<receptacle>, take <object> from <receptacle>, put "
                + "<object> in/on <receptacle>, use <object>, heat/cool/"
                + "slice via microwave/fridge/toaster, look, inventory.\n\n"
                + "Current observation:\n" + initialObs + "\n\n"
                + "Act step by step until the task is done. "
                + "When done, reply DONE.";
    }

    private static String episodeBase(final int run, final int gameIdx,
            final boolean signatureOff) {
        return "{\"run\":" + run + ",\"episode\":" + gameIdx
                + ",\"signature\":\"" + (signatureOff ? "off" : "on") + "\"";
    }

    private void logJson(final String fields) {
        LOG.info("[rbjson] " + fields + "}");
    }

    private void logSummary(final boolean signatureOff,
            final List<EpisodeOutcome> outcomes) {
        List<EpisodeOutcome> done = outcomes.stream()
                .filter(o -> o.toolSteps > 0).toList();
        LOG.info("[rbsummary] {\"signature\":\""
                + (signatureOff ? "off" : "on") + "\""
                + ",\"episodes\":" + outcomes.size()
                + ",\"errors\":" + outcomes.stream()
                        .filter(o -> o.toolSteps < 0).count()
                + ",\"won\":" + done.stream().filter(o -> o.won).count()
                + ",\"mean_steps\":" + fmt(done.stream()
                        .mapToInt(o -> o.toolSteps).average().orElse(0))
                + ",\"mean_revisit\":" + fmt(done.stream()
                        .mapToDouble(o -> o.revisit).average().orElse(0))
                + ",\"mean_wasted\":" + fmt(done.stream()
                        .mapToDouble(o -> o.wasted).average().orElse(0))
                + "}");
    }

    /**
     * agent 名（游戏路径压缩——AgentCard 名可读性）。
     *
     * @param episodeId 游戏（任务目录）路径
     * @return 短名
     */
    private static String safeName(final String episodeId) {
        String name = episodeId.substring(
                Math.max(0, episodeId.lastIndexOf('/',
                        episodeId.length() - 20)) + 1);
        return name.replaceAll("[^A-Za-z0-9_-]", "-")
                .substring(0, Math.min(40, name.length()));
    }

    private static String fmt(final double v) {
        return String.format(Locale.ROOT, "%.3f", v);
    }

    private static String safe(final String s) {
        String clean = s.replace("\\", " ").replace("\"", "'")
                .replace("\n", " ");
        return clean.substring(0, Math.min(140, clean.length()));
    }

    private static boolean notBlank(final String v) {
        return v != null && !v.isBlank();
    }

    /**
     * episode 结果（软失败记账——ERROR 发 toolSteps=-1）。
     *
     * @param run 发次
     * @param episode 任务序号
     * @param won 成败
     * @param toolSteps 工具步数（-1=ERROR）
     * @param revisit 重访率
     * @param wasted 浪费率
     * @param elapsed 耗时秒
     */
    private record EpisodeOutcome(int run, int episode, boolean won,
            int toolSteps, double revisit, double wasted, long elapsed) {
        static EpisodeOutcome error(final int run, final int episode) {
            return new EpisodeOutcome(run, episode, false, -1, 0, 0, 0);
        }
    }
}