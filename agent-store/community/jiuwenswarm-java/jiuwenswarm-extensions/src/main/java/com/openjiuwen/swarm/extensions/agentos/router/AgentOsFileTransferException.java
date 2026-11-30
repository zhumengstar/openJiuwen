package com.openjiuwen.swarm.extensions.agentos.router;

/** Validation or transport failure during AgentOS container file transfer. */
public class AgentOsFileTransferException extends RuntimeException {
    private final String code;
    public AgentOsFileTransferException(String message, String code) {
        super(message);
        this.code = code;
    }
    public String getCode() { return code; }
}
