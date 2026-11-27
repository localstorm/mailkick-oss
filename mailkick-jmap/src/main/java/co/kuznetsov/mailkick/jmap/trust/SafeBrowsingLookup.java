package co.kuznetsov.mailkick.jmap.trust;

import co.kuznetsov.mailkick.model.JsonUtil;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Google Safe Browsing transparency status lookup.
 */
final class SafeBrowsingLookup {

    private static final String API_URL =
        "https://transparencyreport.google.com/transparencyreport/api/v3/" +
        "safebrowsing/status?site=";

    private SafeBrowsingLookup() {
    }

    static GsbResult lookup(String host) {
        String url = API_URL + URLEncoder.encode(host, StandardCharsets.UTF_8);
        PublicHttp.FetchResult response = PublicHttp.get(url, null);
        if (!response.ok() || PublicHttp.isErrorStatus(response.status())) {
            return new GsbResult(false, -1);
        }
        String lastLine = null;
        for (String line : response.body().split("\\R")) {
            if (!line.isBlank()) {
                lastLine = line;
            }
        }
        if (lastLine == null) {
            return new GsbResult(false, -1);
        }
        try {
            JsonNode root = JsonUtil.OBJECT_MAPPER.readTree(lastLine);
            JsonNode row = root.isArray() && root.size() > 0 ? root.get(0) : null;
            int code = row != null && row.size() > 1 ? row.get(1).asInt(-1) : -1;
            return new GsbResult(true, code);
        } catch (JsonProcessingException e) {
            return new GsbResult(false, -1);
        }
    }

    record GsbResult(boolean ok, int code) {
    }
}
