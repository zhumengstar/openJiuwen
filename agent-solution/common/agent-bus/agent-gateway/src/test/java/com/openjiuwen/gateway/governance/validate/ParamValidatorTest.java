/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.governance.validate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.openjiuwen.gateway.governance.ErrorCodes;
import com.openjiuwen.gateway.governance.GovernanceContext;
import com.openjiuwen.gateway.governance.GovernanceException;
import com.openjiuwen.gateway.governance.MethodResultException;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for G3 {@link ParamValidator} (FEAT-011 L2 §3.5 T-G3-1..T-G3-6).
 */
class ParamValidatorTest {
    private static final String CREATE_NO_AGENT =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                    + "\"params\":{\"message\":{\"messageId\":\"m1\",\"parts\":[{\"text\":\"hi\"}]}}}";
    private static final String CREATE_WITH_AGENT =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                    + "\"params\":{\"message\":{\"messageId\":\"m1\",\"parts\":[{\"text\":\"hi\"}]},"
                    + "\"metadata\":{\"agentId\":\"agent-9\"}}}";
    private static final String CREATE_EMPTY_AGENT =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                    + "\"params\":{\"message\":{\"messageId\":\"m1\",\"parts\":[{\"text\":\"hi\"}]},"
                    + "\"metadata\":{\"agentId\":\"\"}}}";
    private static final String RESUME =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                    + "\"params\":{\"message\":{\"messageId\":\"m2\",\"taskId\":\"task-7\",\"parts\":[]}}}";
    private static final String BAD_METHOD =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"message/send\",\"params\":{}}";
    private static final String STREAMING =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendStreamingMessage\","
                    + "\"params\":{\"message\":{\"messageId\":\"m3\",\"parts\":[{\"text\":\"hi\"}]},"
                    + "\"metadata\":{\"agentId\":\"agent-9\"}}}";

    // --- T1: S6/S8 whitelist + params.id (v0830) ---
    private static final String GET_TASK =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"GetTask\","
                    + "\"params\":{\"id\":\"task-123\"}}";
    private static final String SUBSCRIBE =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SubscribeToTask\","
                    + "\"params\":{\"id\":\"task-123\"}}";
    private static final String GET_TASK_MISSING_ID =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"GetTask\",\"params\":{}}";
    private static final String GET_TASK_TASK_ID_PATH =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"GetTask\","
                    + "\"params\":{\"taskId\":\"task-123\"}}";
    private static final String CANCEL_TASK =
            "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"CancelTask\","
                    + "\"params\":{\"taskId\":\"task-123\"}}";

    private final ParamValidator validator = new ParamValidator();

    private static GovernanceContext validate(ParamValidator v, String body) {
        GovernanceContext ctx = new GovernanceContext();
        v.validate(body, ctx);
        return ctx;
    }

    private static GovernanceException govern(Runnable action) {
        Throwable thrown = catchThrowable(action::run);
        assertThat(thrown).as("expected a GovernanceException").isNotNull();
        if (thrown instanceof GovernanceException ge) {
            return ge;
        }
        throw new AssertionError("expected GovernanceException but got: " + thrown);
    }

    @Test
    void createWithNonEmptyAgentIdPopulatesContext() {
        GovernanceContext ctx = validate(validator, CREATE_WITH_AGENT);
        assertThat(ctx.method()).isEqualTo("SendMessage");
        assertThat(ctx.agentId()).isEqualTo("agent-9");
        assertThat(ctx.taskId()).isNull();
        assertThat(ctx.messageId()).isEqualTo("m1");
    }

    @Test
    void createWithoutAgentIdReturns32602MethodResult() {
        // §8.2 根入口二级判别: root create without metadata.agentId (no usable target info) ->
        // MethodResultException (200 + -32602 standard face) guiding the caller to the
        // discovery endpoint — DF-Q01 keeps "no default-Agent fallback", the face changes.
        Throwable thrown = catchThrowable(() -> validate(validator, CREATE_NO_AGENT));
        assertThat(thrown).isInstanceOfSatisfying(MethodResultException.class,
                mre -> assertThat(mre.errorCode()).isEqualTo(ErrorCodes.VALIDATION_FAILED));
    }

    @Test
    void createWithEmptyAgentIdReturns32602MethodResult() {
        // Blank metadata.agentId provides no target info — same 二级判别 face as absent.
        Throwable thrown = catchThrowable(() -> validate(validator, CREATE_EMPTY_AGENT));
        assertThat(thrown).isInstanceOfSatisfying(MethodResultException.class,
                mre -> assertThat(mre.errorCode()).isEqualTo(ErrorCodes.VALIDATION_FAILED));
    }

    @Test
    void missingMessageReturns400ValidationMessage() {
        // ISSUE-98: 无 params.message → G3 拒绝 400 VALIDATION_MESSAGE(修复前放行→200 COMPLETED)
        String body = "{\"jsonrpc\":\"2.0\",\"id\":\"msg-020\",\"method\":\"SendMessage\"}";
        GovernanceException ge = govern(() -> validate(validator, body));
        assertThat(ge.code()).isEqualTo("VALIDATION_MESSAGE");
        assertThat(ge.httpStatus().value()).isEqualTo(400);
    }

    @Test
    void missingPartsReturns400ValidationMessage() {
        // ISSUE-98: params.message 存在但无 parts → 400
        String body = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                + "\"params\":{\"message\":{\"messageId\":\"m1\"}}}";
        GovernanceException ge = govern(() -> validate(validator, body));
        assertThat(ge.code()).isEqualTo("VALIDATION_MESSAGE");
    }

    @Test
    void emptyAgentIdAtParamsTopLevelReturns32602MethodResult() {
        // ISSUE-99 regression: agentId="" 放 params 顶层不再放行（修复前 200 COMPLETED）。
        // §8.2 起根入口创建类无可定位 agentId 统一落 -32602 标准面（拒绝语义不变，面升级）。
        Throwable thrown = catchThrowable(() -> validate(validator,
                "{\"jsonrpc\":\"2.0\",\"id\":\"msg-021\",\"method\":\"SendMessage\","
                        + "\"params\":{\"message\":{\"messageId\":\"m21\",\"parts\":[{\"text\":\"hello\"}]},"
                        + "\"agentId\":\"\"}}"));
        assertThat(thrown).isInstanceOfSatisfying(MethodResultException.class,
                mre -> assertThat(mre.errorCode()).isEqualTo(ErrorCodes.VALIDATION_FAILED));
    }

    @Test
    void resumeWithTaskIdPopulatesTaskId() {
        GovernanceContext ctx = validate(validator, RESUME);
        assertThat(ctx.taskId()).isEqualTo("task-7");
        assertThat(ctx.agentId()).isNull();
    }

    @Test
    void resumeMissingTaskIdIsTreatedAsCreate() {
        // No taskId -> classified as create (agentId required for create per DF-Q01).
        GovernanceContext ctx = validate(validator, CREATE_WITH_AGENT);
        assertThat(ctx.taskId()).isNull();
    }

    @Test
    void malformedBodyReturns400ValidationJsonrpc() {
        GovernanceException ge = govern(() -> validate(validator, "{not json"));
        assertThat(ge.code()).isEqualTo("VALIDATION_JSONRPC");
    }

    @Test
    void methodNotInWhitelistReturns400ValidationMethod() {
        GovernanceException ge = govern(() -> validate(validator, BAD_METHOD));
        assertThat(ge.code()).isEqualTo("VALIDATION_METHOD");
        assertThat(ge.httpStatus().value()).isEqualTo(400);
    }

    @Test
    void streamingMethodIsAccepted() {
        GovernanceContext ctx = validate(validator, STREAMING);
        assertThat(ctx.method()).isEqualTo("SendStreamingMessage");
    }

    @Test
    void fingerprintExcludesJsonRpcRequestId() {
        // ISSUE-84/85: 同一业务正文,仅顶层 id 不同(JSON-RPC 客户端重试惯例) → 同指纹 → 幂等复用而非 409
        String idA = "{\"jsonrpc\":\"2.0\",\"id\":\"A\",\"method\":\"SendMessage\","
                + "\"params\":{\"message\":{\"messageId\":\"m1\",\"parts\":[{\"text\":\"hi\"}]},"
                + "\"metadata\":{\"agentId\":\"agent-9\"}}}";
        String idB = "{\"jsonrpc\":\"2.0\",\"id\":\"B\",\"method\":\"SendMessage\","
                + "\"params\":{\"message\":{\"messageId\":\"m1\",\"parts\":[{\"text\":\"hi\"}]},"
                + "\"metadata\":{\"agentId\":\"agent-9\"}}}";
        assertThat(validate(validator, idA).idempotencyFingerprint())
                .isEqualTo(validate(validator, idB).idempotencyFingerprint());
    }

    @Test
    void fingerprintIsStableAcrossFieldOrder() {
        // ISSUE-84: 同一业务正文,JSON 字段顺序不同 → 同指纹(规范化键序排序)
        String orderA = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                + "\"params\":{\"message\":{\"messageId\":\"m1\",\"parts\":[{\"text\":\"hi\"}]},"
                + "\"metadata\":{\"agentId\":\"agent-9\"}}}";
        String orderB = "{\"jsonrpc\":\"2.0\",\"id\":\"2\",\"method\":\"SendMessage\","
                + "\"params\":{\"metadata\":{\"agentId\":\"agent-9\"},"
                + "\"message\":{\"parts\":[{\"text\":\"hi\"}],\"messageId\":\"m1\"}}}";
        assertThat(validate(validator, orderA).idempotencyFingerprint())
                .isEqualTo(validate(validator, orderB).idempotencyFingerprint());
    }

    @Test
    void fingerprintReflectsBusinessBody() {
        // 不同业务正文 → 不同指纹 → 幂等冲突 409(保留冲突检测)
        String body1 = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                + "\"params\":{\"message\":{\"messageId\":\"m1\",\"parts\":[{\"text\":\"hi\"}]},"
                + "\"metadata\":{\"agentId\":\"agent-9\"}}}";
        String body2 = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                + "\"params\":{\"message\":{\"messageId\":\"m1\",\"parts\":[{\"text\":\"bye\"}]},"
                + "\"metadata\":{\"agentId\":\"agent-9\"}}}";
        assertThat(validate(validator, body1).idempotencyFingerprint())
                .isNotEqualTo(validate(validator, body2).idempotencyFingerprint());
    }

    @Test
    void inlineAtExactLimitIsAccepted() {
        // ISSUE-86 缺陷①: rawBody 正好 65536 字节(规格上限,对齐 ForwardingEnvelope) → G3 通过,不抛 413
        String prefix = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                + "\"params\":{\"message\":{\"messageId\":\"m1\",\"parts\":[{\"text\":\"";
        String suffix = "\"}]},\"metadata\":{\"agentId\":\"agent-9\"}}}";
        int textLen = 65536 - prefix.length() - suffix.length();
        String body = prefix + "a".repeat(textLen) + suffix;
        GovernanceContext ctx = validate(validator, body);
        assertThat(ctx.messageId()).isEqualTo("m1");
    }

    @Test
    void inlineOverLimitReturns413PayloadTooLarge() {
        // ISSUE-86 缺陷①: text 70000B → rawBody > 65536(超规格上限) → G3 拒绝 413 PAYLOAD_TOO_LARGE
        String body = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"SendMessage\","
                + "\"params\":{\"message\":{\"messageId\":\"m1\",\"parts\":[{\"text\":\""
                + "a".repeat(70000) + "\"}]}}}";
        GovernanceException ge = govern(() -> validate(validator, body));
        assertThat(ge.code()).isEqualTo("PAYLOAD_TOO_LARGE");
        assertThat(ge.httpStatus().value()).isEqualTo(413);
    }

    @Test
    void getTaskWithParamsIdIsAccepted() {
        GovernanceContext ctx = validate(validator, GET_TASK);
        assertThat(ctx.method()).isEqualTo("GetTask");
        assertThat(ctx.taskId()).isEqualTo("task-123");
    }

    @Test
    void subscribeToTaskWithParamsIdIsAccepted() {
        GovernanceContext ctx = validate(validator, SUBSCRIBE);
        assertThat(ctx.method()).isEqualTo("SubscribeToTask");
        assertThat(ctx.taskId()).isEqualTo("task-123");
    }

    @Test
    void getTaskMissingParamsIdReturns400ValidationTaskId() {
        GovernanceException ge = govern(() -> validate(validator, GET_TASK_MISSING_ID));
        assertThat(ge.code()).isEqualTo("VALIDATION_TASK_ID");
        assertThat(ge.httpStatus().value()).isEqualTo(400);
    }

    @Test
    void getTaskWithParamsTaskIdDoesNotSatisfy() {
        // Gateway reads params.id, NOT params.taskId — wrong path → VALIDATION_TASK_ID
        GovernanceException ge = govern(() -> validate(validator, GET_TASK_TASK_ID_PATH));
        assertThat(ge.code()).isEqualTo("VALIDATION_TASK_ID");
    }

    @Test
    void cancelTaskNotInWhitelistReturns400ValidationMethod() {
        // S7 not implemented — CancelTask rejected (not faked success)
        GovernanceException ge = govern(() -> validate(validator, CANCEL_TASK));
        assertThat(ge.code()).isEqualTo("VALIDATION_METHOD");
        assertThat(ge.httpStatus().value()).isEqualTo(400);
    }
}
