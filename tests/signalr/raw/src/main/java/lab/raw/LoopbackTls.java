package lab.raw;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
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
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

/**
 * Loopback address enforcement and private-test-CA TLS configuration helper.
 * Strictly forbids non-loopback targets and never disables TLS certificate or hostname verification.
 */
public final class LoopbackTls {
    /** Pattern matching PEM-armored certificate blocks. */
    private static final Pattern CERT_PEM = Pattern.compile(
        "-----BEGIN CERTIFICATE-----\\s*(.*?)\\s*-----END CERTIFICATE-----", Pattern.DOTALL);
    /** Pattern matching PKCS#8 PEM-armored private key blocks. */
    private static final Pattern PKCS8_PEM = Pattern.compile(
        "-----BEGIN PRIVATE KEY-----\\s*(.*?)\\s*-----END PRIVATE KEY-----", Pattern.DOTALL);

    /** Prevents instantiation of this utility class. */
    private LoopbackTls() {}

    /**
     * Validates that a URI uses http/https/ws/wss on a strictly loopback address with an explicit port.
     *
     * @param uri candidate upstream or target URI
     * @return validated URI
     * @throws IllegalArgumentException if the URI is not strictly loopback or lacks a valid port
     */
    public static URI requireLoopbackUri(URI uri) {
        if (uri == null) {
            throw new IllegalArgumentException("URI must not be null");
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equals("http") && !scheme.equals("https")
                && !scheme.equals("ws") && !scheme.equals("wss"))) {
            throw new IllegalArgumentException("Unsupported URI scheme: " + scheme);
        }
        String host = uri.getHost();
        if (!isLoopbackHost(host)) {
            throw new IllegalArgumentException("Non-loopback host rejected by SR-LAB policy: " + host);
        }
        int port = uri.getPort();
        if (port <= 0 || port > 65535) {
            throw new IllegalArgumentException("Explicit loopback port required: " + port);
        }
        return uri;
    }

    /**
     * Reports whether a host string names a strictly loopback address ({@code 127.0.0.1}, {@code localhost}, {@code ::1}).
     *
     * @param host host string to check
     * @return true only for loopback addresses
     */
    public static boolean isLoopbackHost(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        if ("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host)
                || "::1".equals(host) || "[::1]".equals(host)) {
            return true;
        }
        try {
            InetAddress addr = InetAddress.getByName(host);
            return addr.isLoopbackAddress();
        } catch (IOException ex) {
            return false;
        }
    }

    /**
     * Builds a client {@link SSLContext} trusting only the provided private test CA PEM file (or system defaults when null).
     * Never installs a trust-all manager.
     *
     * @param caCertPem path to PEM-encoded CA certificate(s), or null to use the JDK default trust store
     * @return verified client {@link SSLContext}
     * @throws IOException if reading the CA certificate file fails
     * @throws GeneralSecurityException if parsing certificates or initializing TLS fails
     */
    public static SSLContext createClientSslContext(Path caCertPem) throws IOException, GeneralSecurityException {
        if (caCertPem == null) {
            return SSLContext.getDefault();
        }
        List<X509Certificate> certs = loadCertificates(caCertPem);
        if (certs.isEmpty()) {
            throw new IllegalArgumentException("No X.509 certificates found in " + caCertPem);
        }
        KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
        trustStore.load(null, null);
        for (int i = 0; i < certs.size(); i++) {
            trustStore.setCertificateEntry("test-ca-" + i, certs.get(i));
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    /**
     * Builds a server {@link SSLContext} for private-test-CA TLS termination from a PEM certificate chain and PKCS#8 private key.
     *
     * @param certPem path to PEM certificate chain file
     * @param keyPem path to PKCS#8 PEM private key file
     * @return initialized server {@link SSLContext}
     * @throws IOException if reading PEM files fails
     * @throws GeneralSecurityException if loading keys or certificates fails
     */
    public static SSLContext createServerSslContext(Path certPem, Path keyPem) throws IOException, GeneralSecurityException {
        List<X509Certificate> chain = loadCertificates(certPem);
        if (chain.isEmpty()) {
            throw new IllegalArgumentException("No X.509 certificates found in " + certPem);
        }
        PrivateKey privateKey = loadPkcs8PrivateKey(keyPem);
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        char[] password = new char[0];
        keyStore.load(null, password);
        keyStore.setKeyEntry("relay", privateKey, password, chain.toArray(Certificate[]::new));
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, password);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        return ctx;
    }

    /**
     * Enables strict HTTPS endpoint identification (hostname/IP SAN verification) on an outbound TLS socket.
     *
     * @param sslSocket outbound TLS client socket
     */
    public static void enableStrictHostnameVerification(SSLSocket sslSocket) {
        SSLParameters params = sslSocket.getSSLParameters();
        params.setEndpointIdentificationAlgorithm("HTTPS");
        sslSocket.setSSLParameters(params);
    }

    /**
     * Reads all PEM-encoded X.509 certificates from a file.
     *
     * @param pemPath path to PEM file
     * @return list of parsed X.509 certificates
     * @throws IOException if file reading fails
     * @throws GeneralSecurityException if certificate decoding fails
     */
    private static List<X509Certificate> loadCertificates(Path pemPath) throws IOException, GeneralSecurityException {
        String pem = Files.readString(pemPath, StandardCharsets.UTF_8);
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        Matcher matcher = CERT_PEM.matcher(pem);
        List<X509Certificate> certs = new ArrayList<>();
        while (matcher.find()) {
            String base64 = matcher.group(1).replaceAll("\\s+", "");
            byte[] der = Base64.getDecoder().decode(base64);
            certs.add((X509Certificate) cf.generateCertificate(new ByteArrayInputStream(der)));
        }
        return certs;
    }

    /**
     * Reads a PKCS#8 PEM private key (supporting RSA and EC algorithms).
     *
     * @param keyPath path to PKCS#8 PEM key file
     * @return decoded {@link PrivateKey}
     * @throws IOException if file reading fails
     * @throws GeneralSecurityException if key decoding fails
     */
    private static PrivateKey loadPkcs8PrivateKey(Path keyPath) throws IOException, GeneralSecurityException {
        String pem = Files.readString(keyPath, StandardCharsets.UTF_8);
        Matcher matcher = PKCS8_PEM.matcher(pem);
        if (!matcher.find()) {
            throw new IllegalArgumentException("Expected PKCS#8 -----BEGIN PRIVATE KEY----- in " + keyPath);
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
        throw new GeneralSecurityException("Unsupported PKCS#8 private key algorithm in " + keyPath);
    }
}
