package co.kuznetsov.mailkick.agent;

import java.io.IOException;

/**
 * Encapsulates the wire-format details of a specific A2A protocol version so that
 * {@link A2aClient} can remain transport- and version-agnostic.
 *
 * <p>A new A2A server with a different request/response shape is supported by adding a new
 * implementation and selecting it for the agent's configured version.
 */
public interface A2aDialect {

    /**
     * Builds the JSON-RPC {@code message/send} request body for the given input text.
     *
     * @param input the text to send to the remote agent
     * @return the JSON request body
     */
    String buildSendRequest(String input);

    /**
     * Extracts the task id from a {@code message/send} response body.
     *
     * @param sendResponse the JSON response body
     * @return the task id
     * @throws IOException if the response is an error or is missing the task id
     */
    String extractTaskId(String sendResponse) throws IOException;

    /**
     * Builds the JSON-RPC {@code tasks/get} request body for the given task id.
     *
     * @param taskId the task id returned by {@link #extractTaskId(String)}
     * @return the JSON request body
     */
    String buildGetRequest(String taskId);

    /**
     * Parses a {@code tasks/get} response body into the task state and reply text.
     *
     * @param getResponse the JSON response body
     * @return the task state and reply text
     * @throws IOException if the response body cannot be parsed
     */
    A2aResult parseGetResponse(String getResponse) throws IOException;
}
