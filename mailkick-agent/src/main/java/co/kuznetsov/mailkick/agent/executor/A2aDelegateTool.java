package co.kuznetsov.mailkick.agent.executor;

import co.kuznetsov.mailkick.agent.A2aClient;
import co.kuznetsov.mailkick.agent.A2aResult;
import co.kuznetsov.mailkick.agent.ActivityLogger;
import co.kuznetsov.mailkick.agent.ToolExecutor;
import co.kuznetsov.mailkick.jmap.NonRetryableException;
import co.kuznetsov.mailkick.model.A2aAgent;
import co.kuznetsov.mailkick.model.Email;
import co.kuznetsov.mailkick.model.JsonUtil;
import co.kuznetsov.mailkick.model.MailKickConfig;
import co.kuznetsov.mailkick.model.ddb.LogDdbRepository;
import com.anthropic.core.JsonValue;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.Tool.InputSchema;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tool executor that delegates a text input to a named A2A agent.
 *
 * <p>Every invocation is logged to the activity log with the agent name, the input text, and the
 * outcome — the remote task state and reply on completion, or a failure reason. Any failure — a
 * missing or unknown agent, a transport error, a timeout, or a remote task state other than
 * {@code completed} — is signalled as a {@link NonRetryableException}. That aborts the
 * pipeline's retry loop and routes the email to the standard error fallback (Inbox, unread and
 * flagged), matching how other processing failures are handled.
 */
public final class A2aDelegateTool implements ToolExecutor {

    private static final Logger LOG = LoggerFactory.getLogger(
        A2aDelegateTool.class
    );

    private static final String TOOL_NAME = "a2a-delegate";
    private static final String COMPLETED = "completed";

    private final A2aClient a2aClient;
    private final Supplier<MailKickConfig> configSupplier;
    private final LogDdbRepository logRepository;

    /**
     * Constructs an {@code A2aDelegateTool}.
     *
     * @param a2aClient      the client used to contact remote agents
     * @param configSupplier provides the live config (agent registry + timezone)
     * @param logRepository  the repository used to record each delegation's inputs and outcome
     */
    public A2aDelegateTool(
        A2aClient a2aClient,
        Supplier<MailKickConfig> configSupplier,
        LogDdbRepository logRepository
    ) {
        this.a2aClient = a2aClient;
        this.configSupplier = configSupplier;
        this.logRepository = logRepository;
    }

    @Override
    public String getName() {
        return TOOL_NAME;
    }

    @Override
    public Tool getToolDeclaration() {
        InputSchema schema = InputSchema.builder()
            .type(JsonValue.from("object"))
            .properties(JsonValue.from(Map.of(
                "agent", Map.of(
                    "type", "string",
                    "description", "The configured A2A agent name to delegate to"
                ),
                "input", Map.of(
                    "type", "string",
                    "description", "The text to send to the agent"
                )
            )))
            .addRequired("agent")
            .addRequired("input")
            .build();

        return Tool.builder()
            .name(TOOL_NAME)
            .description("Delegate a text input to a named A2A agent and log its reply")
            .inputSchema(schema)
            .build();
    }

    @Override
    public void execute(JsonValue input, Email email) throws IOException {
        MailKickConfig config = configSupplier.get();
        JsonNode node = parseInput(input);
        String agentName = node.path("agent").asText("");
        String message = node.path("input").asText("");

        ActivityLogger logger = new ActivityLogger(logRepository, config.getTimezone());

        if (agentName.isBlank()) {
            LOG.warn("a2a-delegate: missing agent name (input={})", message);
            logger.logAction(email, TOOL_NAME,
                "agent=<missing> input=" + message
                    + " state=error reason=missing-agent-name");
            throw new NonRetryableException("a2a-delegate: missing agent name");
        }

        A2aAgent agent = config.getA2a() == null
            ? null
            : config.getA2a().getAgent(agentName);
        if (agent == null) {
            LOG.warn("a2a-delegate: unknown agent '{}' (input={})", agentName, message);
            logger.logAction(email, TOOL_NAME,
                "agent=" + agentName + " input=" + message
                    + " state=error reason=unknown-agent");
            throw new NonRetryableException(
                "a2a-delegate: unknown agent '" + agentName + "'"
            );
        }

        A2aResult result;
        try {
            result = a2aClient.delegate(agent, message);
        } catch (IOException e) {
            LOG.warn(
                "a2a-delegate: failed for agent '{}': {} (input={})",
                agentName,
                e.getMessage(),
                message
            );
            logger.logAction(email, TOOL_NAME,
                "agent=" + agentName + " input=" + message
                    + " state=error reason=" + e.getMessage());
            throw new NonRetryableException(
                "a2a-delegate failed for agent '" + agentName + "': " + e.getMessage()
            );
        }

        logger.logAction(email, TOOL_NAME,
            "agent=" + agentName + " input=" + message
                + " state=" + result.state() + " reply=" + result.reply());

        if (COMPLETED.equals(result.state())) {
            LOG.info(
                "a2a-delegate: agent={} state=completed reply={} (input={})",
                agentName,
                result.reply(),
                message
            );
        } else {
            LOG.warn(
                "a2a-delegate: agent={} state={} reply={} (input={})",
                agentName,
                result.state(),
                result.reply(),
                message
            );
        }

        if (!COMPLETED.equals(result.state())) {
            throw new NonRetryableException(
                "a2a-delegate agent '" + agentName + "' returned state="
                    + result.state() + " reply=" + result.reply()
            );
        }
    }

    private static JsonNode parseInput(JsonValue input) throws IOException {
        try {
            String json = JsonUtil.OBJECT_MAPPER.writeValueAsString(input);
            return JsonUtil.OBJECT_MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IOException("Failed to parse tool input: " + e.getMessage(), e);
        }
    }
}
