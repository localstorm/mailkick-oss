package co.kuznetsov.mailkick.ca;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * Loads custom CA certificates from the path specified by the
 * {@value #CA_CERTS_PATH_ENV} environment variable.
 *
 * <p>When the variable is unset or blank (the default), no custom certificates are
 * loaded. Certificates are not bundled with the application; they are read from the
 * configured filesystem path at runtime.</p>
 */
public final class CertificateReader {

    /** Environment variable naming the CA certificate directory or PEM file. */
    public static final String CA_CERTS_PATH_ENV = "CA_CERTS_PATH";

    private static final String PEM_EXTENSION = ".pem";

    private CertificateReader() {
    }

    /**
     * Loads all CA certificates configured via {@link #CA_CERTS_PATH_ENV}.
     *
     * <p>If the configured path is a directory, every {@code .pem} file directly inside
     * it is loaded. If it is a regular file, that file is loaded. When the environment
     * variable is unset or blank, an empty list is returned.</p>
     *
     * @return configured X.509 certificates, or an empty list when unconfigured
     * @throws Exception if the configured path cannot be read or contains an invalid certificate
     */
    public static List<X509Certificate> loadAllCertificates() throws Exception {
        String caCertsPath = System.getenv(CA_CERTS_PATH_ENV);
        if (caCertsPath == null || caCertsPath.isBlank()) {
            return List.of();
        }

        Path path = Paths.get(caCertsPath.trim());
        if (!Files.exists(path)) {
            throw new IOException("CA certificate path does not exist: " + path);
        }

        List<Path> pemFiles;
        if (Files.isDirectory(path)) {
            try (Stream<Path> entries = Files.list(path)) {
                pemFiles = entries
                    .filter(Files::isRegularFile)
                    .filter(CertificateReader::isPemFile)
                    .sorted()
                    .toList();
            }
        } else if (Files.isRegularFile(path)) {
            pemFiles = List.of(path);
        } else {
            throw new IOException(
                "CA certificate path is neither a file nor a directory: " + path
            );
        }

        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        List<X509Certificate> certificates = new ArrayList<>();
        for (Path pemFile : pemFiles) {
            certificates.addAll(readCertificates(factory, pemFile));
        }
        return List.copyOf(certificates);
    }

    /**
     * Returns an SSL context trusting the configured custom CA certificates.
     *
     * <p>When no custom certificates are configured, returns the JDK default SSL context.</p>
     *
     * @return SSL context for the configured CA certificates
     */
    public static SSLContext getSslContext() {
        try {
            List<X509Certificate> caCerts = loadAllCertificates();
            if (caCerts.isEmpty()) {
                return SSLContext.getDefault();
            }

            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);

            int index = 0;
            for (X509Certificate cert : caCerts) {
                ks.setCertificateEntry("custom-ca-" + index++, cert);
            }

            TrustManagerFactory tmf = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm()
            );
            tmf.init(ks);

            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, tmf.getTrustManagers(), null);
            return sslContext;
        } catch (Exception e) {
            throw new IllegalStateException(
                "Failed to build SSL context for custom CA certificates",
                e
            );
        }
    }

    private static boolean isPemFile(Path path) {
        return path.getFileName()
            .toString()
            .toLowerCase(Locale.ROOT)
            .endsWith(PEM_EXTENSION);
    }

    private static List<X509Certificate> readCertificates(
        CertificateFactory factory,
        Path pemFile
    ) throws Exception {
        List<X509Certificate> certificates = new ArrayList<>();
        try (InputStream in = Files.newInputStream(pemFile)) {
            for (Certificate certificate : factory.generateCertificates(in)) {
                if (!(certificate instanceof X509Certificate)) {
                    throw new CertificateException(
                        "Not an X.509 certificate: " + pemFile
                    );
                }
                certificates.add((X509Certificate) certificate);
            }
        }
        if (certificates.isEmpty()) {
            throw new CertificateException(
                "No certificates found in " + pemFile
            );
        }
        return certificates;
    }
}
