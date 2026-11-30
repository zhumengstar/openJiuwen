package com.openjiuwen.swarm.plugin.cordis.core;

/**
 * TS services marked with {@code [symbols.invoke]} are "callable" — the
 * service object is itself a function. Java cannot make an arbitrary object
 * callable (SKILL §3.3, divergence #3), so callable services implement this
 * interface with a designated {@link #invoke(Object...)} method. The shadow
 * caller traceability (SKILL §3.7 behavior 3) is preserved by running
 * {@code invoke} inside {@link Invocation#run}.
 */
public interface FunctionalService {
    Object invoke(Object... args);
}
