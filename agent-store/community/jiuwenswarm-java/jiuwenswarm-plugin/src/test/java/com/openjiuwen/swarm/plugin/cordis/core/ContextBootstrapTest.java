package com.openjiuwen.swarm.plugin.cordis.core;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Bootstrap smoke tests for the root {@link Context}. Mirrors the first
 * assertions of {@code reflect.spec.ts} that run on the root context
 * (before any {@code root.plugin(...)} call).
 */
class ContextBootstrapTest {

    @Test
    void contextIsRecognizesContextSubclass() {
        class SubContext extends Context {
        }
        assertThat(Context.is(new SubContext())).isTrue();
    }

    @Test
    void contextInspectReturnsContextLtRootGt() {
        Context root = new Context();
        assertThat(root.toString()).isEqualTo("Context <root>");
    }

    @Test
    void getMissingServiceOnRootReturnsNull() {
        Context root = new Context();
        // TS reflect.ts line 79: if (!ctx.fiber.runtime) return ctx.reflect.get(prop, false)
        // — root.get("bar") returns null (does NOT throw on root).
        assertThat(root.get("bar")).isNull();
    }

    @Test
    void setWithoutProvideThrowsCannotSetWithoutProvide() {
        Context root = new Context();
        assertThatThrownBy(() -> root.set("bar", 0))
                .hasMessageContaining("cannot set property \"bar\" without provide");
    }

    @Test
    void provideTwiceThrowsServiceRegisteredAt() {
        Context root = new Context();
        root.provide("foo");
        assertThatThrownBy(() -> root.provide("foo"))
                .hasMessageContaining("service \"foo\" has been registered at <root>");
    }

    @Test
    void setAfterProvideSucceeds() {
        Context root = new Context();
        root.provide("foo");
        root.set("foo", 0);
        assertThat(root.get("foo")).isEqualTo(0);
    }

    @Test
    void registryStartsEmpty() {
        Context root = new Context();
        assertThat(root.registry().size()).isZero();
    }

    @Test
    void eventsSnapshotStartsWithOnlyInternalHooks() {
        Context root = new Context();
        // The EventsService constructor registers internal/listener and
        // internal/update hooks on the root fiber; no user hooks yet.
        assertThat(root.events().snapshot())
                .hasSize(2)
                .containsEntry("internal/listener", 1)
                .containsEntry("internal/update", 1);
    }
}
