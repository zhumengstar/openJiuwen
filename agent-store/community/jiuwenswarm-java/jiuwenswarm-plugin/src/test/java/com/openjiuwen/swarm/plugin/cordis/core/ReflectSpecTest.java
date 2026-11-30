package com.openjiuwen.swarm.plugin.cordis.core;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Port of {@code packages/core/tests/reflect.spec.ts}. The 4 it-blocks:
 * Context.is, access check, service injection, service inject leak.
 */
class ReflectSpecTest {

    @Test
    void contextIsRecognizesContextSubclass() {
        class SubContext extends Context {
        }
        assertThat(Context.is(new SubContext())).isTrue();
    }

    @Test
    void accessCheck() throws Exception {
        Context root = new Context();
        AtomicBoolean ran1 = new AtomicBoolean(false);
        AtomicBoolean ran2 = new AtomicBoolean(false);

        // Plugin 1: access checks. Uses anonymous class (not lambda) so each
        // plugin gets a distinct runtime key (Java may intern structurally
        // identical lambdas).
        root.plugin(new Plugin() {
            @Override
            public void apply(Context ctx, Object config) {
                ran1.set(true);
                assertThat(root.get("prototype")).isNull();
                assertThat(root.get("constructor")).isNull();
                assertThatThrownBy(() -> ctx.get("bar"))
                        .hasMessageContaining("cannot get property \"bar\" without inject");
                assertThatThrownBy(() -> ctx.set("bar", 0))
                        .hasMessageContaining("cannot set property \"bar\" without provide");
            }

            @Override
            public String name() {
                return "accessCheck1";
            }
        }, null);

        root.plugin(new Plugin() {
            @Override
            public void apply(Context ctx, Object config) {
                ran2.set(true);
                assertThatThrownBy(() -> ctx.set("foo", 0))
                        .hasMessageContaining("cannot set property \"foo\" without provide");
                ctx.provide("foo");
                assertThatThrownBy(() -> ctx.provide("foo"))
                        .hasMessageContaining("service \"foo\" has been registered at <root>");
                ctx.set("foo", 0);
            }

            @Override
            public String name() {
                return "accessCheck2";
            }
        }, null);

        assertThat(ran1.get()).isTrue();
        assertThat(ran2.get()).isTrue();
    }

    @Test
    void serviceInjection() {
        Context root = new Context();
        root.mixin("foo", List.of("bar"));
        root.provide("foo");
        root.set("foo", Map.of("bar", 1));

        assertThat(root.get("foo")).isNotNull();
        assertThat(root.get("bar")).isNull();
        assertThat(root.get("root", false)).isNull();
    }

    @Test
    void serviceInjectLeak() throws Exception {
        Context root = new Context();
        root.provide("foo");
        root.set("foo", Map.of("bar", 1));

        Map<String, Object> injectMap = new LinkedHashMap<>();
        injectMap.put("foo", null);
        Fiber fiber = root.inject(injectMap, (ctx, config) -> {
        });
        assertThat(fiber.ctx.get("foo")).isNotNull();

        fiber.dispose.get().join();

        assertThatThrownBy(() -> fiber.ctx.get("foo"))
                .hasMessageContaining("cannot get required service \"foo\" in inactive context");
    }
}
