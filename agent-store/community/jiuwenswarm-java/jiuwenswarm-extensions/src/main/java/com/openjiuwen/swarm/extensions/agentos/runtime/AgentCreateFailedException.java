package com.openjiuwen.swarm.extensions.agentos.runtime;

/** A prior single-flight agent creation failed and is not automatically retried. */
public class AgentCreateFailedException extends RuntimeException {
    public AgentCreateFailedException(String message) { super(message); }
}
