package co.kuznetsov.mailkick.jmap.trust;

import co.kuznetsov.mailkick.model.JsonUtil;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Small shared HTTP helper for the public domain-reputation lookups.
 *
 * <p>Redirects are followed manually so every hop is checked by
 * {@link NetworkPolicy} before a connection is made.</p>
 */
final class PublicHttp {

    private static final Logger LOG = LoggerFactory.getLogger(PublicHttp.class);

    private static final int CONNECT_TIMEOUT_SECONDS = 8;
    private static final int READ_TIMEOUT_SECONDS = 8;
    private static final int CALL_TIMEOUT_SECONDS = 10;
    private static final int HTTP_BAD_REQUEST = 400;
    private static final int MAX_REDIRECTS = 10;

    private static final String USER_AGENT =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/131.0 Safari/537.36";

    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .dns(NetworkPolicy.publicOnlyDns())
        .addInterceptor(NetworkPolicy.guardInterceptor())
        .build();

    private PublicHttp() {
    }

    static FetchResult get(String url, String accept) {
        String currentUrl = url;
        for (int redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
            HttpUrl parsed = HttpUrl.parse(currentUrl);
            if (parsed == null || !NetworkPolicy.isUrlAllowed(parsed)) {
                LOG.debug("Blocked non-public domain trust target: {}", currentUrl);
                return new FetchResult(false, -1, "");
            }
            Request.Builder request = new Request.Builder()
                .url(parsed)
                .header("User-Agent", USER_AGENT)
                .get();
            if (accept != null) {
                request.header("Accept", accept);
            }
            try (Response response = CLIENT.newCall(request.build()).execute()) {
                if (!HttpRedirects.isRedirect(response.code())) {
                    return read(response);
                }
                String location = response.header("Location");
                if (location == null) {
                    return read(response);
                }
                HttpUrl next = parsed.resolve(location);
                if (next == null) {
                    return new FetchResult(false, -1, "");
                }
                currentUrl = next.toString();
            } catch (IOException | RuntimeException e) {
                LOG.debug(
                    "Domain trust HTTP fetch failed for {}: {}",
                    currentUrl,
                    e.getMessage()
                );
                return new FetchResult(false, -1, "");
            }
        }
        LOG.debug("Too many redirects for domain trust target: {}", url);
        return new FetchResult(false, -1, "");
    }

    private static FetchResult read(Response response) throws IOException {
        ResponseBody body = response.body();
        String text = body != null ? body.string() : "";
        return new FetchResult(true, response.code(), text);
    }

    static boolean isErrorStatus(int status) {
        return status >= HTTP_BAD_REQUEST;
    }

    static JsonNode parseJson(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return JsonUtil.OBJECT_MAPPER.readTree(body);
        } catch (IOException e) {
            LOG.debug("Domain trust JSON parse failed: {}", e.getMessage());
            return null;
        }
    }

    record FetchResult(boolean ok, int status, String body) {
    }
}
