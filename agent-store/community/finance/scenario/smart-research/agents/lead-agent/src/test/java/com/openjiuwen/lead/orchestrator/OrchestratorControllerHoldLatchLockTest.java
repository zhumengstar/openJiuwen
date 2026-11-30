/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * hold 终态退出条件锁（方案 D，断裂②，spec 定向重写对话链路由根修-2026-10-15）。
 *
 * <p>缺陷（第三轮 live 实测）：{@code holdLoop} 在编排器终态即退、SSE 流同瞬间关闭（实测 hold
 * 退出 22:17:52.394 → 流关闭 22:17:52.609，+0.2s），而 {@code RewriteQaRefresher} 看门线程在 DAG
 * 终态后还要跑全报告复检（实测 86s）才 submit REWRITE_DONE 完成播报 → 播报落到死 emitter、
 * {@code sendSseEvent} 静默吞掉「⭐ 复评一下」气泡。修法=终态退出前查「复检在飞」latch。
 *
 * <p>为什么锁源码而不是跑编排：{@code holdLoop} 是 private，且依赖 SseEmitter + 真编排器实例
 * （起 DAG、跑 LLM）——单测起不来。本测试锁的是「终态退出路径必须先过 latch 判定」这一结构事实：
 * 条件被删/被挪到 return 之后/改成忙等，都直接红（这类改动是静默回归——气泡消失无报错无日志）。
 * 先例：{@code ReActWriterPendingSettleLockTest}（同款源码结构断言）、
 * {@link OrchestratorControllerAnchorLockTest}（同包字面量锁）。
 */
class OrchestratorControllerHoldLatchLockTest {
    private static final Logger log = LoggerFactory.getLogger(OrchestratorControllerHoldLatchLockTest.class);

    private static final String SRC =
        "src/main/java/com/openjiuwen/lead/orchestrator/OrchestratorController.java";

    private static String source() {
        try {
            return Files.readString(Path.of(SRC));
        } catch (IOException e) {
            return fail("读不到源文件（cwd 应为 lead-agent 模块根）: " + e.getMessage());
        }
    }

    /**
     * 从签名起做大括号配平提取方法体。 
     *
     * @param src 来源。
     * @param signature 签名。
     * @return 返回方法请求体的结果。
     */
    private static String methodBody(String src, String signature) {
        int sig = src.indexOf(signature);
        if (sig < 0) {
            fail("找不到方法签名: " + signature);
        }
        int open = src.indexOf('{', sig);
        int depth = 0;
        for (int i = open; i < src.length(); i++) {
            char c = src.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return src.substring(open, i + 1);
            } else {
                // 其余字符与大括号配平无关，跳过继续扫描
                log.debug("methodBody scan: character unrelated to brace balance, skipping: {}", c);
            }
        }
        return fail("方法体大括号不配平: " + signature);
    }

    /**
     * hold 循环体：G.MET.01 整改（方法行数）后从 {@code holdLoop} 抽为
     * {@code handleInactiveState}（非活跃状态：扩搜新实例 / 复检在飞 / 真终态）、
     * {@code holdForRewriteQaRecheck}（复检保持段）与 {@code sleepQuietly}（退避休眠），
     * 拼接后等价于原单一方法体，相对顺序即原执行顺序。
     *
     * @return 返回 hold 循环相关代码的结果。
     */
    private static String holdLoopBody() {
        String src = source();
        return methodBody(src, "private void holdLoop(SseEmitter emitter, String sessionId,")
                + methodBody(src, "private HoldStep handleInactiveState(")
                + methodBody(src, "private boolean holdForRewriteQaRecheck(")
                + methodBody(src, "private static boolean sleepQuietly(");
    }

    /**
     * 重订阅面的 hold 循环体：G.DCL.02 整改后从 {@code resubscribeStream} 抽为
     * {@code holdResubscribeUntilTerminal}（仅供该方法调用），两段拼接后等价于原单一方法体，
     * 相对顺序即原执行顺序。
     *
     * @return 返回重订阅 hold 相关代码的结果。
     */
    private static String resubscribeBody() {
        String src = source();
        return methodBody(src, "public SseEmitter resubscribeStream(")
                + methodBody(src, "private void holdResubscribeUntilTerminal(");
    }

    @Test
    void terminalExitMustPassRefreshPendingLatchCheck() {
        String body = holdLoopBody();
        int latch = body.indexOf("RewriteQaRefresher.isRefreshPending(sessionId)");
        int terminalReturn = body.indexOf("orchestrator terminal state=");
        assertTrue(latch >= 0,
            "holdLoop 终态分支必须查 RewriteQaRefresher.isRefreshPending——删掉即断裂② 复现"
                + "（复评气泡静默消失，无报错无日志）");
        assertTrue(terminalReturn > latch,
            "latch 判定必须在终态收流（编排器终态日志/return）之前；挪到之后=判了也不拦");
    }

    @Test
    void waitSegmentNoBusyWait_stillBoundedByMaxAndDisconnect() {
        String body = holdLoopBody();
        assertTrue(body.contains("Thread.sleep"),
            "latch 续保持段必须有退避（2s 轮询）——否则 2s×N 忙等烧 CPU");
        assertTrue(body.contains("continue"),
            "latch 在飞时须 continue 续保持，不得落到 return");
        assertTrue(body.contains("HOLD_STREAM_MAX_MS"),
            "循环仍受 90min 上限约束（复检卡死不得挂住 SSE 一整天）");
        assertTrue(body.contains("stopFlag.get()"),
            "客户端断连退出条件原样保留（用户关页面不该被复检窗口挂住）");
        assertFalse(body.contains("while (true)"), "不得无界等待");
    }

    @Test
    void waitSegmentKeepAliveHint_noSilentWindow() {
        String body = holdLoopBody();
        int latch = body.indexOf("RewriteQaRefresher.isRefreshPending(sessionId)");
        int after = latch < 0 ? -1 : body.indexOf("safeSendToken", latch);
        assertTrue(after > latch,
            "latch 段要有保活提示（复检分钟级，静默等待=修了气泡却让用户以为卡死）");
    }

    /**
     * 重订阅面同缺陷：用户在批重写 DAG 期间刷新页面 → 原请求 hold 随断连退出，只剩重订阅流；
     *  它若在终态即收流（收尾块摘 resubscribeEmitters），86s 后的播报同样无处可去。 
     */
    @Test
    void resubscribeHoldMustPassLatch() {
        String body = resubscribeBody();
        int latch = body.indexOf("RewriteQaRefresher.isRefreshPending(sessionId)");
        int terminalLog = body.indexOf("Resubscribe hold terminal state");
        assertTrue(latch >= 0,
            "resubscribeStream 的终态分支必须查 RewriteQaRefresher.isRefreshPending——"
                + "刷新页面后的重订阅面同样会丢「⭐ 复评一下」气泡");
        assertTrue(terminalLog > latch, "latch 判定必须在重订阅终态收流之前");
        assertTrue(body.contains("Thread.sleep(2000)"), "等待段须有退避，不得忙等");
        assertTrue(body.contains("90 * 60_000L"), "重订阅循环仍受 90min 上限约束");
    }
}
