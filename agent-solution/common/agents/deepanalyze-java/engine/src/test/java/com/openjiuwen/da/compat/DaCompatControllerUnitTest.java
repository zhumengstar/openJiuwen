/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.openjiuwen.agents.toolguardrail.interrupt.GuardrailCancelResponse;
import com.openjiuwen.da.security.DaFileWhitelistValidator;
import com.openjiuwen.da.skill.DaSkillMaterializer;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentInstanceManager;
import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;
import com.openjiuwen.service.spec.exception.AgentExecutionException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * DaCompatController 控制面单测（不经 Spring）：注入消息按会话暂存与
 * DA 框架文本、待答取消的直接落定、控制面属主校验（IDOR）。
 *
 * @since 0.1.1
 */
class DaCompatControllerUnitTest {
    private static final com.openjiuwen.da.autoconfigure.DaProvidersProperties PROPS =
            new com.openjiuwen.da.autoconfigure.DaProvidersProperties();

    private DaTaskEventBuffer buffer;
    private DaTaskRegistry registry;
    private AgentInstanceManager agentManager;
    private DaCompatProperties properties;
    private DaCompatController controller;
    private ExecutorService taskExecutorService;
    private List<DaTaskExecution> submissions;

    @BeforeEach
    void setUp() {
        buffer = new DaTaskEventBuffer(100, 60_000L);
        registry = new DaTaskRegistry(60_000L);
        agentManager = mock(AgentInstanceManager.class);
        properties = new DaCompatProperties();
        properties.setRequireSessionBinding(false);
        submissions = new ArrayList<>();
        taskExecutorService = mock(ExecutorService.class);
        DaCompatChannel channel = channelOf(buffer, registry, submissions::add, properties);
        DaCompatControl control = controlOf(taskExecutorService, fixedProvider(agentManager),
                emptyProvider(), new DaFileWhitelistValidator(List.of("md", "txt")));
        controller = new DaCompatController(channel, control);
    }

    private void stubExecutorRunsInline() {
        org.mockito.Mockito.lenient().when(taskExecutorService.submit(org.mockito.ArgumentMatchers
                        .any(Runnable.class)))
                .thenAnswer(invocation -> {
                    invocation.getArgument(0, Runnable.class).run();
                    return null;
                });
    }

    @Test
    void inject_runningTask_queuedWithDaFramingEvenWithoutLiveAgent() {
        // Given：运行中任务（含权限确认待答期间 agent 实例已释放的形态）
        DaTaskRecord record = new DaTaskRecord("t1", "sess-1", "general", "原始输入");
        registry.register(record);
        com.openjiuwen.da.toolcontext.DaInjectionInbox.clear("sess-1");
        // When：中文注入、英文注入
        ResponseEntity<Map<String, Object>> response =
                controller.inject("t1", new DaInjectRequest("停下来换个方向"), "sess-1", null);
        controller.inject("t1", new DaInjectRequest("please stop"), null, "sess-1");
        // Then：按会话暂存，带 DA 框架文本，queueLength 为累计注入计数
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("status", "injected").containsEntry("queueLength", 1);
        List<String> queued = com.openjiuwen.da.toolcontext.DaInjectionInbox.drain("sess-1");
        assertThat(queued).hasSize(2);
        assertThat(queued.get(0)).startsWith("以下是用户在任务执行期间追加的新消息。").endsWith("停下来换个方向");
        assertThat(queued.get(1)).startsWith("The following is a new message from the user");
    }

    @Test
    void inject_completedTaskOrNoAgent_returns404() {
        // Given：终态任务
        DaTaskRecord record = new DaTaskRecord("t1", "sess-1", "general", "输入");
        record.markFinished("completed", "输出", null);
        registry.register(record);
        // When / Then
        assertThatThrownBy(() -> controller.inject("t1", new DaInjectRequest("消息"), "sess-1", null))
                .isInstanceOf(DaTaskNotFoundException.class)
                .hasMessageContaining("Task not found or already completed");
    }

    @Test
    void controlEndpoints_wrongSession_rejected404EvenInPermissiveMode() {
        // Given：运行中任务（宽松模式）
        DaTaskRecord record = new DaTaskRecord("t1", "sess-1", "general", "输入");
        registry.register(record);
        // When / Then：携带错误 sessionId 一律按 404 处理（与重放端点同纪律）
        assertThatThrownBy(() -> controller.cancel("t1", "sess-other", null))
                .isInstanceOf(DaTaskNotFoundException.class)
                .hasMessageContaining("Task not found or not running");
        assertThatThrownBy(() -> controller.inject("t1", new DaInjectRequest("x"), "sess-other", null))
                .isInstanceOf(DaTaskNotFoundException.class)
                .hasMessageContaining("Task not found or already completed");
        assertThatThrownBy(() -> controller.status("t1", "sess-other", null))
                .isInstanceOf(DaTaskNotFoundException.class)
                .hasMessageContaining("Task not found");
    }

    @Test
    void controlEndpoints_strictModeWithoutSession_rejected() {
        // Given：强制属主模式
        properties.setRequireSessionBinding(true);
        registry.register(new DaTaskRecord("t1", "sess-1", "general", "输入"));
        // When / Then：未携带 sessionId 一律拒绝
        assertThatThrownBy(() -> controller.cancel("t1", null, null))
                .isInstanceOf(DaTaskNotFoundException.class);
        assertThatThrownBy(() -> controller.status("t1", null, null))
                .isInstanceOf(DaTaskNotFoundException.class);
        // When / Then：任务列表返回空数组（DA 读侧谓词过滤同源，不 404）
        assertThat(controller.tasks("sess-1", null, null).getBody()).isEmpty();
        assertThat(controller.tasks("sess-1", "sess-other", null).getBody()).isEmpty();
        assertThat(controller.tasks("sess-1", "sess-1", null).getBody()).hasSize(1);
    }

    @Test
    void cancel_awaitingTask_settlesCancelledTerminalImmediately() {
        // Given：待答任务（run 已在 run 边界收尾）
        DaTaskRecord record = new DaTaskRecord("t1", "sess-1", "general", "输入");
        record.setAwaitingQuestion(true);
        registry.register(record);
        // When
        ResponseEntity<Map<String, Object>> response = controller.cancel("t1", "sess-1", null);
        // Then：取消受理，缓冲落定 cancelled+done 终态组，记录转 cancelled
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(record.getStatus()).isEqualTo("cancelled");
        assertThat(buffer.isCompleted("t1")).isTrue();
        assertThat(buffer.getEventsSince("t1", null)).extracting(DaEventEnvelope::event)
                .containsExactly("cancelled", "done");
    }

    @Test
    void cancel_awaitingPermission_drainsPendingInterruptWithDenial() {
        // 待答时取消必须排空 core 中挂起的确认，避免下一条消息被误作回答
        stubExecutorRunsInline();
        DaTaskRecord record = new DaTaskRecord("t1", "sess-1", "general", "等 120 秒后告诉我时间");
        record.setAwaitingQuestion(true);
        record.notePermissionAsk("call_cron");
        registry.register(record);

        controller.cancel("t1", "sess-1", null);

        assertThat(record.getStatus()).isEqualTo("cancelled");
        assertThat(submissions).hasSize(1);
        assertThat(submissions.get(0).taskId()).isEqualTo("t1-cancel-drain");
        assertThat(submissions.get(0).request().getMetadata())
                .containsEntry(DaRunParamMapper.META_CANCEL_DRAIN, Boolean.TRUE)
                .containsEntry("runtime.remoteToolResults", Map.of("call_cron",
                        Map.of("approved", false, "feedback", GuardrailCancelResponse.CANCELLED_DEFAULT)));
        assertThat(buffer.getEventsSince("t1", null)).extracting(DaEventEnvelope::event)
                .containsExactly("cancelled", "done");
    }

    @Test
    void cancel_runningTask_abortsLiveAgentAndDropsQueuedInjections() {
        // 取消运行中任务必须中止存活 Agent，避免后续模型调用继续占用同会话槽位
        DaTaskRecord record = new DaTaskRecord("t1", "sess-1", "general", "输入");
        registry.register(record);
        DeepAgent agent = mock(DeepAgent.class);
        when(agentManager.get("sess-1")).thenReturn(agent);
        com.openjiuwen.da.toolcontext.DaInjectionInbox.offer("sess-1", "追加");
        // When
        controller.cancel("t1", "sess-1", null);
        // Then
        verify(agent).requestAbort();
        assertThat(com.openjiuwen.da.toolcontext.DaInjectionInbox.drain("sess-1")).isEmpty();
    }

    @Test
    void offerOrOverflow_queueFull_plantsMarkerAfterClear() {
        // Given：容量 2 的订阅队列已写满
        java.util.concurrent.BlockingQueue<DaEventEnvelope> live =
                new java.util.concurrent.ArrayBlockingQueue<>(2);
        DaEventEnvelope first = new DaEventEnvelope("t-1", "start", Map.of(), 1L, 0L);
        DaCompatController.offerOrOverflow(live, first);
        DaCompatController.offerOrOverflow(live, new DaEventEnvelope("t-2", "content_delta", Map.of(), 2L, 0L));
        // When：第三个事件触发溢出
        DaCompatController.offerOrOverflow(live, new DaEventEnvelope("t-3", "content_delta", Map.of(), 3L, 0L));
        // Then：积压清空、哨兵在场（泵见到即断连，客户端重连补齐）
        assertThat(live).hasSize(1);
        assertThat(live.peek().event()).isEqualTo("overflow_disconnect");
    }

    @Test
    void runStream_poolSaturated_settlesFailedAndThrows503() {
        // Given：执行池拒绝提交（饱和）
        ExecutorService saturated = mock(ExecutorService.class);
        when(saturated.submit(org.mockito.ArgumentMatchers.any(Runnable.class)))
                .thenThrow(new java.util.concurrent.RejectedExecutionException("saturated"));
        DaCompatControl control = controlOf(saturated, fixedProvider(agentManager),
                emptyProvider(), new DaFileWhitelistValidator(List.of()));
        DaCompatController busyController = new DaCompatController(
                channelOf(buffer, registry, (execution) -> { }, properties),
                control);
        DaRunRequest body = new DaRunRequest("sess-busy", "hi", null, null, null, null, null);
        // When / Then：503 语义异常
        assertThatThrownBy(() -> busyController.runStream(body, null))
                .isInstanceOf(DaServerBusyException.class)
                .hasMessageContaining("too many running tasks");
        // Then：注册表终态 failed，缓冲落定 error+done（重连一致性）
        DaTaskRecord record = registry.listBySession("sess-busy").get(0);
        assertThat(record.getStatus()).isEqualTo("failed");
        String taskId = record.getTaskId();
        assertThat(buffer.getEventsSince(taskId, null)).extracting(DaEventEnvelope::event)
                .containsExactly("start", "error", "done");
        assertThat(buffer.isCompleted(taskId)).isTrue();
    }

    @Test
    void poll_interruptedWait_returnsGracefulCloseMarker() throws Exception {
        // Given：空队列上等待的泵（poll 阻塞在心跳窗口）
        BlockingQueue<DaEventEnvelope> live = new ArrayBlockingQueue<>(8);
        AtomicReference<DaEventEnvelope> seen = new AtomicReference<>();
        ExecutorService pump = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0L,
                TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        // When：等待期被打断（共享调度器收尾可能波及等待中的泵）
        Future<?> running = pump.submit(() -> seen.set(controller.poll(live)));
        Thread.sleep(200L);
        running.cancel(true);
        pump.shutdown();
        // Then：返回优雅关流哨兵而不是抛 IOException（容器不再收 500）
        assertThat(pump.awaitTermination(5L, TimeUnit.SECONDS)).isTrue();
        assertThat(seen.get()).isNotNull();
        assertThat(seen.get().event()).isEqualTo("pump_interrupted");
    }

    @Test
    void pumpReplayThenLive_interruptedWait_closesStreamAndSubscription() throws Exception {
        // Given：重连泵进入 live 等待（缓冲无该任务事件，重放为空且未完成）
        BlockingQueue<DaEventEnvelope> live = new ArrayBlockingQueue<>(8);
        AtomicBoolean subscriptionClosed = new AtomicBoolean(false);
        DaTaskEventBuffer.Subscription subscription = () -> subscriptionClosed.set(true);
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        ExecutorService pump = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0L,
                TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        // When：等待期被打断（重连泵也必须消费哨兵并优雅关流）
        Future<?> running = pump.submit(() -> {
            controller.pumpReplayThenLive(output, "task-replay", null, live, subscription);
            return null;
        });
        Thread.sleep(200L);
        running.cancel(true);
        pump.shutdown();
        // Then：泵正常退出（哨兵先于 seq 去重被消费），订阅在 finally 释放
        assertThat(pump.awaitTermination(5L, TimeUnit.SECONDS)).isTrue();
        assertThat(subscriptionClosed).isTrue();
    }

    @Test
    void submit_taskBodyThrowsConversationBusy_settlesFailedTerminal() throws Exception {
        // Given：任务体抛 ext 会话忙拒绝（AgentInstanceManager 槽位占用形态）
        DaTaskExecutor busyExecutor = execution -> {
            throw new AgentExecutionException(
                    "Conversation busy: another task is still running for this conversation",
                    new AgentFailureDescriptor("CONVERSATION_BUSY", null, true), null);
        };
        ExecutorService pool = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0L,
                TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        DaCompatControl control = controlOf(pool, fixedProvider(agentManager),
                emptyProvider(), new DaFileWhitelistValidator(List.of()));
        DaCompatController guarded = new DaCompatController(
                channelOf(buffer, registry, busyExecutor, properties), control);
        DaRunRequest body = new DaRunRequest("sess-busy", "hi", null, null, null, null, null);
        // When
        guarded.runStream(body, null);
        // Then：任务在有界时间内落终态 failed（拒绝必须被表达，不得永久 running）
        DaTaskRecord record = registry.listBySession("sess-busy").get(0);
        long deadline = System.currentTimeMillis() + 5_000L;
        while (!"failed".equals(record.getStatus()) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L);
        }
        pool.shutdown();
        assertThat(record.getStatus()).isEqualTo("failed");
        // Then：缓冲落定 error+done 终态组（重连一致性），错误码 ENGINE_BUSY
        assertThat(buffer.getEventsSince(record.getTaskId(), null)).extracting(DaEventEnvelope::event)
                .containsExactly("start", "error", "done");
        Object errorData = buffer.getEventsSince(record.getTaskId(), null).get(1).data();
        assertThat(errorData).isInstanceOf(Map.class);
        if (errorData instanceof Map<?, ?> errorMap) {
            assertThat(errorMap.get("code")).isEqualTo(DaErrorCodes.BUSY);
        }
        assertThat(buffer.isCompleted(record.getTaskId())).isTrue();
    }

    @Test
    void submit_unexpectedRuntime_settlesFailedByFallback() throws Exception {
        // Given：任务体抛未列名的运行时异常（兜底 finally 也须落终态）
        DaTaskExecutor exploding = execution -> {
            throw new NullPointerException("unexpected wiring bug");
        };
        ExecutorService pool = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0L,
                TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        DaCompatControl control = controlOf(pool, fixedProvider(agentManager),
                emptyProvider(), new DaFileWhitelistValidator(List.of()));
        DaCompatController guarded = new DaCompatController(
                channelOf(buffer, registry, exploding, properties), control);
        DaRunRequest body = new DaRunRequest("sess-npe", "hi", null, null, null, null, null);
        // When
        guarded.runStream(body, null);
        // Then：兜底落终态 failed（不悬挂），异常继续传播由池吞没但任务已收敛
        DaTaskRecord record = registry.listBySession("sess-npe").get(0);
        long deadline = System.currentTimeMillis() + 5_000L;
        while (!"failed".equals(record.getStatus()) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L);
        }
        pool.shutdown();
        assertThat(record.getStatus()).isEqualTo("failed");
        assertThat(buffer.getEventsSince(record.getTaskId(), null)).extracting(DaEventEnvelope::event)
                .containsExactly("start", "error", "done");
    }

    @Test
    void runSync_conversationBusy_returns409WithBusyCode() {
        // Given：任务体抛 ext 会话忙拒绝（同步口按 HTTP 语义答 409 暂时性冲突，
        // 拥塞判定与 stream 面错误信封同源 DaErrorCodes，不在 controller 另立文案判定）
        stubExecutorRunsInline();
        DaCompatController guarded = syncControllerOf(execution -> {
            throw new AgentExecutionException(
                    "Conversation busy: another task is still running for this conversation",
                    new AgentFailureDescriptor("CONVERSATION_BUSY", null, true), null);
        });
        // When
        ResponseEntity<Map<String, Object>> response = guarded.runSync(
                new DaRunRequest("sess-sync-busy", "hi", null, null, null, null, null), null);
        // Then：409 + 结构化失败体带 code（与 stream 面 {taskId, error, code} 信封对称）
        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(response.getBody()).containsEntry("status", "failed")
                .containsEntry("error", "Conversation busy: another task is still running for this conversation")
                .containsEntry("code", DaErrorCodes.BUSY);
    }

    @Test
    void runSync_busyDescriptorWithNeutralWording_returns409() {
        // 409 判据是 ext 的结构化失败码（AgentFailureDescriptor CONVERSATION_BUSY），不是文案子串——
        // 拒绝文案不含 busy 字样仍 409；任务体原异常直达 translator，不被拍平成消息
        stubExecutorRunsInline();
        DaCompatController guarded = syncControllerOf(execution -> {
            throw new AgentExecutionException("another task is still running for this conversation",
                    new AgentFailureDescriptor("CONVERSATION_BUSY", null, true), null);
        });
        // When
        ResponseEntity<Map<String, Object>> response = guarded.runSync(
                new DaRunRequest("sess-sync-busy-2", "hi", null, null, null, null, null), null);
        // Then
        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(response.getBody()).containsEntry("code", DaErrorCodes.BUSY);
    }

    @Test
    void runSync_cancelledTerminal_returns500WithoutErrorCode() throws Exception {
        // 取消终态无 error 事件：用户主动取消不是错误，同步失败体不贴错误码（code 只随 error 事件信封出现）。
        // 取消答 500+status:failed 为既有口径，本用例只守「不贴码」
        stubExecutorRunsInline();
        DaCompatController guarded = syncControllerOf(execution -> { });
        ExecutorService caller = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        Future<ResponseEntity<Map<String, Object>>> pending = caller.submit(() -> guarded.runSync(
                new DaRunRequest("sess-cancel", "hi", null, null, null, null, null), null));
        // start 事件在订阅之后推送——见到它再推终态，保证终态进入同步收集的 live 队列
        long deadline = System.currentTimeMillis() + 5_000L;
        while (System.currentTimeMillis() < deadline && (registry.listBySession("sess-cancel").isEmpty()
                || buffer.getEventsSince(registry.listBySession("sess-cancel").get(0).getTaskId(), null).isEmpty())) {
            Thread.sleep(20L);
        }
        String taskId = registry.listBySession("sess-cancel").get(0).getTaskId();
        buffer.push(taskId, "cancelled", Map.of("taskId", taskId));
        buffer.push(taskId, "done", Map.of("taskId", taskId, "status", "cancelled"));
        ResponseEntity<Map<String, Object>> response = pending.get(5L, TimeUnit.SECONDS);
        caller.shutdown();
        // Then
        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getBody()).containsEntry("status", "failed").doesNotContainKey("code");
    }

    @Test
    void runSync_nonBusyFailure_returns500WithMappedCode() {
        // Given：任务体抛非拥塞类失败（其余失败仍 500，code 按 DaErrorCodes 映射）
        stubExecutorRunsInline();
        DaCompatController guarded = syncControllerOf(execution -> {
            throw new IllegalStateException("model connection refused");
        });
        // When
        ResponseEntity<Map<String, Object>> response = guarded.runSync(
                new DaRunRequest("sess-sync-err", "hi", null, null, null, null, null), null);
        // Then
        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getBody()).containsEntry("status", "failed")
                .containsEntry("error", "model connection refused")
                .containsEntry("code", DaErrorCodes.MODEL_ERROR);
    }

    @Test
    void runSync_sharedPgEnrichmentThrows_degradesInsteadOfEscaping() {
        // Given：共享 PG 死库——事务创建异常族不是 DataAccessException；白名单 catch
        // 漏 CannotCreateTransactionException 时，非关键路径 session memory 加载会逃逸成 500 打挂全入口
        stubExecutorRunsInline();
        DaSharedPgRepository pg = mock(DaSharedPgRepository.class);
        when(pg.inTenant(any(), any()))
                .thenThrow(new CannotCreateTransactionException("Could not open JDBC Connection for transaction"));
        DaCompatControl control = new DaCompatControl(taskExecutorService, fixedProvider(agentManager),
                fixedProvider(pg), emptyProvider(), new DaProviderTester(), PROPS, emptyProvider(),
                new DaFileWhitelistValidator(List.of()), new DaAnswerWaitRegistry(), emptyProvider(), emptyProvider());
        DaCompatController guarded = new DaCompatController(channelOf(buffer, registry, execution -> {
            throw new IllegalStateException("model connection refused");
        }, properties), control);
        // When：入口不抛——富化降级后任务照常受理并走到任务层终态
        ResponseEntity<Map<String, Object>> response = guarded.runSync(
                new DaRunRequest("sess-pg-down", "hi", null, null, null, null, null), null);
        // Then：响应来自任务层（code 为模型错误），不是富化异常逃逸
        verify(pg).inTenant(any(), any());
        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getBody()).containsEntry("code", DaErrorCodes.MODEL_ERROR);
        assertThat(registry.listBySession("sess-pg-down").get(0).getStatus()).isEqualTo("failed");
    }

    @Test
    void runStream_mediaNotWhitelisted_rejectedWithDaFile003() {
        // Given：媒体库返回白名单外扩展名的媒体（媒体路径必须纳入白名单校验）
        DaMediaStore store = mock(DaMediaStore.class);
        when(store.getMeta("sess-media", "m-exe")).thenReturn(Optional.of(
                new DaMediaStore.DaMediaMeta("m-exe", "payload.exe", "application/octet-stream", 128L,
                        null, null, null)));
        DaCompatControl control = controlOf(mock(ExecutorService.class),
                fixedProvider(agentManager), fixedProvider(store),
                new DaFileWhitelistValidator(List.of("md", "txt")));
        DaCompatController guarded = new DaCompatController(
                channelOf(buffer, registry, (execution) -> { }, properties),
                control);
        DaRunRequest body = new DaRunRequest("sess-media", "看看附件", List.of("m-exe"), null, null, null, null);
        // When / Then：受理前拒绝，400 业务错误面含 DA-FILE-003（校验器未启用时为空操作不拦截）
        assertThatThrownBy(() -> guarded.runStream(body, null))
                .isInstanceOf(DaCompatValidationException.class)
                .hasMessageContaining("DA-FILE-003");
    }

    @Test
    void runStream_mediaWhitelistedOrValidatorInactive_accepted() {
        // Given：白名单内扩展名的媒体 + 未启用校验器的控制器
        DaMediaStore store = mock(DaMediaStore.class);
        when(store.getMeta("sess-media-ok", "m-md")).thenReturn(Optional.of(
                new DaMediaStore.DaMediaMeta("m-md", "notes.md", "text/markdown", 64L, null, null, null)));
        DaCompatControl control = controlOf(mock(ExecutorService.class),
                fixedProvider(agentManager), fixedProvider(store),
                new DaFileWhitelistValidator(List.of()));
        DaCompatController open = new DaCompatController(
                channelOf(buffer, registry, (execution) -> { }, properties),
                control);
        DaRunRequest body = new DaRunRequest("sess-media-ok", "看看附件", List.of("m-md"), null, null, null,
                null);
        // When / Then：校验器未启用，媒体正常受理（响应为 SSE 流，不抛校验异常）
        assertThat(open.runStream(body, null).getStatusCode().value()).isEqualTo(200);
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> fixedProvider(T instance) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(instance);
        return provider;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> emptyProvider() {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        return provider;
    }

    private static DaCompatChannel channelOf(DaTaskEventBuffer buffer, DaTaskRegistry registry,
            DaTaskExecutor taskExecutor, DaCompatProperties properties) {
        return new DaCompatChannel(buffer, registry, taskExecutor, properties, new ObjectMapper(), List.of());
    }

    private static DaCompatControl controlOf(ExecutorService taskExecutorService,
            ObjectProvider<AgentInstanceManager> agentManagerProvider,
            ObjectProvider<DaMediaStore> mediaStoreProvider,
            DaFileWhitelistValidator fileWhitelistValidator) {
        return new DaCompatControl(taskExecutorService, agentManagerProvider, emptyProvider(),
                mediaStoreProvider, new DaProviderTester(), PROPS, emptyProvider(),
                fileWhitelistValidator, new DaAnswerWaitRegistry(), emptyProvider(), emptyProvider());
    }

    private DaCompatController syncControllerOf(DaTaskExecutor taskExecutor) {
        return new DaCompatController(channelOf(buffer, registry, taskExecutor, properties),
                controlOf(taskExecutorService, fixedProvider(agentManager), emptyProvider(),
                        new DaFileWhitelistValidator(List.of())));
    }

    private DaCompatController controllerWithMaterializer(DaSkillMaterializer materializer) {
        DaCompatControl control = new DaCompatControl(taskExecutorService, fixedProvider(agentManager),
                emptyProvider(), emptyProvider(), new DaProviderTester(), PROPS, emptyProvider(),
                new DaFileWhitelistValidator(List.of()), new DaAnswerWaitRegistry(), emptyProvider(),
                materializer == null ? emptyProvider() : fixedProvider(materializer));
        return new DaCompatController(channelOf(buffer, registry, submissions::add, properties), control);
    }

    @Test
    void reconcileSkills_namesEmpty_runsFullReconcile() {
        DaSkillMaterializer materializer = mock(DaSkillMaterializer.class);
        when(materializer.reconcileAll()).thenReturn(new DaSkillMaterializer.ReconcileReport(2, 0));
        ResponseEntity<Map<String, Object>> response = controllerWithMaterializer(materializer)
                .reconcileSkills(new DaSkillReconcileRequest(List.of(), "skill_changed"), "t1");
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("status", "ok")
                .containsEntry("rebuilt", 2).containsEntry("removed", 0)
                .containsKey("syncedAt");
        verify(materializer).reconcileAll();
    }

    @Test
    void reconcileSkills_namesGiven_runsNamesReconcile() {
        DaSkillMaterializer materializer = mock(DaSkillMaterializer.class);
        when(materializer.reconcileNames(List.of("skill-a")))
                .thenReturn(new DaSkillMaterializer.ReconcileReport(1, 1));
        ResponseEntity<Map<String, Object>> response = controllerWithMaterializer(materializer)
                .reconcileSkills(new DaSkillReconcileRequest(List.of("skill-a"), null), "t1");
        assertThat(response.getBody()).containsEntry("rebuilt", 1).containsEntry("removed", 1);
        verify(materializer).reconcileNames(List.of("skill-a"));
    }

    @Test
    void reconcileSkills_noMaterializer_throwsDataPlaneUnavailable() {
        DaCompatController withoutMaterializer = controllerWithMaterializer(null);
        assertThatThrownBy(() -> withoutMaterializer.reconcileSkills(null, null))
                .isInstanceOf(DaDataPlaneUnavailableException.class);
    }

    @Test
    void reconcileSkills_namesOverLimit_rejected() {
        List<String> tooMany = new ArrayList<>();
        for (int index = 0; index <= 500; index++) {
            tooMany.add("skill-" + index);
        }
        DaSkillMaterializer materializer = mock(DaSkillMaterializer.class);
        assertThatThrownBy(() -> controllerWithMaterializer(materializer)
                .reconcileSkills(new DaSkillReconcileRequest(tooMany, null), "t1"))
                .isInstanceOf(DaCompatValidationException.class);
    }

    @Test
    void answer_pendingPermissionApproval_structuredPayloadResumed() {
        // Given：挂起权限确认的任务
        stubExecutorRunsInline();
        DaTaskRecord record = new DaTaskRecord("t1", "sess-1", "general", "写文件");
        record.setAwaitingQuestion(true);
        record.notePermissionAsk("tc-42");
        registry.register(record);
        // When：批准话术
        ResponseEntity<Map<String, Object>> response =
                controller.answer("t1", new DaAnswerRequest("允许", null), "sess-1", null);
        // Then：续跑载荷经 runtime.remoteToolResults 定向回填 {approved:true, feedback}
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(submissions).hasSize(1);
        Object results = submissions.get(0).request().getMetadata().get("runtime.remoteToolResults");
        assertThat(results).isInstanceOf(Map.class);
        assertThat(results).isEqualTo(Map.of("tc-42", Map.of("approved", true, "feedback", "允许")));
        assertThat(submissions.get(0).request().getMessages()).isEmpty();
        assertThat(record.getPendingPermissionToolCallId()).isNull();
    }

    @Test
    void answer_pendingPermissionRejection_approvedFalse() {
        // Given / When：拒绝话术
        stubExecutorRunsInline();
        DaTaskRecord record = new DaTaskRecord("t1", "sess-1", "general", "写文件");
        record.setAwaitingQuestion(true);
        record.notePermissionAsk("tc-42");
        registry.register(record);
        controller.answer("t1", new DaAnswerRequest("拒绝", null), "sess-1", null);
        // Then
        Object results = submissions.get(0).request().getMetadata().get("runtime.remoteToolResults");
        assertThat(results).isEqualTo(Map.of("tc-42", Map.of("approved", false,
                "feedback", DaCompatController.denialFeedback("拒绝"))));
        assertThat(DaCompatController.denialFeedback("拒绝")).startsWith("[PERMISSION_DENIED] The user rejected")
                .doesNotContain("User's reason").contains("Do not retry");
    }

    @Test
    void answer_pendingPermissionArbitraryText_treatedAsRejection() {
        // Given / When：任意文本（非批准话术一律拒绝，防死循环）
        stubExecutorRunsInline();
        DaTaskRecord record = new DaTaskRecord("t1", "sess-1", "general", "写文件");
        record.setAwaitingQuestion(true);
        record.notePermissionAsk("tc-42");
        registry.register(record);
        controller.answer("t1", new DaAnswerRequest("我再想想", null), "sess-1", null);
        // Then
        Object results = submissions.get(0).request().getMetadata().get("runtime.remoteToolResults");
        assertThat(results).isEqualTo(Map.of("tc-42", Map.of("approved", false,
                "feedback", DaCompatController.denialFeedback("我再想想"))));
        assertThat(DaCompatController.denialFeedback("我再想想")).contains("User's reason: 我再想想.");
    }

    @Test
    void answer_pendingPlainQuestion_plainTextContinuationUnchanged() {
        // Given：普通 ask_user 待答（无权限确认键）
        stubExecutorRunsInline();
        DaTaskRecord record = new DaTaskRecord("t1", "sess-1", "general", "问题");
        record.setAwaitingQuestion(true);
        registry.register(record);
        // When
        controller.answer("t1", new DaAnswerRequest("选 A", null), "sess-1", null);
        // Then：维持文本续跑（既有行为不变），不走结构化槽位
        assertThat(submissions.get(0).request().getMetadata())
                .doesNotContainKey("runtime.remoteToolResults");
        assertThat(submissions.get(0).request().getMessages())
                .isEqualTo(List.of(Map.of("role", "user", "content", "选 A")));
        // 回答先推给页面；续跑段不流式，ask_user 的工具结果到任务结束才下发且为空
        assertThat(buffer.getEventsSince("t1", null)).extracting(DaEventEnvelope::event)
                .contains("ask_user_answered");
    }

    @Test
    void answer_noPendingQuestion_404() {
        // Given：无挂起确认（claimAnswer 原子认领失败）
        DaTaskRecord record = new DaTaskRecord("t1", "sess-1", "general", "输入");
        registry.register(record);
        // When / Then
        assertThatThrownBy(() -> controller.answer("t1", new DaAnswerRequest("同意", null), "sess-1", null))
                .isInstanceOf(DaTaskNotFoundException.class)
                .hasMessageContaining("No pending question");
    }

    @Test
    void answer_secondParallelAskDuringContinuation_queuedNotSubmitted() {
        // Given：同一轮两条确认，第一条已答、续跑中
        stubExecutorRunsInline();
        DaTaskRecord record = new DaTaskRecord("t1", "sess-1", "general", "并行两个 bash");
        record.notePermissionAsk("tc-a");
        record.notePermissionAsk("tc-b");
        record.setAwaitingQuestion(true);
        registry.register(record);
        controller.answer("t1", new DaAnswerRequest("允许", "tc-a"), "sess-1", null);
        submissions.clear();
        // When：第二条在续跑停下之前作答
        ResponseEntity<Map<String, Object>> response =
                controller.answer("t1", new DaAnswerRequest("拒绝", "tc-b"), "sess-1", null);
        // Then：2xx 且对前端仍是 answered（前端后端只认 answered），queued 标明先存下；不另起续跑
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("status", "answered").containsEntry("queued", Boolean.TRUE)
                .containsEntry("toolCallId", "tc-b");
        assertThat(submissions).isEmpty();
        // 续跑停到 tc-b 时取出的是拒绝载荷
        record.beginRun();
        record.notePermissionAsk("tc-b");
        assertThat(record.settleAwaiting(true)).containsExactly(Map.entry("tc-b",
                Map.of("approved", false, "feedback", DaCompatController.denialFeedback("拒绝"))));
    }

    @Test
    void answer_targetedFirstOfTwo_resumesThatToolCall() {
        // Given：两条确认待答
        stubExecutorRunsInline();
        DaTaskRecord record = new DaTaskRecord("t1", "sess-1", "general", "并行两个 bash");
        record.notePermissionAsk("tc-a");
        record.notePermissionAsk("tc-b");
        record.setAwaitingQuestion(true);
        registry.register(record);
        // When：回答指向第一条
        controller.answer("t1", new DaAnswerRequest("允许", "tc-a"), "sess-1", null);
        // Then：按 toolCallId 定向回填第一条
        assertThat(submissions.get(0).request().getMetadata().get("runtime.remoteToolResults"))
                .isEqualTo(Map.of("tc-a", Map.of("approved", true, "feedback", "允许")));
    }

    @Test
    void answer_toolCallIdNotOfThisTask_404EvenWhileAwaiting() {
        // Given
        DaTaskRecord record = new DaTaskRecord("t1", "sess-1", "general", "写文件");
        record.notePermissionAsk("tc-42");
        record.setAwaitingQuestion(true);
        registry.register(record);
        // When / Then：回答对应的确认不属于本任务时仍报错，且不认领待答
        assertThatThrownBy(() -> controller.answer("t1", new DaAnswerRequest("允许", "tc-other"), "sess-1", null))
                .isInstanceOf(DaTaskNotFoundException.class)
                .hasMessageContaining("No pending question");
        assertThat(record.isAwaitingQuestion()).isTrue();
        assertThat(submissions).isEmpty();
    }

    @Test
    void waitUserAnswer_answerPosted_waiterUnblockedWithAnswer() throws Exception {
        // Given：挂起待答任务 + 等待方经端点阻塞（回答到达由 /answer 配对释放）
        stubExecutorRunsInline();
        properties.setWaitAnswerTimeoutMs(5_000L);
        DaTaskRecord record = new DaTaskRecord("t-w", "sess-1", "general", "问题");
        record.setAwaitingQuestion(true);
        registry.register(record);
        ExecutorService pool = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0L,
                TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        AtomicReference<ResponseEntity<Map<String, Object>>> seen = new AtomicReference<>();
        pool.submit(() -> seen.set(controller.waitUserAnswer("t-w", "sess-1", null)));
        Thread.sleep(300L);
        // When：回答端点认领成功
        controller.answer("t-w", new DaAnswerRequest("选 A", "tc-w"), "sess-1", null);
        pool.shutdown();
        // Then：等待方拿到回答，无超时标记
        assertThat(pool.awaitTermination(6L, TimeUnit.SECONDS)).isTrue();
        assertThat(seen.get().getBody()).containsEntry("answer", "选 A")
                .doesNotContainKey("timeout");
    }

    @Test
    void waitUserAnswer_timeout_returnsEmptyWithMarker() {
        // Given：无人回答，短超时
        properties.setWaitAnswerTimeoutMs(100L);
        registry.register(new DaTaskRecord("t-x", "sess-1", "general", "输入"));
        // When / Then：空回答 + timeout 标记（TS client "" 兜底语义同源）
        assertThat(controller.waitUserAnswer("t-x", "sess-1", null).getBody())
                .containsEntry("answer", "").containsEntry("timeout", Boolean.TRUE);
    }

    @Test
    void waitUserAnswer_wrongSession_rejected404() {
        // Given：运行中任务
        registry.register(new DaTaskRecord("t-y", "sess-1", "general", "输入"));
        // When / Then：属主失配按 404（与控制面同纪律）
        assertThatThrownBy(() -> controller.waitUserAnswer("t-y", "sess-other", null))
                .isInstanceOf(DaTaskNotFoundException.class)
                .hasMessageContaining("Task not found");
    }

    @Test
    void tools_initResultAbsent_returnsEmptyList() {
        // Given：宿主初始化结果缺席（initResultProvider 空）
        // When / Then：裸数组空清单（TS listTools 按 Array.isArray 直读）
        assertThat(controller.tools().getBody()).isEmpty();
    }

    @Test
    void tools_templateAgentTools_manifestRowsEmitted() {
        // Given：模板 Agent 注册表一件工具（元数据总表缺省 → 非 deferred）
        com.openjiuwen.da.config.DaInitResult init = mock(com.openjiuwen.da.config.DaInitResult.class);
        DeepAgent template = mock(DeepAgent.class);
        com.openjiuwen.core.singleagent.agents.ReActAgent coreAgent =
                mock(com.openjiuwen.core.singleagent.agents.ReActAgent.class);
        com.openjiuwen.core.singleagent.AbilityManager abilities =
                mock(com.openjiuwen.core.singleagent.AbilityManager.class);
        when(init.getDeepAgent()).thenReturn(template);
        when(template.getAgent()).thenReturn(coreAgent);
        when(coreAgent.getAbilityManager()).thenReturn(abilities);
        when(abilities.getTools()).thenReturn(Map.of("file_read",
                com.openjiuwen.core.foundation.tool.ToolCard.builder()
                        .id("file_read").name("file_read").description("读文件").build()));
        DaCompatControl control = new DaCompatControl(mock(ExecutorService.class),
                fixedProvider(agentManager), emptyProvider(), emptyProvider(), new DaProviderTester(),
                PROPS, emptyProvider(), new DaFileWhitelistValidator(List.of()),
                new DaAnswerWaitRegistry(), fixedProvider(init), emptyProvider());
        DaCompatController withTools = new DaCompatController(
                channelOf(buffer, registry, (execution) -> { }, properties), control);
        // When / Then：manifest 行经端点出裸数组
        assertThat(withTools.tools().getBody()).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("name", "file_read").containsEntry("description", "读文件")
                .containsEntry("deferred", false).containsEntry("readOnly", false));
    }
}
