package co.kuznetsov.mailkick.jmap.trust;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

/**
 * Earliest certificate lookup via the certspotter Certificate Transparency API.
 */
final class CertificateTransparencyLookup {

    private static final String API_URL =
        "https://api.certspotter.com/v1/issuances?domain=";

    private CertificateTransparencyLookup() {
    }

    static CtResult lookup(String host) {
        String url = API_URL +
            URLEncoder.encode(host, StandardCharsets.UTF_8) +
            "&include_subdomains=true&expand=dns_names";
        PublicHttp.FetchResult response = PublicHttp.get(url, "application/json");
        if (!response.ok() || PublicHttp.isErrorStatus(response.status())) {
            return new CtResult(false, null);
        }
        JsonNode root = PublicHttp.parseJson(response.body());
        if (root == null || !root.isArray()) {
            return new CtResult(false, null);
        }
        Instant earliest = null;
        for (JsonNode item : root) {
            Instant candidate = DomainNames.parseInstant(
                item.path("not_before").asText("")
            );
            if (candidate != null && (earliest == null || candidate.isBefore(earliest))) {
                earliest = candidate;
            }
        }
        return new CtResult(true, earliest);
    }

    record CtResult(boolean ok, Instant earliest) {
    }
}
