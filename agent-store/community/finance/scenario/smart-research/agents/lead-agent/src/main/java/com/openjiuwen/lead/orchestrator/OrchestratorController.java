/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.framework.citation.ReportSourceAppendix;
import com.openjiuwen.lead.conversation.ConversationService;
import com.openjiuwen.lead.conversation.SmallTalkHistoryBuffer;
import com.openjiuwen.lead.mcp.McpServiceConfig;
import com.openjiuwen.lead.mcp.McpServiceRegistry;
import com.openjiuwen.lead.mcp.McpHealthMonitor;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.errors.MinioException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.client.RequestCallback;
import jakarta.servlet.http.HttpServletRequest;
import com.openjiuwen.lead.security.AuthContext;
import com.openjiuwen.lead.security.SessionOwnershipGuard;
import com.openjiuwen.lead.security.UserPrincipal;
import com.openjiuwen.mvp.model.AgentDefinition;
import com.openjiuwen.mvp.model.ReportTemplate;
import com.openjiuwen.mvp.model.AgentDefinition.McpServerEntry;
import com.openjiuwen.mvp.KbClient;
import com.openjiuwen.mvp.runtime.ReportRunner;
import com.openjiuwen.mvp.runtime.LeadDeepAgentRunner;
import com.openjiuwen.mvp.runtime.ProgressLogger;
import com.openjiuwen.mvp.runtime.orchestration.ReportOrchestrator;
import com.openjiuwen.mvp.ProxyLlmClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * OrchestratorController — lead-agent 对前端的 HTTP 入口（框架方案 §4.3 数据流）。
 * 
 * <p>前端只与 lead-agent 通信，不直接接触子 Agent。
 * 流程：用户消息 → 意图识别 → 路由 → A2A 调用子 Agent → 返回报告。
 * 
 * <p>两个端点：
 * <ul>
 *   <li>{@code POST /api/chat} — 同步：等子 Agent 完整生成后一次性返回报告</li>
 *   <li>{@code POST /api/chat/stream} — SSE 流式：透传子 Agent 的 token 流，浏览器打字机渲染</li>
 * </ul>
 * 
 * <p>A2A 调用采用 HTTP 转发 JSON-RPC（与子 Agent /a2a 端点对齐），未装配 A2A SDK 客户端 bean，保持骨架轻量。
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api")
public class OrchestratorController {
    private static final Logger log = LoggerFactory.getLogger(OrchestratorController.class);

    /**
     * T7.2 锚点集：这些 anchor 的按钮组发射后并列追加「🧾 优化中心」入口组（anchor=optimization_center）。
     * 集内不含 optimization_center 本身——追加走同一 sink lambda 时无限递归天然免疫。
     * rewrite_done（T7.4 定向批完成播报）入集：批完成后用户最可能动作=开面板核回执/继续批。
     * optimize_done（2026-10-15 用户拍板 B）入集：优化刚完成正是最可能想进优化中心继续处理的时刻，
     * 与 rewrite_done 同等待遇。前置影响=前端 optCenterAvailable 由「消息流有 optimization_center
     * 组」派生，入集后优化完成态接下来行多出「优化中心」chip。D5 门控仍满足（optimize_done 出自
     * WriteChapterTool 优化路径，本身就是质检/优化能力动线）。
     */
    private static final java.util.Set<String> OC_ENTRY_ANCHORS = java.util.Set.of(
        "qa_result", "optimize_list", "optimize_done", "rating_result", "rewrite_plan",
        "report_done", "rewrite_done");

    /** 单会话思考原文落库上限（字符）：超出丢头部保尾部。前端展示上限 6 万字，DB 留 3 倍余量。 */
    private static final int THINKING_MAX_CHARS = 180_000;

    /** 播报轮分派上限（等会话轮空闲的重试预算：覆盖用户轮/链式播报轮的常规时长；
     *  超时放弃播报，事件已落 DB 兜底）。 */
    private static final long NARRATION_DISPATCH_WAIT_MS = 300_000L;

    /** hold 终态收流前等在飞播报轮收尾的上限（REPORT_COMPLETED 的丰富播报是核心验收项）。 */
    private static final long NARRATION_DRAIN_MS = 180_000L;

    /** 编排器链流保持上限（防御：异常挂死的编排器不该挂住 SSE 一整天）。 */
    private static final long HOLD_STREAM_MAX_MS = 90 * 60_000L;

    /** 编排器进度停滞超时（watchdog）：hold 期间进度文本（N/M）连续无变化超过此阈值→
     * 判定后台 LLM 卡死（上游模型 SSE 永久挂起，!103 同坑；编排器后台线程无 watchdog）→自动 cancel。 */
    private static final long HOLD_STALL_TIMEOUT_MS = 10 * 60_000L;
    /** 把 DeepAgent stream chunk 转成 SSE progress token（narration 人话）。返回推出去的文本（供调用方落库）。
     *  emitterDead：send 失败时置位，通知 consumer loop 客户端已断连（避免在死连接上空跑）。
     *  默认 phase=progress（进度气泡）。指令队列 flush 回复用 dialogue phase（独立对话气泡，一问一答）。
     *  sessionId：仅用于思考流落库（thinking 消息归属哪个会话）。 */

    /** 叙述轮次分段符（2026-10-15）：Markdown 空行=段落，两段叙述之间补它。 */
    private static final String NARRATION_TURN_SEP = "\n\n";

    /** ResponseExtractor&lt;Void&gt; 契约常量：Void 无法构造实例，提取结果恒为 null 且不被调用方消费；
     *  null 收敛为静态常量（G.MET.06：return 不带 null 字面量；G.PRM.10：非方法内临时变量）。 */
    private static final Void NO_RESULT = null;

    /** 已完成/断连的 emitter 首次失败记录表（弱键，emitter 随请求结束被 GC，无泄漏）。
     *  供 safeSendToken 做"仅首次记录"降噪，防 zombie 线程对死 emitter 刷屏。 */
    private static final java.util.Map<SseEmitter, Boolean> DEAD_EMITTERS =
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    /** 从章节名解析章号。支持两种格式：
     *  - 中文格式"第N章 风险提示"（skill.schema.yaml 的 chapter_name，schema 能加载时）
     *  - skill 名"ivr-chapter-risk"（容器内 skills 目录不在工作目录，loadSkillChapterName
     *    fallback 到 skillName 时；skill→章号是固定映射，从 schema chapter_name 推导）
     *  返回 0 表示无法识别。 */

    /** 公共检索伪章名（2026-09-23 公共检索卡片位）：与 mvp ReportAgentFactory.ensureCommonRetrieval
     *  侧 chapterRetrieving(sessionId, 0, "公共检索") 约定一致——ProgressSession 按 name 建键。 */
    private static final String COMMON_RETRIEVAL_CHAPTER_NAME = "公共检索";
    private static final Map<String, Integer> SKILL_CHAPTER_MAP = Map.of(
        "ivr-chapter-conclusion", 1,
        "ivr-chapter-earnings", 2,
        "ivr-chapter-valuation", 3,
        "ivr-chapter-industry", 4,
        "ivr-chapter-company", 5,
        "ivr-chapter-fundraising", 6,
        "ivr-chapter-risk", 7
    );

    /** 意图路由 Agent（2026-09-16）：能答就答，该路由才调 query_agents 工具查在线智能体。 */
    private final IntentRouterAgent intentRouterAgent;
    private final SessionManager sessionManager;

    /** per-session 写作锁：同一会话同时只允许一个 DeepAgent 写作在跑，防止前端重试导致重复执行 */
    private final java.util.Set<String> runningDeepAgentSessions = java.util.Collections.newSetFromMap(
            new java.util.concurrent.ConcurrentHashMap<>());
    private final java.util.Map<String, RunHandle> runningHandles = new java.util.concurrent.ConcurrentHashMap<>();

    /** §10.4 指令队列：写作中（hold）用户消息排队，holdLoop 章边界 flush——DeepAgent 解析意图。
     *  per-session ConcurrentLinkedQueue，用户消息顺序保留。 */
    private final java.util.Map<String, java.util.Queue<String>> messageQueues =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** §10.6 断线恢复方案A：重订阅 emitter 持有者——断线重订阅端点把新 emitter put 进来，
     *  旧 runner 的 chapterContentSink 动态解析此处的活跃 emitter（不绑死请求 emitter），
     *  恢复段落级 token 级实时流。无重订阅时此 Map 无该 session key，sink 退回请求 emitter。 */
    private final java.util.Map<String, SseEmitter> resubscribeEmitters = new java.util.concurrent.ConcurrentHashMap<>(
            );

    /** 重订阅连接的 stopFlag（单飞）：新连接注册时置旧 flag → 旧 poller/hold/心跳随退出，
     *  收尾块 CAS 摘除+complete，不会误伤新连接。 */
    private final java.util.Map<String, java.util.concurrent.atomic.AtomicBoolean> resubscribeStopFlags =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 思考流落库缓冲（sessionId → 缓冲+记账）。批3（2026-09-10）思考流只推 SSE 不落库，
     *  而前端 refreshThread 是**整表替换** messages（DB 版比本地少若干条非持久化消息）→ 思考气泡
     *  轮末/刷新后消失，且条数差让按下标 key 的气泡本地展开态错位（2026-10-13 报障「收起的对话/
     *  思考气泡点不开」+「思考过程轮次结束就消失」）。改为按 phase=thinking 增量 upsert 落库
     *  （与 chapter_chN 同口径，幂等不重复）。 */
    private final java.util.Map<String, ThinkingBuf> thinkingBufs = new java.util.concurrent.ConcurrentHashMap<>();
    private final FallbackHandler fallback;

    /** P-1 大纲闸门服务（§3 双入口：REST OutlineController + DeepAgent 工具汇聚此实现） */
    private final com.openjiuwen.lead.admin.outline.OutlineService outlineService;

    /** §10.5 ETA 服务（章耗时记录 + 中位数估算）。 */
    private final com.openjiuwen.lead.admin.eta.EtaService etaService;

    /** 会话属主越权守卫（PR-2/3，IDOR/BOLA）：body/path 里的 sessionId 属他人 → 404（不泄露存在性）。 */
    private final SessionOwnershipGuard ownershipGuard;
    private final RegistryService registry;
    private final McpServiceRegistry mcpServiceRegistry;
    private final McpHealthMonitor mcpHealthMonitor;
    private final com.openjiuwen.lead.admin.knowledge.KnowledgeBaseRegistry knowledgeBaseRegistry;
    private final ConversationService conversationService;

    /** 欢迎页闲聊历史缓冲（不建会话场景的多轮上下文，见 SmallTalkHistoryBuffer 类注释）。 */
    private final SmallTalkHistoryBuffer smallTalkHistoryBuffer;

    /** lead→子智能体 A2A conversationHistory 条数上限（buildConversationHistory 取最近 N 条
     *  user/assistant 纯文本，章节/进度等业务 phase 已过滤）。默认 50 条 = 25 轮问答
     *  （2026-09-27 用户定案「提到 25 轮」；原 10 条 ≈ 5 轮——长会话"这两节/跟刚才一样"
     *  类指代超出窗口即理解靠猜）。可用环境变量 AGENT_CONVERSATION_HISTORY_LIMIT 覆盖。 */
    @Value("${agent.conversation-history-limit:50}")
    private int conversationHistoryLimit;
    private final MinioClient minio;
    private final com.openjiuwen.lead.llm.LlmClient llmClient;
    private final com.openjiuwen.lead.admin.agentbuilder.AgentBuilderService agentBuilderService;

    /** 进程内 KB 客户端工厂：按 agent-def.json 的 kb[0].name 创建直连 RagClient 的 KbClient（无需 JWT）。 */
    private final InternalKbClient.Factory internalKbClientFactory;

    /** 用户 KB Repository（动态注入用户个人知识库）。 */
    private final com.openjiuwen.lead.user.UserKnowledgeBaseRepository userKbRepo;

    /** 报告 PDF 导出服务（框架公共能力） */
    private final ReportExportService reportExportService;

    private final RestTemplate rest = new RestTemplate();

    /** 流式调用子 Agent 专用：不缓冲响应，长超时，用于 SSE 透传。 */
    private final RestTemplate streamingRest;
    private final ObjectMapper mapper = new ObjectMapper();
    private final SimpleAsyncTaskExecutor streamExec = new SimpleAsyncTaskExecutor("a2a-stream-");

    /** 框架→子 Agent 内部调用凭证（与 JwtAuthFilter 的 registry.service-token 同源，改 .env 后此处自动同步）。 */
    @org.springframework.beans.factory.annotation.Value("${registry.service-token:}")
    private String serviceToken;

    /** 报告写作助手对话提示词（报告会话中闲聊/追问时用，改 AGENT_CHAT_PROMPT 环境变量重启生效）。 */
    @org.springframework.beans.factory.annotation.Value("${lead.agent-chat.prompt:}")
    private String agentChatPrompt;

    /** MinIO uploads bucket（用户上传文件存储，子智能体 HTTP 下载）。 */
    @org.springframework.beans.factory.annotation.Value("${minio.uploads-bucket:uploads}")
    private String uploadsBucket;

    /** lead-agent 对外地址（下发给子智能体的 downloadUrl 拼完整 URL 用，host 网络下 localhost:8080）。 */
    @org.springframework.beans.factory.annotation.Value("${lead-agent.base-url:http://localhost:8080}")
    private String leadBaseUrl;

    public OrchestratorController(IntentRouterAgent intentRouterAgent,
                                  SessionManager sessionManager, FallbackHandler fallback,
                                  RegistryService registry, McpServiceRegistry mcpServiceRegistry,
                                  McpHealthMonitor mcpHealthMonitor,
                                  com.openjiuwen.lead.admin.knowledge.KnowledgeBaseRegistry knowledgeBaseRegistry,
                                  ConversationService conversationService,
                                  SmallTalkHistoryBuffer smallTalkHistoryBuffer,
                                  MinioClient minio,
                                  com.openjiuwen.lead.llm.LlmClient llmClient,
                                  com.openjiuwen.lead.admin.agentbuilder.AgentBuilderService agentBuilderService,
                                  InternalKbClient.Factory internalKbClientFactory,
                                  com.openjiuwen.lead.user.UserKnowledgeBaseRepository userKbRepo,
                                  ReportExportService reportExportService,
                                  com.openjiuwen.lead.admin.outline.OutlineService outlineService,
                                  com.openjiuwen.lead.admin.eta.EtaService etaService,
                                  SessionOwnershipGuard ownershipGuard) {
        this.intentRouterAgent = intentRouterAgent;
        this.sessionManager = sessionManager;
        this.fallback = fallback;
        this.registry = registry;
        this.mcpServiceRegistry = mcpServiceRegistry;
        this.mcpHealthMonitor = mcpHealthMonitor;
        this.knowledgeBaseRegistry = knowledgeBaseRegistry;
        this.conversationService = conversationService;
        this.smallTalkHistoryBuffer = smallTalkHistoryBuffer;
        this.minio = minio;
        this.llmClient = llmClient;
        this.agentBuilderService = agentBuilderService;
        this.internalKbClientFactory = internalKbClientFactory;
        this.userKbRepo = userKbRepo;
        this.reportExportService = reportExportService;
        this.outlineService = outlineService;
        this.etaService = etaService;
        this.ownershipGuard = ownershipGuard;
        // 思考流按轮次分气泡（2026-10-13）：用户消息落库 = 新轮次开始 → 复位本轮思考缓冲。
        // 挂在这里而不是各用户消息落库点（8+ 处，逐处挂钩必漏）；与前端 started 事件同口径。
        conversationService.setUserTurnSink(this::clearThinking);
        // 流式 RestTemplate：读超时为 0（SSE 长连接可能持续数十秒），用 execute+ResponseExtractor 流式读响应
        org.springframework.http.client.SimpleClientHttpRequestFactory sf =
                new org.springframework.http.client.SimpleClientHttpRequestFactory();
        sf.setConnectTimeout(10_000);
        sf.setReadTimeout(0);
        this.streamingRest = new RestTemplate(sf);
    }

    /**
     * per-session 运行句柄：客户端断连（停止按钮/关页）时，心跳 ping 失败 → 取句柄 abort runner。
     * runWithDeepAgent 构造 runner 后注册，finally 注销。键=sessionId。
     */
    private record RunHandle(com.openjiuwen.mvp.runtime.LeadDeepAgentRunner runner,
                            java.util.concurrent.atomic.AtomicBoolean stopFlag,
                            SseEmitter emitter) {}
    /** 单会话思考缓冲 + 差量记账（appended 单调递增，截断后仍可判断"有没有新增"）。 */
    private static final class ThinkingBuf {
        final StringBuilder text = new StringBuilder();
        long appended;         // 累计追加字符数（单调）
        long flushedAppended;  // 上次落库时的 appended
        boolean isMessageStarted; // 本轮是否已建过 thinking 消息（未建 → 首次落库用 append 新建一条）
    }

    /**
     * 启动时清理上一次运行残留的 /tmp/skills-runtime-* 临时目录。
     * streamInternalPregel 的 finally 不再删 skillsDir（DeepAgent taskLoop 后台残留会用），故启动时兜底清理。 
     */
    @jakarta.annotation.PostConstruct
    public void cleanupStaleSkillsDirs() {
        try {
            java.nio.file.Path tmp = java.nio.file.Path.of(System.getProperty("java.io.tmpdir"));
            java.util.stream.Stream<java.nio.file.Path> dirs = java.nio.file.Files.list(tmp)
                .filter(p -> {
                    String name = p.getFileName().toString();
                    return name.startsWith("skills-runtime-") && java.nio.file.Files.isDirectory(p);
                });
            int[] count = {0};
            dirs.forEach(p -> {
                try {
                    java.nio.file.Files.walk(p).sorted(Comparator.reverseOrder())
                        .map(java.nio.file.Path::toFile).forEach(java.io.File::delete);
                    count[0]++;
                } catch (IOException ignored) {
                    // 可忽略：启动清理残留临时目录时单个文件删除失败（被占用/已消失），不影响其余目录清理与启动流程
                }
            });
            if (count[0] > 0) {
                log.info("Startup cleanup: deleted {} residual skills-runtime temp dirs", count[0]);
            }
        } catch (IOException e) {
            log.debug("Startup cleanup skills-runtime dir failed: {}", e.getMessage());
        }
    }
    // ===================== 同步端点 =====================

    /**
     * 执行 chat 相关逻辑。
     *
     * @param req 请求。
     * @param httpRequest HTTP请求。
     * @return 返回处理结果。
     */
    @PostMapping("/chat")
    public ChatResponse chat(@RequestBody ChatRequest req, HttpServletRequest httpRequest) {
        // 越权守卫（PR-2）：body 里他人 sessionId → 404；空/全新会话放行
        ownershipGuard.requireOwner(httpRequest, req.getSessionId());
        // 从 JWT 取真实身份，覆盖前端 body（防伪造）
        applyPrincipal(req, httpRequest);
        String sessionId = sessionManager.ensureSession(req.getSessionId(), req.getUserId(), req.getRole());

        // 管理后台「对话测试」直连：req.agentType 非空且该 Agent online 时，跳过能力路由直接路由（测试场景）。
        // 用户侧前端不传 agentType，走意图路由 Agent（能答就答，该路由才调 query_agents 查在线智能体）。
        RouteDecision decision = resolveRoute(req, sessionId, resolveBoundAgent(req).orElse(null));
        if (decision.early() != null) {
            return decision.early();
        }
        return chatToAgent(sessionId, req, decision);
    }

    /**
     * 从 JWT 取真实身份覆盖前端 body（防伪造）。
     *
     * @param req 请求。
     * @param httpRequest HTTP请求。
     */
    private void applyPrincipal(ChatRequest req, HttpServletRequest httpRequest) {
        UserPrincipal p = AuthContext.current(httpRequest).orElse(null);
        if (p != null) {
            req.setUserId(p.userId());
            req.setRole(p.roleId());
        }
    }

    /**
     * 解析本轮路由：直连智能体 / 已绑定智能体 / 意图路由 Agent。
     *
     * @param req 请求。
     * @param sessionId 会话ID。
     * @param boundEntry 直连智能体（管理后台对话测试，可为 null）。
     * @return 路由决策（early 非空表示已直接应答，无需转发）。
     */
    private RouteDecision resolveRoute(ChatRequest req, String sessionId, RegistryService.AgentEntry boundEntry) {
        if (boundEntry != null) {
            // 管理后台直连
            return RouteDecision.of(boundEntry, "bound:" + boundEntry.getAgentId(), null);
        }
        // 意图路由 Agent（2026-09-16）：模型能答就答（answer），要生成报告才调 query_agents 工具（route）
        IntentRouterAgent.RouteOrAnswer roa = routeOrAnswer(req, sessionId).orElse(null);
        RegistryService.AgentEntry bound = boundAgent(sessionId).orElse(null);
        if (bound == null) {
            // 未绑定：answer→平台回答，route→转发
            return routeUnbound(req, sessionId, roa);
        }
        // === 已绑定智能体：会话范围守卫 ===
        return routeBound(req, sessionId, roa, bound);
    }

    /**
     * 调用意图路由 Agent；LLM 不可用/空返回时降级为空 Optional（调用方按闲聊处理）。
     *
     * @param req 请求。
     * @param sessionId 会话ID。
     * @return 路由结果，失败为 empty。
     */
    private Optional<IntentRouterAgent.RouteOrAnswer> routeOrAnswer(ChatRequest req, String sessionId) {
        try {
            return Optional.ofNullable(
                    intentRouterAgent.routeOrAnswer(req.getMessage(), historyForIntentRouting(sessionId)));
        } catch (IllegalStateException e) {
            // 边界兜底：意图路由 Agent 空返回/LLM 不可用（routeOrAnswer 仅抛 IllegalStateException），降级平台回答
            log.warn("intent route failed, fallback: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 未绑定智能体时的路由：闲聊直接平台回答，命中则建会话并转存欢迎页闲聊历史。
     *
     * @param req 请求。
     * @param sessionId 会话ID。
     * @param roa 意图路由结果（可为 null）。
     * @return 路由决策。
     */
    private RouteDecision routeUnbound(ChatRequest req, String sessionId, IntentRouterAgent.RouteOrAnswer roa) {
        if (roa == null || roa.isAnswer()) {
            // 欢迎页闲聊不落历史：answer 不建会话不落库（跳转子智能体后才建会话）；
            // 问答记入闲聊缓冲，多轮上下文经 historyForIntentRouting 续上（2026-09-17 修复）
            String reply = roa != null ? roa.text() : fallback.noIntentMatched();
            smallTalkHistoryBuffer.appendRound(sessionId, req.getMessage(), reply);
            return RouteDecision.done(new ChatResponse(sessionId, reply, null));
        }
        RegistryService.AgentEntry matched = registry.get(roa.agentId()).orElse(null);
        if (matched == null) {
            // 未命中可用智能体（无跳转）→ 不落库（同欢迎页闲聊不落历史语义）
            return RouteDecision.done(new ChatResponse(sessionId, fallback.noAvailableAgent(), null));
        }
        // 路由命中：欢迎页闲聊历史不丢——转存进会话再清缓冲（防双源混串语义不变）。
        // 不转存则 DeepAgent/意图层只见本轮"第一个"，不知道前面聊的示例出行尽调
        // （2026-09-27 用户实证）。ensureConversation 幂等，命中点提前建无副作用。
        List<Map<String, Object>> smallTalkHistory = smallTalkHistoryBuffer.history(sessionId);
        smallTalkHistoryBuffer.clear(sessionId);
        ensureConversation(conversationInit(sessionId, req, req.getAgentType(), matched));
        persistSmallTalkHistory(sessionId, smallTalkHistory);
        return RouteDecision.of(matched, "cap:" + matched.getAgentId(), smallTalkHistory);
    }

    /**
     * 已绑定智能体时的路由：闲聊由 lead 拦截，写作型直接转发，跨类型询问切换。
     *
     * @param req 请求。
     * @param sessionId 会话ID。
     * @param roa 意图路由结果（可为 null）。
     * @param bound 当前绑定的智能体。
     * @return 路由决策。
     */
    private RouteDecision routeBound(ChatRequest req, String sessionId, IntentRouterAgent.RouteOrAnswer roa,
            RegistryService.AgentEntry bound) {
        if (roa == null || roa.isAnswer()) {
            // 闲聊/一般问题 → lead 拦截，平台回答
            String reply = roa != null ? roa.text() : fallback.noIntentMatched();
            ensureConversation(conversationInit(sessionId, req, req.getAgentType(), null));
            conversationService.appendMessage(sessionId, "user", req.getMessage(), null);
            conversationService.appendMessage(sessionId, "assistant", reply, "平台助手");
            return RouteDecision.done(new ChatResponse(sessionId, reply, null));
        }
        if (isWritingAgent(bound)) {
            // 写作型 Agent 已绑定：写作类请求直接转发，不跑 LLM 能力重选 + 超范围切换（见 chatStream 注释）
            return RouteDecision.of(bound, "bound:" + bound.getAgentId(), null);
        }
        if (!roa.agentId().equals(bound.getAgentId())) {
            // 超范围 → lead 询问切换
            RegistryService.AgentEntry target = registry.get(roa.agentId()).orElse(null);
            String reply = buildOutOfScopeReply(bound, target, bound.getDisplayName(),
                    target != null ? target.getDisplayName() : "其他类型报告");
            ensureConversation(conversationInit(sessionId, req, null, null));
            conversationService.appendMessage(sessionId, "user", req.getMessage(), null);
            conversationService.appendMessage(sessionId, "assistant", reply, "平台助手");
            return RouteDecision.done(new ChatResponse(sessionId, reply, null));
        }
        // 同类 → 转发绑定智能体
        return RouteDecision.of(bound, "bound:" + bound.getAgentId(), null);
    }

    /**
     * 按路由结果转发：内部写作引擎直调，否则走 A2A 同步调用。
     *
     * @param sessionId 会话ID。
     * @param req 请求。
     * @param decision 路由决策。
     * @return 应答。
     */
    private ChatResponse chatToAgent(String sessionId, ChatRequest req, RouteDecision decision) {
        RegistryService.AgentEntry entry = decision.entry();
        String agentEndpoint = entry.getEndpoint();

        // internal://example.internal/ 内部 Agent：不走 A2A HTTP，直接调用报告写作引擎。
        // 欢迎页闲聊转正的首跑把闲聊轮次拼进 query 背景（DeepAgent 协调层只看 query，
        // checkpointer 首跑为空——不拼则只见"第一个"不知前情）。
        if (agentEndpoint != null && agentEndpoint.startsWith("internal://example.internal/")) {
            return chatInternalPregel(sessionId, entry, req,
                    composeFirstRoundQuery(decision.smallTalkHistory(), req.getMessage()));
        }

        // 会话不存在则自动建（用 sessionId 作 conversation id，前端 thread.id 对齐）
        ensureConversation(conversationInit(sessionId, req, req.getAgentType(), entry));
        // 用户消息落库
        conversationService.appendMessage(sessionId, "user", req.getMessage(), null);

        long t0 = System.currentTimeMillis();
        boolean isSuccess = false;
        try {
            // C3 上下文注入已在 buildSendMessage 内（params.context），不再文本前缀拼接
            String payload = buildSendMessage(new SendMessageRequest(sessionId, req.getMessage(), "SendMessage",
                    req.getUserId(), req.getRole(), req.getTenantId(), entry));
            // C5 认证透传：请求头带 X-User-Id/X-User-Role/X-Tenant-Id/X-Service-Token
            HttpEntity<String> entity = authEntity(payload, req.getUserId(), req.getRole(), req.getTenantId());

            ResponseEntity<String> resp = rest.postForEntity(agentEndpoint + "/a2a", entity, String.class);
            String report = extractArtifactText(resp.getBody()).orElse(null);
            isSuccess = report != null && !report.isBlank();
            if (isSuccess) {
                // 跨 Agent 上下文共享：把本次输出写入 session，供后续 Agent 读取
                sessionManager.setContext(sessionId, "previous_agent_output", report);
                // Agent 回复落库（conversation 持久化）
                conversationService.appendMessage(sessionId, "assistant", report, entry.getDisplayName());
                log.info("Session={} route={} -> report {} chars", sessionId, decision.label(), report.length());
                return new ChatResponse(sessionId, report, agentEndpoint);
            }
            return new ChatResponse(sessionId,
                    "智能体已受理但暂未返回最终报告（状态：" + extractState(resp.getBody()) + "）", agentEndpoint);
        } catch (RestClientException | JsonProcessingException e) {
            // 边界兜底：A2A 同步跨服务调用（HTTP 层 RestClientException）+ payload 序列化失败
            log.warn("A2A call to {} failed: {}", agentEndpoint, e.getMessage());
            return new ChatResponse(sessionId, fallback.agentException(agentEndpoint), agentEndpoint);
        } finally {
            // 记录调用统计（4 因子路由用：延迟 + 成败）
            registry.recordCall(entry.getAgentId(), entry.getEndpoint(), System.currentTimeMillis() - t0, isSuccess);
        }
    }

    // ===================== SSE 流式端点 =====================

    /**
     * 流式对话：透传子 Agent 的 A2A SSE 流给浏览器。
     * <p>浏览器用 fetch + ReadableStream 读取，逐 token 渲染。
     * <p>SSE 事件格式：{@code event:token\ndata:{"text":"片段"}}；
     * 结束时 {@code event:done\ndata:{"sessionId":...,"endpoint":...}}。
     *
     * @param req 请求。
     * @param httpRequest HTTP请求。
     * @return 返回处理结果。
     */
    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@RequestBody ChatRequest req, HttpServletRequest httpRequest) {
        // 越权守卫（PR-2）：body 里他人 sessionId → 404；必须在创建 emitter 前抛（否则 emitter 泄漏挂到超时）
        ownershipGuard.requireOwner(httpRequest, req.getSessionId());
        SseEmitter emitter = new SseEmitter(2_400_000L); // 40 分钟超时（IVR 7 章连跑，对齐 spring.mvc.async.request-timeout）

        // 从 JWT 取真实身份，覆盖前端 body（防伪造）。异步线程前捕获 principal。
        UserPrincipal p = AuthContext.current(httpRequest).orElse(null);
        if (p != null) {
            req.setUserId(p.userId());
            req.setRole(p.roleId());
        }
        String sessionId = sessionManager.ensureSession(req.getSessionId(), req.getUserId(), req.getRole());
        // 按节渲染能力协商（2026-09-22）：URL ?sections=1 与 body sections:true 等价
        if ("1".equals(httpRequest.getParameter("sections"))) {
            req.setSections(true);
        }

        // 异步执行路由 + 转发，emitter 立即返回让前端收到 SSE 头。
        // 原路由逻辑（recognizeCapability LLM 调用）在 emitter 返回前同步执行，
        // 前端连 SSE 头都收不到只能干等 2-3s；改为异步后每一步都推 progress 到前端。
        streamExec.execute(() -> doRouteAndStream(emitter, sessionId, req));

        return emitter;
    }

    /**
     * 异步路由 + 流式转发：每一步推 progress token 到前端，消除干等感。 
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @param req 请求。
     */
    private void doRouteAndStream(SseEmitter emitter, String sessionId, ChatRequest req) {
        try {
            // 2026-09-16 欢迎页闲聊不落历史（用户定）：会话只在路由到子智能体后才创建。
            // 顶部不再无条件 ensureConversation+落用户消息——answer(闲聊)分支纯 SSE 推送不落库；
            // 只有 route 分支才 ensureConversation(绑定 agent)+落用户消息（见下方公共段）。
            // 管理后台「对话测试」直连：req.agentType 非空且该 Agent online 时，跳过意图识别直接路由。
            // 用户侧前端不传 agentType，走能力路由：LLM 结合上下文 + 子智能体注册的能力说明判断匹配。
            RegistryService.AgentEntry boundEntry = resolveBoundAgent(req).orElse(null);
            RegistryService.AgentEntry currentBound = boundAgent(sessionId).orElse(null);

            // started 事件表示"已确定路由到某 agent"。只在已绑定/直连(agentId 非空)时立即发；
            // 未绑定时推迟到路由确定后发(带命中 agent 的 agentId)，闲聊不发(让前端靠 smalltalk 事件留欢迎页)。
            // 前端 onStarted:agentId 非空才跳三栏,空串只标记 roundClosed。
            boolean isStartedSent = sendStartedIfResolved(emitter, boundEntry, currentBound);
            StreamRoute route = resolveStreamRoute(emitter, sessionId, req,
                    new BoundTarget(boundEntry, currentBound, isStartedSent));
            if (route.isReplied()) {
                return;
            }
            emitProgressToken(emitter, "构建会话上下文…\n");
            dispatchStream(emitter, sessionId, req, route);
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：编排主体混合多类操作（SSE/A2A/落库），无法唯一收窄
            log.warn("chat/stream routing failed: {}", e.getMessage());
            // 平台无可用模型 → 用户友好文案（识别特征沿 cause 链）；否则原技术文案
            String friendly = modelUnavailableFriendly(e, "对话模型").orElse(null);
            sendError(emitter, sessionId, null, friendly != null ? friendly : "路由异常: " + e.getMessage());
        }
    }

    /**
     * 已确定路由到某 agent 时发送 started 事件（直连/已绑定场景）。
     *
     * @param emitter 发射器。
     * @param boundEntry 直连智能体（可为 null）。
     * @param currentBound 会话已绑定智能体（可为 null）。
     * @return 是否已发送。
     */
    private boolean sendStartedIfResolved(SseEmitter emitter, RegistryService.AgentEntry boundEntry,
            RegistryService.AgentEntry currentBound) {
        RegistryService.AgentEntry started = boundEntry != null ? boundEntry : currentBound;
        if (started == null) {
            return false;
        }
        sendStartedEvent(emitter, started);
        return true;
    }

    /**
     * 发送 started 事件（前端据此跳转三栏）。
     *
     * @param emitter 发射器。
     * @param entry 智能体。
     */
    private void sendStartedEvent(SseEmitter emitter, RegistryService.AgentEntry entry) {
        sendSseEvent(emitter, "started", "{\"agentId\":\"" + jsonEscape(entry.getAgentId())
                + "\",\"agentName\":\"" + jsonEscape(entry.getDisplayName()) + "\"}");
    }

    /**
     * 流式路由解析：直连 / 已绑定 / 意图路由 Agent（未绑定）。
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @param req 请求。
     * @param target 绑定目标快照（直连 / 已绑定 / 是否已发 started）。
     * @return 流式路由结果（isReplied=true 表示已直接应答，调用方结束）。
     */
    private StreamRoute resolveStreamRoute(SseEmitter emitter, String sessionId, ChatRequest req, BoundTarget target) {
        if (target.direct() != null) {
            // 直连模式（管理后台对话测试）
            emitProgressToken(emitter, "直连到 " + target.direct().getDisplayName() + "…\n");
            return StreamRoute.of(target.direct(), "bound:" + target.direct().getAgentId(), null);
        }
        if (target.current() != null) {
            // === 已绑定智能体：跳过意图识别，直接转发，所有会话交该 agent 处理 ===
            // 不跑意图路由 Agent（省一次 LLM + 不判 answer/超范围），闲聊/进度/写作都交给
            // 绑定的 agent。DeepAgent 靠 DialogueStopRail 保证对话回答(answer)时不循环。
            // 未绑定才走意图路由 Agent（下面的 else 分支）。
            // 切换 agent 由前端重新选智能体入口完成，不靠 lead 超范围自动切换。
            if (!target.isStartedSent()) {
                sendStartedEvent(emitter, target.current());
            }
            emitProgressToken(emitter, "继续 " + target.current().getDisplayName() + "…\n");
            return StreamRoute.of(target.current(), "bound:" + target.current().getAgentId(), null);
        }
        return routeStreamUnbound(emitter, sessionId, req, target.isStartedSent());
    }

    /**
     * 未绑定时的流式路由：意图路由 Agent——模型能答就答（answer），要生成报告才调 query_agents 工具（route）。
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @param req 请求。
     * @param isStartedSent 是否已发送 started 事件。
     * @return 流式路由结果（isReplied=true 表示已直接应答，调用方结束）。
     */
    private StreamRoute routeStreamUnbound(SseEmitter emitter, String sessionId, ChatRequest req,
            boolean isStartedSent) {
        emitProgressToken(emitter, "理解中…\n");
        IntentRouterAgent.RouteOrAnswer roa;
        try {
            roa = intentRouterAgent.routeOrAnswer(req.getMessage(), historyForIntentRouting(sessionId));
        } catch (IllegalStateException e) {
            // 边界兜底：意图路由 Agent 空返回/LLM 不可用（routeOrAnswer 仅抛 IllegalStateException），降级寒暄
            log.warn("intent route failed, fallback to smalltalk: {}", e.getMessage());
            roa = IntentRouterAgent.RouteOrAnswer.answer(fallback.noIntentMatched());
        }
        if (roa.isAnswer()) {
            // 闲聊/一般问题:不发 started(前端靠 smalltalk 事件留欢迎页弹气泡,不跳三栏)。
            // 欢迎页闲聊不落历史：不建会话不落库，纯 SSE 推送（前端 chatBubbles 临时气泡）；
            // 问答记入闲聊缓冲，多轮上下文经 historyForIntentRouting 续上（2026-09-17 修复）。
            smallTalkHistoryBuffer.appendRound(sessionId, req.getMessage(), roa.text());
            emitProgressToken(emitter, "平台助手回复中…\n");
            pushAssistantAnswer(emitter, sessionId, roa.text());
            return StreamRoute.alreadyReplied();
        }
        RegistryService.AgentEntry matched = registry.get(roa.agentId()).orElse(null);
        if (matched == null) {
            sendError(emitter, sessionId, null, fallback.noAvailableAgent());
            return StreamRoute.alreadyReplied();
        }
        // 路由命中：欢迎页闲聊历史不丢——转存进会话再清缓冲（防双源混串语义不变）。
        // 不转存则 DeepAgent 协调层只见本轮"第一个"，不知道前面聊的示例出行尽调
        // （2026-09-27 用户实证）。ensureConversation 幂等，命中点提前建无副作用。
        List<Map<String, Object>> smallTalkHistory = smallTalkHistoryBuffer.history(sessionId);
        smallTalkHistoryBuffer.clear(sessionId);
        ensureConversation(conversationInit(sessionId, req, matched.getAgentId(), matched));
        persistSmallTalkHistory(sessionId, smallTalkHistory);
        // 未绑定业务命中:现在才发 started(带命中 agent 的 agentId),前端据此跳三栏。
        if (!isStartedSent) {
            sendStartedEvent(emitter, matched);
        }
        emitProgressToken(emitter, "意图识别完成 → 路由到 " + matched.getDisplayName() + "\n");
        return StreamRoute.of(matched, "cap:" + matched.getAgentId(), smallTalkHistory);
    }

    /**
     * 建会话、落用户消息后按目标类型分发：内部写作引擎 or A2A 流式转发。
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @param req 请求。
     * @param route 流式路由结果。
     */
    private void dispatchStream(SseEmitter emitter, String sessionId, ChatRequest req, StreamRoute route) {
        RegistryService.AgentEntry entry = route.entry();
        // 构建会话上下文 + 转发（路由确定后：建会话绑定 agent + 落用户消息）
        ensureConversation(conversationInit(sessionId, req, entry.getAgentId(), entry));
        // user 消息落库（原顶部统一落库移到路由分支——欢迎页闲聊不落库，只有路由才落。
        // streamFromAgent/streamInternalPregel 的 user 落库由本处统一负责，不再重复落。）
        conversationService.appendMessage(sessionId, "user", req.getMessage(), null);

        if (entry.getEndpoint() != null && entry.getEndpoint().startsWith("internal://example.internal/")) {
            emitProgressToken(emitter, "启动内部写作引擎…\n");
            streamInternalPregel(new InternalStreamTarget(emitter, sessionId, entry, route.label()),
                    new InternalStreamUser(composeFirstRoundQuery(route.smallTalkHistory(), req.getMessage()),
                            req.getUserId(), req.getRole(), req.isSections()));
        } else {
            emitProgressToken(emitter, "转发到 " + entry.getDisplayName() + "…\n");
            streamFromAgent(new AgentStreamTarget(emitter, sessionId, entry, route.label()),
                    new AgentStreamUser(req.getMessage(), req.getUserId(), req.getRole(), req.getTenantId()));
        }
    }

    /**
     * 同步路由决策：early 非空表示已直接应答；否则按 entry/label 转发。
     *
     * @param early 已作答的响应（非空即结束）。
     * @param entry 目标智能体。
     * @param label 路由标签（统计用）。
     * @param smallTalkHistory 欢迎页闲聊轮次（internal 首跑拼 query 背景用）。
     */
    private record RouteDecision(ChatResponse early, RegistryService.AgentEntry entry, String label,
            List<Map<String, Object>> smallTalkHistory) {

        /**
         * 已直接应答的决策。
         *
         * @param response 应答。
         * @return 决策。
         */
        static RouteDecision done(ChatResponse response) {
            return new RouteDecision(response, null, null, null);
        }

        /**
         * 需转发的决策。
         *
         * @param entry 目标智能体。
         * @param label 路由标签。
         * @param smallTalkHistory 欢迎页闲聊轮次。
         * @return 决策。
         */
        static RouteDecision of(RegistryService.AgentEntry entry, String label,
                List<Map<String, Object>> smallTalkHistory) {
            return new RouteDecision(null, entry, label, smallTalkHistory);
        }
    }

    /**
     * 流式路由结果。
     *
     * @param entry 目标智能体。
     * @param label 路由标签（统计用）。
     * @param smallTalkHistory 欢迎页闲聊轮次（internal 首跑拼 query 背景用）。
     * @param isReplied 是否已直接应答（调用方应结束）。
     */
    private record StreamRoute(RegistryService.AgentEntry entry, String label,
            List<Map<String, Object>> smallTalkHistory, boolean isReplied) {

        /**
         * 已直接应答的结果。
         *
         * @return 结果。
         */
        static StreamRoute alreadyReplied() {
            return new StreamRoute(null, null, null, true);
        }

        /**
         * 需转发的路由结果。
         *
         * @param entry 目标智能体。
         * @param label 路由标签。
         * @param smallTalkHistory 欢迎页闲聊轮次。
         * @return 结果。
         */
        static StreamRoute of(RegistryService.AgentEntry entry, String label,
                List<Map<String, Object>> smallTalkHistory) {
            return new StreamRoute(entry, label, smallTalkHistory, false);
        }
    }

    /**
     * 流式路由的绑定目标快照。
     *
     * @param direct 直连智能体（管理后台对话测试，可为 null）。
     * @param current 会话已绑定智能体（可为 null）。
     * @param isStartedSent 是否已发送 started 事件。
     */
    private record BoundTarget(RegistryService.AgentEntry direct, RegistryService.AgentEntry current,
            boolean isStartedSent) {
    }

    /**
     * 推送 progress 步骤 token 到前端（phase='progress'，前端 ProgressBubble 累积展示）。
     *
     * @param emitter 发射器。
     * @param text 文本。
     */
    private void emitProgressToken(SseEmitter emitter, String text) {
        try {
            String data = "{\"text\":" + mapper.writeValueAsString(text) + ",\"phase\":\"progress\"}";
            emitter.send(SseEmitter.event().name("token").data(data));
        } catch (IOException | IllegalStateException ignored) {
            // 边界兜底：SSE 客户端断连（IOException）或 emitter 已完成（IllegalStateException），静默忽略
        }
    }

    /**
     * 解析被测智能体（仅管理后台「对话测试」用：req.agentType 显式指定时直连，跳过意图识别）。
     * <p>只认 req.agentType（管理测试显式传入），不查 conversation 表——用户侧历史会话虽绑定 agent_type，
     * 但用户侧前端不传 agentType，追问仍走意图识别（带历史语境），不被会话绑定绕过。
     *
     * @param req 请求。
     * @return 已注册且 online 的 AgentEntry；无则空 Optional（走意图识别）。
     */
    private java.util.Optional<RegistryService.AgentEntry> resolveBoundAgent(ChatRequest req) {
        String agentId = req.getAgentType();
        if (agentId == null || agentId.isBlank()) {
            return java.util.Optional.empty();
        }
        RegistryService.AgentEntry entry = registry.get(agentId).orElse(null);
        return (entry != null && "online".equals(entry.getStatus()))
                ? java.util.Optional.of(entry) : java.util.Optional.empty();
    }

    // ===================== 文件上传统一服务（报告生成刚需） =====================

    /**
     * 文件上传：用户上传财报/招股书等材料，框架存储后返回引用，写入会话上下文。
     * <p>后续 chat 时，文档引用经 A2A params.context.uploadedDocuments 传给子 Agent。
     * <p>当前存本地目录（简单跑通），后续接 MinIO（docker-compose 已有）。
     *
     * @param file 上传的文件
     * @param sessionId 会话 ID（可空，空则创建新会话）
     * @param httpRequest HTTP请求。
     * @return 上传响应（文件引用 + 会话 ID）
     */
    @PostMapping(value = "/upload", consumes = org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE)
    public UploadResponse upload(@org.springframework.web.bind.annotation.RequestPart(
            "file") org.springframework.web.multipart.MultipartFile file,
                                 @org.springframework.web.bind.annotation.RequestParam(value = "sessionId", required =
                                         false) String sessionId,
                                 HttpServletRequest httpRequest) {
        if (file == null || file.isEmpty()) {
            return new UploadResponse(null, null, "文件为空");
        }
        // 越权守卫（PR-2）：sessionId 参数指向他人会话 → 404；空（新建会话）放行
        ownershipGuard.requireOwner(httpRequest, sessionId);
        // 从 JWT 取真实身份，会话归属到真实用户（防伪造）
        UserPrincipal p = AuthContext.current(httpRequest).orElse(null);
        String userId = p != null ? p.userId() : null;
        String role = p != null ? p.roleId() : null;
        // 创建/复用会话：传了 sessionId（前端 thread.id）也必须 ensureSession，
        // 否则该 session 在 SessionManager 不存在 → setContext("doc:ref") 静默丢失 → 发消息时收集不到 uploadedDocuments
        // G.MET.03：不对参数 sessionId 重赋值，ensure 后的会话 ID 用局部变量 effectiveSessionId 承接
        String effectiveSessionId = sessionManager.ensureSession(sessionId, userId, role);
        // 存 MinIO（uploads bucket），子智能体经 /api/uploads/download HTTP 拉，不再依赖同机目录/共享 volume
        String storedName = effectiveSessionId + "_" + System.currentTimeMillis() + "_" + file.getOriginalFilename();
        String ref = "minio://" + uploadsBucket + "/" + storedName;
        try {
            minio.putObject(PutObjectArgs.builder()
                    .bucket(uploadsBucket).object(storedName)
                    .stream(file.getInputStream(), file.getSize(), -1)
                    .contentType(file.getContentType() != null ? file.getContentType() : "application/octet-stream")
                    .build());
            log.info("File uploaded: {} ({} bytes) -> ref={}, session={}",
                    file.getOriginalFilename(), file.getSize(), ref, effectiveSessionId);
        } catch (MinioException | IOException | InvalidKeyException | NoSuchAlgorithmException e) {
            // 边界兜底：MinIO putObject 上传失败（MinIO 客户端异常族 + 读上传流 IOException）
            log.error("File upload failed: {}", e.getMessage());
            return new UploadResponse(effectiveSessionId, null, "上传失败: " + e.getMessage());
        }
        // 写入会话上下文（文档引用列表）
        String docRef = file.getOriginalFilename();
        sessionManager.setContext(effectiveSessionId, "doc:" + ref, docRef);
        return new UploadResponse(effectiveSessionId, ref, null);
    }

    /**
     * 投价报告写作准备配置（PreWriteBrief）：前端用户在 PrepPanel 勾选章节/估值/框架/写作模式后，
     * POST 此端点把配置写入 session-context（key="ivr_prewrite_brief"）。
     * <p>后续首条报告生成消息经 buildSendMessage 读取此 key 注入 A2A context，并一次性消费移除。
     * <p>鉴权与 session 复用同 /api/upload：JWT 取真实身份 + ensureSession。
     *
     * @param req prep 请求（sessionId/chapters/valuationMethod/analysisFramework/reviewMode/templateId）
     * @param httpRequest HTTP请求。
     * @return 200+{sessionId,ok:true} / 400 参数错误 / 500 内部异常
     */
    @PostMapping("/ivr/prep")
    public ResponseEntity<Map<String, Object>> ivrPrep(@RequestBody Map<String, Object> req,
                                                        HttpServletRequest httpRequest) {
        String sessionId = req.get("sessionId") instanceof String s ? s : null;
        if (sessionId == null || sessionId.isBlank()) {
            return ResponseEntity.badRequest().body(Map.<String, Object>of("ok", false, "error", "sessionId 必填"));
        }
        // 越权守卫（PR-2）：body 里他人 sessionId → 404（写入他人 session-context 的攻击面）
        ownershipGuard.requireOwner(httpRequest, sessionId);

        // 字段白名单校验（防恶意/越权构造）
        java.util.List<String> validChapters = java.util.List.of("ch1", "ch2", "ch3", "ch4", "ch5", "ch6", "ch7");
        java.util.List<String> chapters = parseStringList(req.get("chapters"));
        if (!chapters.isEmpty()) {
            for (String c : chapters) {
                if (!validChapters.contains(c)) {
                    return ResponseEntity.badRequest().body(Map.<String, Object>of("ok", false, "error", "非法章节: " + c
                            + "（仅 ch1..ch7 可选）"));
                }
            }
        }
        String valuationMethod = req.get("valuationMethod") instanceof String s ? s : null;
        if (valuationMethod != null && !java.util.List.of("dcf", "comparable", "mixed").contains(valuationMethod)) {
            return ResponseEntity.badRequest().body(Map.<String, Object>of("ok", false, "error",
                    "非法 valuationMethod: " + valuationMethod));
        }
        String analysisFramework = req.get("analysisFramework") instanceof String s ? s : null;
        if (analysisFramework != null && !java.util.List.of("porter", "pest", "both").contains(analysisFramework)) {
            return ResponseEntity.badRequest().body(Map.<String, Object>of("ok", false, "error",
                    "非法 analysisFramework: " + analysisFramework));
        }
        // Phase 1 仅 auto（step_by_step 是 Phase 2，前端禁用；后端也拒非 auto 值防意外）
        String reviewMode = req.get("reviewMode") instanceof String s ? s : null;
        if (reviewMode != null && !"auto".equals(reviewMode)) {
            return ResponseEntity.badRequest().body(Map.<String, Object>of("ok", false, "error",
                    "Phase 1 仅支持 reviewMode=auto"));
        }

        try {
            // 创建/复用会话（与 upload 同：未 ensureSession 则 setContext 静默丢失）
            UserPrincipal p = AuthContext.current(httpRequest).orElse(null);
            String userId = p != null ? p.userId() : null;
            String role = p != null ? p.roleId() : null;
            sessionId = sessionManager.ensureSession(sessionId, userId, role);
            // 组装 prep payload（缺省默认值：chapters 全 ch1..ch7、valuation=dcf、framework=porter、mode=auto）
            Map<String, Object> prep = new LinkedHashMap<>();
            // 请求体未带 chapters（非数组）才用默认全章节；显式空数组仍按空列表落库（与改造前 null/空 区分一致）
            prep.put("chapters", req.get("chapters") instanceof java.util.List ? chapters : validChapters);
            prep.put("valuationMethod", valuationMethod != null ? valuationMethod : "dcf");
            prep.put("analysisFramework", analysisFramework != null ? analysisFramework : "porter");
            prep.put("reviewMode", reviewMode != null ? reviewMode : "auto");
            Object templateId = req.get("templateId");
            prep.put("templateId", templateId != null ? templateId : "investment-value-default");
            // 覆盖语义（Map.put）：用户多次修改 prep 最后写入生效
            sessionManager.setContext(sessionId, "ivr_prewrite_brief", mapper.writeValueAsString(prep));
            log.info("IVR prep written: session={} chapters={}", sessionId, prep.get("chapters"));
            return ResponseEntity.ok(Map.<String, Object>of("sessionId", sessionId, "ok", true));
        } catch (JsonProcessingException e) {
            // 边界兜底：prep 配置 Jackson 序列化失败（会话上下文写入为内存操作不抛受检异常）
            log.error("IVR prep failed: {}", e.getMessage());
            return ResponseEntity.status(500).body(Map.<String, Object>of("ok", false, "error", "写入配置失败: "
                    + e.getMessage()));
        }
    }

    /**
     * 安全解析请求体中的字符串数组字段（容错：非数组/非字符串元素忽略）。 
     *
     * @param v 参数 v。
     * @return 返回处理结果。
     */
    @SuppressWarnings("unchecked")
    private java.util.List<String> parseStringList(Object v) {
        if (!(v instanceof java.util.List<?> list)) {
            return java.util.List.of();
        }
        java.util.List<String> out = new java.util.ArrayList<>();
        for (Object o : list) {
            if (o instanceof String s && !s.isBlank()) {
                out.add(s);
            }
        }
        return out;
    }

    /**
     * 文件下载端点：子智能体经 downloadUrl HTTP 拉上传文件（lead 代理 MinIO 读取，子智能体不持 MinIO 凭证）。
     *  鉴权同 skill download：JwtAuthFilter 给 GET /api/uploads/download 加内部通道（IP白名单/per-agent凭证/JWT+admin）。
     *  路径：类级 @RequestMapping("/api") + /uploads/download = /api/uploads/download。 
     *
     * @param ref 引用。
     * @return 返回下载上传的结果。
     */
    @GetMapping("/uploads/download")
    public ResponseEntity<InputStreamResource> downloadUpload(@RequestParam String ref) {
        String obj = parseUploadRef(ref).orElse(null);  // minio://uploads/storedName → storedName
        if (obj == null) {
            return ResponseEntity.badRequest().build();
        }
        try {
            java.io.InputStream stream = minio.getObject(GetObjectArgs.builder()
                    .bucket(uploadsBucket).object(obj).build());
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .header("Content-Disposition", "attachment; filename=\"" + obj + "\"")
                    .body(new InputStreamResource(stream));
        } catch (MinioException | IOException | InvalidKeyException | NoSuchAlgorithmException e) {
            // 边界兜底：MinIO getObject 下载失败（对象不存在/鉴权/网络）
            log.warn("Upload download failed: ref={} - {}", ref, e.getMessage());
            return ResponseEntity.notFound().build();
        }
    }

    /**
     * 解析 minio://uploads/storedName → storedName（object key）。非 minio:// ref 返回空 Optional。 
     *
     * @param ref 引用。
     * @return 返回解析上传引用的结果。
     */
    private java.util.Optional<String> parseUploadRef(String ref) {
        if (ref == null || !ref.startsWith("minio://")) {
            return java.util.Optional.empty();
        }
        // minio://uploads/storedName → 去掉 minio://uploads/ 前缀
        String refPath = ref.substring("minio://".length());
        int slash = refPath.indexOf('/');
        return java.util.Optional.of(slash >= 0 ? refPath.substring(slash + 1) : refPath);
    }

    /** 文件上传响应。 */
    public static class UploadResponse {
        /**
         * 会话ID。
         */
        private String sessionId;

        /**
         * 引用。
         */
        private String ref;        // 文档引用（如 local://xxx 或 minio://bucket/xxx）

        /**
         * 错误。
         */
        private String error;      // 失败时非空

        public UploadResponse(String sessionId, String ref, String error) {
            this.sessionId = sessionId;
            this.ref = ref;
            this.error = error;
        }

        // --- getter/setter ---
        public String getSessionId() {
            return sessionId;
        }
        public void setSessionId(String sessionId) {
            this.sessionId = sessionId;
        }
        public String getRef() {
            return ref;
        }
        public void setRef(String ref) {
            this.ref = ref;
        }
        public String getError() {
            return error;
        }
        public void setError(String error) {
            this.error = error;
        }
    }

    // ===================== C1 HITL 恢复端点 =====================

    /**
     * HITL 恢复：前端用户确认/回复后，POST 此端点，框架经 A2A ResumeInteraction 转发给子 Agent。
     * <p>子 Agent 内部 CAS 校验 revision 过期则返回冲突，框架透传给前端提示重新确认。
     *
     * @param sessionId 会话 ID
     * @param req resume 请求（interactionId/decision/feedback/expectedRevision/payload）
     * @param httpRequest HTTP请求。
     * @return 子 Agent 恢复后的响应（同步）或错误
     */
    @PostMapping("/chat/{sessionId}/resume")
    public ChatResponse resume(@PathVariable String sessionId, @RequestBody ResumeRequest req,
                               HttpServletRequest httpRequest) {
        // 越权守卫（PR-2）：path 里他人 sessionId → 404（HITL 恢复他人中断的攻击面）
        ownershipGuard.requireOwner(httpRequest, sessionId);
        // 身份从 JWT 校验（filter 已保证登录）；resume 内部从 session 取中断端点转发，不直接用 userId
        if (!sessionManager.sessionExists(sessionId)) {
            return new ChatResponse(sessionId, "会话不存在或已过期", null);
        }
        // 从 session 取中断时的 Agent 端点（中断时记录）
        Object endpointObj = sessionManager.getContext(sessionId, "__interrupt_endpoint").orElse(null);
        if (!(endpointObj instanceof String endpoint) || endpoint.isBlank()) {
            return new ChatResponse(sessionId, "无待确认的中断（可能已恢复或过期）", null);
        }

        long t0 = System.currentTimeMillis();
        boolean isSuccess = false;
        try {
            String payload = buildResumePayload(sessionId, req);
            HttpHeaders headers = jsonHeaders();
            // C5 认证透传：resume 转发子 Agent 与 SendMessage(:330)/流式(:1001) 一致须带 X-Service-Token，
            // 否则校验该头的子 Agent（如资产配置 A2A 接入）会 401，HITL 恢复链路中断。
            headers.set("X-Service-Token", serviceToken);
            HttpEntity<String> entity = new HttpEntity<>(payload, headers);

            ResponseEntity<String> resp = rest.postForEntity(endpoint + "/a2a", entity, String.class);
            String report = extractArtifactText(resp.getBody()).orElse(null);
            isSuccess = report != null && !report.isBlank();
            if (isSuccess) {
                // 恢复成功：清除中断标记，写入上下文。
                // 清除须用 removeContext（一次性消费语义）——setContext(..., null) 会向
                // ConcurrentHashMap put null 值直接 NPE（消息为 null），被下方 catch 吞成
                // fallback 话术：resume 状态码 200 但报告正文丢失（HITL 恢复链路静默断裂）。
                sessionManager.setContext(sessionId, "previous_agent_output", report);
                sessionManager.removeContext(sessionId, "__interrupt_endpoint");
                return new ChatResponse(sessionId, report, endpoint);
            }
            // 检查是否冲突（revision 过期）
            String state = extractState(resp.getBody());
            if (resp.getBody() != null && resp.getBody().contains("REVISION_CONFLICT")) {
                return new ChatResponse(sessionId, "状态已变更，请重新确认", endpoint);
            }
            return new ChatResponse(sessionId, "恢复后暂未返回结果（状态：" + state + "）", endpoint);
        } catch (JsonProcessingException | RestClientException e) {
            // 边界兜底：A2A 跨服务恢复调用（payload 序列化失败 / HTTP 层 RestClientException）
            log.warn("Resume A2A call to {} failed: {}", endpoint, e.getMessage());
            return new ChatResponse(sessionId, fallback.agentException(endpoint), endpoint);
        } finally {
            registry.recordCall(extractAgentIdFromEndpoint(endpoint).orElse(null), endpoint,
                    System.currentTimeMillis() - t0, isSuccess);
        }
    }

    // ===================== §10.6 断线重订阅（恢复 token 级实时流） =====================

    /**
     * 断线重订阅：刷新/SSE 断后重新挂到进行中编排器的流。
     * 
     * <p>方案 B（零侵入旧 runner/sink）：编排器在 registry 仍 RUNNING/PAUSED 时，新建 emitter +
     * 复用 {@link #startChapterProgressPolling}（500ms diff 推 chapter_chN/progress_chN/material）+
     * 心跳 + 简化 holdLoop（等终态）。先发一次已写章正文快照（replace 整段重建前端缓冲基线），
     * poll 用 ignoreStreamedLen=true 跳过旧 sink 的 streamedLen 虚高记账自行驱动 diff。
     * 
     * <p>与 {@code POST /api/chat/stream} 的区别：chat/stream 是发新消息开新轮次；本端点不发消息、
     * 不构造新 runner，只把新 emitter 挂到既有编排器的 ProgressLogger 数据源（per-session 断连不丢）。
     * 段落级 sink 直推的实时性降级为 500ms 粒度（旧 sink 绑死断连 emitter），但远优于 !206 的 5s 轮询。
     *
     * @param sessionId 会话ID。
     * @param httpRequest HTTP请求。
     * @return 返回处理结果。
     */
    @GetMapping(value = "/report/{sessionId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter resubscribeStream(@PathVariable String sessionId, HttpServletRequest httpRequest) {
        // 越权守卫（PR-2）：他人 sessionId → 404；必须在创建 emitter 前抛（否则 emitter 泄漏挂到超时）
        ownershipGuard.requireOwner(httpRequest, sessionId);
        SseEmitter emitter = new SseEmitter(2_400_000L);  // 40min，同 chatStream

        // 编排器不在 registry / 已终态 → 不可重订阅，返回空流 + 错误事件
        var orchOpt = acquireResubscribableOrchestrator(emitter, sessionId);
        if (orchOpt.isEmpty()) {
            return emitter;
        }
        streamExec.execute(() -> runResubscribeLoop(emitter, sessionId, orchOpt.get()));
        return emitter;
    }

    /**
     * 取可重订阅的编排器；不可重订阅时已回错误事件并 complete，返回空。
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @return 可重订阅的编排器实例（不可重订阅时为空）。
     */
    private Optional<ReportOrchestrator> acquireResubscribableOrchestrator(SseEmitter emitter, String sessionId) {
        java.util.Optional<com.openjiuwen.mvp.runtime.orchestration.ReportOrchestrator> orchOpt =
                com.openjiuwen.mvp.runtime.orchestration.OrchestratorRegistry.get(sessionId);
        if (orchOpt.isEmpty()) {
            safeSend(emitter, "error", "{\"message\":\"无可重订阅的编排器实例（会话未走编排器链路或已结束）\"}");
            safeSendToken(emitter, "result", "无可恢复的报告流", "done");
            emitter.complete();
            return java.util.Optional.empty();
        }
        var state = orchOpt.get().status().controlState();
        if (state != com.openjiuwen.mvp.runtime.orchestration.OrchestratorStatus.ControlState.RUNNING
                && state != com.openjiuwen.mvp.runtime.orchestration.OrchestratorStatus.ControlState.PAUSED) {
            safeSend(emitter, "error", "{\"message\":\"报告已结束（" + state + "），无可恢复的流\"}");
            safeSendToken(emitter, "result", "报告已完成", "done");
            emitter.complete();
            return java.util.Optional.empty();
        }
        return orchOpt;
    }

    /**
     * 重订阅主循环：注册 emitter → 快照基线 → 心跳 → poll + hold 至终态。
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @param orch 编排器实例。
     */
    private void runResubscribeLoop(SseEmitter emitter, String sessionId,
            com.openjiuwen.mvp.runtime.orchestration.ReportOrchestrator orch) {
        try {
            var state = orch.status().controlState();
            log.info("SSE resubscribe: session={} controlState={} progress={} -- snapshot rebuild + poll + hold",
                sessionId, state, orch.status().progressText());

            // §10.6 方案A：注册重订阅 emitter 到 resubscribeEmitters——旧 runner 的
            // chapterContentSink 动态解析此处 emitter，恢复段落级 token 级实时流（不绑死断连 emitter）。
            // 放在快照前：快照后的增量 delta 由旧 sink 直推到新 emitter（真·打字机），非 500ms poll diff。
            java.util.concurrent.atomic.AtomicBoolean stopFlag =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            registerResubscribeEmitter(sessionId, emitter, stopFlag);

            // 1. 快照基线：已写章正文整段 replace 重建前端缓冲（前端 useStreamAccumulator phase_event=replace 整段替换）
            sendChapterSnapshot(emitter, sessionId);

            // 2. poll 任务（ignoreStreamedLen：旧 sink 绑死断连 emitter 仍 addStreamedLen 虚高，重订阅自行驱动 diff）
            //    与下面 4. holdLoop 一并收口：try-with-resources 句柄 close 时置 stopFlag + latch 有界等轮询任务退出。

            // 3. 心跳（复用 sse-heartbeat-deep 模式：ping 失败→stopFlag+退）
            ExecutorService heartbeatExec = startResubscribeHeartbeat(emitter, sessionId, stopFlag);

            // 4. 简化 holdLoop：等编排器终态，期间 poll 推送；终态收流（poll 句柄统一收口）
            try (ChapterPolling polling = startChapterPolling(emitter, stopFlag, sessionId, true)) {
                holdResubscribeUntilTerminal(emitter, sessionId, orch, stopFlag);
            } finally {
                // 停心跳（G.CON.10：不用 interrupt）：poll close 已置 stopFlag，此处幂等再兜底一次；
                // 心跳任务循环头+醒后复查 stopFlag 即自然退出（≤2s），置停后不会再发 ping
                stopFlag.set(true);
                heartbeatExec.shutdown(); // G.CON.12：优雅回收心跳线程池（任务已随停止标志自然退出）
            }
            resubscribeEmitters.remove(sessionId, emitter);  // CAS 摘除自己的（防误摘后续重订阅的）
            emitter.complete();
            log.info("Resubscribe stream ended session={}", sessionId);
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：断线重订阅主体混合多类操作
            log.error("Resubscribe exception session={}: {}", sessionId, e.getMessage(), e);
            resubscribeEmitters.remove(sessionId, emitter);
            safeSend(emitter, "error", "{\"message\":\"重订阅异常: " + jsonEscape(e.getMessage()) + "\"}");
            emitter.complete();
        }
    }

    /**
     * 注册重订阅 emitter 并收口旧连接（单飞：并发 poller 各自从 seq=0 重放会膨胀渲染）。
     *
     * @param sessionId 会话ID。
     * @param emitter 发射器。
     * @param stopFlag 本连接的停止标志。
     */
    private void registerResubscribeEmitter(String sessionId, SseEmitter emitter,
            java.util.concurrent.atomic.AtomicBoolean stopFlag) {
        java.util.concurrent.atomic.AtomicBoolean prevStop = resubscribeStopFlags.put(sessionId, stopFlag);
        if (prevStop != null) {
            prevStop.set(true);
            log.info("SSE resubscribe: session={} concurrent connection detected, old connection finalized "
                    + "(single-flight)", sessionId);
        }
        resubscribeEmitters.put(sessionId, emitter);
    }

    /**
     * 快照基线：已写章正文整段 replace 重建前端缓冲。
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     */
    private void sendChapterSnapshot(SseEmitter emitter, String sessionId) {
        try {
            Map<String, String> contents = ProgressLogger.getChapterContents(sessionId);
            for (Map.Entry<String, String> e : contents.entrySet()) {
                int n = parseChapterNumber(e.getKey());
                if (n <= 0) {
                    continue;
                }
                String content = e.getValue();
                if (content != null && !content.isEmpty()) {
                    safeSendToken(emitter, "chapter_ch" + n, content, "replace");
                }
            }
        } catch (IllegalStateException | IllegalArgumentException e) {
            // 边界兜底：断线重订阅快照重建，混合多类操作
            log.warn("Resubscribe snapshot rebuild failed session={}: {}", sessionId, e.getMessage());
        }
    }

    /**
     * 启动重订阅心跳任务（ping 失败置 stopFlag 并退出；G.CON.12：显式单线程 ThreadPoolExecutor）。
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @param stopFlag 停止标志。
     * @return 已启动的心跳线程池（调用方在停止点 shutdown 回收）。
     */
    private ExecutorService startResubscribeHeartbeat(SseEmitter emitter, String sessionId,
            java.util.concurrent.atomic.AtomicBoolean stopFlag) {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), r -> {
                    Thread t = new Thread(r, "sse-heartbeat-resub");
                    t.setDaemon(true);
                    t.setUncaughtExceptionHandler((thread, throwable) ->
                            log.error("Resubscribe heartbeat thread {} terminated", thread.getName(), throwable));
                    return t;
                });
        exec.allowCoreThreadTimeOut(true); // 空闲 worker 超时自回收（异常路径没走到 shutdown 时的兜底）
        exec.execute(() -> {
            while (!stopFlag.get()) {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    return;
                }
                if (stopFlag.get()) {
                    return;  // 醒后复查：置停后不再 ping（防 emitter complete 后野 ping 刷屏）
                }
                try {
                    emitter.send(SseEmitter.event().name("ping").data("{}"));
                } catch (IOException | IllegalStateException ex) {
                    // 边界兜底：心跳 ping 线程 emitter.send，断连/已完成兜底
                    stopFlag.set(true);
                    log.info("Resubscribe heartbeat ping failed, stopping session={}", sessionId);
                    return;
                }
            }
        });
        return exec;
    }

    /**
     * 重订阅 holdLoop：等待编排器进入终态并收流；期间由章轮询线程持续推送进度/正文。
     * 循环体单独成方法（轮询线程句柄在调用方 try-with-resources 中统一停启）。
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @param orch 编排器实例。
     * @param stopFlag 停止标志（客户端断连置位）。
     */
    private void holdResubscribeUntilTerminal(SseEmitter emitter, String sessionId,
            com.openjiuwen.mvp.runtime.orchestration.ReportOrchestrator orch,
            java.util.concurrent.atomic.AtomicBoolean stopFlag) {
        long start = System.currentTimeMillis();
        while (System.currentTimeMillis() - start < 90 * 60_000L) {  // 同 HOLD_STREAM_MAX_MS
            if (stopFlag.get()) {
                log.info("Resubscribe hold exit (client disconnected) session={}", sessionId);
                break;
            }
            var cs = orch.status().controlState();
            if (cs == com.openjiuwen.mvp.runtime.orchestration.OrchestratorStatus.ControlState.COMPLETED
                    || cs == com.openjiuwen.mvp.runtime.orchestration.OrchestratorStatus.ControlState
                            .CANCELLED) {
                // 方案 D（同 holdLoop）：终态但重写质检复检在飞——此刻收流会在收尾块摘除
                // resubscribeEmitters，86s 后才到的 REWRITE_DONE 完成播报便无处可去（重订阅面
                // 同样丢「⭐ 复评一下」气泡）。等复检落地再收流；本循环同受 90min 上限与
                // stopFlag（心跳 ping 失败置位）约束。
                if (com.openjiuwen.mvp.runtime.tool.RewriteQaRefresher.isRefreshPending(sessionId)) {
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException e) {
                        break;
                    }
                    continue;
                }
                // 终态：最终拉一次章正文落定 + result done（章快照重发抽出为子方法，G.MET.01 嵌套收敛）
                resendFinalChapterSnapshots(emitter, sessionId);
                safeSendToken(emitter, "progress", "报告生成完成", "done");
                safeSendToken(emitter, "result", "报告已生成完成", "done");
                log.info("Resubscribe hold terminal state finish the stream session={} state={}",
                    sessionId, cs);
                break;
            }
            // §10.4 指令队列 flush：重订阅期间用户排队的消息也要处理（原 holdLoop 随断连退出后，
            // flush 职责由重订阅 holdLoop 接管，否则刷新后排队的消息无人 flush → DeepAgent 不回复）。
            // flushQueuedMessages 内部动态解析 resubscribeEmitters emitter，回复推到当前重订阅流。
            flushQueuedMessages(sessionId, emitter);
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    /**
     * 终态章快照重发：从 {@link #holdResubscribeUntilTerminal} 终态分支原样抽出（G.MET.01 嵌套>4 收敛），
     * 语句顺序与副作用不变。
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     */
    private void resendFinalChapterSnapshots(SseEmitter emitter, String sessionId) {
        try {
            Map<String, String> contents = ProgressLogger.getChapterContents(sessionId);
            for (Map.Entry<String, String> e : contents.entrySet()) {
                int n = parseChapterNumber(e.getKey());
                if (n <= 0) {
                    continue;
                }
                safeSendToken(emitter, "chapter_ch" + n, e.getValue(), "replace");
            }
        } catch (IllegalStateException | IllegalArgumentException ignored) {
            // 边界兜底：SSE emitter.send 终态推章，断连兜底
        }
    }

    // ===================== §10.4 指令队列：写作中消息排队（DeepAgent 解析） =====================

    /**
     * 写作中（hold）用户消息排队：不 abort 当前 SSE 流、不开新 DeepAgent 轮，
     * 消息入队由 holdLoop 在章边界 flush——DeepAgent 经 invokeNarrationTurn 解析意图
     * （控制→report_control 直达编排器 / 查询→get_status / 改写→引导 / 闲聊→回复）。
     * 
     * <p>消灭"必须等写完才能说话"的干等（§10.4 有事可做）。消息不丢失（落库+入队），
     * 不打断编排器后台写作，hold 的活跃 SSE 流持续推送处理结果。
     * 
     * <p>body: {message}。返回 {queued: true/false}。无编排器实例时返回 false（应走正常 chat/stream）。
     *
     * @param sessionId 会话ID。
     * @param req 请求。
     * @param httpRequest HTTP请求。
     * @return 返回队列消息的结果。
     */
    @PostMapping("/report/{sessionId}/queue-message")
    public ResponseEntity<Map<String, Object>> queueMessage(@PathVariable String sessionId,
            @RequestBody Map<String, String> req, HttpServletRequest httpRequest) {
        // 越权守卫（PR-2）：他人 sessionId → 404（往他人写作队列注消息+落库的攻击面）
        ownershipGuard.requireOwner(httpRequest, sessionId);
        String message = req == null ? null : req.get("message");
        if (message == null || message.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "message 必填"));
        }
        // 仅当该会话有进行中的编排器（hold 态）时排队；否则提示走正常 chat/stream
        var orchOpt = com.openjiuwen.mvp.runtime.orchestration.OrchestratorRegistry.get(sessionId);
        if (orchOpt.isEmpty()) {
            return ResponseEntity.ok(Map.of("queued", false, "message", "无进行中编排器，请走正常对话"));
        }
        var state = orchOpt.get().status().controlState();
        if (state != com.openjiuwen.mvp.runtime.orchestration.OrchestratorStatus.ControlState.RUNNING
                && state != com.openjiuwen.mvp.runtime.orchestration.OrchestratorStatus.ControlState.PAUSED) {
            return ResponseEntity.ok(Map.of("queued", false, "message", "报告已结束，请走正常对话"));
        }
        // 用户消息落库（刷新后可见，不丢）
        conversationService.appendMessage(sessionId, "user", message, null);
        messageQueues.computeIfAbsent(sessionId, k -> new java.util.concurrent.ConcurrentLinkedQueue<>()).add(message);
        log.info("Command queue: message enqueued session={} state={} queue={}", sessionId, state,
            messageQueues.get(sessionId).size());
        return ResponseEntity.ok(Map.of("queued", true, "message", "已排队，将在当前章写完后处理"));
    }

    /**
     * holdLoop 调用：flush 排队的用户消息——DeepAgent 空闲（非 narrating）时用
     * {@code invokeNarrationTurn} 注入用户消息开一轮解析，结果推到 hold 活跃 emitter。
     * <p>非抢占：EventWakeupChannel.tryBeginNarration 守卫，narrating 时不处理（下轮 hold 再试）。
     *
     * @param sessionId 会话ID。
     * @param emitter 发射器。
     */
    private void flushQueuedMessages(String sessionId, SseEmitter emitter) {
        java.util.Queue<String> q = messageQueues.get(sessionId);
        if (q == null || q.isEmpty()) {
            return;
        }
        RunHandle handle = runningHandles.get(sessionId);
        if (handle == null) {
            return; // 无活跃 runner，下轮再试
        }
        // 注意：不判 handle.stopFlag()——刷新断连后原 stopFlag=true，但编排器后台仍 RUNNING、
        // runner 仍可 invokeNarrationTurn。stopFlag 只表示原 SSE 流断了，不表示编排器停了。
        // 重订阅 holdLoop 接管 flush 后，回复推到重订阅 emitter（line 下方动态解析）。
        // 非抢占：播报轮进行中不处理（与现有 dispatchNarration 同门控）
        if (!com.openjiuwen.mvp.runtime.orchestration.EventWakeupChannel.tryBeginNarration(sessionId)) {
            return;
        }
        String message = q.poll();
        if (message == null) {
            com.openjiuwen.mvp.runtime.orchestration.EventWakeupChannel.endNarration(sessionId);
            return;
        }
        try {
            log.info("Command queue flush: process user message session={} msg='{}'", sessionId,
                message.length() > 60 ? message.substring(0, 60) + "…" : message);
            // §10.6 方案A：动态解析活跃 emitter——刷新后原 hold emitter 已断，
            // 重订阅端点把新 emitter 放进 resubscribeEmitters，此处优先用它（与 sink 动态解析同模式）。
            // final（lambda 引用）：未断连时退回 hold emitter
            final SseEmitter activeEmitter = resubscribeEmitters.getOrDefault(sessionId, emitter);
            // 回复用 dialogue phase（独立对话气泡，一问一答），区别于 progress（进度气泡累积）。
            StringBuilder reply = new StringBuilder();
            final java.util.concurrent.atomic.AtomicBoolean emitterDead = new java.util.concurrent.atomic.AtomicBoolean(
                    false);
            handle.runner().invokeNarrationTurn(sessionId, message, chunk -> {
                String text = forwardDeepAgentChunk(activeEmitter, chunk, emitterDead, "dialogue", sessionId)
                        .orElse(null);
                if (text != null) {
                    reply.append(text);
                }
                return !emitterDead.get();
            });
            // DeepAgent 回复落库（dialogue phase：前端渲染为独立对话气泡，一问一答）
            if (reply.length() > 0) {
                conversationService.appendMessage(sessionId, "assistant", reply.toString(), null, "dialogue");
            }
            // 闭环 dialogue 气泡（phase_event=done：前端标停 streaming=false，下条 dialogue 回复新建独立气泡）
            safeSendToken(activeEmitter, "dialogue", "", "done");
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：排队消息刷出，SSE 与落库混合
            log.warn("Command queue flush failed session={}: {}", sessionId, e.getMessage());
        } finally {
            com.openjiuwen.mvp.runtime.orchestration.EventWakeupChannel.endNarration(sessionId);
        }
    }

    /**
     * 在独立线程中：流式 POST SendStreamingMessage 到子 Agent，逐行读 SSE，解析事件透传给浏览器。
     *  C2 全事件透传 + C1 HITL 中断识别 + C3 上下文注入（buildSendMessage 内）+ C5 认证 header。
     *  流结束后：累计文本写入 session context（供后续 Agent 跨 Agent 上下文共享），并记录调用统计。 
     *
     * @param target 流式目标上下文（发射器、会话、条目、意图）。
     * @param user 用户身份上下文（消息、用户ID、岗位、租户）。
     */
    private void streamFromAgent(AgentStreamTarget target, AgentStreamUser user) {
        long t0 = System.currentTimeMillis();
        // 客户端断连标记在 StreamPersistContext 内（sendSseEvent 失败时置 true，中断子 Agent SSE 读取循环）。
        // 按 phase 累积文本（LinkedHashMap 保顺序）：progress/result 等 phase 各自独立，不混合。
        // 持久化时按 phase 各存一条带 phase 的消息——结构化结果(如评分 JSON)保持完整,前端可 JSON.parse 渲染卡片。
        // phase=null 的 token 归入空串 key（单 phase Agent 退化兼容）；lastArtifactText 兜底同步一次性返回。
        // persisted 为落库幂等标记：try 正常路径与 finally 兜底只落一次。
        StreamPersistContext persistCtx = new StreamPersistContext(target.sessionId(), new LinkedHashMap<>(),
                new StringBuilder(), target.entry().getDisplayName(), new AtomicBoolean(false),
                new AtomicBoolean(false), new AtomicBoolean(false), new AtomicBoolean(false));
        try {
            // 用户消息已由 doRouteAndStream 开头统一落库，此处不重复（避免重复 user 消息）
            // started 事件已在 doRouteAndStream 开头发送（先于 progress token），
            // 不在此重复发送——否则前端 onStarted 二次标记本轮 progress 气泡为 roundClosed，
            // 导致子 agent 的 progress token 无法认领本轮气泡。
            // C3 上下文注入在 buildSendMessage 内（params.context），不再文本前缀拼接
            // C3 上下文注入在 buildSendMessage 内（params.context），不再文本前缀拼接
            String payload = buildSendMessage(new SendMessageRequest(target.sessionId(), user.userMessage(),
                    "SendStreamingMessage", user.userId(), user.role(), user.tenantId(), target.entry()));
            AtomicBoolean heartbeatStop = new AtomicBoolean(false);
            ExecutorService heartbeatExec = startHeartbeat(target.emitter(), persistCtx.clientDisconnected(),
                    heartbeatStop);
            streamingRest.execute(target.entry().getEndpoint() + "/a2a", org.springframework.http.HttpMethod.POST,
                    buildA2aRequestCallback(user.userId(), user.role(), user.tenantId(), payload),
                    response -> consumeAgentStream(response, target, persistCtx));
            heartbeatStop.set(true); // 停止心跳检测（G.CON.10：停止标志替代 interrupt，任务醒后复查即退 ≤2s）
            heartbeatExec.shutdown(); // G.CON.12：优雅回收心跳线程池（异常路径靠 ping 失败自退 + 空闲超时自回收）

            sendCompletionSignals(target, persistCtx);
            emitArtifactFallback(target, persistCtx);
            // 落库已收到的 phase 文本（正常路径调一次；finally 兜底再调，CAS 幂等）。
            // 断连异常会跳过这里直接进 catch/finally，故落库放 persistStreamResult 内做幂等。
            persistStreamResult(persistCtx);
            target.emitter().send(SseEmitter.event().name("done").data("{\"sessionId\":\""
                    + target.sessionId() + "\",\"endpoint\":\"" + target.entry().getEndpoint() + "\"}"));
            target.emitter().complete();
            log.info("Stream done: session={} intent={} endpoint={} phases={}", target.sessionId(), target.intent(),
                    target.entry().getEndpoint(), persistCtx.phaseTexts().keySet());
        } catch (IOException | IllegalStateException | RestClientException e) {
            // 边界兜底：子 Agent 流式转发主体混合多类操作
            log.warn("Stream from {} failed: {}", target.entry().getEndpoint(), e.getMessage());
            sendError(target.emitter(), target.sessionId(), target.entry().getEndpoint(),
                    fallback.agentException(target.entry().getEndpoint()));
        } finally {
            // 兜底落库：断连(用户刷新)等异常会跳过 try 内落库，这里保证已收到的 phaseTexts 落库
            // （CAS 幂等，正常路径已落过则跳过）。会话一旦建立就该落库，能落多少取决于子智能体返回了多少。
            persistStreamResult(persistCtx);
            registry.recordCall(target.entry().getAgentId(), target.entry().getEndpoint(),
                    System.currentTimeMillis() - t0, persistCtx.isSuccess().get());
        }
    }

    /**
     * 启动 SSE 心跳任务：每 2s 发一个 ping 事件检测客户端是否还在（G.CON.12：显式单线程 ThreadPoolExecutor）。
     *  SseEmitter 不会自动检测 TCP 断开，必须主动 send 才能在客户端 AbortController 断开后
     *  抛 IOException → clientDisconnected=true，从而中断子 Agent SSE 读取循环。
     *
     * @param emitter 发射器。
     * @param clientDisconnected 客户端断连标记（ping 失败时置 true）。
     * @param stopFlag 停止标志（流结束后调用方置位，任务循环头/醒后复查即自然退出，不再 interrupt）。
     * @return 已启动的心跳线程池（worker 为 daemon；调用方在停止点 shutdown 回收）。
     */
    private ExecutorService startHeartbeat(SseEmitter emitter, AtomicBoolean clientDisconnected,
            AtomicBoolean stopFlag) {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), r -> {
                    Thread t = new Thread(r, "sse-heartbeat");
                    t.setDaemon(true);
                    t.setUncaughtExceptionHandler((thread, throwable) ->
                            log.error("SSE heartbeat thread {} terminated", thread.getName(), throwable));
                    return t;
                });
        exec.allowCoreThreadTimeOut(true); // 空闲 worker 超时自回收（异常路径没走到 shutdown 时的兜底）
        exec.execute(() -> {
            while (!stopFlag.get() && !clientDisconnected.get()) {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    return;
                }
                if (stopFlag.get() || clientDisconnected.get()) {
                    return;  // 醒后复查：置停后不再 ping（防收尾后野 ping 误置 clientDisconnected 污染落库判定）
                }
                try {
                    emitter.send(SseEmitter.event().name("ping").data("{}"));
                } catch (IOException | IllegalStateException e) {
                    // 边界兜底：心跳 ping 线程 emitter.send，断连/已完成兜底
                    clientDisconnected.set(true);
                    log.info("Client disconnected (heartbeat ping failed), stopping sub-agent stream");
                    return;
                }
            }
        });
        return exec;
    }

    /**
     * 消费子 Agent 的 SSE 响应流：逐行读取 data 行并分发事件，遇到中断/终态即停止。
     *
     * @param response 子 Agent 响应。
     * @param target 流式目标上下文。
     * @param ctx 落库上下文（累积文本与状态标记）。
     * @return 恒为 null（ResponseExtractor&lt;Void&gt; 契约，经 {@link #NO_RESULT} 常量中转）。
     * @throws IOException 读取响应流失败。
     */
    private Void consumeAgentStream(ClientHttpResponse response, AgentStreamTarget target,
            StreamPersistContext ctx) throws IOException {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.getBody(), java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                // 客户端已断连 → 停止读取子 Agent SSE（关闭 HTTP 连接，子 Agent 会检测到输出流断开）
                if (ctx.clientDisconnected().get()) {
                    break;
                }
                if (!line.startsWith("data:")) {
                    continue;
                }
                if (!dispatchStreamEvent(line.substring(5), target, ctx)) {
                    break;
                }
            }
        }
        // ResponseExtractor<Void> 契约：Void 无实例，提取结果恒 null 且不被调用方消费（经常量返回，见 NO_RESULT）。
        return NO_RESULT;
    }

    /**
     * 分发单条 SSE data：透传/累积事件内容，并判定是否到达中断或终态。
     *
     * @param json 单条 SSE data 内容。
     * @param target 流式目标上下文。
     * @param ctx 落库上下文（累积文本与状态标记）。
     * @return true 继续读取后续行；false 停止读取（中断或终态）。
     * @throws IOException 事件数据序列化失败。
     */
    private boolean dispatchStreamEvent(String json, AgentStreamTarget target, StreamPersistContext ctx)
            throws IOException {
        // C2 全事件透传：识别 artifactUpdate 事件，按 type 分发
        StreamEvent event = extractEvent(json).orElse(null);
        if (event != null) {
            handleStreamEvent(event, target, ctx);
        } else {
            // 兜底：子 Agent 同步一次性返回 artifact（无 llm_output 逐 token 事件），提取纯文本
            String artifactText = extractArtifactTextFromSse(json).orElse(null);
            if (artifactText != null && !artifactText.isEmpty()) {
                ctx.lastArtifactText().setLength(0);
                ctx.lastArtifactText().append(artifactText);
            }
        }
        return checkStreamState(json, target, ctx);
    }

    /**
     * 按事件类型分发：文本 token 走累积+token 事件，其余事件原样透传。
     *
     * @param event 解析后的事件。
     * @param target 流式目标上下文。
     * @param ctx 落库上下文（累积文本与状态标记）。
     * @throws IOException 事件数据序列化失败。
     */
    private void handleStreamEvent(StreamEvent event, AgentStreamTarget target, StreamPersistContext ctx)
            throws IOException {
        if ("llm_reasoning".equals(event.type) || "llm_output".equals(event.type)) {
            handleTokenEvent(event, target, ctx);
        } else {
            handleOtherEvent(event, target, ctx);
        }
    }

    /**
     * 处理文本 token 事件：按 phase 累积文本并向前端发送 event:token。
     *
     * @param event 文本 token 事件。
     * @param target 流式目标上下文。
     * @param ctx 落库上下文（累积文本与状态标记）。
     * @throws IOException 事件数据序列化失败。
     */
    private void handleTokenEvent(StreamEvent event, AgentStreamTarget target, StreamPersistContext ctx)
            throws IOException {
        // 文本 token：按 phase 累积（不混合）+ 发 event:token（带 phase 供前端按阶段拆气泡）
        String phaseKey = event.phase != null ? event.phase : "";
        // replace 信号（IVR chapter_done 拉落盘完整 body）整段替换该 phase 累积内容，
        // 与前端 applyToken 的 replace=set 语义对齐；其余 append 保留打字机流式累积。
        // reset（重写清空，2026-09-16）：清空该 phase 累积，轮询差分从 0 重算（对齐前端 reset）。
        if ("replace".equals(event.phaseEvent)) {
            ctx.phaseTexts().put(phaseKey, new StringBuilder(event.content));
        } else if ("reset".equals(event.phaseEvent)) {
            ctx.phaseTexts().put(phaseKey, new StringBuilder());
        } else {
            ctx.phaseTexts().computeIfAbsent(phaseKey, k -> new StringBuilder()).append(event.content);
        }
        String tokenData = event.phase != null
                ? "{\"text\":" + mapper.writeValueAsString(event.content) + ",\"phase\":"
                        + mapper.writeValueAsString(event.phase) + (event.phaseEvent != null
                                ? ",\"phase_event\":" + mapper.writeValueAsString(event.phaseEvent) : "") + "}"
                : "{\"text\":" + mapper.writeValueAsString(event.content) + "}";
        try {
            target.emitter().send(SseEmitter.event().name("token").data(tokenData));
        } catch (IOException | IllegalStateException ce) {
            // 边界兜底：SSE emitter.send，客户端断连（IOException）/已完成（IllegalStateException）兜底
            ctx.clientDisconnected().set(true);
        }
    }

    /**
     * 处理非文本事件：原样透传 event:{type}，并记录 HITL 中断端点。
     *
     * @param event 其他事件（含 interaction_pending）。
     * @param target 流式目标上下文。
     * @param ctx 落库上下文（累积文本与状态标记）。
     */
    private void handleOtherEvent(StreamEvent event, AgentStreamTarget target, StreamPersistContext ctx) {
        // 其他事件（含 interaction_pending，C1 源2）：原样透传 event:{type}
        try {
            target.emitter().send(SseEmitter.event().name(event.type).data(event.rawPayload));
        } catch (IOException | IllegalStateException ce) {
            // 边界兜底：SSE emitter.send，客户端断连（IOException）/已完成（IllegalStateException）兜底
            ctx.clientDisconnected().set(true);
        }
        if ("interaction_pending".equals(event.type)) {
            sessionManager.setContext(target.sessionId(), "__interrupt_endpoint", target.entry().getEndpoint());
            log.info("HITL interrupt (interaction_pending) session={} endpoint={}", target.sessionId(),
                    target.entry().getEndpoint());
        }
    }

    /**
     * 判定流状态：INPUT_REQUIRED 透传中断事件并停止；COMPLETED/FAILED 记录成败并停止。
     *
     * @param json 单条 SSE data 内容。
     * @param target 流式目标上下文。
     * @param ctx 落库上下文（累积文本与状态标记）。
     * @return true 继续读取；false 中断或终态，停止读取。
     */
    private boolean checkStreamState(String json, AgentStreamTarget target, StreamPersistContext ctx) {
        // C1 源1：statusUpdate(state=INPUT_REQUIRED) → 中断，透传 interaction_pending
        String state = extractStreamState(json);
        if ("TASK_STATE_INPUT_REQUIRED".equals(state)) {
            ctx.inputRequired().set(true);
            // Java 子 Agent 中断：提取 status.message（interruptData）透传
            String interruptData = extractInterruptData(json).orElse(null);
            sendSseEvent(target.emitter(), "interaction_pending", interruptData != null ? interruptData : "{}");
            // 记录中断端点到 session，供 /resume 端点用
            sessionManager.setContext(target.sessionId(), "__interrupt_endpoint", target.entry().getEndpoint());
            // 中断不结束流（等 resume），但不继续读（子 Agent 流已停）
            log.info("HITL interrupt (INPUT_REQUIRED) session={} endpoint={}", target.sessionId(),
                    target.entry().getEndpoint());
            return false;
        }
        if ("TASK_STATE_COMPLETED".equals(state) || "TASK_STATE_FAILED".equals(state)) {
            ctx.isSuccess().set("TASK_STATE_COMPLETED".equals(state));
            return false;
        }
        return true;
    }

    /**
     * A2A 模式补发完成信号：子智能体不产 result/全局 progress 的 done token，
     *  lead 收 TASK_STATE_COMPLETED 后镜像进程内路径(streamInternalPregel)补发，让前端右栏
     *  ReportBubble 渲染 + 全局进度气泡打勾。仅成功完成且真生成了报告(含 chapter_ 或 result phase)才补；
     *  子智能体反问(如"请告诉我哪家公司")走 chat phase 正常完成但不产报告,不补 result 完成信号。
     *
     * @param target 流式目标上下文。
     * @param ctx 落库上下文（累积文本与状态标记）。
     */
    private void sendCompletionSignals(AgentStreamTarget target, StreamPersistContext ctx) {
        boolean hasReportContent = ctx.phaseTexts().keySet().stream()
                .anyMatch(k -> k.startsWith("chapter_") || "result".equals(k));
        if (ctx.isSuccess().get() && hasReportContent) {
            safeSendToken(target.emitter(), "progress", "报告生成完成", "done");
            safeSendToken(target.emitter(), "result", "报告已生成完成", "done");
        }
    }

    /**
     * 流结束兜底：子 Agent 同步一次性返回（非逐 token）时，phaseTexts 为空但 lastArtifactText 有完整内容，
     *  此时一次性发出完整内容（前端作为单个 token 渲染）。
     *
     * @param target 流式目标上下文。
     * @param ctx 落库上下文（累积文本与状态标记）。
     * @throws IOException 事件数据序列化失败。
     */
    private void emitArtifactFallback(AgentStreamTarget target, StreamPersistContext ctx) throws IOException {
        if (ctx.phaseTexts().isEmpty() && ctx.lastArtifactText().length() > 0) {
            sendSseEvent(target.emitter(), "token",
                    "{\"text\":" + mapper.writeValueAsString(ctx.lastArtifactText().toString()) + "}");
        }
    }

    /**
     * 构建 A2A 流式请求回调：设置 JSON 内容类型、C5 认证透传 header、写入请求体。
     *
     * @param userId 用户ID。
     * @param role 岗位。
     * @param tenantId 租户ID。
     * @param payload 请求体。
     * @return 请求回调。
     */
    private RequestCallback buildA2aRequestCallback(String userId, String role, String tenantId, String payload) {
        return request -> {
            request.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            // C5 认证透传 header
            if (userId != null) {
                request.getHeaders().set("X-User-Id", userId);
            }
            if (role != null) {
                request.getHeaders().set("X-User-Role", role);
            }
            if (tenantId != null) {
                request.getHeaders().set("X-Tenant-Id", tenantId);
            }
            request.getHeaders().set("X-Service-Token", serviceToken);
            request.getBody().write(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        };
    }

    /**
     * 持久化本次 A2A 流的 phase 文本（幂等，CAS 保证只落一次）。
     *  放 finally 调用：无论流正常结束还是客户端断连刷新抛异常，都把已收到的 phaseTexts 落库，
     *  否则用户刷新后看不到已写章节（断连异常会跳过 try 内落库，DB 为空）。
     *  兜底 lastArtifactText（子 Agent 同步一次性返回）+ previous_agent_output 跨 Agent 上下文 + 按 phase 各存一条消息。 
     *
     * @param ctx 落库上下文（会话、phase 文本与状态标记）。
     */
    private void persistStreamResult(StreamPersistContext ctx) {
        if (ctx.persisted().getAndSet(true)) {
            return; // 幂等：try 正常路径与 finally/异常兜底只落一次
        }
        // 流结束兜底：子 Agent 同步一次性返回（非逐 token）时，phaseTexts 为空但 lastArtifactText 有完整内容
        if (ctx.phaseTexts().isEmpty() && ctx.lastArtifactText().length() > 0) {
            ctx.phaseTexts().put("", new StringBuilder(ctx.lastArtifactText()));
        }
        // 拼全部 phase 文本（跨 Agent 上下文共享，供后续 Agent 读取前序结论）
        StringBuilder allText = new StringBuilder();
        for (StringBuilder sb : ctx.phaseTexts().values()) {
            allText.append(sb);
        }
        if (allText.length() > 0) {
            sessionManager.setContext(ctx.sessionId(), "previous_agent_output", allText.toString());
        }
        // Agent 回复落库：按 phase 各存一条带 phase 的消息（不混合 fullText）。
        if (!ctx.phaseTexts().isEmpty()
                && (ctx.isSuccess().get() || ctx.inputRequired().get() || ctx.clientDisconnected().get())) {
            for (java.util.Map.Entry<String, StringBuilder> pe : ctx.phaseTexts().entrySet()) {
                String phase = pe.getKey().isEmpty() ? null : pe.getKey();
                StringBuilder content = pe.getValue();
                // 客户端停止时：未完成的进度气泡追加"写作已终止"，让刷新后不卡在"检索中"
                if (ctx.clientDisconnected().get() && phase != null
                        && (phase.startsWith("progress_ch") || phase.equals("progress"))
                        && !content.toString().contains("已完成") && !content.toString().contains("已终止")) {
                    content.append("\n写作已终止");
                }
                if (!content.toString().isBlank()) {
                    conversationService.appendMessage(ctx.sessionId(), "assistant", content.toString(),
                            ctx.displayName(), phase);
                }
            }
            if (ctx.clientDisconnected().get()) {
                conversationService.appendMessage(ctx.sessionId(), "assistant", "报告写作已终止", ctx.displayName(),
                        "result");
            }
        }
        // A2A 补发落库：子智能体不产 result phase，成功完成且真生成报告(含 chapter_*/result)时补一条 result
        // 完成信号消息。反问(走 chat phase)等非报告完成不补——避免"请告诉我哪家公司"后接"报告已生成完成"。
        boolean hasReportContent = ctx.phaseTexts().keySet().stream()
                .anyMatch(k -> k.startsWith("chapter_") || "result".equals(k));
        if (ctx.isSuccess().get() && !ctx.phaseTexts().containsKey("result") && hasReportContent) {
            conversationService.appendMessage(ctx.sessionId(), "assistant", "报告已生成完成", ctx.displayName(),
                    "result");
        }
    }

    /**
     * A2A 流式转发目标上下文（参数对象，用于收敛方法参数个数）。
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @param entry 目标智能体条目。
     * @param intent 意图（日志与统计用）。
     */
    private record AgentStreamTarget(SseEmitter emitter, String sessionId, RegistryService.AgentEntry entry,
            String intent) {
    }

    /**
     * 用户身份上下文（参数对象，用于收敛方法参数个数）。
     *
     * @param userMessage 用户消息。
     * @param userId 用户ID。
     * @param role 岗位。
     * @param tenantId 租户ID。
     */
    private record AgentStreamUser(String userMessage, String userId, String role, String tenantId) {
    }

    /**
     * 内部 Pregel 流式目标上下文（参数对象，用于收敛方法参数个数）。
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @param entry 目标智能体条目。
     * @param intent 意图。
     */
    private record InternalStreamTarget(SseEmitter emitter, String sessionId, RegistryService.AgentEntry entry,
            String intent) {
    }

    /**
     * 内部 Pregel 用户身份上下文（参数对象，用于收敛方法参数个数）。
     *
     * @param userMessage 用户消息。
     * @param userId 用户ID。
     * @param role 岗位。
     * @param isSectionsAware 章节列表感知。
     */
    private record InternalStreamUser(String userMessage, String userId, String role, boolean isSectionsAware) {
    }

    /**
     * 内部 Pregel 运行计划（def / KB 客户端 / skills 目录 / DeepAgent 判定，多返回值）。
     *
     * @param def Agent 定义。
     * @param isUseDeepAgent 是否走 DeepAgent 协调层。
     * @param kbNames 知识库名列表。
     * @param kbClient 知识库客户端（无可用 KB 时为 null）。
     * @param skillsDir 运行时 skills 目录。
     */
    private record InternalRunPlan(AgentDefinition def, boolean isUseDeepAgent, List<String> kbNames,
            KbClient kbClient, Path skillsDir) {
    }

    /** 内部写作阶段结果类别。 */
    private enum InternalWriteKind {
        /** 正常产出（report 可能为空）。 */
        NORMAL,
        /** 已提前收流且成功（全托管回复 / 非报告对话回答）。 */
        STREAM_CLOSED,
        /** 同会话已有写作在跑，重复请求跳过。 */
        SKIPPED
    }

    /**
     * 内部写作阶段结果（报告 + 收流类别）。
     *
     * @param kind 结果类别。
     * @param report 最终报告（非 NORMAL 时为 null）。
     */
    private record InternalWriteOutcome(InternalWriteKind kind, String report) {
    }

    /**
     * 流式结果落库上下文（参数对象，用于收敛方法参数个数）。
     *
     * @param sessionId 会话ID。
     * @param phaseTexts 按 phase 累积的文本。
     * @param lastArtifactText 子 Agent 同步一次性返回的完整产物文本。
     * @param displayName 显示名称。
     * @param isSuccess 本次流是否成功（用于注册表成败统计）。
     * @param inputRequired 输入必填。
     * @param clientDisconnected 客户端已断开。
     * @param persisted 已持久化。
     */
    private record StreamPersistContext(String sessionId, java.util.Map<String, StringBuilder> phaseTexts,
            StringBuilder lastArtifactText, String displayName,
            java.util.concurrent.atomic.AtomicBoolean isSuccess,
            java.util.concurrent.atomic.AtomicBoolean inputRequired,
            java.util.concurrent.atomic.AtomicBoolean clientDisconnected,
            java.util.concurrent.atomic.AtomicBoolean persisted) {
    }

    /** internal://example.internal/ 同步模式：直接调用报告写作引擎，一次性返回完整报告。 */

    /**
     * effectiveQuery：实际送写作引擎的 query——欢迎页闲聊转正时由调用方拼好背景前缀
     *  （composeFirstRoundQuery）；null/空白回落 req.message（普通场景无差异）。落库仍是原始消息。 
     *
     * @param sessionId 会话ID。
     * @param entry 条目。
     * @param req 请求。
     * @param effectiveQuery 有效查询。
     * @return 返回处理结果。
     */
    private ChatResponse chatInternalPregel(String sessionId, RegistryService.AgentEntry entry, ChatRequest req,
                                            String effectiveQuery) {
        long t0 = System.currentTimeMillis();
        boolean isSuccess = false;
        try {
            String agentId = entry.getEndpoint().substring("internal://example.internal/".length());
            ensureConversation(conversationInit(sessionId, req, req.getAgentType(), entry));
            conversationService.appendMessage(sessionId, "user", req.getMessage(), null);

            var defEntity = agentBuilderService.getByAgentId(agentId);
            if (defEntity == null) {
                return new ChatResponse(sessionId, "Agent definition not found: " + agentId, entry.getEndpoint());
            }
            AgentDefinition def = AgentDefinition.fromJson(defEntity.getDefinitionJson());
            com.openjiuwen.mvp.MvpConfig.get().reviewEnabled =
                    false;  // M1：applyModelConfigFromDb 退役（平台默认活读），保留 HITL 侧效
            // 运行时合并最新可用 MCP 进 def.mcp（与 streamInternalPregel 一致，发布后新加 MCP 即时生效）
            mergeRuntimeMcpIntoDef(def);

            List<String> kbNames = resolveKnowledgeBasesForAgent(agentId, req.getUserId(), sessionId);
            KbClient kbClient = internalKbClientFactory.createMulti(kbNames).orElse(null);

            Path skillsDir = null;
            try {
                // 传 def：只下载该 agent 声明的 skill（def.skills 章节 skill + def.commonSkills 公共 skill）
                skillsDir = agentBuilderService.resolveSkillsForRuntime(def);
            } catch (IllegalStateException e) {
                // 边界兜底：MinIO 下载 skills 运行时目录复合调用
                log.error("Internal pregel sync: failed to load skills: {}", e.getMessage());
                return new ChatResponse(sessionId, "无法加载 skills（MinIO 下载失败）: " + e.getMessage(),
                        entry.getEndpoint());
            }

            ReportRunner runner = new ReportRunner(new ProxyLlmClient(entry.getAgentId()).withSessionId(sessionId),
                    kbClient, skillsDir);
            String report = runner.run(def,
                    effectiveQuery != null && !effectiveQuery.isBlank() ? effectiveQuery : req.getMessage(),
                    sessionId);
            // G.PRM.07：Files.walk 返回的 Stream 持有目录句柄，改 try-with-resources 确保关闭
            try (var walk = Files.walk(skillsDir)) {
                walk.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(java.io.File::delete);
            } catch (IOException ignored) {
                // 可忽略：同步跑完报告后清理 skillsDir 临时目录失败不影响报告结果，残留由启动钩子兜底清理
            }

            sessionManager.setContext(sessionId, "previous_agent_output", report);
            conversationService.appendMessage(sessionId, "assistant", report, entry.getDisplayName());
            isSuccess = report != null && !report.isBlank();
            log.info("Internal pregel sync done: {} chars, agent={}", report != null ? report.length() : 0, agentId);
            return new ChatResponse(sessionId, report, entry.getEndpoint());
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：同步编排主体混合多类操作（MinIO/落库/A2A）
            log.warn("Internal pregel sync failed: {}", e.getMessage());
            return new ChatResponse(sessionId, fallback.agentException(entry.getEndpoint()), entry.getEndpoint());
        } finally {
            registry.recordCall(entry.getAgentId(), entry.getEndpoint(), System.currentTimeMillis() - t0, isSuccess);
            ProgressLogger.release(sessionId);
        }
    }

    /**
     * internal://example.internal/ 内部 Agent：直接调用 standalone-mvp 报告写作引擎，不走 A2A HTTP。 
     *
     * @param target 流式目标上下文（发射器、会话、条目、意图）。
     * @param user 用户身份上下文（消息、用户ID、章节感知）。
     */
    private void streamInternalPregel(InternalStreamTarget target, InternalStreamUser user) {
        long t0 = System.currentTimeMillis();
        boolean isSuccess = false;
        SseEmitter emitter = target.emitter();
        String sessionId = target.sessionId();
        RegistryService.AgentEntry entry = target.entry();
        try {
            String agentId = entry.getEndpoint().substring("internal://example.internal/".length());
            log.info("Internal pregel: entry msg='{}' intent={} agentId={}", user.userMessage(), target.intent(),
                    agentId);
            // 用户消息已由 doRouteAndStream 开头统一落库，此处不重复；发 started 事件
            sendInternalStarted(target);

            // 从 agent_definitions 读 agent-def.json（reviewEnabled 侧效 + 运行时 MCP 合并见方法内）
            java.util.Optional<AgentDefinition> defOpt = loadInternalDefinition(agentId);
            if (defOpt.isEmpty()) {
                sendError(emitter, sessionId, entry.getEndpoint(),
                        "Agent definition not found: " + agentId);
                return;
            }

            // ── 意图判断统一走 DeepAgent 协调层（2026-09-08，RuleDispatch 关键词兜底已移除）──
            // KB 客户端、skills 运行时目录与 DeepAgent 判定在 prepareInternalRun 内完成（失败已发错误事件）
            java.util.Optional<InternalRunPlan> planOpt = prepareInternalRun(target, user, defOpt.get(), agentId);
            if (planOpt.isEmpty()) {
                return;
            }
            InternalRunPlan plan = planOpt.get();

            InternalWriteOutcome writeOutcome = runInternalWrite(target, user, plan);

            if (writeOutcome.kind() != InternalWriteKind.NORMAL) {
                // 兜底路由轮/非报告对话回答：已直推完成并收流（success=true 不触发重试）；
                // 重复请求（同会话已有写作在跑）：不发完成信号，直接退出。
                if (writeOutcome.kind() == InternalWriteKind.STREAM_CLOSED) {
                    isSuccess = true;
                    registry.recordCall(entry.getAgentId(), entry.getEndpoint(),
                            System.currentTimeMillis() - t0, true);
                }
                return;
            }
            isSuccess = finishInternalStream(target, writeOutcome.report(), agentId);
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
            handleInternalFailure(emitter, sessionId, entry, e);
        } finally {
            registry.recordCall(entry.getAgentId(), entry.getEndpoint(), System.currentTimeMillis() - t0, isSuccess);
            // 释放本会话 ProgressLogger 状态：所有读（落库）已在 try 内完成、轮询线程已停，防内存泄漏。
            ProgressLogger.release(sessionId);
        }
    }

    /**
     * 发送内部 pregel 流的 started 事件。
     *
     * @param target 流式目标上下文。
     */
    private void sendInternalStarted(InternalStreamTarget target) {
        RegistryService.AgentEntry entry = target.entry();
        String intent = target.intent();
        safeSend(target.emitter(), "started", "{\"agentId\":\"" + entry.getAgentId()
                + "\",\"agentName\":\"" + jsonEscape(entry.getDisplayName())
                + "\",\"intent\":\"" + jsonEscape(intent == null ? "" : intent) + "\"}");
    }

    /**
     * 读取 agent_definitions 中的 agent-def.json，并应用 reviewEnabled 侧效、合并运行时 MCP。
     *
     * @param agentId 智能体ID。
     * @return Agent 定义（不存在时为空）。
     */
    private java.util.Optional<AgentDefinition> loadInternalDefinition(String agentId) {
        var defEntity = agentBuilderService.getByAgentId(agentId);
        if (defEntity == null) {
            return java.util.Optional.empty();
        }
        AgentDefinition def = AgentDefinition.fromJson(defEntity.getDefinitionJson());
        com.openjiuwen.mvp.MvpConfig.get().reviewEnabled =
                false;  // M1：applyModelConfigFromDb 退役（平台默认活读），保留 HITL 侧效
        // 运行时合并 McpServiceRegistry 最新可用 MCP 进 def.mcp（DB definitionJson 是发布时快照，
        // 发布后新加的 MCP 不会进 def.mcp → 子智能体用不到）。合并最新可用 MCP，下发的覆盖 def 同名。
        mergeRuntimeMcpIntoDef(def);
        return java.util.Optional.of(def);
    }

    /**
     * 准备内部 pregel 运行计划：DeepAgent 判定、KB 客户端与 skills 运行时目录。
     *
     * @param target 流式目标上下文。
     * @param user 用户身份上下文。
     * @param def Agent 定义。
     * @param agentId 智能体ID。
     * @return 运行计划（skills 加载失败且已发错误事件时为空）。
     */
    private java.util.Optional<InternalRunPlan> prepareInternalRun(InternalStreamTarget target,
            InternalStreamUser user, AgentDefinition def, String agentId) {
        // ── 意图判断统一走 DeepAgent 协调层（2026-09-08，RuleDispatch 关键词兜底已移除）──
        // 进度询问/闲聊/改单章/新写作全由 DeepAgent 自主决策（它能区分对话与写作指令）。
        // 移除原因：RuleDispatch 有关键词误判——"你刚写到哪里了"命中动作动词"写"→DIRECT_COMMAND，
        // 又提不出章节号→掉进整图重跑（2026-09-08 测试环境实证：进度询问触发全文重写）。
        // 仅当 def 无 workflow.phases（无法构造协调层）时才直跑整图。
        boolean isUseDeepAgent = def.getWorkflow() != null
                && def.getWorkflow().getPhases() != null
                && !def.getWorkflow().getPhases().isEmpty();
        if (!isUseDeepAgent) {
            log.info("Internal pregel: def has no workflow.phases, cannot build DeepAgent orchestrator layer -> "
                    + "run whole graph directly, agentId={}", agentId);
        }

        // 按岗位 + 用户动态合并 KB 列表，创建 MultiKbClient（支持多 KB 聚合检索）。
        // 替代原来的 agent-def.json kb[0].name 单 KB 模式。
        List<String> kbNames = resolveKnowledgeBasesForAgent(agentId, user.userId(), target.sessionId());
        KbClient kbClient = internalKbClientFactory.createMulti(kbNames).orElse(null);
        log.info("Internal pregel: agent={} kbNames={} kbClient={}", agentId, kbNames,
                kbClient != null ? (kbClient instanceof com.openjiuwen.lead.orchestrator.MultiKbClient
                        ? "MultiKbClient" : "single") : "off(null)");

        // 从 MinIO 下载 skills 到临时目录（拿不到就报错，不写死在 jar 里）
        Path skillsDir = null;
        try {
            // 传 def：按 def.commonSkills 分流公共 skill 到 common/，供 DeepAgent 协调层
            // 经 skillDirectories 注入 SkillUseRail（章节 skill 仍平铺给 SkillLoader）
            skillsDir = agentBuilderService.resolveSkillsForRuntime(def);
            log.info("Internal pregel: skills dir={}", skillsDir);
        } catch (IllegalStateException e) {
            // 边界兜底：MinIO 下载 skills 运行时目录复合调用
            log.error("Internal pregel: failed to load skills from MinIO: {}", e.getMessage());
            sendError(target.emitter(), target.sessionId(), target.entry().getEndpoint(),
                    "无法加载 skills（MinIO 下载失败）: " + e.getMessage());
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(new InternalRunPlan(def, isUseDeepAgent, kbNames, kbClient, skillsDir));
    }

    /**
     * 创建并启动深度写作心跳任务（每 2s ping 一次，断连即置停止标志并 abort 会话 runner；
     * G.CON.12：显式单线程 ThreadPoolExecutor）。
     *
     * @param emitter 发射器。
     * @param stopFlag 停止标志。
     * @param sessionId 会话ID。
     * @return 已启动的心跳线程池（调用方在收口点 shutdown 回收）。
     */
    private ExecutorService startDeepWriteHeartbeat(SseEmitter emitter,
            java.util.concurrent.atomic.AtomicBoolean stopFlag, String sessionId) {
        // 心跳任务：每 2s 发 ping 检测客户端是否还在。SseEmitter 不自动检测 TCP 断开（见 streamFromAgent 注释），
        // 用户点"停止"(abortController.abort)/关页 → 客户端断 → 下次 ping 发送失败 → 置 stopFlag + abort runner。
        // stopFlag 停轮询任务 + runWithDeepAgent 消费循环；abort 停 DeepAgent 生产者（不起下一章）。
        // 当前在写章节写完才停（agent-core abort 只在 task 迭代间检查，不中断在飞 write_chapter）。
        ThreadPoolExecutor exec = new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), r -> {
                    Thread t = new Thread(r, "sse-heartbeat-deep");
                    t.setDaemon(true);
                    t.setUncaughtExceptionHandler((thread, throwable) ->
                            log.error("Deep-write heartbeat thread {} terminated", thread.getName(), throwable));
                    return t;
                });
        exec.allowCoreThreadTimeOut(true); // 空闲 worker 超时自回收（异常路径没走到 shutdown 时的兜底）
        exec.execute(() -> {
            while (!stopFlag.get()) {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    return;
                }
                if (stopFlag.get()) {
                    return;  // 醒后复查：置停后不再 ping（野 ping 失败会误触 runner.abort）
                }
                try {
                    emitter.send(SseEmitter.event().name("ping").data("{}"));
                } catch (IOException | IllegalStateException ex) {
                    // 边界兜底：心跳 ping 线程 emitter.send，断连/已完成兜底
                    stopFlag.set(true);
                    RunHandle h = runningHandles.get(sessionId);
                    if (h != null) {
                        h.runner().abort();
                    }
                    log.info("DeepAgent stream: client disconnected (heartbeat ping failed), stopping session={} "
                            + "(stop after current chapter finishes)", sessionId);
                    return;
                }
            }
        });
        return exec;
    }

    /**
     * DeepAgent 协调路径写报告：per-session 写作锁 + 编排器保持 + 两处提前收流分支。
     *
     * @param target 流式目标上下文。
     * @param user 用户身份上下文。
     * @param plan 运行计划。
     * @param stopFlag 停止标志。
     * @return 写作结果（类别 + 报告）。
     */
    private InternalWriteOutcome runDeepAgentWrite(InternalStreamTarget target, InternalStreamUser user,
            InternalRunPlan plan, java.util.concurrent.atomic.AtomicBoolean stopFlag) {
        SseEmitter emitter = target.emitter();
        String sessionId = target.sessionId();
        // per-session 写作锁：同一会话已有写作在跑时拒绝（防前端重试导致重复执行）
        if (!runningDeepAgentSessions.add(sessionId)) {
            log.warn("DeepAgent writing already in progress (session={}), skip duplicate request", sessionId);
            safeSendToken(emitter, "progress", "该会话正在写作中，请稍候…\n", null);
            safeSendToken(emitter, "result", "写作进行中，请勿重复提交", "done");
            return new InternalWriteOutcome(InternalWriteKind.SKIPPED, null);
        }
        DeepAgentResult deepResult;
        try {
            deepResult = runWithDeepAgent(new DeepAgentWriteContext(emitter, sessionId, user.userId(),
                    target.entry(), plan.def(), user.userMessage(), plan.kbClient(), plan.skillsDir(), stopFlag,
                    plan.kbNames(), user.isSectionsAware()));
        } finally {
            runningDeepAgentSessions.remove(sessionId);  // 释放锁
        }
        // 兜底路由轮（SliceF 一键修正确定性执行）：回执已直推+落库，跳过编排器保持/
        // 报告完成判定（getFinalReport 旧值会误发"报告生成完成"重复卡）直接收流——
        // 与下方"非报告对话回答"同款收流（done 后 success=true 不触发重试）。
        if (deepResult.isFullyHandled) {
            safeSendToken(emitter, "result", "已回复", "done");
            safeSend(emitter, "done", "{\"sessionId\":\"" + sessionId + "\",\"endpoint\":\""
                    + target.entry().getEndpoint() + "\"}");
            emitter.complete();
            log.info("DeepAgent fallback routing turn finished the stream session={}", sessionId);
            return new InternalWriteOutcome(InternalWriteKind.STREAM_CLOSED, null);
        }
        // ── P3-4 编排器链流保持（2026-09-01 灰度验证轮修复）──
        // 编排器模式下 DeepAgent 播报轮在 start_report 后即结束，但报告在编排器线程后台写。
        // 若就此收流：前端清 UI（其假设"报告写作都在一个流里"）+ 章轮询桥随流关闭 →
        // "闪现四章并行写然后消失"。保持本 SSE 到编排器终态：章进度/正文照旧经
        // progressThread+sink 推送（与旧链体验一致）。锁已释放：保持期间用户可发消息
        // （问进度/说停止——report_control 直达编排器）；客户端断连即退出保持（报告后台继续）。
        // runner 随传：hold 期播报轮复用（句柄重挂见 holdStreamForOrchestrator）。
        holdStreamForOrchestrator(emitter, sessionId, stopFlag, deepResult.runner);
        String report = deepResult.report;
        // 保持期间报告完成：deepResult 是播报轮时点的快照（report 空），补取最终报告
        // 让前端收到完成信号（章正文已全，走 chapterContents 兜底拼装）。
        if ((report == null || report.isBlank())
                && com.openjiuwen.mvp.runtime.orchestration.OrchestratorRegistry.get(sessionId)
                    .map(o -> o.status().controlState()
                        == com.openjiuwen.mvp.runtime.orchestration.OrchestratorStatus.ControlState.COMPLETED)
                    .orElse(false)) {
            report = assembleReportFromChapterContents(sessionId);
        }
        // 非报告对话回答（闲聊/进度询问/内容提问）：DeepAgent 已通过 narration 实时回答并推前端。
        // 跳过"报告写作完成/未完成"判定，直接发 done 成功结束，不冲掉回答、success=true 不触发重试。
        if (deepResult.hasDialogueReply && (report == null || report.isBlank())) {
            safeSendToken(emitter, "result", "已回复", "done");
            safeSend(emitter, "done", "{\"sessionId\":\"" + sessionId + "\",\"endpoint\":\""
                    + target.entry().getEndpoint() + "\"}");
            emitter.complete();
            log.info("DeepAgent dialogue answer completed (not a report), not sending writing "
                    + "complete/failure signal, session={}", sessionId);
            return new InternalWriteOutcome(InternalWriteKind.STREAM_CLOSED, null);
        }
        return new InternalWriteOutcome(InternalWriteKind.NORMAL, report);
    }

    /**
     * 运行报告生成（阻塞），期间起守护轮询线程把 ProgressLogger 章节状态/正文转成 chapter_chN SSE 事件。
     *
     * @param target 流式目标上下文。
     * @param user 用户身份上下文。
     * @param plan 运行计划。
     * @return 写作结果（类别 + 报告）。
     */
    private InternalWriteOutcome runInternalWrite(InternalStreamTarget target, InternalStreamUser user,
            InternalRunPlan plan) {
        SseEmitter emitter = target.emitter();
        String sessionId = target.sessionId();
        java.util.concurrent.atomic.AtomicBoolean stopFlag = new java.util.concurrent.atomic.AtomicBoolean(false);
        // 轮询任务句柄由 try-with-resources 收口：close 时置 stopFlag + latch 有界等轮询任务退出（≤2s）。
        try (ChapterPolling polling = startChapterPolling(emitter, stopFlag, sessionId, false,
                user.isSectionsAware())) {
            // 心跳任务池在 try 内创建并启动（G.CON.12）；停止仍靠 finally 置 stopFlag（不再 interrupt，G.CON.10）。
            ExecutorService heartbeatExec = startDeepWriteHeartbeat(emitter, stopFlag, sessionId);
            try {
                // DeepAgent 协调层路径（plan.isUseDeepAgent 已在 prepareInternalRun 判定）：DeepAgent 串行调 run_phase
                // （phase 间人话播报 + phase 内 Pregel 并行）。否则走原 ReportRunner 直跑整图。
                return plan.isUseDeepAgent()
                        ? runDeepAgentWrite(target, user, plan, stopFlag)
                        : runReportRunner(target, user, plan);
            } finally {
                heartbeatExec.shutdown(); // G.CON.12：优雅回收（外层 finally 随即置 stopFlag，任务 ≤2s 自然退出）
            }
        } finally {
            // 先置停止标志（不靠 interrupt）；轮询句柄 close 已 latch 有界等任务退出，确保不与主线程并发 send。
            // stopFlag 同时是心跳停止信号（G.CON.10：不再 interrupt 心跳）：心跳任务循环头+醒后复查
            // 即自然退出（≤2s），置停后不会再发 ping（防 emitter completed 后野 ping 失败路径误触 runner.abort）
            stopFlag.set(true);
            // ⚠ 不在此处删除 skillsDir 临时目录！
            // DeepAgent 的 taskLoop 在 STREAM_EXECUTOR 后台线程异步跑（streamTaskLoop），lead 侧 iter 消费完
            // （stream end）不代表 taskLoop 已停——abort 只在 task 迭代间检查，当前 write_chapter 写完才停，
            // 且 DialogueStopRail/abort 可能让 streamIterator 提前 close（iter end）但 taskLoop 后台继续调 write_chapter。
            // 若此处删了 skillsDir，后续（残留或跨 stream 复用的）write_chapter 调 loadSkillSchema 会找不到
            // skill.schema.yaml → 返回空 schema → 章节无字数约束/无子节结构（灰度实测"无子节定义"81次）。
            // skillsDir 留存代价小（每目录几 MB），由 lead 启动时清理旧 /tmp/skills-runtime-* 目录兜底（见启动钩子）。
        }
    }

    /**
     * ReportRunner 直跑整图路径（def 无 workflow.phases 时）。
     *
     * @param target 流式目标上下文。
     * @param user 用户身份上下文。
     * @param plan 运行计划。
     * @return 写作结果（恒为 NORMAL）。
     */
    private InternalWriteOutcome runReportRunner(InternalStreamTarget target, InternalStreamUser user,
            InternalRunPlan plan) {
        ReportRunner runner = new ReportRunner(
                new ProxyLlmClient(target.entry().getAgentId()).withSessionId(target.sessionId()),
                plan.kbClient(), plan.skillsDir());
        String report = runner.run(plan.def(), user.userMessage(), target.sessionId());
        return new InternalWriteOutcome(InternalWriteKind.NORMAL, report);
    }

    /**
     * 收尾内部 pregel 流：完成信号、章节/进度/大纲/检索卡片落库、思考流收尾并收流。
     * <p>各步骤顺序不可调整：全部读（落库）完成后再由调用方释放 ProgressLogger。
     *
     * @param target 流式目标上下文。
     * @param report 最终报告（可能为空）。
     * @param agentId 智能体ID。
     * @return 是否成功（落库章节数大于 0）。
     */
    private boolean finishInternalStream(InternalStreamTarget target, String report, String agentId) {
        SseEmitter emitter = target.emitter();
        String sessionId = target.sessionId();
        // 判断报告是否真的写完：DeepAgent 路径下 finalReport 非空才算跑完 assemble；
        // ReportRunner 直跑路径 report 非空才算完。空=中途停止/异常，不能发"完成"误导用户。
        boolean isReportComplete = report != null && !report.isBlank();
        if (isReportComplete) {
            safeSendToken(emitter, "progress", "报告生成完成", "done");
            safeSendToken(emitter, "result", "报告已生成完成", "done");
        } else {
            log.warn("Internal pregel: report empty (writing not finished, only {} chapters written), not sending "
                    + "completion signal, agent={}", ProgressLogger.getChapterContents(sessionId).size(), agentId);
            safeSendToken(emitter, "progress", "写作未完成（报告为空，可能中途停止）", "done");
            safeSendToken(emitter, "result", "写作未完成，请重试或检查日志", "done");
        }

        // 落库：按章节各存一条带 phase 的消息（镜像 streamFromAgent 的 phase 持久化），
        // 这样 refreshThread 重载后左栏 ReportPanel 仍能从 chapter_chN 消息恢复各章正文，
        // 而不是只剩 result 兜底导致"各章节待生成"。
        Map<String, String> finalContents = ProgressLogger.getChapterContents(sessionId);
        RegistryService.AgentEntry entry = target.entry();
        int persistedChapters = persistChapterContents(sessionId, entry, finalContents);
        persistResultAndProgressMessages(sessionId, entry, finalContents, isReportComplete);

        persistChapterOutlines(sessionId, entry);
        persistRetrievalCards(sessionId, entry);
        // 思考流收尾（2026-10-13）：补落最后一段（轮询线程每 500ms 已补过，这里兜最后一批）。
        // 不摘缓冲——本轮还没结束（编排器自触发的播报轮同属本轮），轮次边界是用户消息落库。
        flushThinking(sessionId);
        // 全文报告保留在 session context（供后续 Agent 跨 Agent 上下文共享）
        sessionManager.setContext(sessionId, "previous_agent_output", report);
        return finishInternalStreamTail(target, agentId, report, persistedChapters);
    }

    /**
     * 章节正文兜底落库：按章各 upsert 一条带 phase 的消息（从 finishInternalStream 原样抽出，G.MET.01）。
     *
     * @param sessionId 会话ID。
     * @param entry 目标智能体条目。
     * @param finalContents 章节正文快照。
     * @return 成功落库的章节数。
     */
    private int persistChapterContents(String sessionId, RegistryService.AgentEntry entry,
            Map<String, String> finalContents) {
        int persistedChapters = 0;
        for (Map.Entry<String, String> ce : finalContents.entrySet()) {
            int n = parseChapterNumber(ce.getKey());
            String content = ce.getValue();
            if (n > 0 && content != null && !content.isBlank()) {
                // upsert 幂等：DeepAgent 路径下 write_chapter 已同步落库过该章，这里只是兜底替换（不重复追加）。
                conversationService.upsertMessage(sessionId, "assistant", content, entry.getDisplayName(),
                        "chapter_ch" + n);
                persistedChapters++;
            }
        }
        return persistedChapters;
    }

    /**
     * result 完成信号与进度消息落库（从 finishInternalStream 原样抽出，语句顺序不变）。
     *
     * @param sessionId 会话ID。
     * @param entry 目标智能体条目。
     * @param finalContents 章节正文快照。
     * @param isReportComplete 报告是否写完。
     */
    private void persistResultAndProgressMessages(String sessionId, RegistryService.AgentEntry entry,
            Map<String, String> finalContents, boolean isReportComplete) {
        // result 完成信号也落库（短文本，右栏显示完成状态）。
        // upsert（按 phase 幂等）：编排器 wakeHandler 的 REPORT_COMPLETED 已落一条 result，
        // append 会双份（重写轮灰度实证刷新后两条"报告已生成完成"绿色完成卡片）——upsert 保持恒一条。
        conversationService.upsertMessage(sessionId, "assistant",
            isReportComplete ? "报告已生成完成" : "写作未完成（报告为空）", entry.getDisplayName(), "result");

        // 进度消息落库：progress（阶段）和 progress_chN（每章完成字数），
        // 这样 refreshThread 重载后右侧对话框仍能展示进度气泡，而不是空的。
        conversationService.appendMessage(sessionId, "assistant", "检索数据…\n写作中…\n组装报告…",
                entry.getDisplayName(), "progress");
        for (Map.Entry<String, String> ce : finalContents.entrySet()) {
            int n = parseChapterNumber(ce.getKey());
            String content = ce.getValue();
            if (n > 0 && content != null && !content.isBlank()) {
                conversationService.appendMessage(sessionId, "assistant",
                    "正在撰写\n已完成 " + content.length() + " 字", entry.getDisplayName(), "progress_ch" + n);
            }
        }
    }

    /**
     * 子节标题落库：chapter_outline_chN（大纲 rail 刷新后不丢；从 finishInternalStream 原样抽出）。
     *
     * @param sessionId 会话ID。
     * @param entry 目标智能体条目。
     */
    private void persistChapterOutlines(String sessionId, RegistryService.AgentEntry entry) {
        try {
            Map<String, Object> state = ProgressLogger.getState(sessionId);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> chapters = (List<Map<String, Object>>) state.get("chapters");
            if (chapters != null) {
                for (var ch : chapters) {
                    if (!(ch.get("name") instanceof String name)) {
                        continue;
                    }
                    int n = parseChapterNumber(name);
                    @SuppressWarnings("unchecked")
                    List<String> subs = (List<String>) ch.get("subSections");
                    if (n > 0 && subs != null && !subs.isEmpty()) {
                        // 幂等落库（2026-10-13）：与章完成回填（ChapterContentSaver.saveOutline）同 phase，
                        // 改 upsert 防同 phase 两条并存——append 永不去重，前端「最后一条同 phase 胜出」会让
                        // 这份未过 backfill 的 schema 标题顶掉带真实标题的那条（rail 与正文对不上的第二成因）。
                        // 静态节标题现由 SectionTitleAligner 落库前对齐，两侧同真值。
                        conversationService.upsertMessage(sessionId, "assistant",
                            String.join("\n", subs), entry.getDisplayName(), "chapter_outline_ch" + n);
                    }
                }
            }
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException ignored) {
            // 边界兜底：ProgressLogger 轮询读与消息落库混合
        }
    }

    /**
     * 检索卡片流落库（!593）：retrieval_chN（NDJSON，用户拍板"写完要留下来"——流结束
     * refreshThread 从 DB 重载消息，不落库则卡片消失）。upsert 按 phase 幂等（重写轮覆盖
     * 上一轮同章卡片）；每章取缓冲最新 ≤50 条防长会话膨胀（从 finishInternalStream 原样抽出）。
     *
     * @param sessionId 会话ID。
     * @param entry 目标智能体条目。
     */
    private void persistRetrievalCards(String sessionId, RegistryService.AgentEntry entry) {
        try {
            Map<String, Object> state = ProgressLogger.getState(sessionId);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> chapters = (List<Map<String, Object>>) state.get("chapters");
            if (chapters != null) {
                for (var ch : chapters) {
                    persistOneChapterRetrievals(sessionId, entry, ch);
                }
            }
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException ignored) {
            // 边界兜底：ProgressLogger 轮询读与消息落库混合
        }
    }

    /**
     * 单章检索卡片落库（persistRetrievalCards 循环体原样抽出；循环内 continue 语义等价改为 return）。
     *
     * @param sessionId 会话ID。
     * @param entry 目标智能体条目。
     * @param ch 章节状态快照。
     */
    private void persistOneChapterRetrievals(String sessionId, RegistryService.AgentEntry entry,
            Map<String, Object> ch) {
        if (!(ch.get("name") instanceof String name)) {
            return;
        }
        int n = parseChapterNumber(name);
        // 公共检索伪章（index=0）落库为 retrieval_ch0（用户拍板"写完要留下来"同口径）
        boolean isCommonEntry = n <= 0
            && Integer.valueOf(0).equals(ch.get("index"))
            && COMMON_RETRIEVAL_CHAPTER_NAME.equals(name);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> retrievals = (List<Map<String, Object>>) ch.get("retrievals");
        if ((n > 0 || isCommonEntry) && retrievals != null && !retrievals.isEmpty()) {
            String ndjson = buildRetrievalNdjson(retrievals);
            if (!ndjson.isEmpty()) {
                conversationService.upsertMessage(sessionId, "assistant",
                    ndjson, entry.getDisplayName(), "retrieval_ch" + n);
            }
        }
    }

    /**
     * 检索记录列表序列化为 NDJSON（取最新 ≤50 条；单条序列化失败仅跳过该条，不影响其余记录）。
     *
     * @param retrievals 检索记录列表。
     * @return NDJSON 文本（无有效记录时为空串）。
     */
    private String buildRetrievalNdjson(List<Map<String, Object>> retrievals) {
        StringBuilder ndjson = new StringBuilder();
        int from = Math.max(0, retrievals.size() - 50);
        for (int i = from; i < retrievals.size(); i++) {
            try {
                ndjson.append(mapper.writeValueAsString(retrievals.get(i))).append('\n');
            } catch (JsonProcessingException ignored) {
                // 可忽略：单条检索记录序列化失败仅跳过该条 ndjson，不影响其余记录与落库主流程
            }
        }
        return ndjson.toString();
    }

    /**
     * 内部 pregel 流收尾段：success 判定 + done 事件 + 收流 + 完成日志（从 finishInternalStream
     * 尾部原样抽出，语句顺序不变；emitter/sessionId/endpoint 均取自同一 target 记录，值等价）。
     *
     * @param target 流式目标上下文。
     * @param agentId 智能体ID。
     * @param report 最终报告（可能为空）。
     * @param persistedChapters 已落库章节数。
     * @return 是否成功（落库章节数大于 0）。
     */
    private boolean finishInternalStreamTail(InternalStreamTarget target, String agentId, String report,
            int persistedChapters) {
        // Bug I 修法（治标）：流式产出真实内容 + 7 章落盘即算成功。agent-runtime-java 的
        // runner.run() 返回值聚合 bug 会让 report 为空（流式产 1196 chunks + REPORT_COMPLETE
        // 但 run() 返回值没聚合），旧判定 report 为空即 success=false → 不发完成信号 → 前端卡
        // 「等待生成」/「报告写作已终止」(demo_report_agent_v1，errorRate（示例数据）)。改判 persistedChapters>0：
        // 7 章落盘已证报告生成完成。完成信号(:959-961)与 result 落库(:977)在 success 判定前已无条件发，
        // 此处 success 仅影响 registry.recordCall 统计（修后 errorRate 恢复正常）。
        // 治本在 agent-runtime-java 层修 runner.run() 返回值聚合，见交接文档 Bug I 节。
        boolean isSuccess = persistedChapters > 0;
        safeSend(target.emitter(), "done", "{\"sessionId\":\"" + target.sessionId() + "\",\"endpoint\":\""
                + target.entry().getEndpoint() + "\"}");
        target.emitter().complete();
        log.info("Internal pregel done: {} chars, persistedChapters={}, agent={}, success={}",
                report != null ? report.length() : 0, persistedChapters, agentId, isSuccess);
        return isSuccess;
    }

    /**
     * 处理内部 pregel 流失败：发错误事件（模型不可用友好文案 → 根因 → 兜底文案）。
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @param entry 目标智能体条目。
     * @param e 异常。
     */
    private void handleInternalFailure(SseEmitter emitter, String sessionId, RegistryService.AgentEntry entry,
            Exception e) {
        // 边界兜底：流式编排主体混合多类操作
        log.warn("Internal pregel failed: {}", e.getMessage(), e);
        // 平台无可用模型 → 用户友好文案（否则此前落 agentException「处理异常转人工」不交代原因）
        String friendly = modelUnavailableFriendly(e, "写作模型").orElse(null);
        if (friendly != null) {
            sendError(emitter, sessionId, entry.getEndpoint(), friendly);
            return;
        }
        // 若是检索空短路（IllegalStateException 透传或被 Pregel/ReportRunner 包裹），把真实原因透给前端
        String userMsg = extractRootMessage(e).orElse(null);
        if (userMsg == null) {
            userMsg = fallback.agentException(entry.getEndpoint());
        }
        sendError(emitter, sessionId, entry.getEndpoint(), userMsg);
    }

    /**
     * DeepAgent 协调路径：DeepAgent 串行调 write_chapter 工具逐章推进（章间人话播报 + 自主通信上报质检）。
     * <p>章节正文由 WriteChapterTool 内部复用 ReportAgentFactory.writeChapter（三阶段流水线）→ ProgressLogger 记录，
     * 外层 startChapterProgressPolling 照常轮询转 chapter_chN SSE。本方法负责消费 DeepAgent stream 的
     * narration chunk（llm_output → progress token）+ write_chapter 的 notify_coordinator 上报（同样 llm_output）。
     * <p>返回最终报告（assemble 写入 ctx.finalReport）。
     */
    /** runWithDeepAgent 结果：区分"报告写作(report 非空)"与"非报告对话回答(report 空+hasDialogueReply)"。
     *  runner 随结果带出：hold 期播报轮复用同一 runner（同 conversation 对话历史 + 编排器工具面）。 */
    private static final class DeepAgentResult {
        final String report;
        final boolean hasDialogueReply;
        final com.openjiuwen.mvp.runtime.LeadDeepAgentRunner runner;

        /** 兜底路由轮（质检四问题 spec 2026-10-12 Q3 SliceF，一键修正确定性执行）：回执已直推+落库，
         *  调用方跳过编排器保持/报告完成判定（getFinalReport 旧值会误发"报告生成完成"）直接收流。 */
        final boolean isFullyHandled;

        DeepAgentResult(String report, boolean hasDialogueReply,
                        com.openjiuwen.mvp.runtime.LeadDeepAgentRunner runner) {
            this(report, hasDialogueReply, runner, false);
        }
        DeepAgentResult(String report, boolean hasDialogueReply,
                        com.openjiuwen.mvp.runtime.LeadDeepAgentRunner runner, boolean isFullyHandled) {
            this.report = report;
            this.hasDialogueReply = hasDialogueReply;
            this.runner = runner;
            this.isFullyHandled = isFullyHandled;
        }
    }

    /**
     * 构造 ChapterContentLoader：从 conversation.messages 读已写章节正文（chapter_chN），供 WriteChapterTool
     * 断点续写/重写时恢复 ctx。主题（KB 检索词）由 DeepAgent 调 retrieve/write_chapter 时作 topic 参数传入，不从历史猜。
     * lastChapterEditAtMs（评分 QA 闸判「正文新于质检」的输入）：实现=OptimizationCenterProjection.maxChapterEditMs
     * 单一实现（P1 时间源契约），与 loadChapters 同一 messages 取数源。
     *
     * @param userId 当前用户，用于按主题跨会话回落的同用户隔离
     * @return 章节内容加载器
     */
    private com.openjiuwen.mvp.runtime.tool.ChapterContentLoader buildChapterLoader(String userId) {
        return new com.openjiuwen.mvp.runtime.tool.ChapterContentLoader() {
            @Override
            public Map<String, String> loadChapters(String convId) {
                return loadChaptersFromMessages(convId);
            }

            @Override
            public Long lastChapterEditAtMs(String convId) {
                return resolveLastChapterEditMs(convId);
            }

            /**
             * 跨会话主题回落 SPI 实现（缺陷② B-min）：按主题读同用户历史会话章正文，只读不写。
             *  隔离域=同 userId（跨用户绝不接续）+ 同 agentType（会话真值）。miss → 空 Map。
             *  2026-10-09 用户拍板新建对话不继承历史会话（全量重新生成）——唯一消费方
             *  WriteChapterTool.restoreChaptersFromDb 已停呼，本实现保留休眠（服务层
             *  findChaptersByTopic 及其测试照常，产品回摆只需重接消费侧触发）。 
             *
             * @param convId 会话ID。
             * @param topic 主题。
             * @return 返回主题对应的结果。
             */
            @Override
            public Map<String, String> loadChaptersByTopic(String convId, String topic) {
                return loadChaptersByTopicFromDb(userId, convId, topic);
            }
        };
    }

    /**
     * 从会话 messages 读已写章节正文（chapter_chN；原 buildChapterLoader 匿名类 loadChapters
     * 方法体原样抽出，G.MET.01 行数收敛，语句与语义逐行不变）。
     *
     * @param convId 会话ID。
     * @return 章节 phase → 正文映射（无数据返回空 Map）。
     */
    private Map<String, String> loadChaptersFromMessages(String convId) {
        Map<String, String> result = new java.util.LinkedHashMap<>();
        try {
            Map<String, Object> conv = conversationService.get(convId).orElse(null);
            if (conv == null) {
                return result;
            }
            Object msgs = conv.get("messages");
            if (!(msgs instanceof List<?> list)) {
                return result;
            }
            collectChapterPhaseContents(list, result);
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：章节内容加载器实现，混合多类操作
            log.debug("ChapterContentLoader load failed for {}: {}", convId, e.getMessage());
        }
        return result;
    }

    /**
     * 把会话消息列表里 chapter_chN 相位的正文收集进目标映射（原 loadChapters 循环体原样抽出；
     * 循环变量 o 更名 item——新代码行禁单字母 o）。
     *
     * @param list 会话消息列表。
     * @param target 收集目标（phase → 正文）。
     */
    private void collectChapterPhaseContents(List<?> list, Map<String, String> target) {
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) {
                continue;
            }
            String phase = m.get("phase") instanceof String s ? s : null;
            if (phase != null && phase.startsWith("chapter_ch")) {
                String content = m.get("content") instanceof String s ? s : null;
                if (content != null && !content.isBlank()) {
                    target.put(phase, content);
                }
            }
        }
    }

    /**
     * 最近章节编辑时间（原 lastChapterEditAtMs 方法体抽出，语义不变；G.MET.06：return 不带
     * null 字面量，可空语义改由具名局部变量中转——{@code ChapterContentLoader} 为 agent-core
     * 外部 SPI，签名固定返回 {@code Long}，null 表示「无章节编辑时间戳」由 SPI 调用方契约处理；
     * 内部计算仍用 {@link java.util.OptionalLong}）。
     *
     * @param convId 会话ID。
     * @return 最近章节编辑时间（毫秒）；无数据返回 null（经具名局部变量中转，非字面量）。
     */
    private Long resolveLastChapterEditMs(String convId) {
        Long editAtMs = null; // SPI 可空语义：null=无章节编辑时间戳（赋值中转，return 不带字面量）
        try {
            Map<String, Object> conv = conversationService.get(convId).orElse(null);
            if (conv != null) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> msgs = (List<Map<String, Object>>) conv.get("messages");
                java.util.OptionalLong r =
                        com.openjiuwen.lead.admin.optimization.OptimizationCenterProjection
                                .maxChapterEditMs(msgs);
                if (!r.isEmpty()) {
                    editAtMs = Long.valueOf(r.getAsLong());
                }
            }
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：章节内容加载器实现，混合多类操作
            log.debug("lastChapterEditAtMs failed for {}: {}", convId, e.getMessage());
        }
        return editAtMs;
    }

    /**
     * 跨会话主题回落（原 loadChaptersByTopic 方法体原样抽出，缺陷② B-min 语义不变）：按主题读
     * 同用户历史会话章正文，只读不写。隔离域=同 userId（跨用户绝不接续）+ 同 agentType（会话真值）。
     * miss → 空 Map。消费方现状与休眠说明见匿名类委托处 javadoc。
     *
     * @param userId 当前用户（同用户隔离）。
     * @param convId 会话ID。
     * @param topic 主题。
     * @return 返回主题对应的结果。
     */
    private Map<String, String> loadChaptersByTopicFromDb(String userId, String convId, String topic) {
        try {
            Map<String, Object> conv = conversationService.get(convId).orElse(null);
            if (conv == null) {
                return Map.of();
            }
            String agentType = conv.get("agent_type") instanceof String s ? s : null;
            return conversationService.findChaptersByTopic(userId, agentType, convId, topic);
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：章节内容加载器实现，混合多类操作
            log.debug("loadChaptersByTopic failed for {}: {}", convId, e.getMessage());
            return Map.of();
        }
    }

    /**
     * 构造 ChapterContentSaver：write_chapter 写完一章立即把 chapter_chN 落 DB（upsert 幂等，重写替换非追加）。
     * 不再靠 run 结束才批量落库——后者在 lead 重启/崩溃时丢「已写未落库」整章，且 DeepAgent 据对话记忆
     * （checkpointer 同步持久化，重启后存活）「记得已写」而跳过重写 → 整章静默丢失（第二章盈利预测实测）。
     *
     * @param displayName 消息落库时使用的展示名
     * @return 章节内容保存器
     */
    private com.openjiuwen.mvp.runtime.tool.ChapterContentSaver buildChapterSaver(String displayName) {
        return new com.openjiuwen.mvp.runtime.tool.ChapterContentSaver() {
            @Override
            public void saveChapter(String conversationId, int chapterNum, String content) {
                try {
                    conversationService.upsertMessage(conversationId, "assistant", content, displayName,
                            "chapter_ch" + chapterNum);
                } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
                    // 边界兜底：章节内容消息落库，失败不阻断主流程
                    log.warn("Chapter sync persist failed ch{} (session={}): {}",
                        chapterNum, conversationId, e.getMessage());
                }
            }
            @Override
            public void saveOutline(String conversationId, int chapterNum, java.util.List<String> subSections) {
                try {
                    // 大纲同步落库（chapter_outline_chN）：每章 outline 生成后立即落 DB，跨轮累积。
                    // 防报告完成后批量读 ProgressLogger 落库时内存被新 stream 清空致大纲缺失（刷新页面看不到大纲）。
                    conversationService.upsertMessage(conversationId, "assistant",
                        String.join("\n", subSections), displayName, "chapter_outline_ch" + chapterNum);
                } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
                    // 边界兜底：章节内容消息落库，失败不阻断主流程
                    log.warn("Outline sync persist failed ch{} (session={}): {}",
                        chapterNum, conversationId, e.getMessage());
                }
            }
        };
    }

    /**
     * 装配章节读写器（成对）：加载器按用户装配，保存器包写回门禁 rail 并经 SSE
     * {@code chapter_write_check} 播报。emitter 动态解析同 chapterContentSink（§10.6 方案A，accept 时点会话）。
     *
     * @param userId 用户ID。
     * @param displayName 智能体展示名（保存器落库署名）。
     * @param requestEmitter 请求侧 emitter（活跃 emitter 解析兜底）。
     * @param sessionId 会话ID。
     * @return 章节读写器持有者。
     */
    private ChapterIo buildChapterIo(String userId, String displayName, SseEmitter requestEmitter,
            String sessionId) {
        // 播报走 SSE 命名事件 chapter_write_check（quick_actions 同款协议，旧前端静默忽略）；
        // 载荷由 mvp 侧 QualityWriteRail.payloadJson 组装（QuickActionBuilder.toJson 先例：mvp 拥有
        // 载荷，lead 只发射）。
        com.openjiuwen.mvp.runtime.WriteCheckSink writeCheckSink = (checkSessionId, chapterNum, message) -> {
            try {
                String lookupId = checkSessionId != null ? checkSessionId : sessionId;
                SseEmitter active = resolveActiveEmitter(lookupId, requestEmitter);
                sendSseEvent(active, "chapter_write_check",
                    com.openjiuwen.mvp.runtime.QualityWriteRail.payloadJson(chapterNum, message));
            } catch (IllegalStateException | IllegalArgumentException ignored) {
                // 边界兜底：SSE emitter.send，客户端断连兜底
            }
        };
        // P0 写回门禁 rail（spec 质检写回门禁rail与闭环收口-2026-09-25 T2）：lead 装配单点 wrap——
        // 覆盖 factory（写章/补写）/writeBack（revise_section 整章重写）/ReviseSectionTool（精修稿）
        // 三通道（runner 把 saver 分发 factory+writeChapterTool+ReviseSectionTool，rail 单点包不双跑；
        // A2 事故恰是精修绕闸，故不在 spec 原两装配点各自包）。已知缺口：DAG 结束 lead 兜底
        // finalContents upsert 不走 chapterSaver，不经 rail。
        com.openjiuwen.mvp.runtime.tool.ChapterContentLoader loader = buildChapterLoader(userId);
        com.openjiuwen.mvp.runtime.tool.ChapterContentSaver saver =
                com.openjiuwen.mvp.runtime.QualityWriteRail.wrap(buildChapterSaver(displayName), writeCheckSink);
        return new ChapterIo(loader, saver);
    }

    /**
     * 章节读写器持有者（加载器 + 保存器成对装配，避免声明与使用点跨 40+ 行）。
     *
     * @param loader 章节正文加载器。
     * @param saver 章节正文保存器（已包写回门禁 rail）。
     */
    private record ChapterIo(com.openjiuwen.mvp.runtime.tool.ChapterContentLoader loader,
            com.openjiuwen.mvp.runtime.tool.ChapterContentSaver saver) {
    }

    private DeepAgentResult runWithDeepAgent(DeepAgentWriteContext ctx) {
        final SseEmitter requestEmitter = ctx.emitter();
        com.openjiuwen.mvp.runtime.tool.ChapterContentSink chapterContentSink =
                buildChapterContentSink(ctx, requestEmitter);
        // 章节读写器：写回门禁 rail 单点 wrap（覆盖 factory/writeBack/ReviseSectionTool 三通道）+
        // chapter_write_check SSE 播报；成对装配收敛到 buildChapterIo（G.DCL.02：避免成对声明与使用跨 40+ 行）。
        ChapterIo chapterIo = buildChapterIo(ctx.userId(), ctx.entry().getDisplayName(), requestEmitter,
                ctx.sessionId());
        com.openjiuwen.mvp.runtime.quality.QuickActionSink quickActionSink =
                buildQuickActionSink(ctx, requestEmitter);
        LeadDeepAgentRunner runner = createDeepAgentRunner(ctx, chapterIo, chapterContentSink);
        runner.setQuickActionSink(quickActionSink);
        attachRunnerCallbacks(runner, ctx, requestEmitter, quickActionSink);
        registerRunHandle(runner, ctx);
        try {
            java.util.Optional<DeepAgentResult> optimized = tryDeterministicOptimize(runner, ctx);
            if (optimized.isPresent()) {
                return optimized.get();
            }
            initDeepAgentProgress(ctx);
            DeepAgentConsumeState state = consumeDeepAgentStream(runner, ctx);
            if (state.isTimedOut) {
                return new DeepAgentResult(null, false, runner);  // 外层走"写作未完成"分支，不重复发错误
            }
            return finishDeepAgentTurn(runner, ctx, state);
        } finally {
            cleanupDeepAgentRun(runner, ctx);
        }
    }
    /**
     * DeepAgent 写轮上下文（11 参收敛为参数对象，G.MET.01）。
     *
     * @param emitter 请求侧 SSE 发射器。
     * @param sessionId 会话ID。
     * @param userId 用户ID。
     * @param entry 智能体注册条目。
     * @param def 智能体定义。
     * @param userMessage 用户原始消息。
     * @param kbClient 知识库客户端（无可用 KB 时为 null）。
     * @param skillsDir 运行时 skills 目录。
     * @param stopFlag 停止标志（心跳 ping 失败时置位）。
     * @param kbNames 知识库名列表。
     * @param isSectionsAware 章节列表感知。
     */
    private record DeepAgentWriteContext(SseEmitter emitter, String sessionId, String userId,
            RegistryService.AgentEntry entry, AgentDefinition def, String userMessage, KbClient kbClient,
            Path skillsDir, AtomicBoolean stopFlag, List<String> kbNames, boolean isSectionsAware) {
    }

    /**
     * chunk 消费结果（超时标记 + 计数 + 叙述缓冲）。
     *
     * @param isTimedOut 是否因 watchdog 超时中止。
     * @param chunkCount 已消费 chunk 数。
     * @param narrationBuf 叙述文本缓冲（phase 间人话）。
     */
    private record DeepAgentConsumeState(boolean isTimedOut, int chunkCount, StringBuilder narrationBuf) {
    }

    /**
     * chunk 心跳 watchdog 上下文（参数对象，跨线程共享时间戳与触发标记）。
     *
     * @param runner DeepAgent runner。
     * @param ctx 写轮上下文。
     * @param consumerThread 消费线程（超时中断目标）。
     * @param lastEventMs 最近一次收到 chunk 的时间戳（单元素数组，跨线程共享）。
     * @param watchdogFired 是否已触发（防重复）。
     */
    private record WatchdogSpec(LeadDeepAgentRunner runner, DeepAgentWriteContext ctx, Thread consumerThread,
            long[] lastEventMs, AtomicBoolean watchdogFired) {
    }

    /**
     * 收尾报告解析结果。
     *
     * @param report 最终报告（可能为空）。
     * @param hasDialogueReply 是否按对话回答处理。
     */
    private record FinalReportOutcome(String report, boolean hasDialogueReply) {
    }

    /**
     * 装配章节正文流式 sink（每章 delta → chapter_chN SSE；节级文本 → section 事件）。
     *
     * @param ctx 写轮上下文。
     * @param requestEmitter 请求侧 emitter（活跃 emitter 解析兜底）。
     * @return 章节正文 sink。
     */
    private com.openjiuwen.mvp.runtime.tool.ChapterContentSink buildChapterContentSink(
            DeepAgentWriteContext ctx, SseEmitter requestEmitter) {
        final String fallbackSessionId = ctx.sessionId();
        final boolean isSectionsAware = ctx.isSectionsAware();
        return new com.openjiuwen.mvp.runtime.tool.ChapterContentSink() {
            @Override
            public void accept(String sinkSessionId, int chapterNum, String delta, String phaseEvent) {
                if (chapterNum <= 0) {
                    return;
                }
                // 会话按调用传入解析（2026-09-17 修串台）：工具实例被 DeepAgent 跨会话复用，旧实例捕获的
                // sessionId 属于早前流——优先 sink 调用方传入的当前会话，null 回落构造时捕获值。
                String lookupId = sinkSessionId != null && !sinkSessionId.isBlank()
                        ? sinkSessionId : fallbackSessionId;
                if ("replace".equals(phaseEvent) || "reset".equals(phaseEvent)) {
                    // 重写清空/骨架清除（reset）：重置流式记账，让轮询线程从 0 开始
                    com.openjiuwen.mvp.runtime.ProgressLogger.resetStreamedLen(lookupId, chapterNum);
                }
                SseEmitter active = resolveActiveEmitter(lookupId, requestEmitter);
                safeSendToken(active, "chapter_ch" + chapterNum, delta, phaseEvent);
                if (delta != null && !delta.isEmpty() && !"replace".equals(phaseEvent)
                        && !"reset".equals(phaseEvent)) {
                    com.openjiuwen.mvp.runtime.ProgressLogger.addStreamedLen(lookupId, chapterNum, delta.length());
                }
            }

            @Override
            public void acceptSection(String sinkSessionId, int chapterNum, String sectionId, String text,
                    String signal) {
                if (chapterNum <= 0 || sectionId == null || sectionId.isEmpty()) {
                    return;
                }
                String lookupId = sinkSessionId != null && !sinkSessionId.isBlank()
                        ? sinkSessionId : fallbackSessionId;
                SseEmitter active = resolveActiveEmitter(lookupId, requestEmitter);
                safeSendSectionEvent(active, chapterNum, sectionId, text, signal);
                if ("reset".equals(signal)) {
                    log.debug("[section-sink] session={} ch{} section={} RESET emitterHash={}",
                        lookupId, chapterNum, sectionId, System.identityHashCode(active));
                }
            }

            @Override
            public boolean sectionAware(String sinkSessionId) {
                return isSectionsAware;
            }
        };
    }

    /**
     * 装配质检/评分动线按钮 sink（quick_actions SSE）：mvp 构建载荷，lead 只发射。
     *
     * @param ctx 写轮上下文。
     * @param requestEmitter 请求侧 emitter（活跃 emitter 解析兜底）。
     * @return 动线按钮 sink。
     */
    private com.openjiuwen.mvp.runtime.quality.QuickActionSink buildQuickActionSink(DeepAgentWriteContext ctx,
            SseEmitter requestEmitter) {
        final String fallbackSessionId = ctx.sessionId();
        final String agentId = ctx.def().getAgentId();
        return (sinkSessionId, anchor, actions) -> {
            try {
                String json = com.openjiuwen.mvp.runtime.quality.QuickActionBuilder
                    .toJson(anchor, actions, agentId);
                if (json == null) {
                    return;
                }
                // 会话键必须用 sink.accept 传入的 sinkSessionId（工具当前会话），不能用构造时捕获的 sessionId：
                // DeepAgent 对同 card id 复用先注册的工具实例，旧实例拿捕获 sessionId 查询会落到已摘除句柄。
                String lookupId = sinkSessionId != null ? sinkSessionId : fallbackSessionId;
                SseEmitter active = resolveActiveSinkEmitter(lookupId, requestEmitter);
                // 必须走 sendSseEvent 命名事件（event: quick_actions）——safeSendToken 恒发 event:token
                // 把语义塞 data.phase，前端 token 分支会把 JSON 当正文渲染（E2E 实证）。
                sendSseEvent(active, "quick_actions", json);
                // T7.2 优化中心入口：OC_ENTRY_ANCHORS 命中时并列挂「🧾 优化中心」气泡（本单点收口）。
                sendOptimizationCenterEntry(active, anchor, agentId);
            } catch (IllegalStateException | IllegalArgumentException ignored) {
                // 边界兜底：SSE emitter.send，客户端断连兜底
            }
        };
    }

    /**
     * 解析 sink 调用时点的活跃 emitter（重订阅优先，其次未停止的会话句柄）。
     *
     * @param sessionId 会话ID。
     * @param requestEmitter 请求侧 emitter（兜底）。
     * @return 活跃 emitter。
     */
    private SseEmitter resolveActiveSinkEmitter(String sessionId, SseEmitter requestEmitter) {
        SseEmitter resub = resubscribeEmitters.get(sessionId);
        RunHandle h = runningHandles.get(sessionId);
        return resub != null ? resub : (h != null && !h.stopFlag().get() ? h.emitter() : requestEmitter);
    }

    /**
     * 命中 OC_ENTRY_ANCHORS 时并列推送优化中心入口气泡（optimization_center 不在集内故无递归）。
     *
     * @param active 活跃 emitter。
     * @param anchor 动线锚点。
     * @param agentId 智能体ID。
     */
    private void sendOptimizationCenterEntry(SseEmitter active, String anchor, String agentId) {
        if (!OC_ENTRY_ANCHORS.contains(anchor)) {
            return;
        }
        String oc = com.openjiuwen.mvp.runtime.quality.QuickActionBuilder.toJson("optimization_center",
            com.openjiuwen.mvp.runtime.quality.QuickActionBuilder.optimizationCenterActions(), agentId);
        if (oc != null) {
            sendSseEvent(active, "quick_actions", oc);
        }
    }

    /**
     * 构造 DeepAgent runner（LLM 代理、章节读写器、知识库、skills 目录）。
     *
     * @param ctx 写轮上下文。
     * @param chapterIo 章节读写器持有者。
     * @param chapterContentSink 章节正文 sink。
     * @return runner 实例。
     */
    private LeadDeepAgentRunner createDeepAgentRunner(DeepAgentWriteContext ctx, ChapterIo chapterIo,
            com.openjiuwen.mvp.runtime.tool.ChapterContentSink chapterContentSink) {
        return new LeadDeepAgentRunner(ctx.def(),
                new ProxyLlmClient(ctx.entry().getAgentId()).withSessionId(ctx.sessionId()), ctx.kbClient(),
                ctx.skillsDir(), chapterIo.loader(), chapterIo.saver(), chapterContentSink, ctx.kbNames(),
                ctx.sessionId());
    }

    /**
     * 挂载 runner 的全部回调（思考流 / 唤醒 / ETA / 报告名 / 大纲闸门 / 自由写作大纲）。
     *
     * @param runner DeepAgent runner。
     * @param ctx 写轮上下文。
     * @param requestEmitter 请求侧 emitter。
     * @param quickActionSink 动线按钮 sink。
     */
    private void attachRunnerCallbacks(LeadDeepAgentRunner runner, DeepAgentWriteContext ctx,
            SseEmitter requestEmitter, com.openjiuwen.mvp.runtime.quality.QuickActionSink quickActionSink) {
        runner.setThinkingSink(buildThinkingSink(ctx, requestEmitter));
        runner.setWakeHandler(buildWakeHandler(ctx, quickActionSink));
        // §10.5 ETA：注入章耗时记录器（EtaService 实现，章完成时落 chapter_duration 表供中位数聚合）
        runner.setDurationRecorder(etaService);
        runner.setReportSubjectSink(buildReportSubjectSink(ctx, requestEmitter));
        runner.setOutlineGateHook(buildOutlineGateHook(ctx));
        runner.setFreeOutlineHook(buildFreeOutlineHook(ctx, requestEmitter));
    }

    /**
     * 写手思考直推 SSE（编排器 DAG 写章无在途 DeepAgent 会话，不能走父流桥，故注入直推 sink）。
     *
     * @param ctx 写轮上下文。
     * @param requestEmitter 请求侧 emitter。
     * @return 思考流 sink。
     */
    private java.util.function.Consumer<String> buildThinkingSink(DeepAgentWriteContext ctx,
            SseEmitter requestEmitter) {
        return text -> {
            try {
                if (text == null || text.isEmpty()) {
                    return;
                }
                SseEmitter active = resolveActiveSinkEmitter(ctx.sessionId(), requestEmitter);
                safeSendToken(active, "thinking", text, null);
                // 思考原文落库（2026-10-13）：只累积到内存缓冲，真正写库由本会话的章进度轮询线程
                // flushThinking 承担（单写者，避免与章节 upsert 并发互相覆盖）。
                appendThinking(ctx.sessionId(), text);
            } catch (IllegalStateException | IllegalArgumentException ignored) {
                // 边界兜底：SSE emitter.send，客户端断连兜底
            }
        };
    }

    /**
     * 编排器链唤醒处理器（P3-4）：事件落库/进度可见，并分派主动播报轮。
     *
     * @param ctx 写轮上下文。
     * @param quickActionSink 动线按钮 sink。
     * @return 唤醒事件消费者。
     */
    private java.util.function.Consumer<com.openjiuwen.mvp.runtime.orchestration.WakeEvent> buildWakeHandler(
            DeepAgentWriteContext ctx, com.openjiuwen.mvp.runtime.quality.QuickActionSink quickActionSink) {
        return wakeEvent -> {
            try (com.openjiuwen.mvp.runtime.ProgressLogger.SessionScope ignored =
                    com.openjiuwen.mvp.runtime.ProgressLogger.scoped(wakeEvent.sessionId())) {
                deliverWakeEvent(wakeEvent, ctx, quickActionSink);
            } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
                // 边界兜底：唤醒处理器混合多类操作（SSE/落库）
                log.warn("Wake handler failed: session={} type={} err={}",
                    wakeEvent.sessionId(), wakeEvent.type(), e.getMessage());
            }
            // 主动播报轮（DB 兜底已落，播报失败不影响记录；异步分派不阻塞发射线程）。
            // REWRITE_DONE 例外：verbatim 文案+气泡已在 case 内交付，LLM 转述轮只会漂移原话（跳过）。
            if (wakeEvent.type()
                    != com.openjiuwen.mvp.runtime.orchestration.WakeEvent.Type.REWRITE_DONE) {
                dispatchNarration(wakeEvent, ctx.entry().getDisplayName());
            }
        };
    }

    /**
     * 按事件类型分发唤醒处理（落 conversation.messages + ProgressLogger 进度）。
     *
     * @param wakeEvent 唤醒事件。
     * @param ctx 写轮上下文。
     * @param quickActionSink 动线按钮 sink。
     */
    private void deliverWakeEvent(com.openjiuwen.mvp.runtime.orchestration.WakeEvent wakeEvent,
            DeepAgentWriteContext ctx, com.openjiuwen.mvp.runtime.quality.QuickActionSink quickActionSink) {
        switch (wakeEvent.type()) {
            case REPORT_COMPLETED -> deliverReportCompleted(wakeEvent, ctx, quickActionSink);
            case NEEDS_REVIEW -> deliverChatNotice(wakeEvent, ctx, "写作需要决策：",
                "Orchestrator needs review");
            case MATERIAL_EXHAUSTED -> deliverChatNotice(wakeEvent, ctx, "关键节缺料：",
                "Orchestrator material exhausted");
            case USER_INPUT_REQUIRED -> deliverChatNotice(wakeEvent, ctx, "需用户输入：",
                "Orchestrator user input required");
            case REWRITE_DONE -> deliverRewriteDone(wakeEvent, ctx, quickActionSink);
            default -> com.openjiuwen.mvp.runtime.ProgressLogger.detail(
                "编排器事件 " + wakeEvent.type() + "：" + wakeEvent.message());
        }
    }

    /**
     * 报告完成事件交付（幂等 upsert + 质检/评分动线按钮）。
     *
     * @param wakeEvent 唤醒事件。
     * @param ctx 写轮上下文。
     * @param quickActionSink 动线按钮 sink。
     */
    private void deliverReportCompleted(com.openjiuwen.mvp.runtime.orchestration.WakeEvent wakeEvent,
            DeepAgentWriteContext ctx, com.openjiuwen.mvp.runtime.quality.QuickActionSink quickActionSink) {
        // upsert（按 phase 幂等）：外层 streamInternalPregel 收尾也会落一条 result，append 两次会重复卡片
        conversationService.upsertMessage(wakeEvent.sessionId(), "assistant",
            "报告已生成完成", ctx.entry().getDisplayName(), "result");
        // 动线入口（anchor=report_done）：完成气泡挂「质检一下」；按钮门与 check_report_quality
        // 工具注册门同源（qualityGateEnabled：显式 quality_gate:false 才关），按钮不悬空。
        // 「评一下分」随 rating 能力勾选（true-才开，同 check_report_rating 注册门与 prompt 教学门）。
        if (com.openjiuwen.mvp.runtime.LeadDeepAgentRunner.qualityGateEnabled(ctx.def())) {
            boolean isRatingOn = ctx.def().getCapabilities() != null
                && Boolean.TRUE.equals(ctx.def().getCapabilities().getRating());
            quickActionSink.accept(wakeEvent.sessionId(), "report_done",
                com.openjiuwen.mvp.runtime.quality.QuickActionBuilder.reportDoneActions(isRatingOn));
        }
        com.openjiuwen.mvp.runtime.ProgressLogger.detail("报告生成完成（编排器）");
        log.info("Orchestrator report completed: session={}", wakeEvent.sessionId());
    }

    /**
     * 需用户可见的普通事件交付（落 chat + 进度文案 + 告警日志）。
     *
     * @param wakeEvent 唤醒事件。
     * @param ctx 写轮上下文。
     * @param detailPrefix 进度文案前缀。
     * @param logTag 日志标签（与原文案一致）。
     */
    private void deliverChatNotice(com.openjiuwen.mvp.runtime.orchestration.WakeEvent wakeEvent,
            DeepAgentWriteContext ctx, String detailPrefix, String logTag) {
        conversationService.appendMessage(wakeEvent.sessionId(), "assistant",
            wakeEvent.message(), ctx.entry().getDisplayName(), "chat");
        com.openjiuwen.mvp.runtime.ProgressLogger.detail(detailPrefix + wakeEvent.message());
        log.warn("{}: session={} node={}", logTag, wakeEvent.sessionId(), wakeEvent.nodeId());
    }

    /**
     * 定向重写批完成交付（verbatim 文案 + 复评气泡，不走 LLM 转述）。
     *
     * @param wakeEvent 唤醒事件。
     * @param ctx 写轮上下文。
     * @param quickActionSink 动线按钮 sink。
     */
    private void deliverRewriteDone(com.openjiuwen.mvp.runtime.orchestration.WakeEvent wakeEvent,
            DeepAgentWriteContext ctx, com.openjiuwen.mvp.runtime.quality.QuickActionSink quickActionSink) {
        conversationService.appendMessage(wakeEvent.sessionId(), "assistant",
            wakeEvent.message(), ctx.entry().getDisplayName(), "chat");
        quickActionSink.accept(wakeEvent.sessionId(), "rewrite_done",
            com.openjiuwen.mvp.runtime.quality.QuickActionBuilder.rewriteDoneActions());
        com.openjiuwen.mvp.runtime.ProgressLogger.detail("定向重写批完成，已提示用户复评");
        log.info("Rewrite-done broadcast delivered: session={}", wakeEvent.sessionId());
    }

    /**
     * 报告名 sink（saveIfAbsent / save 两种语义分开，接错=静默改错标题）。
     *
     * @param ctx 写轮上下文。
     * @param requestEmitter 请求侧 emitter。
     * @return 报告名 sink。
     */
    private com.openjiuwen.mvp.runtime.tool.ReportSubjectSink buildReportSubjectSink(DeepAgentWriteContext ctx,
            SseEmitter requestEmitter) {
        final String fallbackSessionId = ctx.sessionId();
        return new com.openjiuwen.mvp.runtime.tool.ReportSubjectSink() {
            @Override
            public void saveIfAbsent(String subjectSessionId, String subject) {
                conversationService.setReportSubjectIfAbsent(subjectSessionId, subject);
                // 报告名定/改名即时生效（2026-10-13）：落库后补发 report_subject 命名事件，前端只改本地
                // thread.report_subject → 既有 effect 重取 report-outline → 中栏标题立刻刷新。
                emitReportSubject(subjectSessionId != null ? subjectSessionId : fallbackSessionId,
                    conversationService.reportSubject(subjectSessionId).orElse(null), requestEmitter);
            }

            @Override
            public void save(String subjectSessionId, String subject) {
                conversationService.setReportSubject(subjectSessionId, subject);
                emitReportSubject(subjectSessionId != null ? subjectSessionId : fallbackSessionId,
                    conversationService.reportSubject(subjectSessionId).orElse(null), requestEmitter);
            }
        };
    }

    /**
     * P-1 大纲闸门钩子：闸门开启且未冻结 → 生成 L2 草案落库 + 挂起编排器，等用户确认。
     *
     * @param ctx 写轮上下文。
     * @return 大纲闸门钩子。
     */
    private com.openjiuwen.mvp.runtime.tool.orchestration.OutlineGateHook buildOutlineGateHook(
            DeepAgentWriteContext ctx) {
        return (gatedSessionId, gatedAgentId, gatedDef) -> {
            if (outlineService.isFrozen(gatedSessionId)) {
                return false;  // 已冻结（断点续写）→ 放行直接调度
            }
            try {
                outlineService.generateDraft(gatedSessionId, gatedAgentId, gatedDef);
                conversationService.appendMessage(gatedSessionId, "assistant",
                    "大纲草案已生成（" + (gatedDef.getTemplate() != null
                        && gatedDef.getTemplate().getSections() != null
                        ? gatedDef.getTemplate().getSections().size() + " 章" : "")
                    + "），请审阅并确认后再开始写作。可在面板编辑章节（删节/改标题/排序），"
                    + "确认后点击\"确认大纲\"或回复\"大纲确认开始吧\"。",
                    ctx.entry().getDisplayName(), "chat");
                com.openjiuwen.mvp.runtime.ProgressLogger.detail("P-1 大纲草案已生成，等待确认: " + gatedSessionId);
                log.info("P-1 outline gate: draft generated session={} agent={}", gatedSessionId, gatedAgentId);
                return true;  // 闸门已挂起——编排器暂不 start，等用户确认
            } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
                // 边界兜底：大纲门禁钩子混合多类操作
                log.warn("P-1 gate draft generation failed session={} (allow direct write): {}",
                    gatedSessionId, e.getMessage());
                return false;  // 草案生成失败→保守放行（不阻塞写作，闸门是增强）
            }
        };
    }

    /**
     * 自由写作大纲钩子（v5 §3.1 S2 / §3.2 L2）：OutlineService 支撑的实现，就地构造不新增 Spring bean。
     *
     * @param ctx 写轮上下文。
     * @param requestEmitter 请求侧 emitter。
     * @return 自由写作大纲钩子。
     */
    private com.openjiuwen.mvp.runtime.tool.freewriting.FreeOutlineHook buildFreeOutlineHook(
            DeepAgentWriteContext ctx, SseEmitter requestEmitter) {
        final String fallbackSessionId = ctx.sessionId();
        // 模板读取器（2026-10-12「模板文件上传」）：读会话上传文件 → MinIO 下载 → DocParser 解析 → 截断。
        final com.openjiuwen.lead.admin.outline.OutlineTemplateReader templateReader =
            new com.openjiuwen.lead.admin.outline.OutlineTemplateReader(minio, uploadsBucket);
        return new com.openjiuwen.mvp.runtime.tool.freewriting.FreeOutlineHook() {
            @Override
            public java.util.List<com.openjiuwen.mvp.runtime.structure.OutlineNode> loadDraft(String sid) {
                return outlineService.loadDraftNodes(sid);
            }

            @Override
            public TemplateProbe templateText(String sid, String name) {
                // 无状态：每次现读现解析（用户随时可能上传新文件）。解析失败/无文件/多份待选择
                // 都走 TemplateProbe 显式状态；name = 用户在对话里指定用哪一份（多份时）。
                return templateReader.read(sessionManager.listDocRefs(sid), name);
            }

            @Override
            public Frozen loadFrozen(String sid) {
                return loadFrozenOutline(sid);
            }

            @Override
            public void saveDraft(String sid, String aid,
                    java.util.List<com.openjiuwen.mvp.runtime.structure.OutlineNode> nodes, String overviewJson) {
                outlineService.generateDraft(sid, aid, nodes, overviewJson);
            }

            @Override
            public Confirmed confirm(String sid, String aid) {
                return confirmFreeOutline(sid, aid, fallbackSessionId, requestEmitter);
            }

            @Override
            public void updateFrozen(String sid,
                    java.util.List<com.openjiuwen.mvp.runtime.structure.OutlineNode> nodes, String updatedBy) {
                // 冻结后就地改骨架（revise_outline）：status 保持 frozen，不产生中间 draft 态。
                // 安全判据（不含章号平移）在 ReviseOutlineTool 里、本方法之前已完成。
                outlineService.updateFrozen(sid, nodes, updatedBy);
            }
        };
    }

    /**
     * 读取冻结骨架 + 课题（revise_outline 的「上一版」与重生成骨架的 topic 来源）。
     *
     * @param sid 会话ID。
     * @return 冻结骨架与课题（未冻结时为空表 + null）。
     */
    private com.openjiuwen.mvp.runtime.tool.freewriting.FreeOutlineHook.Frozen loadFrozenOutline(String sid) {
        java.util.List<com.openjiuwen.mvp.runtime.structure.OutlineNode> chapters =
            outlineService.getFrozen(sid)
                .map(com.openjiuwen.mvp.runtime.structure.FrozenStructure::getChapters)
                .orElse(java.util.List.of());
        return new com.openjiuwen.mvp.runtime.tool.freewriting.FreeOutlineHook
            .Frozen(chapters, outlineService.researchOverviewSubject(sid).orElse(null));
    }

    /**
     * 确认大纲：冻结 L3 + 首次落报告名 + 补发 report_subject 让中栏标题立刻跟上。
     *
     * @param sid 会话ID。
     * @param aid 智能体ID。
     * @param fallbackSessionId 捕获的会话ID（传入值为 null 时兜底）。
     * @param requestEmitter 请求侧 emitter。
     * @return 确认结果（冻结章节 + 课题）。
     */
    private com.openjiuwen.mvp.runtime.tool.freewriting.FreeOutlineHook.Confirmed confirmFreeOutline(String sid,
            String aid, String fallbackSessionId, SseEmitter requestEmitter) {
        java.util.List<com.openjiuwen.mvp.runtime.structure.OutlineNode> chapters =
            outlineService.confirmOutline(sid, aid);
        String subject = outlineService.researchOverviewSubject(sid).orElse(null);
        // 自由写作的「报告名确定」时点 = 大纲确认（2026-10-10，与专业写作 start_report 受理对称）：
        // 确认时把课题名落 report_subject，**首次才写**（saveIfAbsent）——此后覆盖 L2 课题也不变。
        conversationService.setReportSubjectIfAbsent(sid, subject);
        emitReportSubject(sid != null ? sid : fallbackSessionId,
            conversationService.reportSubject(sid).orElse(null), requestEmitter);
        return new com.openjiuwen.mvp.runtime.tool.freewriting.FreeOutlineHook.Confirmed(chapters, subject);
    }

    /**
     * 注册 per-session 句柄（心跳 ping 失败时取它 abort runner），并补处置构造期间的断连。
     *
     * @param runner DeepAgent runner。
     * @param ctx 写轮上下文。
     */
    private void registerRunHandle(LeadDeepAgentRunner runner, DeepAgentWriteContext ctx) {
        runningHandles.put(ctx.sessionId(), new RunHandle(runner, ctx.stopFlag(), ctx.emitter()));
        if (ctx.stopFlag().get()) {
            runner.abort(); // 客户端在 runner 构造期间已断连（心跳已置 stopFlag 但当时无句柄），补 abort
        }
    }

    /**
     * SliceF 一键修正确定性兜底路由（纯序号形态不经 LLM 轮）。
     *
     * @param runner DeepAgent runner。
     * @param ctx 写轮上下文。
     * @return 已确定性处理时的结果（含 isFullyHandled 标记）；否则空。
     */
    private java.util.Optional<DeepAgentResult> tryDeterministicOptimize(LeadDeepAgentRunner runner,
            DeepAgentWriteContext ctx) {
        // 「一键修正 第n项(、第m项)*」纯序号形态直接执行 quality_optimize 阶段2（与 LLM 调工具同一条
        // 执行体 optimizeReport，非旁路复刻）；带值形态与 db_pull 仍走 LLM 路由（票号提取依赖 LLM）。
        // 写锁由调用方 runningDeepAgentSessions 持有；位置在 ProgressLogger.init 之前：优化轮不得清写作期章状态。
        boolean isEligible = !com.openjiuwen.mvp.runtime.SkillGenerationMode.isDbPullDef(ctx.def(), ctx.skillsDir())
                && com.openjiuwen.mvp.runtime.LeadDeepAgentRunner.isDeterministicOptimizeMessage(ctx.userMessage())
                // #44（2026-10-16）：批内含「需模型自决」项时不接管，让路给 LLM 路由（最坏退化为裁决回执）。
                && !runner.batchNeedsModelDetermination(ctx.sessionId(), ctx.userMessage());
        if (!isEligible) {
            return java.util.Optional.empty();
        }
        String receipt;
        try {
            receipt = runner.executeDeterministicOptimize(ctx.sessionId(), ctx.userMessage());
        } catch (IllegalStateException | IllegalArgumentException e) {
            // 边界兜底：子 Agent 确定性优化调用，失败模式未知
            log.warn("One-click fix fallback routing execution exception session={}: {}",
                ctx.sessionId(), e.getMessage());
            receipt = "⚠ 一键修正执行失败: " + e.getMessage() + "。可重试，或直接发消息让助手处理。";
        }
        if (receipt == null || receipt.isBlank()) {
            receipt = "⚠ 一键修正未产出回执，请「质检一下」确认最新结果。";
        }
        // 回执走 dialogue 气泡（与 narration 轮同渲染通道）+ 落库（刷新可见）
        forwardDeepAgentChunk(ctx.emitter(), java.util.Collections.singletonMap("content", receipt),
            new java.util.concurrent.atomic.AtomicBoolean(false), "dialogue", ctx.sessionId());
        if (conversationService.exists(ctx.sessionId())) {
            conversationService.appendMessage(ctx.sessionId(), "assistant", receipt,
                    ctx.entry().getDisplayName(), "dialogue");
            safeSendToken(ctx.emitter(), "dialogue", "", "done");
        }
        log.info("DeepAgent fallback routing: one-click fix deterministic execution completed session={} "
                + "receiptLen={}", ctx.sessionId(), receipt.length());
        return java.util.Optional.of(new DeepAgentResult(null, false, runner, true));
    }

    /**
     * 初始化写作进度（章节数 + 首条中性进度，消除首 token 前干等）。
     *
     * @param ctx 写轮上下文。
     */
    private void initDeepAgentProgress(DeepAgentWriteContext ctx) {
        // DeepAgent 路径不走 ReportRunner.run（它才调 ProgressLogger.init），这里手动 init 清空旧状态 +
        // 初始化章节数，让 startChapterProgressPolling 轮询正常工作（executeDraftSection 每章写完
        // 调 chapterContentReady 实时写入，轮询实时推 chapter_chN SSE 到前端）。
        AgentDefinition def = ctx.def();
        int sectionCount = def.getTemplate() != null && def.getTemplate().getSections() != null
            ? def.getTemplate().getSections().size() : 0;
        com.openjiuwen.mvp.runtime.ProgressLogger.init(ctx.sessionId(), sectionCount);
        // DeepAgent 的 LLM 自己理解用户意图+主题（它有完整对话历史，知道"全文重写"指什么），
        // lead 侧不做主题提取/关键词判断（硬逻辑猜不出 LLM 能理解的自然语言）。
        // user message 原样传给 DeepAgent，上下文由 agent-core 按 conversation_id 缓存提供。
        // 不发固定前缀提示语（如"协调写作中…"），让 DeepAgent 自己的 narration 自然流出，像对话。
        //
        // 首章前进度推送：DeepAgent 首章前有多轮 LLM 推理（todo_create + 规划播报），首 token 前用户干等。
        // 推一条中性进度让用户知道在动（stream 启动后 DeepAgent narration 自然流出会接上/覆盖）。
        // 仅在 stream 启动前推一次，不干扰后续 narration 自然流出（与上面"不发固定前缀"原则不冲突——
        // 那是指不每轮发，这里只在启动前发一条消除干等）。
        // 文案须意图无关：DeepAgent 入口处理所有消息（含闲聊/提问），报告写作专属措辞（如"分析工单、规划章节"）
        // 在非写作场景会误导用户，故用中性的"正在思考…"。
        safeSendToken(ctx.emitter(), "progress", "正在思考…\n", null);
    }

    /**
     * 消费 DeepAgent chunk 流（watchdog 守护 + 叙述转 SSE token），返回消费结果。
     *
     * @param runner DeepAgent runner。
     * @param ctx 写轮上下文。
     * @return 消费结果（超时标记 + 计数 + 叙述缓冲）。
     */
    private DeepAgentConsumeState consumeDeepAgentStream(LeadDeepAgentRunner runner, DeepAgentWriteContext ctx) {
        AtomicBoolean watchdogFired = new AtomicBoolean(false);
        AtomicBoolean emitterDead = new AtomicBoolean(false);
        long[] lastEventMs = {System.currentTimeMillis()};
        // ── chunk 心跳 watchdog ──
        // DeepAgent 调 LLM 流式响应卡死时（上游模型 SSE 心跳重置 readTimeout 致永不超时），
        // iter.hasNext() 阻塞在 LinkedBlockingQueue.take()，请求线程永久挂起。
        // watchdog 每 5s 检查：超过阈值无新 chunk → stopFlag + abort + interrupt 消费线程打断 take()。
        // 不能真正中断 agent-core 内部 socket 读（react-agent-stream/OkHttp 线程会泄漏），但保证
        // 释放请求线程 + 给前端错误 + 锁释放。根治需 agent-core 改 OpenAiCompatibleModelClient。
        WatchdogSpec spec = new WatchdogSpec(runner, ctx, Thread.currentThread(), lastEventMs, watchdogFired);
        // watchdog 停止标志（G.CON.10：收尾不再 interrupt）：置位后线程循环头/醒后复查即自然退出
        AtomicBoolean watchdogStop = new AtomicBoolean(false);
        startChunkWatchdog(spec, watchdogStop);
        Iterator<Object> iter = runner.stream(ctx.sessionId(), ctx.userMessage());
        int chunkCount = 0;
        StringBuilder narrationBuf = new StringBuilder();  // 收集 DeepAgent phase 间 narration，stream end 后落库
        // 2026-10-15 修：叙述轮次边界分段。llm_output 是**逐 token** 流（见 :1113 同口径注释），
        // 模型在每次工具调用**前后**各说一段，两段之间流里只夹着 tool_call/tool_result 等非文本
        // chunk——此前 narrationBuf 直接 append，段间零分隔，于是「…我先检索定位所有相关位置。
        // 好的，我已定位到…现在开始逐处定点精修。第一处…」粘成一整坨（用户实录：质检优化时
        // 过程内容「堆成一大堆，无换行无分段，混在一起」）。这里记住「刚跨过一次工具边界」，
        // 下一段叙述开头补一个段落分隔——流式与落库同一份文本，刷新前后一致。
        boolean[] crossedToolBoundary = {false};
        boolean isTimedOut = false;
        try {
            while (iter != null && iter.hasNext() && !ctx.stopFlag().get() && !emitterDead.get()) {
                Object chunk = iter.next();
                lastEventMs[0] = System.currentTimeMillis();  // 任何 chunk 类型都算活（不只 llm_output）
                chunkCount++;
                forwardNarrationChunk(chunk, ctx, emitterDead, narrationBuf, crossedToolBoundary);
            }
            if (emitterDead.get()) {
                // Bug 修复：emitter 死亡标记。前端断连后 emitter.send 抛异常（ResponseBodyEmitter completed），
                // safeSendToken 静默吞掉。无此标记 consumer loop 会在死连接上空跑（直到 stream end），既浪费又
                // 让前端永远收不到 done。forwardDeepAgentChunk send 失败时置位，consumer loop 据此 break+abort。
                log.warn("DeepAgent stream: client connection closed (emitter completed), terminate consumption "
                        + "early session={} (consumed {} chunks)", ctx.sessionId(), chunkCount);
                abortRunnerQuietly(runner);
            }
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException ex) {
            // 边界兜底：子 Agent 流消费循环，中途异常兜底
            if (!watchdogFired.get()) {
                throw ex;  // 非 watchdog 异常原样传播（外层 catch 照旧 sendError）
            }
            handleWatchdogTimeout(ctx);
            isTimedOut = true;
        } finally {
            watchdogStop.set(true);  // 结束时停 watchdog（停止标志；醒后复查即退 ≤5s，复查保证不再误判触发）
            if (watchdogFired.get()) {
                Thread.interrupted(); // 兜底清中断标志
            }
        }
        log.info("DeepAgent stream end: {} chunks, session={}", chunkCount, ctx.sessionId());
        return new DeepAgentConsumeState(isTimedOut, chunkCount, narrationBuf);
    }

    /**
     * 启动 chunk 心跳 watchdog（每 5s 检查一次静默时长；G.CON.12：显式单线程 ThreadPoolExecutor，
     * 空闲 worker 超时自回收，无需调用方 shutdown）。
     *
     * @param spec watchdog 上下文。
     * @param watchdogStop watchdog 停止标志（收尾时调用方置位，任务循环头/醒后复查即自然退出，不再 interrupt）。
     */
    private void startChunkWatchdog(WatchdogSpec spec, AtomicBoolean watchdogStop) {
        final long watchdogSilenceMs = resolveWatchdogSilenceMs();
        ThreadPoolExecutor exec = new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), r -> {
                    Thread t = new Thread(r, "deep-agent-watchdog-" + spec.ctx().sessionId());
                    t.setDaemon(true);
                    t.setUncaughtExceptionHandler((thread, throwable) ->
                            log.error("Chunk watchdog thread {} terminated", thread.getName(), throwable));
                    return t;
                });
        exec.allowCoreThreadTimeOut(true);
        exec.execute(() -> runChunkWatchdogLoop(spec, watchdogStop, watchdogSilenceMs));
    }

    /**
     * watchdog 轮询体：每 5s 检查一次静默时长，超阈值触发中止；置停后循环头+醒后复查自然退出（不再 interrupt）。
     *
     * @param spec watchdog 上下文。
     * @param watchdogStop watchdog 停止标志。
     * @param watchdogSilenceMs 静默阈值（毫秒）。
     */
    private void runChunkWatchdogLoop(WatchdogSpec spec, AtomicBoolean watchdogStop, long watchdogSilenceMs) {
        while (!watchdogStop.get() && !spec.ctx().stopFlag().get()) {
            try {
                Thread.sleep(5000);
            } catch (InterruptedException e) {
                return;
            }
            if (watchdogStop.get()) {
                return;  // 醒后复查：置停后不再判定（防收尾窗口再 fire 一次误 abort/误 interrupt 已返回的消费线程）
            }
            fireWatchdogIfHanging(spec, watchdogSilenceMs);
        }
    }

    /**
     * 静默超阈值时触发一次中止（stopFlag + abort + 打断消费线程）。
     *
     * @param spec watchdog 上下文。
     * @param watchdogSilenceMs 静默阈值（毫秒）。
     */
    private void fireWatchdogIfHanging(WatchdogSpec spec, long watchdogSilenceMs) {
        long idle = System.currentTimeMillis() - spec.lastEventMs()[0];
        if (idle <= watchdogSilenceMs || !spec.watchdogFired().compareAndSet(false, true)) {
            return;
        }
        log.error("DeepAgent hang timeout: no output for {}ms, force interrupt session={} (agent-core "
                + "internal thread will leak, daemon does not block JVM)",
            idle, spec.ctx().sessionId());
        spec.ctx().stopFlag().set(true);
        abortRunnerQuietly(spec.runner());
        spec.consumerThread().interrupt();  // ★ 打断 iter.hasNext() 的 take()
    }

    /**
     * 静默中止 runner（agent-core 中止调用，异常忽略）。
     *
     * @param runner DeepAgent runner。
     */
    private void abortRunnerQuietly(LeadDeepAgentRunner runner) {
        try {
            runner.abort();
        } catch (IllegalStateException | IllegalArgumentException ignored) {
            // 边界兜底：子 Agent 中止调用 runner.abort()
        }
    }

    /**
     * 单个 chunk 的叙述转 SSE token 并累积落库缓冲（跨工具边界补段落分隔）。
     *
     * @param chunk 流 chunk。
     * @param ctx 写轮上下文。
     * @param emitterDead emitter 死亡标记（send 失败时置位）。
     * @param narrationBuf 叙述缓冲。
     * @param crossedToolBoundary 是否刚跨过工具边界（单元素数组，跨调用共享）。
     */
    private void forwardNarrationChunk(Object chunk, DeepAgentWriteContext ctx, AtomicBoolean emitterDead,
            StringBuilder narrationBuf, boolean[] crossedToolBoundary) {
        // DeepAgent narration chunk（OutputSchema）转 SSE token，phase 间人话透传。
        // phase=dialogue（独立对话气泡）：DeepAgent 的人话回复（规划播报/重写确认/进度回答）
        // 统一走对话气泡渲染（灰底一问一答），与轮询线程的 progress 步骤文本（检索数据…/写作中…）
        // 分开——后者是机器步骤信号走 ProgressBubble，前者是 DeepAgent 对用户说的话。
        String narration = forwardDeepAgentChunk(ctx.emitter(), chunk, emitterDead, "dialogue", ctx.sessionId())
                .orElse(null);
        if (narration == null || narration.isEmpty()) {
            if (isNarrationTurnBoundaryChunk(chunk)) {
                crossedToolBoundary[0] = true;
            }
            return;
        }
        if (crossedToolBoundary[0] && narrationBuf.length() > 0) {
            // 段间补分隔：流式 token 与落库缓冲同一份，刷新前后一致（Markdown 空行=分段）
            safeSendToken(ctx.emitter(), "dialogue", NARRATION_TURN_SEP, null);
            narrationBuf.append(NARRATION_TURN_SEP);
        }
        crossedToolBoundary[0] = false;
        narrationBuf.append(narration);
    }

    /**
     * watchdog 超时收尾：清中断标志、通知前端超时并收流。
     *
     * @param ctx 写轮上下文。
     */
    private void handleWatchdogTimeout(DeepAgentWriteContext ctx) {
        // watchdog 触发的中断：AsyncStreamQueue.receive 捕获 InterruptedException 后 re-interrupt，
        // 必须清消费线程中断标志，防污染 Servlet 异步线程池（回池后同线程下个请求 hasNext 立即抛超时）。
        Thread.interrupted();
        log.warn("DeepAgent writing timeout aborted session={}: no model output for a long time, frontend "
                + "notified", ctx.sessionId());
        safeSendToken(ctx.emitter(), "result", "写作超时（长时间无模型输出），已自动中止，请重试", "done");
        safeSend(ctx.emitter(), "error", "{\"sessionId\":\"" + ctx.sessionId() + "\",\"endpoint\":\""
                + ctx.entry().getEndpoint() + "\",\"message\":\"写作超时\"}");
        ctx.emitter().complete();
    }

    /**
     * 流消费收尾：思考落库 + 叙述落库 + 报告解析。
     *
     * @param runner DeepAgent runner。
     * @param ctx 写轮上下文。
     * @param state 消费结果。
     * @return 写作结果。
     */
    private DeepAgentResult finishDeepAgentTurn(LeadDeepAgentRunner runner, DeepAgentWriteContext ctx,
            DeepAgentConsumeState state) {
        // 思考流收尾（2026-10-13）：补落最后一段。不摘缓冲——轮次边界是用户消息落库
        // （详见 flushThinking/clearThinking），一次流结束不等于一轮结束。
        flushThinking(ctx.sessionId());
        // DeepAgent 产出了对话回答（非报告指令：闲聊/进度询问/内容提问）。这类场景不调 assemble，
        // report 必空，但 DeepAgent 已通过 narration 实时回答并推前端——是成功完成而非写作失败。
        boolean hasDialogueReply = state.narrationBuf().length() > 0;
        // DeepAgent 的 phase 间 narration 落库（作为 assistant 消息，刷新后能看到规划/进度播报）。
        // 章节正文实时性：executeDraftSection 每章写完调 ProgressLogger.chapterContentReady(中文章名, 正文)，
        // startChapterProgressPolling 轮询实时推 chapter_chN SSE 到前端左栏。无需 stream end 后补记。
        if (hasDialogueReply && conversationService.exists(ctx.sessionId())) {
            // phase=dialogue：刷新后渲染为独立对话气泡（灰底一问一答），与流式期间 phase 一致
            conversationService.appendMessage(ctx.sessionId(), "assistant", state.narrationBuf().toString(),
                    ctx.entry().getDisplayName(), "dialogue");
            // 发 dialogue done 闭环气泡（前端标停 streaming=false，下条回复新建独立气泡）。
            // 不发则初始回复气泡 streaming 一直 true，后续回复追加进来（灰度实证"发起写作"回复不结束）。
            safeSendToken(ctx.emitter(), "dialogue", "", "done");
        }
        FinalReportOutcome outcome = resolveFinalReport(runner, ctx, hasDialogueReply);
        return new DeepAgentResult(outcome.report(), outcome.hasDialogueReply(), runner);
    }

    /**
     * 取最终报告；空报告但有叙述时用 chapterContents 兜底拼装（重写单章未调 assemble 的 Bug 修复）。
     *
     * @param runner DeepAgent runner。
     * @param ctx 写轮上下文。
     * @param hasDialogueReply 是否已按对话回答落库。
     * @return 报告解析结果。
     */
    private FinalReportOutcome resolveFinalReport(LeadDeepAgentRunner runner, DeepAgentWriteContext ctx,
            boolean hasDialogueReply) {
        String finalReport = runner.getFinalReport(ctx.sessionId());
        logReportDiagnostics(runner, ctx, finalReport, hasDialogueReply);
        // Bug 修复：DeepAgent 重写单章后可能输出总结人话（"再次重写完成"）而没调 assemble()，
        // DialogueStopRail 把它当 answer 停了 taskLoop → getFinalReport 返回空（assemble 未执行）。
        // 但章节正文已写进 ProgressLogger.chapterContents + 落 DB。此时不该当"对话回答"丢弃——
        // 用 chapterContents 兜底拼出报告，让外层走"报告生成完成"信号，前端能收到结果。
        if ((finalReport == null || finalReport.isBlank()) && hasDialogueReply) {
            String fallbackReport = assembleReportFromChapterContents(ctx.sessionId());
            if (fallbackReport != null && !fallbackReport.isBlank()) {
                log.info("DeepAgent did not call assemble but chapter contents exist ({} chars), using "
                        + "chapterContents to fallback-assemble report session={}",
                    fallbackReport.length(), ctx.sessionId());
                // 有报告内容，不再当对话回答
                return new FinalReportOutcome(fallbackReport, false);
            }
        }
        // 对话回答场景：report 空但 DeepAgent 已回答。上层据 hasDialogueReply 走"对话成功"分支，
        // 不发"写作未完成"冲掉回答、success=true 避免触发 task 重试。
        return new FinalReportOutcome(finalReport, hasDialogueReply);
    }

    /**
     * 报告诊断日志（getFinalReport 返回 + sectionContents 章数 + chapterContents 章数）。
     *
     * @param runner DeepAgent runner。
     * @param ctx 写轮上下文。
     * @param finalReport 最终报告。
     * @param hasDialogueReply 是否按对话回答处理。
     */
    private void logReportDiagnostics(LeadDeepAgentRunner runner, DeepAgentWriteContext ctx, String finalReport,
            boolean hasDialogueReply) {
        // 诊断：定位"重写单章后 finalReport 空"根因。看 getFinalReport 返回 + sectionContents 章数 + chapterContents 章数。
        int secChNum = 0;
        try {
            for (var k : runner.getSectionContents(ctx.sessionId()).keySet()) {
                if (k != null && k.startsWith("__ch")) {
                    secChNum++;
                }
            }
        } catch (IllegalStateException | IllegalArgumentException ignored) {
            // 边界兜底：runner.getSectionContents 子 Agent 调用
        }
        int progChNum = com.openjiuwen.mvp.runtime.ProgressLogger.getChapterContents(ctx.sessionId()).size();
        log.info("[diag-runWithDeepAgent-end] session={} finalReportLen={} sectionContents(__chN)={} "
                + "progressChContents={} hasDialogueReply={}",
            ctx.sessionId(), finalReport != null ? finalReport.length() : -1, secChNum, progChNum,
            hasDialogueReply);
    }

    /**
     * 请求结束清理（正常/异常/客户端断连）：中止 runner、清孤儿任务、注销句柄、清残留 busy。
     *
     * @param runner DeepAgent runner。
     * @param ctx 写轮上下文。
     */
    private void cleanupDeepAgentRun(LeadDeepAgentRunner runner, DeepAgentWriteContext ctx) {
        // 请求结束（正常/异常/客户端断连）必须 abort runner：agent-core taskLoop 在 STREAM_EXECUTOR 后台
        // 线程异步跑（streamTaskLoop），lead 侧 iter 消费完（stream end）不代表 taskLoop 已停——abort 只在
        // task 迭代间检查，当前 write_chapter 写完才停。若不 abort，旧请求的 taskLoop 残留继续跑 write_chapter，
        // 向已 completed 的旧 emitter 刷屏 send failed（实测残留 47 分钟），且占用共享 openjiuwen-tool-call
        // 线程池干扰后续请求。stream end 时 taskLoop 本该停，abort 是兜底加速。
        abortRunnerQuietly(runner);
        // 会话孤儿任务清理（2026-09-28 缺陷③）：异常路径卡 SUBMITTED 的 taskLoop 任务若不清，
        // agent-core TaskScheduler 调度循环每 interval 扫到该会话（已从 sessions map 移除）就
        // WARN "not found, skipping" 刷屏到进程重启（demo_tenant_020 两条/100ms 半小时+实证）。
        // 只标 CANCELLED 不 stop 调度器——播报轮流结束后仍会向该 runner 提交新任务。
        try {
            runner.cleanupSessionTasks(ctx.sessionId());
        } catch (IllegalStateException | IllegalArgumentException ignored) {
            // 边界兜底：runner.cleanupSessionTasks 清理调用
        }
        runningHandles.remove(ctx.sessionId());  // 注销句柄，防 abort 旧 runner
        // 清残留 busy（watchdog 中断路径 iterator 抛异常→stream() 的 wrapper endTurn 没跑→
        // busy 悬挂会把后续事件永久排队，直到下一个用户轮自愈）。播报轮进行中则不动（narrating
        // 门控：轮次归播报轮，其 endNarration 负责清+投递）。
        com.openjiuwen.mvp.runtime.orchestration.EventWakeupChannel.endTurn(ctx.sessionId());
    }

    /**
     * 主动播报轮分派（设计锚点：通用方案 §12.6-③）。
     * 
     * <p>编排器关键事件 → 合成消息（"[编排器事件] …"）注入 DeepAgent 会话 → 在<b>当前活跃</b>
     * SSE 流上跑一轮播报（narration token 直推，用户不刷新即可见），播报文本完成后落 DB（progress）。
     * 
     * <p>并发纪律（agent-core sessionLoopCoordinators 按会话共享 + 跨实例 checkpointer 竞争，
     * 同会话并发 DeepAgent 轮会互踩对话状态）：
     * <ul>
     *   <li><b>异步分派</b>：发射线程是编排器/Pregel worker（NEEDS_REVIEW/MATERIAL_EXHAUSTED
     *       都在节点执行路径上），同步播报会拖住 BSP 屏障卡住所有并行章——故 streamExec 异步跑</li>
     *   <li><b>轮次互斥</b>：EventWakeupChannel.tryBeginNarration 占位（用户轮/另一播报轮进行中
     *       → 重试等待，不抢占）；用户轮 beginTurn 侧等播报结束（见 EventWakeupChannel）</li>
     *   <li><b>emitter 解析在执行时</b>：播报轮不绑死请求——从 runningHandles 取当前活跃句柄
     *       （hold 期=hold 句柄；用户新消息后=新请求句柄）；无句柄/stopFlag（断连）→ 跳过播报，
     *       DB 兜底已落（设计：emitter 不活跃→不播报）</li>
     *   <li><b>死流自检</b>：sink 转发失败（emitter completed/断连）→ 中止本轮播报，不空跑</li>
     * </ul>
     * 
     * <p>已知边界（接受）：用户新请求在途未注册句柄的秒级窗口内，播报会打到旧 emitter（已断）
     * → sink 拒绝中止，事件仍有 DB 记录；播报期间到达的新事件经通道排队，由 endNarration 链式投递。
     *
     * @param event 事件。
     * @param displayName 显示名称。
     */
    private void dispatchNarration(com.openjiuwen.mvp.runtime.orchestration.WakeEvent event, String displayName) {
        // 缺料感知（2026-10-13）：有缺口时按 payload 分流播报指令——
        //   gapRewrite=首次有缺口（授权自动扩搜一轮）：先如实播报进展与问题，再逐章发起扩搜；
        //   gapPresent=仍有缺口（一次性闸已消费）：如实播报并交用户决定，**不再自动扩**；
        //   两者都没有=现有文案逐字不变（零回归）。
        String narrationInstruction = buildNarrationInstruction(event.payload());
        final String syntheticMessage = "[编排器事件] " + event.type() + "：" + event.message()
            + narrationInstruction;
        final String sessionId = event.sessionId();
        streamExec.execute(() -> runNarrationLoop(sessionId, event, displayName, syntheticMessage));
    }

    /**
     * 按缺口类型生成播报指令（无缺口返回原通用文案）。
     *
     * @param narrationPayload 事件 payload。
     * @return 播报指令。
     */
    private String buildNarrationInstruction(java.util.Map<String, Object> narrationPayload) {
        boolean isGapRewrite = narrationPayload != null && Boolean.TRUE.equals(narrationPayload.get("gapRewrite"));
        if (isGapRewrite) {
            return "\n**播报前先核实**（系统给的是取材观测，不是对正文的判断）："
                + "调 get_status(detail=\"gap\") 看缺口分类，对点名的章调 read_chapter 读正文——"
                + "**以正文实际内容为准**；正文确实有实质内容而只是取材缺口，就照实说"
                + "「取材缺口（论据不足）」而不是「正文空洞」。"
                + "\n核实后：①如实播报进展与问题（按分类说清哪几章、哪些小节是取材缺口、哪些是正文空洞），"
                + "并说明你将发起一轮扩搜重写；②随后对每个缺料章调用 "
                + "report_control(action=\"expand_search\", chapter=\"N\", sections=\"X.Y,X.Z\", topics=[...])"
                + "（chapter 传阿拉伯数字；**sections 填该章的取材缺口小节号**（如 \"5.4\"），"
                + "只重写这些小节、其余小节保留旧内容；不要填 expansion.N——那是检索主题不是小节；"
                + "每章最多 3 个主题），然后结束本轮——重写在后台执行，完成后系统会再通知你。不要启动新报告。";
        }
        boolean isGapPresent = narrationPayload != null && Boolean.TRUE.equals(narrationPayload.get("gapPresent"));
        if (isGapPresent) {
            return "\n**播报前先核实**：调 get_status(detail=\"gap\") 与 read_chapter 核对正文，"
                + "按分类如实说明（取材缺口 ≠ 正文空洞）。"
                + "\n然后如实播报仍有缺口（哪几章、哪些小节、属哪一类），并让用户决定"
                + "（补充材料 / 接受「暂无公开数据支撑」标注 / 指定重写某章）。**不要再自动扩搜**。";
        }
        return "\n请向用户播报此事（需要细节可先调 get_status）；"
            + "播报完即结束本轮——不要重写章节、不要启动报告。";
    }

    /**
     * 播报轮等待 + 执行：等会话轮次空闲（超时放弃），拿到活跃句柄后跑一轮播报。
     *
     * @param sessionId 会话ID。
     * @param event 事件。
     * @param displayName 显示名称。
     * @param syntheticMessage 合成消息。
     */
    private void runNarrationLoop(String sessionId, com.openjiuwen.mvp.runtime.orchestration.WakeEvent event,
            String displayName, String syntheticMessage) {
        long giveUpAt = System.currentTimeMillis() + NARRATION_DISPATCH_WAIT_MS;
        while (System.currentTimeMillis() < giveUpAt) {
            RunHandle handle = runningHandles.get(sessionId);
            if (handle == null || handle.stopFlag().get()) {
                log.info("Narration skip (no active SSE stream/client disconnected, DB fallback persisted): "
                        + "session={} type={}",
                    sessionId, event.type());
                return;
            }
            if (!com.openjiuwen.mvp.runtime.orchestration.EventWakeupChannel.tryBeginNarration(sessionId)) {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    return;
                }
                continue;  // 用户轮/另一播报轮进行中——等（不抢占）
            }
            runNarrationTurn(sessionId, event, displayName, syntheticMessage, handle);
            return;  // 本事件播报完成（或已尽力：中止/超时/无活跃流）
        }
        log.warn("Narration give up (waiting for session turn idle timeout {}s, event already persisted to DB): "
                + "session={} type={}",
            NARRATION_DISPATCH_WAIT_MS / 1000, sessionId, event.type());
    }

    /**
     * 在活跃 SSE 流上跑一轮播报并落库（dialogue phase）。
     *
     * @param sessionId 会话ID。
     * @param event 事件。
     * @param displayName 显示名称。
     * @param syntheticMessage 合成消息。
     * @param handle 活跃句柄。
     */
    private void runNarrationTurn(String sessionId, com.openjiuwen.mvp.runtime.orchestration.WakeEvent event,
            String displayName, String syntheticMessage, RunHandle handle) {
        StringBuilder narrationText = new StringBuilder();
        final java.util.concurrent.atomic.AtomicBoolean emitterDead =
            new java.util.concurrent.atomic.AtomicBoolean(false);
        try {
            log.info("Narration turn start: session={} type={}", sessionId, event.type());
            handle.runner().invokeNarrationTurn(sessionId, syntheticMessage, chunk -> {
                // phase=dialogue：编排器事件的播报是 DeepAgent 对用户说的话，走对话气泡
                // （与用户轮 narration、指令队列 flush 回复同 phase，样式统一）
                String text = forwardDeepAgentChunk(handle.emitter(), chunk, emitterDead, "dialogue",
                        sessionId).orElse(null);
                if (text != null) {
                    narrationText.append(text);
                }
                return !emitterDead.get();
            });
        } catch (IllegalStateException | IllegalArgumentException e) {
            // 边界兜底：叙述轮 LLM 调用，失败不阻断主流程
            log.warn("Narration turn failed: session={} type={} err={}",
                sessionId, event.type(), e.getMessage());
        } finally {
            com.openjiuwen.mvp.runtime.orchestration.EventWakeupChannel.endNarration(sessionId);
        }
        // 播报文本落库（refresh 后可见；与用户轮 narration 落库口径一致=dialogue）
        if (narrationText.length() > 0) {
            try {
                conversationService.appendMessage(sessionId, "assistant",
                    narrationText.toString(), displayName, "dialogue");
            } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
                // 边界兜底：叙述消息落库，失败不阻断主流程
                log.warn("Narration persist failed: session={} err={}", sessionId, e.getMessage());
            }
        }
        log.info("Narration turn end: session={} type={} chars={}",
            sessionId, event.type(), narrationText.length());
    }

    /**
     * P3-4 编排器链流保持：DeepAgent 轮结束后，若该会话有编排器在跑，保持 SSE 到编排器终态。
     *
     * <p>退出条件：编排器终态（完成/取消）/ 客户端断连（stopFlag——心跳 ping 失败置位，报告后台继续）/
     * 90min 上限。期间章进度/正文由 progressThread（章轮询桥）与 chapterContentSink 持续推送——
     * 与旧链"流开到报告完成"的前端契约一致（零前端改动）。
     *
     * <p>每 60s 发一条 progress 进度提示（章事件间隙的保活反馈；暂停态提示可恢复/停止）。
     */

    /**
     * 会话忙碌判定（lifecycle 槽位清扫用，2026-09-17）：有活跃流句柄或编排器 DAG 处于
     *  RUNNING/PAUSED 即忙——忙会话的全局注册表槽位永不清扫（历史任务接着跑不断链，
     *  含暂停过夜待恢复的报告）。判定异常按忙处理（保守不删）。 
     *
     * @param sessionId 会话ID。
     * @return 返回布尔结果。
     */
    public boolean isSessionBusy(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        if (runningHandles.containsKey(sessionId)) {
            return true;
        }
        try {
            com.openjiuwen.mvp.runtime.orchestration.ReportOrchestrator orch =
                com.openjiuwen.mvp.runtime.orchestration.OrchestratorRegistry.get(sessionId).orElse(null);
            if (orch == null) {
                return false;
            }
            var st = orch.status().controlState();
            return st == com.openjiuwen.mvp.runtime.orchestration.OrchestratorStatus.ControlState.RUNNING
                || st == com.openjiuwen.mvp.runtime.orchestration.OrchestratorStatus.ControlState.PAUSED;
        } catch (IllegalStateException | IllegalArgumentException e) {
            // 边界兜底：会话占用探测，保守按忙处理
            return true;
        }
    }

    private void holdStreamForOrchestrator(SseEmitter emitter, String sessionId,
            java.util.concurrent.atomic.AtomicBoolean stopFlag,
            com.openjiuwen.mvp.runtime.LeadDeepAgentRunner runner) {
        com.openjiuwen.mvp.runtime.orchestration.ReportOrchestrator orchestrator =
            com.openjiuwen.mvp.runtime.orchestration.OrchestratorRegistry.get(sessionId).orElse(null);
        if (orchestrator == null) {
            return;  // 旧链/无报告——正常收流
        }
        var state = orchestrator.status().controlState();
        if (!isActiveState(state)) {
            // 报告在用户轮内即完成（如续写尾章快完）——hold 不进入，但可能已有
            // REPORT_COMPLETED 触发的在飞播报轮，等它收尾让完成播报送达（emitter 此刻仍活跃）
            drainNarration(sessionId);
            return;  // 已终态——正常收流
        }
        // hold 期重挂会话句柄（runWithDeepAgent finally 已注销）。播报轮经它解析当前活跃
        // emitter/runner；心跳 ping 失败（客户端断连）时经它 abort 在飞播报轮。hold 退出只摘自己的
        // 句柄（remove(k,v)，期间用户新请求注册的新句柄不动）。
        RunHandle holdHandle = new RunHandle(runner, stopFlag, emitter);
        runningHandles.put(sessionId, holdHandle);
        try {
            holdLoop(emitter, sessionId, stopFlag, orchestrator);
        } finally {
            runningHandles.remove(sessionId, holdHandle);
        }
    }

    /**
     * hold 主循环（拆出便于句柄注册/注销包住全部退出路径）。 
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @param stopFlag 停止标志。
     * @param orchestrator 编排。
     */
    private void holdLoop(SseEmitter emitter, String sessionId,
            java.util.concurrent.atomic.AtomicBoolean stopFlag,
            com.openjiuwen.mvp.runtime.orchestration.ReportOrchestrator orchestrator) {
        // 卡死 watchdog（!103 同坑治理在编排器域的延伸）：上游模型 SSE 永久挂起致编排器后台
        // LLM 调用卡死无超时——hold 期间检测"写作活动"是否持续，超阈值自动 cancel。
        //
        // **检测基准：写作活动时间戳**（ProgressLogger.lastWriteActivityTs——内容增量 addStreamedLen/
        // 章正文就绪 chapterContentReady/取材 materialFound/小节推进 chapterSectionActivity/整章完成
        // chapterDone 都会刷新它），而非旧的"完成节点数 N/M 变化"。
        // 原因：4 章并行、每章 ~700s 时，第一波期间没有任何章完成→完成计数长时间不变→旧判定误判停滞
        // 误杀正常推进的报告（2026-09-01 灰度 TICKET_000001 实证：ch4/ch5 在写，watchdog 看 1/9 不变
        // 10 分钟→cancel，把正常报告杀了）。改成看"零写作活动时长"：只要任何章在流式产出正文/取材/
        // 推进小节即视为活跃；只有真挂起（上游模型 SSE 零 token）才会零活动超阈值→真卡死。
        // hold 自身的 60s 提示 token 不走 ProgressLogger，不会污染本判定。
        // 参数只读：局部副本 orch 承接 hold 期间的实例替换（扩搜重写新建编排器时）。
        ReportOrchestrator orch = orchestrator;
        log.info("Orchestrator hold: report running in background (progress {}), hold SSE until terminal state "
                + "session={}",
            orch.status().progressText(), sessionId);
        HoldClock clock = new HoldClock();
        while (clock.elapsedMs() < HOLD_STREAM_MAX_MS) {
            if (stopFlag.get()) {
                log.info("Orchestrator hold: client disconnected, exit hold (report continues in background) "
                        + "session={}", sessionId);
                return;
            }
            var s = orch.status().controlState();
            if (!isActiveState(s)) {
                HoldStep step = handleInactiveState(emitter, sessionId, clock, orch);
                if (step.isFinished()) {
                    return;
                }
                orch = step.orchestrator();
                continue;
            }
            long stallMs = currentStallMs(sessionId, clock);
            if (applyStallWatchdog(emitter, sessionId, orch, stallMs)) {
                return;
            }
            sendHoldProgressHint(emitter, orch, s, stallMs, clock);
            // §10.4 指令队列 flush：写作中用户排队的消息，DeepAgent 空闲时处理（非抢占，章边界）
            flushQueuedMessages(sessionId, emitter);
            if (sleepQuietly(2000)) {
                return;
            }
        }
        log.warn("Orchestrator hold: reached {} minute limit, finish the stream (report continues in background) "
                + "session={}",
            HOLD_STREAM_MAX_MS / 60000, sessionId);
    }

    /**
     * hold 循环遇到非活跃状态时的处理：扩写检索新建的编排器实例、质检复检等待、或真正终态。
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @param clock hold 计时器。
     * @param orchestrator 当前编排器。
     * @return 是否需要结束 hold，以及（扩写检索重写时）新的编排器实例。
     */
    private HoldStep handleInactiveState(SseEmitter emitter, String sessionId, HoldClock clock,
            com.openjiuwen.mvp.runtime.orchestration.ReportOrchestrator orchestrator) {
        drainNarration(sessionId);
        java.util.Optional<com.openjiuwen.mvp.runtime.orchestration.ReportOrchestrator> next =
            resolveExpandRewriteOrchestrator(sessionId, orchestrator);
        if (next.isPresent()) {
            log.info("Orchestrator hold: new orchestrator instance detected (expand-search rewrite), "
                    + "continue holding SSE until its terminal state session={} progress={}",
                sessionId, next.get().status().progressText());
            clock.touchHint();
            return new HoldStep(false, next.get());
        }
        if (com.openjiuwen.mvp.runtime.tool.RewriteQaRefresher.isRefreshPending(sessionId)) {
            return new HoldStep(holdForRewriteQaRecheck(emitter, sessionId, clock), orchestrator);
        }
        var s = orchestrator.status().controlState();
        log.info("Orchestrator hold: orchestrator terminal state={} progress={} hold elapsed={}s session={}",
            s, orchestrator.status().progressText(), clock.elapsedMs() / 1000, sessionId);
        return new HoldStep(true, orchestrator);
    }

    /**
     * hold 循环单步处理结果。
     *
     * @param isFinished 是否结束 hold。
     * @param orchestrator 下一轮继续 hold 的编排器实例。
     */
    private record HoldStep(boolean isFinished,
            com.openjiuwen.mvp.runtime.orchestration.ReportOrchestrator orchestrator) {
    }

    /**
     * 判断编排器状态是否仍在推进（RUNNING/PAUSED 视为活跃）。
     *
     * @param state 控制状态。
     * @return 活跃返回 true。
     */
    private static boolean isActiveState(
            com.openjiuwen.mvp.runtime.orchestration.OrchestratorStatus.ControlState state) {
        return state == com.openjiuwen.mvp.runtime.orchestration.OrchestratorStatus.ControlState.RUNNING
            || state == com.openjiuwen.mvp.runtime.orchestration.OrchestratorStatus.ControlState.PAUSED;
    }

    /**
     * 解析扩搜重写产生的新编排器实例（同一 sessionId 注册覆盖旧实例）。
     *
     * <p>扩搜重写续保持（2026-10-13）：播报轮里 DeepAgent 可能已发起 expand_search → relaunch →
     * 新 DAG 用**同一 sessionId** 注册进 registry（StartReportTool.start → OrchestratorRegistry.register
     * 覆盖旧实例）。此刻若直接收流，emitter 立即 complete → 重写全程无活跃 SSE：
     * ① 第二次 REPORT_COMPLETED 的播报被 dispatchNarration 的 runningHandles 门判空跳过
     * （重订阅流只注册 resubscribeEmitters、不注册 runningHandles）→ 用户看不到
     * 「扩搜后仍缺料，请决定」，而这正是缺料闭环的收尾一环；
     * ② 前端 useReportRecovery 只能降级成 500ms 轮询重订阅（段落级直推丢失）。
     * 续 hold 到新实例终态可同时解决两者——心跳/watchdog/90min 上限照旧共用（start 不重置）。</p>
     *
     * @param sessionId 会话ID。
     * @param current 当前持有实例。
     * @return 存在且在推进的新实例时返回；否则 empty。
     */
    private static Optional<ReportOrchestrator> resolveExpandRewriteOrchestrator(String sessionId,
            ReportOrchestrator current) {
        var next = com.openjiuwen.mvp.runtime.orchestration.OrchestratorRegistry.get(sessionId).orElse(null);
        if (next == null || next == current) {
            return java.util.Optional.empty();
        }
        return isActiveState(next.status().controlState()) ? java.util.Optional.of(next) : java.util.Optional.empty();
    }

    /**
     * 编排器终态但重写质检复检仍在飞时的续保持（方案 D，2026-10-15，断裂②，spec 定向重写对话链路由根修）。
     *
     * <p>RewriteQaRefresher 看门线程在 dagFuture 终态后还要跑全报告复检，实测 86s，之后才 submit
     * REWRITE_DONE 完成播报——此刻收流会让 86s 后才到达的播报落到死 emitter（sendSseEvent 静默吞，
     * 用户看不到「✅ 定向重写完成」+「⭐ 复评一下」气泡，消息只在重开会话时才可见）。
     * 续保持到复检落地——播报经本 hold 的 emitter 交付。</p>
     *
     * <p>边界不变：客户端断连（stopFlag，循环首行判）/ 90min 上限照旧生效（模型故障 watchdog
     * 只覆盖 RUNNING 段，本段以 60s 保活提示 + 上限兜底，不引入新的无界等待）。</p>
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @param clock hold 计时器。
     * @return 线程被中断（应退出 hold）返回 true。
     */
    private boolean holdForRewriteQaRecheck(SseEmitter emitter, String sessionId, HoldClock clock) {
        if (clock.markRefreshWaitLogged()) {
            log.info("Orchestrator hold: rewrite QA recheck in flight, continue holding SSE for completion "
                    + "narration session={}",
                sessionId);
        }
        if (clock.isHintDue()) {
            safeSendToken(emitter, "progress", "重写已完成，质检复检进行中（完成后提示复评）\n", null);
            clock.touchHint();
        }
        return sleepQuietly(2000);
    }

    /**
     * 计算零写作活动时长（毫秒）。
     *
     * <p>写作活动年龄：距上次内容增量/取材/小节推进的毫秒数。-1=从未有活动（兜底用 hold 启动时间）。</p>
     *
     * @param sessionId 会话ID。
     * @param clock hold 计时器。
     * @return 距上次写作活动的毫秒数。
     */
    private static long currentStallMs(String sessionId, HoldClock clock) {
        long actAge = com.openjiuwen.mvp.runtime.ProgressLogger.getWriteActivityAgeMs(sessionId);
        return (actAge < 0) ? clock.elapsedMs() : actAge;
    }

    /**
     * 模型故障感知与自动终止（ModelFaultDetector 统一抽象——适用卡死/限流/鉴权/5xx 等场景）。
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @param orchestrator 编排。
     * @param stallMs 零写作活动时长（毫秒）。
     * @return 已判定故障并 cancel 返回 true。
     */
    private boolean applyStallWatchdog(SseEmitter emitter, String sessionId,
            com.openjiuwen.mvp.runtime.orchestration.ReportOrchestrator orchestrator, long stallMs) {
        com.openjiuwen.mvp.runtime.modelroute.ModelFaultDetector.FaultType fault =
            com.openjiuwen.mvp.runtime.modelroute.ModelFaultDetector.detectStall(stallMs, HOLD_STALL_TIMEOUT_MS);
        if (fault == com.openjiuwen.mvp.runtime.modelroute.ModelFaultDetector.FaultType.NONE) {
            return false;
        }
        String curProgress = orchestrator.status().progressText();
        var perception = com.openjiuwen.mvp.runtime.modelroute.ModelFaultDetector.perceive(fault,
            "进度 " + curProgress + " 无新内容产出 " + stallMs / 60000 + " 分钟");
        log.error("Orchestrator hold: model fault {} session={} {}",
            fault, sessionId, perception.userMessage());
        safeSendToken(emitter, "progress", perception.userMessage() + "\n", null);
        orchestrator.cancel("模型故障：" + perception.userMessage());
        return true;
    }

    /**
     * 故障感知分级提示（60s 节流）：3 分钟无新内容→警告（让用户感知到"可能卡住了"而非"还在写"）。
     *
     * @param emitter 发射器。
     * @param orchestrator 编排。
     * @param s 当前控制状态。
     * @param stallMs 零写作活动时长（毫秒）。
     * @param clock hold 计时器。
     */
    private void sendHoldProgressHint(SseEmitter emitter,
            com.openjiuwen.mvp.runtime.orchestration.ReportOrchestrator orchestrator,
            com.openjiuwen.mvp.runtime.orchestration.OrchestratorStatus.ControlState s,
            long stallMs, HoldClock clock) {
        if (!clock.isHintDue()) {
            return;
        }
        String curProgress = orchestrator.status().progressText();
        String hint;
        if (stallMs > 3 * 60_000 && stallMs <= HOLD_STALL_TIMEOUT_MS) {
            hint = "⚠ 长时间无新内容产出（进度 " + curProgress + " 已 " + stallMs / 60000
                + " 分钟无推进），模型可能响应异常——若持续无进展将自动停止";
        } else if (s == com.openjiuwen.mvp.runtime.orchestration.OrchestratorStatus.ControlState.PAUSED) {
            hint = "报告已暂停（进度 " + curProgress + "）——发送\"继续\"恢复，或\"停止\"终止";
        } else {
            hint = "报告写作中（进度 " + curProgress + "）";
        }
        safeSendToken(emitter, "progress", hint + "\n", null);
        clock.touchHint();
    }

    /**
     * 可中断的休眠（被中断即返回，不恢复中断位——G.CON.10：收口靠停止标志，不依赖中断）。
     *
     * @param ms 休眠毫秒数。
     * @return 被中断返回 true。
     */
    private static boolean sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
            return false;
        } catch (InterruptedException e) {
            return true;
        }
    }

    /**
     * hold 主循环计时器（启动时间、上次保活提示时间、复检等待日志一次性标记）。
     */
    private static final class HoldClock {
        private final long start = System.currentTimeMillis();
        private long lastHint = start;
        private boolean isRefreshWaitLogged;

        private long elapsedMs() {
            return System.currentTimeMillis() - start;
        }

        private boolean isHintDue() {
            return System.currentTimeMillis() - lastHint > 60_000;
        }

        private void touchHint() {
            lastHint = System.currentTimeMillis();
        }

        /**
         * 标记「复检等待」日志已打印（防 2s 轮询刷屏）。
         *
         * @return 首次调用返回 true。
         */
        private boolean markRefreshWaitLogged() {
            if (isRefreshWaitLogged) {
                return false;
            }
            isRefreshWaitLogged = true;
            return true;
        }
    }

    /**
     * 等在飞播报轮收尾（上限 {@link #NARRATION_DRAIN_MS}；超时=播报轮 watchdog 失效的病态场景）。 
     *
     * @param sessionId 会话ID。
     */
    private void drainNarration(String sessionId) {
        long deadline = System.currentTimeMillis() + NARRATION_DRAIN_MS;
        while (com.openjiuwen.mvp.runtime.orchestration.EventWakeupChannel.isNarrating(sessionId)
                && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /**
     * 用 ProgressLogger.chapterContents 拼接报告全文（按章号排序）。
     *  用于 DeepAgent 未调 assemble 但已写出章节正文时的兜底，让前端能收到报告完成信号。
     *  chapterContents key 是中文章名（如"第二章 盈利预测"），按 parseChapterNumber 解析章号排序。 
     *
     * @param sessionId 会话ID。
     * @return 返回处理结果。
     */
    private String assembleReportFromChapterContents(String sessionId) {
        Map<String, String> contents = ProgressLogger.getChapterContents(sessionId);
        if (contents == null || contents.isEmpty()) {
            return "";
        }
        java.util.Map<Integer, String> byNum = new java.util.TreeMap<>();
        for (Map.Entry<String, String> e : contents.entrySet()) {
            int n = parseChapterNumber(e.getKey());
            if (n > 0 && e.getValue() != null && !e.getValue().isBlank()) {
                byNum.put(n, e.getValue());
            }
        }
        if (byNum.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<Integer, String> e : byNum.entrySet()) {
            sb.append(e.getValue()).append("\n\n");
        }
        return sb.toString();
    }

    /**
     * DeepAgent stream watchdog 静默阈值：超过此时间无任何 chunk → 判定卡死强制中断。
     *  默认 300s（5分钟）：协调层合法写一章时 notify_coordinator 上报会产 chunk，但两次 notify 间隙
     *  = 一次或多次代理 LLM 调用（每次 ≤300s），最坏 5-10 分钟，故 120s 会误杀慢章。
     *  可用 env DEEPAGENT_STREAM_WATCHDOG_SILENCE_MS 覆盖。 
     *
     * @return 返回处理结果。
     */
    private long resolveWatchdogSilenceMs() {
        String env = System.getenv("DEEPAGENT_STREAM_WATCHDOG_SILENCE_MS");
        if (env != null && !env.isBlank()) {
            try {
                return Long.parseLong(env.trim());
            } catch (NumberFormatException ignored) {
                // 可忽略：env 阈值配置非数字时不抛错，落到下方默认 300s 阈值
            }
        }
        return 300_000L;
    }

    /**
     * 叙述轮次边界探针（2026-10-15）：llm_output 逐 token 流里，模型每轮工具调用前后各说一段，
     *  两段之间只夹着这些非文本 chunk。命中即置「刚跨过工具边界」，下一段叙述开头补段落分隔。
     *  只认工具/回答类信封；usage 等元数据不算（不切段），未知类型一律不切（宁少勿多，防误分段）。 
     *
     * @param chunk 分片。
     * @return 返回布尔结果。
     */
    static boolean isNarrationTurnBoundaryChunk(Object chunk) {
        if (!(chunk instanceof com.openjiuwen.core.session.stream.OutputSchema os)) {
            return false;
        }
        String t = os.getType();
        if (t == null) {
            return false;
        }
        return "tool_call".equals(t) || "tool_calls".equals(t)
            || "tool_result".equals(t) || "answer".equals(t);
    }

    @SuppressWarnings("unchecked")
    private java.util.Optional<String> forwardDeepAgentChunk(SseEmitter emitter, Object chunk,
                                        java.util.concurrent.atomic.AtomicBoolean emitterDead, String sessionId) {
        return forwardDeepAgentChunk(emitter, chunk, emitterDead, "progress", sessionId);
    }

    /**
     * 带 phase 的重载：dialogue=独立对话气泡（指令队列回复），progress=进度气泡（narration 播报）。 
     *
     * @param emitter 发射器。
     * @param chunk 分片。
     * @param emitterDead 参数 emitterDead。
     * @param phase 阶段。
     * @param sessionId 会话ID。
     * @return 返回处理结果。
     */
    @SuppressWarnings("unchecked")
    private java.util.Optional<String> forwardDeepAgentChunk(SseEmitter emitter, Object chunk,
                                        java.util.concurrent.atomic.AtomicBoolean emitterDead, String phase,
                                        String sessionId) {
        try {
            java.util.Optional<String> text = forwardSchemaChunk(chunk, emitter, emitterDead, sessionId);
            if (text.isEmpty()) {
                text = extractMapChunkText(chunk);
            }
            if (text.isEmpty() || text.get().isEmpty()) {
                return java.util.Optional.empty();
            }
            long fails = safeSendToken(emitter, phase, text.get(), null);
            if (fails > 0 && emitterDead != null) {
                emitterDead.set(true); // 发送失败=客户端已断
            }
            return text;
        } catch (IllegalStateException | IllegalArgumentException ignored) {
            // 边界兜底：SSE emitter.send 转发 DeepAgent 分片
        }
        return java.util.Optional.empty();
    }

    /**
     * 转发 OutputSchema 信封：llm_output 取文本返回；llm_reasoning 走思考流并返回空。
     *
     * @param chunk 分片。
     * @param emitter 发射器。
     * @param emitterDead 客户端断连标记。
     * @param sessionId 会话ID。
     * @return 需继续下发的文本（空表示无）。
     */
    private java.util.Optional<String> forwardSchemaChunk(Object chunk, SseEmitter emitter,
            java.util.concurrent.atomic.AtomicBoolean emitterDead, String sessionId) {
        if (!(chunk instanceof com.openjiuwen.core.session.stream.OutputSchema os)) {
            return java.util.Optional.empty();
        }
        String type = os.getType() == null ? "" : os.getType();
        Object payload = os.getPayload();
        // 只推 llm_output（DeepAgent 最终人话 narration，phase 间播报）。
        // answer/tool_call/tool_result/usage 等跳过（narration 已由 llm_output 流出）。
        if ("llm_output".equals(type)) {
            return java.util.Optional.of(extractChunkText(payload));
        }
        if ("llm_reasoning".equals(type)) {
            forwardReasoningChunk(extractChunkText(payload), emitter, emitterDead, sessionId);
        }
        return java.util.Optional.empty();
    }

    /**
     * 思考流透传：llm_reasoning → SSE event:thinking，并落库（批3 step1 / 2026-10-13 改口径）。
     *
     * @param think 思考文本。
     * @param emitter 发射器。
     * @param emitterDead 客户端断连标记。
     * @param sessionId 会话ID。
     */
    private void forwardReasoningChunk(String think, SseEmitter emitter,
            java.util.concurrent.atomic.AtomicBoolean emitterDead, String sessionId) {
        if (think.isEmpty()) {
            return;
        }
        long fails = safeSendToken(emitter, "thinking", think, null);
        if (fails > 0 && emitterDead != null) {
            emitterDead.set(true); // 客户端已断
        }
        appendThinking(sessionId, think);
    }

    /**
     * 非 OutputSchema chunk（裸 Map 等，如 answer 信封）取 content 文本。
     *
     * @param chunk 分片。
     * @return 文本（空表示跳过）。
     */
    private static java.util.Optional<String> extractMapChunkText(Object chunk) {
        if (chunk instanceof Map<?, ?> m && m.get("content") instanceof String s && !s.isEmpty()) {
            return java.util.Optional.of(s);
        }
        return java.util.Optional.empty();
    }

    @SuppressWarnings("unchecked")
    private String extractChunkText(Object payload) {
        if (payload == null) {
            return "";
        }
        if (payload instanceof String s) {
            return s;
        }
        if (payload instanceof Map<?, ?> m) {
            // 优先取 content/text/output 字段（DeepAgent narration 文本）
            for (String key : new String[]{"content", "text", "output"}) {
                Object v = m.get(key);
                if (v instanceof String s && !s.isEmpty()) {
                    return s;
                }
            }
            // Map 只有 tool_calls/usage/type 等元数据、无可读文本时返回空——
            // 不 String.valueOf(否则输出 {tool_calls=[ToolCall@xxx]} 噪音）
            return "";
        }
        // 其他类型（ToolCall 对象等）不直接 toString（会输出对象哈希），返回空
        return "";
    }

    /**
     * 用户面章节大纲（运行时热更新源）：按 agentId 取最新已发布定义的 template.sections。
     * <p>章节列表从 DB 定义现取——管理面重新发布后刷新页面即生效，不再依赖部署期重生成前端碎片；
     * 前端碎片 manifest.chapters 仅作本接口失败/为空时的兜底。
     * <p>同时返回 agentName（PDF 导出名）与 traceability/thoughtChain 能力勾选——前端据此对无碎片
     * 智能体做"框架三栏兜底"（与自动碎片 manifest.template 同款缺省渲染器/卡片，新发布免部署即三栏）；
     * 2026-09-13 起手写碎片（EDD）也据此做页签能力门（能力∧声明，仅显式 false 摘页签）。
     * <p>defFound=该 agentId 在 DB 是否存在已发布定义：false 时勾选字段不可信（全 false 可能只是
     * 定义缺失），前端手写碎片保留声明不门控——additive 字段，旧前端忽略不受影响。
     * <p>id 规约 chapter_ch{N}（N=sections 下标+1），与 SSE phase、ReportAgentFactory
     * "第N章 ↔ template.sections.get(N-1)" 同源；sections 顺序即章号顺序（编排发布时已按章号排）。
     *
     * @param agentId 智能体ID。
     * @param sessionId 会话ID。
     * @param httpRequest HTTP请求。
     * @return 返回报告大纲的结果。
     */
    @GetMapping("/report-outline/{agentId}")
    public Map<String, Object> reportOutline(@PathVariable String agentId,
            @RequestParam(value = "sessionId", required = false) String sessionId,
            HttpServletRequest httpRequest) {
        // 越权守卫（PR-2）：sessionId 非空且属他人 → 404（读他人会话大纲的攻击面）；空放行
        ownershipGuard.requireOwner(httpRequest, sessionId);
        var defEntity = agentBuilderService.getByAgentId(agentId);
        ReportOutlineView view = buildOutlineView(agentId, sessionId, defEntity);
        // 报告名三级优先级（2026-10-10）：
        //   ① 用户/Agent 显式改过的标题 —— set_report_title 落的 conversation.report_subject
        //      （专业写作下它同时也是 start_report 受理时落的模型自拟 topic）；
        //   ② 自由写作 L2 researchOverview.subject（propose_outline 时由生成器产出，缺了有课题兜底）；
        //   ③ 都没有 → null → 前端回落会话标题（用户原话，逐字不变）。
        // 为什么 ① 优先于 ②：用户显式改过之后，重新生成大纲不得把它盖掉（只保存最新的标题，
        // 但模型自动生成的课题不是「用户的命名」）。存量 def 恒不走 ②（freeWritingDef=false），
        // 与本次改动前逐字一致。additive：旧前端忽略。
        String outlineSubject = resolveOutlineSubject(sessionId, view.isFreeWritingDef()).orElse(null);
        return buildOutlineBody(agentId, defEntity != null, view, outlineSubject);
    }

    /**
     * 装配大纲视图（章节、能力勾选、报告类型/状态），供 reportOutline 直接落响应体。
     *
     * @param agentId 智能体ID。
     * @param sessionId 会话ID。
     * @param defEntity 已发布定义（可为 null）。
     * @return 大纲视图。
     */
    private ReportOutlineView buildOutlineView(String agentId, String sessionId,
            com.openjiuwen.lead.admin.agentbuilder.AgentDefinitionEntity defEntity) {
        List<Map<String, Object>> chapters = new ArrayList<>();
        String agentName = "";
        ReportOutlineCaps caps = ReportOutlineCaps.NONE;
        String outlineStatus = null;
        boolean isFreeWritingDef = false;
        if (defEntity != null) {
            agentName = defEntity.getAgentName() == null ? "" : defEntity.getAgentName();
            java.util.Optional<JsonNode> root = parseDefinition(agentId, defEntity);
            if (root.isPresent()) {
                caps = resolveCapabilities(agentId, root.get());
                try {
                    // 与能力解析共用同一份宽松 JSON 树：AgentDefinition.fromJson 是强类型解析，
                    // 注册 meta 形态（skills 元素为对象）会直接抛 RuntimeException 导致整段大纲为空。
                    isFreeWritingDef = root.get().path("freeWriting").asBoolean(false)
                        && sessionId != null && !sessionId.isBlank();
                    // 自由写作（v5 §3.2 L3）：def.isFreeWriting() ∧ 带 sessionId 时返回**会话大纲**章节
                    // ——L3 冻结优先，无则 L2 草案（前端 F3 按 outlineStatus 渲染「待确认」态）。
                    // 双条件缺一不可：漏 freeWriting 判定会把存量 def 拉进会话分支（三栏 rail 塌）；
                    // 漏 sessionId 拿不到会话大纲。存量 def（sections 非空）走下方原分支，零变化。
                    OutlineChapters built = isFreeWritingDef
                        ? buildFreeWritingChapters(sessionId)
                        : buildTemplateChapters(root.get());
                    chapters.addAll(built.chapters());
                    outlineStatus = built.status();
                } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
                    // 边界兜底：def 解析与大纲装配混合多类操作
                    log.warn("report-outline: definition parse failed agentId={} -> return empty chapters (frontend "
                            + "falls back to fragments)", agentId, e);
                }
            }
        }
        // 报告名回落 L2 的资格：与 freeWritingSession 同条件（漏 sessionId 会去查无谓的空大纲）
        return new ReportOutlineView(agentName, caps, isFreeWritingDef, outlineStatus, chapters);
    }

    /**
     * 解析 definition_json 为宽松 JSON 树（解析失败记 warn 并返回 empty，能力布尔按未勾选返回）。
     *
     * <p>⚠ 不能静默：2026-09-13 起四布尔驱动手写碎片页签门（前端 thoughtChain===false 摘页签），
     * "解析失败按未勾选"会让 EDD 等手写碎片页签全摘且无任何信号——fail-open 语义在 wire 上
     * 无法区分"解析失败归零的 false"与"真没勾的 false"（残余风险，靠本日志可查 + defFound
     * 已是前端第二道防线；wire 级区分需加 capsOk 字段，触发罕见暂不做）。</p>
     *
     * @param agentId 智能体ID。
     * @param defEntity 已发布定义。
     * @return 宽松 JSON 树；解析失败返回 empty。
     */
    private java.util.Optional<JsonNode> parseDefinition(String agentId,
            com.openjiuwen.lead.admin.agentbuilder.AgentDefinitionEntity defEntity) {
        try {
            return java.util.Optional.of(new ObjectMapper().readTree(defEntity.getDefinitionJson()));
        } catch (JsonProcessingException e) {
            log.warn("report-outline: capabilities parse failed agentId={} -> capability booleans (incl. inferred "
                    + "diagram support surface) returned as not checked (frontend hand-written fragment tabs "
                    + "will be removed, please check definition_json validity)", agentId, e);
            return java.util.Optional.empty();
        }
    }

    /**
     * 解析能力勾选与推导图支持面。
     *
     * @param agentId 智能体ID。
     * @param root 定义 JSON 树。
     * @return 能力勾选。
     */
    private ReportOutlineCaps resolveCapabilities(String agentId, JsonNode root) {
        JsonNode caps = root.path("capabilities");
        return new ReportOutlineCaps(
            caps.path("traceability").isArray() && caps.path("traceability").size() > 0,
            caps.path("thought_chain").asBoolean(false),
            caps.path("quality_gate").asBoolean(false),
            caps.path("rating").asBoolean(false),
            isDerivationSupported(root));
    }

    /**
     * 推导图支持面判定（2026-10-11）：def 技能族是否被 ExplainabilityController 的推导 spec
     * 覆盖（due-diligence-* / edd-chapter-*）。
     *
     * <p>ExplainabilityController 的推导 spec 现认四族技能——EDD 硬编码（edd-chapter-*）、
     * DD topo 派生（due-diligence-*）、IVR def dependsOn+静态表兜底（ivr-chapter-*）、
     * FREE 会话级 L3 合成（freeWriting def 的 consulting-analysis，伪 skill 名
     * consulting-analysis-chN）；其余技能族落进去无匹配 → 推导图结构性为空，默认视图切
     * 「过程事件」（event_log THOUGHT_STAGE 真数据，所有写作场景都有）。skills 形态兼容字符串
     * （编排页 List&lt;String&gt;）与对象（注册 meta 带 name）；缺省/空 → true（fail-open，存量 def
     * 维持既有默认推导图，行为零变化）。consulting-analysis 只对 freeWriting def 放行——平台化
     * 适配（如九章-alike 非自由写作场景）同名 skill 不误入。</p>
     *
     * @param root 定义 JSON 树。
     * @return 推导图对该技能族可用返回 true。
     */
    private static boolean isDerivationSupported(JsonNode root) {
        JsonNode skills = root.path("skills");
        if (!skills.isArray() || skills.size() == 0) {
            return true;
        }
        boolean isFreeDef = root.path("freeWriting").asBoolean(false);
        for (JsonNode s : skills) {
            String sn = s.isTextual() ? s.asText("") : s.path("name").asText("");
            if (sn.startsWith("edd-chapter-") || sn.startsWith("due-diligence-")
                    || sn.startsWith("ivr-chapter-")
                    || (isFreeDef && sn.startsWith("consulting-analysis"))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 自由写作会话大纲章节（L3 冻结优先，无则 L2 草案）。
     *
     * @param sessionId 会话ID。
     * @return 章节与大纲状态（无会话大纲时为空章节 + null 状态）。
     */
    private OutlineChapters buildFreeWritingChapters(String sessionId) {
        var inst = outlineService.get(sessionId);
        if (inst.isEmpty()) {
            return new OutlineChapters(List.of(), null);
        }
        boolean isFrozen = "frozen".equals(inst.get().getStatus());
        List<com.openjiuwen.mvp.runtime.structure.OutlineNode> nodes = isFrozen
            ? outlineService.getFrozen(sessionId)
                .map(com.openjiuwen.mvp.runtime.structure.FrozenStructure::getChapters)
                .orElse(List.of())
            : outlineService.loadDraftNodes(sessionId);
        List<Map<String, Object>> chapters = new java.util.ArrayList<>();
        int n = 0;
        for (var nd : nodes) {
            if (nd == null || !nd.isSelected()) {
                continue;
            }
            n++;
            // label 必须是**不带章号**的纯语义标题——契约见 fragment-contract.ts
            // WritingChapter.label（"如 '结论'"），章号由前端从 id（chapter_ch1）
            // 正则提取后转中文拼「第N章」（ReportPanel.getChapterDisplayTitle）。
            // 存量分支用 template section.name（天然无前缀），而 L2/L3 的
            // OutlineNode.title 是「第一章 产业全景与宏观驱动因素」→ 直接透传会让
            // 前端拼成「第一章 第一章 …」。故此处剥一次，rail / 正文标题 / PDF 导出
            // 三个消费端一次全对（stripChapterPrefix 与生成器同源，保证幂等）。
            Map<String, Object> ch = new java.util.LinkedHashMap<>();
            ch.put("id", "chapter_ch" + n);
            ch.put("label", com.openjiuwen.mvp.runtime.structure.DynamicOutlineGenerator
                .stripChapterPrefix(nd.getTitle()));
            java.util.List<String> subs = collectSubSectionLabels(nd);
            if (!subs.isEmpty()) {
                ch.put("subs", subs);
            }
            chapters.add(ch);
        }
        return new OutlineChapters(chapters, isFrozen ? "frozen" : "draft");
    }

    /**
     * 小节标签（2026-10-09）：**待确认态 rail 也要显示小节**。写作期的小节走
     * phase=chapter_outline_chN，而那个相位只在开写后才产生——待确认态前端拿不到任何小节来源
     * （用户实测「没有子章节」）。这里按写作期同格式（"3.1 标题"，见
     * ChapterWriter.extractAndStoreSubSections）补齐，前端 parseSubSectionsWithLevel 两条路共用一套解析。
     *
     * @param nd 大纲节点。
     * @return 小节标签列表（additive：旧前端忽略）。
     */
    private static java.util.List<String> collectSubSectionLabels(
            com.openjiuwen.mvp.runtime.structure.OutlineNode nd) {
        java.util.List<String> subs = new java.util.ArrayList<>();
        if (nd.getChildren() == null) {
            return subs;
        }
        for (var sub : nd.getChildren()) {
            if (sub == null || !sub.isSelected()) {
                continue;
            }
            String st = sub.getTitle();
            if (st == null || st.isBlank()) {
                continue;
            }
            subs.add((sub.getId() == null ? "" : sub.getId() + " ") + st);
        }
        return subs;
    }

    /**
     * 存量 def：按 template.sections 顺序生成章节（id 规约 chapter_ch{N}）。
     *
     * @param root 定义 JSON 树。
     * @return 章节（无 sections 时为空章节 + null 状态）。
     */
    private static OutlineChapters buildTemplateChapters(JsonNode root) {
        JsonNode sections = root.path("template").path("sections");
        if (!sections.isArray()) {
            return new OutlineChapters(List.of(), null);
        }
        List<Map<String, Object>> chapters = new ArrayList<>();
        int n = 0;
        for (JsonNode s : sections) {
            n++;
            chapters.add(Map.<String, Object>of("id", "chapter_ch" + n, "label", s.path("name").asText("")));
        }
        return new OutlineChapters(chapters, null);
    }

    /**
     * 大纲响应体装配（用户面章节大纲，运行时热更新源）。
     *
     * <p>章节列表从 DB 定义现取——管理面重新发布后刷新页面即生效，不再依赖部署期重生成前端碎片；
     * 前端碎片 manifest.chapters 仅作本接口失败/为空时的兜底。同时返回 agentName（PDF 导出名）与
     * traceability/thoughtChain 能力勾选——前端据此对无碎片智能体做"框架三栏兜底"（与自动碎片
     * manifest.template 同款缺省渲染器/卡片，新发布免部署即三栏）；2026-09-13 起手写碎片（EDD）
     * 也据此做页签能力门（能力∧声明，仅显式 false 摘页签）。</p>
     *
     * <p>defFound=该 agentId 在 DB 是否存在已发布定义：false 时勾选字段不可信（全 false 可能只是
     * 定义缺失），前端手写碎片保留声明不门控——additive 字段，旧前端忽略不受影响。</p>
     *
     * <p>id 规约 chapter_ch{N}（N=sections 下标+1），与 SSE phase、ReportAgentFactory
     * "第N章 ↔ template.sections.get(N-1)" 同源；sections 顺序即章号顺序（编排发布时已按章号排）。</p>
     *
     * @param agentId 智能体ID。
     * @param isDefFound 定义是否存在。
     * @param view 大纲视图。
     * @param outlineSubject 报告主题（可为 null）。
     * @return 大纲响应体。
     */
    private Map<String, Object> buildOutlineBody(String agentId, boolean isDefFound, ReportOutlineView view,
            String outlineSubject) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("agentId", agentId);
        body.put("agentName", view.agentName());
        body.put("defFound", isDefFound);
        body.put("traceability", view.caps().isTraceability());
        body.put("thoughtChain", view.caps().isThoughtChain());
        body.put("qa", view.caps().isQa());
        body.put("rating", view.caps().isRating());
        // 推导图支持面（additive：旧前端忽略）：false = 推导图对该技能族结构性为空 →
        // 前端可解释性默认视图切「过程事件」（用户手动切换仍优先，见 ExplainabilityCard）。
        body.put("derivationSupported", view.caps().isDerivationSupported());
        // 知识库选库门控（统一知识库多选 2026-10-09）：仅 def 勾选了知识库（rag）检索渠道的智能体
        // 才在对话页显示选库器（复用 kbSourceChecked——与检索下发同一信号零漂移）。
        // 前端 fail-closed：kbEnabled === true 才显示。
        body.put("kbEnabled", kbSourceChecked(agentId));
        body.put("chapters", view.chapters());
        if (view.outlineStatus() != null) {
            body.put("outlineStatus", view.outlineStatus());   // additive：旧前端忽略
        }
        if (outlineSubject != null && !outlineSubject.isBlank()) {
            body.put("subject", outlineSubject);        // additive：报告名（中栏标题），旧前端忽略
        }
        return body;
    }

    /**
     * 大纲视图（章节、能力勾选、自由写作标记与大纲状态）。
     *
     * @param agentName 智能体显示名。
     * @param caps 能力勾选。
     * @param isFreeWritingDef 自由写作且带会话（决定报告名是否回落 L2 课题）。
     * @param outlineStatus 大纲状态（frozen/draft/null）。
     * @param chapters 章节列表。
     */
    private record ReportOutlineView(String agentName, ReportOutlineCaps caps, boolean isFreeWritingDef,
            String outlineStatus, List<Map<String, Object>> chapters) {
    }

    /**
     * 能力勾选（traceability/thoughtChain/qa/rating + 推导图支持面）。
     *
     * @param isTraceability 溯源能力。
     * @param isThoughtChain 思维链能力。
     * @param isQa 质检能力。
     * @param isRating 评分能力。
     * @param isDerivationSupported 推导图支持面。
     */
    private record ReportOutlineCaps(boolean isTraceability, boolean isThoughtChain, boolean isQa, boolean isRating,
            boolean isDerivationSupported) {
        private static final ReportOutlineCaps NONE = new ReportOutlineCaps(false, false, false, false, false);
    }

    /**
     * 大纲章节装配结果。
     *
     * @param chapters 章节列表。
     * @param status 大纲状态（frozen/draft/null）。
     */
    private record OutlineChapters(List<Map<String, Object>> chapters, String status) {
    }

    /**
     * 报告主题三级优先级：① 显式改名（conversation.report_subject）；② 自由写作 L2 课题
     * （researchOverview.subject）；③ 都没有返回 empty（前端回落会话标题）。
     *
     * @param sessionId 会话ID。
     * @param isFreeWritingDef 是否为自由写作且带会话（仅此时走 ②）。
     * @return 报告主题；无则 empty。
     */
    private Optional<String> resolveOutlineSubject(String sessionId, boolean isFreeWritingDef) {
        String explicitSubject = conversationService.reportSubject(sessionId).orElse(null);
        if (explicitSubject != null && !explicitSubject.isBlank()) {
            return Optional.of(explicitSubject);
        }
        return isFreeWritingDef ? outlineService.researchOverviewSubject(sessionId) : Optional.empty();
    }

    /**
     * 导出报告（框架公共能力，所有报告 Agent 共用），支持 Word(.docx) / PDF / Markdown(.md) 三种格式。
     * 流式返回字节，浏览器直接下载，不跳转 MinIO。
     *
     * @param sessionId 会话ID。
     * @param format 格式化。
     * @param httpRequest HTTP请求。
     * @return 返回导出报告的结果。
     */
    @PostMapping("/report/{sessionId}/export")
    public ResponseEntity<?> exportReport(@PathVariable String sessionId,
                                          @RequestParam(value = "format", defaultValue = "pdf") String format,
                                          HttpServletRequest httpRequest) {
        // 越权守卫（PR-2）：他人 sessionId → 404（导出他人完整报告的攻击面）
        ownershipGuard.requireOwner(httpRequest, sessionId);
        try {
            String markdown = buildReportMarkdown(sessionId).orElse(null);
            if (markdown == null) {
                log.warn("Report export: no report content for session {}", sessionId);
                return ResponseEntity.status(404).body(Map.of("error", "未找到报告内容，请先生成报告"));
            }

            // 报告名（2026-10-10）：中栏/侧栏/管理面同源——conversation.report_subject 优先
            // （模型自拟或用户改名），空则回落会话标题（用户原话），再空则回落场景名（def.reportType）。
            // 三处都用它：① 封面页标题 ② Word 页眉 ③ 下载文件名。
            String reportName = resolveReportName(sessionId);
            // 封面日期（导出当天）——在这里算好传下去，ReportExportService 只接文本（纯函数可直测、
            // 时区口径只有一个来源）。
            String coverDate = java.time.LocalDate.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy年M月d日"));
            // ⚠️ 这里**不再**往正文最前面拼 `# 报告名`（!885 曾这么做）：那会让报告名排在目录**后面**，
            // 看着像正文的一部分。现在报告名由各格式的**封面页**承载（PDF/Word/MD 各自的封面渲染）。

            ReportExport export = renderReportExport(format, sessionId, markdown, reportName, coverDate);
            String baseName = sanitizeFileName(reportName);
            String filename = baseName + "." + export.ext();
            InputStreamResource resource =
                    new InputStreamResource(new java.io.ByteArrayInputStream(export.payload()));
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename*=UTF-8''" + java.net.URLEncoder.encode(filename, "UTF-8"))
                    .contentType(export.mediaType())
                    .contentLength(export.payload().length)
                    .body(resource);
        } catch (IOException | MinioException | InvalidKeyException | NoSuchAlgorithmException
                | IllegalStateException | IllegalArgumentException e) {
            // 边界兜底：报告导出主体（渲染 + MinIO 上传 + 媒体类型解析）
            log.error("Report export failed for session {} format {}: {}", sessionId, format, e.getMessage(), e);
            return ResponseEntity.internalServerError().build();
        }
    }

    /**
     * 报告导出渲染产物（G.MET.01 行数收敛：exportReport 的 switch 渲染段搬入 renderReportExport，
     * 产物三元组用 record 承载）。
     *
     * @param payload 文件字节内容。
     * @param mediaType 响应媒体类型。
     * @param ext 下载文件名扩展名。
     */
    private record ReportExport(byte[] payload, MediaType mediaType, String ext) {}

    /**
     * 按格式渲染导出文件字节（原 exportReport switch 分支体原样搬移，G.MET.01；各分支渲染调用与
     * 回落逻辑逐行不变，checked 异常照原样上抛，由 exportReport 原 catch 接住 → 同 500 响应）。
     *
     * @param format 导出格式（null 按 pdf 处理，与原逻辑一致）。
     * @param sessionId 会话ID。
     * @param markdown 报告 Markdown 正文。
     * @param reportName 报告名（封面/页眉/文件名同源）。
     * @param coverDate 封面日期文本。
     * @return 渲染产物（字节 + 媒体类型 + 扩展名）。
     * @throws IOException IO异常。
     * @throws MinioException MinIO异常。
     * @throws InvalidKeyException 密钥无效异常。
     * @throws NoSuchAlgorithmException 算法缺失异常。
     */
    private ReportExport renderReportExport(String format, String sessionId, String markdown,
            String reportName, String coverDate)
            throws IOException, MinioException, InvalidKeyException, NoSuchAlgorithmException {
        switch (format == null ? "pdf" : format.toLowerCase(java.util.Locale.ROOT)) {
            case "docx", "word" -> {
                // 页眉 = 报告名（原为 "金融研调报告-<reportType 名>"，与报告内容无关）；封面也用报告名
                byte[] bytes = reportExportService.exportDocx(sessionId, markdown, reportName, coverDate);
                MediaType mediaType = MediaType.parseMediaType(
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document");
                return new ReportExport(bytes, mediaType, "docx");
            }
            case "md", "markdown" -> {
                byte[] bytes = reportExportService.exportMarkdown(sessionId, markdown, reportName, coverDate);
                MediaType mediaType = MediaType.parseMediaType("text/markdown; charset=UTF-8");
                return new ReportExport(bytes, mediaType, "md");
            }
            case "pdf" -> {
                byte[] bytes = reportExportService.exportPdf(sessionId, markdown, reportName, coverDate);
                return new ReportExport(bytes, MediaType.APPLICATION_PDF, "pdf");
            }
            default -> {
                log.warn("Report export: unknown format '{}' for session {}, fallback pdf", format, sessionId);
                byte[] bytes = reportExportService.exportPdf(sessionId, markdown, reportName, coverDate);
                return new ReportExport(bytes, MediaType.APPLICATION_PDF, "pdf");
            }
        }
    }

    /**
     * 向后兼容别名：旧碎片/外部调用 `/export-pdf` 仍可用，委托到统一端点 format=pdf。 
     *
     * @param sessionId 会话ID。
     * @param httpRequest HTTP请求。
     * @return 返回处理结果。
     */
    @PostMapping("/report/{sessionId}/export-pdf")
    public ResponseEntity<?> exportReportPdf(@PathVariable String sessionId, HttpServletRequest httpRequest) {
        return exportReport(sessionId, "pdf", httpRequest);
    }

    /**
     * 从 DB conversation 表读章节消息拼报告 markdown（章节标题 + 正文，按章节号排序）。 
     *
     * @param sessionId 会话ID。
     * @return 返回构建报告Markdown的结果。
     */
    private java.util.Optional<String> buildReportMarkdown(String sessionId) {
        // 章节标题从当前会话绑定的 agent def 取（场景自洽），不再用硬编码投价报告 map
        Map<Integer, String> chapterTitles = resolveChapterTitles(sessionId);
        // 从 DB conversation 表读章节消息拼报告（按章节号排序，不受写入顺序影响）
        List<Map<String, Object>> msgs = conversationService.getMessages(sessionId);
        // 按章节号排序（chapter_ch1..ch7），加章节标题
        record ChapterPart(int num, String label, String content) {}
        List<ChapterPart> parts = new ArrayList<>();
        for (var msg : msgs) {
            if (msg.get("phase") instanceof String phase
                    && msg.get("content") instanceof String content
                    && phase.startsWith("chapter_ch") && !content.isBlank()) {
                int num = extractChapterNum(phase);
                String label = chapterTitles.getOrDefault(num, "第" + num + "章");
                parts.add(new ChapterPart(num, label, content));
            }
        }
        parts.sort(java.util.Comparator.comparingInt(ChapterPart::num));
        StringBuilder reportBuilder = new StringBuilder();
        java.util.Set<Integer> chapterNums = new java.util.LinkedHashSet<>();
        for (var p : parts) {
            chapterNums.add(p.num);
            // 章节标题带显式锚点 id（{#chN}）：正文跨章互引 [第X章](#chN) 靠它跳转。
            // 不能靠引擎自动生成 id——标题含全角括号（如「全面金融解决方案（融资）」）时
            // Pandoc 去标点、flexmark 不去，两端 id 会对不上。
            reportBuilder.append("# ").append(p.label != null ? p.label : ("第" + p.num + "章"))
                .append(" {#ch").append(p.num).append("}")
                .append("\n\n").append(p.content).append("\n\n");
        }
        String markdown = reportBuilder.toString();
        if (markdown.isBlank()) {
            Object reportObj = sessionManager.getContext(sessionId, "previous_agent_output").orElse(null);
            if (reportObj != null) {
                markdown = reportObj.toString();
            }
        }
        if (markdown.isBlank()) {
            return java.util.Optional.empty();
        }
        // 合规产物去污染：章节正文落库时嵌有生成期 [cite:db:...] 等内部渲染标记（前端
        // CitationMarkdown 渲染时消化，导出面无该层，原样拼进会带字面标记）。
        // 值文本在标记前、不在区间内，剥标不伤正文。与 ReportBubble 兜底剥标同口径。
        // [ivr_xxx]/[uuid] 是同族旧格式内联标记（前端 toCiteId 归一为 kb 源），导出面同样无
        // 消费层——不剥会在交付件里裸显；kb 解析器接入后迁到 ReportSourceAppendix 扫描面。
        markdown = markdown.replaceAll("\\[cite:(?:db|kb|web|api):[^\\]]*\\]", "");
        markdown = markdown.replaceAll("\\[(?:ivr_[A-Za-z0-9_-]{1,64}|[0-9a-fA-F-]{36})\\]", "");
        // 导出面成文（2026-10-08）：[来源：X] 注记 → 正文上标角标/跨章内链 + 文末参考文献清单。
        // 链接就写在注记里（实测 154/221 自带 URL），不需要标签模糊匹配；清单标题按 URL 到
        // 会话溯源池精确取（让读者看得懂链接是什么）。
        markdown = ReportSourceAppendix.append(markdown, chapterNums, sessionId);
        return java.util.Optional.of(markdown);
    }

    /**
     * 沿 cause 链找第一条带"未检索到知识库"语义的异常消息，找不到返回 null。 
     *
     * @param e 异常。
     * @return 返回处理结果。
     */
    private static java.util.Optional<String> extractRootMessage(Throwable e) {
        Throwable t = e;
        while (t != null) {
            String m = t.getMessage();
            if (t instanceof IllegalStateException && m != null && m.contains("未检索到知识库内容")) {
                return java.util.Optional.of(m);
            }
            t = t.getCause();
        }
        return java.util.Optional.empty();
    }

    /**
     * 平台无可用模型 → 用户友好提示（!328 友好化）：沿 cause 链识别「无可用模型」特征
     * （调用点自检抛的「平台无可用 xxx」/ 旧 LlmClient 抛的「未解析到 apiKey」等），命中返回
     * 面向用户的可操作文案；非模型类异常返回 null，调用方走原逻辑。
     * 
     * <p>文案区分配置主体：
     * <ul>
     *   <li>写作模型：用户可自配（M3 BYOK「我的模型」自建 + 写作模型卡选用）→ 引导用户自己添加，
     *       不叫"联系管理员"；仅当想用平台共享模型才需管理员启用</li>
     *   <li>对话模型：仅管理员可配（路由表 conversation 绑定）→ 引导联系管理员</li>
     * </ul>
     * 解决：平台全禁时用户面此前收到技术报错（NPE 文本 /「路由异常:模型路由未解析…」）或吞成
     * 闲聊/转人工，普通用户看不懂。
     *
     * @param e 异常。
     * @param what 参数 what。
     * @return 返回处理结果。
     */
    private static java.util.Optional<String> modelUnavailableFriendly(Throwable e, String what) {
        Throwable t = e;
        while (t != null) {
            String m = t.getMessage();
            if (m != null && (m.contains("无可用") || m.contains("未解析到 apiKey")
                    || m.contains("无可用模型配置") || m.contains("无法构造 LLM"))) {
                if (what != null && what.contains("写作")) {
                    return java.util.Optional.of("当前没有可用的写作模型。可到「我的模型」添加一个自己的模型，"
                            + "并在写作框旁的模型卡中选用；若使用平台共享模型，需管理员在「模型配置」启用后再试。");
                }
                return java.util.Optional.of("平台当前没有启用的对话模型，暂时无法使用。请联系管理员在后台「模型配置」启用并绑定「对话模型」后再试。");
            }
            t = t.getCause();
        }
        return java.util.Optional.empty();
    }

    /**
     * 章节进度轮询线程：在 runner.run() 阻塞期间，每 500ms 读 ProgressLogger 的章节状态/正文，
     * diff 变化后转成 chapter_chN phase SSE 事件发给前端（逐章正文边出 + 章节状态条）。
     * 返回的线程在 run() 结束后由调用方 interrupt。
     */

    /**
     * 按节 diff（2026-09-22 前端按节渲染，sectionsAware 会话的轮询正文分支）：整章缓冲按标题
     * 切分（{@code SectionBlocks.splitByHeadings}，schema 无关）逐节对账，发 chapter_section
     * 命名事件（signal=delta）。节粒度规则（与按章 diff 同目标：防 sink 直推与轮询重复）：
     * <ol>
     *   <li>streamedSectLen ≥ 节长：按节流式已接管并追平（save 伪流式/受理 set 入队口径记账）——
     *       登记已发基线，后续缓冲变化走前缀 diff，不重发；</li>
     *   <li>0 &lt; streamedSectLen &lt; 节长：伪流式在途，轮询不插手（防与队列未推块重叠乱序）；</li>
     *   <li>无流式接管：与已发基线比对——首见节=整节 delta（模型未调 save_section 时轮询兜底，
     *       节号定位使内容直接出现在正确位置）；前缀扩展=推增量尾巴；非前缀扩展（中间态被改写/
     *       变短）=本轮跳过，终稿按节 set 校正（防中间态来回跳变）。</li>
     * </ol>
     *
     * @param req 按节 diff 上下文（发射器、章节、正文与已发基线）。
     * @return 返回处理结果。
     */
    private long emitSectionDiff(SectionDiffContext req) {
        java.util.Map<String, String> sections =
            com.openjiuwen.mvp.runtime.structure.SectionBlocks.splitByHeadings(req.content());
        if (sections.isEmpty()) {
            return 0;
        }
        java.util.Map<String, String> sent =
            req.sentSectionTexts().computeIfAbsent(req.chapterNum(), k -> new java.util.LinkedHashMap<>());
        long fails = 0L;
        for (java.util.Map.Entry<String, String> e : sections.entrySet()) {
            String sid = e.getKey();
            String text = e.getValue();
            if (text == null || text.isEmpty()) {
                continue;
            }
            int streamed = req.isIgnoreStreamedLen() ? 0
                : ProgressLogger.getStreamedSectionLen(req.sessionId(), req.chapterNum(), sid);
            String prev = sent.get(sid);
            if (streamed >= text.length()) {
                sent.putIfAbsent(sid, text);
                continue;
            }
            if (streamed > 0) {
                continue; // 伪流式在途
            }
            String delta;
            if (prev == null) {
                delta = text;                       // 首见节：整节补齐
            } else if (text.startsWith(prev)) {
                delta = text.substring(prev.length());  // 前缀扩展：增量尾巴
                if (delta.isEmpty()) {
                    continue;
                }
            } else {
                continue;                            // 中间态改写：跳过等终稿 set
            }
            long f = safeSendSectionEvent(req.emitter(), req.chapterNum(), sid, delta, "delta");
            fails += f;
            if (f == 0) {
                sent.put(sid, text);
            }
        }
        return fails;
    }

    /**
     * 按节 diff 上下文（参数对象，用于收敛方法参数个数）。
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @param chapterNum 章节编号。
     * @param content 整章正文。
     * @param sentSectionTexts 各章已发送的节文本基线。
     * @param isIgnoreStreamedLen 忽略已流式长度（重订阅模式）。
     */
    private record SectionDiffContext(SseEmitter emitter, String sessionId, int chapterNum, String content,
            Map<Integer, java.util.Map<String, String>> sentSectionTexts, boolean isIgnoreStreamedLen) {
    }

    private ChapterPolling startChapterProgressPolling(SseEmitter emitter,
            java.util.concurrent.atomic.AtomicBoolean stopFlag, String sessionId) {
        return startChapterProgressPolling(emitter, stopFlag, sessionId, false, false);
    }

    /**
     * 章进度轮询桥（开发计划 P3-顺序5；§10.3 事件契约）。
     *
     * @param isIgnoreStreamedLen 重订阅模式=true：忽略 sink 的 streamedLen 记账（重订阅无活跃 sink，
     *        旧 sink 绑死断连 emitter 仍调 addStreamedLen 会虚高致 poll 漏推增量）。
     *        false=正常模式，sent 取 sentLen 与 streamedLen 较大者防 sink 直推与 poll 重复。
     * @param isSectionsAware 前端按节渲染（2026-09-22，?sections=1 协商）：正文 diff 走按节分支
     *        （chapter_section 命名事件带节号），legacy chapter_chN 正文 diff 对该 emitter 下线。
     * @param emitter 发射器。
     * @param stopFlag 停止标志。
     * @param sessionId 会话ID。
     * @return 章进度轮询句柄（try-with-resources 收口）。
     */
    private ChapterPolling startChapterProgressPolling(SseEmitter emitter,
            java.util.concurrent.atomic.AtomicBoolean stopFlag, String sessionId, boolean isIgnoreStreamedLen) {
        return startChapterProgressPolling(emitter, stopFlag, sessionId, isIgnoreStreamedLen, false);
    }

    /**
     * 章进度轮询任务（G.CON.12：显式单线程 ThreadPoolExecutor；G.CON.10：close 收口用 latch 有界等待
     * 替代 interrupt+join——任务体 finally countDown，置停后循环头复查即退）。
     *
     * @param emitter 发射器。
     * @param stopFlag 停止标志。
     * @param sessionId 会话ID。
     * @param isIgnoreStreamedLen 重订阅模式忽略 sink 记账。
     * @param isSectionsAware 前端按节渲染。
     * @return 章进度轮询句柄（try-with-resources 收口）。
     */
    private ChapterPolling startChapterProgressPolling(SseEmitter emitter,
            java.util.concurrent.atomic.AtomicBoolean stopFlag, String sessionId, boolean isIgnoreStreamedLen,
            boolean isSectionsAware) {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), r -> {
                    Thread t = new Thread(r, "chapter-progress-poll");
                    t.setDaemon(true);
                    t.setUncaughtExceptionHandler((thread, throwable) ->
                            log.error("Chapter progress polling thread {} terminated", thread.getName(), throwable));
                    return t;
                });
        exec.allowCoreThreadTimeOut(true); // 空闲 worker 超时自回收（close 之外的异常路径兜底）
        CountDownLatch exited = new CountDownLatch(1);
        exec.execute(() -> {
            try {
                runChapterPollLoop(emitter, stopFlag, sessionId, isIgnoreStreamedLen, isSectionsAware);
            } finally {
                exited.countDown(); // close() 的有界等待依赖此信号（G.CON.10：latch 替代 interrupt+join）
            }
        });
        return new ChapterPolling(exec, stopFlag, exited);
    }

    /**
     * 章进度轮询体（原线程体原样搬移）：首睡 500ms → 循环推送全局阶段/章节正文 diff/章节信号，
     * 每轮 500ms 退避；stopFlag 置位后循环头复查即自然退出。
     *
     * @param emitter 发射器。
     * @param stopFlag 停止标志。
     * @param sessionId 会话ID。
     * @param isIgnoreStreamedLen 重订阅模式忽略 sink 记账。
     * @param isSectionsAware 前端按节渲染。
     */
    private void runChapterPollLoop(SseEmitter emitter, java.util.concurrent.atomic.AtomicBoolean stopFlag,
            String sessionId, boolean isIgnoreStreamedLen, boolean isSectionsAware) {
        // 轮询推送记账（章正文/节/完成/待重写/检索 seq 等）：统一收敛到 PollState，
        // 避免线程体长距离局部变量（G.DCL.02），也便于按会话只读快照排查。
        PollState st = new PollState();
        try {
            // 等 ReportRunner.init() 先执行（run 第一行才初始化 ProgressLogger）
            Thread.sleep(500);
        } catch (InterruptedException e) {
            return;
        }
        while (!stopFlag.get() && !Thread.currentThread().isInterrupted()) {
            // 全局阶段（retrieve/assemble 等）—— 独立 try，getState 偶发 CME 不影响章节正文下发
            GlobalPhaseState global = pollGlobalPhase(emitter, sessionId, st);
            String statePhase = global.phase();
            List<Map<String, Object>> chapters = global.chapters();

            // 章节正文 diff —— ConcurrentHashMap 快照，独立 try，即使上面getState 抛也不影响正文下发
            pollChapterContents(emitter, sessionId, isIgnoreStreamedLen, isSectionsAware, st);

            // 章节状态信号：每个阶段切换时发 progress_chN（大纲→写作→完成），前端右栏逐章显示
            pollChapterSignals(emitter, sessionId, chapters, isIgnoreStreamedLen, st);

            // 每 30s 打一次进度摘要（已下发章节数 / 累计失败次数），便于排查"前台无内容"
            logProgressSummaryIfDue(statePhase, sessionId, st);

            // 思考流补尾落库（2026-10-13）：sink 只往内存缓冲追加，这里每 tick 落一次——
            // 本线程是唯一写者，避免与章节 upsert 并发读-改-写互相覆盖；无新增时是 no-op。
            flushThinking(sessionId);

            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
        log.info("chapter-poll: exit (sentChapters={}, sendFailures={})", st.sentLen.size(), st.sendFailures);
    }

    /**
     * 读取并下发全局阶段（retrieve/assemble 等），独立 try：{@code getState} 偶发 CME 不影响章节正文下发。
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @param st 轮询记账状态。
     * @return 本轮全局阶段与章节列表快照。
     */
    private GlobalPhaseState pollGlobalPhase(SseEmitter emitter, String sessionId, PollState st) {
        String statePhase = "";
        List<Map<String, Object>> chapters = null;
        try {
            Map<String, Object> state = ProgressLogger.getState(sessionId);
            statePhase = String.valueOf(state.getOrDefault("phase", ""));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> chs = (List<Map<String, Object>>) state.get("chapters");
            chapters = chs;
            if (!statePhase.isEmpty() && !statePhase.equals(st.lastPhase)) {
                st.lastPhase = statePhase;
                st.sendFailures += safeSendToken(emitter, "progress", phaseProgressText(statePhase), null);
            }
        } catch (IllegalStateException | IllegalArgumentException ignored) {
            // 边界兜底：轮询桥读 ProgressLogger，混合多类操作，ProgressLogger 偶发并发异常，跳过本轮状态读取
        }
        return new GlobalPhaseState(statePhase, chapters);
    }

    /**
     * 全局阶段文案映射。
     *
     * @param statePhase 阶段标识。
     * @return 中文文案（未知阶段原样返回）。
     */
    private static String phaseProgressText(String statePhase) {
        return switch (statePhase) {
            case "retrieve" -> "检索数据…";
            case "writing" -> "写作中…";
            case "assemble" -> "组装报告…";
            default -> statePhase;
        };
    }

    /**
     * 章节正文 diff 下发：ConcurrentHashMap 快照，独立 try，即使全局阶段读取抛也不影响正文下发。
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @param isIgnoreStreamedLen 重订阅模式是否忽略 sink 记账。
     * @param isSectionsAware 前端是否按节渲染。
     * @param st 轮询记账状态。
     */
    private void pollChapterContents(SseEmitter emitter, String sessionId, boolean isIgnoreStreamedLen,
            boolean isSectionsAware, PollState st) {
        try {
            Map<String, String> contents = ProgressLogger.getChapterContents(sessionId);
            for (Map.Entry<String, String> e : contents.entrySet()) {
                String chapterName = e.getKey();
                int n = parseChapterNumber(chapterName);
                if (n <= 0) {
                    continue;
                }
                if (isSectionsAware) {
                    // 按节 diff（2026-09-22 前端按节渲染）：整章缓冲按标题切分逐节对账，
                    // 增量走 chapter_section 命名事件（delta 语义），legacy chapter_chN 不发。
                    st.sendFailures += emitSectionDiff(new SectionDiffContext(emitter, sessionId, n, e.getValue(),
                            st.sentSectionTexts, isIgnoreStreamedLen));
                    continue;
                }
                emitChapterDelta(emitter, new ChapterDeltaCtx(sessionId, n, chapterName, e.getValue(),
                        isIgnoreStreamedLen), st);
            }
        } catch (IllegalStateException | IllegalArgumentException ignored) {
            // 边界兜底：轮询桥读 ProgressLogger，混合多类操作
        }
    }

    /**
     * 下发单章正文增量（仅新增尾部），前端 useStreamAccumulator 按 phase 追加。
     *
     * @param emitter 发射器。
     * @param ctx 章正文增量上下文（参数对象）。
     * @param st 轮询记账状态。
     */
    private void emitChapterDelta(SseEmitter emitter, ChapterDeltaCtx ctx, PollState st) {
        // sent 取"已轮询推送"与"sink 流式已推送"的较大者：
        // sink 段落流式已推完的章，streamedLen==content.length()，这里 content.length()>sent 为 false → 不重发，
        // 防 sink 直推与轮询 diff 重复推送同一章正文（章末 chapterContentReady 后整章就绪最易重复）。
        // 重订阅模式（ignoreStreamedLen）跳过 sink 记账——旧 sink 绑死断连 emitter 仍 addStreamedLen 会虚高，
        // 重订阅无活跃 sink，poll 自行用 sentLen 驱动 diff。
        int streamLen = ctx.isIgnoreStreamedLen() ? 0
            : ProgressLogger.getStreamedLen(ctx.sessionId(), ctx.n());
        int sent = Math.max(st.sentLen.getOrDefault(ctx.chapterName(), 0), streamLen);
        if (ctx.content().length() <= sent) {
            return;
        }
        String delta = ctx.content().substring(sent);
        long fails = safeSendToken(emitter, "chapter_ch" + ctx.n(), delta, null);
        st.sendFailures += fails;
        if (fails == 0) {
            st.sentLen.put(ctx.chapterName(), ctx.content().length());
        }
    }

    /**
     * 章节状态信号下发：逐章发 progress_chN（大纲→写作→完成）、完成/待重写/检索卡片事件。
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @param chapters 章节列表快照（可为 null）。
     * @param isIgnoreStreamedLen 重订阅模式是否忽略 sink 记账。
     * @param st 轮询记账状态。
     */
    private void pollChapterSignals(SseEmitter emitter, String sessionId, List<Map<String, Object>> chapters,
            boolean isIgnoreStreamedLen, PollState st) {
        if (chapters == null) {
            return;
        }
        for (Map.Entry<String, Map<String, Object>> ce : new java.util.ArrayList<>(contentsOf(chapters))) {
            pollOneChapterSignal(emitter, sessionId, ce.getValue(), isIgnoreStreamedLen, st);
        }
    }

    /**
     * 单章状态信号下发（大纲/阶段/完成/待重写/检索事件）。
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @param ch 章节快照。
     * @param isIgnoreStreamedLen 重订阅模式是否忽略 sink 记账。
     * @param st 轮询记账状态。
     */
    private void pollOneChapterSignal(SseEmitter emitter, String sessionId, Map<String, Object> ch,
            boolean isIgnoreStreamedLen, PollState st) {
        String name = String.valueOf(ch.get("name"));
        String status = String.valueOf(ch.get("status"));
        int n = parseChapterNumber(name);
        // 公共检索伪章（2026-09-23 回转⑧拍板）：ProgressSession index=0/name="公共检索"
        // 条目只发 retrieval_ch0 卡片流，跳过 outline/progress/chapter/done/stale
        // （它不是章，无阶段/完成/大纲语义）。名称与 mvp ReportAgentFactory 侧约定一致。
        boolean isCommonEntry = n <= 0
            && Integer.valueOf(0).equals(ch.get("index"))
            && COMMON_RETRIEVAL_CHAPTER_NAME.equals(name);
        if (n <= 0 && !isCommonEntry) {
            return;
        }
        ChapterSignalCtx ctx = new ChapterSignalCtx(n, name, status, isCommonEntry, ch);
        finalizeCommonRetrievalCard(emitter, ctx, st);
        emitChapterOutline(emitter, ctx, st);
        emitChapterPhase(emitter, ctx, st);
        emitChapterDone(emitter, sessionId, ctx, st);
        emitChapterStale(emitter, ctx, st);
        pollRetrievalEvents(emitter, ctx, isIgnoreStreamedLen, st);
    }

    /**
     * 检索卡收口（2026-09-23 转圈根因）：检索 phase 属前端 WRITING_FAMILY（同族 phase 互不关闭）且检索 token
     * 恒 phaseEvent=null → retrieval_chN 的 streaming 永真 = 检索记录卡写完仍转圈。公共检索卡在 status=done 或
     * 转入真实章节写作时补发 retrieval_ch0 done（仅对已开过卡流的会话，sentRetrievalSeq 门控）。
     *
     * @param emitter 发射器。
     * @param ctx 章状态信号上下文（参数对象）。
     * @param st 轮询记账状态。
     */
    private void finalizeCommonRetrievalCard(SseEmitter emitter, ChapterSignalCtx ctx, PollState st) {
        if (Boolean.TRUE.equals(st.sentDone.get(COMMON_RETRIEVAL_CHAPTER_NAME))
                || !st.sentRetrievalSeq.containsKey(COMMON_RETRIEVAL_CHAPTER_NAME)) {
            return;
        }
        boolean isDue = (ctx.isCommonEntry() && "done".equals(ctx.status()))
            || (!ctx.isCommonEntry() && ctx.n() > 0 && !"pending".equals(ctx.status())
                && !"stale".equals(ctx.status()));
        if (!isDue) {
            return;
        }
        st.sendFailures += safeSendToken(emitter, "retrieval_ch0", "", "done");
        st.sentDone.put(COMMON_RETRIEVAL_CHAPTER_NAME, true);
        log.info("chapter-poll: retrieval_ch0 done (common retrieval card finalized, status={})", ctx.status());
    }

    /**
     * 子节标题下发：outline 生成后推送给前端大纲 rail（内容变化才重发）。
     *
     * @param emitter 发射器。
     * @param ctx 章状态信号上下文（参数对象）。
     * @param st 轮询记账状态。
     */
    @SuppressWarnings("unchecked")
    private void emitChapterOutline(SseEmitter emitter, ChapterSignalCtx ctx, PollState st) {
        List<String> subSections = (List<String>) ctx.ch().get("subSections");
        if (ctx.isCommonEntry() || subSections == null || subSections.isEmpty()
                || subSections.equals(st.sentSubSections.get(ctx.name()))) {
            return;
        }
        st.sendFailures += safeSendToken(emitter, "chapter_outline_ch" + ctx.n(),
            String.join("\n", subSections), null);
        st.sentSubSections.put(ctx.name(), new ArrayList<>(subSections));
        log.info("chapter-poll: chapter_outline_ch{} subs={}", ctx.n(), subSections);
    }

    /**
     * 阶段切换时发 progress_chN（每个阶段发一次，用 sentWritingPhase 去重）。
     *
     * @param emitter 发射器。
     * @param ctx 章状态信号上下文（参数对象）。
     * @param st 轮询记账状态。
     */
    private void emitChapterPhase(SseEmitter emitter, ChapterSignalCtx ctx, PollState st) {
        String prevPhase = st.sentWritingPhase.get(ctx.name());
        if (ctx.isCommonEntry() || ctx.status().equals(prevPhase) || "pending".equals(ctx.status())) {
            return;
        }
        // 左栏 chapter_chN 占位（stale 不占位——它不写，走 stale 标记）
        if (prevPhase == null && !"stale".equals(ctx.status())) {
            st.sendFailures += safeSendToken(emitter, "chapter_ch" + ctx.n(), "", null);
        }
        // 右栏进度气泡：按阶段发不同文本
        String phaseText = switch (ctx.status()) {
            case "retrieve" -> "\n正在检索数据";
            case "outline" -> "\n正在生成大纲";
            case "writing" -> "\n正在撰写内容";
            case "stale" -> "\n待重写";
            default -> "\n正在撰写";
        };
        st.sendFailures += safeSendToken(emitter, "progress_ch" + ctx.n(), phaseText, null);
        st.sentWritingPhase.put(ctx.name(), ctx.status());
    }

    /**
     * 完成信号：chapter_chN 带 phase_event=done（前端逐章打勾），同时 progress_chN done（气泡打勾+字数）。
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @param ctx 章状态信号上下文（参数对象）。
     * @param st 轮询记账状态。
     */
    private void emitChapterDone(SseEmitter emitter, String sessionId, ChapterSignalCtx ctx, PollState st) {
        if (ctx.isCommonEntry() || !"done".equals(ctx.status())
                || Boolean.TRUE.equals(st.sentDone.get(ctx.name()))) {
            return;
        }
        st.sendFailures += safeSendToken(emitter, "chapter_ch" + ctx.n(), "", "done");
        int wc = chapterWordCount(sessionId, ctx.name());
        String doneText = "\n已完成";
        if (wc > 0) {
            doneText += " " + wc + " 字";
        }
        st.sendFailures += safeSendToken(emitter, "progress_ch" + ctx.n(), doneText, "done");
        // 检索卡收口（同上）：章完成时给已开过卡的 retrieval_chN 补发 done，
        // 前端 buf.closed 收到 phase_event=done → 卡片 streaming=false → 停转打勾。
        if (st.sentRetrievalSeq.containsKey(ctx.name())) {
            st.sendFailures += safeSendToken(emitter, "retrieval_ch" + ctx.n(), "", "done");
            log.info("chapter-poll: retrieval_ch{} done (retrieval card finalized)", ctx.n());
        }
        st.sentDone.put(ctx.name(), true);
        log.info("chapter-poll: chapter_ch{} done ({} chars), sentDone now={}", ctx.n(), wc, st.sentDone.keySet());
    }

    /**
     * 读取本章字数（读取失败返回 0，边界兜底）。
     *
     * @param sessionId 会话ID。
     * @param name 章名。
     * @return 正文字数。
     */
    private static int chapterWordCount(String sessionId, String name) {
        try {
            String chContent = ProgressLogger.getChapterContents(sessionId).get(name);
            return chContent != null ? chContent.length() : 0;
        } catch (IllegalStateException | IllegalArgumentException ignored) {
            // 边界兜底：轮询桥读 ProgressLogger，混合多类操作
            return 0;
        }
    }

    /**
     * 重写轮"待重写"信号（2026-09-09）：status=stale（上一轮完成、本轮还没轮到）→ 发 chapter_chN
     * phase_event=stale（前端据此把该章从绿✓降为灰"待重写"，不碰正文内容）。
     *
     * @param emitter 发射器。
     * @param ctx 章状态信号上下文（参数对象）。
     * @param st 轮询记账状态。
     */
    private void emitChapterStale(SseEmitter emitter, ChapterSignalCtx ctx, PollState st) {
        if (ctx.isCommonEntry() || !"stale".equals(ctx.status())
                || Boolean.TRUE.equals(st.sentStale.get(ctx.name()))) {
            return;
        }
        st.sendFailures += safeSendToken(emitter, "chapter_ch" + ctx.n(), "", "stale");
        st.sendFailures += safeSendToken(emitter, "progress_ch" + ctx.n(), "\n待重写", "stale");
        st.sentStale.put(ctx.name(), true);
        log.info("chapter-poll: chapter_ch{} stale (pending rewrite)", ctx.n());
    }

    /**
     * 检索过程卡片流（retrieval-visibility 方案 §5-B5）：检索事件差量推送。每个 event 一个 token
     * （NDJSON 单行 JSON，phase=retrieval_chN）；重订阅首见该章先补发缓冲最近 ≤20 条，此后按 seq 续推。
     *
     * @param emitter 发射器。
     * @param ctx 章状态信号上下文（参数对象）。
     * @param isIgnoreStreamedLen 重订阅模式是否忽略 sink 记账。
     * @param st 轮询记账状态。
     */
    @SuppressWarnings("unchecked")
    private void pollRetrievalEvents(SseEmitter emitter, ChapterSignalCtx ctx, boolean isIgnoreStreamedLen,
            PollState st) {
        List<Map<String, Object>> retrievals = (List<Map<String, Object>>) ctx.ch().get("retrievals");
        if (retrievals == null || retrievals.isEmpty()) {
            return;
        }
        if (isIgnoreStreamedLen && !st.sentRetrievalSeq.containsKey(ctx.name())) {
            replayRecentRetrievals(emitter, ctx.n(), ctx.name(), retrievals, st);
            return;
        }
        for (Map<String, Object> ev : retrievals) {
            if (!sendRetrievalEvent(emitter, ctx.n(), ctx.name(), ev, st)) {
                break;  // 保序：失败即停本轮，下个 tick 从断点按 seq 重发（至多重复不倒序）
            }
        }
    }

    /**
     * 重订阅首见补发：缓冲最近 ≤20 条，随后把已推 seq 推进到最新。
     *
     * @param emitter 发射器。
     * @param n 章号。
     * @param name 章名。
     * @param retrievals 检索事件列表。
     * @param st 轮询记账状态。
     */
    private void replayRecentRetrievals(SseEmitter emitter, int n, String name,
            List<Map<String, Object>> retrievals, PollState st) {
        int size = retrievals.size();
        int from = Math.max(0, size - 20);
        for (int i = from; i < size; i++) {
            try {
                // 尾部 \n 必须：前端累积器直接拼接 token，无换行则相邻事件粘成
                // {...}{...} 单行，JSON.parse 整体失败 → 卡片空白（!589 实锤修复）
                safeSendToken(emitter, "retrieval_ch" + n, mapper.writeValueAsString(retrievals.get(i)) + "\n", null);
            } catch (IOException | IllegalStateException ignored) {
                // 边界兜底：检索事件序列化与 SSE 推送混合
            }
        }
        Object lastSeq = retrievals.get(size - 1).get("seq");
        long sent = lastSeq instanceof Number num ? num.longValue() : 0L;
        st.sentRetrievalSeq.put(name, sent);
    }

    /**
     * 推送单条检索事件（seq 去重）。
     *
     * @param emitter 发射器。
     * @param n 章号。
     * @param name 章名。
     * @param ev 检索事件。
     * @param st 轮询记账状态。
     * @return 是否可继续下发下一条（推送失败返回 false）。
     */
    private boolean sendRetrievalEvent(SseEmitter emitter, int n, String name, Map<String, Object> ev,
            PollState st) {
        long sent = st.sentRetrievalSeq.getOrDefault(name, 0L);
        Object seqObj = ev.get("seq");
        long seq = seqObj instanceof Number num ? num.longValue() : 0L;
        if (seq <= sent) {
            return true;
        }
        String json;
        try {
            json = mapper.writeValueAsString(ev) + "\n";
        } catch (JsonProcessingException e) {
            return true;
        }
        long fails = safeSendToken(emitter, "retrieval_ch" + n, json, null);
        if (fails > 0) {
            return false;
        }
        if (sent == 0) {
            log.info("chapter-poll: retrieval_ch{} first event sent (seq={}, tool={})", n, seq, ev.get("tool"));
        }
        st.sentRetrievalSeq.put(name, seq);
        return true;
    }

    /**
     * 每 30s 打一次进度摘要（已下发章节数 / 累计失败次数），便于排查"前台无内容"。
     *
     * @param statePhase 本轮全局阶段。
     * @param sessionId 会话ID。
     * @param st 轮询记账状态。
     */
    private static void logProgressSummaryIfDue(String statePhase, String sessionId, PollState st) {
        long now = System.currentTimeMillis();
        if (now - st.lastLogMs > 30_000) {
            st.lastLogMs = now;
            log.info("chapter-poll: sentChapters={}, sendFailures={}, phase={}, contents={}",
                st.sentLen.size(), st.sendFailures, statePhase, ProgressLogger.getChapterContents(sessionId).size());
        }
    }

    /**
     * 章状态信号上下文（参数对象，用于收敛信号下发方法参数个数）。
     *
     * @param n 章号。
     * @param name 章名。
     * @param status 章状态。
     * @param isCommonEntry 是否公共检索伪章。
     * @param ch 章节快照。
     */
    private record ChapterSignalCtx(int n, String name, String status, boolean isCommonEntry,
            Map<String, Object> ch) {
    }

    /**
     * 章正文增量上下文（参数对象，用于收敛正文 diff 下发方法参数个数）。
     *
     * @param sessionId 会话ID。
     * @param n 章号。
     * @param chapterName 章名。
     * @param content 章正文快照。
     * @param isIgnoreStreamedLen 重订阅模式是否忽略 sink 记账。
     */
    private record ChapterDeltaCtx(String sessionId, int n, String chapterName, String content,
            boolean isIgnoreStreamedLen) {
    }

    /**
     * 章进度轮询全局阶段快照。
     *
     * @param phase 全局阶段标识。
     * @param chapters 章节列表快照（可为 null）。
     */
    private record GlobalPhaseState(String phase, List<Map<String, Object>> chapters) {
    }

    /**
     * 章进度轮询句柄：close 时置停止标志、latch 有界等待（≤2s）轮询任务退出，再优雅回收线程池
     * （try-with-resources 收口；G.CON.10：CountDownLatch 替代 interrupt+join——任务体 finally countDown，
     * 置停后循环头复查即退 ≤0.5s，等待恒有界，不存在无限阻塞）。
     */
    private static final class ChapterPolling implements AutoCloseable {
        private final ExecutorService exec;
        private final java.util.concurrent.atomic.AtomicBoolean stopFlag;
        private final CountDownLatch exited;

        ChapterPolling(ExecutorService exec, java.util.concurrent.atomic.AtomicBoolean stopFlag,
                CountDownLatch exited) {
            this.exec = exec;
            this.stopFlag = stopFlag;
            this.exited = exited;
        }

        @Override
        public void close() {
            stopFlag.set(true);
            try {
                // 有界等待轮询任务退出（任务体 finally countDown）：≤2s，与原 join(2000) 同上限，
                // 确保 close 后轮询任务不再与主线程并发 send（超时=任务卡死，与原 join 超时同病象）。
                exited.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                log.debug("ChapterPolling close: interrupted while awaiting polling task exit");
            }
            exec.shutdown(); // G.CON.12：优雅回收线程池（不中断在跑任务）
        }
    }

    private ChapterPolling startChapterPolling(SseEmitter emitter,
            java.util.concurrent.atomic.AtomicBoolean stopFlag, String sessionId, boolean isIgnoreStreamedLen) {
        return startChapterProgressPolling(emitter, stopFlag, sessionId, isIgnoreStreamedLen);
    }

    private ChapterPolling startChapterPolling(SseEmitter emitter,
            java.util.concurrent.atomic.AtomicBoolean stopFlag, String sessionId, boolean isIgnoreStreamedLen,
            boolean isSectionsAware) {
        return startChapterProgressPolling(emitter, stopFlag, sessionId, isIgnoreStreamedLen, isSectionsAware);
    }

    /** 章进度轮询推送记账：单线程写者，跨 tick 保留。 */
    private static final class PollState {
        private final Map<String, Integer> sentLen = new LinkedHashMap<>();
        private final Map<Integer, Map<String, String>> sentSectionTexts = new LinkedHashMap<>();
        private final Map<String, Boolean> sentDone = new LinkedHashMap<>();
        private final Map<String, Boolean> sentStale = new LinkedHashMap<>();
        private final Map<String, String> sentWritingPhase = new LinkedHashMap<>();
        private final Map<String, List<String>> sentSubSections = new LinkedHashMap<>();
        private final Map<String, Long> sentRetrievalSeq = new LinkedHashMap<>();
        private String lastPhase;
        private long sendFailures;
        private long lastLogMs;
    }

    /**
     * 把 List 包装成可遍历的 entry 列表（避免直接遍历并发 list 抛 CME）。 
     *
     * @param list 列表。
     * @return 返回处理结果。
     */
    private static List<Map.Entry<String, Map<String, Object>>> contentsOf(List<Map<String, Object>> list) {
        List<Map.Entry<String, Map<String, Object>>> out = new java.util.ArrayList<>();
        for (Map<String, Object> m : list) {
            String name = String.valueOf(m.get("name"));
            out.add(new java.util.AbstractMap.SimpleEntry<>(name, m));
        }
        return out;
    }
    // ===================== 思考流落库（2026-10-13） =====================

    /**
     * 累积思考增量（内存）。真正落库由 {@link #flushThinking} 承担——**只由每会话的章进度轮询线程调**，
     * 保证同一会话同时只有一个 DB 写者（{@code ConversationService.upsertMessage} 是
     * 读-改-写整个 messages JSON，多写者并发会互相覆盖）。
     * 
     * <p>背景：批3（2026-09-10）思考流只推 SSE 不落库；前端 refreshThread 又是整表替换 messages，
     * DB 版比本地少若干条非持久化消息 → 思考气泡轮末/刷新后消失，且条数差让按下标 key 的气泡本地
     * 展开态错位（2026-10-13 报障）。这里把思考按 phase=thinking 落一条消息（与 chapter_chN 同口径，
     * upsert 幂等），前端重载后思考气泡仍在。
     *
     * @param sessionId 会话ID。
     * @param text 文本。
     */
    private void appendThinking(String sessionId, String text) {
        if (sessionId == null || text == null || text.isEmpty()) {
            return;
        }
        ThinkingBuf tb = thinkingBufs.computeIfAbsent(sessionId, k -> new ThinkingBuf());
        synchronized (tb) {
            tb.text.append(text);
            tb.appended += text.length();
            if (tb.text.length() > THINKING_MAX_CHARS) {
                tb.text.delete(0, tb.text.length() - THINKING_MAX_CHARS);
            }
        }
    }

    /**
     * 把思考缓冲的最新全文落库（未增长则 no-op）。由轮询线程每 500ms 调一次补尾 + 收尾显式调一次。
     *  落库成功才推进记账——写失败时留待下个 tick 重试（轮询线程是唯一写者，天然串行）。
     * 
     *  <p>**每轮一条 thinking 消息**（2026-10-13 用户拍板「每轮的思考过程分开」）：本轮首次落库用
     *  {@code appendMessage} 新建一条，其后本轮内用 {@code upsertLastMessageInPlace} 原地增长；
     *  轮次边界 = 用户消息落库（见 {@link #clearThinking}，与前端 started 事件同口径）。 
     *
     * @param sessionId 会话ID。
     */
    private void flushThinking(String sessionId) {
        if (sessionId == null) {
            return;
        }
        ThinkingBuf tb = thinkingBufs.get(sessionId);
        if (tb == null) {
            return;
        }
        String content;
        long target;
        boolean isFirstOfRound;
        synchronized (tb) {
            if (tb.appended == tb.flushedAppended) {
                return; // 无新增 → 不写库
            }
            content = tb.text.toString();
            target = tb.appended;
            isFirstOfRound = !tb.isMessageStarted;
        }
        if (content.isBlank()) {
            synchronized (tb) {
                tb.flushedAppended = target;
            }
            return;
        }
        try {
            boolean isOk = isFirstOfRound
                ? conversationService.appendMessage(sessionId, "assistant", content, null, "thinking")
                : conversationService.upsertLastMessageInPlace(sessionId, "assistant", content, null, "thinking");
            if (isOk) {
                synchronized (tb) {
                    tb.flushedAppended = target;
                    tb.isMessageStarted = true;
                }
            }
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：思考内容消息落库，失败不阻断主流程
            log.warn("Thinking persist failed session={}: {}", sessionId, e.getMessage());
        }
    }

    /**
     * 新用户轮次：摘掉上一轮的思考缓冲 → 本轮思考起新气泡（下一条 thinking 消息）。
     *  由 {@code ConversationService} 在用户消息落库时回调（用户消息有 8+ 处落库点，逐处挂钩必漏）。 
     *
     * @param sessionId 会话ID。
     */
    private void clearThinking(String sessionId) {
        if (sessionId == null) {
            return;
        }
        thinkingBufs.remove(sessionId);
    }

    /**
     * 安全发送 SSE token 事件（emitter 可能已断开）。
     * 返回本次发送失败次数（0=成功，1=失败）。所有 send 经 synchronized(emitter) 串行化，
     * 防止轮询线程与主线程并发写 SseEmitter 导致流损坏。
     *
     * @param emitter 发射器。
     * @param phase 阶段。
     * @param text 文本。
     * @param phaseEvent 阶段事件。
     * @return 返回处理结果。
     */
    private long safeSendToken(SseEmitter emitter, String phase, String text, String phaseEvent) {
        try {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("text", text == null ? "" : text);
            data.put("phase", phase);
            data.put("phase_event", phaseEvent);
            synchronized (emitter) {
                emitter.send(SseEmitter.event().name("token").data(data));
            }
            return 0;
        } catch (IOException | IllegalStateException e) {
            // 边界兜底：SSE emitter.send，客户端断连/已完成兜底
            // emitter 已断开/已完成——**仅首次记录**避免刷屏（灰度 __YOUR_TENANT_ID__ 实测残留 zombie
            // 线程对死 emitter 刷 3333 条 warn）。弱键 WeakHashMap：emitter 随请求结束被 GC，无泄漏。
            synchronized (DEAD_EMITTERS) {
                if (!DEAD_EMITTERS.containsKey(emitter)) {
                    DEAD_EMITTERS.put(emitter, Boolean.TRUE);
                    log.warn("chapter-poll send failed (emitter already completed, silent afterwards): phase={}, "
                            + "err={}",
                        phase, e.getMessage());
                }
            }
            return 1;
        }
    }

    /**
     * 安全发送 SSE 任意命名事件（串行化，失败仅 warn）。 
     *
     * @param emitter 发射器。
     * @param name 名称。
     * @param dataJson 数据JSON。
     */
    private void safeSend(SseEmitter emitter, String name, String dataJson) {
        try {
            synchronized (emitter) {
                emitter.send(SseEmitter.event().name(name).data(dataJson));
            }
        } catch (IOException | IllegalStateException e) {
            // 边界兜底：SSE emitter.send，客户端断连/已完成兜底
            log.warn("chapter-poll send '{}' failed: {}", name, e.getMessage());
        }
    }

    /**
     * 极简 JSON 字符串转义（避免引入 mapper 依赖）。 
     *
     * @param s 参数 s。
     * @return 返回处理结果。
     */
    private static String jsonEscape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }

    /**
     * chapter_section 事件载荷（2026-09-22 按节渲染协议；text 为 markdown 片段，jsonEscape 保 JSON 单行）。 
     *
     * @param chapterNum 章节编号。
     * @param sectionId 章节ID。
     * @param text 文本。
     * @param signal 信号。
     * @return 返回章节负载的结果。
     */
    private static String sectionPayload(int chapterNum, String sectionId, String text, String signal) {
        return "{\"chapter\":" + chapterNum
            + ",\"sectionId\":\"" + jsonEscape(sectionId)
            + "\",\"text\":\"" + sectionTextEscape(text)
            + "\",\"signal\":\"" + jsonEscape(signal == null ? "" : signal) + "\"}";
    }

    /**
     * 正文片段转义：在 {@link #jsonEscape}（引号/反斜杠/换行/回车）基础上补齐 JSON 禁止的
     * 裸控制字符（\t/\b/\f 及其余 &lt;0x20）——markdown 表格对齐含 Tab 时裸 \t 会让前端
     * JSON.parse 失败（整事件丢弃）。
     *
     * @param s 参数 s。
     * @return 返回处理结果。
     */
    private static String sectionTextEscape(String s) {
        String e = jsonEscape(s);
        if (e.chars().anyMatch(c -> c < 0x20)) {
            StringBuilder sb = new StringBuilder(e.length() + 16);
            for (int i = 0; i < e.length(); i++) {
                char c = e.charAt(i);
                if (c == '\t') {
                    sb.append("\\t");
                } else if (c == '\b') {
                    sb.append("\\b");
                } else if (c == '\f') {
                    sb.append("\\f");
                } else if (c < 0x20) {
                    sb.append(String.format("\\u%04x", (int) c));
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }
        return e;
    }

    /**
     * chapter_section 命名事件发送（带 synchronized + 失败计数）。与 safeSendToken 同样
     * synchronized(emitter)——sink 线程（save 伪流式/受理 set）与轮询线程并发推同一 emitter，
     * SseEmitter.send 非线程安全（quick_actions 的 sendSseEvent 是 fire-and-forget 不计账，
     * 正文推送需要对齐 safeSendToken 的并发语义）。
     *
     * @param emitter 发射器。
     * @param chapterNum 章节编号。
     * @param sectionId 章节ID。
     * @param text 文本。
     * @param signal 信号。
     * @return 返回处理结果。
     */
    private long safeSendSectionEvent(SseEmitter emitter, int chapterNum, String sectionId, String text,
            String signal) {
        try {
            synchronized (emitter) {
                emitter.send(SseEmitter.event().name("chapter_section")
                    .data(sectionPayload(chapterNum, sectionId, text, signal)));
            }
            return 0;
        } catch (IOException | IllegalStateException e) {
            // 边界兜底：SSE emitter.send，客户端断连/已完成兜底
            return 1;
        }
    }

    /**
     * §10.6 方案A：按会话解析当前活跃 emitter——优先重订阅 emitter（断线恢复后新 put 的），
     * 退回 runningHandles 的 hold emitter，最后退回请求 emitter。sink accept/acceptSection 与
     * quickActionSink 共用同一解析语义（2026-09-22 按节渲染时从 sink lambda 提取公共化）。
     *
     * @param lookupId 查找ID。
     * @param requestEmitter 请求发射器。
     * @return 返回处理结果。
     */
    private SseEmitter resolveActiveEmitter(String lookupId, SseEmitter requestEmitter) {
        SseEmitter resub = resubscribeEmitters.get(lookupId);
        RunHandle h = runningHandles.get(lookupId);
        return resub != null ? resub
            : (h != null && !h.stopFlag().get() ? h.emitter() : requestEmitter);
    }

    /**
     * 报告名定/改名即时生效（2026-10-13）：报告名落库后补发 SSE 命名事件 {@code report_subject}
     * （载荷 {@code {"subject":"…"}}）。前端收到后**只改本地** {@code thread.report_subject}，
     * 触发既有 effect 重取 {@code /api/report-outline} → 中栏标题立刻刷新
     * （此前要等下一轮对话结束或手动刷新才同步）。
     * 
     * <p>传**实际生效值**（{@code saveIfAbsent} 未写入时读回既有名）——否则续写时会把本次
     * 未采纳的自拟 topic 推给前端，与 DB 不一致。无名不发（无信息量）。
     * emitter 解析与 {@code quick_actions} 同语义（§10.6 方案A）；旧前端无此监听则静默忽略。
     *
     * @param lookupId 查找ID。
     * @param subject 主题。
     * @param requestEmitter 请求发射器。
     */
    private void emitReportSubject(String lookupId, String subject, SseEmitter requestEmitter) {
        try {
            if (subject == null || subject.isBlank()) {
                return;
            }
            SseEmitter active = resolveActiveEmitter(lookupId, requestEmitter);
            sendSseEvent(active, "report_subject",
                "{\"subject\":" + mapper.writeValueAsString(subject) + "}");
        } catch (IOException | IllegalStateException ignored) {
            // 边界兜底：报告主题序列化与 SSE 推送混合
        }
    }
    private static int parseChapterNumber(String chapterName) {
        if (chapterName == null) {
            return 0;
        }
        // 1. 中文格式"第N章"——转换收敛到 ChapterNumerals（1~99；原先此处是只认单字「一~十」的
        //    switch，章数超 10 时解析回 0 → __chN 键不写 → assemble 出空报告）
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("第([一二三四五六七八九十]+)章").matcher(chapterName);
        if (m.find()) {
            return com.openjiuwen.mvp.runtime.structure.ChapterNumerals.fromCn(m.group(1));
        }
        // 2. skill 名格式（ivr-chapter-XXX）—— 容器内 schema 路径不可达时 chapterName 退化为 skillName
        Integer mapped = SKILL_CHAPTER_MAP.get(chapterName);
        return mapped != null ? mapped : 0;
    }

    /** skill 名 → 章号固定映射（来自各 skill.schema.yaml 的 chapter_name）。
     *  与 standalone-mvp skills/ 目录下的 7 个 skill 一一对应。新增 skill 时同步维护。 */

    /**
     * 从 "chapter_ch3" 提取章号 3 
     *
     * @param phase 阶段。
     * @return 返回处理结果。
     */
    private static int extractChapterNum(String phase) {
        if (phase == null) {
            return 0;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("chapter_ch(\\d+)").matcher(phase);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    /**
     * 从会话绑定的 agent def 解析"章号 → 中文章节标题"映射（场景自洽）。
     * 替代原硬编码的投价报告 CHAPTER_TITLES map——那个 map 只对投价报告 7 章成立，
     * EDD/信贷/投标书等场景会被串成投价报告目录（ch8/ch9 还会 fallback 成"章节8/章节9"）。
     * 取不到 def（会话无 agent_type / def 加载失败）时返回空 map，调用方按"第N章"兜底。
     *
     * @param sessionId 会话ID。
     * @return 返回处理结果。
     */
    private Map<Integer, String> resolveChapterTitles(String sessionId) {
        Map<Integer, String> titles = new HashMap<>();
        AgentDefinition def = resolveDefBySession(sessionId).orElse(null);
        if (def == null) {
            return titles;
        }
        // 自由写作（v5 §3.2 L3）：def 的 template.sections 为空 → 章标题只能来自会话大纲
        // （L3 冻结优先，回落 L2 草案）。不做这步，导出件章标题会退化成「第N章」丢标题。
        if (def.isFreeWriting()) {
            Map<Integer, String> outlineTitles = resolveOutlineChapterTitles(sessionId);
            if (!outlineTitles.isEmpty()) {
                return outlineTitles;
            }
        }
        if (def.getTemplate() == null) {
            return titles;
        }
        List<ReportTemplate.Section> sections = def.getTemplate().getSections();
        if (sections == null) {
            return titles;
        }
        fillTitlesFromSections(titles, sections);
        return titles;
    }

    /**
     * 从会话大纲解析自由写作章标题（L3 冻结优先，回落 L2 草案）；失败时返回空 map。
     *
     * @param sessionId 会话ID。
     * @return 章号 → 标题。
     */
    private Map<Integer, String> resolveOutlineChapterTitles(String sessionId) {
        Map<Integer, String> titles = new HashMap<>();
        try {
            var inst = outlineService.get(sessionId);
            if (inst.isEmpty()) {
                return titles;
            }
            boolean isFrozen = "frozen".equals(inst.get().getStatus());
            List<com.openjiuwen.mvp.runtime.structure.OutlineNode> nodes = isFrozen
                ? outlineService.getFrozen(sessionId)
                    .map(com.openjiuwen.mvp.runtime.structure.FrozenStructure::getChapters)
                    .orElse(List.of())
                : outlineService.loadDraftNodes(sessionId);
            int n = 0;
            for (var nd : nodes) {
                if (nd == null || !nd.isSelected()) {
                    continue;
                }
                n++;
                if (nd.getTitle() != null && !nd.getTitle().isBlank()) {
                    titles.put(n, nd.getTitle());
                }
            }
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：章节标题解析混合多类操作
            log.warn("resolveChapterTitles: free-writing session outline read failed session={} (falling back to "
                    + "template): {}",
                sessionId, e.getMessage());
        }
        return titles;
    }

    /**
     * 按模板章节顺序填充章号 → 标题（显式 workflowNodeId 优先，否则取下标 + 1）。
     *
     * @param titles 输出映射。
     * @param sections 模板章节列表。
     */
    private static void fillTitlesFromSections(Map<Integer, String> titles, List<ReportTemplate.Section> sections) {
        for (int i = 0; i < sections.size(); i++) {
            ReportTemplate.Section s = sections.get(i);
            int num = i + 1;  // 默认按模板顺序：第 i 个 section = 第 i+1 章
            String nodeId = s.getWorkflowNodeId();
            if (nodeId != null) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("chapter_ch(\\d+)").matcher(nodeId);
                if (m.find()) {
                    num = Integer.parseInt(m.group(1)); // 显式 workflowNodeId 优先
                }
            }
            if (s.getName() != null && !s.getName().isBlank()) {
                titles.put(num, s.getName());
            }
        }
    }

    /**
     * 导出用的报告名（2026-10-10）：`conversation.report_subject` 优先（模型自拟 / 用户改名），
     * 空则回落会话标题（用户原话），都没有则回落场景名（{@link #resolveReportBaseFilename}）。
     * 文档标题、Word 页眉、下载文件名三处同源，与中栏/侧栏/管理面口径一致。
     *
     * @param sessionId 会话ID。
     * @return 返回解析报告名称的结果。
     */
    private String resolveReportName(String sessionId) {
        String name = conversationService.reportName(sessionId).orElse(null);
        return (name != null && !name.isBlank()) ? name : resolveReportBaseFilename(sessionId);
    }

    /**
     * 文件名安全化（纯函数直测锚）：报告名是模型/用户给的自由文本，可能带路径分隔符或通配符
     * （如「2024/2025 年度报告」）——直接当文件名会写坏路径或被浏览器拦。
     * 压缩空白 → 剥非法字符 → 去尾部点/空格（Windows 不允许）→ 限长 80（留扩展名余量）。
     *
     * @param raw 原始。
     * @return 返回处理结果。
     */
    static String sanitizeFileName(String raw) {
        if (raw == null) {
            return "报告";
        }
        // 顺序要紧：先把换行/制表/连续空格压成单空格，再换非法字符——反过来的话换行会变成
        // 下划线、再压缩时下划线留着，得到「示例科技公司__尽调」这种双下划线。
        String s = raw.replaceAll("\\s+", " ")
                        .replaceAll("[\\\\/:*?\"<>|]", "_")
                        .replaceAll("[. ]+$", "")
                        .trim();
        if (s.isEmpty()) {
            return "报告";
        }
        return s.length() > 80 ? s.substring(0, 80).trim() : s;
    }

    /**
     * 按 def.reportType 生成导出文件名基础名（不带扩展名）——**报告名解析失败时的兜底**，见 {@link #resolveReportName}。 
     *
     * @param sessionId 会话ID。
     * @return 返回处理结果。
     */
    private String resolveReportBaseFilename(String sessionId) {
        AgentDefinition def = resolveDefBySession(sessionId).orElse(null);
        String type = def != null ? def.getReportType() : null;
        if (type == null || type.isBlank()) {
            return "报告";
        }
        return switch (type.toLowerCase(java.util.Locale.ROOT)) {
            case "ivr" -> "投价报告";
            case "edd" -> "EDD尽调报告";
            default -> type.toUpperCase(java.util.Locale.ROOT) + "报告";
        };
    }

    /**
     * 从 sessionId 反查 agent def（不要求 agent 在线，导出时 agent 可能已下线）。 
     *
     * @param sessionId 会话ID。
     * @return 返回会话对应的结果。
     */
    private java.util.Optional<AgentDefinition> resolveDefBySession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return java.util.Optional.empty();
        }
        try {
            Map<String, Object> conv = conversationService.get(sessionId).orElse(null);
            if (conv == null) {
                return java.util.Optional.empty();
            }
            Object at = conv.get("agent_type");
            if (!(at instanceof String agentId) || agentId.isBlank()) {
                return java.util.Optional.empty();
            }
            var defEntity = agentBuilderService.getByAgentId(agentId);
            if (defEntity == null) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.ofNullable(AgentDefinition.fromJson(defEntity.getDefinitionJson()));
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：会话 def 解析混合多类操作
            log.debug("resolveDefBySession failed for {}: {}", sessionId, e.getMessage());
            return java.util.Optional.empty();
        }
    }

    /**
     * 智能体是否"说明了能力"：description 与 capabilities 都非空（缺一不分配流量）。 
     *
     * @param e 异常。
     * @return 返回是否包含能力描述。
     */
    private boolean hasCapabilityDescription(RegistryService.AgentEntry e) {
        boolean hasDesc = e.getDescription() != null && !e.getDescription().isBlank();
        boolean hasCaps = e.getCapabilities() != null && !e.getCapabilities().isEmpty();
        return hasDesc && hasCaps;
    }

    /**
     * 取会话已绑定的【可路由】智能体（conversation.agent_type 存 agentId）。
     * <p>仅返回在线且"说明了能力"（description+capabilities 都非空）的实例；否则返回 null
     * （按未绑定处理——没说明能力的智能体不分配流量，其会话自然被路由到可路由的同类智能体）。
     */

    /**
     * 写作型智能体：endpoint 指向 internal://example.internal（配置即发布的报告写作 Agent）。
     *  这类 Agent 的 DeepAgent 协调层能区分闲聊/写作指令/单章重写/状态查询，
     *  因此会话已绑定到它时，写作类请求直接转发，不走 lead 层 LLM 能力重选 + 超范围切换
     *  （否则同类写作 Agent 会互相抢：同一写作意图被 LLM 按 prompt 示例误判给其它 Agent）。 
     *
     * @param entry 条目。
     * @return 返回布尔结果。
     */
    private boolean isWritingAgent(RegistryService.AgentEntry entry) {
        return entry != null && entry.getEndpoint() != null
                && entry.getEndpoint().startsWith("internal://example.internal/");
    }

    private java.util.Optional<RegistryService.AgentEntry> boundAgent(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return java.util.Optional.empty();
        }
        try {
            Map<String, Object> conv = conversationService.get(sessionId).orElse(null);
            if (conv == null) {
                return java.util.Optional.empty();
            }
            Object at = conv.get("agent_type");
            if (!(at instanceof String agentId) || agentId.isBlank()) {
                return java.util.Optional.empty();
            }
            RegistryService.AgentEntry entry = registry.get(agentId).orElse(null);
            if (entry == null || !"online".equals(entry.getStatus()) || !hasCapabilityDescription(entry)) {
                return java.util.Optional.empty();  // 离线或没说明能力 → 视为未绑定
            }
            return java.util.Optional.of(entry);
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：绑定 Agent 解析混合多类操作
            log.debug("boundAgent read failed for {}: {}", sessionId, e.getMessage());
            return java.util.Optional.empty();
        }
    }

    /**
     * 超范围引导文案（占位符填充）。 
     *
     * @param bound 已绑定。
     * @param target 目标。
     * @param currentType 当前类型。
     * @param requestType 请求类型。
     * @return 返回处理结果。
     */
    private String buildOutOfScopeReply(RegistryService.AgentEntry bound, RegistryService.AgentEntry target,
                                        String currentType, String requestType) {
        ScopeConfig cfg = ScopeConfig.get();
        String prompt = cfg.outOfScope("prompt",
                "当前智能体「{currentAgent}」只能处理{currentType}。检测到您想生成{requestType}，这超出了当前智能体的能力范围。")
                .replace("{currentAgent}", bound != null ? bound.getDisplayName() : "")
                .replace("{currentType}", currentType == null ? "" : currentType)
                .replace("{requestType}", requestType == null ? "" : requestType);
        String hint;
        if (target != null) {
            hint = cfg.outOfScope("switchHint", "如需生成{requestType}，请切换到「{targetAgent}」智能体后再发送指令。")
                    .replace("{requestType}", requestType == null ? "" : requestType)
                    .replace("{targetAgent}", target.getDisplayName());
        } else {
            hint = cfg.outOfScope("noTargetHint", "目前暂无处理{requestType}的在线智能体。")
                    .replace("{requestType}", requestType == null ? "" : requestType);
        }
        return prompt + hint;
    }

    /**
     * 超范围拦截：已绑定智能体会话里请求别的报告类型 → lead 询问是否切换，不下发子智能体。仿平台助手回答推送 SSE 模式。 
     *
     * @param emitter 发射器。
     * @param notice 超范围上下文（会话、用户消息、绑定/目标智能体与报告类型）。
     */
    private void streamOutOfScope(SseEmitter emitter, OutOfScopeNotice notice) {
        String sessionId = notice.sessionId();
        String userMessage = notice.userMessage();
        RegistryService.AgentEntry bound = notice.bound();
        RegistryService.AgentEntry target = notice.target();
        String currentType = notice.currentType();
        String requestType = notice.requestType();
        try {
            conversationService.appendMessage(sessionId, "user", userMessage, null);
            String reply = buildOutOfScopeReply(bound, target, currentType, requestType);
            emitter.send(SseEmitter.event().name("smalltalk").data(java.util.Map.of("agentName", "平台助手")));
            for (String chunk : chunkText(reply, 120)) {
                emitter.send(SseEmitter.event().name("token").data(java.util.Map.of("text", chunk, "phase", "")));
            }
            conversationService.appendMessage(sessionId, "assistant", reply, "平台助手");
            emitter.send(SseEmitter.event().name("done").data(java.util.Map.of("sessionId", sessionId)));
            emitter.complete();
            log.info("Session={} out-of-scope: bound={} requestType={} target={}", sessionId,
                    bound != null ? bound.getAgentId() : null, requestType,
                    target != null ? target.getAgentId() : null);
        } catch (IOException | IllegalStateException | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：SSE emitter.send，客户端断连兜底
            log.warn("streamOutOfScope failed: {}", e.getMessage());
            sendError(emitter, sessionId, null, "助手暂时无法回复，请稍后重试。");
        }
    }

    /**
     * 超范围拦截上下文（参数对象，用于收敛方法参数个数）。
     *
     * @param sessionId 会话ID。
     * @param userMessage 用户消息。
     * @param bound 已绑定智能体。
     * @param target 目标智能体。
     * @param currentType 当前报告类型。
     * @param requestType 请求报告类型。
     */
    private record OutOfScopeNotice(String sessionId, String userMessage, RegistryService.AgentEntry bound,
            RegistryService.AgentEntry target, String currentType, String requestType) {
    }

    /**
     * 按长度切块（流式发引导文案用）。 
     *
     * @param text 文本。
     * @param size 大小。
     * @return 返回分片文本的结果。
     */
    private java.util.List<String> chunkText(String text, int size) {
        java.util.List<String> chunks = new java.util.ArrayList<>();
        if (text == null || text.isEmpty()) {
            return chunks;
        }
        for (int i = 0; i < text.length(); i += size) {
            chunks.add(text.substring(i, Math.min(text.length(), i + size)));
        }
        return chunks;
    }

    /**
     * 平台助手回答推送（意图路由 answer 走这里，2026-09-16 起替代 streamSmallTalk 的 LLM 段）。
     *  <p>回答文本已由 IntentRouterAgent 生成（模型直接答），此处只做推送：用户消息已由
     *  doRouteAndStream 开头统一落库，这里只落 assistant 回答。发 smalltalk 事件让前端切欢迎页
     *  气泡模式，token(phase="") 伪流式分块推送（chunkText 复用），done 收尾。
     *
     * @param emitter 发射器。
     * @param sessionId 会话ID。
     * @param reply 回复。
     */
    private void pushAssistantAnswer(SseEmitter emitter, String sessionId, String reply) {
        // G.MET.03：不对参数 reply 重赋值，空/空白回退固定文案由局部变量 answer 承接
        String answer = (reply == null || reply.isBlank()) ? fallback.noIntentMatched() : reply;
        try {
            // 先发 smalltalk 事件（前端置 smallTalkMode,后续 token 进 chatBubbles 而非 thread）
            emitter.send(SseEmitter.event().name("smalltalk").data(java.util.Map.of("agentName", "平台助手")));
            for (String chunk : chunkText(answer, 40)) {
                emitter.send(SseEmitter.event().name("token")
                        .data(java.util.Map.of("text", chunk, "phase", "")));
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    return;
                }
            }
            // 欢迎页闲聊不落历史：不落 assistant 消息（前端 chatBubbles 临时气泡，刷新即无）
            emitter.send(SseEmitter.event().name("done").data(java.util.Map.of("sessionId", sessionId)));
            emitter.complete();
            log.info("Session={} assistant answer pushed ({} chars)", sessionId, answer.length());
        } catch (IOException | IllegalStateException e) {
            // 边界兜底：SSE emitter.send 推送助手回答，断连/已完成兜底
            log.warn("pushAssistantAnswer failed: {}", e.getMessage());
            sendError(emitter, sessionId, null, "助手暂时无法回复，请稍后重试或直接描述您需要的报告。");
        }
    }

    /**
     * 兜底：从 SSE artifactUpdate 提取纯文本（子 Agent 同步一次性返回时，parts.text 无 type 字段）。
     *  与 extractEvent 互补：extractEvent 只处理有 type 的结构化事件，本方法提取 parts[].text 纯文本。 
     *
     * @param json JSON。
     * @return 返回处理结果。
     */
    private java.util.Optional<String> extractArtifactTextFromSse(String json) {
        try {
            JsonNode root = mapper.readTree(json);
            JsonNode parts = root.path("result").path("artifactUpdate").path("artifact").path("parts");
            if (!parts.isArray() || parts.isEmpty()) {
                return java.util.Optional.empty();
            }
            StringBuilder sb = new StringBuilder();
            for (JsonNode p : parts) {
                if (p.has("text")) {
                    sb.append(p.get("text").asText(""));
                }
            }
            return sb.length() > 0 ? java.util.Optional.of(sb.toString()) : java.util.Optional.empty();
        } catch (JsonProcessingException e) {
            return java.util.Optional.empty();
        }
    }

    /**
     * 从 SSE data JSON 提取流式事件（C2 全事件透传 + C1 HITL）。
     *  返回 StreamEvent（type + content + raw payload），调用方按 type 分发：
     *  - llm_reasoning/llm_output → event:token（content）
     *  - interaction_pending → event:interaction_pending（C1 HITL，原样透传 payload）
     *  - 其他自定义 type → event:{type}（C2 全事件透传，原样透传 payload）
     *  非 artifactUpdate 事件返回 null（交给 extractStreamState 处理 statusUpdate）。 
     *
     * @param json JSON。
     * @return 返回处理结果。
     */
    private java.util.Optional<StreamEvent> extractEvent(String json) {
        try {
            JsonNode root = mapper.readTree(json);
            JsonNode parts = root.path("result").path("artifactUpdate").path("artifact").path("parts");
            if (!parts.isArray() || parts.isEmpty()) {
                return java.util.Optional.empty();
            }
            JsonNode part = parts.get(0);
            JsonNode data = part.path("data");
            String type = data.path("type").asText("");
            if (type.isEmpty()) {
                return java.util.Optional.empty();
            }
            // interaction_pending 特殊处理（C1 HITL）：透传完整 payload（interactionId/kind/phase/payload）
            if ("interaction_pending".equals(type)) {
                return java.util.Optional.of(new StreamEvent(type, null, data.toString()));
            }
            // llm_reasoning/llm_output 提取 content + phase + phase_event（phase 可选，phase_event 为生命周期信号）
            if ("llm_reasoning".equals(type) || "llm_output".equals(type)) {
                String content = data.path("payload").path("content").asText("");
                String phase = data.path("payload").path("phase").asText(null);
                String phaseEvent = data.path("payload").path("phase_event").asText(null);
                // 放行空 content 但有 phase_event 的事件（如 "done" 信号，前端标记气泡打勾）
                if (content.isEmpty() && phaseEvent == null) {
                    return java.util.Optional.empty();
                }
                return java.util.Optional.of(new StreamEvent(type, content, null, phase, phaseEvent));
            }
            // 其他自定义 type：全事件透传（C2），原样透传 data payload
            return java.util.Optional.of(new StreamEvent(type, null, data.toString()));
        } catch (JsonProcessingException e) {
            return java.util.Optional.empty();
        }
    }

    /**
     * 从 SSE data JSON 提取 task 状态（statusUpdate.status.state）。
     *  含 INPUT_REQUIRED 识别（C1 HITL：子 Agent pause 时 state=INPUT_REQUIRED）。 
     *
     * @param json JSON。
     * @return 返回处理结果。
     */
    private String extractStreamState(String json) {
        try {
            return mapper.readTree(json).path("result").path("statusUpdate")
                    .path("status").path("state").asText("");
        } catch (JsonProcessingException e) {
            return "";
        }
    }

    /** 流式事件解析结果（C2 全事件透传）。phase 为阶段标识（retrieval/report，子 Agent 可选提供，前端按 phase 拆气泡）。
     *  phaseEvent 为生命周期信号（"done"=节点完成，前端标记气泡打勾）。 */
    private record StreamEvent(String type, String content, String rawPayload, String phase, String phaseEvent) {
        StreamEvent(String type, String content, String rawPayload) {
            this(type, content, rawPayload, null, null);
        }
        StreamEvent(String type, String content, String rawPayload, String phase) {
            this(type, content, rawPayload, phase, null);
        }
    }

    /**
     * 从 SSE data JSON 提取中断数据（C1 源1：statusUpdate.state=INPUT_REQUIRED 时的 status.message）。
     *  agent-runtime 把 interruptData 放在 status.message，lead-agent 提取后作为 interaction_pending payload 透传。 
     *
     * @param json JSON。
     * @return 返回处理结果。
     */
    private java.util.Optional<String> extractInterruptData(String json) {
        try {
            JsonNode status = mapper.readTree(json).path("result").path("statusUpdate").path("status");
            JsonNode message = status.path("message");
            if (message.isMissingNode() || message.isNull()) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(mapper.writeValueAsString(message));
        } catch (JsonProcessingException e) {
            return java.util.Optional.empty();
        }
    }

    /**
     * 安全发送 SSE 事件（异常忽略，避免 emitter 关闭后崩）。
     *  T3' 断流诊断（2026-09-23）：原 catch 全静默——断连零感知，断流窗口内丢失的事件序列无法回溯。
     *  改为逐次 WARN（事件名+长度+异常）：断流时刻与丢失事件序列（如成品文本）从 lead 日志直接可读。 
     *
     * @param emitter 发射器。
     * @param name 名称。
     * @param data 数据。
     */
    private void sendSseEvent(SseEmitter emitter, String name, String data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data));
        } catch (IOException | IllegalStateException e) {
            // 边界兜底：SSE emitter.send，客户端断连/已完成兜底
            log.warn("[SseDelivery] SSE send failed (client disconnected/emitter closed): event={} dataLen={} err={}",
                    name, data == null ? 0 : data.length(), e.toString());
        }
    }

    private void sendError(SseEmitter emitter, String sessionId, String endpoint, String message) {
        try {
            emitter.send(SseEmitter.event().name("error")
                    .data("{\"sessionId\":\"" + sessionId + "\",\"endpoint\":\"" + (endpoint == null ? "" : endpoint)
                            + "\",\"message\":" + mapper.writeValueAsString(message) + "}"));
            emitter.complete();
        } catch (IOException | IllegalStateException ignored) {
            // 边界兜底：SSE send/complete 断连或已完成 + 消息序列化失败
        }
    }

    // ===================== 共用工具 =====================

    /**
     * 构造 A2A JSON-RPC payload（C3 上下文注入 + C4 MCP 端点下发字段位）。
     *  method 支持 SendMessage（同步）或 SendStreamingMessage（流式）。
     *  params 含 message + context（结构化上下文，C3）+ mcpEndpoints（C4，批次3接通 McpServiceRegistry 后填充）。 
     *
     * @param req 发送消息上下文（会话、消息、方法、身份与目标智能体）。
     * @return 返回构建发送消息的结果。
     * @throws JsonProcessingException payload 序列化失败。
     */
    private String buildSendMessage(SendMessageRequest req) throws JsonProcessingException {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("jsonrpc", "2.0");
        payload.put("id", UUID.randomUUID().toString());
        payload.put("method", req.method());
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "ROLE_USER");
        message.put("contextId", req.contextId());
        message.put("parts", List.of(Map.of("text", req.userMessage())));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("message", message);
        // C3 会话上下文结构化注入（替代 enrichWithContext 文本前缀）
        Map<String, Object> context = buildA2aContext(req);
        if (!context.isEmpty()) {
            params.put("context", context);
        }
        // 模型配置下发（子智能体无独立配置，全部从框架获取）
        java.util.Map<String, Object> modelConfig = agentBuilderService.resolveModelConfigForA2a();
        // 空 Map=无 active 模型配置：不下发该键（与改造前 null 语义一致，子智能体回落自身配置）
        if (!modelConfig.isEmpty()) {
            params.put("modelConfig", modelConfig);
        }
        // lead-agent 地址 + service token（子智能体下载 skills 用，不依赖本地文件）
        context.put("leadBaseUrl", leadBaseUrl);
        context.put("serviceToken", serviceToken);
        // C4 MCP 端点下发 + C13 知识库下发：2026-09-06 均改智能体驱动（发布编排勾选名单为权威，
        // 未关联不下发）——MCP 走 def.mcp ∩ registry 可用，KB 走 def.kb ∩ registry 现存。
        if (req.entry() != null) {
            List<Map<String, Object>> mcpEndpoints = resolveMcpEndpointsForAgent(req.entry().getAgentId());
            if (!mcpEndpoints.isEmpty()) {
                params.put("mcpEndpoints", mcpEndpoints);
            }
            String userId = req.userId();
            List<Map<String, Object>> kbEntries = resolveKnowledgeBaseDetails(req.entry().getAgentId(), userId,
                    req.contextId());
            if (!kbEntries.isEmpty()) {
                params.put("knowledgeBases", kbEntries);
            }
        }
        payload.put("params", params);
        return mapper.writeValueAsString(payload);
    }

    /**
     * 构造 A2A params.context（C3 白名单注入：身份、前序报告、上传文档、写作准备与历史）。
     *
     * @param req 发送消息上下文。
     * @return 上下文 Map（可能为空）。
     */
    private Map<String, Object> buildA2aContext(SendMessageRequest req) {
        String contextId = req.contextId();
        Map<String, Object> context = new LinkedHashMap<>();
        if (req.userId() != null) {
            context.put("userId", req.userId());
        }
        if (req.role() != null) {
            context.put("role", req.role());
        }
        if (req.tenantId() != null) {
            context.put("tenantId", req.tenantId());
        }
        // 跨 Agent 前序结论（场景B）：内存优先,空则 fallback 从 DB conversation 按 chapter_chN 拼装。
        // 历史会话/lead 重启后内存 SessionData 丢失,裸 getContext 会返回 null 致子智能体误报"还没生成过报告"。
        Object prev = resolvePreviousReport(contextId).orElse(null);
        if (prev != null && !prev.toString().isBlank()) {
            context.put("previousAgentOutput", prev);
        }
        // 文件上传：从 session 读已上传文档引用，传给子 Agent
        List<Map<String, String>> docs = collectUploadedDocs(contextId);
        if (!docs.isEmpty()) {
            context.put("uploadedDocuments", docs);
            log.info("A2A contextId={} uploadedDocuments count={} refs={}", contextId, docs.size(),
                    docs.stream().map(d -> d.get("ref")).collect(java.util.stream.Collectors.toList()));
        } else {
            log.warn("A2A contextId={} has no uploadedDocuments; session doc refs may be missing", contextId);
        }
        // PreWriteBrief 写作准备配置（一次性消费）：从 session 读 prep 配置 JSON 注入 context，
        // 注入后立即移除，保证只对首条携带 prep 的消息生效（避免配置残留致后续消息误用）。
        // 与 previousAgentOutput/uploadedDocuments 同构：显式读特定 key 再 put 进新建 context（白名单非整对象透传）。
        Object prep = sessionManager.getContext(contextId, "ivr_prewrite_brief").orElse(null);
        if (prep != null && !prep.toString().isBlank()) {
            context.put("ivr_prewrite_brief", prep);
            sessionManager.removeContext(contextId, "ivr_prewrite_brief");
        }
        // 会话历史上下文：取最近 N 条 user/assistant 纯文本消息注入 A2A context（默认 50 条=25 轮，
        // agent.conversation-history-limit 可配），供子 Agent 理解上下文（如"重写本章"、"ch4 改短点"）。
        // 过滤掉 chapter/progress/result 等业务 phase 消息。
        List<Map<String, Object>> history = buildConversationHistory(contextId, conversationHistoryLimit);
        if (!history.isEmpty()) {
            context.put("conversationHistory", history);
        }
        return context;
    }

    /**
     * A2A 发送消息上下文（参数对象，用于收敛方法参数个数）。
     *
     * @param contextId 上下文ID。
     * @param userMessage 用户消息。
     * @param method A2A 方法名。
     * @param userId 用户ID。
     * @param role 岗位。
     * @param tenantId 租户ID。
     * @param entry 目标智能体（可为空）。
     */
    private record SendMessageRequest(String contextId, String userMessage, String method, String userId, String role,
            String tenantId, RegistryService.AgentEntry entry) {
    }

    /**
     * 取本会话的前序报告全文（跨 Agent 上下文,场景B）。
     * <p>内存优先：SessionManager 里的 previous_agent_output（同会话连续发消息时命中，零 DB 开销）。
     * <p>DB fallback：历史会话被重新打开 / lead 重启后内存 SessionData 丢失，裸 getContext 返回 null。
     * 此处从 conversation messages 按 chapter_chN 顺序拼装报告正文（chapter_outline_chN 子节、progress/
     * result/无 phase 消息不进拼装，仅取章节正文）。
     * <p>历史会话场景下，conversation 已持久化（按 phase 各存一条），fallback 能恢复报告全文，
     * 使子智能体的 MODIFY/STATUS 前提校验拿到 previousAgentOutput。
     *
     * @param sessionId 会话ID。
     * @return 报告全文;内存与 DB 都取不到时返回 null
     */
    private java.util.Optional<Object> resolvePreviousReport(String sessionId) {
        // 1. 内存优先（同会话连续发消息时命中）
        Object inMem = sessionManager.getContext(sessionId, "previous_agent_output").orElse(null);
        if (inMem != null && !inMem.toString().isBlank()) {
            return java.util.Optional.of(inMem);
        }
        // 2. DB fallback：从 conversation messages 按 chapter_chN 顺序拼装章节正文
        try {
            return buildPreviousReportFromDb(sessionId);
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：上一轮报告解析混合多类操作
            log.warn("resolvePreviousReport DB fallback failed for {}: {}", sessionId, e.getMessage());
            return java.util.Optional.empty();
        }
    }

    /**
     * 从 DB 会话消息按 chapter_chN 拼装上一轮报告全文。
     *
     * @param sessionId 会话ID。
     * @return 报告全文；无章节正文时为空。
     */
    private java.util.Optional<Object> buildPreviousReportFromDb(String sessionId) {
        Map<String, Object> conv = conversationService.get(sessionId).orElse(null);
        if (conv == null || !(conv.get("messages") instanceof List<?> msgs)) {
            return java.util.Optional.empty();
        }
        // 收集 chapter_chN → content（同一章节多条则拼接，保留落库顺序）
        java.util.TreeMap<Integer, StringBuilder> chapterTexts = collectChapterTexts(msgs);
        if (chapterTexts.isEmpty()) {
            return java.util.Optional.empty();
        }
        StringBuilder all = new StringBuilder();
        for (StringBuilder sb : chapterTexts.values()) {
            all.append(sb);
        }
        String report = all.toString().trim();
        return report.isBlank() ? java.util.Optional.empty() : java.util.Optional.of(report);
    }

    /**
     * 按章号收集消息正文（仅 assistant 的 chapter_chN 正文，子节标题等不进）。
     *
     * @param msgs 会话消息列表。
     * @return 章号 → 正文（按章号升序）。
     */
    private static java.util.TreeMap<Integer, StringBuilder> collectChapterTexts(List<?> msgs) {
        java.util.TreeMap<Integer, StringBuilder> chapterTexts = new java.util.TreeMap<>();
        for (Object o : msgs) {
            appendChapterText(chapterTexts, o);
        }
        return chapterTexts;
    }

    /**
     * 单条消息的章节正文归集（非 assistant / 非 chapter_chN / 空正文一律跳过）。
     *
     * @param chapterTexts 输出映射。
     * @param o 单条消息。
     */
    private static void appendChapterText(java.util.TreeMap<Integer, StringBuilder> chapterTexts, Object o) {
        if (!(o instanceof Map<?, ?> m) || !"assistant".equals(String.valueOf(m.get("role")))) {
            return;
        }
        Object phaseObj = m.get("phase");
        Object content = m.get("content");
        if (phaseObj == null || content == null || content.toString().isBlank()) {
            return;
        }
        // 仅取章节正文 chapter_chN;排除 chapter_outline_chN 子节标题
        String phase = phaseObj.toString();
        if (!phase.startsWith("chapter_ch")) {
            return;
        }
        java.util.Optional<Integer> num = parseChapterNum(phase.substring("chapter_ch".length()));
        if (num.isEmpty()) {
            return;
        }
        chapterTexts.computeIfAbsent(num.get(), k -> new StringBuilder()).append(content.toString()).append("\n\n");
    }

    /**
     * 解析章号后缀（chapter_chN 的 N）。
     *
     * @param numStr 数字串。
     * @return 章号；非数字时为空。
     */
    private static java.util.Optional<Integer> parseChapterNum(String numStr) {
        try {
            return java.util.Optional.of(Integer.parseInt(numStr));
        } catch (NumberFormatException e) {
            return java.util.Optional.empty();
        }
    }

    /**
     * 智能体关联 MCP 下发（2026-09-06 调整：MCP 收归智能体级，与 {@link #mergeRuntimeMcpIntoDef} 同语义）。
     *  以发布编排勾选的 def.mcp 名单为权威，逐个到 registry 取最新配置（endpoint/鉴权头权威，改 URL 免重新发布），
     *  健康过滤（dead 跳过）；未勾选/已删除的不下发——原岗位反查与"未绑岗位默认下发全部 MCP"废弃。 
     *
     * @param agentId 智能体ID。
     * @return 返回处理结果。
     */
    private List<Map<String, Object>> resolveMcpEndpointsForAgent(String agentId) {
        List<Map<String, Object>> result = new java.util.ArrayList<>();
        List<McpServerEntry> selected;
        try {
            selected = loadSelectedMcp(agentId);
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：MCP 端点解析混合多类操作
            log.warn("resolveMcpEndpointsForAgent: load def mcp failed agent={}: {}", agentId, e.getMessage());
            return result;
        }
        if (selected == null) {
            return result;
        }
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (var sel : selected) {
            if (sel == null || sel.getName() == null || !seen.add(sel.getName())) {
                continue;
            }
            McpServiceConfig cfg = mcpServiceRegistry.get(sel.getName());
            if (cfg == null) {
                continue; // 管理面已删除
            }
            if (!mcpHealthMonitor.isAvailable(cfg.getName())) {
                log.debug("MCP service {} not available (health dead)", cfg.getName());
                continue;
            }
            Map<String, Object> ep = new LinkedHashMap<>();
            ep.put("name", cfg.getName());
            ep.put("endpoint", cfg.getEndpoint());
            ep.put("clientType", cfg.getClientType());
            if (!cfg.getAuthHeaders().isEmpty()) {
                ep.put("authHeaders", cfg.getAuthHeaders());
            }
            result.add(ep);
        }
        return result;
    }

    /**
     * 读取智能体定义里勾选的 MCP 名单（发布编排为权威）。定义不存在返回空列表。
     *
     * @param agentId 智能体ID。
     * @return 勾选的 MCP 名单；定义不存在返回空列表。
     */
    private List<McpServerEntry> loadSelectedMcp(String agentId) {
        var defEntity = agentBuilderService.getByAgentId(agentId);
        if (defEntity == null) {
            // G.MET.05：集合返回不给 null。唯一调用方 resolveMcpEndpointsForAgent 对空列表
            // 遍历零次后返回空 result，与原 null 短路分支产物一致；def.getMcp() 仍可能为 null，
            // 调用方的 selected == null 判断保留兜底
            return List.of();
        }
        AgentDefinition def = AgentDefinition.fromJson(defEntity.getDefinitionJson());
        return def.getMcp();
    }

    /**
     * 运行时按智能体关联刷新 {@code def.mcp}（2026-09-06 调整：MCP 下发收归智能体级）。
     * 
     * <p>{@code agent_definitions.definitionJson} 里的 mcp 是发布编排"数据源/扩展能力"勾选的
     * <b>关联名单</b>（按 name 关联）。本方法在 streamInternalPregel/chatInternalPregel 解析 def 后调用，
     * 以 def.mcp 名单为权威逐个到 McpServiceRegistry 取<b>最新配置</b>（endpoint/clientType/authHeaders——
     * 管理面改 URL/凭证免重新发布即时生效），健康过滤（dead 跳过）+ 实时探活兜底不变：
     * 未勾选的 MCP 不下发（管理面新增 MCP 不再自动到达所有 agent）、
     * 已删除的（registry 查不到）不下发、探活失败的不下发（不阻断写作）。
     * 
     * <p>与 A2A 路径 {@code resolveMcpEndpointsForAgent}（下发 mcpEndpoints 给独立子智能体）同语义：
     * 都是"智能体勾选名单 ∩ 注册中心可用"，只是形态不同（本方法回写 def.mcp，A2A 走 dispatch 参数）。
     * 
     * <p><b>自由写作例外（{@code def.isFreeWriting()}）：def.mcp 为空时名单动态化</b>——候选取注册中心
     * <b>全量</b>而非 {@code def.mcp}，即"系统有啥用啥"（2026-10-08 用户定）。<b>但 def.mcp 一旦填了就以它为准</b>
     * （2026-10-09 用户定：创建页要能编辑自由写作的检索源）。下方同一套健康过滤 + 实时探活照旧适用，
     * 故"注册了但不可用"的仍不下发。存量 def 走原分支，行为零变化。
     *
     * @param def 定义。
     */
    private void mergeRuntimeMcpIntoDef(AgentDefinition def) {
        if (def == null) {
            return;
        }
        try {
            // 自由写作：def.mcp **填了就用填的**，留空才回落注册中心全量
            // （2026-10-09 用户定「创建页要能编辑自由写作的检索源」）。存量 def 的 mcp 为空
            // → 与改造前逐字一致（仍是「系统有啥用啥」）。
            List<McpServerEntry> selectedList = useDynamicMcpCandidates(def)
                ? freeWritingMcpCandidates(mcpServiceRegistry.listAll())
                : def.getMcp();
            McpMergeStats stats = new McpMergeStats();
            List<McpServerEntry> merged = new java.util.ArrayList<>();
            if (selectedList != null) {
                for (McpServerEntry sel : selectedList) {
                    appendMergedMcp(sel, merged, stats);
                }
            }
            def.setMcp(merged);
            int selected = selectedList == null ? 0 : selectedList.size();
            log.info("mergeRuntimeMcpIntoDef agent={} merged {} MCP "
                    + "(selected={}, missing={}, dead={}, probeFail={}, names={})",
                def.getAgentId(), merged.size(), selected,
                stats.missing, stats.dead, stats.probeFail,
                merged.stream().map(McpServerEntry::getName).toList());
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：注册中心查询/配置解析/回写 def 三族异常
            log.warn("mergeRuntimeMcpIntoDef failed ({}): {}", def.getAgentId(), e.getMessage());
        }
    }

    /**
     * 合并单个勾选的 MCP：注册中心查最新配置 → 健康过滤 → 实时探活 → 转下发条目。
     *
     * @param sel 勾选条目。
     * @param merged 合并结果（就地追加）。
     * @param stats 跳过计数。
     */
    private void appendMergedMcp(McpServerEntry sel, List<McpServerEntry> merged, McpMergeStats stats) {
        if (sel == null || sel.getName() == null) {
            return;
        }
        // 以注册中心最新配置为准（endpoint/鉴权头权威，管理面改 URL 免重新发布）
        McpServiceConfig cfg = mcpServiceRegistry.get(sel.getName());
        if (cfg == null) {
            stats.missing++;
            return; // 管理面已删除
        }
        // 健康过滤（dead 不下发）+ 实时探活兜底：health monitor 每 30s 一轮，
        // 首次请求时刚失效的 MCP 可能还没标 dead → probe 当场拦，不阻断报告写作。
        if (!mcpHealthMonitor.isAvailable(cfg.getName())) {
            stats.dead++;
            return;
        }
        if (!probeMcpAlive(cfg)) {
            stats.probeFail++;
            return;
        }
        merged.add(toMcpServerEntry(cfg));
    }

    /**
     * 实时探活：失败仅跳过该 MCP，不阻断写作。
     *
     * @param cfg MCP 配置。
     * @return 存活返回 true。
     */
    private boolean probeMcpAlive(McpServiceConfig cfg) {
        try {
            com.openjiuwen.lead.mcp.McpProbeUtil.probe(cfg.getEndpoint(), cfg.getClientType(),
                    cfg.getAuthHeaders());
            return true;
        } catch (IOException | IllegalArgumentException probeEx) {
            // 边界兜底：MCP 端点探测，失败模式未知
            log.warn("mergeRuntimeMcpIntoDef: MCP {} realtime health probe failed, skip (does not block "
                    + "writing): {}", cfg.getName(), probeEx.getMessage());
            return false;
        }
    }

    /**
     * 注册中心配置 → 下发给子 Agent 的 MCP 条目。
     *
     * @param cfg MCP 配置。
     * @return 下发条目。
     */
    private static McpServerEntry toMcpServerEntry(McpServiceConfig cfg) {
        McpServerEntry entry = new McpServerEntry();
        entry.setId(cfg.getName());   // serverId 不能 null（addMcpServer 用它作 key），用 name 作 id
        entry.setName(cfg.getName());
        entry.setUrl(cfg.getEndpoint());
        entry.setClientType(cfg.getClientType());
        if (!cfg.getAuthHeaders().isEmpty()) {
            entry.setAuthHeaders(cfg.getAuthHeaders());
        }
        return entry;
    }

    /**
     * MCP 合并跳过计数（缺失/失效/探活失败）。
     */
    private static final class McpMergeStats {
        private int missing;
        private int dead;
        private int probeFail;
    }

    /**
     * 自由写作的 MCP 候选是否走「注册中心全量」回落：**仅当 def 未填 mcp**。
     *  填了就以 def 为准（2026-10-09 用户定「创建页要能编辑自由写作的检索源」）。
     *  纯函数直测锚（家法同 {@link #freeWritingMcpCandidates}）。 
     *
     * @param def 定义。
     * @return 返回处理结果。
     */
    static boolean useDynamicMcpCandidates(AgentDefinition def) {
        return def != null && def.isFreeWriting()
            && (def.getMcp() == null || def.getMcp().isEmpty());
    }

    /**
     * 自由写作的 MCP 候选名单 = 注册中心全量（只取 name，URL/鉴权由 {@link #mergeRuntimeMcpIntoDef} 按名回填）。
     *  与 {@code def.mcp} 无关——自由写作不写死 MCP，「系统有啥用啥」；可用性仍由调用方的健康过滤 + 探活把关。
     *  纯函数（注册中心全量入参），静态包可见以便直测（家法同 {@code AgentBuilderService.deleteSupersededDrafts}）。 
     *
     * @param all 全部。
     * @return 返回处理结果。
     */
    static List<McpServerEntry> freeWritingMcpCandidates(List<McpServiceConfig> all) {
        List<McpServerEntry> out = new java.util.ArrayList<>();
        if (all == null) {
            return out;
        }
        for (McpServiceConfig c : all) {
            if (c == null || c.getName() == null || c.getName().isBlank()) {
                continue;
            }
            McpServerEntry e = new McpServerEntry();
            e.setName(c.getName());
            out.add(e);
        }
        return out;
    }

    /**
     * 智能体驱动知识库下发（2026-09-06 调整：岗位已废弃，KB 直接跟智能体关联）。
     *  下发 = 发布编排"数据源配置"选定的 KB（definition_json 的 kb[]，按名关联）
     *  ∩ 注册表当前仍存在且启用的 KB（过滤已删除/停用的陈旧引用，避免下发死名字）
     *  + 用户个人 KB（user: 前缀，用户级能力与智能体无关，但受 A4 检索能力勾选门约束：
     *  def 声明了 retrieval 勾选且未勾 rag 时不挂载——DB 拉取型场景（如 EDD 仅勾 mcp-database）
     *  挂上用户 KB 会让 ReportAgentFactory 误判"已接知识库"，召回为空触发写作拒绝）。
     *  智能体未关联任何 KB 时不下发公共 KB——原"未绑岗位默认下发全部公共 KB"兜底随之删除，
     *  发布时没选就是没关联，不再全量兜底（如 示例智能体A 发布时 kb=[]，此前被兜底挂上「示例知识库」）。
     *  <p>统一知识库多选（2026-10-09）：会话绑定一组 KB（conversation.selected_kb，JSON 数组）时
     *  检索名单=def 库 ∪ 绑定集（逐个活查过滤失效库）；未绑定=仅 def 库（拍板「不勾库=仅智能体
     *  自带库」，旧「未绑全量并入用户私有库」分支已删——多库隔离语义下全量并入必串数据）。 
     *
     * @param agentId 智能体ID。
     * @param userId 用户ID。
     * @param sessionId 会话ID。
     * @return 返回处理结果。
     */
    private List<String> resolveKnowledgeBasesForAgent(String agentId, String userId, String sessionId) {
        return sessionKbNames(agentId, userId, sessionId);
    }

    /**
     * {@link #resolveKnowledgeBasesForAgent} 与 {@link #resolveKnowledgeBaseDetails}（A2A 下发）共用的
     *  KB 名单装配：def 库 ∪ 会话绑定集（多选，逐个活查过滤）。抽取共用防两条下发链路口径漂移。 
     *
     * @param agentId 智能体ID。
     * @param userId 用户ID。
     * @param sessionId 会话ID。
     * @return 返回会话知识库名称列表的结果。
     */
    private List<String> sessionKbNames(String agentId, String userId, String sessionId) {
        // 1. 智能体自身关联的 KB（def.kb 快照为权威，岗位反查逻辑废弃）
        java.util.Set<String> defNames = agentKbNamesFromDef(agentId);

        // 2. 会话绑定集（统一知识库多选 2026-10-09）——受检索能力勾选门约束，逐个活查过滤失效库
        //   （不勾库/未勾 rag 智能体=仅 def 库；绑定库失效剔除不回落——隔离语义优先于可用性）
        if (userId == null || !kbSourceChecked(agentId)) {
            return new java.util.ArrayList<>(defNames);
        }
        java.util.List<String> boundKbs = new java.util.ArrayList<>();
        for (String kb : ConversationService.parseBoundKbNames(
                conversationService.findSelectedKb(sessionId).orElse(null))) {
            if (isBoundKbLive(kb, userId)) {
                boundKbs.add(kb);
            }
        }
        return sessionKbDecision(defNames, boundKbs);
    }

    /**
     * 会话 KB 名单决策核心（统一知识库多选 2026-10-09，static 纯函数可直测）：
     * def 库 ∪ 会话绑定集（绑定集由调用方逐个活查过滤——失效库已在装配层剔除，此处纯合并）。
     * <ul>
     *   <li>有绑定：并入绑定集（与 def 库同名时 Set 去重天然幂等）</li>
     *   <li>无绑定：仅 def 库（2026-10-09 拍板「不勾库=仅智能体自带库」——删除旧「未绑定全量
     *       并入用户私有库」分支，多库隔离语义下全量并入必串数据）</li>
     * </ul>
     *
     * @param defKbNames 定义知识库名称列表。
     * @param boundKbs 参数 boundKbs。
     * @return 返回处理结果。
     */
    static List<String> sessionKbDecision(java.util.Collection<String> defKbNames,
                                          java.util.Collection<String> boundKbs) {
        java.util.Set<String> names = new java.util.LinkedHashSet<>(defKbNames);  // 去重保序
        names.addAll(boundKbs);
        return new java.util.ArrayList<>(names);
    }

    /**
     * 绑定库当下是否仍然有效（每次检索名单装配时活查，不信绑定时的一次性校验）：
     * 绑定值在绑定时刻已归一化，此处「重新归一非空」⟺「仍有效」——同一校验函数复跑：
     * "user:库名"→ 仍是当前用户的 active 私有库（归属复检防绑后被删/他人同名库接管——
     * InternalKbClient.Factory.create 按名全局查，归属把关必须在这层做）；
     * 平台库 → 注册表中仍 active 且挂连接。失效返回 false（调用方不并入，不回落全量）。
     *
     * @param boundKb 已绑定知识库。
     * @param userId 用户ID。
     * @return 返回布尔结果。
     */
    private boolean isBoundKbLive(String boundKb, String userId) {
        return normalizeSelectedKb(boundKb, userId) != null;
    }

    /**
     * 读取智能体定义里关联的 KB 名（def.kb），并过滤掉注册表中已删除/停用的。
     *  单独抽方法：进程内 pregel 三处与 A2A 下发一处共用，方法内自查定义（调用方不必传 def）。 
     *
     * @param agentId 智能体ID。
     * @return 返回智能体知识库名称列表源定义的结果。
     */
    private java.util.Set<String> agentKbNamesFromDef(String agentId) {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        // 注册表当前可用 KB 名集合（过滤基准：已删除/停用的 KB 名不下发）
        java.util.Set<String> liveKbNames = knowledgeBaseRegistry.listAll().stream()
                .map(com.openjiuwen.lead.admin.knowledge.KnowledgeBaseEntity::getName)
                .collect(java.util.stream.Collectors.toSet());
        try {
            var defEntity = agentBuilderService.getByAgentId(agentId);
            if (defEntity == null) {
                return names;
            }
            AgentDefinition def = AgentDefinition.fromJson(defEntity.getDefinitionJson());
            // A4 门收口（!333 旁路洞）：capabilities.retrieval 已声明且未勾 rag → def.kb 公共 KB
            // 一并不下发（与下方 step2 用户 KB 同口径）。否则「先勾 rag 选了公共 KB、后改勾仅
            // mcp-database 再发布」的 stale def.kb 照发 → kbClient 非空 + 空召回 →「拒绝开始写作」复发。
            if (retrievalDeclaredWithoutRag(def)) {
                log.warn("agentKbNamesFromDef: def.kb not dispatched (capabilities.retrieval rag not checked) agent={} "
                        + "kbCount={}",
                        agentId, def.getKb() == null ? 0 : def.getKb().size());
                return names;
            }
            // 自由写作 KB=def 配置语义（2026-10-13 拍板「配了才查，没配不查任何库」）：
            // 旧「def.kb 留空→回落注册表全量」分支已删——与 #865「不勾库=仅 def 库」的隔离语义
            // 冲突（全量并入必串数据，示例生物医药公司混入实证）。def.kb 为空 → 走下面的空过滤路径自然得空集。
            // MCP 侧回落（useDynamicMcpCandidates/mergeRuntimeMcpIntoDef）不受影响，自由写作随写随搜靠它。
            if (def.getKb() == null) {
                return names;
            }
            for (var kb : def.getKb()) {
                if (kb != null && kb.getName() != null && liveKbNames.contains(kb.getName())) {
                    names.add(kb.getName());
                }
            }
        } catch (IllegalStateException | IllegalArgumentException e) {
            // 边界兜底：def 加载（service 与 JSON 解析）混合
            log.warn("agentKbNamesFromDef: load def kb failed agent={}: {}", agentId, e.getMessage());
        }
        return names;
    }

    /**
     * def 是否「已声明 retrieval 勾选且未勾 rag」（A4 真门控判定，def.kb 与 user: KB 下发两处共用）。
     *  def null / 未声明能力（null/空）→ false（不约束，存量 def 既有行为不变）。 
     *
     * @param def 定义。
     * @return 返回处理结果。
     */
    private static boolean retrievalDeclaredWithoutRag(AgentDefinition def) {
        if (def == null || def.getCapabilities() == null || def.getCapabilities().getRetrieval() == null
                || def.getCapabilities().getRetrieval().isEmpty()) {
            return false;
        }
        return def.getCapabilities().getRetrieval().stream()
                .noneMatch(c -> c != null && "rag".equalsIgnoreCase(c.trim()));
    }

    /**
     * def 是否勾选了 rag（KB）检索渠道（A4 能力勾选门对用户 KB 下发的收口）。
     *  capabilities.retrieval 非空时以勾选为准：未勾 rag → 用户个人 KB 不下发（挂上会让
     *  ReportAgentFactory 误判"已接知识库"，召回空触发写作拒绝，EDD 实证）。
     *  null/空（存量 def 未声明能力）→ 视为已勾，不约束（既有行为不变）。
     *  def 加载/解析失败 → 按已勾处理（宁多下发不误杀，与 agentKbNamesFromDef 的容错口径一致）。 
     *
     * @param agentId 智能体ID。
     * @return 返回处理结果。
     */
    private boolean kbSourceChecked(String agentId) {
        try {
            var defEntity = agentBuilderService.getByAgentId(agentId);
            if (defEntity == null) {
                return true;
            }
            // 宽松 JSON 树解析：AgentDefinition.fromJson 对注册 meta 形态（skills 元素为对象）会抛
            // RuntimeException；这里只用到 capabilities.retrieval，用 JsonNode 判定即可。
            JsonNode retrieval = new ObjectMapper().readTree(defEntity.getDefinitionJson())
                    .path("capabilities").path("retrieval");
            if (!retrieval.isArray() || retrieval.isEmpty()) {
                return true;
            }
            for (JsonNode c : retrieval) {
                if ("rag".equalsIgnoreCase(c.asText("").trim())) {
                    return true;
                }
            }
            return false;
        } catch (IOException | IllegalStateException | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：def 加载（service 与 JSON 解析）混合
            log.warn("kbSourceChecked: load def failed agent={}: {}", agentId, e.getMessage());
            return true;
        }
    }

    /**
     * A2A 路径知识库下发：返回完整连接信息（与 MCP 同模式），供子智能体创建 RemoteKbClient。
     *  公共 KB 和用户 KB 均下发 lead-agent 的 KB 代理地址 + serviceToken，子智能体 HTTP 调代理检索。
     *  2026-09-06 与 {@link #resolveKnowledgeBasesForAgent} 同步调整：KB 直接跟智能体关联
     *  （def.kb，过滤已删除/停用），未关联不下发；岗位反查与全量兜底废弃。
     *  公司库·会话级隔离（2026-10）：与进程内 pregel 路径同口径走 {@link #sessionKbNames}
     *  （会话绑定→只并入选中库），两条下发链路隔离语义一致，防 A2A 子智能体串数据。
     *
     * @param agentId 智能体ID。
     * @param userId 用户ID。
     * @param sessionId 会话ID。
     * @return [{name, baseUrl, token, topK}, ...]
     */
    private List<Map<String, Object>> resolveKnowledgeBaseDetails(String agentId, String userId, String sessionId) {
        List<String> names = sessionKbNames(agentId, userId, sessionId);

        // 3. 构建完整连接信息（子智能体通过 lead-agent KB 代理检索）
        List<Map<String, Object>> result = new java.util.ArrayList<>();
        for (String name : names) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", name);
            entry.put("baseUrl", leadBaseUrl);            // lead-agent 地址
            entry.put("token", serviceToken);             // 内部服务 token
            entry.put("topK", 8);                         // 默认 topK
            result.add(entry);
        }
        log.info("A2A KB details: {} entries for agentId={} userId={} sessionId={}", result.size(), agentId, userId,
                sessionId);
        return result;
    }

    /**
     * 从 session 收集已上传文档引用（key 以 "doc:" 开头的 context 字段）。
     *  补 downloadUrl（完整 URL，子智能体 HTTP 拉文件用）。 
     *
     * @param sessionId 会话ID。
     * @return 返回处理结果。
     */
    private List<Map<String, String>> collectUploadedDocs(String sessionId) {
        List<Map<String, String>> docs = sessionManager.listDocRefs(sessionId);
        // 给每个 doc 补 downloadUrl：lead base url + /api/uploads/download?ref=URLEncode(ref)
        List<Map<String, String>> result = new java.util.ArrayList<>();
        for (Map<String, String> doc : docs) {
            String ref = doc.get("ref");
            String downloadUrl = leadBaseUrl + "/api/uploads/download?ref="
                    + java.net.URLEncoder.encode(ref, java.nio.charset.StandardCharsets.UTF_8);
            Map<String, String> enriched = new LinkedHashMap<>();
            enriched.put("name", doc.get("name"));
            enriched.put("ref", ref);
            enriched.put("downloadUrl", downloadUrl);
            result.add(enriched);
        }
        return result;
    }

    /**
     * 从会话读取最近 N 条 user/assistant 纯文本消息，注入 A2A context 供子 Agent 理解上下文。
     *  过滤掉 chapter/progress/result 等业务 phase 消息，避免污染 LLM 上下文。 
     *
     * @param sessionId 会话ID。
     * @param limit 上限。
     * @return 返回构建会话历史的结果。
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> buildConversationHistory(String sessionId, int limit) {
        try {
            Map<String, Object> conv = conversationService.get(sessionId).orElse(null);
            if (conv == null) {
                return java.util.Collections.emptyList();
            }
            Object msgs = conv.get("messages");
            if (!(msgs instanceof List<?>)) {
                return java.util.Collections.emptyList();
            }
            List<Map<String, Object>> all = new java.util.ArrayList<>();
            for (Object o : (List<?>) msgs) {
                if (!(o instanceof Map<?, ?>)) {
                    continue;
                }
                Map<String, Object> m = (Map<String, Object>) o;
                Object role = m.get("role");
                Object content = m.get("content");
                Object phase = m.get("phase");
                if (!"user".equals(role) && !"assistant".equals(role)) {
                    continue;
                }
                if (content == null || content.toString().isBlank()) {
                    continue;
                }
                if (phase != null) {
                    String p = phase.toString();
                    if (p.startsWith("chapter") || p.startsWith("progress") || p.startsWith("result")) {
                        continue;
                    }
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("role", role);
                item.put("content", content.toString());
                all.add(item);
            }
            if (all.size() <= limit) {
                return all;
            }
            return all.subList(all.size() - limit, all.size());
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：会话消息读写落库，失败不阻断主流程
            log.warn("buildConversationHistory failed: {}", e.getMessage());
            return java.util.Collections.emptyList();
        }
    }

    /**
     * 欢迎页闲聊历史转存进会话（路由命中后调；轮次=SmallTalkHistoryBuffer 的 {role,content} 旧→新）。
     *  平台侧回答标「平台助手」（与已绑定分支拦截回答同口径）。转存后：①历史会话可追溯起因
     *  （首条 user 顺带成为会话标题，不再是"第一个"）；②HTTP A2A 路径 buildSendMessage 的
     *  conversationHistory 自然带上前情。失败不阻塞路由（catch 降级）。 
     *
     * @param sessionId 会话ID。
     * @param rounds 轮次。
     */
    private void persistSmallTalkHistory(String sessionId, List<Map<String, Object>> rounds) {
        if (rounds == null || rounds.isEmpty() || sessionId == null || sessionId.isBlank()) {
            return;
        }
        try {
            for (Map<String, Object> m : rounds) {
                String role = String.valueOf(m.get("role"));
                String content = m.get("content") == null ? "" : String.valueOf(m.get("content"));
                if (content.isBlank()) {
                    continue;
                }
                if ("user".equals(role)) {
                    conversationService.appendMessage(sessionId, "user", content, null);
                } else if ("assistant".equals(role)) {
                    conversationService.appendMessage(sessionId, "assistant", content, "平台助手");
                } else {
                    // 其余角色无需转存进会话（G.CTL.02 补全末尾 else，行为不变）
                    log.debug("persistSmallTalkHistory: skip non user/assistant role {}", role);
                }
            }
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：会话消息读写落库，失败不阻断主流程
            log.warn("persist smalltalk history failed: {}", e.getMessage());
        }
    }

    /**
     * 欢迎页闲聊转正的首轮 query 拼装：internal://example.internal 路径的 DeepAgent 协调层只看 query 文本
     *  （意图/主题全靠它），首跑会话 checkpointer 为空，不拼背景则只见"第一个"不知前情
     *  （2026-09-27 用户实证）。无闲聊历史原样返回（工作台直发首条消息自带完整指令；
     *  后续轮 checkpointer 已有上下文，也只有路由命中那一次带轮次，不重复注入）。 
     *
     * @param smallTalkRounds 参数 smallTalkRounds。
     * @param userMessage 用户消息。
     * @return 返回处理结果。
     */
    private String composeFirstRoundQuery(List<Map<String, Object>> smallTalkRounds, String userMessage) {
        if (smallTalkRounds == null || smallTalkRounds.isEmpty()) {
            return userMessage;
        }
        StringBuilder sb = new StringBuilder("【会话背景】用户此前在欢迎页与平台助手的对话（本轮起转入写作智能体处理）：\n");
        for (Map<String, Object> m : smallTalkRounds) {
            String role = String.valueOf(m.get("role"));
            String content = m.get("content") == null ? "" : String.valueOf(m.get("content"));
            if (content.isBlank()) {
                continue;
            }
            sb.append("user".equals(role) ? "用户：" : "平台助手：").append(content).append('\n');
        }
        sb.append("【当前输入】").append(userMessage);
        return sb.toString();
    }

    /**
     * 构造 A2A ResumeInteraction payload（C1 HITL 恢复）。 
     *
     * @param contextId 上下文ID。
     * @param req 请求。
     * @return 返回处理结果。
     * @throws JsonProcessingException payload 序列化失败。
     */
    private String buildResumePayload(String contextId, ResumeRequest req) throws JsonProcessingException {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("jsonrpc", "2.0");
        payload.put("id", UUID.randomUUID().toString());
        payload.put("method", "ResumeInteraction");
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "ROLE_USER");
        message.put("contextId", contextId);
        message.put("parts", List.of(Map.of("text", req.getDecision() == null ? "" : req.getDecision())));
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (req.getInteractionId() != null) {
            metadata.put("interaction_id", req.getInteractionId());
        }
        if (req.getDecision() != null) {
            metadata.put("decision", req.getDecision());
        }
        if (req.getFeedback() != null) {
            metadata.put("feedback", req.getFeedback());
        }
        if (req.getExpectedRevision() != null) {
            metadata.put("expected_revision", req.getExpectedRevision());
        }
        if (!metadata.isEmpty()) {
            message.put("metadata", metadata);
        }
        payload.put("params", Map.of("message", message));
        return mapper.writeValueAsString(payload);
    }

    /**
     * JSON 请求头（C5 认证透传 header 也加这里）。 
     *
     * @return 返回JSON请求头的结果。
     */
    private HttpHeaders jsonHeaders() {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }

    /**
     * 构造带认证透传 header 的 HttpEntity（C5：X-User-Id/X-User-Role/X-Tenant-Id/X-Service-Token）。 
     *
     * @param payload 负载。
     * @param userId 用户ID。
     * @param role 岗位。
     * @param tenantId 租户ID。
     * @return 返回认证实体的结果。
     */
    private HttpEntity<String> authEntity(String payload, String userId, String role, String tenantId) {
        HttpHeaders h = jsonHeaders();
        if (userId != null) {
            h.set("X-User-Id", userId);
        }
        if (role != null) {
            h.set("X-User-Role", role);
        }
        if (tenantId != null) {
            h.set("X-Tenant-Id", tenantId);
        }
        h.set("X-Service-Token", serviceToken); // 框架→子Agent 内部调用凭证（读配置，与 JwtAuthFilter 同源）
        return new HttpEntity<>(payload, h);
    }

    /**
     * 确保会话存在：sessionId 作为 conversation id，不存在则自动创建（前端 thread.id 与后端 conversation id 对齐）。
     *
     * <p>详见 {@link ConversationInitRequest}：知识库绑定、agentType 回写与写作模型卡落库的口径均在那里说明。</p>
     *
     * @param req 会话初始化上下文（参数对象）。
     */
    private void ensureConversation(ConversationInitRequest req) {
        String sessionId = req.sessionId();
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        String boundKbJson = resolveBoundKbJson(req).orElse(null);
        String agentName = req.entry() != null ? req.entry().getDisplayName() : null;
        if (conversationService.exists(sessionId)) {
            updateExistingConversation(req, agentName, boundKbJson);
            return;
        }
        createConversation(req, agentName, boundKbJson);
    }

    /**
     * 组装会话初始化上下文（ChatRequest → 参数对象）。
     *
     * @param sessionId 会话ID。
     * @param req 请求。
     * @param agentType 智能体类型（未确定时可为 null）。
     * @param entry 命中的智能体（可为 null）。
     * @return 会话初始化上下文。
     */
    private static ConversationInitRequest conversationInit(String sessionId, ChatRequest req, String agentType,
            RegistryService.AgentEntry entry) {
        return new ConversationInitRequest(sessionId, req.getUserId(), req.getRole(), agentType, entry,
            req.getModelConfigId(), req.getSelectedKbName(), req.getSelectedKbNames());
    }

    /**
     * 知识库绑定集装配：数组 ∪ legacy 单值 → 逐个归一（越权/非法剔除）→ 去重保序。
     *
     * @param req 会话初始化上下文。
     * @return 合法绑定集的 JSON 数组串；无合法项时为 empty（可空语义由调用方 orElse 承接）。
     */
    private Optional<String> resolveBoundKbJson(ConversationInitRequest req) {
        java.util.List<String> rawKbs = new java.util.ArrayList<>();
        if (req.selectedKbNames() != null) {
            for (String kb : req.selectedKbNames()) {
                if (kb != null && !kb.isBlank()) {
                    rawKbs.add(kb.trim());
                }
            }
        }
        if (req.selectedKbName() != null && !req.selectedKbName().isBlank()) {
            rawKbs.add(req.selectedKbName().trim());
        }
        java.util.List<String> boundKbs = new java.util.ArrayList<>();
        for (String raw : rawKbs) {
            String n = normalizeSelectedKb(raw, req.userId());
            if (n != null && !boundKbs.contains(n)) {
                boundKbs.add(n);
            }
        }
        if (!rawKbs.isEmpty() && boundKbs.isEmpty()) {
            log.warn("selectedKbNames={} validate failed (unauthorized/kb not found/disabled), session {} does not "
                    + "bind knowledge base", rawKbs, req.sessionId());
        }
        return boundKbs.isEmpty() ? Optional.empty() : ConversationService.boundKbsToJson(boundKbs);
    }

    /**
     * 已存在会话：路由确定后(agentType 非空)回写 agent_type/agent_name，并按 fill-if-empty 补绑知识库。
     *
     * @param req 会话初始化上下文。
     * @param agentName 智能体显示名（可为 null）。
     * @param boundKbJson 合法绑定集 JSON（可为 null）。
     */
    private void updateExistingConversation(ConversationInitRequest req, String agentName, String boundKbJson) {
        String sessionId = req.sessionId();
        String agentType = req.agentType();
        if (agentType != null && !agentType.isBlank()) {
            try {
                Map<String, Object> upd = new LinkedHashMap<>();
                upd.put("agentType", agentType);
                if (agentName != null) {
                    upd.put("agentName", agentName);
                }
                conversationService.update(sessionId, upd);
            } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
                // 边界兜底：会话消息读写落库，失败不阻断主流程
                log.warn("Update conversation agent failed: {} - {}", sessionId, e.getMessage());
            }
        }
        // 补绑（fill-if-empty）：已绑会话由 service 层忽略（D2 禁换）
        if (boundKbJson != null) {
            conversationService.bindSelectedKbIfAbsent(sessionId, boundKbJson);
        }
    }

    /**
     * 新建会话并落库首条消息携带的 agentType / 写作模型卡 / 知识库绑定集。
     *
     * @param req 会话初始化上下文。
     * @param agentName 智能体显示名（可为 null）。
     * @param boundKbJson 合法绑定集 JSON（可为 null）。
     */
    private void createConversation(ConversationInitRequest req, String agentName, String boundKbJson) {
        String sessionId = req.sessionId();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", sessionId);
        body.put("userId", req.userId());
        body.put("role", req.role());
        body.put("agentType", req.agentType());
        if (agentName != null) {
            body.put("agentName", agentName);
        }
        // 写作模型卡选择随首条消息落库：新会话建库即绑定会话覆盖（写作链吃用户切换的模型）
        if (req.modelConfigId() != null && !req.modelConfigId().isBlank()) {
            body.put("modelConfigId", req.modelConfigId());
        }
        // 知识库绑定集随首条携带选库的消息落库（normalizeSelectedKb 已逐个校验，JSON 数组串）
        if (boundKbJson != null) {
            body.put("selectedKb", boundKbJson);
        }
        try {
            conversationService.create(body);
            log.debug("Auto-created conversation: {} (user={}, agent={}, kb={})", sessionId, req.userId(),
                    req.agentType(), boundKbJson);
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：会话消息读写落库，失败不阻断主流程
            log.warn("Auto-create conversation failed: {} - {}", sessionId, e.getMessage());
        }
    }

    /**
     * 会话初始化上下文（参数对象，用于收敛方法参数个数）。
     *
     * <p>知识库绑定（统一知识库多选 2026-10-09）：候选 = selectedKbNames 数组 ∪ selectedKbName
     * （legacy 单值兼容），逐个经 normalizeSelectedKb 校验（私有库归属/平台库 active+挂连接——
     * 越权/失效剔除、合法去重保序）；合法集非空 → 绑 JSON 数组（未建随 create 落库，已建未绑补绑，
     * 已绑忽略——D2 禁换，前后端双保险的后端侧）；候选非空但全部非法 → warn 丢弃绑定（不阻断消息流）。</p>
     *
     * @param sessionId 会话ID。
     * @param userId 用户ID。
     * @param role 岗位。
     * @param agentType 智能体类型。
     * @param entry 条目。
     * @param modelConfigId 模型配置ID。
     * @param selectedKbName 已选知识库名称（legacy 单值）。
     * @param selectedKbNames 已选知识库名称列表。
     */
    private record ConversationInitRequest(String sessionId, String userId, String role, String agentType,
            RegistryService.AgentEntry entry, String modelConfigId, String selectedKbName,
            java.util.List<String> selectedKbNames) {
    }

    /**
     * 知识库绑定值校验+归一（单库，逐个复用）：入参=ChatRequest.selectedKbNames 数组元素（或 legacy
     * selectedKbName）的原始值，出参=可落库的 KB 路由名或 null（不合法/越权 → null，调用方剔除后
     * 绑定，不阻断消息流）。归属域（当前用户 active 私有库名 / 平台可用库名）由本方法从仓储收集后
     * 委托 {@link #normalizeSelectedKbValue}（static 纯函数可直测）。
     *
     * @param raw 原始。
     * @param userId 用户ID。
     * @return 返回归一化已选知识库的结果。
     */
    private String normalizeSelectedKb(String raw, String userId) {
        return normalizeSelectedKbValue(raw, ownedUserKbNames(userId), livePlatformKbNames()).orElse(null);
    }

    /**
     * 当前用户 active 私有库名集合（归属校验域——防越权绑别人的库）。 
     *
     * @param userId 用户ID。
     * @return 返回处理结果。
     */
    private java.util.Set<String> ownedUserKbNames(String userId) {
        if (userId == null) {
            return java.util.Set.of();
        }
        return userKbRepo.findByUserIdAndStatus(userId, "active").stream()
                .map(com.openjiuwen.lead.user.UserKnowledgeBaseEntity::getName)
                .collect(java.util.stream.Collectors.toSet());
    }

    /**
     * 平台可用库名集合（active——registry 只缓存 active，且挂了 RAG 连接才可检索）。 
     *
     * @return 返回处理结果。
     */
    private java.util.Set<String> livePlatformKbNames() {
        return knowledgeBaseRegistry.listAll().stream()
                .filter(kb -> kb.getRagConnectionId() != null)
                .map(com.openjiuwen.lead.admin.knowledge.KnowledgeBaseEntity::getName)
                .collect(java.util.stream.Collectors.toSet());
    }

    /**
     * 绑定值归一核心（static 纯函数可直测）：
     * <ul>
     *   <li>"user:库名"：库名必须在 <b>当前用户</b>的 active 私有库集合内（归属校验——
     *       InternalKbClient.Factory.create 按名全局查，归属把关必须在这层做，防越权绑别人的库）；
     *       userId 为空（无 JWT 的直连调用）→ 私有库一律不认</li>
     *   <li>"库名"（无前缀）：必须在平台可用库集合内（active + 挂连接；D4 平台库不做权限限制）</li>
     * </ul>
     * 合法返回原值（user: 前缀形态或平台库名），非法返回 null。
     *
     * @param raw 原始。
     * @param ownedUserKbNames 参数 ownedUserKbNames。
     * @param livePlatformKbNames 参数 livePlatformKbNames。
     * @return 返回归一化已选知识库值的结果。
     */
    static java.util.Optional<String> normalizeSelectedKbValue(String raw,
                                           java.util.Set<String> ownedUserKbNames,
                                           java.util.Set<String> livePlatformKbNames) {
        if (raw == null || raw.isBlank()) {
            return java.util.Optional.empty();
        }
        String name = raw.trim();
        if (name.startsWith("user:")) {
            String realName = name.substring(5);
            return realName.isBlank() ? java.util.Optional.empty()
                    : (ownedUserKbNames != null && ownedUserKbNames.contains(realName)
                            ? java.util.Optional.of(name) : java.util.Optional.empty());
        }
        return livePlatformKbNames != null && livePlatformKbNames.contains(name)
                ? java.util.Optional.of(name) : java.util.Optional.empty();
    }

    /**
     * 取会话最近若干条历史消息（供意图识别带上下文）。
     * <p>当前用户消息在意图识别后才落库（streamFromAgent/chat 里 appendMessage），故历史不含当前消息，
     * 正好由路由模型自行拼入。取最近 6 条（约 3 轮）够提供追问语境又不致过长。
     * <p>assistant 消息可能为完整报告（数千字），IntentRouterAgent 内部会截断到 200 字符，此处原样返回不截断。
     * <p>意图路由用历史：会话历史优先（已绑定会话的闲聊已落库）；欢迎页闲聊不建会话，
     * 用 SmallTalkHistoryBuffer 兜底续多轮上下文（2026-09-17 修复闲聊上下文丢失）。
     *
     * @param sessionId 会话ID。
     * @return 最近历史消息列表；会话无历史时返回闲聊缓冲的兜底历史，均无则为空列表。
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> historyForIntentRouting(String sessionId) {
        List<Map<String, Object>> conv = recentHistory(sessionId);
        if (!conv.isEmpty()) {
            return conv;
        }
        return smallTalkHistoryBuffer.history(sessionId);
    }

    private List<Map<String, Object>> recentHistory(String sessionId) {
        if (sessionId == null || sessionId.isBlank() || !conversationService.exists(sessionId)) {
            return java.util.List.of();
        }
        try {
            Map<String, Object> conv = conversationService.get(sessionId).orElse(null);
            if (conv == null) {
                return java.util.List.of();
            }
            Object msgs = conv.get("messages");
            if (!(msgs instanceof List<?> list) || list.isEmpty()) {
                return java.util.List.of();
            }
            List<Map<String, Object>> all = (List<Map<String, Object>>) list;
            int from = Math.max(0, all.size() - 12); // 最近 12 条（确保原始报告生成请求不被截断）
            return new java.util.ArrayList<>(all.subList(from, all.size()));
        } catch (IllegalStateException | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：会话消息读写落库，失败不阻断主流程
            log.debug("recentHistory read failed for {}: {}", sessionId, e.getMessage());
            return java.util.List.of();
        }
    }

    /**
     * 从 endpoint URL 反查 agentId（记录调用统计用，简化：遍历注册中心）。 
     *
     * @param endpoint 端点。
     * @return 返回处理结果。
     */
    private java.util.Optional<String> extractAgentIdFromEndpoint(String endpoint) {
        if (endpoint == null) {
            return java.util.Optional.empty();
        }
        for (RegistryService.AgentEntry e : registry.listAll()) {
            if (endpoint.equals(e.getEndpoint())) {
                return java.util.Optional.of(e.getAgentId());
            }
        }
        return java.util.Optional.empty();
    }

    /**
     * 从同步 JSON-RPC 响应提取 artifact 文本。 
     *
     * @param body 请求体。
     * @return 返回处理结果。
     */
    private java.util.Optional<String> extractArtifactText(String body) {
        try {
            JsonNode root = mapper.readTree(body);
            JsonNode error = root.path("error");
            if (!error.isMissingNode()) {
                return java.util.Optional.of("子 Agent 返回错误：" + error.path("message").asText());
            }
            JsonNode artifacts = root.path("result").path("task").path("artifacts");
            if (artifacts.isMissingNode() || !artifacts.isArray()) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(joinArtifactParts(artifacts));
        } catch (JsonProcessingException e) {
            log.warn("Failed to parse A2A response: {}", e.getMessage());
            return java.util.Optional.empty();
        }
    }

    /**
     * 拼接全部 artifact 的 text 分片。
     *
     * @param artifacts artifacts 数组。
     * @return 拼接后的文本。
     */
    private static String joinArtifactParts(JsonNode artifacts) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode art : artifacts) {
            appendArtifactPartText(art, sb);
        }
        return sb.toString();
    }

    /**
     * 把单个 artifact 的 parts[].text 追加到缓冲区。
     *
     * @param art 单个 artifact。
     * @param sb 输出缓冲。
     */
    private static void appendArtifactPartText(JsonNode art, StringBuilder sb) {
        JsonNode parts = art.path("parts");
        if (!parts.isArray()) {
            return;
        }
        for (JsonNode p : parts) {
            if (p.has("text")) {
                sb.append(p.get("text").asText());
            }
        }
    }

    private String extractState(String body) {
        try {
            return mapper.readTree(body).path("result").path("task").path("status")
                    .path("state").asText("UNKNOWN");
        } catch (JsonProcessingException e) {
            return "UNKNOWN";
        }
    }

    /**
     * ChatRequest 定义。
     */
    public static class ChatRequest {
        /**
         * 用户ID。
         */
        private String userId;

        /**
         * 岗位。
         */
        private String role;

        /**
         * 租户ID。
         */
        private String tenantId;   // C5/C11 多租户（单租户可空）

        /**
         * 会话ID。
         */
        private String sessionId;

        /**
         * 消息。
         */
        private String message;

        /**
         * 智能体类型。
         */
        private String agentType;  // 前端业务类型 ivr/credit/allocation（自动建会话时落库）

        /**
         * 模型配置ID。
         */
        private String modelConfigId;  // 写作模型卡选择（用户侧会话覆盖）：首条消息建会话时落库，

        // 新会话全文写作也能吃用户切换的写作模型（2026-09-13）
        /**
         * 已选知识库名称。
         */
        private String selectedKbName; // 公司库会话绑定（公司库·会话级隔离 2026-10）：KB 路由名

                                    // （私有库 "user:库名"/平台库 "库名"）。首条携带它的消息把库绑到会话
                                    // （校验+禁换见 ensureConversation/normalizeSelectedKb），旧请求不传零影响。
                                    // 统一知识库多选（2026-10-09）后为 legacy 兼容字段——仍在
        // ensureConversation 并入绑定候选，新前端一律走 selectedKbNames。
        /**
         * 已选知识库名称列表。
         */
        private java.util.List<String> selectedKbNames; // 统一知识库多选（2026-10-09 拍板）：KB 路由名数组

                                    // （可多选、跨私有/平台混选）。首条携带它的消息把绑定集绑到会话
        // （逐个校验+禁换见 ensureConversation），不传/空数组=不绑定（仅智能体自带库）。
        /**
         * 章节列表。
         */
        @JsonProperty("sections")
        private boolean isSections;  // 前端按节渲染能力协商（2026-09-22）：body sections:true 或 URL
                                // ?sections=1。true=本章正文走 chapter_section 命名事件（带节号），
        // legacy chapter_chN 正文流下线；false=legacy 行为逐字节不变。

        // --- getter/setter ---
        public String getUserId() {
            return userId;
        }
        public void setUserId(String userId) {
            this.userId = userId;
        }
        public String getRole() {
            return role;
        }
        public void setRole(String role) {
            this.role = role;
        }
        public String getTenantId() {
            return tenantId;
        }
        public void setTenantId(String tenantId) {
            this.tenantId = tenantId;
        }
        public String getSessionId() {
            return sessionId;
        }
        public void setSessionId(String sessionId) {
            this.sessionId = sessionId;
        }
        public String getMessage() {
            return message;
        }
        public void setMessage(String message) {
            this.message = message;
        }
        public String getAgentType() {
            return agentType;
        }
        public void setAgentType(String agentType) {
            this.agentType = agentType;
        }
        public String getModelConfigId() {
            return modelConfigId;
        }
        public void setModelConfigId(String modelConfigId) {
            this.modelConfigId = modelConfigId;
        }
        public String getSelectedKbName() {
            return selectedKbName;
        }
        public void setSelectedKbName(String selectedKbName) {
            this.selectedKbName = selectedKbName;
        }
        public java.util.List<String> getSelectedKbNames() {
            return selectedKbNames;
        }
        public void setSelectedKbNames(java.util.List<String> selectedKbNames) {
            this.selectedKbNames = selectedKbNames;
        }
        public boolean isSections() {
            return isSections;
        }
        public void setSections(boolean isSections) {
            this.isSections = isSections;
        }
    }

    /**
     * ChatResponse 定义。
     */
    public static class ChatResponse {
        /**
         * 会话ID。
         */
        private String sessionId;

        /**
         * 消息。
         */
        private String message;

        /**
         * 智能体端点。
         */
        private String agentEndpoint;

        public ChatResponse(String sessionId, String message, String agentEndpoint) {
            this.sessionId = sessionId;
            this.message = message;
            this.agentEndpoint = agentEndpoint;
        }

        // --- getter/setter ---
        public String getSessionId() {
            return sessionId;
        }
        public void setSessionId(String sessionId) {
            this.sessionId = sessionId;
        }
        public String getMessage() {
            return message;
        }
        public void setMessage(String message) {
            this.message = message;
        }
        public String getAgentEndpoint() {
            return agentEndpoint;
        }
        public void setAgentEndpoint(String agentEndpoint) {
            this.agentEndpoint = agentEndpoint;
        }
    }

    /** C1 HITL 恢复请求。 */
    public static class ResumeRequest {
        /**
         * interactionId 字段。
         */
        private String interactionId;    // 中断 ID（可空）

        /**
         * decision 字段。
         */
        private String decision;         // approve/reject/modify

        /**
         * feedback 字段。
         */
        private String feedback;         // 用户修改意见（可空）

        /**
         * expectedRevision 字段。
         */
        private Long expectedRevision;   // 子 Agent 内部 CAS 校验用（可空）

        /**
         * String 字段。
         */
        private Map<String, Object> payload;  // 用户填写的表单数据（可空）

        // --- getter/setter ---
        public String getInteractionId() {
            return interactionId;
        }
        public void setInteractionId(String interactionId) {
            this.interactionId = interactionId;
        }
        public String getDecision() {
            return decision;
        }
        public void setDecision(String decision) {
            this.decision = decision;
        }
        public String getFeedback() {
            return feedback;
        }
        public void setFeedback(String feedback) {
            this.feedback = feedback;
        }
        public Long getExpectedRevision() {
            return expectedRevision;
        }
        public void setExpectedRevision(Long expectedRevision) {
            this.expectedRevision = expectedRevision;
        }
        public Map<String, Object> getPayload() {
            return payload;
        }
        public void setPayload(Map<String, Object> payload) {
            this.payload = payload;
        }
    }
}
