/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import com.openjiuwen.agents.orchestration.MemberActivity;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.harness.tools.ToolOutput;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * send_message 工具——工作流中向其他 Agent 发送消息（原版 62 工具，通道④内嵌）。
 *
 * <p>R10 碰撞裁决：消息暂存区 + subGoal 投影自动携带（最简实现）。定向发送
 * （指定目标成员 id）或广播（target='all'）；接收方在下一次 subGoal 投影时
 * 自动看到消息。消息区实例级，线程安全。</p>
 *
 * <p>收件箱按 DA 会话分区（{@link DaOrchestrationScope}）：一个会话发的消息只会出现在本会话工作流成员的输入里。
 * 广播除了投给本会话已有收件箱的成员，还暂存为“待投广播”：之后新建的收件箱先收到这些广播；执行器开始一次运行时
 * 把待投广播交给这次运行的每个成员（{@link #handBroadcastsToRun}），运行成功完成时才销账（{@link #settleBroadcasts}），
 * 失败或被取消时留给下一次运行（否则重跑成功的那次成员收不到）。</p>
 *
 * <p>送达与回执：成员的步骤真正开始执行时取走收件箱里的消息（拼进它的任务输入），取走即算送达并记一笔投递
 * （成员、运行、时间）；没轮到执行的成员消息留在收件箱。每条消息有 id 与发送时间，出参列出消息排在哪些成员的收件箱
 * 与这些成员最近一次运行的状态；{@link #receipts} 给 workflow_status 列出最近的消息与投递情况，成员收到的消息原文
 * 另见 subagent_transcript 的 messages_received。</p>
 *
 * @since 0.1.3
 */
public final class SendMessageTool extends Tool {
    /** 工具 id。 */
    public static final String TOOL_ID = "send_message";

    /** 每会话保留的消息回执数。 */
    static final int MAX_RECEIPTS = 50;

    private static final String KEY_SEPARATOR = "\u0000";

    private static final int PREVIEW_CHARS = 120;

    private final Map<String, Deque<WorkflowMessage>> inbox = new ConcurrentHashMap<>();

    private final Map<String, Deque<WorkflowMessage>> pendingBroadcasts = new ConcurrentHashMap<>();

    private final Map<String, Deque<Receipt>> receiptsByOwner = new ConcurrentHashMap<>();

    private final AtomicLong sequence = new AtomicLong();

    private final Function<String, Map<String, Map<String, Object>>> memberStates;

    /**
     * 构造工具（不查成员状态）。
     */
    public SendMessageTool() {
        this(owner -> Map.of());
    }

    /**
     * 构造工具。
     *
     * @param memberStates 会话 → 各成员最近一次运行的状态（成员 id → {state, workflow_id}）
     */
    public SendMessageTool(final Function<String, Map<String, Map<String, Object>>> memberStates) {
        super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                .description("Send a message to another agent in the workflow. "
                        + "Use a specific member ID for directed send, or 'all' for broadcast. "
                        + "Receiving agents will see the message in their next task input; a broadcast sent "
                        + "before workflow_run reaches every member of the next run in this session. Returns a "
                        + "message_id with the members it is queued for; workflow_status action=list shows which "
                        + "members have taken it.")
                .inputParams(Map.of("type", "object",
                        "properties", Map.of(
                                "target", Map.of("type", "string",
                                        "description", "Target member ID, or 'all' for broadcast"),
                                "content", Map.of("type", "string",
                                        "description", "Message content")),
                        "required", List.of("target", "content")))
                .build());
        this.memberStates = memberStates;
    }

    @Override
    public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
        String target = args.get("target") instanceof String s ? s : "";
        String content = args.get("content") instanceof String s ? s : "";
        String from = args.get("from") instanceof String s ? s : "";
        if (target.isBlank() || content.isBlank()) {
            return ToolOutput.builder().success(false)
                    .error("target and content are required").build();
        }
        String owner = DaOrchestrationScope.currentKey();
        WorkflowMessage message = new WorkflowMessage("msg-" + sequence.incrementAndGet(), from, target, content,
                System.currentTimeMillis());
        boolean isBroadcast = "all".equals(target);
        boolean isKnownTarget = isBroadcast || inbox.containsKey(key(owner, target));
        if (isBroadcast) {
            String prefix = owner + KEY_SEPARATOR;
            inbox.forEach((key, deque) -> {
                if (key.startsWith(prefix)) {
                    deque.add(message);
                }
            });
            pendingBroadcasts.computeIfAbsent(owner, k -> new ConcurrentLinkedDeque<>()).add(message);
        } else {
            inboxOf(owner, target).add(message);
        }
        Receipt receipt = new Receipt(message);
        Deque<Receipt> receipts = receiptsByOwner.computeIfAbsent(owner, k -> new ConcurrentLinkedDeque<>());
        receipts.add(receipt);
        while (receipts.size() > MAX_RECEIPTS) {
            receipts.poll();
        }
        Map<String, Object> data = receipt(owner, receipt, isBroadcast, isKnownTarget);
        return ToolOutput.builder().success(true).data(data).build();
    }

    @Override
    public Iterator<Object> stream(final Map<String, Object> args, final Map<String, Object> kwargs) {
        return List.of(invoke(args, kwargs)).iterator();
    }

    /**
     * 取走当前会话里指定成员的全部待读消息。
     *
     * @param memberId 成员 id
     * @return 消息列表（取走即清）
     */
    public List<WorkflowMessage> drain(final String memberId) {
        return drain(DaOrchestrationScope.currentKey(), memberId, "");
    }

    /**
     * 取走指定会话里指定成员的全部待读消息，并给每条消息记一笔投递（成员、运行、时间）。编排调度器投影时调用
     * （调度线程上取不到会话，由执行器在工具线程上先取好会话键）。
     *
     * @param owner 会话分区键
     * @param memberId 成员 id
     * @param runId 取走消息的运行（workflow_id）
     * @return 消息列表（取走即清）
     */
    public List<WorkflowMessage> drain(final String owner, final String memberId, final String runId) {
        Deque<WorkflowMessage> deque = inbox.get(key(owner, memberId));
        if (deque == null || deque.isEmpty()) {
            return List.of();
        }
        List<WorkflowMessage> messages = new ArrayList<>();
        WorkflowMessage msg;
        while ((msg = deque.poll()) != null) {
            messages.add(msg);
        }
        Map<String, Object> delivery = new LinkedHashMap<>();
        delivery.put("member_id", memberId);
        delivery.put("workflow_id", runId == null ? "" : runId);
        delivery.put("at", Instant.now().toString());
        for (Receipt receipt : receiptsByOwner.getOrDefault(owner, new ConcurrentLinkedDeque<>())) {
            if (messages.contains(receipt.message)) {
                receipt.deliveries.add(delivery);
            }
        }
        return messages;
    }

    /**
     * 当前会话最近的消息与投递情况（workflow_status 的 list 面）：消息 id、目标、发送时间、内容开头、已被哪些成员
     * 取走（成员、运行、时间）、还排在哪些成员的收件箱、是否还等着投给下一次运行的成员（广播）。
     *
     * @return 回执列表（发送序）
     */
    public List<Map<String, Object>> receipts() {
        String owner = DaOrchestrationScope.currentKey();
        List<Map<String, Object>> views = new ArrayList<>();
        for (Receipt receipt : receiptsByOwner.getOrDefault(owner, new ConcurrentLinkedDeque<>())) {
            Map<String, Object> view = basics(receipt.message);
            view.put("content_preview", MemberActivity.clip(receipt.message.content(), PREVIEW_CHARS));
            view.put("delivered_to", List.copyOf(receipt.deliveries));
            view.put("queued_for", queuedFor(owner, receipt.message));
            view.put("queued_for_next_run", isPendingBroadcast(owner, receipt.message));
            views.add(view);
        }
        return views;
    }

    /**
     * 登记成员（编排绑定期由执行器逐成员调用）——预建收件箱，新收件箱先收到本会话的待投广播。
     *
     * <p>不登记时收件箱只在首次定向发送时创建，广播（target=all）只能到达
     * 已有收件箱的成员——从未被定向过的成员静默丢消息（评审发现修复）。</p>
     *
     * @param owner 会话分区键
     * @param memberId 成员 id
     */
    public void registerMember(final String owner, final String memberId) {
        inboxOf(owner, memberId);
    }

    /**
     * 把会话的待投广播交给一次运行的全部成员（执行器绑定完成员后调用）：逐成员登记收件箱，收件箱里还没有的待投广播
     * 补进去——同名成员在上一次（失败或被取消的）运行里已取走的，这次运行再给一次；还在收件箱里没取走的不重复放。
     *
     * @param owner 会话分区键
     * @param memberIds 这次运行的成员 id
     * @return 交给这次运行的待投广播（运行成功完成后经 {@link #settleBroadcasts} 销账）
     */
    List<WorkflowMessage> handBroadcastsToRun(final String owner, final List<String> memberIds) {
        Deque<WorkflowMessage> pending = pendingBroadcasts.get(owner);
        List<WorkflowMessage> handed = pending == null ? List.of() : List.copyOf(pending);
        for (String memberId : memberIds) {
            Deque<WorkflowMessage> box = inboxOf(owner, memberId);
            for (WorkflowMessage message : handed) {
                if (!box.contains(message)) {
                    box.add(message);
                }
            }
        }
        return handed;
    }

    /**
     * 运行成功完成：交给它的待投广播销账，不再投给之后的运行（运行失败或被取消时不调用，广播留给下一次运行）。
     * 运行期间新发的广播不在销账之列，照旧排给下一次运行。
     *
     * @param owner 会话分区键
     * @param handed 运行开始时交给它的待投广播（{@link #handBroadcastsToRun} 的返回）
     */
    void settleBroadcasts(final String owner, final List<WorkflowMessage> handed) {
        Deque<WorkflowMessage> pending = pendingBroadcasts.get(owner);
        if (pending != null && !handed.isEmpty()) {
            pending.removeAll(handed);
        }
    }

    // 发送回执：排队到哪些成员、它们最近一次运行的状态、何时被取走
    private Map<String, Object> receipt(final String owner, final Receipt receipt, final boolean isBroadcast,
            final boolean isKnownTarget) {
        Map<String, Object> data = basics(receipt.message);
        data.put("status", "queued");
        data.put("mode", isBroadcast ? "broadcast" : "direct");
        List<String> queued = queuedFor(owner, receipt.message);
        data.put("queued_for", queued);
        Map<String, Map<String, Object>> states = memberStates.apply(owner);
        List<Map<String, Object>> recipients = new ArrayList<>();
        for (String memberId : queued) {
            Map<String, Object> recipient = new LinkedHashMap<>();
            recipient.put("member_id", memberId);
            recipient.putAll(states.getOrDefault(memberId, Map.of("state", "not_run_yet")));
            recipients.add(recipient);
        }
        data.put("recipients", recipients);
        data.put("queued_for_next_run", isBroadcast);
        data.put("delivered", false);
        data.put("delivery", (isBroadcast ? "Queued for the members above and for every member of the next "
                + "workflow_run in this session that completes (a run that fails or is cancelled does not use it "
                + "up; the retry gets it again)." : "Queued for this member.")
                + " A member takes its messages when its next step starts (they are added to its task input); "
                + "a member that is already running does not see them until its next step. workflow_status "
                + "action=list shows delivered_to per message_id.");
        if (!isKnownTarget) {
            data.put("warning", "No member '" + receipt.message.target() + "' has been set up in this session yet; "
                    + "the message is delivered only if a later workflow_run has a member with this id.");
        }
        return data;
    }

    private static Map<String, Object> basics(final WorkflowMessage message) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("message_id", message.id());
        view.put("target", message.target());
        view.put("sent_at", Instant.ofEpochMilli(message.sentAtMillis()).toString());
        return view;
    }

    private List<String> queuedFor(final String owner, final WorkflowMessage message) {
        String prefix = owner + KEY_SEPARATOR;
        List<String> members = new ArrayList<>();
        inbox.forEach((key, deque) -> {
            if (key.startsWith(prefix) && deque.contains(message)) {
                members.add(key.substring(prefix.length()));
            }
        });
        members.sort(null);
        return members;
    }

    private boolean isPendingBroadcast(final String owner, final WorkflowMessage message) {
        Deque<WorkflowMessage> pending = pendingBroadcasts.get(owner);
        return pending != null && pending.contains(message);
    }

    private Deque<WorkflowMessage> inboxOf(final String owner, final String memberId) {
        return inbox.computeIfAbsent(key(owner, memberId), k -> {
            Deque<WorkflowMessage> pending = pendingBroadcasts.get(owner);
            return pending == null ? new ConcurrentLinkedDeque<>() : new ConcurrentLinkedDeque<>(pending);
        });
    }

    private static String key(final String owner, final String memberId) {
        return owner + KEY_SEPARATOR + memberId;
    }

    /** 一条消息的投递记录。 */
    private static final class Receipt {
        private final WorkflowMessage message;
        private final List<Map<String, Object>> deliveries = new CopyOnWriteArrayList<>();

        Receipt(final WorkflowMessage message) {
            this.message = message;
        }
    }
}
