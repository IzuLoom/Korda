package host.signalr.boot;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.catalina.connector.Connector;
import org.apache.coyote.http11.Http11NioProtocol;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.apache.tomcat.util.net.SSLHostConfigCertificate;

/**
 * Loads private-test-CA PEM or PKCS#12 credentials and configures embedded Tomcat 11 loopback HTTPS connectors
 * for the standalone Spring Boot acceptance host.
 */
public final class HostTls {
    /** Pattern matching PEM-armored X.509 certificate blocks. */
    private static final Pattern CERT_PEM = Pattern.compile(
        "-----BEGIN CERTIFICATE-----\\s*(.*?)\\s*-----END CERTIFICATE-----", Pattern.DOTALL);
    /** Pattern matching PKCS#8 PEM-armored private key blocks. */
    private static final Pattern PKCS8_PEM = Pattern.compile(
        "-----BEGIN PRIVATE KEY-----\\s*(.*?)\\s*-----END PRIVATE KEY-----", Pattern.DOTALL);

    /** Prevents instantiation of this utility class. */
    private HostTls() {}

    /**
     * Loads a server {@link KeyStore} from PEM cert/key files or a PKCS#12 bundle.
     *
     * @param certPath PEM certificate chain or PKCS#12 file path
     * @param keyPath optional PKCS#8 PEM private key path
     * @param password optional keystore password for PKCS#12 files
     * @return initialized PKCS#12 keystore
     * @throws IOException if reading certificate files fails
     * @throws GeneralSecurityException if parsing certificates or keys fails
     */
    public static KeyStore loadServerKeyStore(Path certPath, Path keyPath, String password)
            throws IOException, GeneralSecurityException {
        if (keyPath != null) {
            List<X509Certificate> chain = loadCertificates(certPath);
            if (chain.isEmpty()) {
                throw new IllegalArgumentException("No X.509 certificates found in " + certPath);
            }
            PrivateKey privateKey = loadPkcs8PrivateKey(keyPath);
            KeyStore ks = KeyStore.getInstance("PKCS12");
            char[] pass = password == null ? new char[0] : password.toCharArray();
            ks.load(null, pass);
            ks.setKeyEntry("server", privateKey, pass, chain.toArray(Certificate[]::new));
            return ks;
        }
        KeyStore ks = KeyStore.getInstance("PKCS12");
        char[] pass = password == null ? new char[0] : password.toCharArray();
        try (InputStream in = Files.newInputStream(certPath)) {
            ks.load(in, pass);
        }
        return ks;
    }

    /**
     * Configures an existing Tomcat 11 connector for loopback HTTPS on {@code 127.0.0.1:0}.
     *
     * @param connector Tomcat connector to configure
     * @param certPath PEM certificate chain or PKCS#12 file path
     * @param keyPath optional PKCS#8 PEM private key path
     * @param password optional keystore password
     * @throws IOException if reading certificate files fails
     * @throws GeneralSecurityException if configuring TLS fails
     */
    public static void configureHttpsConnector(
            Connector connector,
            Path certPath,
            Path keyPath,
            String password) throws IOException, GeneralSecurityException {
        KeyStore ks = loadServerKeyStore(certPath, keyPath, password);
        connector.setScheme("https");
        connector.setSecure(true);
        connector.setPort(0);
        connector.setProperty("address", "127.0.0.1");
        connector.setProperty("SSLEnabled", "true");

        SSLHostConfig sslHostConfig = new SSLHostConfig();
        sslHostConfig.setProtocols("TLSv1.3+TLSv1.2");
        SSLHostConfigCertificate cert = new SSLHostConfigCertificate(
            sslHostConfig, SSLHostConfigCertificate.Type.UNDEFINED);
        cert.setCertificateKeystore(ks);
        cert.setCertificateKeystorePassword(password == null ? "" : password);
        sslHostConfig.addCertificate(cert);
        connector.addSslHostConfig(sslHostConfig);
    }

    /**
     * Creates a new embedded Tomcat 11 HTTPS connector bound to {@code 127.0.0.1:0}.
     *
     * @param certPath PEM certificate chain or PKCS#12 file path
     * @param keyPath optional PKCS#8 PEM private key path
     * @param password optional keystore password
     * @return configured Tomcat HTTPS connector
     * @throws IOException if reading certificate files fails
     * @throws GeneralSecurityException if configuring TLS fails
     */
    public static Connector createHttpsConnector(Path certPath, Path keyPath, String password)
            throws IOException, GeneralSecurityException {
        Connector connector = new Connector(Http11NioProtocol.class.getName());
        configureHttpsConnector(connector, certPath, keyPath, password);
        return connector;
    }

    /**
     * Parses all PEM-encoded X.509 certificates from a file.
     *
     * @param pemPath PEM file path
     * @return list of X.509 certificates
     * @throws IOException if reading fails
     * @throws GeneralSecurityException if decoding fails
     */
    private static List<X509Certificate> loadCertificates(Path pemPath) throws IOException, GeneralSecurityException {
        String pem = Files.readString(pemPath, StandardCharsets.UTF_8);
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        Matcher matcher = CERT_PEM.matcher(pem);
        List<X509Certificate> certs = new ArrayList<>();
        while (matcher.find()) {
            byte[] der = Base64.getDecoder().decode(matcher.group(1).replaceAll("\\s+", ""));
            certs.add((X509Certificate) cf.generateCertificate(new ByteArrayInputStream(der)));
        }
        return certs;
    }

    /**
     * Parses a PKCS#8 PEM private key supporting RSA and EC keys.
     *
     * @param keyPath PEM private key path
     * @return decoded private key
     * @throws IOException if reading fails
     * @throws GeneralSecurityException if decoding fails
     */
    private static PrivateKey loadPkcs8PrivateKey(Path keyPath) throws IOException, GeneralSecurityException {
        String pem = Files.readString(keyPath, StandardCharsets.UTF_8);
        Matcher matcher = PKCS8_PEM.matcher(pem);
        if (!matcher.find()) {
            throw new IllegalArgumentException("Expected PKCS#8 PRIVATE KEY in " + keyPath);
        }
        byte[] der = Base64.getDecoder().decode(matcher.group(1).replaceAll("\\s+", ""));
        PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(der);
        for (String alg : List.of("RSA", "EC")) {
            try {
                return KeyFactory.getInstance(alg).generatePrivate(spec);
            } catch (GeneralSecurityException ignored) {
                // Try the next standard asymmetric algorithm.
            }
        }
        throw new GeneralSecurityException("Unsupported PKCS#8 key algorithm in " + keyPath);
    }
}
