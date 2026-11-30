/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.tools;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;
import com.openjiuwen.agents.multimodal.ObservationToolServices;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.harness.tools.ToolOutput;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tool {@code document_extract}: dedicated structured content extraction over document page images.
 *
 * <p>One slow-reading model pass produces a faithful structured description of the pages
 * (layout, charts, tables, figures, watermarks/headers/footers, and text with every number
 * plus the quantity it refers to and its location). The description is returned as tool
 * message text for a later answer pass; the tool itself never answers questions. The prompt
 * requires illegible regions to be marked instead of guessed, so downstream answers are not
 * grounded on fabricated values.</p>
 *
 * <p>Intended two-stage usage with {@code vote_answer}: extract first, then pass the
 * description as {@code vote_answer}'s optional {@code context}; the answer stage is
 * instructed to trust the images over the description when they conflict.</p>
 *
 * <p>Image sources follow the shared material convention (local path, http(s) URL, data URL
 * or {@code asset:<id>}) and go through the shared preprocessing chain like
 * {@code vote_answer}, so EXIF orientation is normalized and the longest side is capped at
 * default clarity.</p>
 *
 * @since 0.1.3
 */
public class DocumentExtractTool extends Tool {
    private static final Logger LOG = LoggerFactory.getLogger(DocumentExtractTool.class);

    private static final String TOOL_NAME = "document_extract";
    private static final int MAX_IMAGES_PER_CALL = 20;
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(300);
    private static final String THREAD_NAME_PREFIX = "document-extract";

    // 提取提示词：一次专门的"慢读做笔记"通道。分类法为本模块自行撰写；读不清必须显式
    // 标注而不是猜测，避免后续答题建立在编造值上。
    private static final String EXTRACT_SYSTEM = "You are a document image content extraction assistant. "
            + "Produce a faithful, structured description of the given document page images, in page order. "
            + "Describe only what is visible; never interpret, answer questions or invent values.\n\n"
            + "Cover every category that is present:\n"
            + " (1) LAYOUT: the regions and sections of each page and where they sit (top/bottom/left/right).\n"
            + " (2) CHARTS: for each chart its type, title, axis labels and the key values or trends shown.\n"
            + " (3) TABLES: for each table its title, column headers, rows and cell values.\n"
            + " (4) FIGURES AND ILLUSTRATIONS: what each one depicts.\n"
            + " (5) WATERMARKS, HEADERS, FOOTERS AND PAGE NUMBERS.\n"
            + " (6) TEXT AND NUMBERS: all prominent text, and every number together with the quantity it "
            + "refers to and where it appears.\n\n"
            + "Be specific and quantitative: transcribe exact values and their locations. When a region is "
            + "illegible or ambiguous, state that explicitly instead of guessing.";

    private static final String EXTRACT_INSTRUCTION = "Extract the structured content of these document page images, "
            + "in page order.";

    private final Model model;
    private final ObservationToolServices services;
    private final Duration timeout;

    /**
     * Create the tool with the default card id; the deadline comes from the
     * {@code DOCUMENT_EXTRACT_TIMEOUT_SECONDS} environment variable.
     *
     * @param services shared service bundle whose material service resolves the image sources
     * @param model    vision model used for the extraction pass
     */
    public DocumentExtractTool(ObservationToolServices services, Model model) {
        this(TOOL_NAME, services, model);
    }

    /**
     * Create the tool with an explicit card id; the deadline comes from the environment.
     *
     * @param cardId   card identifier used by the tool registry
     * @param services shared service bundle whose material service resolves the image sources
     * @param model    vision model used for the extraction pass
     */
    public DocumentExtractTool(String cardId, ObservationToolServices services, Model model) {
        this(cardId, services, model,
                Duration.ofSeconds(parsePositiveSeconds(System.getenv("DOCUMENT_EXTRACT_TIMEOUT_SECONDS"),
                        (int) DEFAULT_TIMEOUT.getSeconds())));
    }

    /**
     * Create the tool with an explicit card id and deadline.
     *
     * @param cardId   card identifier used by the tool registry
     * @param services shared service bundle whose material service resolves the image sources
     * @param model    vision model used for the extraction pass
     * @param timeout  deadline of one extraction call; non-positive falls back to the default
     */
    public DocumentExtractTool(String cardId, ObservationToolServices services, Model model, Duration timeout) {
        super(buildCard(cardId));
        this.model = model;
        this.services = services;
        this.timeout = timeout == null || timeout.isZero() || timeout.isNegative() ? DEFAULT_TIMEOUT : timeout;
    }

    /**
     * Build the tool card and input schema.
     *
     * @param cardId card identifier
     * @return the tool card
     */
    private static ToolCard buildCard(String cardId) {
        Map<String, Object> imagesProp = ImageToolSupport.typedProperty("array",
                "页面图片来源列表：本地路径、http(s) URL、data URL 或 asset:<assetId> 引用；最多 " + MAX_IMAGES_PER_CALL + " 张，超限显式失败");
        imagesProp.put("items", ImageToolSupport.typedProperty("string", "单个图片来源"));

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("images", imagesProp);
        properties.put("focus", ImageToolSupport.typedProperty("string", "可选：额外提取关注点（如某张表格、票面合计金额），追加到提取指令"));

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("images"));

        return ToolCard.builder().id(cardId).name(TOOL_NAME)
                .description(
                        "对文档页面图片做结构化内容提取（慢读做笔记）：按版面/图表/表格/图形/水印页眉页脚页码/" + "文本与数字六类输出忠实描述，数字带所指数量与位置；只描述不作答，读不清显式标注不猜测。"
                                + "两阶段问答：先本工具提取，再把描述作为 vote_answer 的 context 传入，冲突时以图片为准。")
                .inputParams(schema).build();
    }

    /**
     * Execute one extraction call.
     *
     * @param inputs model provided parameters
     * @param kwargs additional invocation arguments
     * @return the structured description or a structured failure
     */
    @Override
    public Object invoke(Map<String, Object> inputs, Map<String, Object> kwargs) {
        Object rawFocus = inputs == null ? null : inputs.get("focus");
        if (rawFocus != null && !(rawFocus instanceof String)) {
            return ImageToolSupport.failure(MaterialReasons.CONTENT_INVALID, "validate", "focus 必须是字符串");
        }
        final List<Map<String, Object>> content;
        final int imageCount;
        try {
            List<String> images = ImageToolSupport.parseImageSources(inputs == null ? null : inputs.get("images"),
                    MAX_IMAGES_PER_CALL);
            imageCount = images.size();
            content = ImageToolSupport.textAndImageContent(services, instruction(rawFocus), images);
        } catch (ImageMaterialException ex) {
            return ImageToolSupport.failure(ex);
        }
        List<BaseMessage> messages = List.of(new SystemMessage(EXTRACT_SYSTEM), userMessage(content));
        return extractOnce(messages, imageCount);
    }

    /**
     * Stream the complete extraction result as a single item.
     *
     * @param inputs model provided parameters
     * @param kwargs additional invocation arguments
     * @return iterator with exactly one tool output
     */
    @Override
    public Iterator<Object> stream(Map<String, Object> inputs, Map<String, Object> kwargs) {
        return List.of(invoke(inputs, kwargs)).iterator();
    }

    /**
     * 组装提取指令：缺省指令在前，可选关注点追加在后。
     *
     * @param rawFocus focus 参数原值，可为 null
     * @return 用户消息文本块的最终文本
     */
    private static String instruction(Object rawFocus) {
        if (rawFocus instanceof String focus && !focus.isBlank()) {
            return EXTRACT_INSTRUCTION + "\nAdditional focus: " + focus.trim();
        }
        return EXTRACT_INSTRUCTION;
    }

    /**
     * 用图文块构建用户消息（框架的多模态 content 约定）。
     *
     * @param content 图文内容块
     * @return 携带图文内容的用户消息
     */
    private static UserMessage userMessage(List<Map<String, Object>> content) {
        UserMessage user = new UserMessage("");
        user.setContent(content);
        return user;
    }

    /**
     * 单次提取调用，带截止时间；失败以结构化 reason 返回而不是抛出。
     *
     * <p>模型调用在具名守护工作线程内执行，当前线程用带截止时间的可中断 {@code get} 等待
     * （与 vote_answer 相同机制）：同步客户端（含默认 OpenAI 客户端，在调用线程内完成 HTTP
     * 请求）的阻塞因此不会占用工具调用线程，截止时间对其同样生效；超时后 {@code cancel(true)}
     * 中断工作线程，同步请求随之中止。客户端同步抛出的异常经 {@code Future} 转为
     * {@code ExecutionException}，统一返回结构化失败，不穿出 {@code Tool.invoke}。中断按协作
     * 方式处理：取消调用并返回失败，不在当前线程重新抛出。提取文本为空视为失败，
     * 不返回空成功。</p>
     *
     * @param messages   发送给模型的消息
     * @param imageCount 本次调用携带的页面图数量
     * @return 成功时携带提取文本的 ToolOutput，失败时携带 reason/stage
     */
    private ToolOutput extractOnce(List<BaseMessage> messages, int imageCount) {
        ExecutorService pool = newExtractionWorker();
        try {
            long deadline = System.nanoTime() + timeout.toNanos();
            Future<AssistantMessage> future = pool.submit(() -> callModel(messages));
            return awaitExtraction(future, deadline, imageCount);
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 在工作线程内发起模型调用；同步客户端的阻塞与同步异常都留在工作线程内。
     *
     * @param messages 发送给模型的消息
     * @return 模型回复，可能为 null
     * @throws InterruptedException 工作线程被取消（超时或调用方中断）
     * @throws ExecutionException   模型调用失败
     */
    private AssistantMessage callModel(List<BaseMessage> messages) throws InterruptedException, ExecutionException {
        CompletableFuture<AssistantMessage> call = model
                .invoke(messages, ModelInvokeOptions.builder().tools(List.of()).build()).toCompletableFuture();
        try {
            return call.get();
        } finally {
            call.cancel(true);
        }
    }

    /**
     * 在截止时间前等待提取结果并组装 ToolOutput。
     *
     * @param future     工作线程上的模型调用
     * @param deadline   截止时刻（{@link System#nanoTime()} 基准）
     * @param imageCount 本次调用携带的页面图数量
     * @return 成功时携带提取文本的 ToolOutput，失败时携带 reason/stage
     */
    private ToolOutput awaitExtraction(Future<AssistantMessage> future, long deadline, int imageCount) {
        AssistantMessage reply;
        try {
            reply = future.get(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException ex) {
            future.cancel(true);
            LOG.warn("[{}] extraction timed out after {} s", TOOL_NAME, timeout.getSeconds());
            return ImageToolSupport.failure(MaterialReasons.IMAGE_PROCESS_FAILED, "model",
                    "提取超时（截止 " + timeout.getSeconds() + " 秒）");
        } catch (InterruptedException ex) {
            future.cancel(true);
            return ImageToolSupport.failure(MaterialReasons.IMAGE_PROCESS_FAILED, "model", "提取等待被中断");
        } catch (ExecutionException ex) {
            future.cancel(true);
            LOG.warn("[{}] extraction model call failed: {}", TOOL_NAME, String.valueOf(ex.getCause()));
            return ImageToolSupport.failure(MaterialReasons.IMAGE_PROCESS_FAILED, "model",
                    "提取模型调用失败: " + ex.getCause());
        }
        String text = reply == null ? "" : reply.getContentAsString().trim();
        if (text.isEmpty()) {
            return ImageToolSupport.failure(MaterialReasons.IMAGE_PROCESS_FAILED, "model", "模型未返回提取内容");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        // content 是框架拼工具消息文本时采用的字段（AbilityManager.buildToolMessageContent）。
        data.put("content", text);
        data.put("extract", text);
        data.put("images_used", imageCount);
        return new ToolOutput(true, data, null);
    }

    /**
     * 创建单线程提取工作池：具名守护线程，与 vote_answer 的采样池一致。
     *
     * @return 线程带诊断名称且不阻止 JVM 退出的线程池
     */
    private static ExecutorService newExtractionWorker() {
        ThreadFactory delegate = Executors.defaultThreadFactory();
        AtomicInteger index = new AtomicInteger();
        ThreadFactory factory = runnable -> {
            Thread thread = delegate.newThread(runnable);
            thread.setName(THREAD_NAME_PREFIX + "-" + index.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        return new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), factory);
    }

    /**
     * 解析正整数秒数环境变量。
     *
     * @param raw      环境变量原值，可为 null
     * @param fallback 缺省秒数
     * @return 解析出的正秒数，非法或非正时回退缺省
     */
    private static int parsePositiveSeconds(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }
}