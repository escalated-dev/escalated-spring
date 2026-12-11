package dev.escalated.services.ai;

/**
 * A provider call failed. The message is safe to show an agent or admin: the provider's own error
 * text (trimmed), or a plain description of a timeout or an unreadable answer. It never contains the
 * API key.
 */
public class AiProviderException extends RuntimeException {

    private final Integer status;

    public AiProviderException(String message) {
        this(message, null);
    }

    public AiProviderException(String message, Integer status) {
        super(message);
        this.status = status;
    }

    /** The provider's HTTP status, when it answered. */
    public Integer status() {
        return status;
    }
}
