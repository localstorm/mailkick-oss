package co.kuznetsov.mailkick.jmap.trust;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * HTTP probes used for cloaking and redirect detection.
 *
 * <p>Redirects are followed manually so every hop is checked by
 * {@link NetworkPolicy}. Automatic redirects are disabled to prevent an
 * attacker-controlled public host from redirecting a probe into Tailscale,
 * private, or metadata addresses.</p>
 */
final class HttpProbe {

    static final String USER_AGENT_DESKTOP =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/131.0 Safari/537.36";

    static final String USER_AGENT_MOBILE =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) " +
        "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 " +
        "Mobile/15E148 Safari/604.1";

    private static final int TIMEOUT_SECONDS = 8;
    private static final int CALL_TIMEOUT_SECONDS = TIMEOUT_SECONDS + 2;
    private static final long MAX_BODY_BYTES = 300_000L;
    private static final int MAX_REDIRECTS = 10;

    private static final List<String> BLOCK_MARKERS = List.of(
        "attention required",
        "you have been blocked",
        "just a moment",
        "cf-mitigated",
        "verify you are human",
        "enable cookies"
    );

    private static final OkHttpClient SECURE_CLIENT = clientBuilder().build();

    private static final OkHttpClient INSECURE_CLIENT = clientBuilder()
        .sslSocketFactory(
            InsecureTls.context().getSocketFactory(),
            InsecureTls.trustManager()
        )
        .hostnameVerifier((hostname, session) -> true)
        .build();

    private HttpProbe() {
    }

    static HttpProbeResult probe(String host, String userAgent) {
        HttpProbeResult result = doProbe(SECURE_CLIENT, host, userAgent);
        if (!result.ok() && result.sslFailure()) {
            return doProbe(INSECURE_CLIENT, host, userAgent);
        }
        return result;
    }

    private static OkHttpClient.Builder clientBuilder() {
        return new OkHttpClient.Builder()
            .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(NetworkPolicy.publicOnlyDns())
            .addInterceptor(NetworkPolicy.guardInterceptor());
    }

    private static HttpProbeResult doProbe(
        OkHttpClient client,
        String host,
        String userAgent
    ) {
        String currentUrl = "https://" + host + "/";
        for (int redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
            HttpUrl url = HttpUrl.parse(currentUrl);
            if (url == null || !NetworkPolicy.isUrlAllowed(url)) {
                return new HttpProbeResult(false, null, currentUrl, false, false);
            }
            Request request = new Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header(
                    "Accept",
                    "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
                )
                .header("Accept-Language", "en-US,en;q=0.9")
                .get()
                .build();
            try (Response response = client.newCall(request).execute()) {
                if (!HttpRedirects.isRedirect(response.code())) {
                    return toResult(response, url);
                }
                String location = response.header("Location");
                if (location == null) {
                    return toResult(response, url);
                }
                HttpUrl next = url.resolve(location);
                if (next == null) {
                    return new HttpProbeResult(false, null, currentUrl, false, false);
                }
                currentUrl = next.toString();
            } catch (IOException e) {
                return new HttpProbeResult(
                    false,
                    null,
                    currentUrl,
                    false,
                    isSslFailure(e)
                );
            }
        }
        return new HttpProbeResult(false, null, currentUrl, false, false);
    }

    private static HttpProbeResult toResult(Response response, HttpUrl url)
        throws IOException {
        ResponseBody body = response.body();
        String text = body != null
            ? response.peekBody(MAX_BODY_BYTES).string()
            : "";
        String lowered = text.toLowerCase(Locale.ROOT);
        boolean blocked = BLOCK_MARKERS.stream().anyMatch(lowered::contains);
        return new HttpProbeResult(
            true,
            response.code(),
            url.toString(),
            blocked,
            false
        );
    }

    private static boolean isSslFailure(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (
                current instanceof javax.net.ssl.SSLException ||
                current instanceof java.security.cert.CertificateException
            ) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    record HttpProbeResult(
        boolean ok,
        Integer status,
        String finalUrl,
        boolean blocked,
        boolean sslFailure
    ) {
        static HttpProbeResult empty() {
            return new HttpProbeResult(false, null, "", false, false);
        }
    }
}
