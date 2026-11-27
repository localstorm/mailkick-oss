package co.kuznetsov.mailkick.jmap.trust;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * AlienVault OTX pulse lookup.
 */
final class OtxLookup {

    private static final String API_URL =
        "https://otx.alienvault.com/api/v1/indicators/domain/";

    private OtxLookup() {
    }

    static OtxResult lookup(String host) {
        String url = API_URL +
            URLEncoder.encode(host, StandardCharsets.UTF_8) +
            "/general";
        PublicHttp.FetchResult response = PublicHttp.get(url, "application/json");
        if (!response.ok() || PublicHttp.isErrorStatus(response.status())) {
            return new OtxResult(false, 0, false);
        }
        JsonNode root = PublicHttp.parseJson(response.body());
        if (root == null || !root.isObject() || root.hasNonNull("error")) {
            return new OtxResult(false, 0, false);
        }
        int pulses = root.path("pulse_info").path("count").asInt(0);
        boolean whitelisted = false;
        JsonNode validation = root.path("validation");
        if (validation.isArray()) {
            for (JsonNode item : validation) {
                String text = (
                    item.path("name").asText("") + " " +
                    item.path("message").asText("")
                ).toLowerCase(Locale.ROOT);
                if (text.contains("whitelist")) {
                    whitelisted = true;
                    break;
                }
            }
        }
        return new OtxResult(true, pulses, whitelisted);
    }

    record OtxResult(boolean ok, int pulses, boolean whitelisted) {
    }
}
