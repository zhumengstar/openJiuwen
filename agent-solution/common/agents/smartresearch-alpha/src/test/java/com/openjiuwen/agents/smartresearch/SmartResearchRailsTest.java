/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.reactrails.enforcing.CallTimeoutModel;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * SmartResearchRails 单测（逻辑面无锁则 mutation-RED 无靶）。覆盖四个 rail（归档 WfdPinRail + 三道执法门）的判定逻辑与状态转换。
 */
// 装配用例改动**进程级** ResourceMgr 工具表（见 SmartResearchBridge 边界注释）：若 JUnit 并行被打开，
// 本类用例会互相摘掉对方注册的工具而炸（实测 -Djunit.jupiter.execution.parallel.enabled=true 下 1 error）。
// 与 S2X3 e2e 同款保险，把「顺序执行」的前提写进代码。
@Execution(ExecutionMode.SAME_THREAD)
// 进程级共享状态（LoopForestSuite.install → ResourceMgr 工具表）：@ResourceLock 在同一 JVM 内**跨类**互斥（JUnit 原生，
// 6.0.1），@Execution(SAME_THREAD) 只管本类内部——runner 分两次 mvn -Dtest= 仍是最外层保证，这里是脱离 runner 直接 mvn test 时的结构性防线。
@ResourceLock("smartresearch.process-global-tool-registry")
class SmartResearchRailsTest {
    private static ToolCallInputs toolInputs(String name, Object args) {
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolName(name);
        inputs.setToolArgs(args);
        return inputs;
    }

    private static AgentCallbackContext ctx(final ToolCallInputs inputs) {
        return ctx(inputs, new AgentCallbackContext());
    }

    private static AgentCallbackContext ctx(final ToolCallInputs inputs, final AgentCallbackContext extra) {
        extra.setInputs(inputs);
        return extra;
    }

    private static ToolCallInputs wsDone(final String resultText) {
        ToolCallInputs fixtureTool = toolInputs(SmartResearchBridge.SEARCH_TOOL_ID, Map.of("query", "test"));
        fixtureTool.setToolResult(Map.of("query", "test", "result", resultText));
        return fixtureTool;
    }

    /**
     * 捕获 {@code SmartResearchRails} 日志器在 action 期间落下的全部行——事件行
     * （{@code [srveto]} / {@code [srpin]}）承重断言共用的取证口径。
     *
     * @param action 被观测的动作
     * @return 期间落下的日志消息（按序）
     */
    private static java.util.List<String> captureRailsLog(final Runnable action) {
        java.util.List<String> lines = new java.util.ArrayList<>();
        java.util.logging.Logger logger =
                java.util.logging.Logger.getLogger(SmartResearchRails.class.getName());
        java.util.logging.Handler capture = new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord r) {
                lines.add(r.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(capture);
        try {
            action.run();
        } finally {
            logger.removeHandler(capture);
        }
        return lines;
    }

    /**
     * WfdPinRail 归档 URL（从搜索结果提取+归一）。
     */
    @Test
    void pinCollectsAndNormalizesUrls() {
        SmartResearchRails.WfdPinRail pin = new SmartResearchRails.WfdPinRail();
        pin.afterToolCall(ctx(wsDone(
                "[1] ARM history (https://a.example.com/x)\n"
                + "[2] RISC-V — https://b.example.com/y。")));
        pin.afterToolCall(ctx(wsDone("cached https://a.example.com/x")));
        assertThat(pin.urls()).containsExactlyInAnyOrder(
                "https://a.example.com/x", "https://b.example.com/y");
    }

    /**
     * CitationVeto：附录含未归档 URL 时拒；全归档时放行。
     */
    @Test
    void vetoRejectsUnarchivedAppendixUrls() {
        SmartResearchRails.WfdPinRail pin = new SmartResearchRails.WfdPinRail();
        pin.afterToolCall(ctx(wsDone("https://real.example.com/a")));
        SmartResearchRails.ResearchCitationVeto veto =
                new SmartResearchRails.ResearchCitationVeto(pin, "out/rpt1.md");
        ToolCallInputs bad = toolInputs(SmartResearchBridge.WRITE_TOOL_ID, Map.of("path", "out/rpt1.md", "content",
                        "## 附录\n[1] x — https://fake.example.org/f\n"));
        AgentCallbackContext extra = new AgentCallbackContext();
        veto.beforeToolCall(ctx(bad, extra));
        assertThat(extra.getExtra().get("_skip_tool")).as("伪造 URL 必拒").isEqualTo(true);
        assertThat(veto.rejections()).isEqualTo(1);

        ToolCallInputs good = toolInputs(SmartResearchBridge.WRITE_TOOL_ID, Map.of("path", "out/rpt1.md", "content",
                        "## 附录\n[1] x — https://real.example.com/a\n"));
        AgentCallbackContext extra2 = new AgentCallbackContext();
        veto.beforeToolCall(ctx(good, extra2));
        assertThat(extra2.getExtra().get("_skip_tool")).as("归档齐全放行").isNull();
    }

    /**
     * Veto 逃生门：连续拒 3 次后放行（escape 路径）。
     */
    @Test
    void vetoEscapeDoorAfterThreeRejections() {
        SmartResearchRails.WfdPinRail pin = new SmartResearchRails.WfdPinRail();
        SmartResearchRails.ResearchCitationVeto veto =
                new SmartResearchRails.ResearchCitationVeto(pin, "out/rpt1.md");
        for (int i = 1; i <= 3; i++) {
            AgentCallbackContext extra = new AgentCallbackContext();
            veto.beforeToolCall(ctx(toolInputs(SmartResearchBridge.WRITE_TOOL_ID, Map.of("path",
                    "out/rpt1.md", "content",
                            "## 附录\n[1] — https://fake.example.org/f\n")), extra));
            if (i <= 2) {
                assertThat(extra.getExtra().get("_skip_tool")).as("第" + i + "次拒").isEqualTo(true);
            } else {
                assertThat(extra.getExtra().get("_skip_tool")).as("第3次逃生放行").isNull();
            }
        }
        assertThat(veto.escaped()).isTrue();
        assertThat(veto.rejections()).isEqualTo(3);
    }

    /**
     * normalizeUrl 纯函数：全角尾标点 / 双重编码 / 裸尾 / 中段标点保留 / 括号平衡 / 坏转义容错。
     */
    @Test
    void normalizeUrlHandlesVariants() {
        assertThat(SmartResearchRails.normalizeUrl(
                "https://x.example.com/a）")).isEqualTo("https://x.example.com/a");
        assertThat(SmartResearchRails.normalizeUrl(
                "https://x.example.com/a%252Db")).isEqualTo("https://x.example.com/a-b");
        assertThat(SmartResearchRails.normalizeUrl(
                "https://x.example.com/a")).isEqualTo("https://x.example.com/a");
        // 中段的撇号 / 逗号是条目名的一部分，只剥末尾——从左切会把不同条目腰斩成同一前缀
        assertThat(SmartResearchRails.normalizeUrl("https://en.wikipedia.org/wiki/Bob%27s_Burgers"))
                .isEqualTo("https://en.wikipedia.org/wiki/Bob's_Burgers");
        assertThat(SmartResearchRails.normalizeUrl("https://en.wikipedia.org/wiki/Paris%2C_Texas"))
                .isEqualTo("https://en.wikipedia.org/wiki/Paris,_Texas");
        // 条目自带的平衡括号保留；散文里包住 URL 的右括号剥掉
        assertThat(SmartResearchRails.normalizeUrl("https://en.wikipedia.org/wiki/Foo_%28bar%29"))
                .isEqualTo("https://en.wikipedia.org/wiki/Foo_(bar)");
        assertThat(SmartResearchRails.normalizeUrl("https://x.example.com/y)"))
                .isEqualTo("https://x.example.com/y");
        assertThat(SmartResearchRails.normalizeUrl("https://x.example.com/y'。"))
                .isEqualTo("https://x.example.com/y");
        // 模型转写的不完整 % 转义：URLDecoder 抛 IllegalArgumentException——必须容错而不是穿透
        assertThat(SmartResearchRails.normalizeUrl("https://x.example.com/a%"))
                .isEqualTo("https://x.example.com/a%");
        // 两轮解码跑满后才暴露出的尾终止符（%2527 → %27 → '）：靠循环外那次收尾剥尾。删掉它 → 这里红
        assertThat(SmartResearchRails.normalizeUrl("https://x.example.com/y%2527"))
                .isEqualTo("https://x.example.com/y");
    }

    /**
     * 判定器与门必须对同一 URL 给出同一归一结果——现在是同一函数，这条锁「不许再复制一份」。
     */
    @Test
    void reportCheckerAndRailsShareOneUrlNormalization() {
        for (String u : new String[] {"https://en.wikipedia.org/wiki/Bob%27s_Burgers",
                "https://x.example.com/a%", "https://x.example.com/y)。", "https://x.example.com/a%252Db"}) {
            assertThat(ReportChecker.normalizeUrl(u)).isEqualTo(SmartResearchRails.normalizeUrl(u));
        }
    }

    /**
     * 撇号条目不得碰撞：归档过 Bob's Burgers 不等于归档过 Bob's Your Uncle。
     * 旧实现从左扫到第一个 {@code '} 就切，两者都归一成 {@code …/Bob}，门把从未检索过的引用放行。
     */
    @Test
    void apostropheTitlesDoNotCollideInArchive() {
        SmartResearchRails.WfdPinRail pin = new SmartResearchRails.WfdPinRail();
        ToolCallInputs fixtureTool16 = toolInputs(SmartResearchBridge.SEARCH_TOOL_ID, Map.of("query", "q"));
        fixtureTool16.setToolResult(Map.of("query", "q", "result", "Title: Bob's Burgers\n",
                        com.openjiuwen.agents.smartresearch.tools.WikipediaSearchTool.SOURCES_KEY,
                List.of("https://en.wikipedia.org/wiki/Bob%27s_Burgers")));
        pin.afterToolCall(ctx(fixtureTool16));
        assertThat(pin.urls()).containsExactly("https://en.wikipedia.org/wiki/Bob's_Burgers");

        SmartResearchRails.ResearchCitationVeto veto =
                new SmartResearchRails.ResearchCitationVeto(pin, SmartResearch.REPORT_PATH);
        ToolCallInputs forged = toolInputs(SmartResearchBridge.WRITE_TOOL_ID,
                Map.of("path", SmartResearch.REPORT_PATH, "content",
                        "## 附录\n[1] x — https://en.wikipedia.org/wiki/Bob%27s_Your_Uncle\n"));
        AgentCallbackContext extra = new AgentCallbackContext();
        veto.beforeToolCall(ctx(forged, extra));
        assertThat(extra.getExtra().get("_skip_tool"))
                .as("撇号前缀相同的另一条目从未检索过——必须拒绝（旧实现在此放行）")
                .isEqualTo(true);

        ToolCallInputs genuine = toolInputs(SmartResearchBridge.WRITE_TOOL_ID,
                Map.of("path", SmartResearch.REPORT_PATH, "content",
                        "## 附录\n[1] x — https://en.wikipedia.org/wiki/Bob%27s_Burgers\n"));
        AgentCallbackContext extra2 = new AgentCallbackContext();
        new SmartResearchRails.ResearchCitationVeto(pin, SmartResearch.REPORT_PATH)
                .beforeToolCall(ctx(genuine, extra2));
        assertThat(extra2.getExtra().get("_skip_tool")).as("真检索过的条目（模型抄 Source 行的 %27 形态）放行").isNull();
    }

    /**
     * 模型转写的坏 URL（不完整 % 转义）不得把证据门炸掉：拒绝或放行都可以，抛异常不行——
     * beforeToolCall 抛未检异常会被 agent-core 的 rail 执行器原样重抛，整次工具派发失败。
     */
    @Test
    void vetoToleratesTruncatedPercentEscapeInAppendix() {
        SmartResearchRails.WfdPinRail pin = new SmartResearchRails.WfdPinRail();
        SmartResearchRails.ResearchCitationVeto veto =
                new SmartResearchRails.ResearchCitationVeto(pin, SmartResearch.REPORT_PATH);
        ToolCallInputs w = toolInputs(SmartResearchBridge.WRITE_TOOL_ID,
                Map.of("path", SmartResearch.REPORT_PATH, "content",
                        "## 附录\n[1] x — https://x.example.com/a%\n"));
        AgentCallbackContext extra = new AgentCallbackContext();
        org.assertj.core.api.Assertions.assertThatCode(() -> veto.beforeToolCall(ctx(w, extra)))
                .doesNotThrowAnyException();
        assertThat(extra.getExtra().get("_skip_tool")).as("坏 URL 未归档 → 拒绝，而不是异常").isEqualTo(true);
    }

    /**
     * 两道写门对 JSON 字符串形态的 toolArgs 必须同等执法（框架可能给 Map 也可能给字符串）。
     * 此前证据门解析字符串、格式门不解析——同一入参一门拒一门直通。
     */
    @Test
    void formatGuardParsesJsonStringArgsLikeCitationVeto() {
        String json = "{\"path\":\"" + SmartResearch.REPORT_PATH
                + "\",\"content\":\"## 主体\\n断言 [十七]。\\n\"}";
        SmartResearchRails.CitationFormatGuard guard =
                new SmartResearchRails.CitationFormatGuard(SmartResearch.REPORT_PATH);
        AgentCallbackContext extra = new AgentCallbackContext();
        guard.beforeToolCall(ctx(toolInputs(SmartResearchBridge.WRITE_TOOL_ID, json), extra));
        assertThat(extra.getExtra().get("_skip_tool"))
                .as("JSON 字符串入参下格式门也应拒绝非标标记 [十七]（旧实现直通）")
                .isEqualTo(true);
    }

    /**
     * 畸形调用门也要落 {@code [srveto]} 事件行——它是「门开过几次火」的唯一口径，三门不能缺一。
     * 连拒两次：第二行 {@code rejections} 必须是 2——把 {@code deflections} 传成常量 1 → 这里红（只调一次对它全盲）。
     */
    @Test
    void malformedGuardEmitsSrvetoEventLine() {
        SmartResearchRails.MalformedToolCallGuard guard = new SmartResearchRails.MalformedToolCallGuard();
        AgentCallbackContext extra = new AgentCallbackContext();
        java.util.List<String> lines = captureRailsLog(() -> {
            for (int i = 0; i < 2; i++) {
                guard.beforeToolCall(ctx(toolInputs("", Map.of("write_file", "x")), extra));
            }
        });
        assertThat(extra.getExtra().get("_skip_tool")).isEqualTo(true);
        java.util.List<String> events = lines.stream().filter(l -> l.startsWith("[srveto] ")).toList();
        assertThat(events).hasSize(2);
        assertThat(events.get(0))
                .contains("\"gate\":\"malformed\"", "\"outcome\":\"rejected\"", "\"rejections\":1", "\"hits\":1");
        assertThat(events.get(1)).contains("\"gate\":\"malformed\"", "\"rejections\":2");
    }

    /**
     * 单次闸的<b>接线</b>：{@code research()} 入口必须先过闸。只测 {@code markStarted()} 纯函数
     * 对「入口忘了调它」全盲——删掉入口处的 if 后，本用例会去装配 agent 连 127.0.0.1:1，
     * 抛的不再是这条消息的 IllegalStateException → 红。
     */
    @Test
    void researchEntryEnforcesSingleUseGateBeforeAnyWork() {
        SmartResearch sr = SmartResearch.builder()
                .apiKey("dummy").apiBase("http://127.0.0.1:1")
                .searchApiKey("dummy").model("qwen3.8-flash")
                .work(java.nio.file.Path.of("/tmp/sr-test-work"))
                .build();
        assertThat(sr.markStarted()).as("模拟已经跑过一次").isTrue();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> sr.research("再来一次"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("只能 research() 一次");
    }

    /**
     * verifier 三参齐全时的<b>异构凭据装配</b>锁：VERIFIER 相位的模型客户端必须用
     * verifier 自己的 key/base/模型名，RESEARCHER 仍用主凭据。fail-fast 只护了
     * 「部分配置」半边——把 wireModel 改回主凭据（或 phase() 的 override 传 null）
     * 全套件照绿，异构核查名存实亡而 e2e 审计位仍记 verifier:true。
     */
    @Test
    void verifierRoleWiresVerifierCredentialsNotMainOnes() {
        SmartResearch sr = SmartResearch.builder()
                .apiKey("main-key").apiBase("http://127.0.0.1:1")
                .searchApiKey("dummy").model("main-model")
                .work(java.nio.file.Path.of("/tmp/sr-test-work"))
                .verifier("v-model", "v-key", "http://127.0.0.1:2")
                .build();
        var verifierLlm = sr.buildRoleAgent(SmartResearch.Role.VERIFIER, "v-model").getLlm();
        assertThat(verifierLlm.getModelClientConfig().getApiKey())
                .as("verifier 相位必须用 verifier key（回落主凭据在此红）").isEqualTo("v-key");
        assertThat(verifierLlm.getModelClientConfig().getApiBase())
                .as("verifier 相位必须用 verifier base").isEqualTo("http://127.0.0.1:2");
        assertThat(verifierLlm.getModelConfig().getModelName())
                .as("verifier 相位必须用 verifier 模型名").isEqualTo("v-model");
        var researcherLlm = sr.buildRoleAgent(SmartResearch.Role.RESEARCHER, null).getLlm();
        assertThat(researcherLlm.getModelClientConfig().getApiKey())
                .as("researcher 相位仍用主凭据").isEqualTo("main-key");
        assertThat(researcherLlm.getModelClientConfig().getTimeout())
                .as("client 级 timeout 与 CallTimeoutModel 兜底常量对齐（改单边在此红——"
                        + "装饰器 1200s 上界会被更小的 client 读超时架空）")
                .isEqualTo((int) CallTimeoutModel.DEFAULT_CALL_TIMEOUT_SECONDS);
        assertThat(researcherLlm.getModelConfig().getModelName())
                .as("researcher 相位仍用主模型名").isEqualTo("main-model");
    }

    /**
     * 引擎预算装配锁：迭代上限与上下文窗是每次 run 的承重参数（类 javadoc 与 e2e 的
     * 装配叙述都引用它们），此前零测试锁——静默侵蚀（如 120→12 的成本优化式改动）
     * 全套件照绿。锁当前真实行为：RESEARCHER（长检索相位）=120，VERIFIER/WRITER=60
     * （configureEngine 的分相位参数是 role == RESEARCHER，与「writer 可补采」是两回事）；
     * 上下文引擎 200/60，configureContextEngine 第三参为 <b>enableReload</b>。
     */
    @Test
    void engineBudgetsAreWiredIntoAgentConfig() {
        SmartResearch sr = SmartResearch.builder()
                .apiKey("dummy").apiBase("http://127.0.0.1:1")
                .searchApiKey("dummy").model("qwen3.8-flash")
                .work(java.nio.file.Path.of("/tmp/sr-test-work"))
                .build();
        for (SmartResearch.Role role : SmartResearch.Role.values()) {
            Object agentConfig = sr.buildRoleAgent(role, null).getConfig();
            if (!(agentConfig instanceof com.openjiuwen.core.singleagent.agents.ReActAgentConfig cfg)) {
                org.assertj.core.api.Assertions.fail(
                        "%s 相位装配的不是 ReActAgentConfig：" + agentConfig.getClass().getName(), role);
                return;
            }
            assertThat(cfg.getMaxIterations())
                    .as("%s 相位的迭代上限（静默侵蚀在此红）", role)
                    .isEqualTo(role == SmartResearch.Role.RESEARCHER ? 120 : 60);
            var ce = cfg.getContextEngineConfig();
            assertThat(ce.getMaxContextMessageNum())
                    .as("%s 相位上下文窗消息上限", role).isEqualTo(200);
            assertThat(ce.getDefaultWindowRoundNum())
                    .as("%s 相位默认窗口轮数", role).isEqualTo(60);
            assertThat(ce.isEnableReload())
                    .as("%s 相位上下文引擎 reload 开关（configureContextEngine 第三参的实际落点）", role)
                    .isFalse();
        }
    }

    /**
     * verifier 简报内容锚：核查对象回显 + 角色指令 + 写回工件路径。简报是纯函数
     * （此前内联在 research() 里，改坏路径/指令离线全套件照绿）。
     */
    @Test
    void verifierPromptCarriesNotesAndVerifiedPath() {
        String p = SmartResearch.verifierPrompt("笔记内容 X");
        assertThat(p)
                .as("核查对象 = 笔记工件全文回显").contains("笔记内容 X")
                .as("角色指令在场").contains("你的角色：verifier")
                .as("写回工件路径锚（路径改错在此红）")
                .contains(SmartResearch.VERIFIED_PATH);
    }

    /**
     * verifier 部分配置 fail-fast：只设 verifierModel 不设 key/base，旧实现会照跑
     * verifier 相位并<b>静默回落主凭据</b>（与主配置「必填即 IllegalStateException」
     * 家法不一致——同厂换模的降级没有声明过）。锁住 build() 期即拒。
     */
    @Test
    void partialVerifierConfigFailsFastAtBuild() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> SmartResearch.builder()
                .apiKey("dummy").apiBase("http://127.0.0.1:1")
                .searchApiKey("dummy").model("m")
                .work(java.nio.file.Path.of("/tmp/sr-test-work"))
                .verifier("other-model", null, null).build())
                .as("verifier 三参必须齐全：部分配置静默回落主凭据")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("verifier");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> SmartResearch.builder()
                .apiKey("dummy").apiBase("http://127.0.0.1:1")
                .searchApiKey("dummy").model("m")
                .work(java.nio.file.Path.of("/tmp/sr-test-work"))
                .verifier("other-model", "k", null).build())
                .as("key 有 base 无同样是部分配置")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("verifier");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> SmartResearch.builder()
                .apiKey("dummy").apiBase("http://127.0.0.1:1")
                .searchApiKey("dummy").model("m")
                .work(java.nio.file.Path.of("/tmp/sr-test-work"))
                .verifier(null, "k", "http://127.0.0.1:2").build())
                .as("model 为 null 而 key/base 在场：静默跳过相位丢弃已设凭据，同样是部分配置")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("verifier");
    }

    /**
     * 素材契约进 researcher 简报（不使用运行时完成门）。
     */
    @Test
    void researcherPromptCarriesMaterialContract() {
        String p = SmartResearch.researcherPrompt("主题 X");
        assertThat(p)
                .as("契约行在场——量化素材需求是简报的一部分")
                .contains("素材契约")
                .contains(String.valueOf(SmartResearch.SOURCES_PER_THEME))
                .as("契约语义=主题级独立来源，凑齐才可收束")
                .contains("每个主题须由至少")
                .contains("独立来源")
                .as("反凭记忆补写（诚实边界）")
                .contains("勿凭记忆补写");
        assertThat(SmartResearch.SOURCES_PER_THEME)
                .as("6 主题×3=18，锚定 breadth≥20 分离律")
                .isEqualTo(3);
    }

    /**
     * writer 简报：补采通道宣告（采集即归档可引用）。
     */
    @Test
    void writerPromptAnnouncesBackfillChannel() {
        String p = SmartResearch.writerPrompt("主题 X", "笔记内容");
        assertThat(p)
                .as("writer 知道自己可补采")
                .contains(SmartResearchBridge.SEARCH_TOOL_ID)
                .as("补采来源合法可引用（契约随采集）")
                .contains("自动计入本轮归档")
                .contains("已核查笔记如下");
    }

    /**
     * 方法论融合锁定：框架先行方法进双简报，且取证纪律条款在场
     * （方法论抬上限、取证纪律保下限——缺任一侧都算漂移）。
     */
    @Test
    void frameFirstMethodologyPresentInBothPromptsWithEvidenceDiscipline() {
        String rp = SmartResearch.researcherPrompt("主题 X");
        assertThat(rp)
                .as("researcher 简报含框架先行检索法")
                .contains("第一性基座")
                .contains("机制")
                .as("机制性材料也受来源纪律约束（防记忆驱动供给端）")
                .contains("来源 URL 纪律");
        String wp = SmartResearch.writerPrompt("主题 X", "笔记");
        assertThat(wp)
                .as("writer 简报含框架先行写作律")
                .contains("第一性框架")
                .contains("规范与具体实现")
                .contains("差异如何决定结果")
                .as("方法论不得突破取证纪律（融合的守门条款）")
                .contains("方法不得突破取证纪律");
    }

    /**
     * 探针行格式锁定：机器可 grep 的物理事实行。
     */
    @Test
    void probeLineFormatIsMachineGreppable() {
        String line = SmartResearch.probeLine("WRITER_DONE",
                java.nio.file.Path.of("/tmp/w"), 42, "notes.md:100,rpt1.md:200");
        assertThat(line)
                .startsWith("[srprobe] {\"tag\":\"WRITER_DONE\"")
                .contains("\"work\":\"" + java.nio.file.Path.of("/tmp/w") + "\"")
                .contains("\"pin\":42")
                .contains("\"files\":\"notes.md:100,rpt1.md:200\"");
    }

    /**
     * out/ 清单工具：文件+字节数；目录缺失=DIR-GONE（消瞬间钉边界用）。
     *
     * @throws Exception 执行异常
     */
    @Test
    void outListingReportsFilesAndDirGone() throws Exception {
        java.nio.file.Path w = java.nio.file.Files.createTempDirectory("sr-probe");
        java.nio.file.Files.createDirectories(w.resolve("out"));
        assertThat(SmartResearch.outListing(w)).isEqualTo("EMPTY");
        java.nio.file.Files.writeString(w.resolve("out/notes.md"), "12345");
        assertThat(SmartResearch.outListing(w)).isEqualTo("notes.md:5");
        assertThat(SmartResearch.outListing(
                w.resolve("nope"))).isEqualTo("DIR-GONE");
    }

    /**
     * 保留目录门：非空白=保留（插桩批现场保全）；空白/null=正常清理。
     */
    @Test
    void keepDirsGateSemantics() {
        assertThat(com.openjiuwen.agents.smartresearch.e2e.E2eTestSupport.keepDirs("1")).isTrue();
        assertThat(com.openjiuwen.agents.smartresearch.e2e.E2eTestSupport.keepDirs(" ")).isFalse();
        assertThat(com.openjiuwen.agents.smartresearch.e2e.E2eTestSupport.keepDirs(null)).isFalse();
    }

    /**
     * 引用格式门标记检测矩阵：非标形态计数；合规/无关形态零误报。
     */
    @Test
    void citationFormatGuardCountsOnlyNonStandardMarkers() {
        assertThat(SmartResearchRails.CitationFormatGuard.countBadMarkers(
                "事实句 [17] 与 [3][21] 均合规。")).isZero();
        assertThat(SmartResearchRails.CitationFormatGuard.countBadMarkers(
                "置信标签 [高] 与版本 [v9] 非数字，放行。")).isZero();
        assertThat(SmartResearchRails.CitationFormatGuard.countBadMarkers(
                "断言一 [十七]；断言二 【二十】；断言三 【15】。"))
                .as("中文数字/全角括号数字全部计数")
                .isEqualTo(3);
        assertThat(SmartResearchRails.CitationFormatGuard.countBadMarkers(
                "混合 [3][十七][9]。")).isEqualTo(1);
    }

    /**
     * 引用格式门行为：rpt1 写入含非标标记 → 拒+纠正；合规 → 放行。
     */
    @Test
    void citationFormatGuardRejectsBadMarkersOnReportWrite() {
        SmartResearchRails.CitationFormatGuard guard =
                new SmartResearchRails.CitationFormatGuard("out/rpt1.md");
        ToolCallInputs bad = toolInputs(SmartResearchBridge.WRITE_TOOL_ID, Map.of("path", "out/rpt1.md", "content",
                        "## 附录\n事实 [十七] 与 【二十】。\n"));
        AgentCallbackContext extra = new AgentCallbackContext();
        guard.beforeToolCall(ctx(bad, extra));
        assertThat(extra.getExtra().get("_skip_tool")).as("非标标记必拒").isEqualTo(true);
        assertThat(bad.getToolResult())
                .isEqualTo(Map.of("error",
                        SmartResearchRails.CitationFormatGuard
                                .rejectMessage(2)));
        assertThat(guard.rejections()).isEqualTo(1);

        ToolCallInputs good = toolInputs(SmartResearchBridge.WRITE_TOOL_ID, Map.of("path", "out/rpt1.md", "content",
                        "事实 [17] 合规。\n"));
        AgentCallbackContext extra2 = new AgentCallbackContext();
        guard.beforeToolCall(ctx(good, extra2));
        assertThat(extra2.getExtra().get("_skip_tool")).as("合规 [n] 放行").isNull();
        assertThat(guard.rejections()).isEqualTo(1);
    }

    /**
     * 引用格式门：非报告工件不拦（协议只管 rpt1.md）；逃生门 2 拒后放行。
     */
    @Test
    void citationFormatGuardScopedAndEscapes() {
        SmartResearchRails.CitationFormatGuard guard =
                new SmartResearchRails.CitationFormatGuard("out/rpt1.md");
        ToolCallInputs notes = toolInputs(SmartResearchBridge.WRITE_TOOL_ID,
                Map.of("path", SmartResearch.NOTES_PATH, "content",
                        "笔记 [十七] 不受报告协议约束。\n"));
        AgentCallbackContext extraNotes = new AgentCallbackContext();
        guard.beforeToolCall(ctx(notes, extraNotes));
        assertThat(extraNotes.getExtra().get("_skip_tool"))
                .as("notes 工件不拦——执法面最窄").isNull();

        for (int i = 1; i <= 3; i++) {
            AgentCallbackContext extra = new AgentCallbackContext();
            guard.beforeToolCall(ctx(toolInputs(SmartResearchBridge.WRITE_TOOL_ID, Map.of("path",
                    "out/rpt1.md", "content", "断言 [十七]。\n")), extra));
            if (i <= 2) {
                assertThat(extra.getExtra().get("_skip_tool"))
                        .as("第" + i + "次拒").isEqualTo(true);
            } else {
                assertThat(extra.getExtra().get("_skip_tool"))
                        .as("第3次逃生放行（防永不交卷）").isNull();
            }
        }
        assertThat(guard.escaped()).isTrue();
        assertThat(guard.rejections()).isEqualTo(3);
    }

    /**
     * 接线行为锁：writer agent 经 fireCallbackEvent 派发到已注册的
     * 引用格式门（mutation: 摘除 registerRail → 本测试红）。
     */
    @Test
    void writerAgentDispatchesToCitationFormatGuard() {
        SmartResearch sr = SmartResearch.builder()
                .apiKey("dummy").apiBase("http://localhost")
                .searchApiKey("dummy").model("qwen3.8-flash")
                .work(java.nio.file.Path.of("/tmp/sr-test-work"))
                .build();
        var writer = sr.buildRoleAgent(SmartResearch.Role.WRITER, null);
        ToolCallInputs bad = toolInputs(SmartResearchBridge.WRITE_TOOL_ID, Map.of("path", "out/rpt1.md", "content",
                        "断言 [十七] 不合规。\n"));
        AgentCallbackContext extra = AgentCallbackContext.builder().agent(writer).inputs(bad).build();
        writer.fireCallbackEvent(
                com.openjiuwen.core.singleagent.rail.AgentCallbackEvent
                        .BEFORE_TOOL_CALL, extra);
        assertThat(extra.getExtra().get("_skip_tool"))
                .as("writer 装配已挂引用格式门且经 agent 派发生效")
                .isEqualTo(true);
    }

    /**
     * 先发 rail 已拒时让路：不覆盖消息、不虚耗计数（交互修复锁）。
     */
    @Test
    void citationFormatGuardYieldsToPriorRejection() {
        SmartResearchRails.CitationFormatGuard guard =
                new SmartResearchRails.CitationFormatGuard("out/rpt1.md");
        ToolCallInputs bad = toolInputs(SmartResearchBridge.WRITE_TOOL_ID, Map.of("path", "out/rpt1.md", "content",
                        "断言 [十七]。\n"));
        AgentCallbackContext extra = new AgentCallbackContext();
        extra.getExtra().put("_skip_tool", Boolean.TRUE);
        guard.beforeToolCall(ctx(bad, extra));
        assertThat(guard.rejections())
                .as("先发 rail 已拒——本门不重复计数").isZero();
        assertThat(String.valueOf(bad.getToolResult()))
                .doesNotContain("citation marker");
    }

    /**
     * thinking 开关矩阵（2026-09-20 契约）：厂商参数名分歧照实映射，
     * null=不注入（随厂商默认）、0=关、&gt;0=开。
     *
     * <p>mutation-lock：三个分支各自独立断言——删任一分支必 RED。
     */
    @Test
    void requestConfigMapsThinkingSwitchPerProvider() {
        // ── qwen（百炼/DashScope）：enable_thinking + 可选 thinking_budget ──
        var qwenOn = SmartResearch.requestConfigFor("qwen3.8-flash", 4096);
        assertThat(qwenOn.getExtraFields())
                .as("qwen 开 → enable_thinking=true 且带预算上限")
                .containsEntry("enable_thinking", true)
                .containsEntry("thinking_budget", 4096);
        assertThat(qwenOn.getModelName()).isEqualTo("qwen3.8-flash");

        var qwenOff = SmartResearch.requestConfigFor("qwen3.8-flash", 0);
        assertThat(qwenOff.getExtraFields())
                .as("qwen 关 → enable_thinking=false 且不注入预算")
                .containsEntry("enable_thinking", false)
                .doesNotContainKey("thinking_budget");

        var qwenNull = SmartResearch.requestConfigFor("qwen3.8-flash", null);
        assertThat(qwenNull.getExtraFields())
                .as("qwen 未指定 → 不注入，随厂商默认")
                .isNullOrEmpty();

        // ── 非 qwen（DeepSeek 原生）：thinking.type ──
        var dsOn = SmartResearch.requestConfigFor("deepseek-flash", 4096);
        assertThat(dsOn.getExtraFields())
                .as("deepseek 开 → thinking.type=enabled")
                .containsEntry("thinking", Map.of("type", "enabled"));

        var dsOff = SmartResearch.requestConfigFor("deepseek-flash", 0);
        assertThat(dsOff.getExtraFields())
                .as("deepseek 关 → thinking.type=disabled（修正前是静默 no-op）")
                .containsEntry("thinking", Map.of("type", "disabled"));

        var dsNull = SmartResearch.requestConfigFor("deepseek-flash", null);
        assertThat(dsNull.getExtraFields())
                .as("deepseek 未指定 → 不注入，随厂商默认")
                .isNullOrEmpty();
    }

    /**
     * 装配接线锁：thinking 开关必须真的走到<b>装配出来的 agent</b> 的模型配置上。
     *
     * <p>为什么 {@link #requestConfigMapsThinkingSwitchPerProvider} 不够：那一个测的是
     * <b>纯函数</b> {@code requestConfigFor} 的产物。真装配在
     * {@code SmartResearch.wireModel}（{@code requestConfigFor(mdl, thinkingBudget)} →
     * {@code agent.setLlm(...)}）。把装配处改成 {@code requestConfigFor(mdl, null)}
     * （或装配时丢掉 extraFields），纯函数测试<b>照绿</b>、e2e 也照绿（e2e 只断言工件与
     * 检索计数，不断言 reasoning）——于是 thinking on/off 这个<b>唯一自变量被静默销毁</b>，
     * 真 LLM e2e 仍会报全绿。这是「测了类、没测接线」盲区在 thinking 开关上的复发。
     *
     * <p>mutation：装配处传 {@code null}（或丢弃 extraFields）→ 本测试 RED。
     */
    @Test
    void assembledAgentCarriesThinkingSwitchIntoModelConfig() {
        assertThat(railTestAgent("deepseek-flash", 1000)
                .buildRoleAgent(SmartResearch.Role.RESEARCHER, null)
                .getLlm().getModelConfig().getExtraFields())
                .as("装配后 deepseek agent 的模型配置应带 thinking.type=enabled")
                .containsEntry("thinking", Map.of("type", "enabled"));

        assertThat(railTestAgent("deepseek-flash", 0)
                .buildRoleAgent(SmartResearch.Role.RESEARCHER, null)
                .getLlm().getModelConfig().getExtraFields())
                .as("装配后 deepseek agent 的模型配置应带 thinking.type=disabled"
                        + "（装配处丢弃开关 → 这里红）")
                .containsEntry("thinking", Map.of("type", "disabled"));

        assertThat(railTestAgent("qwen3.8-flash", 0)
                .buildRoleAgent(SmartResearch.Role.RESEARCHER, null)
                .getLlm().getModelConfig().getExtraFields())
                .as("装配后 qwen agent 的模型配置应带 enable_thinking=false（方言不得错配）")
                .containsEntry("enable_thinking", false);
    }

    /**
     * 造一个离线可装配的 SmartResearch（dummy key，不触网）。
     *
     * @param model 模型名
     * @param thinkingBudget thinking 预算（&gt;0 开 / 0 关）
     * @return 实例
     */
    private static SmartResearch railTestAgent(final String model, final int thinkingBudget) {
        return SmartResearch.builder()
                .apiKey("dummy").apiBase("http://localhost")
                .searchApiKey("dummy").model(model)
                .thinkingBudget(thinkingBudget)
                .work(java.nio.file.Path.of("/tmp/sr-test-work"))
                .build();
    }

    /**
     * 畸形调用防御：空名→skip+纠错；正常名→放行。
     */
    @Test
    void malformedToolCallGuardDeflectsBlankNameOnly() {
        SmartResearchRails.MalformedToolCallGuard guard =
                new SmartResearchRails.MalformedToolCallGuard();
        ToolCallInputs blank = toolInputs("", Map.of(SmartResearchBridge.WRITE_TOOL_ID, ""));
        AgentCallbackContext extra = new AgentCallbackContext();
        guard.beforeToolCall(ctx(blank, extra));
        assertThat(extra.getExtra().get("_skip_tool")).as("空名必拦").isEqualTo(true);
        assertThat(blank.getToolResult())
                .as("纠错信息回给模型（含正确格式示例）")
                .isEqualTo(Map.of("error",
                        SmartResearchRails.MalformedToolCallGuard
                                .deflectMessage()));
        assertThat(guard.deflections()).isEqualTo(1);

        ToolCallInputs normal = toolInputs(SmartResearchBridge.SEARCH_TOOL_ID, Map.of("query", "x"));
        AgentCallbackContext extra2 = new AgentCallbackContext();
        guard.beforeToolCall(ctx(normal, extra2));
        assertThat(extra2.getExtra().get("_skip_tool")).as("正常名放行").isNull();
        assertThat(guard.deflections()).as("计数只涨一次").isEqualTo(1);
    }

    /**
     * callTimeout 替换规则：null→兜底；显式值保留。
     */
    @Test
    void callTimeoutResolveSubstitutesNullOnly() {
        assertThat(CallTimeoutModel.resolve(null, 1200.0f))
                .isEqualTo(1200.0f);
        assertThat(CallTimeoutModel.resolve(90.0f, 1200.0f))
                .as("调用方显式值优先——装饰器不得覆盖")
                .isEqualTo(90.0f);
        assertThat(CallTimeoutModel.DEFAULT_CALL_TIMEOUT_SECONDS)
                .as("兜底须与 client 级 timeout(1200) 对齐")
                .isEqualTo(1200.0f);
    }

    /**
     * 装配矩阵（契约随采集）：researcher 与 writer 都带采集工具
     * （writer 搜索即归档即引用）；verifier 不带（核查对象是笔记，
     * 非新增素材）。装配不挂运行时完成门（素材契约在简报里）。
     */
    @Test
    void researcherAndWriterHaveSearchButVerifierDoesNot() {
        SmartResearch sr = SmartResearch.builder()
                .apiKey("dummy").apiBase("http://localhost")
                .searchApiKey("dummy").model("qwen3.8-flash")
                .work(java.nio.file.Path.of("/tmp/sr-test-work"))
                .build();
        for (SmartResearch.Role acquires : new SmartResearch.Role[] {
                SmartResearch.Role.RESEARCHER, SmartResearch.Role.WRITER}) {
            var agent = sr.buildRoleAgent(acquires, null);
            assertThat(toolNames(agent))
                    .as(acquires + " 带采集工具（契约随采集）")
                    .contains(SmartResearchBridge.SEARCH_TOOL_ID);
            assertThat(toolNames(agent))
                    .as(acquires + " 产物读写工具保留")
                    .contains(SmartResearchBridge.WRITE_TOOL_ID, SmartResearchBridge.READ_TOOL_ID,
                            SmartResearchBridge.LIST_TOOL_ID, SmartResearchBridge.GREP_TOOL_ID);
        }
        var verifier = sr.buildRoleAgent(SmartResearch.Role.VERIFIER, null);
        assertThat(toolNames(verifier))
                .as("verifier 不带采集（核查对象是笔记）")
                .doesNotContain(SmartResearchBridge.SEARCH_TOOL_ID);
        assertThat(toolNames(verifier))
                .contains(SmartResearchBridge.WRITE_TOOL_ID, SmartResearchBridge.READ_TOOL_ID);
    }

    /**
     * 写工具名单一真源：门认的名字必须等于实际注册的写工具 card id。
     * 两者曾各自为政（门认 write_artifact，注册的是 write_file），两道写门在
     * 生产装配里从未触发而 21 个单测全绿——因为单测直接用门认的名字喂 rail。
     * 六个常量一并锁：写 / 读 / 列 / grep 四个文件工具、检索工具、以及 suite 内建的 fork 工具
     * （它的真源在 react-rails {@code BudgetRail.FORK_TOOL_NAME}——清场清的必须是它真实注册的名字）。
     */
    @Test
    void writeToolIdMatchesRegisteredWriteTool() {
        String root = "/tmp/sr-test-work";
        // 与 SmartResearchBridge.registerFileTools 同款直构（生产装配路径），锁 card id 常量
        com.openjiuwen.harness.tools.FilesystemTool fs =
                new com.openjiuwen.harness.tools.FilesystemTool(root);
        assertThat(new com.openjiuwen.agents.smartresearch.tools.WriteFileTool(fs, root)
                .getCard().getId())
                .as("门认的写工具名 == 注册的写工具 card id")
                .isEqualTo(SmartResearchBridge.WRITE_TOOL_ID);
        assertThat(new com.openjiuwen.agents.smartresearch.tools.ReadFileTool(fs, root)
                .getCard().getId()).isEqualTo(SmartResearchBridge.READ_TOOL_ID);
        assertThat(new com.openjiuwen.agents.smartresearch.tools.ListDirTool(fs, root)
                .getCard().getId()).isEqualTo(SmartResearchBridge.LIST_TOOL_ID);
        assertThat(new com.openjiuwen.agents.smartresearch.tools.GrepTool(fs, root)
                .getCard().getId()).isEqualTo(SmartResearchBridge.GREP_TOOL_ID);
        assertThat(new com.openjiuwen.agents.smartresearch.tools.WikipediaSearchTool()
                .getCard().getId()).isEqualTo(SmartResearchBridge.SEARCH_TOOL_ID);
        assertThat(SmartResearchBridge.FORK_TOOL_ID)
                .as("fork 工具 id 必须等于 react-rails 注册它用的名字")
                .isEqualTo(com.openjiuwen.agents.reactrails.loopforest.rail.BudgetRail.FORK_TOOL_NAME);
    }

    /**
     * 归档契约（结构化优先）：结果 Map 带 {@code sources} 时<b>只</b>归档它——结果文本里的
     * 诱饵 URL 不得入档。锁的是「结构化字段是契约、文本是投影」的方向：门比对的集合
     * 必须是工具声明的来源，不是文本里碰巧出现的串。
     *
     * <p>mutation：让 {@code WfdPinRail} 读不到 {@code sources}（结构化分支死）→ 回退文本抓
     * → 诱饵 URL 入档 → {@code containsExactly} 红。注意 Map 的 toString 本身带着
     * {@code sources=[…]}，所以「声明的 URL 在档里」这一条对该变异恒真——判别量是诱饵不在档里。
     */
    @Test
    void pinArchivesOnlyDeclaredSourcesAndIgnoresUrlsInText() {
        SmartResearchRails.WfdPinRail pin = new SmartResearchRails.WfdPinRail();
        ToolCallInputs fixtureTool11 = toolInputs(SmartResearchBridge.SEARCH_TOOL_ID, Map.of("query", "q"));
        fixtureTool11.setToolResult(Map.of("query", "q",
                                "result", "Title: X\nSummary: see also https://decoy.example/only-in-text\n",
                                com.openjiuwen.agents.smartresearch.tools.WikipediaSearchTool.SOURCES_KEY,
                        List.of("https://en.wikipedia.org/wiki/X")));
        java.util.List<String> lines = captureRailsLog(() -> pin.afterToolCall(ctx(fixtureTool11)));
        assertThat(pin.urls())
                .as("只归档 sources 声明的来源；文本里的诱饵 URL 不得入档")
                .containsExactly("https://en.wikipedia.org/wiki/X");
        // structured 事件行的锁定（4-lens round-P69b：此前删掉 pinEvent("structured",…) 调用
        // 36 例照样全绿——FEAT §2「归档事件可观测 mode∈{structured,scrape}」的 structured
        // 半边无锁，运行侧 [srpin] structured 口径会静默归零。scrape 半边已由
        // pinFallsBackToTextScrape… 用例锁定。mutation：删 pinEvent 调用 → 本断言红。
        assertThat(lines.stream().filter(l -> l.startsWith("[srpin] ")).toList())
                .as("结构化归档必须留下 structured 事件")
                .singleElement().asString()
                .contains("\"mode\":\"structured\"", "\"urls\":1");
    }

    /**
     * 归档契约（过渡回退）：结果 Map 没有 {@code sources} 键（上游 Zhipu 工具形态）时回退为文本抓，
     * 且记 {@code [srpin] mode=scrape} 事件——回退可观测。
     *
     * <p>mutation：删掉回退分支 → 第一条断言红；删掉 pinEvent → 第二条红。
     */
    @Test
    void pinFallsBackToTextScrapeWhenNoDeclaredSourcesAndReportsIt() {
        java.util.List<String> lines = captureRailsLog(() -> {
            SmartResearchRails.WfdPinRail pin = new SmartResearchRails.WfdPinRail();
            pin.afterToolCall(ctx(wsDone("[1] legacy — https://legacy.example.com/a")));
            assertThat(pin.urls()).containsExactly("https://legacy.example.com/a");
        });
        assertThat(lines.stream().filter(l -> l.startsWith("[srpin] ")).toList())
                .as("回退归档必须留下 scrape 事件")
                .singleElement().asString().contains("\"mode\":\"scrape\"", "\"urls\":1");
    }

    /**
     * 写门在真 writer 上的<b>次序</b>承重：一份内容同时触发证据门（附录未归档 URL）与
     * 格式门（正文 [十七]），经真 agent 派发后<b>只有证据门开火</b>——格式门看到
     * {@code _skip_tool} 已置就让路，于是只落一行 {@code [srveto]}（gate=citation），
     * 到达模型的是证据门的纠正消息。
     *
     * <p>为什么不能只断言消息：证据门自己<b>不</b>让路。两门若被交换顺序，格式门先拒、
     * 证据门再拒并覆盖消息——模型看到的仍是证据门文案，但两门各计一次拒绝、落两行事件，
     * 逃生配额被双倍消耗。只看消息对交换顺序全盲；事件行数才是判别量。
     *
     * <p>mutation：交换 {@code buildRoleAgent} 里两道门的 registerRail 顺序 → 两行
     * {@code [srveto]}（format + citation）→ 本用例红。
     */
    @Test
    void writerAgentGateOrderCitationVetoWinsOverFormatGuard() {
        SmartResearch sr = SmartResearch.builder()
                .apiKey("dummy").apiBase("http://localhost")
                .searchApiKey("dummy").model("qwen3.8-flash")
                .work(java.nio.file.Path.of("/tmp/sr-test-work"))
                .build();
        var writer = sr.buildRoleAgent(SmartResearch.Role.WRITER, null);
        ToolCallInputs both = toolInputs(SmartResearchBridge.WRITE_TOOL_ID,
                Map.of("path", SmartResearch.REPORT_PATH, "content",
                        "## 主体\n断言 [十七]。\n## 附录\n[1] x — https://never-archived.example/z\n"));
        AgentCallbackContext extra = new AgentCallbackContext();
        java.util.List<String> lines = captureRailsLog(() -> {
            extra.setAgent(writer);
            extra.setInputs(both);
            writer.fireCallbackEvent(
                    com.openjiuwen.core.singleagent.rail.AgentCallbackEvent.BEFORE_TOOL_CALL, extra);
        });
        assertThat(extra.getExtra().get("_skip_tool")).isEqualTo(true);
        assertThat(String.valueOf(both.getToolResult()))
                .as("两门同时命中时到达模型的是证据门的消息")
                .contains("not from this session")
                .doesNotContain("citation marker");
        java.util.List<String> events = lines.stream().filter(l -> l.startsWith("[srveto] ")).toList();
        assertThat(events)
                .as("两门同时命中时只有证据门开火（格式门让路）——交换注册顺序会变成两行")
                .singleElement().asString().contains("\"gate\":\"citation\"", "\"outcome\":\"rejected\"");
    }

    /**
     * 证据门的附录边界：{@code ###} 子标题<b>不</b>切换「是否在附录」——模型常用
     * 「## 附录 / ### 参考文献」组织附录，子标题之后的未归档 URL 仍须被拒。
     *
     * <p>mutation：把 {@code !ln.startsWith("###")} 去掉 → 子标题把 inAppendix 翻回 false
     * → 未归档 URL 逃门 → 本用例红。
     */
    @Test
    void vetoStillScansAppendixUnderLevelThreeSubheading() {
        SmartResearchRails.WfdPinRail pin = new SmartResearchRails.WfdPinRail();
        SmartResearchRails.ResearchCitationVeto veto =
                new SmartResearchRails.ResearchCitationVeto(pin, SmartResearch.REPORT_PATH);
        ToolCallInputs nested = toolInputs(SmartResearchBridge.WRITE_TOOL_ID,
                Map.of("path", SmartResearch.REPORT_PATH, "content",
                        "## 附录\n### 参考文献\n[1] x — https://never-archived.example/z\n"));
        AgentCallbackContext extra = new AgentCallbackContext();
        veto.beforeToolCall(ctx(nested, extra));
        assertThat(extra.getExtra().get("_skip_tool")).as("### 子标题下的未归档 URL 必拒").isEqualTo(true);

        ToolCallInputs nextSection = toolInputs(SmartResearchBridge.WRITE_TOOL_ID,
                Map.of("path", SmartResearch.REPORT_PATH, "content",
                        "## 附录\n[1] x — https://never-archived.example/a\n## 致谢\nhttps://never-archived.example/b\n"));
        SmartResearchRails.ResearchCitationVeto veto2 =
                new SmartResearchRails.ResearchCitationVeto(pin, SmartResearch.REPORT_PATH);
        AgentCallbackContext extra2 = new AgentCallbackContext();
        veto2.beforeToolCall(ctx(nextSection, extra2));
        assertThat(String.valueOf(nextSection.getToolResult()))
                .as("## 级新节结束附录：只数附录里那 1 个，致谢节的 URL 不算")
                .contains("contains 1 URL");
    }

    /**
     * 写门事件行承重：拒绝与逃生各落一行 {@code [srveto]}（JSON 含 gate/outcome/rejections/hits）。
     *
     * <p>mutation：删掉 {@code vetoEvent(...)} 调用或改前缀 → 本用例红。
     */
    @Test
    void vetoEmitsSrvetoEventLinesForRejectAndEscape() {
        java.util.List<String> lines = captureRailsLog(() -> {
            SmartResearchRails.WfdPinRail pin = new SmartResearchRails.WfdPinRail();
            SmartResearchRails.ResearchCitationVeto veto =
                    new SmartResearchRails.ResearchCitationVeto(pin, SmartResearch.REPORT_PATH);
            for (int i = 0; i < 3; i++) {
                veto.beforeToolCall(ctx(toolInputs(SmartResearchBridge.WRITE_TOOL_ID, Map.of("path",
                        SmartResearch.REPORT_PATH, "content",
                                "## 附录\n[1] — https://never-archived.example/z\n"))));
            }
        });
        java.util.List<String> events = lines.stream().filter(l -> l.startsWith("[srveto] ")).toList();
        assertThat(events).as("2 次拒绝 + 1 次逃生 = 3 行事件").hasSize(3);
        assertThat(events.get(0)).contains("\"gate\":\"citation\"", "\"outcome\":\"rejected\"",
                "\"rejections\":1", "\"hits\":1");
        // 中间那行也要锁：把第二次拒绝的 rejections 硬编码成 1 → 这里红（只锁两端对它全盲）
        assertThat(events.get(1)).contains("\"outcome\":\"rejected\"", "\"rejections\":2", "\"hits\":1");
        assertThat(events.get(2)).contains("\"outcome\":\"escaped\"", "\"rejections\":3");
    }

    /**
     * 工件三态判定锁：MISSING / EMPTY / OK（IOERR 需不可读文件，权限环境不稳定，不钉）。
     *
     * @throws Exception IO
     */
    @Test
    void phaseOutputStateDistinguishesMissingEmptyOk() throws Exception {
        java.nio.file.Path w = java.nio.file.Files.createTempDirectory("sr-po");
        assertThat(SmartResearch.phaseOutputState(w.resolve("nope.md"))).isEqualTo("MISSING");
        java.nio.file.Path empty = java.nio.file.Files.createFile(w.resolve("empty.md"));
        assertThat(SmartResearch.phaseOutputState(empty)).isEqualTo("EMPTY");
        java.nio.file.Path ok = java.nio.file.Files.writeString(w.resolve("ok.md"), "x");
        assertThat(SmartResearch.phaseOutputState(ok)).isEqualTo("OK");
    }

    /**
     * 一个 {@code SmartResearch} 实例只跑一次 {@code research()}：归档 rail 是实例字段，
     * 复用会让上一个主题的 URL 在下一个主题里合法——第二次调用必须 fail-fast。
     */
    @Test
    void researchIsSingleUsePerInstance() {
        SmartResearch sr = SmartResearch.builder()
                .apiKey("dummy").apiBase("http://localhost")
                .searchApiKey("dummy").model("qwen3.8-flash")
                .work(java.nio.file.Path.of("/tmp/sr-test-work"))
                .build();
        assertThat(sr.markStarted()).as("首次调用放行").isTrue();
        assertThat(sr.markStarted()).as("第二次调用拒绝").isFalse();
    }

    /**
     * 写门接线承重：从 {@code buildRoleAgent(WRITER)} 装出的<b>真 agent</b> 上，用
     * <b>实际注册</b>的写工具名（从 AbilityManager 读出，不用字面量）触发
     * BEFORE_TOOL_CALL，附录含未归档 URL ⇒ 门必须拒。
     *
     * <p>mutation：把 {@code WRITE_TOOL_ID} 改回 {@code "write_artifact"}（或门里改回
     * 字面量）→ 本用例红；上面那些直接喂 rail 的用例照样绿——这正是它们看不见的盲区。
     */
    @Test
    void writerAgentCitationVetoFiresOnRegisteredWriteToolName() {
        SmartResearch sr = SmartResearch.builder()
                .apiKey("dummy").apiBase("http://localhost")
                .searchApiKey("dummy").model("qwen3.8-flash")
                .work(java.nio.file.Path.of("/tmp/sr-test-work"))
                .build();
        var writer = sr.buildRoleAgent(SmartResearch.Role.WRITER, null);
        String registeredWriteTool = toolNames(writer).stream()
                .filter(n -> n.startsWith("write")).findFirst()
                .orElseThrow(() -> new AssertionError("writer 未注册任何 write* 工具"));
        ToolCallInputs write = toolInputs(registeredWriteTool, Map.of("path", SmartResearch.REPORT_PATH, "content",
                        "## 主体\n观点 [1]。\n## 附录\n[1] x — https://never-archived.example/z\n"));
        AgentCallbackContext extra = AgentCallbackContext.builder().agent(writer).inputs(write).build();
        writer.fireCallbackEvent(
                com.openjiuwen.core.singleagent.rail.AgentCallbackEvent.BEFORE_TOOL_CALL, extra);
        assertThat(extra.getExtra().get("_skip_tool"))
                .as("真装配的 writer 上，用实际注册的写工具名 " + registeredWriteTool
                        + " 写含未归档 URL 的附录，引用门必须拒")
                .isEqualTo(true);
        assertThat(String.valueOf(write.getToolResult()))
                .as("拒绝文案回给模型").contains("write rejected");
    }

    /**
     * AbilityManager 可见面工具名（按卡 name）。
     *
     * @param agent 宿主 agent
     * @return 结果值
     */
    private static java.util.List<String> toolNames(
            final com.openjiuwen.core.singleagent.agents.ReActAgent agent) {
        return agent.getAbilityManager().listToolInfo().stream()
                .map(com.openjiuwen.core.foundation.tool.schema.ToolInfo::getName)
                .toList();
    }

    /**
     * 全局 ResourceMgr 清场：裁剪矩阵测试是首个把 suite install 带进
     * 常跑单测的（此前仅 env-gated e2e）——会在全局表留下本类工具实例
     * （file tools 绑不存在的 /tmp 路径 + verifier 的 fork）。当前无
     * 受害者（其余测试均 mock 输入或 remove-先行重注册——模块家风见
     * ResourceMgrIsolationTest），主动清场防序依赖。
     */
    @org.junit.jupiter.api.AfterEach
    void clearGlobalToolTable() {
        for (String id : SmartResearchBridge.ALL_TOOL_IDS) {
            com.openjiuwen.core.runner.Runner.resourceMgr().removeTool(id,
                    null, com.openjiuwen.core.runner.base.TagMatchStrategy.ANY,
                    true);
        }
    }

    /**
     * 分发纪律回归：invoke 必须走到被包装模型的覆写（thinking kwargs
     * 注入所在），且 null callTimeout 被替换、显式值透传。
     * 锁定：super.invoke 直连 client 会静默绕行覆写。
     *
     * @throws Exception 执行异常
     */
    @Test
    void callTimeoutModelDispatchesThroughDelegateOverride() throws Exception {
        class RecordingModel extends com.openjiuwen.core.foundation.llm.Model {
            boolean overrideReached;
            Float seenCallTimeout;

            RecordingModel() {
                super(com.openjiuwen.core.foundation.llm.schema
                                .ModelClientConfig.builder()
                                .clientProvider("OpenAI")
                                .apiKey("dummy").apiBase("http://localhost")
                                .build(),
                        com.openjiuwen.core.foundation.llm.schema
                                .ModelRequestConfig.builder().build());
            }

            @Override
            public CompletionStage<AssistantMessage> invoke(List<BaseMessage> messages, ModelInvokeOptions options) {
                overrideReached = true;
                seenCallTimeout = options.getTimeout();
                return CompletableFuture.completedFuture(null);
            }
        }
        RecordingModel rec = new RecordingModel();
        CallTimeoutModel decorated = new CallTimeoutModel(rec);

        decorated.invoke(List.<BaseMessage>of(), ModelInvokeOptions.builder().build()).toCompletableFuture().join();
        assertThat(rec.overrideReached)
                .as("被包装模型的覆写必须被走到（super.invoke 直连 client "
                        + "会绕过 ToolCallingEnforcingModel 的 thinking 注入）")
                .isTrue();
        assertThat(rec.seenCallTimeout)
                .as("null callTimeout 被替换为兜底 1200s")
                .isEqualTo(1200.0f);

        decorated.invoke(List.<BaseMessage>of(), ModelInvokeOptions.builder().timeout(90F).build())
                .toCompletableFuture().join();
        assertThat(rec.seenCallTimeout)
                .as("调用方显式值透传")
                .isEqualTo(90.0f);
    }

    /**
     * 附录游走的标题切换语义钉（自觉选择的边界）：附录内出现**非 ###** 的标题
     * （含一级 # 形态，如弱模型写「# 参考文献」）即切换出附录——其后的行按正文
     * 处理、不再扫未归档 URL。语义 = 「任何非 ### 标题切换上下文」（与 checker
     * splitSections 同口径）；不扩展到「# 也不切换」——那会让附录吞掉其后全部
     * 正文章节，结构判分面失真更重。层级纪律由 writer 简报的输出结构要求承担。
     */
    @Test
    void nonLevelThreeHeadingInsideAppendixEndsAppendixScan() {
        // 「# 参考文献」切换出附录：其后未归档 URL 行不再被 veto 扫到（钉住现行为）
        SmartResearchRails.WfdPinRail localPin = new SmartResearchRails.WfdPinRail();
        String content = "## 附录\n# 参考文献\n[1] x — https://never-archived.example/z\n";
        AgentCallbackContext extra = new AgentCallbackContext();
        new SmartResearchRails.ResearchCitationVeto(localPin, "out/rpt1.md").beforeToolCall(
                ctx(toolInputs(SmartResearchBridge.WRITE_TOOL_ID, Map.of("path", "out/rpt1.md", "content",
                        content)), extra));
        assertThat(extra.getExtra().containsKey("_skip_tool"))
                .as("一级标题内的未归档 URL 不在附录扫描面（边界钉——改语义先改本用例）")
                .isFalse();
        // 对照：无标题打断时同一行仍被扫到
        AgentCallbackContext extra2 = new AgentCallbackContext();
        new SmartResearchRails.ResearchCitationVeto(localPin, "out/rpt1.md").beforeToolCall(
                ctx(toolInputs(SmartResearchBridge.WRITE_TOOL_ID, Map.of("path", "out/rpt1.md", "content",
                        "## 附录\n[1] x — https://never-archived.example/z\n")), extra2));
        assertThat(extra2.getExtra().containsKey("_skip_tool"))
                .as("附录内未归档 URL 仍须被 veto 拒（对照臂）")
                .isTrue();
    }

    /**
     * 写门路径归一锁（两门同构）：模型写 {@code ./out/rpt1.md}、{@code out//rpt1.md}、
     * {@code .//out/rpt1.md}、{@code out/./rpt1.md}、{@code ././out/rpt1.md} 等形态
     * 与 {@code out/rpt1.md} 指向同一文件，此前的字面比对会放行（fail-open——
     * 4-lens round-P69b：路径形态变异绕过两道写门；round-P69c：补 {@code .//}
     * 循环顺序洞与中段 {@code /./} 段）。{@code ..} 段的词法消解<b>有意不做</b>
     * （见 {@code normalizePathForCompare} javadoc 的边界声明）。
     *
     * <p>mutation：任一门比对去掉 {@code normalizePathForCompare} → 对应变体红；
     * 归一循环顺序退回「先剥 ./ 后折叠 //」→ {@code .//} 变体红。
     */
    @Test
    void writeGatesNormalizePathVariantsBeforeComparison() {
        for (String variant : new String[] {"./out/rpt1.md", "out//rpt1.md",
                ".//out/rpt1.md", "out/./rpt1.md", "././out/rpt1.md",
                "out/rpt1.md/", "out/rpt1.md/.", "out/rpt1.md/./"}) {
            AgentCallbackContext formatExtra = new AgentCallbackContext();
            new SmartResearchRails.CitationFormatGuard("out/rpt1.md").beforeToolCall(
                    ctx(toolInputs(SmartResearchBridge.WRITE_TOOL_ID, Map.of("path", variant, "content",
                            "断言 [十七] 不合规。\n")), formatExtra));
            assertThat(formatExtra.getExtra().get("_skip_tool"))
                    .as("格式门对路径变体 %s 仍须开火（归一后 == 报告路径）", variant)
                    .isEqualTo(true);

            AgentCallbackContext vetoExtra = new AgentCallbackContext();
            new SmartResearchRails.ResearchCitationVeto(
                    new SmartResearchRails.WfdPinRail(), "out/rpt1.md").beforeToolCall(
                    ctx(toolInputs(SmartResearchBridge.WRITE_TOOL_ID, Map.of("path", variant, "content",
                            "## 附录\n[1] x — https://unarchived.example/a\n")), vetoExtra));
            assertThat(vetoExtra.getExtra().get("_skip_tool"))
                    .as("证据门对路径变体 %s 仍须开火（归一后 == 报告路径）", variant)
                    .isEqualTo(true);
        }
    }

    /**
     * 附录标题判据锁（门与 ReportChecker 共用同一函数，此处锁双向）：
     * 标题以「附录」<b>开头</b>才算附录节——正文标题含「附录」二字
     * （如 {@code ## 各厂商附录对比}）不得把其后正文拉进执法面
     * （4-lens round-P69b：子串判定会把正文整段误扫 → 门误拒耗逃生配额）。
     *
     * <p>mutation：{@code isAppendixHeading} 退回 contains 子串 → 第一段红；
     * 改为恒 false → 第二段红。
     */
    @Test
    void appendixJudgeRequiresPrefixHeadingNotSubstringAnywhere() {
        SmartResearchRails.ResearchCitationVeto veto =
                new SmartResearchRails.ResearchCitationVeto(
                        new SmartResearchRails.WfdPinRail(), "out/rpt1.md");
        AgentCallbackContext bodyHeadingExtra = new AgentCallbackContext();
        veto.beforeToolCall(ctx(toolInputs(SmartResearchBridge.WRITE_TOOL_ID, Map.of("path", "out/rpt1.md", "content",
                                "## 各厂商附录对比\n详见 https://not-archived.example/inline\n")), bodyHeadingExtra));
        assertThat(bodyHeadingExtra.getExtra().containsKey("_skip_tool"))
                .as("正文标题含『附录』子串不是附录节——门不得误拒")
                .isFalse();

        AgentCallbackContext appendixExtra = new AgentCallbackContext();
        veto.beforeToolCall(ctx(toolInputs(SmartResearchBridge.WRITE_TOOL_ID, Map.of("path", "out/rpt1.md", "content",
                                "## 附录\n[1] x — https://not-archived.example/a\n")), appendixExtra));
        assertThat(appendixExtra.getExtra().get("_skip_tool"))
                .as("标准附录标题（以『附录』开头）仍须执法")
                .isEqualTo(true);
    }

    /**
     * 入参形态接线锁：真 writer 派发 × <b>生产形态</b> toolArgs（JSON 字符串）。
     * agent-core 唯一生产构造点（AbilityManager 填 {@code ToolCall.getArguments()}）
     * 恒为 JSON 字符串；既有接线用例全喂 Map 形态——「真 agent 派发 × JSON 入参」
     * 组合此前无覆盖（4-lens round-P69b：入参形态轴的接线残余窗）。
     *
     * <p>mutation：{@code argsMap} 不再解析 JSON 字符串 → 门直通、_skip_tool 不置位 → 红。
     */
    @Test
    void writerAgentCitationVetoFiresWithProductionJsonStringArgs() {
        SmartResearch sr = SmartResearch.builder()
                .apiKey("dummy").apiBase("http://localhost")
                .searchApiKey("dummy").model("qwen3.8-flash")
                .work(java.nio.file.Path.of("/tmp/sr-test-work"))
                .build();
        var writer = sr.buildRoleAgent(SmartResearch.Role.WRITER, null);
        ToolCallInputs bad = toolInputs(SmartResearchBridge.WRITE_TOOL_ID,
                "{\"path\":\"out/rpt1.md\",\"content\":\"# 报告\\n## 附录\\n"
                        + "[1] x — https://not-archived.example/a\\n\"}");
        AgentCallbackContext extra = AgentCallbackContext.builder().agent(writer).inputs(bad).build();
        java.util.List<String> lines = captureRailsLog(() -> writer.fireCallbackEvent(
                com.openjiuwen.core.singleagent.rail.AgentCallbackEvent
                        .BEFORE_TOOL_CALL, extra));
        assertThat(extra.getExtra().get("_skip_tool"))
                .as("JSON 字符串（生产形态）入参下证据门仍须开火")
                .isEqualTo(true);
        assertThat(lines.stream().filter(l -> l.startsWith("[srveto] ")).toList())
                .as("且留下 citation 事件行")
                .anySatisfy(l -> assertThat(l).contains("\"gate\":\"citation\""));
    }
}
