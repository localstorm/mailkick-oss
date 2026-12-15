package co.kuznetsov.mailkick.agent;

import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.X509TrustManager;

/**
 * An {@link X509TrustManager} that delegates trust checks to a primary manager first,
 * then to a secondary manager if the primary rejects the chain.
 */
class MergedX509TrustManager implements X509TrustManager {

    private final X509TrustManager primary;
    private final X509TrustManager secondary;

    MergedX509TrustManager(X509TrustManager primary, X509TrustManager secondary) {
        this.primary = primary;
        this.secondary = secondary;
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
        try {
            primary.checkClientTrusted(chain, authType);
        } catch (CertificateException e) {
            secondary.checkClientTrusted(chain, authType);
        }
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
        try {
            primary.checkServerTrusted(chain, authType);
        } catch (CertificateException e) {
            secondary.checkServerTrusted(chain, authType);
        }
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        List<X509Certificate> certs = new ArrayList<>();
        for (X509Certificate cert : primary.getAcceptedIssuers()) {
            certs.add(cert);
        }
        for (X509Certificate cert : secondary.getAcceptedIssuers()) {
            certs.add(cert);
        }
        return certs.toArray(new X509Certificate[0]);
    }
}
