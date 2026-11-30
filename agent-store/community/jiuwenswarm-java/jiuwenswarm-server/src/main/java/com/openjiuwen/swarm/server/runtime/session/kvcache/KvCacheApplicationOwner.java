/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session.kvcache;

import com.openjiuwen.core.kvcache.KVCacheRuntime;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Application-scoped ownership and publication of KVC lifecycle resources.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/session/kv_cache/kv_cache_application_owner.py}.
 * A process may create more than one session runtime/registry over time, but
 * they all observe the same KVC participant. Registries only borrow that
 * participant through a lease; releasing a lease must never close the shared
 * KVC runtime.</p>
 *
 * @since 0.2.5
 */
public class KvCacheApplicationOwner {
    private static final System.Logger LOG = System.getLogger(KvCacheApplicationOwner.class.getName());

    /** Publication state of the process-scoped KVC participant. */
    public enum State {
        /** Feature off (config off / init failed); nothing published. */
        DISABLED,
        /** Normal operation; activity and delete participants published. */
        ENABLED,
        /** Switched off at runtime: activity suppressed, delete cleanup kept. */
        TERMINAL_ONLY,
        /** AgentServer stopping: no remote KVC management at all. */
        SUSPENDED,
        /** Final teardown in progress. */
        CLOSING,
        /** Final teardown done. */
        CLOSED
    }

    /** Idempotent attachment handle owned by one session runtime registry. */
    public final class RuntimeLease {
        private final KvCacheParticipantRegistry registry;
        private boolean released;

        private RuntimeLease(KvCacheParticipantRegistry registry) {
            this.registry = registry;
        }

        /**
         * Detach this registry from the owner (idempotent).
         */
        public synchronized void release() {
            if (released) {
                return;
            }
            released = true;
            registrations.remove(registry);
            registry.replaceParticipants(List.of(), List.of());
        }
    }

    private final Object stateLock = new Object();
    private final Set<KvCacheParticipantRegistry> registrations = new CopyOnWriteArraySet<>();
    private final AtomicReference<State> state = new AtomicReference<>(State.DISABLED);
    private volatile KvCacheSessionLifecycleParticipant participant;

    /**
     * Current publication state.
     *
     * @return state
     */
    public State state() {
        return state.get();
    }

    /**
     * Whether the owner finished final teardown.
     *
     * @return true when closed
     */
    public boolean isClosed() {
        return state.get() == State.CLOSED;
    }

    /**
     * Lazily create KVC resources when the owning service starts.
     *
     * <p>Mirrors Python's {@code activate_from_config}.</p>
     */
    public void activateFromConfig() {
        setEnabled(affinityEnabled());
    }

    /**
     * Read the application affinity switch (overridable in tests).
     *
     * @return true when affinity is enabled
     */
    protected boolean affinityEnabled() {
        try {
            return KvCacheModelProvider.isKvCacheAffinityEnabled();
        } catch (RuntimeException exception) {
            return false;
        }
    }

    /**
     * Attach one registry without activating KVC or creating a model.
     *
     * <p>Mirrors Python's {@code attach_runtime}.</p>
     *
     * @param registry session participant registry
     * @return the attachment lease
     * @throws IllegalStateException when the owner is closing/closed
     */
    public RuntimeLease attachRuntime(KvCacheParticipantRegistry registry) {
        State current = state.get();
        if (current == State.CLOSING || current == State.CLOSED) {
            throw new IllegalStateException("KVC application owner is closing");
        }
        registrations.add(registry);
        publish(registry);
        return new RuntimeLease(registry);
    }

    private void publish(KvCacheParticipantRegistry registry) {
        // Replacing the complete snapshots makes state transitions atomic from
        // the Runtime's point of view and prevents duplicate registrations.
        KvCacheSessionLifecycleParticipant current = participant;
        State current0 = state.get();
        if (current0 == State.ENABLED && current != null) {
            registry.replaceParticipants(List.of(current), List.of(current));
        } else if (current0 == State.TERMINAL_ONLY && current != null) {
            registry.replaceParticipants(List.of(), List.of(current));
        } else {
            registry.replaceParticipants(List.of(), List.of());
        }
    }    /**
     * Apply a live config transition while retaining terminal cleanup
     * (mirrors {@code set_enabled}).
     *
     * @param enabled new switch value
     * @throws IllegalStateException when the owner is closing/closed
     */
    public void setEnabled(boolean enabled) {
        synchronized (stateLock) {
            State current = state.get();
            if (current == State.CLOSING || current == State.CLOSED) {
                throw new IllegalStateException("KVC application owner is closing");
            }
            if (enabled) {
                if (current == State.ENABLED) {
                    return;
                }
                if (current == State.DISABLED) {
                    if (!enableSynchronously()) {
                        return;
                    }
                } else {
                    state.set(State.ENABLED);
                }
            } else {
                if (current == State.DISABLED || current == State.TERMINAL_ONLY) {
                    return;
                }
                state.set(State.TERMINAL_ONLY);
            }
            for (KvCacheParticipantRegistry registry : registrations) {
                publish(registry);
            }
        }
    }

    private boolean enableSynchronously() {
        KVCacheRuntime runtime = acquireRuntime();
        KvCacheSessionLifecycleParticipant created = createParticipant(runtime);
        if (created == null) {
            return false;
        }
        participant = created;
        state.set(State.ENABLED);
        return true;
    }

    /**
     * Acquire the shared runtime (overridable in tests).
     *
     * @return runtime, or {@code null} when unavailable
     */
    protected KVCacheRuntime acquireRuntime() {
        return KvCacheApplicationRuntime.getKvCacheRuntime();
    }

    /**
     * Create the published participant (overridable in tests). Returning
     * {@code null} keeps the owner DISABLED, mirroring a failed runtime
     * acquisition in production.
     *
     * @param runtime shared KVC runtime, may be {@code null}
     * @return the participant, or {@code null} to stay disabled
     */
    protected KvCacheSessionLifecycleParticipant createParticipant(KVCacheRuntime runtime) {
        if (runtime == null) {
            return null;
        }
        return new KvCacheSessionLifecycleParticipant(runtime, KvCacheTaskGuards.get());
    }

    /**
     * Detach KVC from a stopped AgentServer without remote management I/O.
     *
     * <p>Mirrors Python's {@code suspend}: this intentionally does NOT call
     * {@code KVCacheRuntime.close()}, whose contract includes remote root
     * eviction. Shutdown must stay fast and quiet.</p>
     */
    public void suspend() {
        synchronized (stateLock) {
            State current = state.get();
            if (current == State.DISABLED || current == State.SUSPENDED || current == State.CLOSED) {
                return;
            }
            if (current == State.CLOSING) {
                throw new IllegalStateException("KVC application owner is closing");
            }
            state.set(State.SUSPENDED);
            for (KvCacheParticipantRegistry registry : registrations) {
                publish(registry);
            }
            KvCacheSessionLifecycleParticipant current0 = participant;
            if (current0 != null) {
                // Cancels only JiuwenSwarm-owned scheduling tasks.
                current0.close();
            }
        }
    }

    /**
     * Perform final application teardown, including runtime root cleanup
     * (mirrors {@code close}).
     *
     * @return completion of the teardown
     */
    public CompletableFuture<Void> close() {
        synchronized (stateLock) {
            if (state.get() == State.CLOSED) {
                return CompletableFuture.completedFuture(null);
            }
            state.set(State.CLOSING);
            for (KvCacheParticipantRegistry registry : registrations) {
                registry.replaceParticipants(List.of(), List.of());
            }
            registrations.clear();
        }
        try {
            KvCacheSessionLifecycleParticipant current = participant;
            if (current != null) {
                current.close();
            }
        } finally {
            KvCacheApplicationRuntime.closeKvCacheRuntime().join();
            participant = null;
            state.set(State.CLOSED);
        }
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Registry protocol for publication (mirrors Python's
     * {@code RuntimeParticipantRegistry.replace_session_participants}).
     */
    public interface KvCacheParticipantRegistry {
        /**
         * Atomically replace the published participant snapshots.
         *
         * @param activity participants invoked for activity events
         * @param delete participants invoked for delete events
         */
        void replaceParticipants(List<KvCacheSessionLifecycleParticipant> activity,
                List<KvCacheSessionLifecycleParticipant> delete);
    }

    /**
     * Supplier seam used by tests to observe state transitions.
     *
     * @return state supplier
     */
    Supplier<State> stateSupplier() {
        return state::get;
    }
}
