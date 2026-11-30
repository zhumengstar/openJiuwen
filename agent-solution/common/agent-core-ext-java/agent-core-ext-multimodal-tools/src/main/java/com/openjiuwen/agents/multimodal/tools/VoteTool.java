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
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tool {@code vote_answer}: reliable document visual question answering by self-consistency voting.
 *
 * <p>Samples the vision model {@code k} times in parallel on the same question and page
 * images, then returns the majority-voted answer. Each sample is instructed to reason step by
 * step and wrap only the final conclusion in {@code <answer>...</answer>}; the vote extracts
 * that marker so the reasoning prefix never biases the tally. This is more robust than a single
 * pass for hard-to-read numbers, dense tables, small text, or ambiguous regions.</p>
 *
 * <p>The tool owns its own sampling loop: it does not reuse the host agent's ReAct cycle. It
 * calls {@code model.invoke(...)} directly with an OpenAI-compatible {@code image_url} content
 * block ({@code data:image/...;base64,...}). Image sources follow the shared material convention
 * (local path, http(s) URL, data URL or {@code asset:<id>}) and go through the shared preprocessing
 * chain, so a derived asset is sent as its current (cropped/rotated/resized) image, EXIF orientation
 * is normalized and the longest side is capped like {@code image_observe} at default clarity.</p>
 *
 * <p>An optional {@code context} parameter carries a structured description produced earlier by
 * {@code document_extract}; when present it is injected into the answer prompt together with an
 * explicit instruction to trust the images over the description on conflict, realizing the
 * extract-then-answer two-stage flow at the orchestration level.</p>
 *
 * <p>The sample count is capped, workers are named daemon threads and the whole vote has a
 * deadline. Samples that fail or carry no {@code <answer>} marker do not vote; when no sample
 * produces an answer the call fails instead of returning an empty success.</p>
 *
 * @since 0.1.3
 */
public class VoteTool extends Tool {
    private static final Logger LOG = LoggerFactory.getLogger(VoteTool.class);

    private static final String TOOL_NAME = "vote_answer";
    private static final int MAX_IMAGES_PER_CALL = 20;
    private static final int DEFAULT_SAMPLES = 3;
    private static final int MAX_SAMPLES = 9;
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(300);
    private static final String THREAD_NAME_PREFIX = "vote-answer";

    // Sampling prompt: reason through (1)~(5), then wrap the final answer in <answer>; the vote
    // only reads the conclusion inside the marker.
    private static final String SAMPLE_SYSTEM = "You are a document visual question answering assistant. "
            + "Answer the question based only on the provided document page images.\n\n"
            + "Before answering, reason through the question step by step IN YOUR REPLY:\n"
            + " (1) Locate: state exactly which page and where (region, row, column, series or legend entry) "
            + "the answer comes from.\n"
            + " (2) Read: read only the value(s) there. For \"how many\" / list questions, enumerate every "
            + "counted item one by one with where it appears.\n"
            + " (3) Count vs percentage: if the question says \"how many\" or asks for a NUMBER of people, "
            + "respondents, adults, items, etc., the answer is an absolute integer COUNT, never a percentage or "
            + "ratio. If you only found a percentage/rate for that group, locate the TOTAL (the sample size or "
            + "base N, often printed as a footnote, note, or methodology line) and compute count = "
            + "round(percentage / 100 x N); write down N and the product, then output that integer.\n"
            + " (4) Convert: if the question needs any unit / percentage / ratio conversion, do the arithmetic "
            + "explicitly, writing down the formula and the exact number you plug in for each term.\n"
            + " (5) Check: verify the unit, format and object match exactly what the question asks, and confirm "
            + "the sign/direction of any change (increase vs decrease) is right.\n\n"
            + "Finally, output ONLY the final answer itself, wrapped in <answer> and </answer> "
            + "(e.g. <answer>42</answer>). The final answer must contain only the conclusion, without the "
            + "reasoning above.";

    // Extract the final answer inside <answer>...</answer> (case-insensitive, last block wins).
    private static final Pattern ANSWER_TAG = Pattern.compile("(?is)<answer\\s*>(.*?)</answer\\s*>");

    private final Model model;
    private final ObservationToolServices services;
    private final int samples;
    private final Duration timeout;

    /**
     * Create the tool with the default card id; sample count and deadline come from the
     * {@code VOTE_SAMPLES} and {@code VOTE_TIMEOUT_SECONDS} environment variables.
     *
     * @param services shared service bundle whose material service resolves the image sources
     * @param model    vision model used for the parallel sampling
     */
    public VoteTool(ObservationToolServices services, Model model) {
        this(TOOL_NAME, services, model);
    }

    /**
     * Create the tool with an explicit card id; sample count and deadline come from the environment.
     *
     * @param cardId   card identifier used by the tool registry
     * @param services shared service bundle whose material service resolves the image sources
     * @param model    vision model used for the parallel sampling
     */
    public VoteTool(String cardId, ObservationToolServices services, Model model) {
        this(cardId, services, model, parseInt(System.getenv("VOTE_SAMPLES"), DEFAULT_SAMPLES), Duration
                .ofSeconds(parseInt(System.getenv("VOTE_TIMEOUT_SECONDS"), (int) DEFAULT_TIMEOUT.getSeconds())));
    }

    /**
     * Create the tool with an explicit card id, sample count and deadline.
     *
     * @param cardId   card identifier used by the tool registry
     * @param services shared service bundle whose material service resolves the image sources
     * @param model    vision model used for the parallel sampling
     * @param samples  number of parallel samples, clamped to {@code [1, 9]}
     * @param timeout  deadline of one whole vote; non-positive falls back to the default
     */
    public VoteTool(String cardId, ObservationToolServices services, Model model, int samples, Duration timeout) {
        super(buildCard(cardId));
        this.model = model;
        this.services = services;
        this.samples = Math.min(MAX_SAMPLES, Math.max(1, samples));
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
        properties.put("question", ImageToolSupport.typedProperty("string", "要回答的文档视觉问题原文"));
        properties.put("images", imagesProp);
        properties.put("context",
                ImageToolSupport.typedProperty("string", "可选：先前 document_extract 产出的结构化描述；注入答题提示，并声明与图片冲突时以图片为准"));

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("question", "images"));

        return ToolCard.builder().id(cardId).name(TOOL_NAME)
                .description("对「问题 + 页面图片」做 k 次并行采样并多数投票，返回更可靠的文档视觉问答结果。"
                        + "question 是要回答的原文；images 是页面图片来源列表（本地路径、http(s) URL、data URL 或 "
                        + "asset:<assetId>）。适用于数字难读、表格密集、小字或区域歧义等单次阅读不确定的场景。"
                        + "两阶段用法：先用 document_extract 产出结构化描述，再将其作为可选 context 传入；" + "context 与图片冲突时以图片为准。")
                .inputParams(schema).build();
    }

    /**
     * Execute one voting call.
     *
     * @param inputs model provided parameters
     * @param kwargs additional invocation arguments
     * @return the majority-voted answer with sampling details
     */
    @Override
    public Object invoke(Map<String, Object> inputs, Map<String, Object> kwargs) {
        String question = str(inputs == null ? null : inputs.get("question")).trim();
        if (question.isEmpty()) {
            return ImageToolSupport.failure(MaterialReasons.CONTENT_INVALID, "validate", "question 不能为空");
        }
        Object rawContext = inputs == null ? null : inputs.get("context");
        if (rawContext != null && !(rawContext instanceof String)) {
            return ImageToolSupport.failure(MaterialReasons.CONTENT_INVALID, "validate", "context 必须是字符串");
        }
        String context = str(rawContext).trim();
        final List<Map<String, Object>> content;
        try {
            content = ImageToolSupport.textAndImageContent(services, questionText(context, question), ImageToolSupport
                    .parseImageSources(inputs == null ? null : inputs.get("images"), MAX_IMAGES_PER_CALL));
        } catch (ImageMaterialException ex) {
            return ImageToolSupport.failure(ex);
        }

        List<BaseMessage> messages = List.of(new SystemMessage(SAMPLE_SYSTEM), userMessage(content));
        List<String> answers = sampleAnswers(messages);
        VoteResult result = majority(answers);
        if (result.answer().isEmpty()) {
            return ImageToolSupport.failure(MaterialReasons.IMAGE_PROCESS_FAILED, "model",
                    "全部 " + samples + " 次采样均失败、超时或未给出 <answer> 答案");
        }

        Map<String, Object> data = new LinkedHashMap<>();
        // content 是框架拼工具消息文本时采用的字段（AbilityManager.buildToolMessageContent）。
        data.put("content", result.answer());
        data.put("vote_result", result.answer());
        data.put("vote_count", samples);
        data.put("vote_valid_count", answers.stream().filter(answer -> !answer.isEmpty()).count());
        data.put("vote_samples", answers);
        data.put("vote_counts", result.counts());
        data.put("vote_winner_count", result.winnerCount());
        return new ToolOutput(true, data, null);
    }

    /**
     * Stream the complete voting result as a single item.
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
     * 组装答题文本：无 context 时与原行为一致（只有问题原文）；有 context 时注入先前提取的
     * 结构化描述，并明确描述可能有误、与图片冲突时以图片为准。
     *
     * @param context  先前提取的结构化描述，可为空
     * @param question 问题原文
     * @return 答题文本块的最终文本
     */
    private static String questionText(String context, String question) {
        if (context.isEmpty()) {
            return question;
        }
        return "A previous extraction pass described these pages as follows (it may contain errors):\n" + "<<<\n"
                + context + "\n>>>\n"
                + "Answer by re-reading the page images. Where the description conflicts with what the "
                + "images show, trust the images.\n\nQuestion: " + question;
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
     * 并行采样，返回按采样顺序的最终答案列表（失败、超时、中断或无 answer 标记记为 ""）。
     *
     * <p>整次投票共享一个截止时间；到期未完成的采样被取消。工作线程为具名守护线程，
     * 悬挂的模型调用不会阻止 JVM 退出。等待被中断时按协作方式处理（与 image_observe 一致）：
     * 取消其余采样并记为 ""，不在当前线程重新抛出中断。</p>
     *
     * @param messages 每次采样发送的消息
     * @return 按采样顺序的最终答案列表
     */
    private List<String> sampleAnswers(List<BaseMessage> messages) {
        ExecutorService pool = newSamplingPool(samples);
        try {
            long deadline = System.nanoTime() + timeout.toNanos();
            List<Future<String>> futures = new ArrayList<>(samples);
            for (int i = 0; i < samples; i++) {
                futures.add(pool.submit(() -> sampleOnce(messages, deadline)));
            }
            List<String> answers = new ArrayList<>(samples);
            boolean isInterrupted = false;
            for (Future<String> future : futures) {
                if (isInterrupted) {
                    future.cancel(true);
                    answers.add("");
                    continue;
                }
                try {
                    answers.add(await(future, deadline));
                } catch (InterruptedException ex) {
                    isInterrupted = true;
                    future.cancel(true);
                    answers.add("");
                }
            }
            return answers;
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 在截止时间前等待一次采样；超时或失败返回 ""。
     *
     * @param future   采样任务
     * @param deadline 整次投票的截止时刻（{@link System#nanoTime()} 基准）
     * @return 采样得到的最终答案，超时或失败时为 ""
     * @throws InterruptedException 等待期间当前线程被中断
     */
    private static String await(Future<String> future, long deadline) throws InterruptedException {
        try {
            return future.get(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException ex) {
            future.cancel(true);
            LOG.warn("[{}] sample timed out and was cancelled", TOOL_NAME);
            return "";
        } catch (ExecutionException ex) {
            LOG.warn("[{}] sample failed: {}", TOOL_NAME, String.valueOf(ex.getCause()));
            return "";
        }
    }

    /**
     * 创建定长采样池：具名守护线程，与 image_observe 的观察池一致。
     *
     * @param size 线程数
     * @return 线程带诊断名称且不阻止 JVM 退出的线程池
     */
    private static ExecutorService newSamplingPool(int size) {
        ThreadFactory delegate = Executors.defaultThreadFactory();
        AtomicInteger index = new AtomicInteger();
        ThreadFactory factory = runnable -> {
            Thread thread = delegate.newThread(runnable);
            thread.setName(THREAD_NAME_PREFIX + "-" + index.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        return new ThreadPoolExecutor(size, size, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), factory);
    }

    /**
     * 单次采样，返回 answer 标记内的最终答案。
     *
     * <p>等待模型结果使用可中断、带截止时间的 {@code get}，不用不可中断的 {@code join}：
     * 投票超时后 {@code cancel(true)}/{@code shutdownNow()} 能让工作线程立即退出并释放消息引用。
     * 同步模型客户端（含默认 OpenAI 客户端）在调用线程内完成 HTTP 请求，线程被中断时请求随之中止；
     * 异步实现的自定义客户端能否中止底层请求，取决于其自身的取消与超时处理。
     * 不按剩余预算设置 {@code ModelInvokeOptions.timeout}：它只是空闲超时，不约束响应头等待，
     * 无法保证到期中止，过短时还会触发客户端重试。
     * 异常向上抛出，由 {@link #await} 记为失败。</p>
     *
     * @param messages 发送给模型的消息
     * @param deadline 整次投票的截止时刻（{@link System#nanoTime()} 基准）
     * @return 最终答案，无 answer 标记时为 ""
     * @throws InterruptedException 投票超时或调用方中断时，工作线程被取消
     * @throws ExecutionException   模型调用失败
     * @throws TimeoutException     截止时间前模型未返回
     */
    private String sampleOnce(List<BaseMessage> messages, long deadline)
            throws InterruptedException, ExecutionException, TimeoutException {
        CompletableFuture<AssistantMessage> call = model
                .invoke(messages, ModelInvokeOptions.builder().tools(List.of()).build()).toCompletableFuture();
        AssistantMessage reply;
        try {
            reply = call.get(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } finally {
            call.cancel(true);
        }
        String answer = clean(extractFinalAnswer(reply == null ? null : reply.getContentAsString()));
        if (answer.isEmpty()) {
            LOG.warn("[{}] sample has no <answer> marker, not counted", TOOL_NAME);
        }
        return answer;
    }

    /**
     * 格式无关的多数投票：忽略大小写取众数（众数相同取先出现者），跳过空答案。
     *
     * @param answers 按采样顺序的最终答案
     * @return 投票结果，无有效答案时 answer 为 ""
     */
    static VoteResult majority(List<String> answers) {
        LinkedHashMap<String, Integer> counts = new LinkedHashMap<>();
        LinkedHashMap<String, String> reps = new LinkedHashMap<>();
        for (String cleaned : answers) {
            if (cleaned.isEmpty()) {
                continue;
            }
            String key = cleaned.toLowerCase(Locale.ROOT);
            counts.merge(key, 1, Integer::sum);
            reps.putIfAbsent(key, cleaned);
        }
        String winner = "";
        int top = 0;
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            if (e.getValue() > top) {
                winner = reps.get(e.getKey());
                top = e.getValue();
            }
        }
        return new VoteResult(winner, counts, top);
    }

    /**
     * 提取最后一个 <answer>…</answer> 包裹的最终答案；无标记返回 ""，不计票。
     *
     * <p>不回退为整段回复：推理文本彼此几乎不可能相同，回退会让投票失效，
     * 还会把推理过程当作工具结果返回给主模型。</p>
     *
     * @param sample 模型单次回复全文
     * @return 最后一个 answer 块的内容，无标记或为 null 时为 ""
     */
    static String extractFinalAnswer(String sample) {
        if (sample == null) {
            return "";
        }
        Matcher m = ANSWER_TAG.matcher(sample);
        String last = null;
        while (m.find()) {
            last = m.group(1);
        }
        return last == null ? "" : last.trim();
    }

    /**
     * 清理答案两端的 markdown 修饰：首尾加粗星号与开头的圆点项目符号。
     *
     * <p>不剥离开头的 {@code -}、{@code >}：它们在答案里可能是负号或比较符，删掉会静默改变答案含义。</p>
     *
     * @param text 答案原文
     * @return 清理后的答案，null 时为 ""
     */
    private static String clean(String text) {
        String t = text == null ? "" : text.trim();
        t = t.replaceAll("^\\*+|\\*+$", "").trim();
        t = t.replaceAll("^(?:•\\s*)+", "");
        return t;
    }

    private static int parseInt(String s, int d) {
        if (s == null || s.isBlank()) {
            return d;
        }
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return d;
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    /**
     * 多数投票结果。
     *
     * @param answer 胜出答案（取该答案首次出现时的写法），无有效答案时为 ""
     * @param counts 各答案（小写归一）的票数，按首次出现排序
     * @param winnerCount 胜出答案的票数
     */
    record VoteResult(String answer, Map<String, Integer> counts, int winnerCount) {
    }
}
