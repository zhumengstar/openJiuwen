package com.openjiuwen.swarm.extensions.agentos.runtime;

/** Agent was deleted while creation was in flight. */
public class AgentDeletedException extends RuntimeException {
    public AgentDeletedException(String message) { super(message); }
}
