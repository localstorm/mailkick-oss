package co.kuznetsov.mailkick.jmap.trust;

/**
 * HTTP redirect status codes shared by the probe clients.
 */
final class HttpRedirects {

    private static final int MOVED_PERMANENTLY = 301;
    private static final int FOUND = 302;
    private static final int SEE_OTHER = 303;
    private static final int TEMPORARY_REDIRECT = 307;
    private static final int PERMANENT_REDIRECT = 308;

    private HttpRedirects() {
    }

    static boolean isRedirect(int code) {
        return code == MOVED_PERMANENTLY ||
            code == FOUND ||
            code == SEE_OTHER ||
            code == TEMPORARY_REDIRECT ||
            code == PERMANENT_REDIRECT;
    }
}
