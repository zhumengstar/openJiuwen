package com.openjiuwen.swarm.extensions.agentos.runtime;

/** Timed out waiting for another request to create an agent. */
public class AgentCreatingTimeoutException extends RuntimeException {
    public AgentCreatingTimeoutException(String message, Throwable cause) { super(message, cause); }
}
