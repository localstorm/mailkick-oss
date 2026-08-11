package co.kuznetsov.mailkick.jmap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.Iterator;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Performs {@code Email/set} JMAP operations: move, flag, mark as read, and destroy.
 *
 * <p>Convenience methods are provided for common multi-step operations such as
 * moving an email and simultaneously changing its read or flagged state.
 */
public class EmailMover {

    private static final Logger LOG = LoggerFactory.getLogger(EmailMover.class);

    private final JmapClient client;
    private final JmapSession session;

    /**
     * Constructs an {@code EmailMover} with the given JMAP client and session.
     *
     * @param client  the JMAP client used to execute requests
     * @param session the active JMAP session providing the API URL and account ID
     */
    public EmailMover(JmapClient client, JmapSession session) {
        this.client = client;
        this.session = session;
    }

    /**
     * Executes an {@code Email/set} method call and verifies every targeted email ID actually
     * succeeded.
     *
     * <p>{@link JmapClient#execute} only detects request-level JMAP errors; a per-item failure
     * (e.g. a rejected keyword patch due to a stale state precondition) is reported inside the
     * {@code Email/set} response's {@code notUpdated} map and would otherwise pass silently,
     * leaving the caller believing the change applied when it did not.
     *
     * @throws IOException if the HTTP/JMAP call fails, or any targeted email ID appears in
     *                      {@code notUpdated}
     */
    private void executeEmailSet(ArrayNode methodCalls) throws IOException {
        ArrayNode responses = client.execute(session.getApiUrl(), methodCalls);
        for (JsonNode entry : responses) {
            if (!"Email/set".equals(entry.path(0).asText())) {
                continue;
            }
            JsonNode notUpdated = entry.path(1).path("notUpdated");
            if (notUpdated.isObject() && notUpdated.size() > 0) {
                Iterator<Map.Entry<String, JsonNode>> fields = notUpdated.fields();
                StringBuilder details = new StringBuilder();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> field = fields.next();
                    JsonNode reason = field.getValue();
                    details.append(field.getKey())
                        .append('=')
                        .append(reason.path("type").asText())
                        .append(':')
                        .append(reason.path("description").asText());
                    JsonNode properties = reason.path("properties");
                    if (properties.isArray() && properties.size() > 0) {
                        details.append(" properties=").append(properties);
                    }
                    details.append(' ');
                }
                throw new IOException("Email/set rejected update(s): " + details.toString().trim());
            }
        }
    }

    /**
     * Moves an email to the specified mailbox by setting its {@code mailboxIds}.
     *
     * <p>The email will be placed exclusively in the target mailbox; any previous
     * mailbox memberships are replaced.
     *
     * @param emailId         the JMAP ID of the email to move
     * @param targetMailboxId the JMAP ID of the destination mailbox
     * @throws IOException if the JMAP request fails
     */
    public void moveToMailbox(String emailId, String targetMailboxId)
        throws IOException {
        ArrayNode methodCalls = client.newMethodCalls();
        ObjectNode args = client.newArgs();
        args.put("accountId", session.getPrimaryAccountId());
        ObjectNode update = args.putObject("update");
        ObjectNode emailUpdate = update.putObject(emailId);
        ObjectNode mailboxIds = emailUpdate.putObject("mailboxIds");
        mailboxIds.put(targetMailboxId, true);
        client.addMethodCall(methodCalls, "Email/set", args, "s0");
        executeEmailSet(methodCalls);
        LOG.debug("Moved email {} to mailbox {}", emailId, targetMailboxId);
    }

    /**
     * Sets the {@code $seen} keyword on an email, marking it as read or unread.
     *
     * @param emailId the JMAP ID of the email
     * @param read    {@code true} to mark as read, {@code false} to mark as unread
     * @throws IOException if the JMAP request fails
     */
    public void setRead(String emailId, boolean read) throws IOException {
        ArrayNode methodCalls = client.newMethodCalls();
        ObjectNode args = client.newArgs();
        args.put("accountId", session.getPrimaryAccountId());
        ObjectNode update = args.putObject("update");
        ObjectNode emailUpdate = update.putObject(emailId);
        if (read) {
            emailUpdate.put("keywords/$seen", true);
        } else {
            emailUpdate.putNull("keywords/$seen");
        }
        client.addMethodCall(methodCalls, "Email/set", args, "s0");
        executeEmailSet(methodCalls);
        LOG.debug("Set email {} read={}", emailId, read);
    }

    /**
     * Sets the {@code $flagged} keyword on an email.
     *
     * @param emailId the JMAP ID of the email
     * @param flagged {@code true} to flag the email, {@code false} to unflag it
     * @throws IOException if the JMAP request fails
     */
    public void setFlagged(String emailId, boolean flagged) throws IOException {
        ArrayNode methodCalls = client.newMethodCalls();
        ObjectNode args = client.newArgs();
        args.put("accountId", session.getPrimaryAccountId());
        ObjectNode update = args.putObject("update");
        ObjectNode emailUpdate = update.putObject(emailId);
        if (flagged) {
            emailUpdate.put("keywords/$flagged", true);
        } else {
            emailUpdate.putNull("keywords/$flagged");
        }
        client.addMethodCall(methodCalls, "Email/set", args, "s0");
        executeEmailSet(methodCalls);
        LOG.debug("Set email {} flagged={}", emailId, flagged);
    }

    /**
     * Moves all given emails to a target mailbox in a single batched {@code Email/set} call.
     * Read/unread state is not changed.
     *
     * @param emailIds        the JMAP IDs of the emails to move
     * @param targetMailboxId the destination JMAP mailbox ID
     * @throws IOException if the JMAP request fails
     */
    public void moveAllToMailbox(java.util.List<String> emailIds, String targetMailboxId)
        throws IOException {
        if (emailIds.isEmpty()) {
            return;
        }
        ArrayNode methodCalls = client.newMethodCalls();
        ObjectNode args = client.newArgs();
        args.put("accountId", session.getPrimaryAccountId());
        ObjectNode update = args.putObject("update");
        for (String emailId : emailIds) {
            ObjectNode emailUpdate = update.putObject(emailId);
            ObjectNode mailboxIds = emailUpdate.putObject("mailboxIds");
            mailboxIds.put(targetMailboxId, true);
        }
        client.addMethodCall(methodCalls, "Email/set", args, "s0");
        executeEmailSet(methodCalls);
        LOG.info("Moved {} email(s) to mailbox {}", emailIds.size(), targetMailboxId);
    }

    /**
     * Permanently deletes an email from the server.
     *
     * @param emailId       the JMAP ID of the email to destroy
     * @param subject       the subject of the email, used for logging
     * @param currentFolder the folder the email is being destroyed from, used for logging
     * @throws IOException if the JMAP request fails
     */
    public void destroy(String emailId, String subject, String currentFolder) throws IOException {
        LOG.info("Destroying email {} | subject={} | folder={}", emailId, subject, currentFolder);
        ArrayNode methodCalls = client.newMethodCalls();
        ObjectNode args = client.newArgs();
        args.put("accountId", session.getPrimaryAccountId());
        ArrayNode destroyIds = args.putArray("destroy");
        destroyIds.add(emailId);
        client.addMethodCall(methodCalls, "Email/set", args, "s0");
        ArrayNode responses = client.execute(session.getApiUrl(), methodCalls);
        for (JsonNode entry : responses) {
            if (!"Email/set".equals(entry.path(0).asText())) {
                continue;
            }
            JsonNode notDestroyed = entry.path(1).path("notDestroyed");
            if (notDestroyed.has(emailId)) {
                JsonNode reason = notDestroyed.path(emailId);
                throw new IOException(
                    "Email/set rejected destroy of " + emailId + ": "
                        + reason.path("type").asText() + ":" + reason.path("description").asText()
                );
            }
        }
        LOG.info("Destroyed email {}", emailId);
    }

    /**
     * Moves an email to the specified mailbox and marks it as read.
     *
     * <p>Equivalent to calling {@link #moveToMailbox} followed by {@link #setRead} with
     * {@code true}.
     *
     * @param emailId         the JMAP ID of the email
     * @param targetMailboxId the JMAP ID of the destination mailbox
     * @throws IOException if any JMAP request fails
     */
    public void moveToMailboxAndSetRead(String emailId, String targetMailboxId)
        throws IOException {
        moveToMailbox(emailId, targetMailboxId);
        setRead(emailId, true);
    }

    /**
     * Moves an email to the inbox and marks it as unread.
     *
     * <p>Equivalent to calling {@link #moveToMailbox} followed by {@link #setRead} with
     * {@code false}.
     *
     * @param emailId        the JMAP ID of the email
     * @param inboxMailboxId the JMAP ID of the inbox mailbox
     * @throws IOException if any JMAP request fails
     */
    public void moveToInboxUnread(String emailId, String inboxMailboxId)
        throws IOException {
        moveToMailbox(emailId, inboxMailboxId);
        setRead(emailId, false);
    }

    /**
     * Moves an email to the inbox, marks it as unread, and flags it.
     *
     * <p>This is the error-fallback path: when an email cannot be classified, it is surfaced
     * in the inbox as unread and flagged so the user can triage it manually.
     *
     * @param emailId        the JMAP ID of the email
     * @param inboxMailboxId the JMAP ID of the inbox mailbox
     * @throws IOException if any JMAP request fails
     */
    public void moveToInboxUnreadFlagged(String emailId, String inboxMailboxId)
        throws IOException {
        moveToMailbox(emailId, inboxMailboxId);
        setRead(emailId, false);
        setFlagged(emailId, true);
    }

    /**
     * Moves all given emails to a target mailbox and marks them as read in a single batched
     * {@code Email/set} call.
     *
     * @param emailIds        the JMAP IDs of the emails to move
     * @param targetMailboxId the destination JMAP mailbox ID
     * @throws IOException if the JMAP request fails
     */
    public void moveAllToMailboxAndSetRead(java.util.List<String> emailIds, String targetMailboxId)
        throws IOException {
        if (emailIds.isEmpty()) {
            return;
        }
        ArrayNode methodCalls = client.newMethodCalls();
        ObjectNode args = client.newArgs();
        args.put("accountId", session.getPrimaryAccountId());
        ObjectNode update = args.putObject("update");
        for (String emailId : emailIds) {
            ObjectNode emailUpdate = update.putObject(emailId);
            ObjectNode mailboxIds = emailUpdate.putObject("mailboxIds");
            mailboxIds.put(targetMailboxId, true);
            emailUpdate.put("keywords/$seen", true);
        }
        client.addMethodCall(methodCalls, "Email/set", args, "s0");
        executeEmailSet(methodCalls);
        LOG.info("Moved {} email(s) to mailbox {} and marked as read", emailIds.size(), targetMailboxId);
    }
}
