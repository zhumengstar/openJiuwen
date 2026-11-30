/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.runner;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * Run-space pump failure surface (L2 §4.4/D2): a per-iteration {@link RuntimeException} must not
 * kill the pump thread, and the log line must carry the stable reason name + numeric code
 * ({@code MULTI_AGENT_RUN_SPACE_EXECUTION_ERROR} / 103231) alongside the original exception
 * detail (acceptance contract {@code runSpaceFailureIsRecordedAndIsolated}).
 *
 * @since 0.1.1
 */
class AgentRunSpaceTest {
    @Test
    void pumpFailureLogsStableReasonNameAndCodeAndKeepsDetail() throws Exception {
        StandaloneRunner throwing = new StandaloneRunner() {
            private boolean exploded;

            @Override
            public ProcessResult processNext() {
                if (!exploded) {
                    exploded = true;
                    throw new IllegalStateException("bad envelope payload");
                }
                return ProcessResult.noMessages();
            }
        };
        AgentRunSpace space = new AgentRunSpace(throwing);
        List<String> logged = new CopyOnWriteArrayList<>();
        CountDownLatch failureLogged = new CountDownLatch(1);
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                logged.add(record.getMessage());
                if (record.getMessage().contains("bad envelope payload")) {
                    failureLogged.countDown();
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        capture.setLevel(Level.ALL);
        Logger logger = Logger.getLogger(AgentRunSpace.class.getName());
        logger.addHandler(capture);
        try {
            space.start();
            assertThat(failureLogged.await(5, TimeUnit.SECONDS)).as("this run's failure log received").isTrue();
            assertThat(logged).anySatisfy(line -> assertThat(line)
                    .contains("MULTI_AGENT_RUN_SPACE_EXECUTION_ERROR")
                    .contains("103231")
                    .contains("bad envelope payload"));
        } finally {
            logger.removeHandler(capture);
            space.stop();
        }
    }
}
