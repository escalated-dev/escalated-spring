package dev.escalated.mcp;

/** A tool call that failed in a way the model can read and act on: answered as an {@code isError} result. */
public class ToolException extends RuntimeException {

    public ToolException(String message) {
        super(message);
    }
}
