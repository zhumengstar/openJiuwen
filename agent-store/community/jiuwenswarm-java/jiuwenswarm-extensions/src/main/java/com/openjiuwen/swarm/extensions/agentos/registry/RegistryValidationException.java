package com.openjiuwen.swarm.extensions.agentos.registry;

import java.util.Map;

/** Invalid registry request. */
public final class RegistryValidationException extends RegistryException {
    public RegistryValidationException(String message, Map<String, Object> payload) {
        super(message, 400, payload);
    }
}
