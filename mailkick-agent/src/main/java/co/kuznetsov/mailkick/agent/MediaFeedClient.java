package co.kuznetsov.mailkick.agent;

import co.kuznetsov.mailkick.model.JsonUtil;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Plain HTTP client for submitting content to the media feed service.
 *
 * <p>Sends JSON POST requests to a configurable endpoint. No authentication is required.
 * The target URL is supplied either directly via the constructor or read from the
 * {@code MEDIA_FEED_URL} environment variable via {@link #fromEnv()}. The configured
 * URL is used as-is as the complete submit endpoint; no path is appended.</p>
 *
 * <p>The HTTP client uses a merged TLS trust store that combines the JDK default CAs with
 * any custom CA certificates loaded from the path configured by the {@code CA_CERTS_PATH}
 * environment variable.</p>
 */
public class MediaFeedClient {

    private static final MediaType JSON = MediaType.get(
        "application/json; charset=utf-8"
    );

    private static final Logger LOG = LoggerFactory.getLogger(
        MediaFeedClient.class
    );

    private static final OkHttpClient SHARED_HTTP_CLIENT = OkHttpClients.create();

    private final String mediaFeedUrl;

    /**
     * Constructs a {@code MediaFeedClient} targeting the given full endpoint URL.
     *
     * @param mediaFeedUrl the full URL of the media feed submit endpoint
     */
    public MediaFeedClient(String mediaFeedUrl) {
        this.mediaFeedUrl = mediaFeedUrl;
    }

    /**
     * Creates a {@code MediaFeedClient} by reading the target URL from the
     * {@code MEDIA_FEED_URL} environment variable.
     *
     * @return a configured {@code MediaFeedClient}
     * @throws IllegalStateException if {@code MEDIA_FEED_URL} is not set or is blank
     */
    public static MediaFeedClient fromEnv() {
        String url = System.getenv("MEDIA_FEED_URL");
        if (url == null || url.isBlank()) {
            throw new IllegalStateException(
                "MEDIA_FEED_URL environment variable must be set"
            );
        }
        return new MediaFeedClient(url);
    }

    /**
     * Submits the given text to the media feed service.
     *
     * <p>Serialises the arguments as a JSON object and POSTs it to the configured full
     * endpoint URL. Throws {@link IOException} if the server responds with a non-successful
     * HTTP status.</p>
     *
     * @param channelName  the target channel name in the feed
     * @param title        the title for the submitted entry
     * @param text         the text content to submit
     * @throws IOException if the HTTP call fails or the server returns a non-2xx response
     */
    public void submit(String channelName, String title, String text) throws IOException {
        ObjectNode body = JsonUtil.OBJECT_MAPPER.createObjectNode();
        body.put("channelName", channelName);
        body.put("title", title);
        body.put("text", text);
        String json = JsonUtil.OBJECT_MAPPER.writeValueAsString(body);

        RequestBody requestBody = RequestBody.create(JSON, json);
        Request request = new Request.Builder()
            .url(mediaFeedUrl)
            .post(requestBody)
            .build();

        try (Response response = SHARED_HTTP_CLIENT.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                ResponseBody responseBody = response.body();
                if (responseBody != null) {
                    responseBody.close();
                }
                throw new IOException(
                    "Media feed POST failed: HTTP " + response.code()
                );
            }
        }

        LOG.info(
            "Submitted to media feed: channel={}, title={}, textLength={}",
            channelName,
            title,
            text.length()
        );
    }
}
