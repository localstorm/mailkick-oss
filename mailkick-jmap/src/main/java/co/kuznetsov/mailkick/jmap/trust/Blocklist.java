package co.kuznetsov.mailkick.jmap.trust;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Explicitly untrusted domains, loaded from the bundled resource and an optional file.
 */
final class Blocklist {

    private static final Logger LOG = LoggerFactory.getLogger(Blocklist.class);

    private static final String RESOURCE = "/domain-trust-blocklist";
    private static final String ENV_PATH = "DOMAIN_TRUST_BLOCKLIST";
    private static final String COMMENT_MARKER = "#";
    private static final String SCHEME_MARKER = "://";

    private final Set<String> entries;

    private Blocklist(Set<String> entries) {
        this.entries = entries;
    }

    static Blocklist load() {
        Set<String> entries = new LinkedHashSet<>();
        loadResource(entries);
        String override = System.getenv(ENV_PATH);
        if (override != null && !override.isBlank()) {
            try {
                loadFile(entries, Path.of(override));
            } catch (RuntimeException e) {
                LOG.warn(
                    "Invalid domain trust blocklist path {}: {}",
                    override,
                    e.getMessage()
                );
            }
        }
        return new Blocklist(Set.copyOf(entries));
    }

    boolean contains(String host) {
        String registrable = DomainNames.registrableDomain(host);
        return entries.contains(host) || entries.contains(registrable);
    }

    private static void loadResource(Set<String> entries) {
        try (
            InputStream stream = Blocklist.class.getResourceAsStream(RESOURCE)
        ) {
            if (stream == null) {
                LOG.warn("Bundled domain trust blocklist resource is missing");
                return;
            }
            try (
                BufferedReader reader = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8)
                )
            ) {
                readEntries(entries, reader);
            }
        } catch (IOException e) {
            LOG.warn("Failed to read bundled domain trust blocklist: {}", e.getMessage());
        }
    }

    private static void loadFile(Set<String> entries, Path path) {
        if (!Files.isRegularFile(path)) {
            LOG.warn("Domain trust blocklist file does not exist: {}", path);
            return;
        }
        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            readEntries(entries, reader);
        } catch (IOException e) {
            LOG.warn("Failed to read domain trust blocklist {}: {}", path, e.getMessage());
        }
    }

    private static void readEntries(Set<String> entries, BufferedReader reader)
        throws IOException {
        String line;
        while ((line = reader.readLine()) != null) {
            String candidate = line;
            int comment = candidate.indexOf(COMMENT_MARKER);
            if (comment >= 0) {
                candidate = candidate.substring(0, comment);
            }
            candidate = candidate.trim();
            if (candidate.isEmpty()) {
                continue;
            }
            if (candidate.contains(SCHEME_MARKER)) {
                try {
                    candidate = URI.create(candidate).getHost();
                } catch (IllegalArgumentException e) {
                    candidate = null;
                }
                if (candidate == null) {
                    continue;
                }
            }
            candidate = candidate
                .replaceAll("^\\.+|\\.+$", "")
                .toLowerCase(Locale.ROOT);
            if (!candidate.isEmpty()) {
                entries.add(candidate);
            }
        }
    }
}
