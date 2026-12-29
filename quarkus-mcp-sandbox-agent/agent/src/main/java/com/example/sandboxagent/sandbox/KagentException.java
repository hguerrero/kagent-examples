package com.example.sandboxagent.sandbox;

/** A call to kagent's MCP server failed. The message comes from kagent, so it is fit to show the model. */
public class KagentException extends RuntimeException {

    public KagentException(String message) {
        super(message);
    }

    public KagentException(String message, Throwable cause) {
        super(message, cause);
    }
}
