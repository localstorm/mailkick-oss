package co.kuznetsov.mailkick.agent;

import co.kuznetsov.mailkick.model.A2aAgent;
import co.kuznetsov.mailkick.model.A2aTransport;
import co.kuznetsov.mailkick.model.A2aVersion;
import java.io.IOException;
import java.util.Set;
import java.util.function.Consumer;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * HTTP client that delegates a text input to a remote A2A agent and waits for the result.
 *
 * <p>Sends a {@code message/send} JSON-RPC request, then polls {@code tasks/get} until the
 * task reaches a terminal state. HTTP errors are retried indefinitely to survive a temporarily
 * unreachable agent, and the poll loop times out after {@value #POLL_TIMEOUT_MS}ms if the task
 * never reaches a terminal state. Each failed HTTP attempt and each subsequent recovery is
 * surfaced through the health callbacks so an unreachable agent is reflected in the health
 * status. The wire format is selected from the agent's configured transport and version via an
 * {@link A2aDialect}.
 */
public final class A2aClient {

    private static final MediaType JSON = MediaType.get(
        "application/json; charset=utf-8"
    );

    private static final long POLL_INTERVAL_MS = 2000L;
    private static final long POLL_TIMEOUT_MS = 300000L;
    private static final long RETRY_BACKOFF_MS = 5000L;

    private static final Set<String> TERMINAL_STATES = Set.of(
        "completed", "failed", "canceled", "rejected",
        "input-required", "auth-required", "unknown"
    );

    private static final Logger LOG = LoggerFactory.getLogger(A2aClient.class);

    private static final OkHttpClient SHARED_HTTP_CLIENT = OkHttpClients.create();

    private final Consumer<String> onFailure;
    private final Runnable onSuccess;

    /**
     * Constructs an {@code A2aClient}.
     *
     * @param onFailure called with an error message on each failed HTTP attempt; may be {@code null}
     * @param onSuccess called once an HTTP call succeeds after a prior failure; may be {@code null}
     */
    public A2aClient(Consumer<String> onFailure, Runnable onSuccess) {
        this.onFailure = onFailure;
        this.onSuccess = onSuccess;
    }

    /**
     * Delegates the given text input to the configured agent and returns the terminal outcome.
     *
     * @param agent the agent configuration (endpoint, transport, version, token)
     * @param input the text to send to the agent
     * @return the terminal task state and the agent's reply
     * @throws IOException if the task does not finish in time or the thread is interrupted
     */
    public A2aResult delegate(A2aAgent agent, String input) throws IOException {
        A2aDialect dialect = dialectFor(agent);

        String sendResponse = post(agent, dialect.buildSendRequest(input));
        String taskId = dialect.extractTaskId(sendResponse);

        long deadline = System.currentTimeMillis() + POLL_TIMEOUT_MS;
        while (true) {
            String getResponse = post(agent, dialect.buildGetRequest(taskId));
            A2aResult result = dialect.parseGetResponse(getResponse);
            if (TERMINAL_STATES.contains(result.state())) {
                LOG.info(
                    "A2A delegation finished: agent={} state={} replyLength={}",
                    agent.getName(),
                    result.state(),
                    result.reply().length()
                );
                return result;
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new IOException(
                    "A2A delegation timed out after " + POLL_TIMEOUT_MS
                        + "ms (state=" + result.state() + ")"
                );
            }
            sleep(POLL_INTERVAL_MS);
        }
    }

    private static A2aDialect dialectFor(A2aAgent agent) {
        if (
            agent.getTransport() == A2aTransport.JSON_RPC
                && agent.getVersion() == A2aVersion.V0_3
        ) {
            return new FastA2aDialect();
        }
        throw new UnsupportedOperationException(
            "Unsupported A2A transport/version: "
                + agent.getTransport() + "/" + agent.getVersion()
        );
    }

    private String post(A2aAgent agent, String body) throws IOException {
        boolean everFailed = false;
        while (true) {
            try {
                String result = postOnce(agent, body);
                if (everFailed && onSuccess != null) {
                    onSuccess.run();
                }
                return result;
            } catch (IOException e) {
                everFailed = true;
                LOG.warn(
                    "A2A POST failed, retrying in {}ms: {}",
                    RETRY_BACKOFF_MS,
                    e.getMessage()
                );
                if (onFailure != null) {
                    onFailure.accept("A2A HTTP request failed: " + e.getMessage());
                }
                sleep(RETRY_BACKOFF_MS);
            }
        }
    }

    private static String postOnce(A2aAgent agent, String body) throws IOException {
        Request.Builder builder = new Request.Builder()
            .url(agent.getUrl())
            .post(RequestBody.create(JSON, body));
        String token = agent.getToken();
        if (token != null && !token.isBlank()) {
            builder.header("Authorization", "Bearer " + token);
            builder.header("X-API-Key", token);
        }
        Request request = builder.build();
        try (Response response = SHARED_HTTP_CLIENT.newCall(request).execute()) {
            ResponseBody responseBody = response.body();
            String text = responseBody != null ? responseBody.string() : "";
            if (!response.isSuccessful()) {
                throw new IOException(
                    "A2A POST failed: HTTP " + response.code() + " body=" + text
                );
            }
            return text;
        }
    }

    private static void sleep(long millis) throws IOException {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for A2A task", e);
        }
    }
}
