package co.kuznetsov.mailkick.agent;

import co.kuznetsov.mailkick.ca.CertificateReader;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.List;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import okhttp3.OkHttpClient;

/**
 * Builds {@link OkHttpClient} instances that trust both the JDK default CAs and any custom
 * certificates loaded by {@link CertificateReader} from the path configured via
 * {@code CA_CERTS_PATH}.
 */
final class OkHttpClients {

    private OkHttpClients() {
    }

    /**
     * Returns an {@link OkHttpClient} configured with the merged trust store.
     *
     * @return a ready-to-use client
     */
    static OkHttpClient create() {
        try {
            X509TrustManager trustManager = buildMergedTrustManager();
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, new TrustManager[]{trustManager}, null);
            return new OkHttpClient.Builder()
                .sslSocketFactory(sslContext.getSocketFactory(), trustManager)
                .build();
        } catch (Exception e) {
            throw new IllegalStateException(
                "Failed to build SSL context for HTTP client",
                e
            );
        }
    }

    private static X509TrustManager buildMergedTrustManager() throws Exception {
        TrustManagerFactory defaultTmf = TrustManagerFactory.getInstance(
            TrustManagerFactory.getDefaultAlgorithm()
        );
        defaultTmf.init((KeyStore) null);

        List<X509Certificate> customCerts = CertificateReader.loadAllCertificates();
        KeyStore customKs = KeyStore.getInstance(KeyStore.getDefaultType());
        customKs.load(null, null);
        int index = 0;
        for (X509Certificate cert : customCerts) {
            customKs.setCertificateEntry("mailkick-ca-" + index++, cert);
        }
        TrustManagerFactory customTmf = TrustManagerFactory.getInstance(
            TrustManagerFactory.getDefaultAlgorithm()
        );
        customTmf.init(customKs);

        X509TrustManager defaultTm = findX509TrustManager(defaultTmf);
        X509TrustManager customTm = findX509TrustManager(customTmf);
        return new MergedX509TrustManager(defaultTm, customTm);
    }

    private static X509TrustManager findX509TrustManager(TrustManagerFactory tmf) {
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager) {
                return (X509TrustManager) tm;
            }
        }
        throw new IllegalStateException(
            "No X509TrustManager found in TrustManagerFactory"
        );
    }
}
