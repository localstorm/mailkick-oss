package co.kuznetsov.mailkick.jmap.trust;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.List;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;

/**
 * Reads the leaf certificate presented by the host without rejecting invalid chains.
 *
 * <p>The host is resolved once through {@link NetworkPolicy} and the socket is
 * connected to the pinned public address, so a DNS rebind cannot redirect the
 * probe to Tailscale or another non-public address.</p>
 */
final class TlsProbe {

    private static final int TLS_PORT = 443;
    private static final int TIMEOUT_MILLIS = 8_000;

    private TlsProbe() {
    }

    static TlsResult probe(String host) {
        List<InetAddress> addresses;
        try {
            addresses = NetworkPolicy.resolvePublicAddresses(host);
        } catch (UnknownHostException e) {
            return new TlsResult(false, null);
        }
        for (InetAddress address : addresses) {
            TlsResult result = probeAddress(host, address);
            if (result.ok()) {
                return result;
            }
        }
        return new TlsResult(false, null);
    }

    private static TlsResult probeAddress(String host, InetAddress address) {
        try (SSLSocket socket = (SSLSocket) InsecureTls
            .context()
            .getSocketFactory()
            .createSocket()) {
            socket.connect(new InetSocketAddress(address, TLS_PORT), TIMEOUT_MILLIS);
            socket.setSoTimeout(TIMEOUT_MILLIS);
            SSLParameters parameters = socket.getSSLParameters();
            if (!DomainNames.isIpAddress(host)) {
                parameters.setServerNames(List.of(new SNIHostName(host)));
            }
            socket.setSSLParameters(parameters);
            socket.startHandshake();
            SSLSession session = socket.getSession();
            Certificate[] chain = session.getPeerCertificates();
            if (
                chain.length == 0 ||
                !(chain[0] instanceof X509Certificate certificate)
            ) {
                return new TlsResult(false, null);
            }
            return new TlsResult(true, certificate.getNotBefore().toInstant());
        } catch (IOException | RuntimeException e) {
            return new TlsResult(false, null);
        }
    }

    record TlsResult(boolean ok, Instant notBefore) {
    }
}
