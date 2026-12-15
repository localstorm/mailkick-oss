package co.kuznetsov.mailkick.agent;

/**
 * The outcome of an A2A delegation call.
 *
 * @param state the terminal task state (e.g. {@code "completed"} or {@code "failed"})
 * @param reply the agent's text reply, or an empty string when there is none
 */
public record A2aResult(String state, String reply) {
}
