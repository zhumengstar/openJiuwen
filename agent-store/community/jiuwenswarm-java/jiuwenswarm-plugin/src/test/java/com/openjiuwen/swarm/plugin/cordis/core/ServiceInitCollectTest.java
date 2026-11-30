package com.openjiuwen.swarm.plugin.cordis.core;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fourth-round: Service.init() disposable must run when the owning fiber disposes.
 */
class ServiceInitCollectTest {

    @Test
    void serviceInitDisposableRunsOnFiberDispose() throws Exception {
        Context root = new Context();
        Fiber f = root.registry().plugin(InitService.class, null, root);
        f.await().join();
        System.out.println("[s4] fiber state=" + f.state);
        System.out.println("[s4] isolate keys=" + root.isolate.keySet());
        System.out.println("[s4] store size=" + root.reflect().store.size());
        assertThat(root.get("initSvc")).isNotNull();
        // dispose the fiber that owns the service
        Object v = root.get("initSvc");
        Fiber owner = ((Service) v).ctx.fiber();
        owner.dispose.get().join();
        assertThat(InitService.disposed.get()).isEqualTo(1);
    }

    public static class InitService extends Service {
        static AtomicInteger disposed = new AtomicInteger(0);

        InitService(Context ctx, Object config) {
            super(ctx, "initSvc");
        }

        @Override
        protected Disposable<?> init() {
            return (Disposable<Void>) () -> {
                disposed.incrementAndGet();
                return null;
            };
        }
    }
}
