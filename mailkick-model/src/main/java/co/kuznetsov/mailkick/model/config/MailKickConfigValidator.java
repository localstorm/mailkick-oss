package co.kuznetsov.mailkick.model.config;

import co.kuznetsov.mailkick.model.A2aAgent;
import co.kuznetsov.mailkick.model.MailKickConfig;
import co.kuznetsov.mailkick.model.SenderTrustConfig;

import java.net.URI;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.zone.ZoneRulesException;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validates a {@link MailKickConfig} instance, throwing {@link IllegalArgumentException}
 * with a descriptive message on the first constraint violation encountered.
 */
public final class MailKickConfigValidator {

    private static final Pattern BRAND_NAME = Pattern.compile(
        "^[a-z0-9][a-z0-9-]*$"
    );
    private static final Pattern DOMAIN_LABEL = Pattern.compile(
        "^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$"
    );
    private static final int MAX_DOMAIN_LABEL_LENGTH = 63;
    private static final int MAX_DOMAIN_LENGTH = 253;

    private MailKickConfigValidator() {
    }

    /**
     * Validates the given {@link MailKickConfig}, checking all required fields and
     * cross-field constraints. Throws {@link IllegalArgumentException} on the first
     * violation found.
     *
     * @param config         the config to validate; must not be null
     * @param knownToolNames the set of tool names registered in the tool registry;
     *                       any name in extraTools or disallowTools not in this set fails validation
     * @throws IllegalArgumentException if any validation constraint is violated
     */
    public static void validate(MailKickConfig config, Set<String> knownToolNames) {
        validate(config);
        for (String promptName : config.getPrompts().keySet()) {
            for (String tool : config.getExtraToolsForPrompt(promptName)) {
                if (!knownToolNames.contains(tool)) {
                    throw new IllegalArgumentException(
                        "Unknown tool '" + tool + "' in extraTools for prompt '" + promptName + "'");
                }
            }
            for (String tool : config.getDisallowedToolsForPrompt(promptName)) {
                if (!knownToolNames.contains(tool)) {
                    throw new IllegalArgumentException(
                        "Unknown tool '" + tool + "' in disallowTools for prompt '" + promptName + "'");
                }
            }
        }
    }

    /**
     * Validates the given {@link MailKickConfig}, checking all required fields and
     * cross-field constraints. Throws {@link IllegalArgumentException} on the first
     * violation found.
     *
     * @param config the config to validate; must not be null
     * @throws IllegalArgumentException if any validation constraint is violated
     */
    public static void validate(MailKickConfig config) {
        if (config == null) {
            throw new IllegalArgumentException("config must not be null");
        }

        if (isBlank(config.getModel())) {
            throw new IllegalArgumentException("model must not be blank");
        }

        if (isBlank(config.getTimezone())) {
            throw new IllegalArgumentException("timezone must not be blank");
        }

        try {
            ZoneId.of(config.getTimezone());
        } catch (ZoneRulesException e) {
            throw new IllegalArgumentException("Invalid timezone: " + config.getTimezone());
        }

        if (config.getMaxEmailSizeTokens() <= 0) {
            throw new IllegalArgumentException("maxEmailSizeTokens must be positive");
        }

        if (config.getPrompts() == null || config.getPrompts().isEmpty()) {
            throw new IllegalArgumentException("prompts map must not be empty");
        }

        if (isBlank(config.getDefaultPromptName())) {
            throw new IllegalArgumentException("defaultPromptName must not be blank");
        }

        String defaultName = config.getDefaultPromptName();
        if (!config.getPrompts().containsKey(defaultName)) {
            throw new IllegalArgumentException(
                    "defaultPromptName '" + defaultName + "' not found in prompts map");
        }

        if (!isBlank(config.getDigestTime())) {
            String digestTime = config.getDigestTime();
            if (!digestTime.matches("^\\d{2}:\\d{2}$")) {
                throw new IllegalArgumentException(
                        "digestTime must be in HH:mm format, got: " + digestTime);
            }
            try {
                LocalTime.parse(digestTime);
            } catch (DateTimeParseException e) {
                throw new IllegalArgumentException(
                        "digestTime must be in HH:mm format, got: " + digestTime);
            }

            if (isBlank(config.getDigestPromptName())) {
                throw new IllegalArgumentException(
                        "digestPromptName must be set when digestTime is configured");
            }

            if (isBlank(config.getDigestSenderAddress())) {
                throw new IllegalArgumentException(
                        "digestSenderAddress must be set when digestTime is configured");
            }
        }

        if (!isBlank(config.getDigestPromptName())) {
            String digestName = config.getDigestPromptName();
            if (!config.getPrompts().containsKey(digestName)) {
                throw new IllegalArgumentException(
                        "digestPromptName '" + digestName + "' not found in prompts map");
            }
        }

        if (config.getA2a() != null && !config.getA2a().getAgents().isEmpty()) {
            for (Map.Entry<String, A2aAgent> entry
                    : config.getA2a().getAgents().entrySet()) {
                String name = entry.getKey();
                String url = entry.getValue().getUrl();
                if (isBlank(url)) {
                    throw new IllegalArgumentException(
                            "a2a agent '" + name + "' url must not be blank");
                }
                try {
                    URI uri = URI.create(url);
                    String scheme = uri.getScheme();
                    if (scheme == null
                            || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
                        throw new IllegalArgumentException(
                                "a2a agent '" + name + "' url must use http or https: " + url);
                    }
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException(
                            "a2a agent '" + name + "' has an invalid url: " + url, e);
                }
            }
        }

        if (config.getSenderTrust() != null) {
            validateSenderTrust(config.getSenderTrust());
        }
    }

    private static void validateSenderTrust(SenderTrustConfig senderTrust) {
        for (Map.Entry<String, Set<String>> entry
                : senderTrust.getBrands().entrySet()) {
            String name = entry.getKey();
            if (isBlank(name) || !BRAND_NAME.matcher(name).matches()) {
                throw new IllegalArgumentException(
                        "senderTrust brand name is invalid: '" + name + "'");
            }
            Set<String> domains = entry.getValue();
            if (domains == null || domains.isEmpty()) {
                throw new IllegalArgumentException(
                        "senderTrust brand '" + name + "' must have at least one domain");
            }
            for (String domain : domains) {
                if (!isValidDomain(domain)) {
                    throw new IllegalArgumentException(
                            "senderTrust brand '" + name + "' has an invalid domain: '" + domain + "'");
                }
            }
        }
    }

    private static boolean isValidDomain(String domain) {
        if (isBlank(domain) || domain.length() > MAX_DOMAIN_LENGTH) {
            return false;
        }
        String[] labels = domain.split("\\.", -1);
        if (labels.length < 2) {
            return false;
        }
        for (String label : labels) {
            if (
                label.isEmpty() ||
                label.length() > MAX_DOMAIN_LABEL_LENGTH ||
                !DOMAIN_LABEL.matcher(label).matches()
            ) {
                return false;
            }
        }
        return true;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
