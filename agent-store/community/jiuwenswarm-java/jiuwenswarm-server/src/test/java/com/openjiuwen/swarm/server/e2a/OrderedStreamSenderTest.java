package com.openjiuwen.swarm.server.e2a;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrderedStreamSenderTest {
    @Test
    void recoversAfterExecutorAndConsumerFailure() {
        var submissions = new java.util.concurrent.atomic.AtomicInteger();
        OrderedStreamSender rejected = new OrderedStreamSender(task -> {
            if (submissions.getAndIncrement() == 0) throw new RejectedExecutionException("stopped");
            task.run();
        });
        assertThatThrownBy(() -> rejected.execute(() -> {})).isInstanceOf(RejectedExecutionException.class);
        List<String> delivered = new ArrayList<>();
        rejected.execute(() -> delivered.add("recovered"));
        OrderedStreamSender inline = new OrderedStreamSender(null);
        assertThatThrownBy(() -> inline.execute(() -> { throw new IllegalStateException("closed"); }))
                .isInstanceOf(IllegalStateException.class);
        inline.execute(() -> delivered.add("next"));
        assertThat(delivered).containsExactly("recovered", "next");
    }

    @Test
    void preservesOrderAndRejectsSlowConsumerOverflow() {
        List<Runnable> scheduled = new ArrayList<>();
        List<Integer> delivered = new ArrayList<>();
        OrderedStreamSender sender = new OrderedStreamSender(scheduled::add);
        for (int index = 0; index < 256; index++) {
            int value = index;
            sender.execute(() -> delivered.add(value));
        }
        assertThat(scheduled).hasSize(1);
        assertThatThrownBy(() -> sender.execute(() -> {})).isInstanceOf(RejectedExecutionException.class);
        scheduled.removeFirst().run();
        assertThat(delivered).containsExactlyElementsOf(java.util.stream.IntStream.range(0, 256).boxed().toList());
        sender.execute(() -> delivered.add(256));
        scheduled.removeFirst().run();
        assertThat(delivered).hasSize(257);
    }
}
