package co.kuznetsov.mailkick.jmap;

/**
 * Indicates an operation failure that must not be retried.
 *
 * <p>Transient JMAP, network, or DynamoDB errors are retried indefinitely by
 * {@link JmapRetry}, but a {@code NonRetryableException} signals a permanent, deterministic
 * failure (for example malformed tool input produced by the LLM). {@link JmapRetry} rethrows
 * it immediately so the caller can run its error-fallback path instead of looping forever.
 */
public class NonRetryableException extends RuntimeException {

    /**
     * Constructs a {@code NonRetryableException} with the given detail message.
     *
     * @param message the detail message
     */
    public NonRetryableException(String message) {
        super(message);
    }
}
