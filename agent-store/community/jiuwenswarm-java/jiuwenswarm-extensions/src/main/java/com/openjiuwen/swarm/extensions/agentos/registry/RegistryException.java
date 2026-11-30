package com.openjiuwen.swarm.extensions.agentos.registry;

import java.util.Map;

/** Base failure from the AgentOS registry. */
public class RegistryException extends RuntimeException {
    private final int statusCode;
    private final Map<String, Object> payload;
    public RegistryException(String message) { this(message, 0, null, null); }
    public RegistryException(String message, Throwable cause) { this(message, 0, null, cause); }
    public RegistryException(String message, int statusCode, Map<String, Object> payload) {
        this(message, statusCode, payload, null);
    }
    private RegistryException(String message, int statusCode, Map<String, Object> payload, Throwable cause) {
        super(message, cause);
        this.statusCode = statusCode;
        this.payload = payload;
    }
    public int getStatusCode() { return statusCode; }
    public Map<String, Object> getPayload() { return payload; }
}
