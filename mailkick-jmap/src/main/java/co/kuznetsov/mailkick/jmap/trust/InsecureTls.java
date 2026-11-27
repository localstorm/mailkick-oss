package co.kuznetsov.mailkick.jmap.trust;

import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Trust-all TLS support used only for observation of invalid certificates.
 */
final class InsecureTls {

    private static final X509TrustManager TRUST_MANAGER = new TrustAllManager();

    private static final SSLContext CONTEXT = createContext();

    private InsecureTls() {
    }

    static SSLContext context() {
        return CONTEXT;
    }

    static X509TrustManager trustManager() {
        return TRUST_MANAGER;
    }

    private static SSLContext createContext() {
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(
                null,
                new TrustManager[]{TRUST_MANAGER},
                new SecureRandom()
            );
            return context;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to create trust-all TLS context", e);
        }
    }

    private static final class TrustAllManager implements X509TrustManager {

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
            // Probe-only trust manager: certificates are inspected, not trusted.
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
            // Probe-only trust manager: certificates are inspected, not trusted.
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
