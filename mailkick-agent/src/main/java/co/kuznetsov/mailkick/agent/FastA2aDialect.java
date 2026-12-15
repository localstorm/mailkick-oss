package co.kuznetsov.mailkick.agent;

import co.kuznetsov.mailkick.model.JsonUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.UUID;

/**
 * A2A v0.3 JSON-RPC wire format as implemented by FastA2A-based servers such as Agent Zero.
 *
 * <p>Uses a {@code kind} discriminator on messages and parts, {@code message/send} and
 * {@code tasks/get} method names, and camelCase field names ({@code messageId}, {@code contextId}).
 */
public final class FastA2aDialect implements A2aDialect {

    private static final String METHOD_SEND = "message/send";
    private static final String METHOD_GET = "tasks/get";

    @Override
    public String buildSendRequest(String input) {
        ObjectNode root = JsonUtil.OBJECT_MAPPER.createObjectNode();
        root.put("jsonrpc", "2.0");
        root.put("id", UUID.randomUUID().toString());
        root.put("method", METHOD_SEND);
        ObjectNode params = root.putObject("params");
        ObjectNode message = params.putObject("message");
        message.put("role", "user");
        ArrayNode parts = message.putArray("parts");
        ObjectNode textPart = parts.addObject();
        textPart.put("kind", "text");
        textPart.put("text", input);
        message.put("kind", "message");
        message.put("messageId", UUID.randomUUID().toString());
        ObjectNode configuration = params.putObject("configuration");
        ArrayNode modes = configuration.putArray("acceptedOutputModes");
        modes.add("text/plain");
        modes.add("application/json");
        configuration.put("blocking", true);
        return root.toString();
    }

    @Override
    public String extractTaskId(String sendResponse) throws IOException {
        JsonNode root = JsonUtil.OBJECT_MAPPER.readTree(sendResponse);
        JsonNode error = root.get("error");
        if (error != null && !error.isNull()) {
            throw new IOException(
                "A2A message/send failed: "
                    + error.path("message").asText(error.toString())
            );
        }
        JsonNode result = root.get("result");
        if (result == null || result.isNull()) {
            throw new IOException(
                "A2A message/send response missing result: " + sendResponse
            );
        }
        String taskId = result.path("id").asText("");
        if (taskId.isBlank()) {
            throw new IOException(
                "A2A message/send response missing task id: " + sendResponse
            );
        }
        return taskId;
    }

    @Override
    public String buildGetRequest(String taskId) {
        ObjectNode root = JsonUtil.OBJECT_MAPPER.createObjectNode();
        root.put("jsonrpc", "2.0");
        root.put("id", UUID.randomUUID().toString());
        root.put("method", METHOD_GET);
        ObjectNode params = root.putObject("params");
        params.put("id", taskId);
        return root.toString();
    }

    @Override
    public A2aResult parseGetResponse(String getResponse) throws IOException {
        JsonNode root = JsonUtil.OBJECT_MAPPER.readTree(getResponse);
        JsonNode error = root.get("error");
        if (error != null && !error.isNull()) {
            return new A2aResult(
                "failed",
                error.path("message").asText(error.toString())
            );
        }
        JsonNode result = root.get("result");
        if (result == null || result.isNull()) {
            return new A2aResult("failed", "missing result");
        }
        String state = result.path("status").path("state").asText("unknown");
        return new A2aResult(state, extractReply(result));
    }

    private static String extractReply(JsonNode result) {
        String fromHistory = extractAgentText(result.get("history"));
        if (!fromHistory.isEmpty()) {
            return fromHistory;
        }
        JsonNode status = result.get("status");
        if (status != null) {
            return extractTextParts(status.path("message").path("parts"));
        }
        return "";
    }

    private static String extractAgentText(JsonNode history) {
        if (history == null || !history.isArray()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (JsonNode message : history) {
            if ("agent".equals(message.path("role").asText())) {
                String text = extractTextParts(message.path("parts"));
                if (!text.isEmpty()) {
                    if (sb.length() > 0) {
                        sb.append('\n');
                    }
                    sb.append(text);
                }
            }
        }
        return sb.toString();
    }

    private static String extractTextParts(JsonNode parts) {
        if (parts == null || !parts.isArray()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (JsonNode part : parts) {
            if ("text".equals(part.path("kind").asText())) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(part.path("text").asText(""));
            }
        }
        return sb.toString();
    }
}
