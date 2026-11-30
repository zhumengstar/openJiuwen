package com.openjiuwen.swarm.plugin.cordis.core;

/**
 * TS {@code class CordisError extends Error}. Thrown when an effect is
 * created on an inactive (disposed) fiber.
 */
public class CordisError extends RuntimeException {

    private final Code code;

    public CordisError(Code code) {
        super(code.message);
        this.code = code;
    }

    public CordisError(Code code, String message) {
        super(message);
        this.code = code;
    }

    public Code code() {
        return code;
    }

    public enum Code {
        INACTIVE_EFFECT("cannot create effect on inactive context");

        private final String message;

        Code(String message) {
            this.message = message;
        }

        public String message() {
            return message;
        }
    }
}
