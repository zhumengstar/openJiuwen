package com.openjiuwen.swarm.common.concurrent;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ThreadsTest {
    @Test
    void startsNamedDaemonThreadsUsingJava17Apis() throws Exception {
        CountDownLatch ran = new CountDownLatch(1);
        Thread thread = Threads.startDaemon("compat-thread", ran::countDown);

        assertThat(ran.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(thread.getName()).isEqualTo("compat-thread");
        assertThat(thread.isDaemon()).isTrue();
    }
}
