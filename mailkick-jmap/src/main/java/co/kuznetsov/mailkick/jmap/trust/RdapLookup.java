package co.kuznetsov.mailkick.jmap.trust;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Registration date lookup via RDAP.
 */
final class RdapLookup {

    private static final Logger LOG = LoggerFactory.getLogger(RdapLookup.class);

    private static final String IANA_BOOTSTRAP_URL =
        "https://data.iana.org/rdap/dns.json";
    private static final String FALLBACK_BASE = "https://rdap.org/";
    private static final long BOOTSTRAP_TTL_MILLIS = TimeUnit.DAYS.toMillis(30);
    private static final String RDAP_ACCEPT = "application/rdap+json";

    private static volatile Map<String, String> bootstrap = Map.of();
    private static volatile long bootstrapLoadedAt = 0;

    private RdapLookup() {
    }

    static RdapResult lookup(String host) {
        String base = rdapBase(host);
        String url = base + "domain/" + URLEncoder.encode(host, StandardCharsets.UTF_8);
        PublicHttp.FetchResult response = PublicHttp.get(url, RDAP_ACCEPT);
        if (!response.ok()) {
            return new RdapResult(false, null);
        }
        if (PublicHttp.isErrorStatus(response.status())) {
            return new RdapResult(true, null);
        }
        JsonNode root = PublicHttp.parseJson(response.body());
        if (root == null || !root.isObject()) {
            return new RdapResult(true, null);
        }
        Instant registration = null;
        JsonNode events = root.path("events");
        if (events.isArray()) {
            for (JsonNode event : events) {
                if (!"registration".equals(event.path("eventAction").asText(""))) {
                    continue;
                }
                Instant candidate = DomainNames.parseInstant(
                    event.path("eventDate").asText("")
                );
                if (candidate != null) {
                    registration = candidate;
                    break;
                }
            }
        }
        return new RdapResult(true, registration);
    }

    private static String rdapBase(String host) {
        int dot = host.lastIndexOf('.');
        String tld = dot >= 0
            ? host.substring(dot + 1).toLowerCase(Locale.ROOT)
            : host.toLowerCase(Locale.ROOT);
        String base = loadBootstrap().get(tld);
        if (base == null || base.isBlank()) {
            return FALLBACK_BASE;
        }
        return base.endsWith("/") ? base : base + "/";
    }

    private static Map<String, String> loadBootstrap() {
        long now = System.currentTimeMillis();
        if (
            !bootstrap.isEmpty() &&
            now - bootstrapLoadedAt < BOOTSTRAP_TTL_MILLIS
        ) {
            return bootstrap;
        }
        synchronized (RdapLookup.class) {
            if (
                !bootstrap.isEmpty() &&
                now - bootstrapLoadedAt < BOOTSTRAP_TTL_MILLIS
            ) {
                return bootstrap;
            }
            PublicHttp.FetchResult response = PublicHttp.get(
                IANA_BOOTSTRAP_URL,
                "application/json"
            );
            if (!response.ok() || PublicHttp.isErrorStatus(response.status())) {
                LOG.debug("IANA RDAP bootstrap fetch failed");
                return bootstrap;
            }
            JsonNode root = PublicHttp.parseJson(response.body());
            if (root == null) {
                return bootstrap;
            }
            Map<String, String> loaded = new HashMap<>();
            JsonNode services = root.path("services");
            if (services.isArray()) {
                for (JsonNode service : services) {
                    if (!service.isArray() || service.size() < 2) {
                        continue;
                    }
                    JsonNode tlds = service.get(0);
                    JsonNode urls = service.get(1);
                    if (!tlds.isArray() || !urls.isArray() || urls.size() == 0) {
                        continue;
                    }
                    String base = urls.get(0).asText("");
                    if (base.isBlank()) {
                        continue;
                    }
                    for (JsonNode tld : tlds) {
                        loaded.put(tld.asText("").toLowerCase(Locale.ROOT), base);
                    }
                }
            }
            if (!loaded.isEmpty()) {
                bootstrap = Map.copyOf(loaded);
                bootstrapLoadedAt = now;
            }
            return bootstrap;
        }
    }

    record RdapResult(boolean ok, Instant registration) {
    }
}
